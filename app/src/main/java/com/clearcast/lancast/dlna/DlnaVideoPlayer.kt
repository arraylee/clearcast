package com.clearcast.lancast.dlna

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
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
    val item: Long = 0,
    val canSeek: Boolean = false,
    val title: String = "",
    val uri: String = "",
    val metadata: String = "",
    val transportState: String = "STOPPED", // STOPPED, TRANSITIONING, PLAYING, PAUSED_PLAYBACK
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val buffering: Boolean = false,
    val rate: PlaybackRate = PlaybackRate.NORMAL,
    val availableHeights: List<Int> = emptyList(),
    val selectedHeight: Int? = null,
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
    private var rate = PlaybackRate.NORMAL
    private var tryingHls = false
    private var lastSourceErrorMs = -5000L
    private var itemNumber = 0L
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
                _state.value = _state.value.copy(positionMs = pos, durationMs = dur,
                    canSeek = p.isCurrentMediaItemSeekable && dur > 0L)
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
            tryingHls = DlnaMedia.isHls(uri, metadata)
            Log.i(TAG, "Preparing media, HLS hint=$tryingHls")

            _state.value = DlnaPlaybackState(
                active = true,
                item = ++itemNumber,
                rate = rate,
                title = parsedTitle,
                uri = uri,
                metadata = metadata,
                transportState = "TRANSITIONING",
                buffering = true
            )

            p.setVideoSurfaceView(attachedSurfaceView)
            // Selection overrides belong to just this media item, never the next phone.
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO).build()
            p.setMediaItem(mediaItem(uri, tryingHls))
            p.setPlaybackSpeed(rate.factor)
            p.playWhenReady = autoPlay
            p.prepare()
            restartTicker()
        }
    }

    private fun videoTracks(tracks: Tracks): Map<Int, TrackSelectionOverride> {
        val choices = sortedMapOf<Int, TrackSelectionOverride>()
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until group.length) {
                val format = group.getTrackFormat(i)
                if (!group.isTrackSupported(i) || format.height <= 0 ||
                    (format.roleFlags and C.ROLE_FLAG_TRICK_PLAY) != 0) continue
                choices[format.height] = TrackSelectionOverride(group.mediaTrackGroup, i)
            }
        }
        return choices
    }

    // Only expose resolutions supplied by the sender and supported by this decoder.
    fun cycleQuality(): Boolean {
        val p = player ?: return false
        val choices = videoTracks(p.currentTracks)
        if (choices.size < 2 || !isActive) return false
        val heights = choices.keys.toList()
        val next = heights.getOrNull(heights.indexOf(_state.value.selectedHeight) + 1)
        val params = p.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
        if (next != null) params.setOverrideForType(choices.getValue(next))
        p.trackSelectionParameters = params.build()
        _state.value = _state.value.copy(selectedHeight = next)
        Log.i(TAG, "Selected height=${next ?: "auto"}")
        return true
    }

    fun showSourceError(missing: Boolean) {
        mainHandler.post {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastSourceErrorMs < 5000L || isActive || (context as? android.app.Activity)?.isDestroyed == true) return@post
            lastSourceErrorMs = now
            val message = if (missing) "手机没发来视频地址。请彻底退出手机上的视频应用，重新打开后再投屏"
                else "此地址无法直接播放，请在手机上换个清晰度后重试"
            android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    fun setNextUri(uri: String, metadata: String) {
        mainHandler.post {
            nextUri = uri.takeIf { it.isNotBlank() }
            nextMeta = metadata
        }
    }

    private fun mediaItem(uri: String, hls: Boolean): MediaItem =
        MediaItem.Builder().setUri(uri).apply {
            if (hls) setMimeType(MimeTypes.APPLICATION_M3U8)
        }.build()

    // Keep the viewer's TV selection through pause/resume, seeks and queued episodes.
    fun adjustRate(delta: Int? = null) {
        mainHandler.post {
            if (!isActive) return@post
            applyRate(if (delta == null) rate.next() else rate.step(delta))
        }
    }

    private fun applyRate(value: PlaybackRate) {
        rate = value
        player?.setPlaybackSpeed(value.factor)
        _state.value = _state.value.copy(rate = rate)
        Log.i(TAG, "Playback speed=${value.label}")
    }

    fun play(requested: PlaybackRate? = null) {
        mainHandler.post {
            val p = player ?: return@post
            if (requested != null) applyRate(requested)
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

    fun togglePlayPause() {
        mainHandler.post {
            val p = player ?: return@post
            if (p.playbackState == Player.STATE_IDLE && _state.value.errorMessage != null) {
                p.prepare()
                p.play()
            } else if (p.playbackState == Player.STATE_ENDED) {
                p.seekTo(0)
                p.play()
            } else if (p.playWhenReady) {
                p.pause()
            } else {
                p.play()
            }
            updateTransportStateOnMain()
        }
    }

    internal fun commitPreview(preview: SeekPreview) {
        mainHandler.post {
            val p = player ?: return@post
            val current = _state.value
            if (!preview.validFor(current) || !p.isCurrentMediaItemSeekable) return@post
            val target = preview.positionMs.coerceIn(0L, current.durationMs)
            p.seekTo(target)
            _state.value = _state.value.copy(positionMs = target)
        }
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
            rate = PlaybackRate.NORMAL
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

                    override fun onTracksChanged(tracks: Tracks) {
                        val heights = videoTracks(tracks).keys.toList()
                        _state.value = _state.value.copy(
                            availableHeights = heights,
                            selectedHeight = _state.value.selectedHeight?.takeIf { it in heights }
                        )
                        if (heights.isNotEmpty()) Log.i(TAG, "Available video heights=$heights")
                    }

                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        if (videoSize.width > 0 && videoSize.height > 0) {
                            _state.value = _state.value.copy(
                                videoWidth = videoSize.width,
                                videoHeight = videoSize.height
                            )
                            Log.i(TAG, "Rendering ${videoSize.width}x${videoSize.height}")
                            onVideoAspectChanged(videoSize.width, videoSize.height)
                        }
                    }

                    override fun onRenderedFirstFrame() {
                        Log.i(TAG, "First video frame rendered")
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val cur = _state.value
                        if (!cur.active) return
                        val causes = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
                        val status = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                            .firstOrNull()?.responseCode
                        // A redirect or extensionless URL can deliver an HLS playlist even when
                        // the controller advertises video/mp4. Only retry a format mismatch.
                        if (!tryingHls && causes.any { it is UnrecognizedInputFormatException }) {
                            tryingHls = true
                            Log.i(TAG, "Unrecognized container, trying HLS once")
                            mainHandler.post {
                                if (player === exo && isActive && _state.value.uri == cur.uri && tryingHls) {
                                    exo.setMediaItem(mediaItem(cur.uri, true), cur.positionMs)
                                    exo.prepare()
                                }
                            }
                            return
                        }
                        Log.w(TAG, "Playback failed ${error.errorCodeName} http=$status")
                        val reason = when {
                            status == 401 || status == 403 -> "视频源拒绝访问（HTTP $status），请在手机重新投屏"
                            status != null -> "视频源返回 HTTP $status，请重新投屏"
                            error.errorCode in 6000..6999 -> "该视频有版权保护，请使用视频平台支持的播放设备"
                            error.errorCode in 3000..4999 -> "电视无法播放此格式，请在手机切换清晰度"
                            else -> "加载失败（${error.errorCode}），按确认键重试"
                        }
                        _state.value = cur.copy(buffering = false, transportState = "STOPPED", errorMessage = reason)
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
        if (ts != _state.value.transportState) Log.i(TAG, "Transport state=$ts")
        val dur = p.duration.takeIf { it > 0L } ?: _state.value.durationMs
        val pos = p.currentPosition.coerceAtLeast(0L)
        _state.value = _state.value.copy(
            transportState = ts,
            buffering = (p.playbackState == Player.STATE_BUFFERING),
            durationMs = dur,
            canSeek = p.isCurrentMediaItemSeekable && dur > 0L,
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
