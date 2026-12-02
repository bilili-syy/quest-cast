package com.questcast.app.protocol

import com.questcast.app.data.TrustedDevice
import com.questcast.app.data.TrustedDevicesStore
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

data class SessionInfo(
    val token: String,
    val clientId: String,
    val clientName: String,
    val clientType: String,
    val permissions: List<String>,
    val issuedAtMs: Long,
    val expiresAtMs: Long,
    val clientIp: String = "",
    val maxLifetimeAtMs: Long = issuedAtMs + PairingManager.DEFAULT_SESSION_MAX_LIFETIME_MS,
    val lastActivityAtMs: Long = issuedAtMs
)

data class PendingPairRequest(
    val clientId: String,
    val clientName: String,
    val clientType: String,
    val clientIp: String,
    val fingerprint: String,
    val wantControl: Boolean,
    val mode: String = PairingManager.MODE_PIN,
    val clientPort: Int = CastProtocol.DEFAULT_HTTP_PORT
)

data class ApprovalDecision(
    val approved: Boolean,
    val grantControl: Boolean = false
)

class PairingManager(
    private val pinTtlMs: Long = DEFAULT_PIN_TTL_MS,
    private val sessionTtlMs: Long = DEFAULT_SESSION_TTL_MS,
    private val sessionMaxLifetimeMs: Long = DEFAULT_SESSION_MAX_LIFETIME_MS,
    private val random: SecureRandom = SecureRandom(),
    initialNowMs: Long = System.currentTimeMillis(),
    @Volatile var approvalHandler: ((PendingPairRequest) -> ApprovalDecision)? = null,
    private val requireApprovalHandler: Boolean = false,
    private val trustedDevicesStore: TrustedDevicesStore? = null,
    private val localDeviceIdProvider: () -> String = { "" },
    private val localDeviceNameProvider: () -> String = { "" },
    private val localDeviceTypeProvider: () -> String = { CastProtocol.DeviceType.PHONE }
) {
    private data class FailureTracker(
        var consecutiveFailures: Int = 0,
        var lockedUntilMs: Long = 0L
    )

    @Volatile
    var onReciprocalTrustAccepted: ((
        clientId: String,
        clientName: String,
        clientType: String,
        clientIp: String,
        clientPort: Int,
        reciprocalSecret: String,
        allowControl: Boolean
    ) -> Unit)? = null

    private val lock = Any()
    private val sessions = ConcurrentHashMap<String, SessionInfo>()
    private val emergencyRevokedControlTokens = ConcurrentHashMap.newKeySet<String>()
    private val inMemoryTrusted = ConcurrentHashMap<String, TrustedDevice>()
    private val ipFailures = HashMap<String, FailureTracker>()
    private val oneTapAttemptsByIp = HashMap<String, ArrayDeque<Long>>()
    private val globalFailures = FailureTracker()

    @Volatile
    private var currentPin: String = generateNumericPin()

    @Volatile
    private var pinExpiresAtMs: Long = initialNowMs + pinTtlMs

    @Volatile
    private var pinVersion: Long = 1L

    fun getCurrentPin(nowMs: Long = System.currentTimeMillis()): String {
        synchronized(lock) {
            if (nowMs >= pinExpiresAtMs) {
                rotatePinLocked(nowMs)
            }
            return currentPin
        }
    }

    fun getPinExpiresAtMs(): Long = pinExpiresAtMs

    fun refreshPin(nowMs: Long = System.currentTimeMillis()): String {
        synchronized(lock) {
            rotatePinLocked(nowMs)
            return currentPin
        }
    }

    fun pairWithPin(
        request: PairRequest,
        nowMs: Long = System.currentTimeMillis(),
        clientIp: String = ""
    ): PairResponse {
        val providedPin = request.pin.trim()
        val normalizedIp = clientIp.trim()
        val ipKey = normalizedIp.ifBlank { "unknown" }
        val effectiveMode = when {
            request.mode.equals(MODE_ONE_TAP, ignoreCase = true) -> MODE_ONE_TAP
            request.mode.equals(MODE_PIN, ignoreCase = true) -> MODE_PIN
            providedPin.isNotBlank() -> MODE_PIN
            else -> MODE_ONE_TAP
        }
        val effectiveClientPort = request.clientPort.coerceIn(1, 65535)

        var matchedPinVersion = -1L
        synchronized(lock) {
            if (effectiveMode == MODE_ONE_TAP) {
                if (oneTapAttemptsByIp.size > MAX_TRACKED_IPS && !oneTapAttemptsByIp.containsKey(ipKey)) {
                    val iter = oneTapAttemptsByIp.entries.iterator()
                    while (iter.hasNext() && oneTapAttemptsByIp.size > MAX_TRACKED_IPS / 2) {
                        val dq = iter.next().value
                        while (dq.isNotEmpty() && nowMs - dq.peekFirst()!! >= ONE_TAP_WINDOW_MS) {
                            dq.pollFirst()
                        }
                        if (dq.isEmpty()) iter.remove()
                    }
                }
                val attempts = oneTapAttemptsByIp.getOrPut(ipKey) { ArrayDeque() }
                while (attempts.isNotEmpty() && nowMs - attempts.peekFirst()!! >= ONE_TAP_WINDOW_MS) {
                    attempts.pollFirst()
                }
                if (attempts.size >= MAX_ONE_TAP_PER_WINDOW) {
                    val oldest = attempts.peekFirst()!!
                    val retryAfter = (oldest + ONE_TAP_WINDOW_MS - nowMs).coerceAtLeast(1_000L)
                    return PairResponse(
                        ok = false,
                        error = "请求过于频繁，请稍后再试",
                        retryAfterMs = retryAfter
                    )
                }
                attempts.addLast(nowMs)
            } else {
                // 1. Enforce per-IP and global lockout backoff
                val ipTracker = ipFailures[ipKey]
                val lockedUntil = maxOf(ipTracker?.lockedUntilMs ?: 0L, globalFailures.lockedUntilMs)
                if (lockedUntil > nowMs) {
                    return PairResponse(
                        ok = false,
                        error = "Too many failed attempts",
                        retryAfterMs = lockedUntil - nowMs
                    )
                }

                // 2. Validate format and expiry
                if (providedPin.length != 6 || !providedPin.all { it.isDigit() }) {
                    return recordFailureLocked(ipKey, nowMs, "Invalid PIN format")
                }
                if (nowMs >= pinExpiresAtMs) {
                    return PairResponse(ok = false, error = "PIN expired")
                }

                // 3. Constant-time PIN comparison
                if (!constantTimeEquals(providedPin, currentPin)) {
                    return recordFailureLocked(ipKey, nowMs, "Incorrect PIN")
                }

                matchedPinVersion = pinVersion
            }
        }

        // 4. Local user confirmation (outside lock so UI prompt never deadlocks server threads)
        val effectiveClientId = request.clientId.ifBlank { "client-$nowMs" }
        val effectiveClientName = request.clientName.ifBlank { "Remote Client" }
        val effectiveClientType = request.clientType.ifBlank { CastProtocol.DeviceType.WEB }
        val handler = approvalHandler
        val decision = when {
            handler != null -> {
                val pending = PendingPairRequest(
                    clientId = effectiveClientId,
                    clientName = effectiveClientName,
                    clientType = effectiveClientType,
                    clientIp = normalizedIp.ifBlank { "unknown" },
                    fingerprint = computeFingerprint(effectiveClientId, normalizedIp),
                    wantControl = request.wantControl,
                    mode = effectiveMode,
                    clientPort = effectiveClientPort
                )
                try {
                    handler.invoke(pending)
                } catch (_: Exception) {
                    ApprovalDecision(approved = false, grantControl = false)
                }
            }
            requireApprovalHandler -> {
                return PairResponse(ok = false, error = "Local confirmation required")
            }
            else -> {
                ApprovalDecision(approved = true, grantControl = request.wantControl)
            }
        }

        if (!decision.approved) {
            return PairResponse(ok = false, error = "Pairing rejected by user")
        }

        // 5. Commit trust & session token atomically
        val effectiveNowMs = maxOf(nowMs, if (nowMs == System.currentTimeMillis()) System.currentTimeMillis() else nowMs)
        val token: String
        val deviceSecret: String
        val expiresAt: Long
        val maxLifetimeAt: Long
        val permissions: List<String>

        synchronized(lock) {
            if (effectiveMode == MODE_PIN) {
                if (pinVersion != matchedPinVersion || effectiveNowMs >= pinExpiresAtMs) {
                    return PairResponse(ok = false, error = "PIN already used or expired")
                }

                // One-time PIN: rotate immediately so this PIN can never be reused
                rotatePinLocked(effectiveNowMs)

                // Reset brute-force counters on successful pairing
                ipFailures.remove(ipKey)
                globalFailures.consecutiveFailures = 0
                globalFailures.lockedUntilMs = 0L
            }

            token = generateSessionToken()
            deviceSecret = generateDeviceSecret(random)
            val secretHash = sha256Hex(deviceSecret)
            expiresAt = computeSessionExpiry(effectiveNowMs)
            maxLifetimeAt = computeSessionMaxLifetime(effectiveNowMs)

            val granted = mutableListOf(
                CastProtocol.Capability.CAST_RECEIVE,
                CastProtocol.Capability.CAST_SEND,
                CastProtocol.Capability.APP_HANDOFF
            )
            if (decision.grantControl) {
                granted.add(CastProtocol.Capability.REMOTE_CONTROL)
            }
            permissions = granted.toList()

            val fingerprint = computeFingerprint(effectiveClientId, normalizedIp)
            val trustedCandidate = TrustedDevice(
                deviceId = effectiveClientId,
                originalName = effectiveClientName,
                deviceType = effectiveClientType,
                lastIp = normalizedIp,
                fingerprint = fingerprint,
                pairedAtMs = effectiveNowMs,
                lastSeenMs = effectiveNowMs,
                allowControl = decision.grantControl,
                deviceSecretHash = secretHash
            )
            val trustedRecord = upsertTrustedDeviceLocked(trustedCandidate)
            val resolvedSessionName = trustedRecord.displayName

            val session = SessionInfo(
                token = token,
                clientId = effectiveClientId,
                clientName = resolvedSessionName,
                clientType = effectiveClientType,
                permissions = permissions,
                issuedAtMs = effectiveNowMs,
                expiresAtMs = expiresAt,
                clientIp = normalizedIp,
                maxLifetimeAtMs = maxLifetimeAt,
                lastActivityAtMs = effectiveNowMs
            )
            sessions[token] = session
        }

        // Atomic mutual trust: persist requester's reciprocal credential so we can connect back immediately
        val reciprocalSecret = request.reciprocalDeviceSecret.trim()
        if (reciprocalSecret.isNotBlank()) {
            try {
                onReciprocalTrustAccepted?.invoke(
                    effectiveClientId,
                    effectiveClientName,
                    effectiveClientType,
                    normalizedIp,
                    effectiveClientPort,
                    reciprocalSecret,
                    decision.grantControl
                )
            } catch (_: Exception) {
            }
        }

        return PairResponse(
            ok = true,
            sessionToken = token,
            expiresAtMs = if (expiresAt == Long.MAX_VALUE) 0L else expiresAt,
            permissions = permissions,
            deviceSecret = deviceSecret,
            deviceId = localDeviceIdProvider().takeIf { it.isNotBlank() },
            deviceName = localDeviceNameProvider().takeIf { it.isNotBlank() },
            deviceType = localDeviceTypeProvider().takeIf { it.isNotBlank() }
        )
    }

    /**
     * Atomically registers inbound trust for a remote device we initiated pairing with,
     * storing the SHA-256 hash of the reciprocal device secret we sent to that peer.
     */
    fun registerReciprocalTrustedDevice(
        deviceId: String,
        deviceName: String,
        deviceType: String,
        lastIp: String,
        deviceSecretHash: String,
        allowControl: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): TrustedDevice {
        val cleanId = deviceId.trim()
        require(cleanId.isNotEmpty()) { "deviceId must not be blank" }
        val normalizedIp = lastIp.trim()
        val candidate = TrustedDevice(
            deviceId = cleanId,
            originalName = deviceName.trim().ifBlank { cleanId },
            deviceType = deviceType.trim().ifBlank { CastProtocol.DeviceType.PC },
            lastIp = normalizedIp,
            fingerprint = computeFingerprint(cleanId, normalizedIp),
            pairedAtMs = nowMs,
            lastSeenMs = nowMs,
            allowControl = allowControl,
            deviceSecretHash = deviceSecretHash.trim()
        )
        return synchronized(lock) {
            upsertTrustedDeviceLocked(candidate)
        }
    }

    /**
     * Issues an ephemeral loopback-only viewer token so local UI (e.g. RemoteViewerActivity)
     * can display incoming streams relayed through our local CastHttpServer without polluting
     * TrustedDevicesStore.
     */
    fun issueLocalLoopbackToken(
        clientId: String = LOCAL_LOOPBACK_CLIENT_ID,
        clientName: String = "Local Viewer",
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val token = generateSessionToken()
        val session = SessionInfo(
            token = token,
            clientId = clientId,
            clientName = clientName,
            clientType = localDeviceTypeProvider(),
            permissions = listOf(CastProtocol.Capability.CAST_RECEIVE),
            issuedAtMs = nowMs,
            expiresAtMs = Long.MAX_VALUE,
            clientIp = "127.0.0.1",
            maxLifetimeAtMs = Long.MAX_VALUE,
            lastActivityAtMs = nowMs
        )
        sessions[token] = session
        return token
    }

    /**
     * Authenticates a previously trusted device using its long-term `deviceSecret` without
     * requiring a 6-digit PIN or interactive confirmation. Succeeds even if the client's
     * LAN IP changed. Rejects with `code = "DEVICE_UNTRUSTED"` if the device was untrusted
     * or the secret does not match.
     */
    fun authenticateWithDeviceSecret(
        deviceId: String,
        deviceSecret: String,
        clientName: String = "",
        clientType: String = "",
        clientIp: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): PairResponse {
        val cleanId = deviceId.trim()
        val cleanSecret = deviceSecret.trim()
        val normalizedIp = clientIp.trim()
        if (cleanId.isEmpty() || cleanSecret.isEmpty()) {
            return PairResponse(
                ok = false,
                error = "缺少设备标识或设备凭证",
                code = CODE_DEVICE_UNTRUSTED
            )
        }

        val token: String
        val expiresAt: Long
        val permissions: List<String>

        synchronized(lock) {
            val trusted = findTrustedDeviceLocked(cleanId)
            if (trusted == null || trusted.deviceSecretHash.isBlank()) {
                return PairResponse(
                    ok = false,
                    error = "设备未被信任，请重新配对",
                    code = CODE_DEVICE_UNTRUSTED
                )
            }
            val providedHash = sha256Hex(cleanSecret)
            if (!constantTimeEquals(providedHash, trusted.deviceSecretHash)) {
                return PairResponse(
                    ok = false,
                    error = "设备凭证无效，请重新配对",
                    code = CODE_DEVICE_UNTRUSTED
                )
            }

            val updatedTrusted = upsertTrustedDeviceLocked(
                trusted.copy(
                    originalName = clientName.trim().ifBlank { trusted.originalName },
                    deviceType = clientType.trim().ifBlank { trusted.deviceType },
                    lastIp = normalizedIp.ifBlank { trusted.lastIp },
                    lastSeenMs = maxOf(trusted.lastSeenMs, nowMs)
                )
            )

            token = generateSessionToken()
            expiresAt = computeSessionExpiry(nowMs)
            val maxLifetimeAt = computeSessionMaxLifetime(nowMs)

            val granted = mutableListOf(
                CastProtocol.Capability.CAST_RECEIVE,
                CastProtocol.Capability.CAST_SEND,
                CastProtocol.Capability.APP_HANDOFF
            )
            if (updatedTrusted.allowControl) {
                granted.add(CastProtocol.Capability.REMOTE_CONTROL)
            }
            permissions = granted.toList()

            val session = SessionInfo(
                token = token,
                clientId = cleanId,
                clientName = updatedTrusted.displayName,
                clientType = updatedTrusted.deviceType,
                permissions = permissions,
                issuedAtMs = nowMs,
                expiresAtMs = expiresAt,
                clientIp = normalizedIp,
                maxLifetimeAtMs = maxLifetimeAt,
                lastActivityAtMs = nowMs
            )
            sessions[token] = session
        }

        return PairResponse(
            ok = true,
            sessionToken = token,
            expiresAtMs = if (expiresAt == Long.MAX_VALUE) 0L else expiresAt,
            permissions = permissions,
            deviceId = localDeviceIdProvider().takeIf { it.isNotBlank() },
            deviceName = localDeviceNameProvider().takeIf { it.isNotBlank() },
            deviceType = localDeviceTypeProvider().takeIf { it.isNotBlank() }
        )
    }

    fun verifyToken(
        token: String?,
        nowMs: Long = System.currentTimeMillis(),
        clientIp: String? = null
    ): Boolean {
        if (token.isNullOrBlank()) return false
        var valid = false
        val normalizedIp = clientIp?.trim().orEmpty()
        sessions.computeIfPresent(token) { _, session ->
            val expired = (session.expiresAtMs != Long.MAX_VALUE && nowMs >= session.expiresAtMs) ||
                (session.maxLifetimeAtMs != Long.MAX_VALUE && nowMs >= session.maxLifetimeAtMs)
            if (expired) {
                valid = false
                null // evict expired session
            } else {
                // Trusted device sessions stay valid across Wi-Fi IP changes until explicitly untrusted/revoked
                valid = true
                val renewedExpiry = if (sessionTtlMs > 0L && session.maxLifetimeAtMs != Long.MAX_VALUE) {
                    minOf(nowMs + sessionTtlMs, session.maxLifetimeAtMs)
                } else {
                    session.expiresAtMs
                }
                val nextIp = if (normalizedIp.isNotBlank()) normalizedIp else session.clientIp
                if (renewedExpiry > session.expiresAtMs || nowMs > session.lastActivityAtMs || nextIp != session.clientIp) {
                    session.copy(
                        expiresAtMs = maxOf(session.expiresAtMs, renewedExpiry),
                        lastActivityAtMs = maxOf(session.lastActivityAtMs, nowMs),
                        clientIp = nextIp
                    )
                } else {
                    session
                }
            }
        }
        return valid
    }

    fun hasPermission(
        token: String?,
        permission: String,
        clientIp: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!verifyToken(token, nowMs, clientIp)) return false
        val session = sessions[token] ?: return false
        return session.permissions.contains(permission)
    }

    fun getSession(
        token: String?,
        nowMs: Long = System.currentTimeMillis(),
        clientIp: String? = null
    ): SessionInfo? {
        if (!verifyToken(token, nowMs, clientIp)) return null
        return sessions[token]
    }

    fun listActiveSessions(nowMs: Long = System.currentTimeMillis()): List<SessionInfo> {
        pruneExpiredSessions(nowMs)
        return sessions.values.sortedByDescending { it.issuedAtMs }
    }

    fun revokeToken(token: String): Boolean = sessions.remove(token) != null

    fun revokePermissionAll(permission: String, permanentForSession: Boolean = false) {
        for (key in sessions.keys) {
            if (permanentForSession && permission == CastProtocol.Capability.REMOTE_CONTROL) {
                emergencyRevokedControlTokens.add(key)
            }
            sessions.computeIfPresent(key) { _, session ->
                if (session.permissions.contains(permission)) {
                    session.copy(permissions = session.permissions.filterNot { it == permission })
                } else {
                    session
                }
            }
        }
    }

    /**
     * Re-grants REMOTE_CONTROL on already-active sessions whose trusted device record
     * allows control (plus the local loopback viewer), skipping any sessions whose control
     * permission was permanently revoked by an Emergency Stop.
     */
    fun restoreControlPermissionForTrustedSessions() {
        val trustedAllowById = synchronized(lock) {
            listTrustedDevices().associate { it.deviceId to it.allowControl }
        }
        for (key in sessions.keys) {
            if (emergencyRevokedControlTokens.contains(key)) continue
            sessions.computeIfPresent(key) { _, session ->
                val allow = session.clientId == LOCAL_LOOPBACK_CLIENT_ID ||
                    (trustedAllowById[session.clientId] == true)
                if (allow && !session.permissions.contains(CastProtocol.Capability.REMOTE_CONTROL)) {
                    session.copy(permissions = session.permissions + CastProtocol.Capability.REMOTE_CONTROL)
                } else {
                    session
                }
            }
        }
    }

    fun revokeAll() {
        sessions.clear()
        emergencyRevokedControlTokens.clear()
    }

    fun listTrustedDevices(): List<TrustedDevice> {
        return trustedDevicesStore?.listAll()
            ?: inMemoryTrusted.values.sortedByDescending { maxOf(it.lastSeenMs, it.pairedAtMs) }
    }

    fun renameTrustedDevice(deviceId: String, newName: String): Boolean {
        val trimmed = newName.trim()
        if (deviceId.isBlank() || trimmed.isEmpty()) return false
        val renamed = if (trustedDevicesStore != null) {
            trustedDevicesStore.rename(deviceId, trimmed)
        } else {
            val prev = inMemoryTrusted[deviceId]
            if (prev != null) {
                inMemoryTrusted[deviceId] = prev.copy(customName = trimmed)
                true
            } else {
                false
            }
        }
        if (renamed) {
            for (key in sessions.keys) {
                sessions.computeIfPresent(key) { _, session ->
                    if (session.clientId == deviceId) session.copy(clientName = trimmed) else session
                }
            }
        }
        return renamed
    }

    fun revokeSessionsForClient(clientId: String): List<String> {
        val revokedTokens = ArrayList<String>()
        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.clientId == clientId) {
                revokedTokens.add(entry.key)
                iterator.remove()
            }
        }
        return revokedTokens
    }

    fun untrustDevice(deviceId: String): Boolean {
        val removedFromStore = trustedDevicesStore?.remove(deviceId) ?: false
        val removedFromMem = inMemoryTrusted.remove(deviceId) != null
        val revokedTokens = revokeSessionsForClient(deviceId)
        return removedFromStore || removedFromMem || revokedTokens.isNotEmpty()
    }

    fun activeSessionCount(nowMs: Long = System.currentTimeMillis()): Int {
        pruneExpiredSessions(nowMs)
        return sessions.size
    }

    private fun pruneExpiredSessions(nowMs: Long) {
        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            val s = iterator.next().value
            if ((s.expiresAtMs != Long.MAX_VALUE && nowMs >= s.expiresAtMs) ||
                (s.maxLifetimeAtMs != Long.MAX_VALUE && nowMs >= s.maxLifetimeAtMs)
            ) {
                iterator.remove()
            }
        }
    }

    private fun computeSessionExpiry(nowMs: Long): Long {
        return if (sessionTtlMs > 0L) nowMs + sessionTtlMs else Long.MAX_VALUE
    }

    private fun computeSessionMaxLifetime(nowMs: Long): Long {
        return if (sessionMaxLifetimeMs > 0L) {
            nowMs + maxOf(sessionMaxLifetimeMs, sessionTtlMs.coerceAtLeast(0L))
        } else if (sessionTtlMs > 0L) {
            nowMs + sessionTtlMs
        } else {
            Long.MAX_VALUE
        }
    }

    private fun upsertTrustedDeviceLocked(candidate: TrustedDevice): TrustedDevice {
        return if (trustedDevicesStore != null) {
            trustedDevicesStore.upsert(candidate)
        } else {
            val prev = inMemoryTrusted[candidate.deviceId]
            val merged = if (prev != null) {
                candidate.copy(
                    originalName = candidate.originalName.ifBlank { prev.originalName },
                    customName = candidate.customName.ifBlank { prev.customName },
                    deviceType = candidate.deviceType.ifBlank { prev.deviceType },
                    lastIp = candidate.lastIp.ifBlank { prev.lastIp },
                    fingerprint = candidate.fingerprint.ifBlank { prev.fingerprint },
                    pairedAtMs = if (prev.pairedAtMs > 0L) prev.pairedAtMs else candidate.pairedAtMs,
                    lastSeenMs = maxOf(prev.lastSeenMs, candidate.lastSeenMs),
                    deviceSecretHash = candidate.deviceSecretHash.ifBlank { prev.deviceSecretHash }
                )
            } else {
                candidate
            }
            inMemoryTrusted[merged.deviceId] = merged
            merged
        }
    }

    private fun findTrustedDeviceLocked(deviceId: String): TrustedDevice? {
        return trustedDevicesStore?.findById(deviceId) ?: inMemoryTrusted[deviceId]
    }

    private fun recordFailureLocked(ipKey: String, nowMs: Long, baseError: String): PairResponse {
        if (ipFailures.size > MAX_TRACKED_IPS && !ipFailures.containsKey(ipKey)) {
            val iter = ipFailures.entries.iterator()
            while (iter.hasNext() && ipFailures.size > MAX_TRACKED_IPS / 2) {
                if (iter.next().value.lockedUntilMs <= nowMs) {
                    iter.remove()
                }
            }
        }
        val ipTracker = ipFailures.getOrPut(ipKey) { FailureTracker() }
        ipTracker.consecutiveFailures++
        globalFailures.consecutiveFailures++

        val maxConsecutive = maxOf(ipTracker.consecutiveFailures, globalFailures.consecutiveFailures)
        if (maxConsecutive >= MAX_CONSECUTIVE_FAILURES) {
            rotatePinLocked(nowMs)
            val exponent = (maxConsecutive - MAX_CONSECUTIVE_FAILURES).coerceIn(0, 10)
            val backoffMs = minOf(INITIAL_BACKOFF_MS * (1L shl exponent), MAX_BACKOFF_MS)
            val lockedUntil = nowMs + backoffMs
            if (ipTracker.consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                ipTracker.lockedUntilMs = maxOf(ipTracker.lockedUntilMs, lockedUntil)
            }
            if (globalFailures.consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                globalFailures.lockedUntilMs = maxOf(globalFailures.lockedUntilMs, lockedUntil)
            }
            return PairResponse(
                ok = false,
                error = "Too many failed attempts",
                retryAfterMs = backoffMs
            )
        }

        return PairResponse(ok = false, error = baseError)
    }

    private fun rotatePinLocked(nowMs: Long) {
        val prev = currentPin
        var next = generateNumericPin()
        if (next == prev) {
            next = generateNumericPin()
        }
        currentPin = next
        pinExpiresAtMs = nowMs + pinTtlMs
        pinVersion++
    }

    private fun generateNumericPin(): String {
        val number = random.nextInt(1_000_000)
        return String.format("%06d", number)
    }

    private fun generateSessionToken(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        val hex = StringBuilder("qc_tok_")
        for (b in bytes) {
            hex.append(String.format("%02x", b))
        }
        return hex.toString()
    }

    companion object {
        const val MODE_ONE_TAP = "ONE_TAP"
        const val MODE_PIN = "PIN"
        const val ONE_TAP_WINDOW_MS = 60_000L
        const val MAX_ONE_TAP_PER_WINDOW = 5
        const val LOCAL_LOOPBACK_CLIENT_ID = "local-loopback-viewer"
        const val DEFAULT_PIN_TTL_MS = 5 * 60 * 1000L                 // 5 minutes
        const val DEFAULT_SESSION_TTL_MS = 0L                         // Trusted sessions stay valid until revoked/untrusted
        const val DEFAULT_SESSION_MAX_LIFETIME_MS = 0L
        const val CODE_DEVICE_UNTRUSTED = "DEVICE_UNTRUSTED"
        const val MAX_CONSECUTIVE_FAILURES = 5
        const val INITIAL_BACKOFF_MS = 2_000L                         // 2 seconds
        const val MAX_BACKOFF_MS = 5 * 60 * 1000L                     // 5 minutes
        private const val MAX_TRACKED_IPS = 256

        fun generateDeviceSecret(random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(32) // 256-bit long-term device credential
            random.nextBytes(bytes)
            val hex = StringBuilder("qc_sec_")
            for (b in bytes) {
                hex.append(String.format("%02x", b))
            }
            return hex.toString()
        }

        fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(StandardCharsets.UTF_8))
            val hex = StringBuilder(digest.size * 2)
            for (b in digest) {
                hex.append(String.format("%02x", b))
            }
            return hex.toString()
        }

        fun constantTimeEquals(a: String, b: String): Boolean {
            return MessageDigest.isEqual(
                a.toByteArray(StandardCharsets.UTF_8),
                b.toByteArray(StandardCharsets.UTF_8)
            )
        }

        fun computeFingerprint(clientId: String, clientIp: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$clientId|$clientIp".toByteArray(StandardCharsets.UTF_8))
            val hex = StringBuilder(8)
            for (i in 0 until 4) {
                hex.append(String.format("%02X", digest[i]))
            }
            return "${hex.substring(0, 4)}-${hex.substring(4, 8)}"
        }
    }
}
