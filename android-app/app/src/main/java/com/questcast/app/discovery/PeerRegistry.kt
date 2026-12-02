package com.questcast.app.discovery

import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.DiscoveryPacket
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class PeerInfo(
    val deviceId: String,
    val deviceName: String,
    val deviceType: String,
    val ipAddress: String,
    val httpPort: Int,
    val capabilities: List<String>,
    val streaming: Boolean,
    val controlEnabled: Boolean,
    val lastSeenMs: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("deviceId", deviceId)
        put("deviceName", deviceName)
        put("deviceType", deviceType)
        put("ipAddress", ipAddress)
        put("httpPort", httpPort)
        put("capabilities", JSONArray(capabilities))
        put("streaming", streaming)
        put("controlEnabled", controlEnabled)
        put("lastSeenMs", lastSeenMs)
    }
}

class PeerRegistry(
    private val selfDeviceId: String,
    private val staleTimeoutMs: Long = CastProtocol.PEER_STALE_TIMEOUT_MS,
    private val maxPeers: Int = DEFAULT_MAX_PEERS
) {
    private val peers = ConcurrentHashMap<String, PeerInfo>()
    private val writeLock = Any()
    private val listeners = CopyOnWriteArrayList<(List<PeerInfo>) -> Unit>()

    fun addListener(listener: (List<PeerInfo>) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (List<PeerInfo>) -> Unit) {
        listeners.remove(listener)
    }

    /**
     * Inserts or updates a peer entry from a DiscoveryPacket.
     * Caps total peers at [maxPeers], evicting the stalest entry when full.
     * Returns false if filtered out (self device or blank ID).
     */
    fun upsert(
        packet: DiscoveryPacket,
        ipAddress: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (packet.deviceId.isBlank() || packet.deviceId == selfDeviceId) {
            return false
        }
        val info = PeerInfo(
            deviceId = packet.deviceId,
            deviceName = packet.deviceName.ifBlank { packet.deviceId },
            deviceType = packet.deviceType,
            ipAddress = ipAddress,
            httpPort = if (packet.httpPort > 0) packet.httpPort else CastProtocol.DEFAULT_HTTP_PORT,
            capabilities = packet.capabilities,
            streaming = packet.streaming,
            controlEnabled = packet.controlEnabled,
            lastSeenMs = nowMs
        )
        val effectiveCap = maxPeers.coerceAtLeast(1)
        synchronized(writeLock) {
            if (!peers.containsKey(packet.deviceId) && peers.size >= effectiveCap) {
                pruneStaleInternal(nowMs)
                while (peers.size >= effectiveCap) {
                    val stalest = peers.entries.minByOrNull { it.value.lastSeenMs } ?: break
                    peers.remove(stalest.key)
                }
            }
            peers[packet.deviceId] = info
        }
        notifyListeners(nowMs)
        return true
    }

    private fun pruneStaleInternal(nowMs: Long): Int {
        var removed = 0
        val iter = peers.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (nowMs - entry.value.lastSeenMs > staleTimeoutMs) {
                iter.remove()
                removed++
            }
        }
        return removed
    }

    fun pruneStale(nowMs: Long = System.currentTimeMillis()): Int {
        val removed = synchronized(writeLock) { pruneStaleInternal(nowMs) }
        if (removed > 0) {
            notifyListeners(nowMs)
        }
        return removed
    }

    fun getOnlinePeers(nowMs: Long = System.currentTimeMillis()): List<PeerInfo> {
        pruneStale(nowMs)
        return peers.values
            .sortedWith(compareByDescending<PeerInfo> { it.streaming }.thenBy { it.deviceName.lowercase() })
    }

    fun getPeer(deviceId: String, nowMs: Long = System.currentTimeMillis()): PeerInfo? {
        val peer = peers[deviceId] ?: return null
        if (nowMs - peer.lastSeenMs > staleTimeoutMs) {
            peers.remove(deviceId)
            return null
        }
        return peer
    }

    fun clear() {
        peers.clear()
        notifyListeners(System.currentTimeMillis())
    }

    private fun notifyListeners(nowMs: Long) {
        if (listeners.isEmpty()) return
        val snapshot = peers.values
            .filter { nowMs - it.lastSeenMs <= staleTimeoutMs }
            .sortedWith(compareByDescending<PeerInfo> { it.streaming }.thenBy { it.deviceName.lowercase() })
        for (listener in listeners) {
            try {
                listener(snapshot)
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_PEERS = 64
    }
}
