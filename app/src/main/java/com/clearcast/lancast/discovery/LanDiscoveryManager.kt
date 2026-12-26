package com.clearcast.lancast.discovery

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import com.clearcast.lancast.protocol.CastProtocol
import com.clearcast.lancast.protocol.DiscoveredReceiver
import com.clearcast.lancast.protocol.DiscoveryCodec
import com.clearcast.lancast.util.NetworkUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

/**
 * Zero-config LAN discovery over UDP port 53514.
 * - Receiver mode: listens for probes and broadcasts announcements every 1.5s.
 * - Sender mode: sends broadcast probes every 1.5s and maintains a live list of nearby receivers.
 */
class LanDiscoveryManager(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var multicastLock: WifiManager.MulticastLock? = null
    private var socket: DatagramSocket? = null
    private var listenJob: Job? = null
    private var beaconJob: Job? = null

    private val receiverMap = ConcurrentHashMap<String, DiscoveredReceiver>()
    private val _receivers = MutableStateFlow<List<DiscoveredReceiver>>(emptyList())
    val receivers: StateFlow<List<DiscoveredReceiver>> = _receivers.asStateFlow()

    fun startAdvertising(receiverProvider: () -> DiscoveredReceiver) {
        stop()
        multicastLock = NetworkUtils.acquireMulticastLock(context, "ClearCastDiscoveryRx")
        val sock = createReusableSocket(CastProtocol.DISCOVERY_PORT) ?: return
        socket = sock

        listenJob = scope.launch {
            val buf = ByteArray(1500)
            while (isActive) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    sock.receive(packet)
                    val fromIp = packet.address?.hostAddress ?: continue
                    val parsed = DiscoveryCodec.parseMessage(packet.data, packet.length, fromIp)
                    if (parsed is DiscoveryCodec.ParsedDiscovery.Probe) {
                        val reply = DiscoveryCodec.buildAnnounce(receiverProvider())
                        val replyPacket = DatagramPacket(reply, reply.size, packet.address, packet.port)
                        runCatching { sock.send(replyPacket) }
                    }
                } catch (_: SocketTimeoutException) {
                    // normal poll cycle
                } catch (e: Exception) {
                    if (isActive) Log.w(TAG, "Receiver discovery listen error: ${e.message}")
                    delay(300)
                }
            }
        }

        beaconJob = scope.launch {
            while (isActive) {
                try {
                    val info = receiverProvider()
                    if (info.ip.isNotBlank()) {
                        val data = DiscoveryCodec.buildAnnounce(info)
                        for (addr in NetworkUtils.getBroadcastAddresses()) {
                            runCatching {
                                sock.send(DatagramPacket(data, data.size, addr, CastProtocol.DISCOVERY_PORT))
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (isActive) Log.w(TAG, "Receiver broadcast error: ${e.message}")
                }
                delay(1500)
            }
        }
    }

    fun startScanning() {
        stop()
        receiverMap.clear()
        _receivers.value = emptyList()
        multicastLock = NetworkUtils.acquireMulticastLock(context, "ClearCastDiscoveryTx")

        // Bind to DISCOVERY_PORT so we catch both broadcasts AND direct probe replies
        val sock = createReusableSocket(CastProtocol.DISCOVERY_PORT)
            ?: createReusableSocket(0)
            ?: return
        socket = sock

        listenJob = scope.launch {
            val buf = ByteArray(1500)
            while (isActive) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    sock.receive(packet)
                    val fromIp = packet.address?.hostAddress ?: continue
                    val parsed = DiscoveryCodec.parseMessage(packet.data, packet.length, fromIp)
                    if (parsed is DiscoveryCodec.ParsedDiscovery.Announce) {
                        val rx = parsed.receiver
                        // Ignore loopback / self if same device somehow echoes
                        if (rx.ip != NetworkUtils.getLocalIpv4Address()) {
                            receiverMap[rx.id] = rx.copy(lastSeenMs = System.currentTimeMillis())
                            publishReceivers()
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    pruneStale()
                } catch (e: Exception) {
                    if (isActive) Log.w(TAG, "Sender discovery listen error: ${e.message}")
                    delay(300)
                }
            }
        }

        beaconJob = scope.launch {
            val probeData = DiscoveryCodec.buildProbe()
            while (isActive) {
                try {
                    for (addr in NetworkUtils.getBroadcastAddresses()) {
                        runCatching {
                            sock.send(DatagramPacket(probeData, probeData.size, addr, CastProtocol.DISCOVERY_PORT))
                        }
                    }
                    pruneStale()
                } catch (e: Exception) {
                    if (isActive) Log.w(TAG, "Sender probe error: ${e.message}")
                }
                delay(1500)
            }
        }
    }

    fun triggerImmediateProbe() {
        val sock = socket ?: return
        scope.launch {
            val probeData = DiscoveryCodec.buildProbe()
            for (addr in NetworkUtils.getBroadcastAddresses()) {
                runCatching {
                    sock.send(DatagramPacket(probeData, probeData.size, addr, CastProtocol.DISCOVERY_PORT))
                }
            }
        }
    }

    private fun pruneStale() {
        val now = System.currentTimeMillis()
        var changed = false
        val iter = receiverMap.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (now - entry.value.lastSeenMs > STALE_TIMEOUT_MS) {
                iter.remove()
                changed = true
            }
        }
        if (changed) publishReceivers()
    }

    private fun publishReceivers() {
        _receivers.value = receiverMap.values
            .sortedWith(compareBy<DiscoveredReceiver> { it.busy }.thenBy { it.name })
    }

    private fun createReusableSocket(port: Int): DatagramSocket? {
        return try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 1000
                bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to bind UDP discovery socket on port $port: ${e.message}")
            null
        }
    }

    fun stop() {
        listenJob?.cancel()
        beaconJob?.cancel()
        listenJob = null
        beaconJob = null
        runCatching { socket?.close() }
        socket = null
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }

    fun release() {
        stop()
        scope.cancel()
    }

    companion object {
        private const val TAG = "LanDiscovery"
        private const val STALE_TIMEOUT_MS = 6500L
    }
}
