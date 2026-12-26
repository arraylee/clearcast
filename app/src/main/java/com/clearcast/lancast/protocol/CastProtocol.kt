package com.clearcast.lancast.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Binary wire framing for ClearCast LAN mirroring (TCP port 53515).
 *
 * Header layout (16 bytes, big-endian):
 *   [0..1]   magic   : 0x43, 0x43 ("CC")
 *   [2]      type    : PacketType
 *   [3]      flags   : bitmask (KEY_FRAME, CODEC_CONFIG, etc.)
 *   [4..11]  ptsUs   : 64-bit presentation timestamp in microseconds
 *   [12..15] length  : 32-bit unsigned-ish payload size (0 .. MAX_PAYLOAD_BYTES)
 *   [16..]   payload : length bytes
 */
object CastProtocol {
    const val PROTOCOL_VERSION = 1
    const val DISCOVERY_PORT = 53514
    const val STREAM_PORT = 53515
    const val DISCOVERY_MAGIC = "CLRCST1|"

    const val MAGIC_0: Byte = 0x43 // 'C'
    const val MAGIC_1: Byte = 0x43 // 'C'
    const val HEADER_SIZE = 16
    const val MAX_PAYLOAD_BYTES = 8 * 1024 * 1024 // 8 MiB safety cap

    const val TYPE_HELLO: Byte = 0x01
    const val TYPE_WELCOME: Byte = 0x02
    const val TYPE_VIDEO_CONFIG: Byte = 0x03
    const val TYPE_VIDEO_FRAME: Byte = 0x04
    const val TYPE_AUDIO_CONFIG: Byte = 0x05
    const val TYPE_AUDIO_FRAME: Byte = 0x06
    const val TYPE_REQUEST_KEYFRAME: Byte = 0x07
    const val TYPE_PING: Byte = 0x08
    const val TYPE_PONG: Byte = 0x09
    const val TYPE_STOP: Byte = 0x0A

    const val FLAG_KEY_FRAME: Byte = 0x01
    const val FLAG_CODEC_CONFIG: Byte = 0x02

    const val CODEC_H264: Byte = 0x01
    const val CODEC_HEVC: Byte = 0x02

    const val AUDIO_ENCODING_PCM_16BIT: Byte = 0x01
    const val AUDIO_SAMPLE_RATE = 48000
    const val AUDIO_CHANNELS = 2
    const val AUDIO_BITS_PER_SAMPLE = 16
    const val AUDIO_FRAME_MS = 20
    // 48000 * 2 ch * 2 bytes * 20ms / 1000 = 3840 bytes per 20ms frame (1.536 Mbps lossless PCM)
    const val AUDIO_FRAME_BYTES =
        AUDIO_SAMPLE_RATE * AUDIO_CHANNELS * (AUDIO_BITS_PER_SAMPLE / 8) * AUDIO_FRAME_MS / 1000

    fun codecIdToMime(codecId: Byte): String = when (codecId) {
        CODEC_HEVC -> "video/hevc"
        else -> "video/avc"
    }

    fun mimeToCodecId(mime: String): Byte = when (mime.lowercase()) {
        "video/hevc" -> CODEC_HEVC
        else -> CODEC_H264
    }

    @Throws(IOException::class)
    fun writePacket(out: DataOutputStream, packet: CastPacket) {
        if (packet.payload.size > MAX_PAYLOAD_BYTES) {
            throw IOException("Payload too large: ${packet.payload.size}")
        }
        val header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        header.put(MAGIC_0)
        header.put(MAGIC_1)
        header.put(packet.type)
        header.put(packet.flags)
        header.putLong(packet.ptsUs)
        header.putInt(packet.payload.size)
        out.write(header.array())
        if (packet.payload.isNotEmpty()) {
            out.write(packet.payload)
        }
    }

    @Throws(IOException::class)
    fun readPacket(input: DataInputStream): CastPacket {
        val headerBytes = ByteArray(HEADER_SIZE)
        try {
            input.readFully(headerBytes)
        } catch (e: EOFException) {
            throw e
        }
        val header = ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN)
        val m0 = header.get()
        val m1 = header.get()
        if (m0 != MAGIC_0 || m1 != MAGIC_1) {
            throw IOException("Invalid ClearCast packet magic: 0x%02x 0x%02x".format(m0, m1))
        }
        val type = header.get()
        val flags = header.get()
        val ptsUs = header.long
        val length = header.int
        if (length < 0 || length > MAX_PAYLOAD_BYTES) {
            throw IOException("Invalid ClearCast payload length: $length")
        }
        val payload = if (length == 0) ByteArray(0) else ByteArray(length).also { input.readFully(it) }
        return CastPacket(type, flags, ptsUs, payload)
    }

    fun encodeVideoConfig(config: VideoConfig): ByteArray {
        val buf = ByteBuffer.allocate(7 + config.csd.size).order(ByteOrder.BIG_ENDIAN)
        buf.put(config.codecId)
        buf.putShort(config.width.toShort())
        buf.putShort(config.height.toShort())
        buf.putShort(config.fps.toShort())
        if (config.csd.isNotEmpty()) {
            buf.put(config.csd)
        }
        return buf.array()
    }

    fun decodeVideoConfig(payload: ByteArray): VideoConfig {
        if (payload.size < 7) {
            throw IOException("VIDEO_CONFIG payload too short: ${payload.size}")
        }
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val codecId = buf.get()
        val width = buf.short.toInt() and 0xFFFF
        val height = buf.short.toInt() and 0xFFFF
        val fps = buf.short.toInt() and 0xFFFF
        val csd = ByteArray(payload.size - 7)
        if (csd.isNotEmpty()) {
            buf.get(csd)
        }
        return VideoConfig(codecId, width, height, fps, csd)
    }

    fun encodeAudioConfig(config: AudioConfig): ByteArray {
        val buf = ByteBuffer.allocate(7).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(config.sampleRate)
        buf.put(config.channels.toByte())
        buf.put(config.bitsPerSample.toByte())
        buf.put(config.encoding)
        return buf.array()
    }

    fun decodeAudioConfig(payload: ByteArray): AudioConfig {
        if (payload.size < 7) {
            throw IOException("AUDIO_CONFIG payload too short: ${payload.size}")
        }
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val sampleRate = buf.int
        val channels = buf.get().toInt() and 0xFF
        val bitsPerSample = buf.get().toInt() and 0xFF
        val encoding = buf.get()
        return AudioConfig(sampleRate, channels, bitsPerSample, encoding)
    }

    fun encodeLongPayload(value: Long): ByteArray {
        return ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(value).array()
    }

    fun decodeLongPayload(payload: ByteArray): Long {
        if (payload.size < 8) return 0L
        return ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).long
    }
}

data class CastPacket(
    val type: Byte,
    val flags: Byte = 0,
    val ptsUs: Long = 0L,
    val payload: ByteArray = ByteArray(0)
) {
    val isKeyFrame: Boolean
        get() = (flags.toInt() and CastProtocol.FLAG_KEY_FRAME.toInt()) != 0

    val isCodecConfig: Boolean
        get() = (flags.toInt() and CastProtocol.FLAG_CODEC_CONFIG.toInt()) != 0

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CastPacket) return false
        return type == other.type &&
            flags == other.flags &&
            ptsUs == other.ptsUs &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = type.toInt()
        result = 31 * result + flags.toInt()
        result = 31 * result + ptsUs.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

data class VideoConfig(
    val codecId: Byte,
    val width: Int,
    val height: Int,
    val fps: Int,
    val csd: ByteArray
) {
    val mimeType: String get() = CastProtocol.codecIdToMime(codecId)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VideoConfig) return false
        return codecId == other.codecId &&
            width == other.width &&
            height == other.height &&
            fps == other.fps &&
            csd.contentEquals(other.csd)
    }

    override fun hashCode(): Int {
        var result = codecId.toInt()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + fps
        result = 31 * result + csd.contentHashCode()
        return result
    }
}

data class AudioConfig(
    val sampleRate: Int = CastProtocol.AUDIO_SAMPLE_RATE,
    val channels: Int = CastProtocol.AUDIO_CHANNELS,
    val bitsPerSample: Int = CastProtocol.AUDIO_BITS_PER_SAMPLE,
    val encoding: Byte = CastProtocol.AUDIO_ENCODING_PCM_16BIT
)
