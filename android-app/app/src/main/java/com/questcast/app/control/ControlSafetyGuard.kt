package com.questcast.app.control

import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.PairingManager
import java.util.concurrent.atomic.AtomicBoolean

object ControlErrorCode {
    const val CONTROL_DISABLED = "CONTROL_DISABLED"
    const val ACCESSIBILITY_INACTIVE = "ACCESSIBILITY_INACTIVE"
    const val PERMISSION_DENIED = "PERMISSION_DENIED"
    const val INVALID_TOKEN = "INVALID_TOKEN"
    const val INVALID_ACTION = "INVALID_ACTION"
    const val OS_REJECTED = "OS_REJECTED"
    const val SINGLE_APP_CHANNEL_LOST = "SINGLE_APP_CHANNEL_LOST"
}

data class AuthCheckResult(
    val allowed: Boolean,
    val reason: String = "",
    val code: String = ""
)

class ControlSafetyGuard(
    private val pairingManager: PairingManager,
    @Volatile var onEmergencyStop: (() -> Unit)? = null
) {
    private val controlEnabled = AtomicBoolean(false)

    fun isControlEnabled(): Boolean = controlEnabled.get()

    fun setControlEnabled(enabled: Boolean) {
        controlEnabled.set(enabled)
        if (!enabled) {
            pairingManager.revokePermissionAll(CastProtocol.Capability.REMOTE_CONTROL)
        } else {
            pairingManager.restoreControlPermissionForTrustedSessions()
        }
    }

    fun authorize(
        token: String?,
        nowMs: Long = System.currentTimeMillis(),
        clientIp: String? = null
    ): AuthCheckResult {
        if (!controlEnabled.get()) {
            return AuthCheckResult(
                allowed = false,
                reason = "被控端未开启「允许其他设备操控本机」",
                code = ControlErrorCode.CONTROL_DISABLED
            )
        }
        if (!pairingManager.verifyToken(token, nowMs, clientIp)) {
            return AuthCheckResult(
                allowed = false,
                reason = "会话已失效，请重新配对",
                code = ControlErrorCode.INVALID_TOKEN
            )
        }
        if (!pairingManager.hasPermission(token, CastProtocol.Capability.REMOTE_CONTROL, clientIp = clientIp, nowMs = nowMs)) {
            return AuthCheckResult(
                allowed = false,
                reason = "当前配对未授予远程控制权限",
                code = ControlErrorCode.PERMISSION_DENIED
            )
        }
        return AuthCheckResult(allowed = true)
    }

    /**
     * Authorizes a control event arriving directly over an already-authenticated outgoing
     * publisher WebSocket connected to a trusted remote peer (e.g. PC controlling Phone).
     */
    fun authorizeTrustedPublisherChannel(allowControl: Boolean): AuthCheckResult {
        if (!controlEnabled.get()) {
            return AuthCheckResult(
                allowed = false,
                reason = "被控端未开启「允许其他设备操控本机」",
                code = ControlErrorCode.CONTROL_DISABLED
            )
        }
        if (!allowControl) {
            return AuthCheckResult(
                allowed = false,
                reason = "当前配对未授予远程控制权限",
                code = ControlErrorCode.PERMISSION_DENIED
            )
        }
        return AuthCheckResult(allowed = true)
    }

    /**
     * Stops active remote control and revokes REMOTE_CONTROL permission ONLY.
     * Preserves TrustedDevicesStore, PeerSessionManager credentials, and viewing sessions.
     */
    fun emergencyStop() {
        controlEnabled.set(false)
        pairingManager.revokePermissionAll(CastProtocol.Capability.REMOTE_CONTROL, permanentForSession = true)
        onEmergencyStop?.invoke()
    }
}
