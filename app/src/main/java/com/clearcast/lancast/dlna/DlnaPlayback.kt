package com.clearcast.lancast.dlna

/** DLNA sends fractional speeds as strings. Some controllers use decimal notation. */
enum class PlaybackRate(val factor: Float, val wire: String, val label: String) {
    NORMAL(1f, "1", "1×"),
    ONE_HALF(1.5f, "3/2", "1.5×"),
    DOUBLE(2f, "2", "2×"),
    TRIPLE(3f, "3", "3×"),
    QUADRUPLE(4f, "4", "4×");

    fun step(delta: Int) = entries[(ordinal + delta).coerceIn(0, entries.lastIndex)]
    fun next() = entries[(ordinal + 1) % entries.size]

    companion object {
        fun parse(value: String?): PlaybackRate? {
            if (value.isNullOrBlank()) return NORMAL
            val parts = value.trim().split('/', limit = 2)
            val num = parts[0].toFloatOrNull() ?: return null
            val den = if (parts.size == 1) 1f else parts[1].toFloatOrNull() ?: return null
            return entries.firstOrNull { den > 0 && it.factor == num / den }
        }
    }
}

internal object DlnaMedia {
    fun isHttp(url: String) = (url.startsWith("https://", true) || url.startsWith("http://", true)) &&
        url.substringAfter("://").substringBefore('/').isNotBlank() && url.none { it < ' ' }

    fun url(body: String, tag: String, metadata: String): String? {
        val primary = SoapXmlUtil.extractTagValue(body, tag)?.trim().orEmpty()
        if (primary.isNotBlank()) return primary.takeIf(::isHttp)
        return SoapXmlUtil.extractTagValue(metadata, "res")?.trim()?.takeIf(::isHttp)
    }

    fun isHls(uri: String, metadata: String): Boolean {
        val path = uri.substringBefore('?').substringBefore('#')
        return path.endsWith(".m3u8", true) || path.endsWith(".m3u", true) ||
            (metadata.contains("mpegurl", true) && !path.endsWith(".mp4", true))
    }
}

/** A new valid media URI always wins. Ignore only the outgoing phone's late
 * teardown commands for a short interval. Other controllers remain usable. */
internal class TransportSession(private val clock: () -> Long = System::nanoTime) {
    private var current: java.net.InetAddress? = null
    private var previous: java.net.InetAddress? = null
    private var switchedAt = 0L

    fun handoff(peer: java.net.InetAddress) {
        if (peer == current) return
        previous = current
        current = peer
        switchedAt = clock()
    }

    fun isLateCommand(peer: java.net.InetAddress, action: String): Boolean =
        previous == peer && clock() - switchedAt < 5_000_000_000L &&
            (action == "Stop" || action == "Pause" || action == "Seek" || action == "SetNextAVTransportURI")
}
