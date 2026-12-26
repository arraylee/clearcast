package com.clearcast.lancast.sender

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import com.clearcast.lancast.protocol.CastProtocol
import com.clearcast.lancast.protocol.QualityPreset
import com.clearcast.lancast.protocol.VideoConfig
import com.clearcast.lancast.util.CodecCapabilities
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Zero-copy hardware screen encoder:
 *   MediaProjection -> VirtualDisplay -> Surface -> MediaCodec (H.264 / H.265)
 *
 * Uses VirtualDisplay.resize() + setSurface() on rotation to stay 100% compliant
 * with Android 14 / Android 15 (Xiaomi HyperOS) MediaProjection single-use rules.
 */
class ScreenVideoEncoder(
    private val mediaProjection: MediaProjection,
    private val preset: QualityPreset,
    private val receiverCodecs: List<String>,
    private val onVideoConfig: (VideoConfig) -> Unit,
    private val onEncodedFrame: (data: ByteArray, ptsUs: Long, isKeyFrame: Boolean) -> Unit,
    private val onFatalError: (String) -> Unit
) {
    private val lock = Any()
    private val running = AtomicBoolean(false)

    private var virtualDisplay: VirtualDisplay? = null
    private var mediaCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var drainThread: Thread? = null

    @Volatile
    var currentWidth: Int = 0
        private set

    @Volatile
    var currentHeight: Int = 0
        private set

    @Volatile
    var activeMime: String = MediaFormat.MIMETYPE_VIDEO_AVC
        private set

    val encodedFrameCounter = AtomicInteger(0)

    fun start(width: Int, height: Int, dpi: Int) {
        synchronized(lock) {
            if (running.get()) return
            running.set(true)
            val chosenMime = chooseCodecMime()
            startEncoderLocked(width, height, dpi, chosenMime, createVirtualDisplay = true)
        }
    }

    fun reconfigure(newWidth: Int, newHeight: Int, dpi: Int) {
        synchronized(lock) {
            if (!running.get()) return
            if (newWidth == currentWidth && newHeight == currentHeight) return
            Log.i(TAG, "Reconfiguring video encoder: ${currentWidth}x${currentHeight} -> ${newWidth}x${newHeight}")

            // Detach VirtualDisplay surface cleanly BEFORE releasing old codec
            runCatching { virtualDisplay?.surface = null }
            stopCodecOnlyLocked()

            val chosenMime = chooseCodecMime()
            startEncoderLocked(newWidth, newHeight, dpi, chosenMime, createVirtualDisplay = false)
        }
    }

    fun requestKeyFrame() {
        synchronized(lock) {
            val codec = mediaCodec ?: return
            runCatching {
                val params = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
                codec.setParameters(params)
            }
        }
    }

    private fun chooseCodecMime(): String {
        val wantHevc = preset.preferHevc &&
            receiverCodecs.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) } &&
            CodecCapabilities.supportsHardwareEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC)
        return if (wantHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
    }

    private fun startEncoderLocked(
        width: Int,
        height: Int,
        dpi: Int,
        preferredMime: String,
        createVirtualDisplay: Boolean
    ) {
        var mime = preferredMime
        var codec: MediaCodec? = null

        try {
            codec = createAndConfigureCodec(mime, width, height)
        } catch (e: Exception) {
            Log.w(TAG, "Failed configuring $mime (${width}x${height}): ${e.message}, falling back to H.264")
            runCatching { codec?.release() }
            mime = MediaFormat.MIMETYPE_VIDEO_AVC
            try {
                codec = createAndConfigureCodec(mime, width, height)
            } catch (e2: Exception) {
                runCatching { codec?.release() }
                running.set(false)
                onFatalError("视频编码器启动失败：${e2.message}")
                return
            }
        }

        val surface = codec.createInputSurface()
        codec.start()

        mediaCodec = codec
        inputSurface = surface
        currentWidth = width
        currentHeight = height
        activeMime = mime

        if (createVirtualDisplay || virtualDisplay == null) {
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "ClearCastDisplay",
                width,
                height,
                dpi.coerceIn(120, 640),
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )
        } else {
            virtualDisplay?.resize(width, height, dpi.coerceIn(120, 640))
            virtualDisplay?.surface = surface
        }

        val activeCodec = codec
        val activeW = width
        val activeH = height
        val activeCodecId = CastProtocol.mimeToCodecId(mime)
        drainThread = Thread({
            drainLoop(activeCodec, activeCodecId, activeW, activeH)
        }, "ClearCast-VideoEnc").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun createAndConfigureCodec(mime: String, width: Int, height: Int): MediaCodec {
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, preset.bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, preset.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            // Keep static PPT/PDF online-class slides refreshed cleanly without stalling decoder
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            // Prefer VBR for bursty slide clarity + crisp text edges
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
        }

        val codec = MediaCodec.createEncoderByType(mime)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            // Retry with minimal universally-supported keys (some HALs reject VBR/LOW_LATENCY)
            Log.w(TAG, "Strict encoder config failed for $mime, retrying baseline format: ${e.message}")
            val fallbackFormat = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, preset.bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, preset.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            }
            codec.reset()
            codec.configure(fallbackFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        return codec
    }

    private fun drainLoop(codec: MediaCodec, codecId: Byte, width: Int, height: Int) {
        val bufferInfo = MediaCodec.BufferInfo()
        var lastCsd: ByteArray? = null
        var configSent = false

        try {
            while (running.get()) {
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, 20_000L)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> continue
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val csd = extractCsdFromFormat(codec.outputFormat)
                        if (csd.isNotEmpty() && !(configSent && lastCsd != null && lastCsd!!.contentEquals(csd))) {
                            lastCsd = csd
                            onVideoConfig(VideoConfig(codecId, width, height, preset.fps, csd))
                            configSent = true
                        }
                    }
                    outIndex >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val data = ByteArray(bufferInfo.size)
                            outBuf.get(data)

                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                            if (isConfig) {
                                if (!(configSent && lastCsd != null && lastCsd!!.contentEquals(data))) {
                                    lastCsd = data
                                    onVideoConfig(VideoConfig(codecId, width, height, preset.fps, data))
                                    configSent = true
                                }
                            } else {
                                if (!configSent) {
                                    onVideoConfig(
                                        VideoConfig(
                                            codecId,
                                            width,
                                            height,
                                            preset.fps,
                                            lastCsd ?: ByteArray(0)
                                        )
                                    )
                                    configSent = true
                                }
                                encodedFrameCounter.incrementAndGet()
                                onEncodedFrame(data, bufferInfo.presentationTimeUs, isKey)
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get() && codec === mediaCodec) {
                Log.e(TAG, "Encoder drain error: ${e.message}")
            }
        }
    }

    private fun extractCsdFromFormat(format: MediaFormat): ByteArray {
        val csd0 = format.getByteBuffer("csd-0")
        val csd1 = format.getByteBuffer("csd-1")
        val bytes0 = csd0?.toByteArrayCopy() ?: ByteArray(0)
        val bytes1 = csd1?.toByteArrayCopy() ?: ByteArray(0)
        if (bytes1.isEmpty()) return bytes0
        val merged = ByteArray(bytes0.size + bytes1.size)
        System.arraycopy(bytes0, 0, merged, 0, bytes0.size)
        System.arraycopy(bytes1, 0, merged, bytes0.size, bytes1.size)
        return merged
    }

    private fun ByteBuffer.toByteArrayCopy(): ByteArray {
        val dup = duplicate()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        return arr
    }

    private fun stopCodecOnlyLocked() {
        val oldCodec = mediaCodec
        mediaCodec = null
        val oldThread = drainThread
        drainThread = null

        runCatching { oldCodec?.signalEndOfInputStream() }
        runCatching { oldThread?.interrupt() }
        runCatching { oldThread?.join(500) }
        runCatching { oldCodec?.stop() }
        runCatching { oldCodec?.release() }
        runCatching { inputSurface?.release() }
        inputSurface = null
    }

    fun stop() {
        synchronized(lock) {
            running.set(false)
            runCatching { virtualDisplay?.surface = null }
            stopCodecOnlyLocked()
            runCatching { virtualDisplay?.release() }
            virtualDisplay = null
        }
    }

    companion object {
        private const val TAG = "ScreenVideoEncoder"
    }
}
