package com.clearcast.lancast

import com.clearcast.lancast.protocol.AudioConfig
import com.clearcast.lancast.protocol.CastPacket
import com.clearcast.lancast.protocol.CastProtocol
import com.clearcast.lancast.protocol.DiscoveredReceiver
import com.clearcast.lancast.protocol.DiscoveryCodec
import com.clearcast.lancast.protocol.ResolutionPlanner
import com.clearcast.lancast.protocol.VideoConfig
import com.clearcast.lancast.receiver.AnnexBParser
import com.clearcast.lancast.sender.AudioCaptureEngine
import com.clearcast.lancast.util.NetworkUtils
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CastProtocolTest {

    @Test
    fun packetRoundTripPreservesHeaderFlagsPtsAndPayload() {
        val payload = ByteArray(1024) { (it * 31).toByte() }
        val original = CastPacket(
            type = CastProtocol.TYPE_VIDEO_FRAME,
            flags = CastProtocol.FLAG_KEY_FRAME,
            ptsUs = 123_456_789L,
            payload = payload
        )

        val baos = ByteArrayOutputStream()
        CastProtocol.writePacket(DataOutputStream(baos), original)

        val decoded = CastProtocol.readPacket(DataInputStream(ByteArrayInputStream(baos.toByteArray())))
        assertEquals(original, decoded)
        assertTrue(decoded.isKeyFrame)
        assertFalse(decoded.isCodecConfig)
    }

    @Test
    fun videoAndAudioConfigRoundTrip() {
        val fakeCsd = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte())
        val vCfg = VideoConfig(CastProtocol.CODEC_H264, 1920, 1200, 30, fakeCsd)
        val vDecoded = CastProtocol.decodeVideoConfig(CastProtocol.encodeVideoConfig(vCfg))
        assertEquals(vCfg, vDecoded)
        assertEquals("video/avc", vDecoded.mimeType)

        val aCfg = AudioConfig(48000, 2, 16, CastProtocol.AUDIO_ENCODING_PCM_16BIT)
        val aDecoded = CastProtocol.decodeAudioConfig(CastProtocol.encodeAudioConfig(aCfg))
        assertEquals(aCfg, aDecoded)
    }

    @Test
    fun annexBSplitsH264SpsAndPpsCleanly() {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x64, 0x00, 0x28, 0xAC.toByte())
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xEE.toByte(), 0x3C, 0x80.toByte())
        val combined = sps + pps

        val split = AnnexBParser.splitH264SpsPps(combined)
        assertArrayEquals(sps, split.sps)
        assertArrayEquals(pps, split.pps)
    }

    @Test
    fun resolutionPlannerAlignsTo16AndPreservesOrientation() {
        // Xiaomi Pad 6/7 landscape (2880x1800 = 16:10) targeting 1080P class preset on 1920x1200 XGIMI
        val land1080 = ResolutionPlanner.computeTargetSize(2880, 1800, 1920, 1920, 1200)
        assertEquals(1920, land1080.width)
        assertEquals(1200, land1080.height)
        assertEquals(0, land1080.width % 16)
        assertEquals(0, land1080.height % 16)

        // Xiaomi Pad rotated portrait (1800x2880) on 1920x1080 XGIMI
        val port1080 = ResolutionPlanner.computeTargetSize(1800, 2880, 1920, 1920, 1080)
        assertTrue(port1080.height > port1080.width)
        assertTrue(port1080.height <= 1920)
        assertTrue(port1080.width <= 1080)
        assertEquals(0, port1080.width % 16)
        assertEquals(0, port1080.height % 16)

        // 2K preset on 2560x1600 capable receiver
        val land2k = ResolutionPlanner.computeTargetSize(2560, 1600, 2560, 2560, 1600)
        assertEquals(2560, land2k.width)
        assertEquals(1600, land2k.height)
    }

    @Test
    fun networkTargetResolutionSupportsIpCodeAndShorthand() {
        val codes = mapOf("4821" to "192.168.31.88")
        assertEquals("192.168.31.88", NetworkUtils.resolveTargetIp("4821", codes, "192.168.31.10"))
        assertEquals("192.168.31.99", NetworkUtils.resolveTargetIp("192.168.31.99", codes, "192.168.31.10"))
        assertEquals("192.168.31.99", NetworkUtils.resolveTargetIp("192.168.31.99:53515", codes, "192.168.31.10"))
        assertEquals("192.168.31.77", NetworkUtils.resolveTargetIp(".77", codes, "192.168.31.10"))
        assertNull(NetworkUtils.resolveTargetIp("999.1.2.3", codes, "192.168.31.10"))
        assertNull(NetworkUtils.resolveTargetIp("", codes, "192.168.31.10"))
    }

    @Test
    fun monoToStereoPcm16UpmixIsBitExact() {
        val monoBuf = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
        monoBuf.putShort(1000)
        monoBuf.putShort(-2000)
        monoBuf.putShort(32767)
        val stereo = AudioCaptureEngine.upmixMonoToStereoPcm16(monoBuf.array(), 6)
        assertEquals(12, stereo.size)

        val out = ByteBuffer.wrap(stereo).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1000.toShort(), out.short)
        assertEquals(1000.toShort(), out.short)
        assertEquals((-2000).toShort(), out.short)
        assertEquals((-2000).toShort(), out.short)
        assertEquals(32767.toShort(), out.short)
        assertEquals(32767.toShort(), out.short)
    }

    @Test
    fun pcmLevelMeterDetectsSilenceAndSignal() {
        val silence = ByteArray(CastProtocol.AUDIO_FRAME_BYTES)
        assertEquals(0, AudioCaptureEngine.computePcm16Level(silence))

        val loud = ByteBuffer.allocate(CastProtocol.AUDIO_FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until CastProtocol.AUDIO_FRAME_BYTES / 2) {
            loud.putShort(if (i % 2 == 0) 6000 else -6000)
        }
        val level = AudioCaptureEngine.computePcm16Level(loud.array())
        assertTrue("Expected audible level > 20, got $level", level > 20)
    }

    @Test
    fun castCodeGenerationIsStable4Digits() {
        val code1 = ResolutionPlanner.generateCastCode("192.168.1.88")
        val code2 = ResolutionPlanner.generateCastCode("192.168.1.88")
        assertEquals(4, code1.length)
        assertEquals(code1, code2)
        assertNotNull(code1.toIntOrNull())
    }

    @Test
    fun discoveryCodecRoundTripsProbeAndAnnounce() {
        val probeBytes = DiscoveryCodec.buildProbe()
        val parsedProbe = DiscoveryCodec.parseMessage(probeBytes, probeBytes.size, "192.168.1.20")
        assertTrue(parsedProbe is DiscoveryCodec.ParsedDiscovery.Probe)
        assertEquals("192.168.1.20", (parsedProbe as DiscoveryCodec.ParsedDiscovery.Probe).fromIp)

        val rx = DiscoveredReceiver(
            id = "xgimi-001",
            name = "极米投影仪",
            ip = "192.168.1.88",
            port = CastProtocol.STREAM_PORT,
            castCode = "4821",
            busy = false,
            codecs = listOf("video/avc", "video/hevc"),
            maxWidth = 2560,
            maxHeight = 1600
        )
        val announceBytes = DiscoveryCodec.buildAnnounce(rx)
        val parsedAnnounce = DiscoveryCodec.parseMessage(announceBytes, announceBytes.size, "192.168.1.88")
        assertTrue(parsedAnnounce is DiscoveryCodec.ParsedDiscovery.Announce)
        val decoded = (parsedAnnounce as DiscoveryCodec.ParsedDiscovery.Announce).receiver
        assertEquals("xgimi-001", decoded.id)
        assertEquals("极米投影仪", decoded.name)
        assertEquals("192.168.1.88", decoded.ip)
        assertEquals("4821", decoded.castCode)
        assertEquals(listOf("video/avc", "video/hevc"), decoded.codecs)
        assertEquals(2560, decoded.maxWidth)
    }
}
