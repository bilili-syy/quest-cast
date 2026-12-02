package com.questcast.app.data

import com.questcast.app.discovery.PeerInfo
import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.DeviceAuthRequest
import com.questcast.app.protocol.PairRequest
import com.questcast.app.protocol.PairResponse
import com.questcast.app.protocol.PairingManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

data class TrustedOutgoingPeer(
    val peerDeviceId: String,
    val peerName: String,
    val peerType: String = CastProtocol.DeviceType.PC,
    val lastIp: String,
    val httpPort: Int = CastProtocol.DEFAULT_HTTP_PORT,
    val deviceSecret: String,
    val sessionToken: String = "",
    val allowControl: Boolean = false,
    val pairedAtMs: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("peerDeviceId", peerDeviceId)
        put("peerName", peerName)
        put("peerType", peerType)
        put("lastIp", lastIp)
        put("httpPort", httpPort)
        put("deviceSecret", deviceSecret)
        put("sessionToken", sessionToken)
        put("allowControl", allowControl)
        put("pairedAtMs", pairedAtMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): TrustedOutgoingPeer? {
            val id = obj.optString("peerDeviceId", "").trim()
            val ip = obj.optString("lastIp", "").trim()
            if (id.isEmpty() || ip.isEmpty()) return null
            return TrustedOutgoingPeer(
                peerDeviceId = id,
                peerName = obj.optString("peerName", "").ifBlank { ip },
                peerType = obj.optString("peerType", CastProtocol.DeviceType.PC),
                lastIp = ip,
                httpPort = obj.optInt("httpPort", CastProtocol.DEFAULT_HTTP_PORT).coerceIn(1, 65535),
                deviceSecret = obj.optString("deviceSecret", ""),
                sessionToken = obj.optString("sessionToken", ""),
                allowControl = obj.optBoolean("allowControl", false),
                pairedAtMs = obj.optLong("pairedAtMs", 0L)
            )
        }
    }
}

sealed class PeerTokenResult {
    data class Ready(val token: String, val peer: TrustedOutgoingPeer) : PeerTokenResult()
    data class RequiresPairing(val reason: String, val untrusted: Boolean = false) : PeerTokenResult()
    data class NetworkError(val message: String) : PeerTokenResult()
}

interface PeerSessionHttpTransport {
    fun postJson(url: String, body: String, readTimeoutMs: Int): Pair<Int, String>
}

class DefaultPeerSessionHttpTransport : PeerSessionHttpTransport {
    override fun postJson(url: String, body: String, readTimeoutMs: Int): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 5_000
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() } ?: "{}"
        return code to text
    }
}

/**
 * Application-level manager for outgoing trusted peers and long-term device credentials.
 * Owned by [com.questcast.app.streaming.CastRuntime] so Activity recreations, file pickers,
 * MediaProjection returns, and language switches NEVER drop session tokens or device secrets.
 */
class PeerSessionManager(
    private val store: KeyValueStore,
    private val localDeviceIdProvider: () -> String,
    private val localDeviceNameProvider: () -> String,
    private val localDeviceTypeProvider: () -> String,
    private val transport: PeerSessionHttpTransport = DefaultPeerSessionHttpTransport(),
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val onLog: ((tag: String, msg: String) -> Unit)? = null
) {
    private val lock = Any()

    @Volatile
    var onMutualTrustEstablished: ((
        peerId: String,
        peerName: String,
        peerType: String,
        peerIp: String,
        reciprocalSecretHash: String,
        allowControl: Boolean,
        nowMs: Long
    ) -> Unit)? = null

    fun pairOneTap(
        ip: String,
        port: Int = CastProtocol.DEFAULT_HTTP_PORT,
        wantControl: Boolean = true,
        fallbackPeerId: String = "",
        fallbackPeerName: String = "",
        fallbackPeerType: String = CastProtocol.DeviceType.PC,
        localPort: Int = CastProtocol.DEFAULT_HTTP_PORT
    ): PairResponse {
        return performPairRequest(
            ip = ip,
            port = port,
            mode = PairingManager.MODE_ONE_TAP,
            pin = "",
            wantControl = wantControl,
            fallbackPeerId = fallbackPeerId,
            fallbackPeerName = fallbackPeerName,
            fallbackPeerType = fallbackPeerType,
            localPort = localPort
        )
    }

    fun pairWithPin(
        ip: String,
        port: Int = CastProtocol.DEFAULT_HTTP_PORT,
        pin: String,
        wantControl: Boolean = true,
        fallbackPeerId: String = "",
        fallbackPeerName: String = "",
        fallbackPeerType: String = CastProtocol.DeviceType.PC,
        localPort: Int = CastProtocol.DEFAULT_HTTP_PORT
    ): PairResponse {
        return performPairRequest(
            ip = ip,
            port = port,
            mode = PairingManager.MODE_PIN,
            pin = pin.trim(),
            wantControl = wantControl,
            fallbackPeerId = fallbackPeerId,
            fallbackPeerName = fallbackPeerName,
            fallbackPeerType = fallbackPeerType,
            localPort = localPort
        )
    }

    private fun performPairRequest(
        ip: String,
        port: Int,
        mode: String,
        pin: String,
        wantControl: Boolean,
        fallbackPeerId: String,
        fallbackPeerName: String,
        fallbackPeerType: String,
        localPort: Int
    ): PairResponse {
        val cleanIp = ip.trim()
        val cleanPort = port.coerceIn(1, 65535)
        val reciprocalSecret = PairingManager.generateDeviceSecret()
        val req = PairRequest(
            clientId = localDeviceIdProvider(),
            clientName = localDeviceNameProvider(),
            clientType = localDeviceTypeProvider(),
            pin = pin,
            wantControl = wantControl,
            mode = mode,
            clientPort = localPort.coerceIn(1, 65535),
            reciprocalDeviceSecret = reciprocalSecret
        )
        val (_, rawBody) = transport.postJson(
            url = "http://$cleanIp:$cleanPort/api/pair/request",
            body = req.toJson().toString(),
            readTimeoutMs = 35_000
        )
        val res = PairResponse.fromJsonString(rawBody)
        if (res.ok && !res.sessionToken.isNullOrBlank()) {
            val resolvedPeerId = res.deviceId?.trim()?.takeIf { it.isNotEmpty() }
                ?: fallbackPeerId.trim().takeIf { it.isNotEmpty() }
                ?: "$cleanIp:$cleanPort"
            val resolvedPeerName = res.deviceName?.trim()?.takeIf { it.isNotEmpty() }
                ?: fallbackPeerName.trim().takeIf { it.isNotEmpty() }
                ?: cleanIp
            val resolvedPeerType = res.deviceType?.trim()?.takeIf { it.isNotEmpty() }
                ?: fallbackPeerType.trim().ifBlank { CastProtocol.DeviceType.PC }
            val grantedControl = res.permissions.contains(CastProtocol.Capability.REMOTE_CONTROL)
            val now = nowProvider()

            synchronized(lock) {
                val list = loadListLocked().toMutableList()
                val existingIdx = list.indexOfFirst {
                    it.peerDeviceId == resolvedPeerId || (it.lastIp == cleanIp && it.httpPort == cleanPort)
                }
                val prev = if (existingIdx >= 0) list[existingIdx] else null
                val merged = TrustedOutgoingPeer(
                    peerDeviceId = resolvedPeerId,
                    peerName = resolvedPeerName,
                    peerType = resolvedPeerType,
                    lastIp = cleanIp,
                    httpPort = cleanPort,
                    deviceSecret = res.deviceSecret?.trim()?.takeIf { it.isNotEmpty() }
                        ?: prev?.deviceSecret.orEmpty(),
                    sessionToken = res.sessionToken,
                    allowControl = grantedControl,
                    pairedAtMs = if (prev != null && prev.pairedAtMs > 0L) prev.pairedAtMs else now
                )
                if (existingIdx >= 0) {
                    list[existingIdx] = merged
                } else {
                    list.add(merged)
                }
                saveListLocked(list)
            }
            try {
                onMutualTrustEstablished?.invoke(
                    resolvedPeerId,
                    resolvedPeerName,
                    resolvedPeerType,
                    cleanIp,
                    PairingManager.sha256Hex(reciprocalSecret),
                    grantedControl,
                    now
                )
            } catch (_: Exception) {
            }
            onLog?.invoke("PeerSession", "Paired ($mode) with $resolvedPeerName ($resolvedPeerId @ $cleanIp:$cleanPort, hasSecret=${!res.deviceSecret.isNullOrBlank()}, control=$grantedControl)")
        } else {
            onLog?.invoke("PeerSession", "$mode pairing failed for $cleanIp:$cleanPort: ${res.error ?: "unknown"}")
        }
        return res
    }

    /**
     * Stores an outbound trusted peer credential received reciprocally when a remote device
     * paired with us and included its `reciprocalDeviceSecret`.
     */
    fun registerReciprocalOutgoingPeer(
        peerDeviceId: String,
        peerName: String,
        peerType: String,
        lastIp: String,
        httpPort: Int = CastProtocol.DEFAULT_HTTP_PORT,
        deviceSecret: String,
        allowControl: Boolean
    ): TrustedOutgoingPeer? {
        val cleanId = peerDeviceId.trim()
        val cleanIp = lastIp.trim()
        val cleanSecret = deviceSecret.trim()
        if (cleanId.isEmpty() || cleanIp.isEmpty() || cleanSecret.isEmpty()) return null
        val cleanPort = httpPort.coerceIn(1, 65535)
        val now = nowProvider()
        return synchronized(lock) {
            val list = loadListLocked().toMutableList()
            val existingIdx = list.indexOfFirst { it.peerDeviceId == cleanId }
            val prev = if (existingIdx >= 0) list[existingIdx] else null
            val merged = TrustedOutgoingPeer(
                peerDeviceId = cleanId,
                peerName = peerName.trim().ifBlank { prev?.peerName ?: cleanIp },
                peerType = peerType.trim().ifBlank { prev?.peerType ?: CastProtocol.DeviceType.PHONE },
                lastIp = cleanIp,
                httpPort = cleanPort,
                deviceSecret = cleanSecret,
                sessionToken = prev?.sessionToken.orEmpty(),
                allowControl = allowControl,
                pairedAtMs = if (prev != null && prev.pairedAtMs > 0L) prev.pairedAtMs else now
            )
            if (existingIdx >= 0) {
                list[existingIdx] = merged
            } else {
                list.add(merged)
            }
            saveListLocked(list)
            merged
        }
    }

    fun renamePeer(peerDeviceId: String, newName: String): Boolean = synchronized(lock) {
        val key = peerDeviceId.trim()
        val trimmed = newName.trim()
        if (key.isEmpty() || trimmed.isEmpty()) return false
        val list = loadListLocked().toMutableList()
        val idx = list.indexOfFirst { it.peerDeviceId == key }
        if (idx < 0) return false
        list[idx] = list[idx].copy(peerName = trimmed)
        saveListLocked(list)
        true
    }

    /**
     * Returns a valid session token for [peerIdOrIp]. If cached token is missing or [forceRefresh]
     * is true (e.g., after a 401), silently authenticates via `POST /api/pair/auth-device` using
     * the persisted long-term `deviceSecret` (working seamlessly even when IP changed).
     * Only returns [PeerTokenResult.RequiresPairing] with `untrusted = true` when the remote device
     * explicitly rejects the device credential (`401` / `DEVICE_UNTRUSTED`).
     */
    fun ensureValidToken(
        peerIdOrIp: String,
        port: Int = CastProtocol.DEFAULT_HTTP_PORT,
        forceRefresh: Boolean = false,
        currentIp: String? = null
    ): PeerTokenResult {
        val lookup = peerIdOrIp.trim()
        val peer = findPeer(lookup) ?: currentIp?.trim()?.takeIf { it.isNotEmpty() }?.let { findPeer(it) }
            ?: return PeerTokenResult.RequiresPairing("设备尚未配对，请先点击「添加设备」完成配对", untrusted = false)

        val targetIp = currentIp?.trim()?.takeIf { it.isNotEmpty() } ?: peer.lastIp
        val targetPort = if (port in 1..65535) port else peer.httpPort

        if (!forceRefresh && peer.sessionToken.isNotBlank()) {
            val updated = if (targetIp != peer.lastIp || targetPort != peer.httpPort) {
                updatePeerAddressInternal(peer.peerDeviceId, targetIp, targetPort) ?: peer.copy(
                    lastIp = targetIp,
                    httpPort = targetPort
                )
            } else {
                peer
            }
            return PeerTokenResult.Ready(updated.sessionToken, updated)
        }

        if (peer.deviceSecret.isBlank()) {
            return PeerTokenResult.RequiresPairing("缺少长期设备凭证，请重新添加该设备", untrusted = false)
        }

        return try {
            val authReq = DeviceAuthRequest(
                deviceId = localDeviceIdProvider(),
                deviceSecret = peer.deviceSecret,
                clientId = localDeviceIdProvider(),
                clientName = localDeviceNameProvider(),
                clientType = localDeviceTypeProvider()
            )
            val (httpCode, rawBody) = transport.postJson(
                url = "http://$targetIp:$targetPort/api/pair/auth-device",
                body = authReq.toJson().toString(),
                readTimeoutMs = 8_000
            )
            val res = try {
                PairResponse.fromJsonString(rawBody)
            } catch (_: Exception) {
                PairResponse(ok = false, error = "Invalid response (HTTP $httpCode)")
            }

            if (httpCode in 200..299 && res.ok && !res.sessionToken.isNullOrBlank()) {
                val updated = synchronized(lock) {
                    val list = loadListLocked().toMutableList()
                    val idx = list.indexOfFirst { it.peerDeviceId == peer.peerDeviceId }
                    val next = peer.copy(
                        peerName = res.deviceName?.trim()?.takeIf { it.isNotEmpty() } ?: peer.peerName,
                        peerType = res.deviceType?.trim()?.takeIf { it.isNotEmpty() } ?: peer.peerType,
                        lastIp = targetIp,
                        httpPort = targetPort,
                        sessionToken = res.sessionToken,
                        allowControl = if (res.permissions.isNotEmpty()) {
                            res.permissions.contains(CastProtocol.Capability.REMOTE_CONTROL)
                        } else {
                            peer.allowControl
                        }
                    )
                    if (idx >= 0) {
                        list[idx] = next
                    } else {
                        list.add(next)
                    }
                    saveListLocked(list)
                    next
                }
                onLog?.invoke("PeerSession", "Silent auth-device renewed session for ${updated.peerName} ($targetIp:$targetPort)")
                PeerTokenResult.Ready(updated.sessionToken, updated)
            } else if (httpCode == 401 || res.code == CODE_DEVICE_UNTRUSTED) {
                onLog?.invoke("PeerSession", "Remote device untrusted us (${peer.peerDeviceId} @ $targetIp): clearing credential")
                removePeer(peer.peerDeviceId)
                PeerTokenResult.RequiresPairing(
                    reason = res.error ?: "对方已取消信任本机，请重新配对",
                    untrusted = true
                )
            } else {
                onLog?.invoke("PeerSession", "auth-device unexpected HTTP $httpCode for $targetIp:$targetPort: ${res.error}")
                PeerTokenResult.NetworkError(res.error ?: "设备认证失败 (HTTP $httpCode)")
            }
        } catch (e: Exception) {
            onLog?.invoke("PeerSession", "auth-device network error for $targetIp:$targetPort: ${e.message}")
            PeerTokenResult.NetworkError(e.message ?: "无法连接到目标设备")
        }
    }

    fun invalidateSessionToken(peerIdOrIp: String) = synchronized(lock) {
        val key = peerIdOrIp.trim()
        if (key.isEmpty()) return@synchronized
        val list = loadListLocked().toMutableList()
        var changed = false
        for (i in list.indices) {
            val item = list[i]
            if (item.peerDeviceId == key || item.lastIp == key) {
                if (item.sessionToken.isNotEmpty()) {
                    list[i] = item.copy(sessionToken = "")
                    changed = true
                }
            }
        }
        if (changed) {
            saveListLocked(list)
        }
    }

    fun findPeer(peerIdOrIp: String): TrustedOutgoingPeer? = synchronized(lock) {
        val key = peerIdOrIp.trim()
        if (key.isEmpty()) return null
        val list = loadListLocked()
        list.firstOrNull { it.peerDeviceId == key }
            ?: list.firstOrNull { it.lastIp == key }
    }

    fun getCachedToken(peerIdOrIp: String): String? = findPeer(peerIdOrIp)?.sessionToken?.takeIf { it.isNotBlank() }

    fun listTrustedOutgoingPeers(): List<TrustedOutgoingPeer> = synchronized(lock) {
        loadListLocked().sortedByDescending { it.pairedAtMs }
    }

    /**
     * If exactly 1 trusted outgoing peer exists, returns it automatically (refreshing its IP/port
     * from live LAN discovery when online).
     */
    fun getPreferredTargetPeer(onlinePeers: List<PeerInfo> = emptyList()): TrustedOutgoingPeer? {
        val peers = listTrustedOutgoingPeers()
        if (peers.size != 1) return null
        val single = peers.first()
        val live = onlinePeers.firstOrNull { it.deviceId == single.peerDeviceId }
        return if (live != null && (live.ipAddress != single.lastIp || live.httpPort != single.httpPort)) {
            updatePeerAddressInternal(single.peerDeviceId, live.ipAddress, live.httpPort)
                ?: single.copy(lastIp = live.ipAddress, httpPort = live.httpPort)
        } else {
            single
        }
    }

    fun syncDiscoveredPeers(onlinePeers: List<PeerInfo>) = synchronized(lock) {
        if (onlinePeers.isEmpty()) return@synchronized
        val byId = onlinePeers.associateBy { it.deviceId }
        val list = loadListLocked().toMutableList()
        var changed = false
        for (i in list.indices) {
            val item = list[i]
            val live = byId[item.peerDeviceId] ?: continue
            if (live.ipAddress.isNotBlank() && (live.ipAddress != item.lastIp || live.httpPort != item.httpPort)) {
                list[i] = item.copy(
                    lastIp = live.ipAddress,
                    httpPort = live.httpPort,
                    peerName = live.deviceName.ifBlank { item.peerName }
                )
                changed = true
            }
        }
        if (changed) {
            saveListLocked(list)
        }
    }

    fun removePeer(peerDeviceId: String): Boolean = synchronized(lock) {
        val key = peerDeviceId.trim()
        if (key.isEmpty()) return false
        val list = loadListLocked().toMutableList()
        val removed = list.removeAll { it.peerDeviceId == key || it.lastIp == key }
        if (removed) {
            saveListLocked(list)
            onLog?.invoke("PeerSession", "Removed outgoing trusted peer $key")
        }
        removed
    }

    fun clear() = synchronized(lock) {
        store.remove(KEY_OUTGOING_PEERS_JSON)
    }

    private fun updatePeerAddressInternal(peerDeviceId: String, ip: String, port: Int): TrustedOutgoingPeer? =
        synchronized(lock) {
            val list = loadListLocked().toMutableList()
            val idx = list.indexOfFirst { it.peerDeviceId == peerDeviceId }
            if (idx < 0) return null
            val updated = list[idx].copy(lastIp = ip, httpPort = port.coerceIn(1, 65535))
            list[idx] = updated
            saveListLocked(list)
            updated
        }

    private fun loadListLocked(): List<TrustedOutgoingPeer> {
        val raw = store.getString(KEY_OUTGOING_PEERS_JSON, "")
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val result = ArrayList<TrustedOutgoingPeer>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                TrustedOutgoingPeer.fromJson(obj)?.let { result.add(it) }
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveListLocked(peers: List<TrustedOutgoingPeer>) {
        val arr = JSONArray()
        for (p in peers) {
            arr.put(p.toJson())
        }
        store.putString(KEY_OUTGOING_PEERS_JSON, arr.toString())
    }

    companion object {
        const val CODE_DEVICE_UNTRUSTED = "DEVICE_UNTRUSTED"
        private const val KEY_OUTGOING_PEERS_JSON = "trusted_outgoing_peers_json"
    }
}
