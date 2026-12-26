package com.clearcast.lancast.dlna

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class DlnaPlaybackState(
    val active: Boolean = false,
    val title: String = "",
    val uri: String = "",
    val metadata: String = "",
    val transportState: String = "STOPPED", // STOPPED, TRANSITIONING, PLAYING, PAUSED_PLAYBACK
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val buffering: Boolean = false,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val errorMessage: String? = null
)

/**
 * Media3 ExoPlayer-backed DLNA playback controller.
 * Plays HLS (.m3u8) and MP4 streams pushed by mobile apps (Tencent Video, iQIYI, Bilibili, Youku, etc.)
 * directly on the TV/projector while the phone is completely free to switch apps or lock screen.
 */
@OptIn(UnstableApi::class)
class DlnaVideoPlayer(
    private val context: Context,
    private val onBeforeStartPlayback: () -> Unit,
    private val onVideoAspectChanged: (width: Int, height: Int) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var player: ExoPlayer? = null
    private var attachedSurfaceView: SurfaceView? = null
    private var nextUri: String? = null
    private var nextMeta: String = ""

    private val _state = MutableStateFlow(DlnaPlaybackState())
    val state: StateFlow<DlnaPlaybackState> = _state.asStateFlow()

    val isActive: Boolean get() = _state.value.active

    private val positionTicker = object : Runnable {
        override fun run() {
            val p = player
            if (p != null && _state.value.active) {
                val pos = p.currentPosition.coerceAtLeast(0L)
                val dur = p.duration.takeIf { it > 0L } ?: _state.value.durationMs
                _state.value = _state.value.copy(positionMs = pos, durationMs = dur)
                mainHandler.postDelayed(this, 500L)
            }
        }
    }

    fun attachSurfaceView(surfaceView: SurfaceView?) {
        mainHandler.post {
            attachedSurfaceView = surfaceView
            val p = player
            if (p != null && _state.value.active) {
                p.setVideoSurfaceView(surfaceView)
            }
        }
    }

    fun setUriAndPrepare(uri: String, metadata: String, autoPlay: Boolean = false) {
        if (uri.isBlank()) return
        val parsedTitle = SoapXmlUtil.extractTitleFromMetadata(metadata) ?: "在线投屏视频"
        mainHandler.post {
            onBeforeStartPlayback()
            val p = ensurePlayerOnMain()
            nextUri = null
            nextMeta = ""

            _state.value = DlnaPlaybackState(
                active = true,
                title = parsedTitle,
                uri = uri,
                metadata = metadata,
                transportState = "TRANSITIONING",
                buffering = true
            )

            p.setVideoSurfaceView(attachedSurfaceView)
            p.setMediaItem(MediaItem.fromUri(uri))
            p.playWhenReady = autoPlay
            p.prepare()
            restartTicker()
        }
    }

    fun setNextUri(uri: String, metadata: String) {
        mainHandler.post {
            nextUri = uri.takeIf { it.isNotBlank() }
            nextMeta = metadata
        }
    }

    fun play() {
        mainHandler.post {
            val p = player ?: return@post
            if (!_state.value.active && _state.value.uri.isNotBlank()) {
                setUriAndPrepare(_state.value.uri, _state.value.metadata, autoPlay = true)
                return@post
            }
            p.setVideoSurfaceView(attachedSurfaceView)
            p.playWhenReady = true
            if (p.playbackState == Player.STATE_IDLE && _state.value.uri.isNotBlank()) {
                p.prepare()
            }
            p.play()
            updateTransportStateOnMain()
        }
    }

    fun pause() {
        mainHandler.post {
            val p = player ?: return@post
            p.pause()
            updateTransportStateOnMain()
        }
    }

    fun togglePlayPause(): Boolean {
        var nowPlaying = false
        mainHandler.post {
            val p = player ?: return@post
            if (p.isPlaying || p.playWhenReady) {
                p.pause()
                nowPlaying = false
            } else {
                p.play()
                nowPlaying = true
            }
            updateTransportStateOnMain()
        }
        return nowPlaying
    }

    fun seekTo(positionMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            val target = positionMs.coerceAtLeast(0L)
            p.seekTo(target)
            _state.value = _state.value.copy(positionMs = target)
        }
    }

    fun seekBy(deltaMs: Long) {
        mainHandler.post {
            val p = player ?: return@post
            val dur = p.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
            val target = (p.currentPosition + deltaMs).coerceIn(0L, dur)
            p.seekTo(target)
            _state.value = _state.value.copy(positionMs = target)
        }
    }

    fun stop() {
        mainHandler.post {
            mainHandler.removeCallbacks(positionTicker)
            nextUri = null
            nextMeta = ""
            player?.let { p ->
                p.stop()
                p.clearMediaItems()
                p.clearVideoSurfaceView(attachedSurfaceView)
            }
            _state.value = DlnaPlaybackState(active = false, transportState = "STOPPED")
        }
    }

    fun getVolumePercent(): Int {
        return try {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            ((cur * 100f) / max).toInt().coerceIn(0, 100)
        } catch (_: Exception) {
            50
        }
    }

    fun setVolumePercent(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        mainHandler.post {
            runCatching {
                val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val target = ((clamped / 100f) * max).toInt().coerceIn(0, max)
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            }
        }
    }

    fun isMuted(): Boolean {
        return try {
            audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
        } catch (_: Exception) {
            false
        }
    }

    fun setMuted(muted: Boolean) {
        mainHandler.post {
            runCatching {
                val direction = if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
            }
        }
    }

    private fun ensurePlayerOnMain(): ExoPlayer {
        player?.let { return it }

        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
            .setUserAgent(DEFAULT_USER_AGENT)

        val mediaSourceFactory = DefaultMediaSourceFactory(context)
            .setDataSourceFactory(httpFactory)

        return ExoPlayer.Builder(context)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
            .also { exo ->
                exo.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) {
                            val queued = nextUri
                            if (!queued.isNullOrBlank()) {
                                val meta = nextMeta
                                nextUri = null
                                nextMeta = ""
                                setUriAndPrepare(queued, meta, autoPlay = true)
                                return
                            }
                        }
                        updateTransportStateOnMain()
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        updateTransportStateOnMain()
                    }

                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        if (videoSize.width > 0 && videoSize.height > 0) {
                            _state.value = _state.value.copy(
                                videoWidth = videoSize.width,
                                videoHeight = videoSize.height
                            )
                            onVideoAspectChanged(videoSize.width, videoSize.height)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        Log.e(TAG, "DLNA ExoPlayer error: ${error.errorCodeName} - ${error.message}")
                        _state.value = _state.value.copy(
                            buffering = false,
                            transportState = "STOPPED",
                            errorMessage = "视频加载失败（${error.errorCodeName}），请在手机端重新点击投屏"
                        )
                    }
                })
                player = exo
            }
    }

    private fun updateTransportStateOnMain() {
        val p = player ?: return
        if (!_state.value.active) return

        val ts = when (p.playbackState) {
            Player.STATE_BUFFERING -> "TRANSITIONING"
            Player.STATE_READY -> if (p.playWhenReady) "PLAYING" else "PAUSED_PLAYBACK"
            Player.STATE_ENDED, Player.STATE_IDLE -> "STOPPED"
            else -> _state.value.transportState
        }
        val dur = p.duration.takeIf { it > 0L } ?: _state.value.durationMs
        val pos = p.currentPosition.coerceAtLeast(0L)
        _state.value = _state.value.copy(
            transportState = ts,
            buffering = (p.playbackState == Player.STATE_BUFFERING),
            durationMs = dur,
            positionMs = pos,
            errorMessage = if (p.playbackState == Player.STATE_READY) null else _state.value.errorMessage
        )
    }

    private fun restartTicker() {
        mainHandler.removeCallbacks(positionTicker)
        mainHandler.postDelayed(positionTicker, 500L)
    }

    fun release() {
        mainHandler.post {
            mainHandler.removeCallbacks(positionTicker)
            player?.release()
            player = null
            attachedSurfaceView = null
            _state.value = DlnaPlaybackState(active = false, transportState = "STOPPED")
        }
    }

    companion object {
        private const val TAG = "DlnaVideoPlayer"
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}
