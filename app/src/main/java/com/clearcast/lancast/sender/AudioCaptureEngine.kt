package com.clearcast.lancast.sender

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import com.clearcast.lancast.protocol.AudioConfig
import com.clearcast.lancast.protocol.AudioMode
import com.clearcast.lancast.protocol.CastProtocol
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.math.sqrt

/**
 * True bit-perfect lossless 48 kHz / 16-bit Stereo PCM audio capture engine.
 *
 * - SYSTEM_INTERNAL: Android 10+ AudioPlaybackCapture (clean system audio, zero ambient noise)
 * - MICROPHONE: Direct microphone capture (fallback for live-class apps that disable playback capture)
 * - MUTED: Disabled (user listens on Pad / headphones while projecting video)
 */
class AudioCaptureEngine(
    private val mediaProjection: MediaProjection,
    private val onAudioConfig: (AudioConfig) -> Unit,
    private val onPcmFrame: (pcmBytes: ByteArray, ptsUs: Long) -> Unit,
    private val onAudioTelemetry: (active: Boolean, level: Int, silentWarning: Boolean) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var captureThread: Thread? = null
    private var audioRecord: AudioRecord? = null

    @Volatile
    var currentMode: AudioMode = AudioMode.SYSTEM_INTERNAL
        private set

    fun start(mode: AudioMode) {
        stop()
        currentMode = mode
        if (mode == AudioMode.MUTED) {
            onAudioTelemetry(false, 0, false)
            return
        }

        val effectiveMode = if (mode == AudioMode.SYSTEM_INTERNAL && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            AudioMode.MICROPHONE
        } else {
            mode
        }
        currentMode = effectiveMode

        val pair = createAudioRecord(effectiveMode)
        if (pair == null) {
            Log.w(TAG, "Unable to initialize AudioRecord for mode=$effectiveMode")
            onAudioTelemetry(false, 0, true)
            return
        }

        val (record, isMonoInput) = pair
        audioRecord = record
        running.set(true)

        onAudioConfig(
            AudioConfig(
                sampleRate = CastProtocol.AUDIO_SAMPLE_RATE,
                channels = CastProtocol.AUDIO_CHANNELS,
                bitsPerSample = CastProtocol.AUDIO_BITS_PER_SAMPLE,
                encoding = CastProtocol.AUDIO_ENCODING_PCM_16BIT
            )
        )

        captureThread = Thread({
            captureLoop(record, isMonoInput, effectiveMode)
        }, "ClearCast-AudioCap").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(mode: AudioMode): Pair<AudioRecord, Boolean>? {
        val sampleRate = CastProtocol.AUDIO_SAMPLE_RATE

        if (mode == AudioMode.SYSTEM_INTERNAL && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return try {
                val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val audioFormat = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()

                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(CastProtocol.AUDIO_FRAME_BYTES * 2)

                val rec = AudioRecord.Builder()
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(minBuf * 2)
                    .setAudioPlaybackCaptureConfig(captureConfig)
                    .build()

                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    rec to false
                } else {
                    rec.release()
                    null
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed creating AudioPlaybackCapture: ${e.message}")
                null
            }
        }

        // Microphone mode: try stereo first, gracefully fall back to mono and upmix to stereo PCM
        for (channelMask in listOf(AudioFormat.CHANNEL_IN_STEREO, AudioFormat.CHANNEL_IN_MONO)) {
            val isMono = channelMask == AudioFormat.CHANNEL_IN_MONO
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) continue
            try {
                val rec = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    channelMask,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf.coerceAtLeast(CastProtocol.AUDIO_FRAME_BYTES * 2) * 2
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec to isMono
                } else {
                    rec.release()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Mic init failed for mask=$channelMask: ${e.message}")
            }
        }
        return null
    }

    private fun captureLoop(record: AudioRecord, isMonoInput: Boolean, mode: AudioMode) {
        val readChunkBytes = if (isMonoInput) {
            CastProtocol.AUDIO_FRAME_BYTES / 2
        } else {
            CastProtocol.AUDIO_FRAME_BYTES
        }
        val readBuf = ByteArray(readChunkBytes)
        var lastTelemetryMs = System.currentTimeMillis()
        var continuousSilentMs = 0L
        var peakLevelInWindow = 0

        try {
            record.startRecording()
            onAudioTelemetry(true, 0, false)

            while (running.get()) {
                val read = record.read(readBuf, 0, readBuf.size, AudioRecord.READ_BLOCKING)
                if (read <= 0) {
                    if (read < 0) {
                        Log.w(TAG, "AudioRecord.read returned $read")
                        break
                    }
                    continue
                }

                val stereoFrame = if (isMonoInput) {
                    upmixMonoToStereoPcm16(readBuf, read)
                } else if (read == readBuf.size) {
                    readBuf.copyOf()
                } else {
                    readBuf.copyOf(read)
                }

                val ptsUs = System.nanoTime() / 1000L
                onPcmFrame(stereoFrame, ptsUs)

                val level = computePcm16Level(stereoFrame)
                if (level > peakLevelInWindow) peakLevelInWindow = level

                val now = System.currentTimeMillis()
                val elapsed = now - lastTelemetryMs
                if (elapsed >= 500L) {
                    if (peakLevelInWindow <= 0) {
                        continuousSilentMs += elapsed
                    } else {
                        continuousSilentMs = 0L
                    }
                    val warnSilent = mode == AudioMode.SYSTEM_INTERNAL && continuousSilentMs >= 8000L
                    onAudioTelemetry(true, peakLevelInWindow, warnSilent)
                    peakLevelInWindow = 0
                    lastTelemetryMs = now
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.e(TAG, "Audio capture loop error: ${e.message}")
            }
        } finally {
            runCatching { record.stop() }
            runCatching { record.release() }
            onAudioTelemetry(false, 0, false)
        }
    }

    fun stop() {
        running.set(false)
        runCatching { audioRecord?.stop() }
        captureThread?.interrupt()
        runCatching { captureThread?.join(400) }
        captureThread = null
        audioRecord = null
    }

    companion object {
        private const val TAG = "AudioCaptureEngine"

        fun upmixMonoToStereoPcm16(monoBytes: ByteArray, length: Int): ByteArray {
            val samples = length / 2
            val stereo = ByteArray(samples * 4)
            var sIdx = 0
            var dIdx = 0
            while (sIdx + 1 < length) {
                val lo = monoBytes[sIdx]
                val hi = monoBytes[sIdx + 1]
                // Left sample
                stereo[dIdx] = lo
                stereo[dIdx + 1] = hi
                // Right sample
                stereo[dIdx + 2] = lo
                stereo[dIdx + 3] = hi
                sIdx += 2
                dIdx += 4
            }
            return stereo
        }

        fun computePcm16Level(pcmBytes: ByteArray): Int {
            if (pcmBytes.size < 2) return 0
            val buf = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
            val sampleCount = pcmBytes.size / 2
            var sumSq = 0.0
            var step = 0
            // Sample every 4th sample for ultra-low CPU overhead
            var counted = 0
            while (step < sampleCount) {
                val s = buf.getShort(step * 2).toDouble()
                sumSq += s * s
                counted++
                step += 4
            }
            if (counted == 0) return 0
            val rms = sqrt(sumSq / counted)
            if (rms < 8.0) return 0
            // Map RMS (8..16000) nicely to 1..100
            return min(100, ((rms / 12000.0) * 100.0).toInt().coerceAtLeast(1))
        }
    }
}
