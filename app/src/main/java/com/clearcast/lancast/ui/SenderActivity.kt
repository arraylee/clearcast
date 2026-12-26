package com.clearcast.lancast.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.clearcast.lancast.R
import com.clearcast.lancast.databinding.ActivitySenderBinding
import com.clearcast.lancast.discovery.LanDiscoveryManager
import com.clearcast.lancast.protocol.AudioMode
import com.clearcast.lancast.protocol.CastProtocol
import com.clearcast.lancast.protocol.DiscoveredReceiver
import com.clearcast.lancast.protocol.QualityPreset
import com.clearcast.lancast.sender.CastConnectionState
import com.clearcast.lancast.sender.CastForegroundService
import com.clearcast.lancast.sender.CastSessionBus
import com.clearcast.lancast.sender.SenderUiState
import com.clearcast.lancast.util.AppPrefs
import com.clearcast.lancast.util.DeviceRole
import com.clearcast.lancast.util.NetworkUtils
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Clean Lebo-Cast-inspired Xiaomi Pad Sender UI:
 * - Instant LAN auto-discovery + 4-digit cast code / IP direct connect
 * - Compact quality & lossless audio pickers (default: 1080P crisp + 48kHz lossless internal audio)
 * - Background survival helper (HyperOS / MIUI battery optimization exemption) for XueErSi online classes
 */
class SenderActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySenderBinding
    private lateinit var prefs: AppPrefs
    private lateinit var discoveryManager: LanDiscoveryManager

    private var selectedPreset: QualityPreset = QualityPreset.CLASS_CRISP
    private var selectedAudioMode: AudioMode = AudioMode.SYSTEM_INTERNAL
    private var discoveredReceivers: List<DiscoveredReceiver> = emptyList()

    private data class PendingTarget(val ip: String, val port: Int, val name: String)
    private var pendingTarget: PendingTarget? = null

    private val requestPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val target = pendingTarget ?: return@registerForActivityResult
        val audioGranted = grants[Manifest.permission.RECORD_AUDIO] == true ||
            hasRecordAudioPermission()

        if (selectedAudioMode != AudioMode.MUTED && !audioGranted) {
            Toast.makeText(
                this,
                "未授予录音权限，已自动切换为「仅投画面」（可随时重新开启）",
                Toast.LENGTH_LONG
            ).show()
            selectedAudioMode = AudioMode.MUTED
            prefs.setAudioMode(AudioMode.MUTED)
            updateCompactSettingsSummary()
        }
        launchMediaProjectionPrompt(target)
    }

    private val requestMicForLiveSwitchLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            sendLiveAudioSwitch(AudioMode.MICROPHONE)
        } else {
            Toast.makeText(this, "需要麦克风权限才能切换麦克风采集", Toast.LENGTH_SHORT).show()
        }
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val target = pendingTarget
        pendingTarget = null
        if (result.resultCode != Activity.RESULT_OK || result.data == null || target == null) {
            Toast.makeText(this, "已取消投屏授权", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }

        val serviceIntent = Intent(this, CastForegroundService::class.java).apply {
            action = CastForegroundService.ACTION_START
            putExtra(CastForegroundService.EXTRA_RESULT_CODE, result.resultCode)
            putExtra(CastForegroundService.EXTRA_RESULT_DATA, result.data)
            putExtra(CastForegroundService.EXTRA_TARGET_IP, target.ip)
            putExtra(CastForegroundService.EXTRA_TARGET_PORT, target.port)
            putExtra(CastForegroundService.EXTRA_TARGET_NAME, target.name)
            putExtra(CastForegroundService.EXTRA_PRESET_ID, selectedPreset.id)
            putExtra(CastForegroundService.EXTRA_AUDIO_MODE, selectedAudioMode.id)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySenderBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        selectedPreset = prefs.getQualityPreset()
        selectedAudioMode = prefs.getAudioMode()
        discoveryManager = LanDiscoveryManager(this)

        setupControls()
        updateCompactSettingsSummary()
        refreshLocalIpBanner()
        refreshLastConnectedCard()
        refreshBatteryButtonVisibility()

        observeDiscovery()
        observeCastSession()
        startLocalIpMonitor()
    }

    override fun onStart() {
        super.onStart()
        refreshBatteryButtonVisibility()
        val state = CastSessionBus.state.value.state
        if (state != CastConnectionState.CASTING && state != CastConnectionState.CONNECTING) {
            discoveryManager.startScanning()
        }
    }

    override fun onStop() {
        super.onStop()
        // Pause UDP discovery when switching to XueErSi / background to save Wi-Fi & battery
        discoveryManager.stop()
    }

    private fun setupControls() {
        binding.btnSwitchToReceiver.setOnClickListener {
            if (CastSessionBus.state.value.state == CastConnectionState.CASTING) {
                Toast.makeText(this, "请先结束当前投屏再切换模式", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.setPreferredRole(DeviceRole.RECEIVER)
            startActivity(Intent(this, ReceiverActivity::class.java))
            finish()
        }

        binding.btnBatteryKeepAlive.setOnClickListener {
            promptIgnoreBatteryOptimization()
        }

        binding.btnRefreshScan.setOnClickListener {
            discoveryManager.triggerImmediateProbe()
            refreshLocalIpBanner()
            Toast.makeText(this, "正在重新搜索极米投影仪...", Toast.LENGTH_SHORT).show()
        }

        binding.etManualTarget.setOnEditorActionListener { _, _, _ ->
            binding.btnManualConnect.performClick()
            true
        }

        binding.btnManualConnect.setOnClickListener {
            val raw = binding.etManualTarget.text.toString().trim()
            val byCode = discoveredReceivers.associate { it.castCode to it.ip }
            val resolvedIp = NetworkUtils.resolveTargetIp(
                rawInput = raw,
                discoveredByCode = byCode,
                localIp = NetworkUtils.getLocalIpv4Address()
            )
            if (resolvedIp == null) {
                Toast.makeText(
                    this,
                    "请输入 4 位投屏码或局域网 IP（如 192.168.1.88）",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            val matched = discoveredReceivers.firstOrNull { it.ip == resolvedIp }
            beginCastFlow(
                ip = resolvedIp,
                port = matched?.port ?: CastProtocol.STREAM_PORT,
                name = matched?.name ?: "极米投影仪 ($resolvedIp)"
            )
        }

        binding.btnChooseQuality.setOnClickListener { showQualityPickerDialog() }
        binding.btnChooseAudio.setOnClickListener { showAudioPickerDialog(liveSwitch = false) }

        binding.btnStopCast.setOnClickListener {
            val stopIntent = Intent(this, CastForegroundService::class.java).apply {
                action = CastForegroundService.ACTION_STOP
            }
            startService(stopIntent)
        }

        binding.btnRequestKeyframe.setOnClickListener {
            val kfIntent = Intent(this, CastForegroundService::class.java).apply {
                action = CastForegroundService.ACTION_REQUEST_KEYFRAME
            }
            startService(kfIntent)
            Toast.makeText(this, "已刷新高清关键帧", Toast.LENGTH_SHORT).show()
        }

        binding.btnSwitchAudioLive.setOnClickListener {
            showAudioPickerDialog(liveSwitch = true)
        }

        binding.btnQuickSwitchMic.setOnClickListener {
            if (hasRecordAudioPermission()) {
                sendLiveAudioSwitch(AudioMode.MICROPHONE)
            } else {
                requestMicForLiveSwitchLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private fun showQualityPickerDialog() {
        val presets = QualityPreset.entries.toTypedArray()
        val labels = presets.map { "${it.label}\n${it.subtitle}" }.toTypedArray()
        val currentIdx = presets.indexOf(selectedPreset).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("选择网课画质")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                selectedPreset = presets[which]
                prefs.setQualityPreset(selectedPreset)
                updateCompactSettingsSummary()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAudioPickerDialog(liveSwitch: Boolean) {
        val modes = AudioMode.entries.toTypedArray()
        val labels = modes.map { "${it.label}\n${it.subtitle}" }.toTypedArray()
        val activeMode = if (liveSwitch) CastSessionBus.state.value.audioMode else selectedAudioMode
        val currentIdx = modes.indexOf(activeMode).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle(if (liveSwitch) "切换声音来源（不断开投屏）" else "选择声音模式")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                val chosen = modes[which]
                dialog.dismiss()
                if (chosen == AudioMode.SYSTEM_INTERNAL && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    Toast.makeText(this, "系统内录需要 Android 10 及以上系统", Toast.LENGTH_SHORT).show()
                    return@setSingleChoiceItems
                }
                if (liveSwitch) {
                    if (chosen != AudioMode.MUTED && !hasRecordAudioPermission()) {
                        requestMicForLiveSwitchLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    } else {
                        sendLiveAudioSwitch(chosen)
                    }
                } else {
                    selectedAudioMode = chosen
                    prefs.setAudioMode(chosen)
                    updateCompactSettingsSummary()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun updateCompactSettingsSummary() {
        binding.tvQualityValue.text = when (selectedPreset) {
            QualityPreset.CLASS_CRISP -> "超清网课 · 1080P"
            QualityPreset.ULTRA_60 -> "原画 60帧 · 1080P"
            QualityPreset.NATIVE_2K -> "2K 极清 · 35Mbps"
            QualityPreset.ECO_WIFI -> "流畅稳连 · 10Mbps"
        }
        binding.tvAudioValue.text = when (selectedAudioMode) {
            AudioMode.SYSTEM_INTERNAL -> "系统内录 · 无损"
            AudioMode.MICROPHONE -> "麦克风 · 无损"
            AudioMode.MUTED -> "仅投画面"
        }
    }

    private fun refreshBatteryButtonVisibility() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignoring = pm?.isIgnoringBatteryOptimizations(packageName) == true
        binding.btnBatteryKeepAlive.visibility = if (ignoring) View.GONE else View.VISIBLE
    }

    @SuppressLint("BatteryLife")
    private fun promptIgnoreBatteryOptimization() {
        AlertDialog.Builder(this)
            .setTitle("开启后台防断连（推荐）")
            .setMessage(
                "小米平板切换去「学而思网校」上网课时，系统省电策略可能会限制后台投屏。\n\n" +
                    "点击下方按钮允许「清屏投屏」后台无限制运行，可保证整节网课稳定不断连。"
            )
            .setPositiveButton("去允许") { _, _ ->
                val granted = runCatching {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                    true
                }.getOrDefault(false)
                if (!granted) {
                    runCatching {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }
                }
            }
            .setNegativeButton("暂不", null)
            .show()
    }

    private fun observeDiscovery() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                discoveryManager.receivers.collect { list ->
                    discoveredReceivers = list
                    renderReceiverList(list)
                }
            }
        }
    }

    private fun observeCastSession() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                CastSessionBus.state.collect { state ->
                    renderCastState(state)
                }
            }
        }
    }

    private fun startLocalIpMonitor() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    refreshLocalIpBanner()
                    delay(4000)
                }
            }
        }
    }

    private fun refreshLocalIpBanner() {
        val ip = NetworkUtils.getLocalIpv4Address()
        binding.tvLocalIp.text = if (ip != null) "本机 Wi-Fi · $ip" else "未连接 Wi-Fi"
    }

    private fun refreshLastConnectedCard() {
        val lastIp = prefs.getLastReceiverIp()
        val lastName = prefs.getLastReceiverName()
        if (lastIp.isNullOrBlank()) {
            binding.lastConnectedContainer.visibility = View.GONE
            return
        }
        binding.lastConnectedContainer.visibility = View.VISIBLE
        binding.tvLastReceiverInfo.text = "${lastName ?: "上次连接的投影仪"} · $lastIp"
        binding.btnReconnectLast.setOnClickListener {
            beginCastFlow(lastIp, CastProtocol.STREAM_PORT, lastName ?: lastIp)
        }
    }

    private fun renderReceiverList(list: List<DiscoveredReceiver>) {
        val container = binding.discoveredListContainer
        container.removeAllViews()

        if (list.isEmpty()) {
            binding.tvScanHint.text = "正在搜索同一 Wi-Fi 下的极米投影仪…（请先在极米打开「清屏投屏」）"
            return
        }

        binding.tvScanHint.text = "已发现 ${list.size} 台设备，点击即可投屏："
        val inflater = LayoutInflater.from(this)
        for (rx in list) {
            val itemView = inflater.inflate(R.layout.item_discovered_receiver, container, false)
            val tvName = itemView.findViewById<TextView>(R.id.tvItemName)
            val tvMeta = itemView.findViewById<TextView>(R.id.tvItemMeta)
            val tvBadge = itemView.findViewById<TextView>(R.id.tvItemBadge)
            val btnCast = itemView.findViewById<TextView>(R.id.btnItemCast)

            tvName.text = rx.name
            tvMeta.text = "投屏码 ${rx.castCode}  ·  ${rx.ip}"
            tvBadge.text = if (rx.busy) "投屏中" else "在线"
            btnCast.text = if (rx.busy) "接管" else "投屏"

            val clickAction = View.OnClickListener {
                beginCastFlow(rx.ip, rx.port, rx.name)
            }
            itemView.setOnClickListener(clickAction)
            btnCast.setOnClickListener(clickAction)
            container.addView(itemView)
        }
    }

    private fun renderCastState(state: SenderUiState) {
        val isActive = state.state == CastConnectionState.CONNECTING ||
            state.state == CastConnectionState.CASTING

        binding.activeCastCard.visibility = if (isActive) View.VISIBLE else View.GONE
        binding.discoveryCard.visibility = if (isActive) View.GONE else View.VISIBLE
        binding.settingsSummaryCard.visibility = if (isActive) View.GONE else View.VISIBLE

        if (isActive) {
            discoveryManager.stop()
        } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            discoveryManager.startScanning()
        }

        if (!state.errorMessage.isNullOrBlank() && state.state == CastConnectionState.ERROR) {
            binding.tvErrorBanner.visibility = View.VISIBLE
            binding.tvErrorBanner.text = state.errorMessage
        } else {
            binding.tvErrorBanner.visibility = View.GONE
        }

        if (!isActive) {
            refreshLastConnectedCard()
            return
        }

        binding.tvActiveBadge.text = if (state.state == CastConnectionState.CONNECTING) {
            "● 正在建立局域网连接..."
        } else {
            "● 后台无损投屏运行中"
        }
        binding.tvActiveTitle.text = state.statusText
        val res = if (state.width > 0 && state.height > 0) "${state.width}×${state.height}" else "初始化中"
        val rttText = if (state.rttMs > 0) "${state.rttMs} ms" else "-- ms"
        binding.tvLiveMetricsLine.text = String.format(
            "%s · %s · %d fps · %.1f Mbps · 延迟 %s",
            res,
            state.codecLabel,
            state.actualFps,
            state.actualBitrateMbps,
            rttText
        )
        binding.tvStatAudio.text = when (state.audioMode) {
            AudioMode.SYSTEM_INTERNAL -> "系统内录 · 48kHz 无损 PCM"
            AudioMode.MICROPHONE -> "麦克风 · 48kHz 无损 PCM"
            AudioMode.MUTED -> "仅投画面（平板本地发声）"
        }
        binding.pbAudioLevel.progress = state.audioLevel
        binding.silentWarningBox.visibility = if (state.silentAudioWarning) View.VISIBLE else View.GONE
    }

    private fun beginCastFlow(ip: String, port: Int, name: String) {
        if (CastSessionBus.state.value.state == CastConnectionState.CONNECTING ||
            CastSessionBus.state.value.state == CastConnectionState.CASTING
        ) {
            Toast.makeText(this, "当前正在投屏中", Toast.LENGTH_SHORT).show()
            return
        }

        pendingTarget = PendingTarget(ip, port, name)

        val needed = mutableListOf<String>()
        if (selectedAudioMode != AudioMode.MUTED && !hasRecordAudioPermission()) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isNotEmpty()) {
            requestPermissionsLauncher.launch(needed.toTypedArray())
        } else {
            launchMediaProjectionPrompt(PendingTarget(ip, port, name))
        }
    }

    private fun launchMediaProjectionPrompt(target: PendingTarget) {
        pendingTarget = target
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun sendLiveAudioSwitch(mode: AudioMode) {
        selectedAudioMode = mode
        prefs.setAudioMode(mode)
        updateCompactSettingsSummary()
        val intent = Intent(this, CastForegroundService::class.java).apply {
            action = CastForegroundService.ACTION_SWITCH_AUDIO
            putExtra(CastForegroundService.EXTRA_AUDIO_MODE, mode.id)
        }
        startService(intent)
        Toast.makeText(this, "已切换为：${mode.label}", Toast.LENGTH_SHORT).show()
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    override fun onDestroy() {
        discoveryManager.release()
        super.onDestroy()
    }
}
