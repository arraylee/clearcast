package com.clearcast.lancast.sender

import android.util.Log
import com.clearcast.lancast.protocol.CastPacket
import com.clearcast.lancast.protocol.CastProtocol
import com.clearcast.lancast.protocol.HelloMessage
import com.clearcast.lancast.protocol.WelcomeMessage
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Low-latency prioritized TCP sender for LAN screen + lossless PCM audio mirroring.
 *
 * Queue priority:
 *   1. Control packets (VIDEO_CONFIG, AUDIO_CONFIG, PING, STOP) — never dropped
 *   2. Lossless PCM audio packets — bounded to ~400ms to prevent drift
 *   3. Video frames — bounded to 6 frames; congestion drops stale P-frames & triggers instant IDR keyframe
 */
class StreamSenderClient(
    private val onNeedKeyframe: () -> Unit,
    private val onRttUpdated: (Long) -> Unit,
    private val onDisconnected: (String?) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var socket: Socket? = null
    private var writerThread: Thread? = null
    private var readerThread: Thread? = null
    private var pingThread: Thread? = null

    private val queueLock = ReentrantLock()
    private val queueNotEmpty = queueLock.newCondition()
    private val controlQueue = ArrayDeque<CastPacket>()
    private val audioQueue = ArrayDeque<CastPacket>()
    private val videoQueue = ArrayDeque<CastPacket>()

    @Volatile
    private var waitingForKeyframe = false

    val droppedVideoFrames = AtomicInteger(0)
    val bytesSentWindow = AtomicLong(0L)

    @Throws(IOException::class)
    fun connectAndHandshake(
        host: String,
        port: Int,
        hello: HelloMessage,
        timeoutMs: Int = 5000
    ): WelcomeMessage {
        val sock = Socket()
        sock.tcpNoDelay = true
        sock.keepAlive = true
        sock.sendBufferSize = SOCKET_SEND_BUF_BYTES
        sock.receiveBufferSize = 256 * 1024
        runCatching { sock.trafficClass = 0x10 } // IPTOS_LOWDELAY
        sock.connect(InetSocketAddress(host, port), timeoutMs)
        sock.soTimeout = 5000

        val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 64 * 1024))
        val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 64 * 1024))

        // Handshake: HELLO -> WELCOME
        CastProtocol.writePacket(out, CastPacket(CastProtocol.TYPE_HELLO, payload = hello.toJsonBytes()))
        out.flush()

        val response = CastProtocol.readPacket(input)
        if (response.type != CastProtocol.TYPE_WELCOME) {
            sock.close()
            throw IOException("Unexpected handshake response type: ${response.type}")
        }
        val welcome = WelcomeMessage.fromJsonBytes(response.payload)

        // Switch read timeout to keepalive window once streaming
        sock.soTimeout = 10_000
        socket = sock
        running.set(true)

        writerThread = Thread({ runWriterLoop(out) }, "ClearCast-TxWriter").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        readerThread = Thread({ runReaderLoop(input) }, "ClearCast-TxReader").apply {
            start()
        }
        pingThread = Thread({ runPingLoop() }, "ClearCast-TxPing").apply {
            start()
        }

        return welcome
    }

    fun sendControl(packet: CastPacket) {
        if (!running.get()) return
        queueLock.withLock {
            if (packet.type == CastProtocol.TYPE_VIDEO_CONFIG) {
                // Flush stale video frames from previous resolution/config
                videoQueue.clear()
                waitingForKeyframe = false
            }
            controlQueue.addLast(packet)
            queueNotEmpty.signal()
        }
    }

    fun sendAudioFrame(pcmData: ByteArray, ptsUs: Long) {
        if (!running.get()) return
        val packet = CastPacket(
            type = CastProtocol.TYPE_AUDIO_FRAME,
            flags = 0,
            ptsUs = ptsUs,
            payload = pcmData
        )
        queueLock.withLock {
            while (audioQueue.size >= MAX_AUDIO_QUEUE) {
                audioQueue.removeFirst()
            }
            audioQueue.addLast(packet)
            queueNotEmpty.signal()
        }
    }

    fun sendVideoFrame(encodedData: ByteArray, ptsUs: Long, isKeyFrame: Boolean) {
        if (!running.get()) return
        var requestKey = false
        val flags = if (isKeyFrame) CastProtocol.FLAG_KEY_FRAME else 0
        val packet = CastPacket(
            type = CastProtocol.TYPE_VIDEO_FRAME,
            flags = flags,
            ptsUs = ptsUs,
            payload = encodedData
        )
        queueLock.withLock {
            if (waitingForKeyframe) {
                if (!isKeyFrame) {
                    droppedVideoFrames.incrementAndGet()
                    return
                }
                waitingForKeyframe = false
            }

            if (videoQueue.size >= MAX_VIDEO_QUEUE) {
                if (isKeyFrame) {
                    // Replace stale queued frames with fresh keyframe immediately
                    droppedVideoFrames.addAndGet(videoQueue.size)
                    videoQueue.clear()
                    videoQueue.addLast(packet)
                } else {
                    // Network momentarily congested: drop backlog and wait for clean IDR
                    droppedVideoFrames.addAndGet(videoQueue.size + 1)
                    videoQueue.clear()
                    waitingForKeyframe = true
                    requestKey = true
                }
            } else {
                videoQueue.addLast(packet)
            }
            queueNotEmpty.signal()
        }
        if (requestKey) {
            onNeedKeyframe()
        }
    }

    private fun runWriterLoop(out: DataOutputStream) {
        try {
            while (running.get()) {
                val next = queueLock.withLock {
                    while (running.get() &&
                        controlQueue.isEmpty() &&
                        audioQueue.isEmpty() &&
                        videoQueue.isEmpty()
                    ) {
                        queueNotEmpty.await()
                    }
                    if (!running.get()) {
                        null
                    } else {
                        controlQueue.pollFirst()
                            ?: audioQueue.pollFirst()
                            ?: videoQueue.pollFirst()
                    }
                } ?: break

                CastProtocol.writePacket(out, next)
                out.flush()
                bytesSentWindow.addAndGet((CastProtocol.HEADER_SIZE + next.payload.size).toLong())
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.w(TAG, "Writer disconnected: ${e.message}")
                notifyDisconnect("连接已断开：${e.message ?: "网络中断"}")
            }
        }
    }

    private fun runReaderLoop(input: DataInputStream) {
        try {
            while (running.get()) {
                val packet = CastProtocol.readPacket(input)
                when (packet.type) {
                    CastProtocol.TYPE_REQUEST_KEYFRAME -> {
                        onNeedKeyframe()
                    }
                    CastProtocol.TYPE_PING -> {
                        sendControl(CastPacket(CastProtocol.TYPE_PONG, payload = packet.payload))
                    }
                    CastProtocol.TYPE_PONG -> {
                        val sentMs = CastProtocol.decodeLongPayload(packet.payload)
                        if (sentMs > 0L) {
                            val rtt = (System.currentTimeMillis() - sentMs).coerceAtLeast(0L)
                            onRttUpdated(rtt)
                        }
                    }
                    CastProtocol.TYPE_STOP -> {
                        notifyDisconnect("投影仪端已结束投屏")
                        break
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.w(TAG, "Reader disconnected: ${e.message}")
                notifyDisconnect("与投影仪连接断开")
            }
        }
    }

    private fun runPingLoop() {
        while (running.get()) {
            try {
                Thread.sleep(2000)
                if (!running.get()) break
                val payload = CastProtocol.encodeLongPayload(System.currentTimeMillis())
                sendControl(CastPacket(CastProtocol.TYPE_PING, payload = payload))
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun notifyDisconnect(reason: String?) {
        if (running.compareAndSet(true, false)) {
            wakeWriter()
            runCatching { socket?.close() }
            onDisconnected(reason)
        }
    }

    fun close(sendStopPacket: Boolean = true) {
        val wasRunning = running.getAndSet(false)
        val sockToClose = socket
        socket = null
        wakeWriter()
        pingThread?.interrupt()
        writerThread = null
        readerThread = null
        pingThread = null

        if (sockToClose != null) {
            if (wasRunning && sendStopPacket) {
                Thread({
                    runCatching {
                        val out = DataOutputStream(sockToClose.getOutputStream())
                        CastProtocol.writePacket(out, CastPacket(CastProtocol.TYPE_STOP))
                        out.flush()
                    }
                    runCatching { sockToClose.close() }
                }, "ClearCast-TxClose").start()
            } else {
                runCatching { sockToClose.close() }
            }
        }
    }

    private fun wakeWriter() {
        queueLock.withLock {
            controlQueue.clear()
            audioQueue.clear()
            videoQueue.clear()
            queueNotEmpty.signalAll()
        }
    }

    companion object {
        private const val TAG = "StreamSenderClient"
        private const val SOCKET_SEND_BUF_BYTES = 512 * 1024
        private const val MAX_AUDIO_QUEUE = 20 // ~400ms max audio buffer
        private const val MAX_VIDEO_QUEUE = 6  // keep glass-to-glass lag ultra-low
    }
}
