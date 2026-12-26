package com.clearcast.lancast

import com.clearcast.lancast.protocol.AudioConfig
import com.clearcast.lancast.protocol.CastPacket
import com.clearcast.lancast.protocol.CastProtocol
import com.clearcast.lancast.protocol.HelloMessage
import com.clearcast.lancast.protocol.VideoConfig
import com.clearcast.lancast.protocol.WelcomeMessage
import com.clearcast.lancast.sender.StreamSenderClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class LoopbackStreamTest {

    @Test
    fun tcpHandshakeVideoAudioAndKeyframeRequestRoundTrip() {
        val server = ServerSocket(0)
        val port = server.localPort
        val keyframeRequested = CountDownLatch(1)
        val rttObserved = CountDownLatch(1)
        val audioReceived = AtomicBoolean(false)
        val videoReceived = AtomicInteger(0)
        val expectedPcm = ByteArray(CastProtocol.AUDIO_FRAME_BYTES) { (it and 0x7F).toByte() }
        val expectedVideo = byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22, 0x33)

        val serverThread = Thread {
            server.use { srv ->
                val sock = srv.accept()
                sock.use { s ->
                    val input = DataInputStream(s.getInputStream())
                    val out = DataOutputStream(s.getOutputStream())

                    val helloPkt = CastProtocol.readPacket(input)
                    assertEquals(CastProtocol.TYPE_HELLO, helloPkt.type)
                    val hello = HelloMessage.fromJsonBytes(helloPkt.payload)
                    assertEquals("小米平板", hello.senderName)

                    val welcome = WelcomeMessage(
                        receiverName = "客厅极米",
                        codecs = listOf("video/avc", "video/hevc"),
                        maxWidth = 2560,
                        maxHeight = 1600
                    )
                    CastProtocol.writePacket(out, CastPacket(CastProtocol.TYPE_WELCOME, payload = welcome.toJsonBytes()))
                    out.flush()

                    // Request a keyframe from sender to verify control reverse channel
                    CastProtocol.writePacket(out, CastPacket(CastProtocol.TYPE_REQUEST_KEYFRAME))
                    out.flush()

                    // Read until STOP
                    while (true) {
                        val pkt = CastProtocol.readPacket(input)
                        when (pkt.type) {
                            CastProtocol.TYPE_AUDIO_FRAME -> {
                                assertArrayEquals(expectedPcm, pkt.payload)
                                audioReceived.set(true)
                            }
                            CastProtocol.TYPE_VIDEO_FRAME -> {
                                assertArrayEquals(expectedVideo, pkt.payload)
                                assertTrue(pkt.isKeyFrame)
                                videoReceived.incrementAndGet()
                            }
                            CastProtocol.TYPE_PING -> {
                                CastProtocol.writePacket(out, CastPacket(CastProtocol.TYPE_PONG, payload = pkt.payload))
                                out.flush()
                            }
                            CastProtocol.TYPE_STOP -> break
                        }
                    }
                }
            }
        }
        serverThread.start()

        val client = StreamSenderClient(
            onNeedKeyframe = { keyframeRequested.countDown() },
            onRttUpdated = { rttObserved.countDown() },
            onDisconnected = {}
        )

        val welcome = client.connectAndHandshake(
            host = "127.0.0.1",
            port = port,
            hello = HelloMessage(senderName = "小米平板")
        )
        assertEquals("客厅极米", welcome.receiverName)
        assertEquals(2560, welcome.maxWidth)

        client.sendControl(
            CastPacket(
                CastProtocol.TYPE_VIDEO_CONFIG,
                CastProtocol.FLAG_CODEC_CONFIG,
                payload = CastProtocol.encodeVideoConfig(
                    VideoConfig(CastProtocol.CODEC_H264, 1920, 1200, 30, byteArrayOf(0, 0, 0, 1, 0x67))
                )
            )
        )
        client.sendControl(
            CastPacket(
                CastProtocol.TYPE_AUDIO_CONFIG,
                payload = CastProtocol.encodeAudioConfig(AudioConfig())
            )
        )
        client.sendAudioFrame(expectedPcm, 1000L)
        client.sendVideoFrame(expectedVideo, 2000L, isKeyFrame = true)
        client.sendControl(
            CastPacket(
                CastProtocol.TYPE_PING,
                payload = CastProtocol.encodeLongPayload(System.currentTimeMillis())
            )
        )

        assertTrue("Expected REQUEST_KEYFRAME callback", keyframeRequested.await(3, TimeUnit.SECONDS))
        assertTrue("Expected PONG RTT callback", rttObserved.await(3, TimeUnit.SECONDS))

        // Give writer thread brief moment to flush audio/video before STOP
        Thread.sleep(200)
        client.close(sendStopPacket = true)
        serverThread.join(3000)

        assertTrue("Lossless PCM frame should arrive bit-exact", audioReceived.get())
        assertEquals(1, videoReceived.get())
    }
}
