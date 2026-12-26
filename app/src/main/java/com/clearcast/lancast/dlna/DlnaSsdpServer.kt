package com.clearcast.lancast.dlna

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import com.clearcast.lancast.util.NetworkUtils
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Standard UPnP SSDP responder & announcer on 239.255.255.250:1900.
 * Makes ClearCast discoverable by Tencent Video, iQIYI, Bilibili, Youku, MangoTV, Baidu Netdisk, etc.
 */
class DlnaSsdpServer(
    private val context: Context,
    private val deviceUuid: String,
    private val httpPort: Int
) {
    private val running = AtomicBoolean(false)
    private var socket: MulticastSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var listenThread: Thread? = null
    @Volatile private var announcer: ScheduledThreadPoolExecutor? = null
    private val pendingRefresh = AtomicBoolean(false)

    private val advertisedTargets = listOf(
        "upnp:rootdevice",
        "uuid:$deviceUuid",
        DlnaXmlTemplates.DEVICE_TYPE_RENDERER,
        DlnaXmlTemplates.SERVICE_AV_TRANSPORT,
        DlnaXmlTemplates.SERVICE_RENDERING_CONTROL,
        DlnaXmlTemplates.SERVICE_CONNECTION_MANAGER
    )

    fun start() {
        if (!running.compareAndSet(false, true)) return
        multicastLock = NetworkUtils.acquireMulticastLock(context, "ClearCastDlnaSsdp")

        val mSocket = try {
            MulticastSocket(null).apply {
                reuseAddress = true
                soTimeout = 1500
                bind(InetSocketAddress(SSDP_PORT))
                joinOnActiveLanInterfaces(this)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed binding SSDP multicast socket: ${e.message}")
            runCatching { multicastLock?.release() }
            multicastLock = null
            running.set(false)
            return
        }
        socket = mSocket

        listenThread = Thread({ runListenLoop(mSocket) }, "ClearCast-SSDP-Rx").apply { start() }
        announcer = ScheduledThreadPoolExecutor(1) { task -> Thread(task, "ClearCast-SSDP-Tx") }.apply {
            scheduleWithFixedDelay({ advertise(mSocket) }, 0, 12, TimeUnit.SECONDS)
        }
        refresh()
    }

    private fun joinOnActiveLanInterfaces(ms: MulticastSocket) {
        val group = InetAddress.getByName(SSDP_MULTICAST_ADDR)
        val groupAddr = InetSocketAddress(group, SSDP_PORT)
        var joinedAny = false
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback || ni.isVirtual || !ni.supportsMulticast()) continue
                val hasIpv4 = ni.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress }
                if (!hasIpv4) continue
                runCatching {
                    ms.joinGroup(groupAddr, ni)
                    joinedAny = true
                }
            }
        } catch (_: Exception) {
            // fallback below
        }
        if (!joinedAny) {
            @Suppress("DEPRECATION")
            runCatching { ms.joinGroup(group) }
        }
    }

    private fun runListenLoop(ms: MulticastSocket) {
        val buf = ByteArray(4096)
        while (running.get()) {
            try {
                val packet = DatagramPacket(buf, buf.size)
                ms.receive(packet)
                val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
                if (!msg.startsWith("M-SEARCH", ignoreCase = true)) continue
                handleMSearch(ms, msg, packet.address, packet.port)
            } catch (_: SocketTimeoutException) {
                // normal timeout cycle
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "SSDP receive error: ${e.message}")
            }
        }
    }

    private fun handleMSearch(ms: MulticastSocket, request: String, replyAddr: InetAddress, replyPort: Int) {
        val ip = NetworkUtils.getLocalIpv4Address() ?: return
        val st = extractHeader(request, "ST")?.trim() ?: return

        val targetsToSend = when {
            st.equals("ssdp:all", ignoreCase = true) -> advertisedTargets
            advertisedTargets.any { it.equals(st, ignoreCase = true) } ->
                listOf(advertisedTargets.first { it.equals(st, ignoreCase = true) })
            else -> emptyList()
        }

        if (targetsToSend.isEmpty() || replyPort == 0 || replyAddr.isMulticastAddress) return
        val replies = targetsToSend.map { buildSearchResponse(ip, it).toByteArray(Charsets.UTF_8) }
        fun respond() {
            if (!running.get() || ms.isClosed) return
            for (bytes in replies) {
                runCatching { ms.send(DatagramPacket(bytes, bytes.size, replyAddr, replyPort)) }
            }
        }
        respond()
        // Many TV receivers reply simultaneously. Repeat only a targeted LAN response,
        // never an ssdp:all burst. Bound the backlog even on a busy network.
        val worker = announcer ?: return
        if (replies.size == 1 && replyAddr.isSiteLocalAddress && worker.queue.size < 32) {
            worker.schedule({ respond() }, 220, TimeUnit.MILLISECONDS)
        }
        Log.d(TAG, "Answered search for " + when {
            replies.size > 1 -> "all"
            st.startsWith("uuid:", true) -> "uuid"
            else -> targetsToSend.first().substringAfterLast("org:")
        })
    }

    // A newly opened picker can miss the previous announcement. Re-advertise on
    // transitions without changing the renderer UUID or withdrawing the old entry.
    fun refresh() {
        val ms = socket ?: return
        val worker = announcer ?: return
        if (!running.get() || !pendingRefresh.compareAndSet(false, true)) return
        worker.schedule({
            pendingRefresh.set(false)
            advertise(ms)
        }, 650, TimeUnit.MILLISECONDS)
    }

    private fun advertise(ms: MulticastSocket) {
        if (!running.get() || ms.isClosed) return
        val ip = NetworkUtils.getLocalIpv4Address() ?: return
        runCatching {
            val group = InetAddress.getByName(SSDP_MULTICAST_ADDR)
            for (target in advertisedTargets) {
                val bytes = buildNotify(ip, target, alive = true).toByteArray(Charsets.UTF_8)
                ms.send(DatagramPacket(bytes, bytes.size, group, SSDP_PORT))
            }
        }.onFailure { if (running.get()) Log.w(TAG, "SSDP announcement failed") }
    }

    private fun buildSearchResponse(ip: String, st: String): String {
        val usn = if (st.startsWith("uuid:")) st else "uuid:$deviceUuid::$st"
        return buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("CACHE-CONTROL: max-age=1800\r\n")
            append("DATE: ").append(httpDateNow()).append("\r\n")
            append("EXT:\r\n")
            append("LOCATION: http://").append(ip).append(":").append(httpPort).append(DlnaXmlTemplates.DESCRIPTION_PATH).append("\r\n")
            append("SERVER: Android/7.0 UPnP/1.0 ClearCast/1.3\r\n")
            append("ST: ").append(st).append("\r\n")
            append("USN: ").append(usn).append("\r\n")
            append("CONTENT-LENGTH: 0\r\n\r\n")
        }
    }

    private fun buildNotify(ip: String, nt: String, alive: Boolean): String {
        val usn = if (nt.startsWith("uuid:")) nt else "uuid:$deviceUuid::$nt"
        return buildString {
            append("NOTIFY * HTTP/1.1\r\n")
            append("HOST: ").append(SSDP_MULTICAST_ADDR).append(":").append(SSDP_PORT).append("\r\n")
            if (alive) {
                append("CACHE-CONTROL: max-age=1800\r\n")
                append("LOCATION: http://").append(ip).append(":").append(httpPort).append(DlnaXmlTemplates.DESCRIPTION_PATH).append("\r\n")
                append("NTS: ssdp:alive\r\n")
                append("SERVER: Android/7.0 UPnP/1.0 ClearCast/1.3\r\n")
            } else {
                append("NTS: ssdp:byebye\r\n")
            }
            append("NT: ").append(nt).append("\r\n")
            append("USN: ").append(usn).append("\r\n\r\n")
        }
    }

    private fun extractHeader(raw: String, name: String): String? {
        val lines = raw.split("\r\n", "\n")
        for (line in lines) {
            val idx = line.indexOf(':')
            if (idx > 0 && line.substring(0, idx).trim().equals(name, ignoreCase = true)) {
                return line.substring(idx + 1).trim()
            }
        }
        return null
    }

    private fun httpDateNow(): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date())
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val sock = socket
        socket = null
        announcer?.shutdownNow()
        announcer = null
        pendingRefresh.set(false)
        listenThread?.interrupt()

        if (sock != null) {
            Thread({
                runCatching {
                    val group = InetAddress.getByName(SSDP_MULTICAST_ADDR)
                    val ip = NetworkUtils.getLocalIpv4Address().orEmpty()
                    for (target in advertisedTargets) {
                        val bytes = buildNotify(ip, target, alive = false).toByteArray(Charsets.UTF_8)
                        sock.send(DatagramPacket(bytes, bytes.size, group, SSDP_PORT))
                    }
                }
                runCatching { sock.close() }
            }, "ClearCast-SSDP-Bye").start()
        }

        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
        listenThread = null
    }

    companion object {
        private const val TAG = "DlnaSsdpServer"
        private const val SSDP_MULTICAST_ADDR = "239.255.255.250"
        private const val SSDP_PORT = 1900
    }
}
