package com.clearcast.lancast.receiver

import android.util.Log
import com.clearcast.lancast.protocol.CastPacket
import com.clearcast.lancast.protocol.CastProtocol
import com.clearcast.lancast.protocol.HelloMessage
import com.clearcast.lancast.protocol.WelcomeMessage
import com.clearcast.lancast.util.CodecCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class ReceiverUiState(
    val streaming: Boolean = false,
    val senderName: String = "",
    val senderIp: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val codecLabel: String = "H.264",
    val actualFps: Int = 0,
    val actualBitrateMbps: Float = 0f,
    val audioSampleRate: Int = 0,
    val audioMuted: Boolean = false
)

/**
 * TCP Receiver Server listening on port 53515 (XGIMI projector side).
 */
class CastReceiverServer(
    private val receiverNameProvider: () -> String,
    val videoDecoder: HardwareVideoDecoder,
    val audioPlayer: LosslessAudioPlayer,
    private val onMirrorClientConnected: () -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private val writeLock = Any()
    private val sessionLock = Any()

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile
    private var activeClientSocket: Socket? = null

    @Volatile
    private var activeClientOut: DataOutputStream? = null

    private var activeClientThread: Thread? = null

    private var statsExecutor: ScheduledExecutorService? = null
    private val controlExecutor = Executors.newSingleThreadExecutor()
    private val bytesReceivedWindow = AtomicLong(0L)

    private val _state = MutableStateFlow(ReceiverUiState())
    val state: StateFlow<ReceiverUiState> = _state.asStateFlow()

    val isBusy: Boolean get() = _state.value.streaming

    fun start(port: Int = CastProtocol.STREAM_PORT) {
        if (!running.compareAndSet(false, true)) return

        acceptThread = Thread({
            runAcceptLoop(port)
        }, "ClearCast-RxServer").apply {
            start()
        }

        statsExecutor = Executors.newSingleThreadScheduledExecutor().also { exec ->
            exec.scheduleAtFixedRate({
                if (!_state.value.streaming) return@scheduleAtFixedRate
                val fps = videoDecoder.decodedFrameCounter.getAndSet(0)
                val bytes = bytesReceivedWindow.getAndSet(0L)
                val mbps = (bytes * 8f) / 1_000_000f
                _state.value = _state.value.copy(
                    actualFps = fps,
                    actualBitrateMbps = mbps
                )
            }, 1, 1, TimeUnit.SECONDS)
        }
    }

    private fun runAcceptLoop(port: Int) {
        try {
            val srv = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
            serverSocket = srv
            Log.i(TAG, "Receiver TCP server listening on port $port")

            while (running.get()) {
                val client = srv.accept()
                Log.i(TAG, "Incoming cast connection from ${client.inetAddress?.hostAddress}")

                // Immediately preempt any stale or previous client on a dedicated worker thread
                synchronized(sessionLock) {
                    closeActiveClient(sendStop = false)
                    audioPlayer.stop()
                    videoDecoder.resetSession()
                    activeClientSocket = client
                    activeClientThread = Thread({
                        handleClientBlocking(client)
                    }, "ClearCast-RxClient").apply {
                        priority = Thread.MAX_PRIORITY
                        start()
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.e(TAG, "Receiver accept loop ended: ${e.message}")
            }
        }
    }

    private fun handleClientBlocking(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.receiveBufferSize = 2 * 1024 * 1024
            socket.soTimeout = 10_000

            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 128 * 1024))
            val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 16 * 1024))

            synchronized(sessionLock) {
                if (activeClientSocket !== socket) return
                activeClientOut = out
            }

            // Handshake: expect HELLO, respond with WELCOME
            val helloPacket = CastProtocol.readPacket(input)
            if (helloPacket.type != CastProtocol.TYPE_HELLO) {
                Log.w(TAG, "Expected HELLO, got ${helloPacket.type}")
                return
            }
            val hello = HelloMessage.fromJsonBytes(helloPacket.payload)
            val caps = CodecCapabilities.queryReceiverCapabilities()
            val welcome = WelcomeMessage(
                receiverName = receiverNameProvider(),
                codecs = caps.supportedCodecs,
                maxWidth = caps.maxWidth,
                maxHeight = caps.maxHeight
            )
            sendPacketToClient(CastPacket(CastProtocol.TYPE_WELCOME, payload = welcome.toJsonBytes()))
            onMirrorClientConnected()

            videoDecoder.decodedFrameCounter.set(0)
            bytesReceivedWindow.set(0L)
            _state.value = ReceiverUiState(
                streaming = true,
                senderName = hello.senderName,
                senderIp = socket.inetAddress?.hostAddress.orEmpty(),
                audioMuted = audioPlayer.isMuted()
            )

            while (running.get() && activeClientSocket === socket) {
                val packet = CastProtocol.readPacket(input)
                bytesReceivedWindow.addAndGet((CastProtocol.HEADER_SIZE + packet.payload.size).toLong())
                when (packet.type) {
                    CastProtocol.TYPE_VIDEO_CONFIG -> {
                        val cfg = CastProtocol.decodeVideoConfig(packet.payload)
                        val codecLabel = if (cfg.codecId == CastProtocol.CODEC_HEVC) "H.265" else "H.264"
                        _state.value = _state.value.copy(
                            width = cfg.width,
                            height = cfg.height,
                            codecLabel = codecLabel
                        )
                        videoDecoder.configure(cfg)
                    }
                    CastProtocol.TYPE_VIDEO_FRAME -> {
                        videoDecoder.feedFrame(packet.payload, packet.ptsUs, packet.isKeyFrame)
                    }
                    CastProtocol.TYPE_AUDIO_CONFIG -> {
                        val cfg = CastProtocol.decodeAudioConfig(packet.payload)
                        _state.value = _state.value.copy(audioSampleRate = cfg.sampleRate)
                        audioPlayer.configure(cfg)
                    }
                    CastProtocol.TYPE_AUDIO_FRAME -> {
                        audioPlayer.enqueuePcm(packet.payload)
                    }
                    CastProtocol.TYPE_PING -> {
                        sendPacketToClient(CastPacket(CastProtocol.TYPE_PONG, payload = packet.payload))
                    }
                    CastProtocol.TYPE_STOP -> {
                        Log.i(TAG, "Sender requested clean stop")
                        break
                    }
                }
            }
        } catch (e: Exception) {
            Log.i(TAG, "Client session ended: ${e.message}")
        } finally {
            synchronized(sessionLock) {
                if (activeClientSocket === socket) {
                    audioPlayer.stop()
                    videoDecoder.resetSession()
                    activeClientSocket = null
                    activeClientOut = null
                    _state.value = ReceiverUiState(streaming = false, audioMuted = audioPlayer.isMuted())
                }
            }
            runCatching { socket.close() }
        }
    }

    fun requestKeyframe() {
        controlExecutor.execute {
            sendPacketToClient(CastPacket(CastProtocol.TYPE_REQUEST_KEYFRAME))
        }
    }

    fun toggleMute(): Boolean {
        val next = !audioPlayer.isMuted()
        audioPlayer.setMuted(next)
        _state.value = _state.value.copy(audioMuted = next)
        return next
    }

    fun disconnectClient() {
        controlExecutor.execute {
            synchronized(sessionLock) {
                closeActiveClient(sendStop = true)
                audioPlayer.stop()
                videoDecoder.resetSession()
                _state.value = ReceiverUiState(streaming = false, audioMuted = audioPlayer.isMuted())
            }
        }
    }

    private fun sendPacketToClient(packet: CastPacket) {
        synchronized(writeLock) {
            val out = activeClientOut ?: return
            runCatching {
                CastProtocol.writePacket(out, packet)
                out.flush()
            }
        }
    }

    private fun closeActiveClient(sendStop: Boolean) {
        if (sendStop) {
            sendPacketToClient(CastPacket(CastProtocol.TYPE_STOP))
        }
        val sock = activeClientSocket
        activeClientSocket = null
        activeClientOut = null
        runCatching { sock?.close() }
    }

    fun stop() {
        running.set(false)
        statsExecutor?.shutdownNow()
        statsExecutor = null
        val sockToClose = synchronized(sessionLock) {
            val s = activeClientSocket
            activeClientSocket = null
            activeClientOut = null
            s
        }
        runCatching {
            controlExecutor.execute {
                runCatching {
                    sockToClose?.getOutputStream()?.let { rawOut ->
                        val out = DataOutputStream(rawOut)
                        CastProtocol.writePacket(out, CastPacket(CastProtocol.TYPE_STOP))
                        out.flush()
                    }
                }
                runCatching { sockToClose?.close() }
            }
        }
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        audioPlayer.stop()
        videoDecoder.release()
        controlExecutor.shutdown()
    }

    companion object {
        private const val TAG = "CastReceiverServer"
    }
}
