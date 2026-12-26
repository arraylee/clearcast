package com.clearcast.lancast.sender

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.clearcast.lancast.R
import com.clearcast.lancast.protocol.AudioMode
import com.clearcast.lancast.protocol.CastPacket
import com.clearcast.lancast.protocol.CastProtocol
import com.clearcast.lancast.protocol.HelloMessage
import com.clearcast.lancast.protocol.QualityPreset
import com.clearcast.lancast.protocol.ResolutionPlanner
import com.clearcast.lancast.protocol.WelcomeMessage
import com.clearcast.lancast.ui.SenderActivity
import com.clearcast.lancast.util.AppPrefs
import com.clearcast.lancast.util.DeviceRole
import com.clearcast.lancast.util.DeviceRoleDetector
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Foreground service running screen + lossless audio LAN mirroring on Xiaomi Pad.
 *
 * Strictly complies with Android 14 / Android 15 (HyperOS) rules:
 *  1. Calls startForeground() with MEDIA_PROJECTION (and MICROPHONE only if mic selected)
 *     BEFORE calling MediaProjectionManager.getMediaProjection().
 *  2. Registers MediaProjection.Callback BEFORE calling createVirtualDisplay().
 *  3. Resizes existing VirtualDisplay cleanly on screen orientation changes.
 */
class CastForegroundService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var statsScheduler: ScheduledExecutorService? = null

    private var mediaProjection: MediaProjection? = null
    private var streamClient: StreamSenderClient? = null
    private var videoEncoder: ScreenVideoEncoder? = null
    private var audioEngine: AudioCaptureEngine? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var displayManager: DisplayManager? = null

    private var activePreset: QualityPreset = QualityPreset.CLASS_CRISP
    private var activeAudioMode: AudioMode = AudioMode.SYSTEM_INTERNAL
    private var receiverCaps: WelcomeMessage? = null
    private var lastDisplayRotation: Int = -1
    private var pendingResizeRunnable: Runnable? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system/user")
            stopCastingSession("屏幕共享已停止")
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val rot = getCurrentDisplayRotation()
            if (rot != lastDisplayRotation) {
                lastDisplayRotation = rot
                scheduleOrientationResize()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStartIntent(intent)
            ACTION_STOP -> stopCastingSession(null)
            ACTION_REQUEST_KEYFRAME -> videoEncoder?.requestKeyFrame()
            ACTION_SWITCH_AUDIO -> {
                val mode = AudioMode.fromId(intent.getStringExtra(EXTRA_AUDIO_MODE))
                switchAudioModeLive(mode)
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStartIntent(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        val targetIp = intent.getStringExtra(EXTRA_TARGET_IP).orEmpty()
        val targetPort = intent.getIntExtra(EXTRA_TARGET_PORT, CastProtocol.STREAM_PORT)
        val targetName = intent.getStringExtra(EXTRA_TARGET_NAME).orEmpty().ifBlank { targetIp }
        val preset = QualityPreset.fromId(intent.getStringExtra(EXTRA_PRESET_ID))
        val audioMode = AudioMode.fromId(intent.getStringExtra(EXTRA_AUDIO_MODE))

        if (resultCode != Activity.RESULT_OK || resultData == null || targetIp.isBlank()) {
            CastSessionBus.update {
                it.copy(
                    state = CastConnectionState.ERROR,
                    errorMessage = "缺少录屏授权或目标地址"
                )
            }
            stopSelf()
            return
        }

        // Stop any previous active session cleanly before starting new one
        cleanupSessionResources(sendStop = true)

        activePreset = preset
        activeAudioMode = audioMode

        // CRITICAL Android 14/15 order: startForeground MUST precede getMediaProjection()
        startForegroundWithType(
            title = "正在连接 $targetName...",
            text = "${preset.label} · ${audioMode.label}",
            includeMicType = (audioMode == AudioMode.MICROPHONE)
        )

        CastSessionBus.update {
            it.copy(
                state = CastConnectionState.CONNECTING,
                receiverName = targetName,
                receiverIp = targetIp,
                preset = preset,
                audioMode = audioMode,
                statusText = "正在连接 $targetName ($targetIp)...",
                errorMessage = null,
                silentAudioWarning = false,
                droppedFrames = 0
            )
        }

        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            pm.getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            Log.e(TAG, "getMediaProjection failed: ${e.message}")
            failAndStop("录屏授权启动失败：${e.message}")
            return
        }
        if (projection == null) {
            failAndStop("未能获取系统录屏权限，请重新尝试")
            return
        }

        mediaProjection = projection
        // CRITICAL Android 14/15 order: registerCallback MUST precede createVirtualDisplay()
        projection.registerCallback(projectionCallback, mainHandler)

        acquireLocks()
        lastDisplayRotation = getCurrentDisplayRotation()
        displayManager?.registerDisplayListener(displayListener, mainHandler)

        val prefs = AppPrefs(this)
        val senderName = prefs.getDeviceName(DeviceRoleDetector.defaultFriendlyName(DeviceRole.SENDER))

        ioExecutor.execute {
            try {
                val client = StreamSenderClient(
                    onNeedKeyframe = { videoEncoder?.requestKeyFrame() },
                    onRttUpdated = { rtt ->
                        CastSessionBus.update { it.copy(rttMs = rtt) }
                    },
                    onDisconnected = { reason ->
                        mainHandler.post {
                            stopCastingSession(reason)
                        }
                    }
                )
                streamClient = client

                val hello = HelloMessage(
                    senderName = senderName,
                    presetId = preset.id,
                    audioModeId = audioMode.id
                )
                val welcome = client.connectAndHandshake(targetIp, targetPort, hello)
                receiverCaps = welcome
                prefs.saveLastReceiver(targetIp, welcome.receiverName)

                val (srcW, srcH, dpi) = getRealDisplayMetrics()
                val targetSize = ResolutionPlanner.computeTargetSize(
                    sourceWidth = srcW,
                    sourceHeight = srcH,
                    presetMaxLongEdge = preset.maxLongEdge,
                    receiverMaxWidth = welcome.maxWidth,
                    receiverMaxHeight = welcome.maxHeight
                )

                val encoder = ScreenVideoEncoder(
                    mediaProjection = projection,
                    preset = preset,
                    receiverCodecs = welcome.codecs,
                    onVideoConfig = { cfg ->
                        client.sendControl(
                            CastPacket(
                                type = CastProtocol.TYPE_VIDEO_CONFIG,
                                flags = CastProtocol.FLAG_CODEC_CONFIG,
                                payload = CastProtocol.encodeVideoConfig(cfg)
                            )
                        )
                        CastSessionBus.update {
                            it.copy(
                                width = cfg.width,
                                height = cfg.height,
                                codecLabel = if (cfg.codecId == CastProtocol.CODEC_HEVC) "H.265" else "H.264"
                            )
                        }
                    },
                    onEncodedFrame = { data, ptsUs, isKey ->
                        client.sendVideoFrame(data, ptsUs, isKey)
                    },
                    onFatalError = { err ->
                        mainHandler.post { failAndStop(err) }
                    }
                )
                videoEncoder = encoder
                encoder.start(targetSize.width, targetSize.height, dpi)

                val audio = AudioCaptureEngine(
                    mediaProjection = projection,
                    onAudioConfig = { cfg ->
                        client.sendControl(
                            CastPacket(
                                type = CastProtocol.TYPE_AUDIO_CONFIG,
                                payload = CastProtocol.encodeAudioConfig(cfg)
                            )
                        )
                    },
                    onPcmFrame = { pcm, ptsUs ->
                        client.sendAudioFrame(pcm, ptsUs)
                    },
                    onAudioTelemetry = { active, level, warnSilent ->
                        CastSessionBus.update {
                            it.copy(
                                audioActive = active,
                                audioLevel = level,
                                silentAudioWarning = warnSilent
                            )
                        }
                    }
                )
                audioEngine = audio
                audio.start(audioMode)

                startStatsMonitor()

                val codecLabel = if (encoder.activeMime.contains("hevc", ignoreCase = true)) "H.265" else "H.264"
                mainHandler.post {
                    updateNotification(
                        title = "正在投屏至 ${welcome.receiverName}",
                        text = "${targetSize.width}×${targetSize.height} · $codecLabel · ${audioMode.label}"
                    )
                }

                CastSessionBus.update {
                    it.copy(
                        state = CastConnectionState.CASTING,
                        receiverName = welcome.receiverName,
                        receiverIp = targetIp,
                        width = targetSize.width,
                        height = targetSize.height,
                        codecLabel = codecLabel,
                        targetFps = preset.fps,
                        statusText = "正在无损投屏至 ${welcome.receiverName}",
                        errorMessage = null
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed connecting to $targetIp:$targetPort: ${e.message}")
                val friendly = when {
                    e.message?.contains("ECONNREFUSED", ignoreCase = true) == true ->
                        "连接被拒绝：请先在极米投影仪上打开「喵喵投屏」"
                    e.message?.contains("timed out", ignoreCase = true) == true ->
                        "连接超时：请确认平板和极米连在同一个 Wi-Fi"
                    else -> "连接失败：${e.message ?: "请检查网络"}"
                }
                mainHandler.post { failAndStop(friendly) }
            }
        }
    }

    private fun switchAudioModeLive(mode: AudioMode) {
        val engine = audioEngine ?: return
        activeAudioMode = mode
        AppPrefs(this).setAudioMode(mode)
        runCatching {
            val receiver = CastSessionBus.state.value.receiverName.ifBlank { "极米投影仪" }
            startForegroundWithType(
                title = "正在投屏至 $receiver",
                text = "${activePreset.label} · ${mode.label}",
                includeMicType = (mode == AudioMode.MICROPHONE)
            )
        }
        ioExecutor.execute {
            engine.start(mode)
        }
        CastSessionBus.update {
            it.copy(audioMode = mode, silentAudioWarning = false)
        }
    }

    private fun scheduleOrientationResize() {
        pendingResizeRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            val encoder = videoEncoder ?: return@Runnable
            val welcome = receiverCaps ?: return@Runnable
            val (srcW, srcH, dpi) = getRealDisplayMetrics()
            val targetSize = ResolutionPlanner.computeTargetSize(
                sourceWidth = srcW,
                sourceHeight = srcH,
                presetMaxLongEdge = activePreset.maxLongEdge,
                receiverMaxWidth = welcome.maxWidth,
                receiverMaxHeight = welcome.maxHeight
            )
            ioExecutor.execute {
                encoder.reconfigure(targetSize.width, targetSize.height, dpi)
            }
        }
        pendingResizeRunnable = runnable
        mainHandler.postDelayed(runnable, 250L)
    }

    private fun startStatsMonitor() {
        statsScheduler?.shutdownNow()
        statsScheduler = Executors.newSingleThreadScheduledExecutor().also { exec ->
            exec.scheduleAtFixedRate({
                val enc = videoEncoder ?: return@scheduleAtFixedRate
                val client = streamClient ?: return@scheduleAtFixedRate
                val fps = enc.encodedFrameCounter.getAndSet(0)
                val bytes = client.bytesSentWindow.getAndSet(0L)
                val mbps = (bytes * 8f) / 1_000_000f
                val drops = client.droppedVideoFrames.get()
                CastSessionBus.update {
                    it.copy(
                        actualFps = fps,
                        actualBitrateMbps = mbps,
                        droppedFrames = drops
                    )
                }
            }, 1, 1, TimeUnit.SECONDS)
        }
    }

    private fun getRealDisplayMetrics(): Triple<Int, Int, Int> {
        val dm = DisplayMetrics()
        val defaultDisplay = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        if (defaultDisplay != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    val displayCtx = createDisplayContext(defaultDisplay)
                    val wm = displayCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    val bounds = wm.maximumWindowMetrics.bounds
                    val dpi = displayCtx.resources.displayMetrics.densityDpi.coerceAtLeast(160)
                    if (bounds.width() > 0 && bounds.height() > 0) {
                        return Triple(bounds.width(), bounds.height(), dpi)
                    }
                }
            }
            @Suppress("DEPRECATION")
            defaultDisplay.getRealMetrics(dm)
            if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                return Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi.coerceAtLeast(160))
            }
        }
        val resDm = resources.displayMetrics
        return Triple(resDm.widthPixels.coerceAtLeast(1280), resDm.heightPixels.coerceAtLeast(720), resDm.densityDpi.coerceAtLeast(160))
    }

    private fun getCurrentDisplayRotation(): Int {
        return displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0
    }

    private fun startForegroundWithType(title: String, text: String, includeMicType: Boolean) {
        val notification = buildNotification(title, text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (includeMicType && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(title: String, text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(title, text))
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openIntent = Intent(this, SenderActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, CastForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(0, "停止投屏", stopPending)
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "局域网无损投屏",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持小米平板后台持续投屏至极米投影仪或索尼电视"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ClearCast::SenderWake").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L) // up to 6 hours for long classes
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "ClearCast::SenderWifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    private fun failAndStop(errorMessage: String) {
        cleanupSessionResources(sendStop = false)
        CastSessionBus.update {
            it.copy(
                state = CastConnectionState.ERROR,
                statusText = errorMessage,
                errorMessage = errorMessage,
                audioActive = false,
                audioLevel = 0
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopCastingSession(reason: String?) {
        cleanupSessionResources(sendStop = true)
        CastSessionBus.update {
            it.copy(
                state = if (reason != null) CastConnectionState.ERROR else CastConnectionState.IDLE,
                statusText = reason ?: "已停止投屏",
                errorMessage = reason,
                actualFps = 0,
                actualBitrateMbps = 0f,
                audioActive = false,
                audioLevel = 0,
                silentAudioWarning = false
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupSessionResources(sendStop: Boolean) {
        pendingResizeRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingResizeRunnable = null
        runCatching { displayManager?.unregisterDisplayListener(displayListener) }
        statsScheduler?.shutdownNow()
        statsScheduler = null

        audioEngine?.stop()
        audioEngine = null

        videoEncoder?.stop()
        videoEncoder = null

        streamClient?.close(sendStopPacket = sendStop)
        streamClient = null

        mediaProjection?.let { proj ->
            runCatching { proj.unregisterCallback(projectionCallback) }
            runCatching { proj.stop() }
        }
        mediaProjection = null
        receiverCaps = null
        releaseLocks()
    }

    override fun onDestroy() {
        cleanupSessionResources(sendStop = true)
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CastForegroundService"
        private const val CHANNEL_ID = "clearcast_streaming"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.clearcast.lancast.ACTION_START"
        const val ACTION_STOP = "com.clearcast.lancast.ACTION_STOP"
        const val ACTION_REQUEST_KEYFRAME = "com.clearcast.lancast.ACTION_REQUEST_KEYFRAME"
        const val ACTION_SWITCH_AUDIO = "com.clearcast.lancast.ACTION_SWITCH_AUDIO"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_TARGET_IP = "target_ip"
        const val EXTRA_TARGET_PORT = "target_port"
        const val EXTRA_TARGET_NAME = "target_name"
        const val EXTRA_PRESET_ID = "preset_id"
        const val EXTRA_AUDIO_MODE = "audio_mode"
    }
}
