package com.clearcast.lancast.protocol

import org.json.JSONArray
import org.json.JSONObject

/**
 * Quality presets tailored for Xiaomi Pad online classes -> XGIMI Projector.
 */
enum class QualityPreset(
    val id: String,
    val label: String,
    val subtitle: String,
    val maxLongEdge: Int,
    val bitrateMbps: Int,
    val fps: Int,
    val preferHevc: Boolean
) {
    CLASS_CRISP(
        id = "class_crisp",
        label = "超清网课",
        subtitle = "1080P 原比 · 20Mbps · 30帧 · 文字锐利省电",
        maxLongEdge = 1920,
        bitrateMbps = 20,
        fps = 30,
        preferHevc = false
    ),
    ULTRA_60(
        id = "ultra_60",
        label = "原画 60 帧",
        subtitle = "1080P 原比 · 30Mbps · 60帧 · 顺滑板书动画",
        maxLongEdge = 1920,
        bitrateMbps = 30,
        fps = 60,
        preferHevc = false
    ),
    NATIVE_2K(
        id = "native_2k",
        label = "2K 极清无损感",
        subtitle = "最高 2K 原比 · 35Mbps · 30帧 · 推荐 5G Wi-Fi",
        maxLongEdge = 2560,
        bitrateMbps = 35,
        fps = 30,
        preferHevc = true
    ),
    ECO_WIFI(
        id = "eco_wifi",
        label = "流畅稳连",
        subtitle = "1600P 原比 · 10Mbps · 30帧 · 弱网不卡顿",
        maxLongEdge = 1600,
        bitrateMbps = 10,
        fps = 30,
        preferHevc = false
    );

    val bitrateBps: Int get() = bitrateMbps * 1_000_000

    companion object {
        fun fromId(id: String?): QualityPreset = entries.firstOrNull { it.id == id } ?: CLASS_CRISP
    }
}

/**
 * Audio capture strategy for Xiaomi Pad.
 */
enum class AudioMode(
    val id: String,
    val label: String,
    val subtitle: String
) {
    SYSTEM_INTERNAL(
        id = "internal",
        label = "系统内录（无损 PCM）",
        subtitle = "48kHz 16-bit 立体声无损直传，零环境杂音（推荐）"
    ),
    MICROPHONE(
        id = "mic",
        label = "麦克风采集（无损 PCM）",
        subtitle = "兼容禁止内录的互动直播课（如部分实时语音课堂）"
    ),
    MUTED(
        id = "muted",
        label = "仅投画面（平板本地出声）",
        subtitle = "适合平板戴耳机听课、大屏看课件"
    );

    companion object {
        fun fromId(id: String?): AudioMode = entries.firstOrNull { it.id == id } ?: SYSTEM_INTERNAL
    }
}

data class DiscoveredReceiver(
    val id: String,
    val name: String,
    val ip: String,
    val port: Int,
    val castCode: String,
    val busy: Boolean = false,
    val codecs: List<String> = listOf("video/avc"),
    val maxWidth: Int = 1920,
    val maxHeight: Int = 1200,
    val lastSeenMs: Long = System.currentTimeMillis()
)

data class HelloMessage(
    val senderName: String,
    val protocolVersion: Int = CastProtocol.PROTOCOL_VERSION,
    val presetId: String = QualityPreset.CLASS_CRISP.id,
    val audioModeId: String = AudioMode.SYSTEM_INTERNAL.id
) {
    fun toJsonBytes(): ByteArray {
        val obj = JSONObject()
            .put("senderName", senderName)
            .put("v", protocolVersion)
            .put("preset", presetId)
            .put("audioMode", audioModeId)
        return obj.toString().toByteArray(Charsets.UTF_8)
    }

    companion object {
        fun fromJsonBytes(bytes: ByteArray): HelloMessage {
            val obj = JSONObject(String(bytes, Charsets.UTF_8))
            return HelloMessage(
                senderName = obj.optString("senderName", "小米平板"),
                protocolVersion = obj.optInt("v", 1),
                presetId = obj.optString("preset", QualityPreset.CLASS_CRISP.id),
                audioModeId = obj.optString("audioMode", AudioMode.SYSTEM_INTERNAL.id)
            )
        }
    }
}

data class WelcomeMessage(
    val receiverName: String,
    val protocolVersion: Int = CastProtocol.PROTOCOL_VERSION,
    val codecs: List<String> = listOf("video/avc"),
    val maxWidth: Int = 1920,
    val maxHeight: Int = 1200
) {
    fun toJsonBytes(): ByteArray {
        val arr = JSONArray()
        codecs.forEach { arr.put(it) }
        val obj = JSONObject()
            .put("receiverName", receiverName)
            .put("v", protocolVersion)
            .put("codecs", arr)
            .put("maxW", maxWidth)
            .put("maxH", maxHeight)
        return obj.toString().toByteArray(Charsets.UTF_8)
    }

    companion object {
        fun fromJsonBytes(bytes: ByteArray): WelcomeMessage {
            val obj = JSONObject(String(bytes, Charsets.UTF_8))
            val arr = obj.optJSONArray("codecs")
            val codecs = mutableListOf<String>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optString(i)?.takeIf { it.isNotBlank() }?.let { codecs.add(it) }
                }
            }
            if (codecs.isEmpty()) codecs.add("video/avc")
            return WelcomeMessage(
                receiverName = obj.optString("receiverName", "极米投影仪"),
                protocolVersion = obj.optInt("v", 1),
                codecs = codecs,
                maxWidth = obj.optInt("maxW", 1920),
                maxHeight = obj.optInt("maxH", 1200)
            )
        }
    }
}
