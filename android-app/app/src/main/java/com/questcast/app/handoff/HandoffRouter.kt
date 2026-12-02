package com.questcast.app.handoff

import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.HandoffClipboardPayload
import com.questcast.app.protocol.HandoffLaunchAppPayload
import com.questcast.app.protocol.HandoffOpenUrlPayload
import com.questcast.app.protocol.PairingManager
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

data class HandoffResult(
    val ok: Boolean,
    val action: String,
    val message: String,
    val requestedDisplayMode: String? = null,
    val effectiveDisplayMode: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", ok)
        put("action", action)
        put("message", message)
        if (requestedDisplayMode != null) put("requestedDisplayMode", requestedDisplayMode)
        if (effectiveDisplayMode != null) put("effectiveDisplayMode", effectiveDisplayMode)
    }
}

class HandoffRouter(
    private val pairingManager: PairingManager,
    private val executor: HandoffActionExecutor
) {
    private val enabled = AtomicBoolean(true)

    fun isHandoffEnabled(): Boolean = enabled.get()

    fun setHandoffEnabled(value: Boolean) {
        enabled.set(value)
    }

    fun route(
        token: String?,
        type: String,
        payload: JSONObject,
        nowMs: Long = System.currentTimeMillis(),
        clientIp: String? = null
    ): HandoffResult {
        if (!enabled.get()) {
            return HandoffResult(ok = false, action = type, message = "App handoff is disabled")
        }
        if (!pairingManager.verifyToken(token, nowMs, clientIp)) {
            return HandoffResult(ok = false, action = type, message = "Invalid or expired session token")
        }
        if (!pairingManager.hasPermission(token, CastProtocol.Capability.APP_HANDOFF, clientIp = clientIp, nowMs = nowMs)) {
            return HandoffResult(ok = false, action = type, message = "Session does not have APP_HANDOFF permission")
        }

        return when (type) {
            CastProtocol.MsgType.HANDOFF_LAUNCH_APP -> {
                val parsed = HandoffLaunchAppPayload.fromJson(payload)
                if (parsed.packageName.isBlank()) {
                    HandoffResult(ok = false, action = type, message = "Missing packageName")
                } else {
                    val outcome = executor.launchAppWithOutcome(parsed)
                    if (outcome.launched) {
                        val suffix = if (outcome.note.isNotBlank()) " (${outcome.note})" else ""
                        HandoffResult(
                            ok = true,
                            action = type,
                            message = "Launched ${parsed.packageName}$suffix",
                            requestedDisplayMode = outcome.requestedDisplayMode,
                            effectiveDisplayMode = outcome.effectiveDisplayMode
                        )
                    } else {
                        val failureMsg = outcome.note.ifBlank {
                            "App not installed or cannot be launched: ${parsed.packageName}"
                        }
                        HandoffResult(
                            ok = false,
                            action = type,
                            message = failureMsg,
                            requestedDisplayMode = outcome.requestedDisplayMode,
                            effectiveDisplayMode = outcome.effectiveDisplayMode
                        )
                    }
                }
            }

            CastProtocol.MsgType.HANDOFF_OPEN_URL -> {
                val parsed = HandoffOpenUrlPayload.fromJson(payload)
                if (!isValidHttpUrl(parsed.url)) {
                    HandoffResult(ok = false, action = type, message = "Only http:// and https:// URLs are allowed")
                } else {
                    val outcome = executor.openUrlWithOutcome(parsed)
                    if (outcome.ok) {
                        HandoffResult(ok = true, action = type, message = "Opened URL")
                    } else {
                        HandoffResult(ok = false, action = type, message = outcome.note.ifBlank { "Failed to open URL" })
                    }
                }
            }

            CastProtocol.MsgType.HANDOFF_CLIPBOARD -> {
                val parsed = HandoffClipboardPayload.fromJson(payload)
                if (parsed.text.isEmpty()) {
                    HandoffResult(ok = false, action = type, message = "Clipboard text is empty")
                } else if (executor.writeClipboard(parsed)) {
                    HandoffResult(ok = true, action = type, message = "Clipboard updated")
                } else {
                    HandoffResult(ok = false, action = type, message = "Failed to write clipboard")
                }
            }

            else -> HandoffResult(ok = false, action = type, message = "Unknown handoff action: $type")
        }
    }

    companion object {
        fun isValidHttpUrl(rawUrl: String): Boolean {
            if (rawUrl.isBlank()) return false
            return try {
                val uri = URI(rawUrl.trim())
                val scheme = uri.scheme?.lowercase()
                (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
            } catch (_: Exception) {
                false
            }
        }
    }
}
