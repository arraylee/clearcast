package com.clearcast.lancast.util

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build

enum class DeviceRole {
    SENDER,
    RECEIVER
}

object DeviceRoleDetector {
    private val TV_BRAND_HINTS = listOf(
        "xgimi", "sony", "bravia", "jmgo", "dangbei", "fengmi", "formovie", "vidda", "changhong",
        "hisense", "tcl", "skyworth", "konka", "haier", "benq", "epson"
    )

    fun detectDefaultRole(context: Context): DeviceRole {
        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        if (uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) {
            return DeviceRole.RECEIVER
        }

        val pm = context.packageManager
        val hasTouch = pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        if (!hasTouch) {
            return DeviceRole.RECEIVER
        }

        @Suppress("DEPRECATION")
        if (pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
        ) {
            return DeviceRole.RECEIVER
        }

        val fingerprint = "${Build.MANUFACTURER} ${Build.BRAND} ${Build.MODEL} ${Build.DEVICE}".lowercase()
        if (TV_BRAND_HINTS.any { fingerprint.contains(it) }) {
            return DeviceRole.RECEIVER
        }

        return DeviceRole.SENDER
    }

    fun defaultFriendlyName(role: DeviceRole): String {
        val brand = (Build.BRAND ?: "").lowercase()
        val manufacturer = (Build.MANUFACTURER ?: "").lowercase()
        val model = (Build.MODEL ?: "").trim()

        return when (role) {
            DeviceRole.RECEIVER -> when {
                brand.contains("xgimi") || manufacturer.contains("xgimi") ->
                    if (model.isNotEmpty()) "极米投影仪 ($model)" else "极米投影仪"
                brand.contains("sony") || manufacturer.contains("sony") || model.lowercase().startsWith("kd-") ->
                    if (model.isNotEmpty()) "索尼电视 ($model)" else "索尼电视"
                model.isNotEmpty() -> "大屏接收端 ($model)"
                else -> "局域网接收端"
            }
            DeviceRole.SENDER -> when {
                brand.contains("xiaomi") || brand.contains("redmi") || manufacturer.contains("xiaomi") ->
                    if (model.isNotEmpty()) "小米平板 ($model)" else "小米平板"
                model.isNotEmpty() -> model
                else -> "平板发射端"
            }
        }
    }
}
