package com.nyandesk.android.network

import com.nyandesk.android.core.ProtocolConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

data class DiscoveredLanPeer(
    val deviceId: String,
    val hostName: String,
    val ipAddress: String,
    val listenPort: Int,
    val monitorCount: Int,
    val lastSeenMs: Long,
)

/**
 * Passive LAN UDP discovery listener on port 45819 matching `Nyan-Desk/src/network/LanDiscovery.cpp`.
 * Only displays peers that have `hostEnabled == true` (controllable Windows hosts).
 */
class LanDiscovery(
    private val scope: CoroutineScope,
    private val selfDeviceId: () -> String,
) {
    private val peersMap = ConcurrentHashMap<String, DiscoveredLanPeer>()
    private val _peers = MutableStateFlow<List<DiscoveredLanPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredLanPeer>> = _peers.asStateFlow()

    @Volatile
    private var socket: DatagramSocket? = null
    private var listenJob: Job? = null
    private var pruneJob: Job? = null

    fun start() {
        if (listenJob != null) return
        listenJob = scope.launch(Dispatchers.IO) {
            val sock = try {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(ProtocolConstants.LAN_DISCOVERY_PORT))
                    soTimeout = 500
                }
            } catch (_: Exception) {
                runCatching {
                    DatagramSocket().apply {
                        broadcast = true
                        soTimeout = 500
                    }
                }.getOrNull()
            } ?: return@launch

            socket = sock
            val buf = ByteArray(2048)
            val pkt = DatagramPacket(buf, buf.size)
            while (isActive && !sock.isClosed) {
                try {
                    pkt.length = buf.size
                    sock.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    break
                }

                val json = runCatching {
                    JSONObject(String(buf, 0, pkt.length, StandardCharsets.UTF_8))
                }.getOrNull() ?: continue
                if (json.optString("magic") != "NyanDesk-LAN-v1") continue
                val devId = json.optString("deviceId", "")
                if (devId.isBlank() || devId == selfDeviceId()) continue
                if (!json.optBoolean("hostEnabled", true)) continue

                val ip = pkt.address?.hostAddress ?: continue
                val peer = DiscoveredLanPeer(
                    deviceId = devId,
                    hostName = json.optString("hostName", ip).ifBlank { ip },
                    ipAddress = ip,
                    listenPort = json.optInt("listenPort", ProtocolConstants.DEFAULT_LISTEN_PORT),
                    monitorCount = json.optInt("monitorCount", 1),
                    lastSeenMs = System.currentTimeMillis(),
                )
                peersMap[devId] = peer
                publishSorted()
            }
        }

        pruneJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(3000)
                val now = System.currentTimeMillis()
                var changed = false
                for ((id, peer) in peersMap) {
                    if (now - peer.lastSeenMs > 12_000L) {
                        peersMap.remove(id)
                        changed = true
                    }
                }
                if (changed) publishSorted()
            }
        }
    }

    fun stop() {
        listenJob?.cancel()
        listenJob = null
        pruneJob?.cancel()
        pruneJob = null
        runCatching { socket?.close() }
        socket = null
        peersMap.clear()
        _peers.value = emptyList()
    }

    private fun publishSorted() {
        _peers.value = peersMap.values.sortedBy { it.hostName.lowercase() }
    }

    companion object {
        fun localIpv4Addresses(): List<String> {
            val out = mutableListOf<String>()
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (!ip.startsWith("169.254.")) {
                                out += ip
                            }
                        }
                    }
                }
            }
            return out.ifEmpty { listOf("127.0.0.1") }
        }
    }
}
