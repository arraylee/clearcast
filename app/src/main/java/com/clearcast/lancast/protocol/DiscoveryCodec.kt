package com.clearcast.lancast.protocol

import org.json.JSONArray
import org.json.JSONObject

object DiscoveryCodec {
    fun buildProbe(): ByteArray {
        val json = JSONObject()
            .put("t", "probe")
            .put("v", CastProtocol.PROTOCOL_VERSION)
            .toString()
        return (CastProtocol.DISCOVERY_MAGIC + json).toByteArray(Charsets.UTF_8)
    }

    fun buildAnnounce(receiver: DiscoveredReceiver): ByteArray {
        val codecs = JSONArray()
        receiver.codecs.forEach { codecs.put(it) }
        val json = JSONObject()
            .put("t", "announce")
            .put("v", CastProtocol.PROTOCOL_VERSION)
            .put("id", receiver.id)
            .put("name", receiver.name)
            .put("ip", receiver.ip)
            .put("port", receiver.port)
            .put("code", receiver.castCode)
            .put("busy", receiver.busy)
            .put("codecs", codecs)
            .put("maxW", receiver.maxWidth)
            .put("maxH", receiver.maxHeight)
            .toString()
        return (CastProtocol.DISCOVERY_MAGIC + json).toByteArray(Charsets.UTF_8)
    }

    fun parseMessage(data: ByteArray, length: Int, senderIp: String): ParsedDiscovery? {
        if (length <= CastProtocol.DISCOVERY_MAGIC.length) return null
        val text = String(data, 0, length, Charsets.UTF_8)
        if (!text.startsWith(CastProtocol.DISCOVERY_MAGIC)) return null
        val jsonStr = text.substring(CastProtocol.DISCOVERY_MAGIC.length)
        return try {
            val obj = JSONObject(jsonStr)
            when (obj.optString("t")) {
                "probe" -> ParsedDiscovery.Probe(senderIp)
                "announce" -> {
                    val advertisedIp = obj.optString("ip").takeIf { it.isNotBlank() } ?: senderIp
                    val arr = obj.optJSONArray("codecs")
                    val codecs = mutableListOf<String>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            arr.optString(i)?.takeIf { it.isNotBlank() }?.let { codecs.add(it) }
                        }
                    }
                    if (codecs.isEmpty()) codecs.add("video/avc")
                    val receiver = DiscoveredReceiver(
                        id = obj.optString("id", advertisedIp),
                        name = obj.optString("name", "极米投影仪"),
                        ip = advertisedIp,
                        port = obj.optInt("port", CastProtocol.STREAM_PORT),
                        castCode = obj.optString("code", ResolutionPlanner.generateCastCode(advertisedIp)),
                        busy = obj.optBoolean("busy", false),
                        codecs = codecs,
                        maxWidth = obj.optInt("maxW", 1920),
                        maxHeight = obj.optInt("maxH", 1200),
                        lastSeenMs = System.currentTimeMillis()
                    )
                    ParsedDiscovery.Announce(receiver)
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    sealed class ParsedDiscovery {
        data class Probe(val fromIp: String) : ParsedDiscovery()
        data class Announce(val receiver: DiscoveredReceiver) : ParsedDiscovery()
    }
}
