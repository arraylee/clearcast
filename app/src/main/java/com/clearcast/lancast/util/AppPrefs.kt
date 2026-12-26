package com.clearcast.lancast.util

import android.content.Context
import com.clearcast.lancast.protocol.AudioMode
import com.clearcast.lancast.protocol.QualityPreset
import java.util.UUID

class AppPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("lancast_prefs", Context.MODE_PRIVATE)

    fun getDeviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString().take(12)
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    fun getPreferredRole(): DeviceRole? {
        return when (prefs.getString(KEY_ROLE, null)) {
            DeviceRole.SENDER.name -> DeviceRole.SENDER
            DeviceRole.RECEIVER.name -> DeviceRole.RECEIVER
            else -> null
        }
    }

    fun setPreferredRole(role: DeviceRole) {
        prefs.edit().putString(KEY_ROLE, role.name).apply()
    }

    fun getDeviceName(defaultName: String): String {
        return prefs.getString(KEY_DEVICE_NAME, null)?.takeIf { it.isNotBlank() } ?: defaultName
    }

    fun setDeviceName(name: String) {
        prefs.edit().putString(KEY_DEVICE_NAME, name.trim()).apply()
    }

    fun getQualityPreset(): QualityPreset {
        return QualityPreset.fromId(prefs.getString(KEY_PRESET, null))
    }

    fun setQualityPreset(preset: QualityPreset) {
        prefs.edit().putString(KEY_PRESET, preset.id).apply()
    }

    fun getAudioMode(): AudioMode {
        return AudioMode.fromId(prefs.getString(KEY_AUDIO_MODE, null))
    }

    fun setAudioMode(mode: AudioMode) {
        prefs.edit().putString(KEY_AUDIO_MODE, mode.id).apply()
    }

    fun getLastReceiverIp(): String? = prefs.getString(KEY_LAST_IP, null)?.takeIf { it.isNotBlank() }

    fun getLastReceiverName(): String? = prefs.getString(KEY_LAST_NAME, null)?.takeIf { it.isNotBlank() }

    fun saveLastReceiver(ip: String, name: String) {
        prefs.edit()
            .putString(KEY_LAST_IP, ip.trim())
            .putString(KEY_LAST_NAME, name.trim())
            .apply()
    }

    companion object {
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_ROLE = "preferred_role"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_PRESET = "quality_preset"
        private const val KEY_AUDIO_MODE = "audio_mode"
        private const val KEY_LAST_IP = "last_receiver_ip"
        private const val KEY_LAST_NAME = "last_receiver_name"
    }
}
