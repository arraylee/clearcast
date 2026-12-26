package com.clearcast.lancast.util

import android.content.Context
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

object NetworkUtils {
    /**
     * Returns the primary private LAN IPv4 address (prefers wlan/eth over cellular/tun).
     */
    fun getLocalIpv4Address(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = mutableListOf<Pair<Int, String>>()
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                val name = ni.name.lowercase()
                if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("rmnet")) continue
                val priority = when {
                    name.startsWith("wlan") -> 1
                    name.startsWith("eth") -> 2
                    name.startsWith("en") -> 3
                    else -> 10
                }
                for (addr in ni.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        candidates.add(priority to ip)
                    }
                }
            }
            candidates.minByOrNull { it.first }?.second
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Returns all directed subnet broadcast addresses + 255.255.255.255 for robust LAN discovery.
     */
    fun getBroadcastAddresses(): List<InetAddress> {
        val result = linkedSetOf<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                val name = ni.name.lowercase()
                if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("rmnet")) continue
                for (ia in ni.interfaceAddresses) {
                    val bcast = ia.broadcast
                    if (bcast is Inet4Address) {
                        result.add(bcast)
                    }
                }
            }
        } catch (_: Exception) {
            // ignore
        }
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
            // ignore
        }
        return result.toList()
    }

    fun acquireMulticastLock(context: Context, tag: String): WifiManager.MulticastLock? {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.createMulticastLock(tag)?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun isValidIpv4(input: String): Boolean {
        val parts = input.trim().split(".")
        if (parts.size != 4) return false
        return parts.all { part ->
            val n = part.toIntOrNull()
            n != null && n in 0..255 && part == n.toString()
        }
    }

    /**
     * Resolves user input (full IPv4, last octet shorthand like ".88", or 4-digit cast code)
     * into a target IPv4 address if possible.
     */
    fun resolveTargetIp(
        rawInput: String,
        discoveredByCode: Map<String, String>,
        localIp: String?
    ): String? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null

        // Exact 4-digit cast code match
        discoveredByCode[trimmed]?.let { return it }

        // Full IPv4 address (optionally with :port stripped)
        val withoutPort = trimmed.substringBefore(":")
        if (isValidIpv4(withoutPort)) return withoutPort

        // Shorthand ".88" using current /24 prefix
        if (trimmed.startsWith(".") && localIp != null && isValidIpv4(localIp)) {
            val octet = trimmed.removePrefix(".").toIntOrNull()
            if (octet != null && octet in 1..254) {
                val prefix = localIp.substringBeforeLast(".")
                return "$prefix.$octet"
            }
        }

        return null
    }
}
