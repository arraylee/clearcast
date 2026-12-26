package com.clearcast.lancast.receiver

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import com.clearcast.lancast.protocol.AudioConfig
import com.clearcast.lancast.protocol.CastProtocol
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bit-exact lossless 48 kHz / 16-bit Stereo PCM player with adaptive low-latency jitter queue.
 */
class LosslessAudioPlayer {
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val frameQueue = LinkedBlockingQueue<ByteArray>()

    private var audioTrack: AudioTrack? = null
    private var playThread: Thread? = null

    fun configure(config: AudioConfig) {
        stop()
        if (config.encoding != CastProtocol.AUDIO_ENCODING_PCM_16BIT) {
            Log.w(TAG, "Unsupported audio encoding: ${config.encoding}")
            return
        }

        val sampleRate = config.sampleRate.coerceIn(16000, 96000)
        val channelOut = if (config.channels == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }

        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            channelOut,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CastProtocol.AUDIO_FRAME_BYTES * 2)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelOut)
            .build()

        val track = try {
            val builder = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            builder.build()
        } catch (e: Exception) {
            Log.w(TAG, "Low-latency AudioTrack build failed, retrying default: ${e.message}")
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            Log.e(TAG, "AudioTrack failed to initialize")
            runCatching { track.release() }
            return
        }

        audioTrack = track
        frameQueue.clear()
        running.set(true)
        playThread = Thread({ playbackLoop(track) }, "ClearCast-AudioPlay").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun enqueuePcm(pcmData: ByteArray) {
        if (!running.get() || pcmData.isEmpty()) return
        // Adaptive anti-drift cap: if burst queues > 160ms (8 frames), trim oldest to ~60ms (3 frames)
        if (frameQueue.size >= MAX_QUEUE_FRAMES) {
            while (frameQueue.size > TARGET_TRIM_FRAMES) {
                frameQueue.poll()
            }
        }
        frameQueue.offer(pcmData)
    }

    fun setMuted(isMuted: Boolean) {
        muted.set(isMuted)
        runCatching {
            audioTrack?.setVolume(if (isMuted) 0f else 1f)
        }
    }

    fun isMuted(): Boolean = muted.get()

    private fun playbackLoop(track: AudioTrack) {
        try {
            // Brief 40ms pre-buffer (2 frames) prevents startup click/underrun
            var waited = 0
            while (running.get() && frameQueue.size < PREBUFFER_FRAMES && waited < 20) {
                Thread.sleep(10)
                waited++
            }
            if (!running.get()) return

            track.setVolume(if (muted.get()) 0f else 1f)
            track.play()

            val silenceBuf = ByteArray(CastProtocol.AUDIO_FRAME_BYTES)

            while (running.get()) {
                val frame = frameQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (!running.get()) break
                val toWrite = if (muted.get()) {
                    if (frame.size <= silenceBuf.size) silenceBuf else ByteArray(frame.size)
                } else {
                    frame
                }
                track.write(toWrite, 0, frame.size, AudioTrack.WRITE_BLOCKING)
            }
        } catch (_: InterruptedException) {
            // normal stop
        } catch (e: Exception) {
            if (running.get()) {
                Log.w(TAG, "Audio playback error: ${e.message}")
            }
        } finally {
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    fun stop() {
        running.set(false)
        frameQueue.clear()
        playThread?.interrupt()
        runCatching { playThread?.join(350) }
        playThread = null
        audioTrack = null
    }

    companion object {
        private const val TAG = "LosslessAudioPlayer"
        private const val PREBUFFER_FRAMES = 2   // 40ms
        private const val TARGET_TRIM_FRAMES = 3 // 60ms
        private const val MAX_QUEUE_FRAMES = 8   // 160ms ceiling
    }
}
