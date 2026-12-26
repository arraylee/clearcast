package com.clearcast.lancast.receiver

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import com.clearcast.lancast.protocol.CastProtocol
import com.clearcast.lancast.protocol.VideoConfig
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hardware-accelerated zero-copy MediaCodec video decoder rendering directly onto a SurfaceView.
 * Designed for XGIMI projectors (Android 8.0+ GMUI / Android TV) with instant frame presentation.
 */
class HardwareVideoDecoder(
    private val onVideoSizeChanged: (width: Int, height: Int, codecLabel: String) -> Unit,
    private val onRequestKeyframe: () -> Unit
) {
    private val lock = Any()
    private val running = AtomicBoolean(false)

    @Volatile
    private var outputSurface: Surface? = null

    @Volatile
    private var lastConfig: VideoConfig? = null

    private var mediaCodec: MediaCodec? = null
    private var drainThread: Thread? = null
    private var waitingForKeyFrame = true
    private var consecutiveErrors = 0

    val decodedFrameCounter = AtomicInteger(0)

    fun setSurface(surface: Surface?) {
        synchronized(lock) {
            if (surface != null && surface === outputSurface && surface.isValid && mediaCodec != null && running.get()) {
                return
            }
            outputSurface = surface
            if (surface == null || !surface.isValid) {
                releaseCodecLocked()
            } else {
                val cfg = lastConfig
                if (cfg != null) {
                    configureLocked(cfg, surface)
                    onRequestKeyframe()
                }
            }
        }
    }

    fun configure(config: VideoConfig) {
        synchronized(lock) {
            val sameConfig = lastConfig == config
            lastConfig = config
            val surface = outputSurface
            val codecLabel = if (config.codecId == CastProtocol.CODEC_HEVC) "H.265" else "H.264"
            onVideoSizeChanged(config.width, config.height, codecLabel)
            if (sameConfig && mediaCodec != null && running.get()) {
                return
            }
            if (surface != null && surface.isValid) {
                configureLocked(config, surface)
            }
        }
    }

    fun feedFrame(data: ByteArray, ptsUs: Long, isKeyFrame: Boolean) {
        synchronized(lock) {
            val codec = mediaCodec ?: return
            if (!running.get()) return

            if (waitingForKeyFrame) {
                if (!isKeyFrame) {
                    return
                }
                waitingForKeyFrame = false
            }

            try {
                val inputIndex = codec.dequeueInputBuffer(30_000L)
                if (inputIndex >= 0) {
                    val inputBuffer = codec.getInputBuffer(inputIndex) ?: return
                    inputBuffer.clear()
                    if (data.size > inputBuffer.capacity()) {
                        Log.w(TAG, "Frame size ${data.size} exceeds decoder buffer ${inputBuffer.capacity()}")
                        codec.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
                        waitingForKeyFrame = true
                        onRequestKeyframe()
                        return
                    }
                    inputBuffer.put(data)
                    val flags = if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    codec.queueInputBuffer(inputIndex, 0, data.size, ptsUs, flags)
                    consecutiveErrors = 0
                } else {
                    // Decoder input temporarily backed up; wait for next keyframe if persistent
                    if (!isKeyFrame) {
                        waitingForKeyFrame = true
                        onRequestKeyframe()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Decoder queueInputBuffer error: ${e.message}")
                consecutiveErrors++
                waitingForKeyFrame = true
                if (consecutiveErrors >= 3) {
                    val cfg = lastConfig
                    val surface = outputSurface
                    if (cfg != null && surface != null && surface.isValid) {
                        configureLocked(cfg, surface)
                    }
                    consecutiveErrors = 0
                }
                onRequestKeyframe()
            }
        }
    }

    private fun configureLocked(config: VideoConfig, surface: Surface) {
        releaseCodecLocked()
        if (config.width <= 0 || config.height <= 0) return

        val mime = config.mimeType
        val format = buildMediaFormat(config, mime, includeLowLatency = true)

        var codec: MediaCodec? = null
        try {
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, surface, null, 0)
        } catch (e: Exception) {
            Log.w(TAG, "Strict decoder configure failed for $mime, retrying minimal format: ${e.message}")
            runCatching { codec?.release() }
            try {
                codec = MediaCodec.createDecoderByType(mime)
                val fallback = buildMediaFormat(config, mime, includeLowLatency = false)
                codec.configure(fallback, surface, null, 0)
            } catch (e2: Exception) {
                Log.e(TAG, "Decoder configure failed completely: ${e2.message}")
                runCatching { codec?.release() }
                return
            }
        }

        codec.start()
        mediaCodec = codec
        waitingForKeyFrame = true
        consecutiveErrors = 0
        running.set(true)

        val activeCodec = codec
        drainThread = Thread({
            drainOutputLoop(activeCodec)
        }, "ClearCast-VideoDec").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun buildMediaFormat(
        config: VideoConfig,
        mime: String,
        includeLowLatency: Boolean
    ): MediaFormat {
        val format = MediaFormat.createVideoFormat(mime, config.width, config.height)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, config.width * config.height)
        if (includeLowLatency) {
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }
        if (config.csd.isNotEmpty()) {
            if (config.codecId == CastProtocol.CODEC_H264) {
                val split = AnnexBParser.splitH264SpsPps(config.csd)
                if (split.sps != null && split.pps != null) {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(split.sps))
                    format.setByteBuffer("csd-1", ByteBuffer.wrap(split.pps))
                } else {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(config.csd))
                }
            } else {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(config.csd))
            }
        }
        return format
    }

    private fun drainOutputLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running.get() && codec === mediaCodec) {
                val outIndex = codec.dequeueOutputBuffer(info, 20_000L)
                when {
                    outIndex >= 0 -> {
                        // Present immediately on next VSync for minimum latency
                        codec.releaseOutputBuffer(outIndex, true)
                        decodedFrameCounter.incrementAndGet()
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        Log.i(TAG, "Decoder output format: $outFmt")
                    }
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> continue
                }
            }
        } catch (e: Exception) {
            if (running.get() && codec === mediaCodec) {
                Log.w(TAG, "Decoder drain error: ${e.message}")
            }
        }
    }

    fun resetSession() {
        synchronized(lock) {
            lastConfig = null
            releaseCodecLocked()
        }
    }

    private fun releaseCodecLocked() {
        running.set(false)
        val oldCodec = mediaCodec
        mediaCodec = null
        val oldThread = drainThread
        drainThread = null

        runCatching { oldThread?.interrupt() }
        runCatching { oldThread?.join(350) }
        runCatching { oldCodec?.stop() }
        runCatching { oldCodec?.release() }
        waitingForKeyFrame = true
    }

    fun release() {
        synchronized(lock) {
            lastConfig = null
            outputSurface = null
            releaseCodecLocked()
        }
    }

    companion object {
        private const val TAG = "HardwareVideoDecoder"
    }
}
