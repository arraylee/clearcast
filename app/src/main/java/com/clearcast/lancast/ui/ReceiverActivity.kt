package com.clearcast.lancast.ui

import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.clearcast.lancast.R
import com.clearcast.lancast.databinding.ActivityReceiverBinding
import com.clearcast.lancast.discovery.LanDiscoveryManager
import com.clearcast.lancast.dlna.DlnaHttpServer
import com.clearcast.lancast.dlna.DlnaXmlTemplates
import com.clearcast.lancast.dlna.DlnaPlaybackState
import com.clearcast.lancast.dlna.DlnaSsdpServer
import com.clearcast.lancast.dlna.DlnaVideoPlayer
import com.clearcast.lancast.protocol.CastProtocol
import com.clearcast.lancast.protocol.DiscoveredReceiver
import com.clearcast.lancast.protocol.ResolutionPlanner
import com.clearcast.lancast.receiver.CastReceiverServer
import com.clearcast.lancast.receiver.HardwareVideoDecoder
import com.clearcast.lancast.receiver.LosslessAudioPlayer
import com.clearcast.lancast.receiver.ReceiverUiState
import com.clearcast.lancast.util.AppPrefs
import com.clearcast.lancast.util.CodecCapabilities
import com.clearcast.lancast.util.DeviceRole
import com.clearcast.lancast.util.DeviceRoleDetector
import com.clearcast.lancast.util.NetworkUtils
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Full-screen TV / Projector Receiver UI for XGIMI (GMUI) and Sony Bravia (Android 7.0+):
 *  - Mode 1: Lossless LAN Screen + 48kHz PCM Audio Mirroring from Xiaomi Pad / phone
 *  - Mode 2: Standard UPnP/DLNA MediaRenderer (Tencent Video, iQIYI, Bilibili, Youku, etc.
 *            play directly on TV while the phone is completely free to switch apps or lock screen)
 */
class ReceiverActivity : AppCompatActivity() {
    private lateinit var binding: ActivityReceiverBinding
    private lateinit var prefs: AppPrefs

    private lateinit var discoveryManager: LanDiscoveryManager
    private lateinit var videoDecoder: HardwareVideoDecoder
    private lateinit var audioPlayer: LosslessAudioPlayer
    private lateinit var receiverServer: CastReceiverServer

    private lateinit var dlnaPlayer: DlnaVideoPlayer
    private lateinit var dlnaHttpServer: DlnaHttpServer
    private lateinit var dlnaSsdpServer: DlnaSsdpServer

    private var wifiLock: WifiManager.WifiLock? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var timeline: TimelineController
    private var lastBackPressMs = 0L
    private var lastCasting = false

    private val hideHudRunnable = Runnable {
        binding.streamingHud.visibility = View.GONE
        binding.dlnaHud.visibility = View.GONE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityReceiverBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.ivMeow.clipToOutline = true
        binding.tvDeviceModel.text = DeviceRoleDetector.defaultFriendlyName(DeviceRole.RECEIVER)

        prefs = AppPrefs(this)
        discoveryManager = LanDiscoveryManager(this)
        audioPlayer = LosslessAudioPlayer()
        videoDecoder = HardwareVideoDecoder(
            onVideoSizeChanged = { width, height, _ ->
                runOnUiThread {
                    binding.videoSurface.setVideoAspectRatio(width, height)
                }
            },
            onRequestKeyframe = {
                if (::receiverServer.isInitialized) {
                    receiverServer.requestKeyframe()
                }
            }
        )

        dlnaPlayer = DlnaVideoPlayer(
            context = this,
            onBeforeStartPlayback = {
                if (::receiverServer.isInitialized && receiverServer.isBusy) {
                    receiverServer.disconnectClient()
                }
            },
            onVideoAspectChanged = { width, height ->
                runOnUiThread {
                    binding.dlnaSurface.setVideoAspectRatio(width, height)
                }
            }
        )

        receiverServer = CastReceiverServer(
            receiverNameProvider = { getReceiverName() },
            videoDecoder = videoDecoder,
            audioPlayer = audioPlayer,
            onMirrorClientConnected = {
                if (dlnaPlayer.isActive) {
                    dlnaPlayer.stop()
                }
            }
        )

        val legacyUuid = UUID.nameUUIDFromBytes("clearcast-dmr-${prefs.getDeviceId()}".toByteArray()).toString()
        val dlnaUuid = DlnaXmlTemplates.rendererUuid(legacyUuid)
        dlnaHttpServer = DlnaHttpServer(
            deviceUuid = dlnaUuid,
            friendlyNameProvider = { getDlnaFriendlyName() },
            iconProvider = { resources.openRawResource(R.raw.meow_icon).use { it.readBytes() } },
            videoPlayer = dlnaPlayer,
            port = DlnaHttpServer.DEFAULT_PORT
        )
        dlnaSsdpServer = DlnaSsdpServer(
            context = this,
            deviceUuid = dlnaUuid,
            httpPort = DlnaHttpServer.DEFAULT_PORT
        )

        setupSurfaces()
        setupButtons()
        acquireWifiLock()
        refreshStandbyInfo()

        receiverServer.start(CastProtocol.STREAM_PORT)
        dlnaHttpServer.start { ready ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    if (ready) dlnaSsdpServer.start() else dlnaSsdpServer.stop()
                    refreshStandbyInfo()
                }
            }
        }
        startLanAdvertising()
        observeCombinedState()
        startPeriodicNetworkRefresh()
    }

    private fun setupSurfaces() {
        binding.videoSurface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                videoDecoder.setSurface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                videoDecoder.setSurface(holder.surface)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                videoDecoder.setSurface(null)
            }
        })

        dlnaPlayer.attachSurfaceView(binding.dlnaSurface)

        binding.streamingContainer.setOnClickListener {
            toggleActiveHud()
        }
    }

    private fun setupButtons() {
        binding.btnRenameReceiver.setOnClickListener { showRenameDialog() }
        binding.btnCodecInfo.setOnClickListener { showCapabilitiesDialog() }
        binding.btnSwitchToSender.setOnClickListener {
            prefs.setPreferredRole(DeviceRole.SENDER)
            startActivity(Intent(this, SenderActivity::class.java))
            finish()
        }

        // Mirror HUD controls
        binding.btnHudRefresh.setOnClickListener {
            receiverServer.requestKeyframe()
            Toast.makeText(this, "已请求平板刷新清晰关键帧", Toast.LENGTH_SHORT).show()
            scheduleHudAutoHide()
        }
        binding.btnHudMute.setOnClickListener {
            val muted = receiverServer.toggleMute()
            binding.btnHudMute.text = if (muted) "恢复声音" else "静音"
            scheduleHudAutoHide()
        }
        binding.btnHudDisconnect.setOnClickListener {
            receiverServer.disconnectClient()
        }

        timeline = TimelineController(binding, dlnaPlayer) {
            uiHandler.removeCallbacks(hideHudRunnable)
            lastBackPressMs = 0L
        }
        timeline.bind()
        // DLNA HUD controls
        binding.btnDlnaRewind.setOnClickListener {
            dlnaPlayer.seekBy(-15_000L)
            scheduleHudAutoHide()
        }
        binding.btnDlnaPlayPause.setOnClickListener {
            dlnaPlayer.togglePlayPause()
            scheduleHudAutoHide()
        }
        binding.btnDlnaForward.setOnClickListener {
            dlnaPlayer.seekBy(15_000L)
            scheduleHudAutoHide()
        }
        binding.btnDlnaSpeed.setOnClickListener {
            dlnaPlayer.adjustRate()
            scheduleHudAutoHide()
        }
        binding.btnDlnaQuality.setOnClickListener {
            if (!dlnaPlayer.cycleQuality()) {
                Toast.makeText(this, "请在手机投屏页切换清晰度，当前视频没有可选的其他画质", Toast.LENGTH_SHORT).show()
            }
            scheduleHudAutoHide()
        }
        binding.btnDlnaStop.setOnClickListener {
            dlnaPlayer.stop()
        }
    }

    private fun startLanAdvertising() {
        val caps = CodecCapabilities.queryReceiverCapabilities()
        val deviceId = prefs.getDeviceId()

        discoveryManager.startAdvertising {
            val ip = NetworkUtils.getLocalIpv4Address().orEmpty()
            DiscoveredReceiver(
                id = deviceId,
                name = getReceiverName(),
                ip = ip,
                port = CastProtocol.STREAM_PORT,
                castCode = ResolutionPlanner.generateCastCode(ip),
                busy = receiverServer.isBusy || dlnaPlayer.isActive,
                codecs = caps.supportedCodecs,
                maxWidth = caps.maxWidth,
                maxHeight = caps.maxHeight
            )
        }
    }

    private fun observeCombinedState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(receiverServer.state, dlnaPlayer.state) { mirror, dlna ->
                    mirror to dlna
                }.collect { (mirror, dlna) ->
                    val casting = mirror.streaming || dlna.active
                    if (casting != lastCasting) {
                        lastCasting = casting
                        dlnaSsdpServer.refresh()
                    }
                    renderCombinedState(mirror, dlna)
                }
            }
        }
    }

    private fun startPeriodicNetworkRefresh() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    if (!receiverServer.isBusy && !dlnaPlayer.isActive) {
                        refreshStandbyInfo()
                    }
                    delay(3000)
                }
            }
        }
    }

    private fun refreshStandbyInfo() {
        val ip = NetworkUtils.getLocalIpv4Address()
        val name = getReceiverName()
        binding.tvReceiverName.text = name

        if (ip != null) {
            val code = ResolutionPlanner.generateCastCode(ip)
            binding.tvCastCode.text = code
            binding.tvIpAddress.text = ip
            binding.tvStandbyStatus.text = when {
                dlnaHttpServer.listening -> "在手机视频里点「TV」，选择上面的名字"
                dlnaHttpServer.failed -> "视频投屏端口被占用，请退出其他版本的喵喵投屏后重新打开"
                else -> "正在启动视频投屏服务…"
            }
            binding.tvWifiHint.text = if (dlnaHttpServer.listening) "● 局域网已就绪" else "等待视频投屏服务"
        } else {
            binding.tvCastCode.text = "----"
            binding.tvIpAddress.text = "未连接网络"
            binding.tvStandbyStatus.text = "● 请先将设备接入家庭 Wi-Fi 或网线"
            binding.tvWifiHint.text = "接入局域网后自动显示投屏码与 IP"
        }
    }

    private fun renderCombinedState(mirror: ReceiverUiState, dlna: DlnaPlaybackState) {
        if (mirror.streaming || !dlna.active) timeline.cancel()
        when {
            mirror.streaming -> {
                binding.standbyContainer.visibility = View.GONE
                binding.streamingContainer.visibility = View.VISIBLE
                binding.videoSurface.visibility = View.VISIBLE
                binding.dlnaSurface.visibility = View.GONE
                binding.dlnaHud.visibility = View.GONE
                binding.dlnaBufferingBox.visibility = View.GONE
                enterImmersiveMode()

                val resText = if (mirror.width > 0 && mirror.height > 0) {
                    "${mirror.width}×${mirror.height}"
                } else {
                    "准备画面..."
                }
                val bitrateText = if (mirror.actualBitrateMbps > 0.1f) {
                    String.format("%.1f Mbps", mirror.actualBitrateMbps)
                } else {
                    "-- Mbps"
                }
                val audioText = when {
                    mirror.audioMuted -> "已静音"
                    mirror.audioSampleRate > 0 -> "${mirror.audioSampleRate / 1000}kHz 无损 PCM"
                    else -> "等待声音 / 仅画面"
                }
                binding.tvHudTitle.text = "来自 ${mirror.senderName} (${mirror.senderIp})"
                binding.tvHudStats.text =
                    "$resText · ${mirror.codecLabel} · ${mirror.actualFps} fps · $bitrateText · $audioText"
                binding.btnHudMute.text = if (mirror.audioMuted) "恢复声音" else "静音"
            }

            dlna.active -> {
                binding.standbyContainer.visibility = View.GONE
                binding.streamingContainer.visibility = View.VISIBLE
                binding.videoSurface.visibility = View.GONE
                binding.dlnaSurface.visibility = View.VISIBLE
                binding.streamingHud.visibility = View.GONE
                enterImmersiveMode()

                binding.tvDlnaTitle.text = dlna.title.ifBlank { "在线投屏视频" }
                timeline.render(dlna)

                binding.btnDlnaSpeed.text = "倍速 ${dlna.rate.label}"
                val actual = dlna.videoHeight.takeIf { it > 0 }?.let { "${it}P" }.orEmpty()
                binding.btnDlnaQuality.text = when {
                    dlna.availableHeights.size < 2 -> "手机选画质 $actual".trim()
                    dlna.selectedHeight == null -> "自动 $actual".trim()
                    else -> "画质 ${dlna.selectedHeight}P"
                }
                val isPaused = dlna.transportState == "PAUSED_PLAYBACK"
                binding.btnDlnaPlayPause.text = when {
                    dlna.errorMessage != null -> "重试"
                    dlna.transportState == "STOPPED" -> "重播"
                    isPaused -> "继续播放"
                    else -> "暂停"
                }
                binding.tvDlnaStateBadge.text = when {
                    dlna.errorMessage != null -> "播放出错"
                    dlna.buffering -> "缓冲中..."
                    isPaused -> "已暂停 · ${dlna.rate.label}"
                    dlna.transportState == "STOPPED" -> "已播完"
                    else -> "↑ 加速   ↓ 减速 · ${dlna.rate.label}"
                }

                binding.dlnaSpinner.visibility = if (dlna.errorMessage == null) View.VISIBLE else View.GONE
                if (dlna.buffering || dlna.errorMessage != null) {
                    binding.dlnaBufferingBox.visibility = View.VISIBLE
                    binding.tvDlnaBufferingText.text = dlna.errorMessage ?: "正在加载视频：${dlna.title}"
                } else {
                    binding.dlnaBufferingBox.visibility = View.GONE
                }
            }

            else -> {
                uiHandler.removeCallbacks(hideHudRunnable)
                binding.streamingHud.visibility = View.GONE
                binding.dlnaHud.visibility = View.GONE
                binding.dlnaBufferingBox.visibility = View.GONE
                binding.videoSurface.visibility = View.GONE
                binding.dlnaSurface.visibility = View.GONE
                binding.streamingContainer.visibility = View.GONE
                binding.standbyContainer.visibility = View.VISIBLE
                exitImmersiveMode()
                refreshStandbyInfo()
            }
        }
    }

    private fun toggleActiveHud() {
        if (timeline.active) {
            timeline.cancel()
            return
        }
        when {
            receiverServer.isBusy -> {
                if (binding.streamingHud.visibility == View.VISIBLE) {
                    uiHandler.removeCallbacks(hideHudRunnable)
                    binding.streamingHud.visibility = View.GONE
                } else {
                    binding.streamingHud.visibility = View.VISIBLE
                    binding.btnHudRefresh.requestFocus()
                    scheduleHudAutoHide()
                }
            }
            dlnaPlayer.isActive -> {
                if (binding.dlnaHud.visibility == View.VISIBLE) {
                    uiHandler.removeCallbacks(hideHudRunnable)
                    binding.dlnaHud.visibility = View.GONE
                } else {
                    showDlnaHudAndFocus()
                }
            }
        }
    }

    private fun showDlnaHudAndFocus() {
        binding.dlnaHud.visibility = View.VISIBLE
        binding.btnDlnaPlayPause.requestFocus()
        scheduleHudAutoHide()
    }

    private fun scheduleHudAutoHide() {
        uiHandler.removeCallbacks(hideHudRunnable)
        if (!timeline.active) uiHandler.postDelayed(hideHudRunnable, 6000L)
    }

    // Intercept before a focused HUD button consumes D-pad navigation.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::dlnaPlayer.isInitialized && dlnaPlayer.isActive) {
            if (timeline.handleKey(event)) return true
            val key = event.keyCode
            if (key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    dlnaPlayer.adjustRate(if (key == KeyEvent.KEYCODE_DPAD_UP) 1 else -1)
                    showDlnaHudAndFocus()
                }
                return true
            }
            if (binding.dlnaHud.isShown && event.action == KeyEvent.ACTION_DOWN) scheduleHudAutoHide()
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (dlnaPlayer.isActive) {
            return handleDlnaKeyDown(keyCode, event)
        }
        if (receiverServer.isBusy) {
            return handleMirrorKeyDown(keyCode, event)
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun handleDlnaKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val hudVisible = binding.dlnaHud.visibility == View.VISIBLE
        return when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                dlnaPlayer.togglePlayPause()
                showDlnaHudAndFocus()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                dlnaPlayer.play()
                showDlnaHudAndFocus()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                dlnaPlayer.pause()
                showDlnaHudAndFocus()
                true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                dlnaPlayer.seekBy(-15_000L)
                showDlnaHudAndFocus()
                true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                dlnaPlayer.seekBy(15_000L)
                showDlnaHudAndFocus()
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER -> {
                if (!hudVisible) {
                    dlnaPlayer.togglePlayPause()
                    showDlnaHudAndFocus()
                    true
                } else {
                    scheduleHudAutoHide()
                    super.onKeyDown(keyCode, event)
                }
            }
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_INFO -> {
                if (!hudVisible) {
                    showDlnaHudAndFocus()
                    true
                } else {
                    scheduleHudAutoHide()
                    super.onKeyDown(keyCode, event)
                }
            }
            KeyEvent.KEYCODE_BACK -> {
                if (hudVisible) {
                    binding.dlnaHud.visibility = View.GONE
                    uiHandler.removeCallbacks(hideHudRunnable)
                    true
                } else {
                    val now = System.currentTimeMillis()
                    if (now - lastBackPressMs < 2500L) {
                        dlnaPlayer.stop()
                        Toast.makeText(this, "已退出视频播放", Toast.LENGTH_SHORT).show()
                    } else {
                        lastBackPressMs = now
                        Toast.makeText(this, "再按一次返回键退出播放", Toast.LENGTH_SHORT).show()
                    }
                    true
                }
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun handleMirrorKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val hudVisible = binding.streamingHud.visibility == View.VISIBLE
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_INFO,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (!hudVisible) {
                    toggleActiveHud()
                    true
                } else {
                    scheduleHudAutoHide()
                    super.onKeyDown(keyCode, event)
                }
            }
            KeyEvent.KEYCODE_BACK -> {
                if (hudVisible) {
                    binding.streamingHud.visibility = View.GONE
                    uiHandler.removeCallbacks(hideHudRunnable)
                    true
                } else {
                    val now = System.currentTimeMillis()
                    if (now - lastBackPressMs < 2500L) {
                        receiverServer.disconnectClient()
                        Toast.makeText(this, "已断开投屏", Toast.LENGTH_SHORT).show()
                    } else {
                        lastBackPressMs = now
                        Toast.makeText(this, "再按一次返回键断开投屏（按确认键呼出菜单）", Toast.LENGTH_SHORT).show()
                    }
                    true
                }
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun showRenameDialog() {
        val input = EditText(this).apply {
            setText(getReceiverName())
            setSelection(text.length)
            hint = "例如：客厅索尼电视 / 卧室极米"
        }
        AlertDialog.Builder(this)
            .setTitle("修改本机显示名称")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    prefs.setDeviceName(newName)
                    dlnaSsdpServer.refresh()
                    refreshStandbyInfo()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showCapabilitiesDialog() {
        val caps = CodecCapabilities.queryReceiverCapabilities()
        val codecNames = caps.supportedCodecs.joinToString(" / ") {
            if (it.contains("hevc", ignoreCase = true)) "H.265 (HEVC)" else "H.264 (AVC)"
        }
        val msg = """
            系统版本：Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})
            硬件解码格式：$codecNames
            镜像推荐上限：${caps.maxWidth} × ${caps.maxHeight}
            镜像音频规格：48 kHz / 16-bit 立体声无损 PCM
            DLNA 投屏名：${getDlnaFriendlyName()}
            DLNA 服务端口：UDP 1900 / TCP ${DlnaHttpServer.DEFAULT_PORT}
            镜像传输端口：UDP ${CastProtocol.DISCOVERY_PORT} / TCP ${CastProtocol.STREAM_PORT}
            
            遥控器快捷操作：
            • 腾讯视频/爱奇艺/B站 投屏后，手机可直接退出或锁屏。
            • 左右键选时间，长按加速，确认跳转，返回取消。上下键调倍速。
            • 菜单键打开播放栏，可快退或快进 15 秒。确认键暂停或继续。
        """.trimIndent()

        AlertDialog.Builder(this)
            .setTitle("本机解码与投屏规格")
            .setMessage(msg)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun getReceiverName(): String = prefs.getDeviceName(getString(R.string.app_name))

    private fun getDlnaFriendlyName(): String = getReceiverName()

    private fun enterImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    private fun exitImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        }
    }

    private fun acquireWifiLock() {
        runCatching {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "ClearCast::ReceiverWifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        dlnaSsdpServer.refresh()
    }

    override fun onPause() {
        timeline.cancel()
        super.onPause()
    }

    override fun onDestroy() {
        timeline.cancel()
        uiHandler.removeCallbacks(hideHudRunnable)
        discoveryManager.release()
        dlnaSsdpServer.stop()
        dlnaHttpServer.stop()
        dlnaPlayer.release()
        receiverServer.stop()
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        super.onDestroy()
    }
}
