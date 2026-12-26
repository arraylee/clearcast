package com.clearcast.lancast.dlna

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** GENA subscriptions. Never follow callbacks to a host other than the subscriber. */
internal class DlnaEvents(private val snapshot: (String) -> String) {
    private val executor = Executors.newScheduledThreadPool(2)
    private val subscriptions = mutableMapOf<String, Subscription>()

    internal class Subscription(
        val path: String, val peer: InetAddress, val url: URI,
        val sid: String = "uuid:${UUID.randomUUID()}"
    ) {
        var expiresAt = 0L
        var lastSent: String? = null
        var seq = 0L
        var failures = 0
    }

    @Synchronized
    fun subscribe(path: String, peer: InetAddress, headers: Map<String, String>): Subscription? {
        if (path !in paths || executor.isShutdown) return null
        val sid = headers["sid"]
        val sub = if (sid != null) {
            if ("callback" in headers || "nt" in headers) return null
            subscriptions[sid]?.takeIf {
                it.path == path && it.peer == peer && it.expiresAt > System.nanoTime()
            } ?: return null
        } else {
            if (!headers["nt"].equals("upnp:event", true) || subscriptions.size >= 24) return null
            val callback = headers["callback"] ?: return null
            val uri = runCatching { URI(callback.substringAfter('<').substringBefore('>')) }.getOrNull()
                ?: return null
            if (!uri.scheme.equals("http", true) || uri.host != peer.hostAddress ||
                uri.rawUserInfo != null || uri.rawFragment != null ||
                (uri.port != -1 && uri.port !in 1..65535) || uri.toASCIIString().length > 2048) return null
            Subscription(path, peer, uri)
        }
        sub.expiresAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT)
        subscriptions[sub.sid] = sub
        return sub
    }

    @Synchronized
    fun unsubscribe(path: String, peer: InetAddress, sid: String?): Boolean {
        val sub = subscriptions[sid] ?: return false
        if (sub.path != path || sub.peer != peer) return false
        subscriptions.remove(sid)
        return true
    }

    // Start after the subscription response is flushed. One pending task at most per SID.
    @Synchronized
    fun schedule(sub: Subscription) {
        if (!executor.isShutdown && subscriptions[sub.sid] === sub) {
            executor.schedule({ tick(sub) }, if (sub.lastSent == null && sub.failures == 0) 0 else 400,
                TimeUnit.MILLISECONDS)
        }
    }

    private fun tick(sub: Subscription) {
        synchronized(this) {
            if (subscriptions[sub.sid] !== sub) return
            if (System.nanoTime() >= sub.expiresAt) {
                subscriptions.remove(sub.sid)
                return
            }
        }
        try {
            val body = snapshot(sub.path)
            if (body != sub.lastSent) {
                send(sub, body.toByteArray(Charsets.UTF_8))
                sub.seq = if (sub.seq == 0xffffffffL) 1 else sub.seq + 1
                sub.lastSent = body
                sub.failures = 0
            }
        } catch (_: Exception) {
            if (++sub.failures >= 3) {
                unsubscribe(sub.path, sub.peer, sub.sid)
                return
            }
        }
        schedule(sub)
    }

    private fun send(sub: Subscription, body: ByteArray) {
        val uri = sub.url
        val port = if (uri.port < 0) 80 else uri.port
        val target = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
        val request = "NOTIFY $target HTTP/1.1\r\nHOST: ${uri.host}:$port\r\n" +
            "CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\nCONTENT-LENGTH: ${body.size}\r\n" +
            "NT: upnp:event\r\nNTS: upnp:propchange\r\nSID: ${sub.sid}\r\nSEQ: ${sub.seq}\r\nConnection: close\r\n\r\n"
        Socket().use { socket ->
            socket.connect(InetSocketAddress(sub.peer, port), 1500)
            socket.soTimeout = 1500
            val out = socket.getOutputStream()
            out.write(request.toByteArray(Charsets.US_ASCII))
            out.write(body)
            out.flush()
            val input = socket.getInputStream()
            val first = StringBuilder()
            while (first.length < 80) {
                val c = input.read()
                if (c < 0 || c == 10) break
                first.append(c.toChar())
            }
            check(first.toString().substringAfter(' ').startsWith("2"))
        }
    }

    @Synchronized
    fun close() {
        subscriptions.clear()
        executor.shutdownNow()
    }

    companion object {
        const val TIMEOUT = 1800L
        private val paths = setOf("/avtransport/event", "/rendering/event", "/connmgr/event")

        fun event(path: String, state: DlnaPlaybackState, volume: Int = 0, muted: Boolean = false): String {
            val props = when (path) {
                "/connmgr/event" -> "<e:property><SourceProtocolInfo/></e:property>" +
                    "<e:property><SinkProtocolInfo>${DlnaXmlTemplates.SINK_PROTOCOL_INFO}</SinkProtocolInfo></e:property>" +
                    "<e:property><CurrentConnectionIDs>0</CurrentConnectionIDs></e:property>"
                "/rendering/event" -> change("RCS", """<Volume channel="Master" val="$volume"/><Mute channel="Master" val="${if (muted) 1 else 0}"/>""")
                else -> {
                    val duration = SoapXmlUtil.formatDurationMs(state.durationMs)
                    val track = if (state.active) 1 else 0
                    val status = if (state.errorMessage == null) "OK" else "ERROR_OCCURRED"
                    // Exclude positions (polled via GetPositionInfo) and transient signed URLs.
                    change("AVT", """<TransportState val="${state.transportState}"/><TransportStatus val="$status"/>""" +
                        """<TransportPlaySpeed val="${state.rate.wire}"/><CurrentPlayMode val="NORMAL"/>""" +
                        """<NumberOfTracks val="$track"/><CurrentTrack val="$track"/>""" +
                        """<CurrentTrackDuration val="$duration"/><CurrentMediaDuration val="$duration"/>""" +
                        """<CurrentTransportActions val="Play,Pause,Stop,Seek"/>""")
                }
            }
            return """<?xml version="1.0" encoding="utf-8"?><e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0">$props</e:propertyset>"""
        }

        private fun change(type: String, content: String): String {
            val event = """<Event xmlns="urn:schemas-upnp-org:metadata-1-0/$type/"><InstanceID val="0">$content</InstanceID></Event>"""
            return "<e:property><LastChange>${SoapXmlUtil.escapeXml(event)}</LastChange></e:property>"
        }
    }
}
