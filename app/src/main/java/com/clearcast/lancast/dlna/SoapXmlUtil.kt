package com.clearcast.lancast.dlna

import java.util.Locale

/**
 * Helper utilities for UPnP / DLNA SOAP XML parsing, DIDL-Lite metadata decoding,
 * and HH:MM:SS duration formatting.
 */
object SoapXmlUtil {
    private val bodyAction = Regex("""<(?:[\w.-]+:)?Body\b[^>]*>\s*<(?:[\w.-]+:)?([A-Za-z_]\w*)\b""", RegexOption.IGNORE_CASE)
    private val actionToken = Regex("[A-Za-z_][A-Za-z0-9_]{0,63}")

    fun action(header: String?, body: String): String {
        val token = header.orEmpty().substringAfterLast('#').trim { it.isWhitespace() || it == '"' || it.code == 39 }
        if (actionToken.matches(token)) return token
        return bodyAction.find(body)?.groupValues?.get(1)?.takeIf { actionToken.matches(it) }.orEmpty()
    }

    fun escapeXml(input: String): String {
        val sb = StringBuilder(input.length + 16)
        for (ch in input) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun unescapeXml(input: String): String {
        var text = input.trim()
        if (text.startsWith("<![CDATA[") && text.endsWith("]]>")) {
            return text.substring(9, text.length - 3)
        }
        if (!text.contains('&')) return text
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            if (text[i] == '&') {
                val semi = text.indexOf(';', i + 1)
                if (semi in (i + 2)..(i + 12)) {
                    val entity = text.substring(i + 1, semi)
                    val decoded = when {
                        entity == "amp" -> "&"
                        entity == "lt" -> "<"
                        entity == "gt" -> ">"
                        entity == "quot" -> "\""
                        entity == "apos" -> "'"
                        entity.startsWith("#x") || entity.startsWith("#X") ->
                            entity.substring(2).toIntOrNull(16)?.toChar()?.toString()
                        entity.startsWith("#") ->
                            entity.substring(1).toIntOrNull()?.toChar()?.toString()
                        else -> null
                    }
                    if (decoded != null) {
                        sb.append(decoded)
                        i = semi + 1
                        continue
                    }
                }
            }
            sb.append(text[i])
            i++
        }
        return sb.toString()
    }

    /**
     * Extracts the inner text of an XML element (namespace-prefix agnostic, e.g. <CurrentURI> or <u:CurrentURI>).
     */
    fun extractTagValue(xml: String, localName: String): String? {
        val regex = Regex(
            "<(?:[A-Za-z0-9_\\-]+:)?${Regex.escape(localName)}(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9_\\-]+:)?${Regex.escape(localName)}\\s*>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        val match = regex.find(xml) ?: return null
        return unescapeXml(match.groupValues[1])
    }

    /**
     * Extracts a human-readable media title from DIDL-Lite metadata (often XML-escaped once or twice).
     */
    fun extractTitleFromMetadata(metadata: String?): String? {
        if (metadata.isNullOrBlank()) return null
        val direct = extractTagValue(metadata, "title")
        if (!direct.isNullOrBlank()) return direct.trim()
        val unescaped = unescapeXml(metadata)
        return extractTagValue(unescaped, "title")?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun formatDurationMs(ms: Long): String {
        if (ms <= 0L) return "00:00:00"
        val totalSec = ms / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    fun parseTimeToMs(timeStr: String?): Long {
        if (timeStr.isNullOrBlank()) return 0L
        val clean = timeStr.trim().substringBefore('.')
        val parts = clean.split(':')
        return try {
            when (parts.size) {
                3 -> {
                    val h = parts[0].toLong()
                    val m = parts[1].toLong()
                    val s = parts[2].toLong()
                    ((h * 3600L) + (m * 60L) + s) * 1000L
                }
                2 -> {
                    val m = parts[0].toLong()
                    val s = parts[1].toLong()
                    ((m * 60L) + s) * 1000L
                }
                1 -> parts[0].toLong() * 1000L
                else -> 0L
            }.coerceAtLeast(0L)
        } catch (_: Exception) {
            0L
        }
    }

    fun wrapSoapResponse(serviceType: String, actionName: String, bodyXml: String): String {
        return """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:${actionName}Response xmlns:u="$serviceType">$bodyXml</u:${actionName}Response>
  </s:Body>
</s:Envelope>"""
    }
}
