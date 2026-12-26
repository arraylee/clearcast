package com.clearcast.lancast.dlna

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight embedded HTTP + SOAP UPnP server (TCP port 53516) implementing
 * MediaRenderer:1 (AVTransport, RenderingControl, ConnectionManager).
 */
class DlnaHttpServer(
    private val deviceUuid: String,
    private val friendlyNameProvider: () -> String,
    private val videoPlayer: DlnaVideoPlayer,
    val port: Int = DEFAULT_PORT
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        workerPool = Executors.newFixedThreadPool(8)
        acceptThread = Thread({ runAcceptLoop() }, "ClearCast-DLNA-HTTP").apply { start() }
    }

    private fun runAcceptLoop() {
        try {
            val srv = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
            serverSocket = srv
            Log.i(TAG, "DLNA HTTP server listening on port $port")

            while (running.get()) {
                val client = srv.accept()
                workerPool?.execute { handleClient(client) }
            }
        } catch (e: Exception) {
            if (running.get()) Log.e(TAG, "DLNA HTTP accept loop stopped: ${e.message}")
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 8000
                val input = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()

                val reqLine = readAsciiLine(input) ?: return
                val parts = reqLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val path = parts[1].substringBefore("?")

                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                    }
                }

                val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_BODY_BYTES) ?: 0
                val bodyBytes = if (contentLength > 0) {
                    readExact(input, contentLength)
                } else if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
                    readChunkedBody(input)
                } else {
                    ByteArray(0)
                }
                val bodyText = String(bodyBytes, Charsets.UTF_8)

                when (method) {
                    "GET", "HEAD" -> handleGet(path, headOnly = (method == "HEAD"), out)
                    "POST" -> handlePost(path, headers, bodyText, out)
                    "SUBSCRIBE" -> handleSubscribe(headers, out)
                    "UNSUBSCRIBE" -> sendResponse(out, 200, "OK", "text/plain", ByteArray(0))
                    else -> sendResponse(out, 405, "Method Not Allowed", "text/plain", ByteArray(0))
                }
            } catch (e: Exception) {
                Log.w(TAG, "DLNA HTTP client error: ${e.message}")
            }
        }
    }

    private fun handleGet(path: String, headOnly: Boolean, out: OutputStream) {
        val xml = when (path) {
            "/description.xml" -> DlnaXmlTemplates.deviceDescription(deviceUuid, friendlyNameProvider())
            "/avtransport/scpd.xml" -> DlnaXmlTemplates.avTransportScpd()
            "/rendering/scpd.xml" -> DlnaXmlTemplates.renderingControlScpd()
            "/connmgr/scpd.xml" -> DlnaXmlTemplates.connectionManagerScpd()
            else -> null
        }
        if (xml == null) {
            sendResponse(out, 404, "Not Found", "text/plain", ByteArray(0))
            return
        }
        val bytes = xml.toByteArray(Charsets.UTF_8)
        sendResponse(out, 200, "OK", "text/xml; charset=\"utf-8\"", if (headOnly) ByteArray(0) else bytes, contentLengthOverride = bytes.size)
    }

    private fun handleSubscribe(headers: Map<String, String>, out: OutputStream) {
        val sid = headers["sid"]?.takeIf { it.isNotBlank() } ?: "uuid:${UUID.randomUUID()}"
        val extraHeaders = mapOf(
            "SID" to sid,
            "TIMEOUT" to "Second-1800"
        )
        sendResponse(out, 200, "OK", "text/plain", ByteArray(0), extraHeaders = extraHeaders)
    }

    private fun handlePost(path: String, headers: Map<String, String>, body: String, out: OutputStream) {
        val rawSoapAction = headers["soapaction"].orEmpty().trim().trim('"')
        val actionName = rawSoapAction.substringAfter('#', missingDelimiterValue = "")
            .ifBlank { inferActionFromBody(body) }

        val responseXml = when (path) {
            "/avtransport/control" -> handleAvTransportAction(actionName, body)
            "/rendering/control" -> handleRenderingAction(actionName, body)
            "/connmgr/control" -> handleConnectionManagerAction(actionName)
            else -> null
        }

        if (responseXml == null) {
            sendResponse(out, 404, "Not Found", "text/plain", ByteArray(0))
        } else {
            val bytes = responseXml.toByteArray(Charsets.UTF_8)
            sendResponse(out, 200, "OK", "text/xml; charset=\"utf-8\"", bytes)
        }
    }

    private fun handleAvTransportAction(action: String, body: String): String {
        val st = DlnaXmlTemplates.SERVICE_AV_TRANSPORT
        val cur = videoPlayer.state.value

        return when (action) {
            "SetAVTransportURI" -> {
                val uri = SoapXmlUtil.extractTagValue(body, "CurrentURI").orEmpty().trim()
                val meta = SoapXmlUtil.extractTagValue(body, "CurrentURIMetaData").orEmpty()
                if (uri.isNotBlank()) {
                    // Auto-play on SetAVTransportURI so apps that omit a follow-up Play still start immediately
                    videoPlayer.setUriAndPrepare(uri, meta, autoPlay = true)
                }
                SoapXmlUtil.wrapSoapResponse(st, action, "")
            }
            "SetNextAVTransportURI" -> {
                val next = SoapXmlUtil.extractTagValue(body, "NextURI").orEmpty().trim()
                val meta = SoapXmlUtil.extractTagValue(body, "NextURIMetaData").orEmpty()
                if (next.isNotBlank()) {
                    videoPlayer.setNextUri(next, meta)
                }
                SoapXmlUtil.wrapSoapResponse(st, action, "")
            }
            "Play" -> {
                videoPlayer.play()
                SoapXmlUtil.wrapSoapResponse(st, action, "")
            }
            "Pause" -> {
                videoPlayer.pause()
                SoapXmlUtil.wrapSoapResponse(st, action, "")
            }
            "Stop" -> {
                videoPlayer.stop()
                SoapXmlUtil.wrapSoapResponse(st, action, "")
            }
            "Seek" -> {
                val target = SoapXmlUtil.extractTagValue(body, "Target")
                videoPlayer.seekTo(SoapXmlUtil.parseTimeToMs(target))
                SoapXmlUtil.wrapSoapResponse(st, action, "")
            }
            "GetTransportInfo" -> {
                val xml = """
                    <CurrentTransportState>${cur.transportState}</CurrentTransportState>
                    <CurrentTransportStatus>OK</CurrentTransportStatus>
                    <CurrentSpeed>1</CurrentSpeed>
                """.trimIndent()
                SoapXmlUtil.wrapSoapResponse(st, action, xml)
            }
            "GetPositionInfo" -> {
                val durStr = SoapXmlUtil.formatDurationMs(cur.durationMs)
                val posStr = SoapXmlUtil.formatDurationMs(cur.positionMs)
                val xml = """
                    <Track>1</Track>
                    <TrackDuration>$durStr</TrackDuration>
                    <TrackMetaData>${SoapXmlUtil.escapeXml(cur.metadata)}</TrackMetaData>
                    <TrackURI>${SoapXmlUtil.escapeXml(cur.uri)}</TrackURI>
                    <RelTime>$posStr</RelTime>
                    <AbsTime>$posStr</AbsTime>
                    <RelCount>2147483647</RelCount>
                    <AbsCount>2147483647</AbsCount>
                """.trimIndent()
                SoapXmlUtil.wrapSoapResponse(st, action, xml)
            }
            "GetMediaInfo" -> {
                val durStr = SoapXmlUtil.formatDurationMs(cur.durationMs)
                val xml = """
                    <NrTracks>${if (cur.active) 1 else 0}</NrTracks>
                    <MediaDuration>$durStr</MediaDuration>
                    <CurrentURI>${SoapXmlUtil.escapeXml(cur.uri)}</CurrentURI>
                    <CurrentURIMetaData>${SoapXmlUtil.escapeXml(cur.metadata)}</CurrentURIMetaData>
                    <NextURI></NextURI>
                    <NextURIMetaData></NextURIMetaData>
                    <PlayMedium>NETWORK</PlayMedium>
                    <RecordMedium>NOT_IMPLEMENTED</RecordMedium>
                    <WriteStatus>NOT_IMPLEMENTED</WriteStatus>
                """.trimIndent()
                SoapXmlUtil.wrapSoapResponse(st, action, xml)
            }
            "GetDeviceCapabilities" -> {
                val xml = """
                    <PlayMedia>NETWORK</PlayMedia>
                    <RecMedia>NOT_IMPLEMENTED</RecMedia>
                    <RecQualityModes>NOT_IMPLEMENTED</RecQualityModes>
                """.trimIndent()
                SoapXmlUtil.wrapSoapResponse(st, action, xml)
            }
            "GetCurrentTransportActions" -> {
                SoapXmlUtil.wrapSoapResponse(st, action, "<Actions>Play,Stop,Pause,Seek</Actions>")
            }
            else -> SoapXmlUtil.wrapSoapResponse(st, action.ifBlank { "Action" }, "")
        }
    }

    private fun handleRenderingAction(action: String, body: String): String {
        val st = DlnaXmlTemplates.SERVICE_RENDERING_CONTROL
        return when (action) {
            "GetVolume" -> {
                val vol = videoPlayer.getVolumePercent()
                SoapXmlUtil.wrapSoapResponse(st, action, "<CurrentVolume>$vol</CurrentVolume>")
            }
            "SetVolume" -> {
                val desired = SoapXmlUtil.extractTagValue(body, "DesiredVolume")?.toIntOrNull()
                if (desired != null) videoPlayer.setVolumePercent(desired)
                SoapXmlUtil.wrapSoapResponse(st, action, "")
            }
            "GetMute" -> {
                val m = if (videoPlayer.isMuted()) 1 else 0
                SoapXmlUtil.wrapSoapResponse(st, action, "<CurrentMute>$m</CurrentMute>")
            }
            "SetMute" -> {
                val desired = SoapXmlUtil.extractTagValue(body, "DesiredMute")?.trim()
                val mute = desired == "1" || desired.equals("true", ignoreCase = true)
                videoPlayer.setMuted(mute)
                SoapXmlUtil.wrapSoapResponse(st, action, "")
            }
            else -> SoapXmlUtil.wrapSoapResponse(st, action.ifBlank { "Action" }, "")
        }
    }

    private fun handleConnectionManagerAction(action: String): String {
        val st = DlnaXmlTemplates.SERVICE_CONNECTION_MANAGER
        return when (action) {
            "GetProtocolInfo" -> {
                val xml = """
                    <Source></Source>
                    <Sink>${SoapXmlUtil.escapeXml(DlnaXmlTemplates.SINK_PROTOCOL_INFO)}</Sink>
                """.trimIndent()
                SoapXmlUtil.wrapSoapResponse(st, action, xml)
            }
            "GetCurrentConnectionIDs" -> {
                SoapXmlUtil.wrapSoapResponse(st, action, "<ConnectionIDs>0</ConnectionIDs>")
            }
            "GetCurrentConnectionInfo" -> {
                val xml = """
                    <RcsID>0</RcsID>
                    <AVTransportID>0</AVTransportID>
                    <ProtocolInfo></ProtocolInfo>
                    <PeerConnectionManager></PeerConnectionManager>
                    <PeerConnectionID>-1</PeerConnectionID>
                    <Direction>Input</Direction>
                    <Status>OK</Status>
                """.trimIndent()
                SoapXmlUtil.wrapSoapResponse(st, action, xml)
            }
            else -> SoapXmlUtil.wrapSoapResponse(st, action.ifBlank { "Action" }, "")
        }
    }

    private fun inferActionFromBody(body: String): String {
        val m = Regex("<(?:[A-Za-z0-9_\\-]+:)?([A-Za-z0-9_]+)\\s+xmlns(?::[A-Za-z0-9_\\-]+)?=\"urn:schemas-upnp-org:service:").find(body)
        return m?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun sendResponse(
        out: OutputStream,
        statusCode: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
        contentLengthOverride: Int = body.size
    ) {
        val header = buildString {
            append("HTTP/1.1 ").append(statusCode).append(" ").append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(contentLengthOverride).append("\r\n")
            append("Server: Android/7.0 UPnP/1.0 ClearCast/1.1\r\n")
            append("EXT:\r\n")
            for ((k, v) in extraHeaders) {
                append(k).append(": ").append(v).append("\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) {
            out.write(body)
        }
        out.flush()
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("UTF-8")
            }
            if (b == '\n'.code) {
                val arr = baos.toByteArray()
                val len = if (prev == '\r'.code && arr.isNotEmpty()) arr.size - 1 else arr.size
                return String(arr, 0, len, Charsets.UTF_8)
            }
            baos.write(b)
            prev = b
        }
    }

    private fun readExact(input: BufferedInputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val r = input.read(buf, offset, count - offset)
            if (r <= 0) break
            offset += r
        }
        return if (offset == count) buf else buf.copyOf(offset)
    }

    private fun readChunkedBody(input: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (out.size() < MAX_BODY_BYTES) {
            val sizeLine = readAsciiLine(input)?.trim() ?: break
            val size = sizeLine.substringBefore(';').toIntOrNull(16) ?: break
            if (size <= 0) {
                readAsciiLine(input)
                break
            }
            val chunk = readExact(input, size.coerceAtMost(MAX_BODY_BYTES - out.size()))
            out.write(chunk)
            readAsciiLine(input) // trailing CRLF
        }
        return out.toByteArray()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        workerPool?.shutdownNow()
        workerPool = null
    }

    companion object {
        private const val TAG = "DlnaHttpServer"
        const val DEFAULT_PORT = 53516
        private const val MAX_BODY_BYTES = 256 * 1024
    }
}
