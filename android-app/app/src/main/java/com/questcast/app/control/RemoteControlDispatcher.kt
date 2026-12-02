package com.questcast.app.control

import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.ControlInputPayload
import com.questcast.app.protocol.CoordinateMapper

interface GestureExecutor {
    fun isReady(): Boolean
    fun performTap(x: Float, y: Float, durationMs: Long): Boolean
    fun performLongPress(x: Float, y: Float, durationMs: Long): Boolean
    fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean
    fun performKeyEvent(keyCode: String): Boolean
    fun performTextInput(text: String): Boolean
}

interface DisplayAwareGestureExecutor : GestureExecutor {
    fun performTap(x: Float, y: Float, durationMs: Long, displayId: Int): Boolean
    fun performLongPress(x: Float, y: Float, durationMs: Long, displayId: Int): Boolean
    fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long, displayId: Int): Boolean
    fun performKeyEvent(keyCode: String, displayId: Int): Boolean
    fun performTextInput(text: String, displayId: Int): Boolean

    override fun performTap(x: Float, y: Float, durationMs: Long): Boolean = performTap(x, y, durationMs, 0)
    override fun performLongPress(x: Float, y: Float, durationMs: Long): Boolean = performLongPress(x, y, durationMs, 0)
    override fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean =
        performSwipe(x1, y1, x2, y2, durationMs, 0)
    override fun performKeyEvent(keyCode: String): Boolean = performKeyEvent(keyCode, 0)
    override fun performTextInput(text: String): Boolean = performTextInput(text, 0)
}

data class DisplayGeometry(
    val width: Int,
    val height: Int,
    val rotationDegrees: Int = 0
)

data class ControlDispatchResult(
    val ok: Boolean,
    val message: String = "",
    val code: String = "",
    val channel: String = CastProtocol.ControlChannel.NONE
)

class RemoteControlDispatcher(
    private val safetyGuard: ControlSafetyGuard,
    private val executorProvider: () -> GestureExecutor?,
    private val geometryProvider: () -> DisplayGeometry,
    @Volatile var onControlAuthorizationNeeded: ((code: String, message: String) -> Unit)? = null,
    @Volatile var onControlAuditLog: ((allowed: Boolean, code: String, detail: String) -> Unit)? = null,
    private val shizukuExecutorProvider: () -> GestureExecutor? = { null },
    private val targetDisplayIdProvider: () -> Int = { 0 },
    @Volatile var onShizukuInjectionFailed: ((reason: String) -> Unit)? = null
) {
    /**
     * Resolves the active control channel: Shizuku shell channel takes priority when authorized
     * and ready; otherwise falls back to CastAccessibilityService.
     */
    fun activeControlChannel(): String {
        val shizuku = shizukuExecutorProvider()
        if (shizuku != null && shizuku.isReady()) {
            return CastProtocol.ControlChannel.SHIZUKU
        }
        val acc = executorProvider()
        if (acc != null && acc.isReady()) {
            return CastProtocol.ControlChannel.ACCESSIBILITY
        }
        return CastProtocol.ControlChannel.NONE
    }

    private fun resolveExecutor(): Pair<String, GestureExecutor>? {
        val shizuku = shizukuExecutorProvider()
        if (shizuku != null && shizuku.isReady()) {
            return CastProtocol.ControlChannel.SHIZUKU to shizuku
        }
        val acc = executorProvider()
        if (acc != null && acc.isReady()) {
            return CastProtocol.ControlChannel.ACCESSIBILITY to acc
        }
        return null
    }
    fun dispatch(
        token: String?,
        payload: ControlInputPayload,
        nowMs: Long = System.currentTimeMillis(),
        clientIp: String? = null
    ): ControlDispatchResult {
        val auth = safetyGuard.authorize(token, nowMs, clientIp)
        if (!auth.allowed) {
            onControlAuditLog?.invoke(false, auth.code, auth.reason)
            if (auth.code == ControlErrorCode.CONTROL_DISABLED) {
                onControlAuthorizationNeeded?.invoke(auth.code, auth.reason)
            }
            return ControlDispatchResult(ok = false, message = auth.reason, code = auth.code)
        }

        return executePayload(payload)
    }

    fun dispatchFromTrustedPublisher(
        payload: ControlInputPayload,
        allowControl: Boolean = true
    ): ControlDispatchResult {
        val auth = safetyGuard.authorizeTrustedPublisherChannel(allowControl)
        if (!auth.allowed) {
            onControlAuditLog?.invoke(false, auth.code, auth.reason)
            if (auth.code == ControlErrorCode.CONTROL_DISABLED) {
                onControlAuthorizationNeeded?.invoke(auth.code, auth.reason)
            }
            return ControlDispatchResult(ok = false, message = auth.reason, code = auth.code)
        }

        return executePayload(payload)
    }

    private fun executePayload(payload: ControlInputPayload): ControlDispatchResult {
        val targetDisplayId = targetDisplayIdProvider().coerceAtLeast(0)

        // Single-app virtual display safety guard:
        // When targeting a secondary virtual display (displayId > 0), NEVER fall back to
        // CastAccessibilityService (which would leak touches onto the phone's physical screen #0).
        if (targetDisplayId > 0) {
            val shizuku = shizukuExecutorProvider()
            if (shizuku == null || !shizuku.isReady()) {
                val msg = "稳定控制模式已断开，单应用窗口暂时无法操作"
                onControlAuditLog?.invoke(false, ControlErrorCode.SINGLE_APP_CHANNEL_LOST, "display=$targetDisplayId action=${payload.action}")
                return ControlDispatchResult(
                    ok = false,
                    message = msg,
                    code = ControlErrorCode.SINGLE_APP_CHANNEL_LOST,
                    channel = CastProtocol.ControlChannel.NONE
                )
            }
        }

        val resolved = resolveExecutor()
        if (resolved == null) {
            val msg = "被控端未开启「稳定控制模式（Shizuku）」或「无障碍」控制服务"
            onControlAuditLog?.invoke(false, ControlErrorCode.ACCESSIBILITY_INACTIVE, msg)
            onControlAuthorizationNeeded?.invoke(ControlErrorCode.ACCESSIBILITY_INACTIVE, msg)
            return ControlDispatchResult(
                ok = false,
                message = msg,
                code = ControlErrorCode.ACCESSIBILITY_INACTIVE,
                channel = CastProtocol.ControlChannel.NONE
            )
        }

        val (channel, executor) = resolved
        val geo = geometryProvider()
        val start = CoordinateMapper.normalizedToDisplay(
            nx = payload.nx,
            ny = payload.ny,
            displayWidth = geo.width,
            displayHeight = geo.height,
            rotationDegrees = geo.rotationDegrees
        )

        val validationError = validatePayload(payload, channel)
        if (validationError != null) return validationError

        var usedChannel = channel
        var handled = invokeExecutor(executor, payload, start.x, start.y, geo, targetDisplayId)

        // If Shizuku injection fails (e.g., Xiaomi/HyperOS missing "USB debugging (Security settings)"),
        // mark Shizuku unavailable and seamlessly fall back to Accessibility on Display 0 only.
        if (!handled && channel == CastProtocol.ControlChannel.SHIZUKU) {
            val failReason = ShizukuControlManager.buildInjectionBlockedReason("")
            onShizukuInjectionFailed?.invoke(failReason)
            onControlAuditLog?.invoke(false, ControlErrorCode.OS_REJECTED, "shizuku_injection_failed display=$targetDisplayId reason=$failReason")

            if (targetDisplayId > 0) {
                return ControlDispatchResult(
                    ok = false,
                    message = "稳定控制模式已断开，单应用窗口暂时无法操作",
                    code = ControlErrorCode.SINGLE_APP_CHANNEL_LOST,
                    channel = CastProtocol.ControlChannel.NONE
                )
            }

            val accFallback = executorProvider()
            if (accFallback != null && accFallback.isReady()) {
                usedChannel = CastProtocol.ControlChannel.ACCESSIBILITY
                handled = invokeExecutor(accFallback, payload, start.x, start.y, geo, 0)
                if (handled) {
                    onControlAuditLog?.invoke(
                        true,
                        "FALLBACK_ACCESSIBILITY",
                        "Shizuku injection failed ($failReason); fell back to accessibility for action=${payload.action}"
                    )
                    return ControlDispatchResult(ok = true, message = "OK", channel = usedChannel)
                }
            }
            return ControlDispatchResult(
                ok = false,
                message = failReason,
                code = ControlErrorCode.OS_REJECTED,
                channel = CastProtocol.ControlChannel.NONE
            )
        }

        return if (handled) {
            onControlAuditLog?.invoke(true, "OK", "channel=$usedChannel display=$targetDisplayId action=${payload.action} geo=${geo.width}x${geo.height}")
            ControlDispatchResult(ok = true, message = "OK", channel = usedChannel)
        } else {
            val msg = "系统拒绝执行该远程手势或操作"
            onControlAuditLog?.invoke(
                false,
                ControlErrorCode.OS_REJECTED,
                "channel=$usedChannel display=$targetDisplayId action=${payload.action} geo=${geo.width}x${geo.height} rot=${geo.rotationDegrees} pos=(${start.x.toInt()},${start.y.toInt()})"
            )
            ControlDispatchResult(ok = false, message = msg, code = ControlErrorCode.OS_REJECTED, channel = usedChannel)
        }
    }

    private fun validatePayload(payload: ControlInputPayload, channel: String): ControlDispatchResult? {
        return when (payload.action) {
            CastProtocol.ControlAction.TAP,
            CastProtocol.ControlAction.POINTER_DOWN,
            CastProtocol.ControlAction.LONG_PRESS,
            CastProtocol.ControlAction.SWIPE,
            CastProtocol.ControlAction.SCROLL,
            CastProtocol.ControlAction.POINTER_MOVE,
            CastProtocol.ControlAction.POINTER_UP,
            CastProtocol.ControlAction.TEXT_INPUT -> null
            CastProtocol.ControlAction.KEY_EVENT -> {
                if (payload.keyCode.isBlank()) {
                    ControlDispatchResult(ok = false, message = "缺少按键参数", code = ControlErrorCode.INVALID_ACTION, channel = channel)
                } else {
                    null
                }
            }
            else -> ControlDispatchResult(
                ok = false,
                message = "不支持的远程控制操作：${payload.action}",
                code = ControlErrorCode.INVALID_ACTION,
                channel = channel
            )
        }
    }

    private fun invokeExecutor(
        executor: GestureExecutor,
        payload: ControlInputPayload,
        startX: Float,
        startY: Float,
        geo: DisplayGeometry,
        targetDisplayId: Int
    ): Boolean {
        val displayAware = executor as? DisplayAwareGestureExecutor
        return when (payload.action) {
            CastProtocol.ControlAction.TAP,
            CastProtocol.ControlAction.POINTER_DOWN -> {
                val duration = payload.durationMs.coerceIn(20L, 250L)
                if (displayAware != null && targetDisplayId > 0) {
                    displayAware.performTap(startX, startY, duration, targetDisplayId)
                } else {
                    executor.performTap(startX, startY, duration)
                }
            }

            CastProtocol.ControlAction.LONG_PRESS -> {
                val duration = payload.durationMs.coerceIn(500L, 3000L)
                if (displayAware != null && targetDisplayId > 0) {
                    displayAware.performLongPress(startX, startY, duration, targetDisplayId)
                } else {
                    executor.performLongPress(startX, startY, duration)
                }
            }

            CastProtocol.ControlAction.SWIPE -> {
                val end = CoordinateMapper.normalizedToDisplay(
                    nx = payload.nx2,
                    ny = payload.ny2,
                    displayWidth = geo.width,
                    displayHeight = geo.height,
                    rotationDegrees = geo.rotationDegrees
                )
                val duration = payload.durationMs.coerceIn(60L, 2000L)
                if (displayAware != null && targetDisplayId > 0) {
                    displayAware.performSwipe(startX, startY, end.x, end.y, duration, targetDisplayId)
                } else {
                    executor.performSwipe(startX, startY, end.x, end.y, duration)
                }
            }

            CastProtocol.ControlAction.SCROLL -> {
                val centerNx = if (payload.nx == 0.0 && payload.ny == 0.0) 0.5 else payload.nx
                val centerNy = if (payload.nx == 0.0 && payload.ny == 0.0) 0.5 else payload.ny
                val dyNorm = (-payload.deltaY / 1000.0).coerceIn(-0.35, 0.35)
                val dxNorm = (-payload.deltaX / 1000.0).coerceIn(-0.35, 0.35)
                val p1 = CoordinateMapper.normalizedToDisplay(
                    centerNx, centerNy, geo.width, geo.height, geo.rotationDegrees
                )
                val p2 = CoordinateMapper.normalizedToDisplay(
                    centerNx + dxNorm, centerNy + dyNorm, geo.width, geo.height, geo.rotationDegrees
                )
                if (displayAware != null && targetDisplayId > 0) {
                    displayAware.performSwipe(p1.x, p1.y, p2.x, p2.y, 180L, targetDisplayId)
                } else {
                    executor.performSwipe(p1.x, p1.y, p2.x, p2.y, 180L)
                }
            }

            CastProtocol.ControlAction.POINTER_MOVE,
            CastProtocol.ControlAction.POINTER_UP -> true

            CastProtocol.ControlAction.KEY_EVENT -> {
                if (displayAware != null && targetDisplayId > 0) {
                    displayAware.performKeyEvent(payload.keyCode, targetDisplayId)
                } else {
                    executor.performKeyEvent(payload.keyCode)
                }
            }

            CastProtocol.ControlAction.TEXT_INPUT -> {
                if (displayAware != null && targetDisplayId > 0) {
                    displayAware.performTextInput(payload.text, targetDisplayId)
                } else {
                    executor.performTextInput(payload.text)
                }
            }

            else -> false
        }
    }
}
