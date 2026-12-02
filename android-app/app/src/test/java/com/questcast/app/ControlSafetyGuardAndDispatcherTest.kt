package com.questcast.app.control

import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.ControlInputPayload
import com.questcast.app.protocol.PairRequest
import com.questcast.app.protocol.PairingManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlSafetyGuardAndDispatcherTest {

    private class FakeGestureExecutor(var ready: Boolean = true) : GestureExecutor {
        var lastAction = ""
        var lastX = 0f
        var lastY = 0f
        var lastX2 = 0f
        var lastY2 = 0f
        var lastKey = ""
        var lastText = ""

        override fun isReady(): Boolean = ready
        override fun performTap(x: Float, y: Float, durationMs: Long): Boolean {
            lastAction = "TAP"; lastX = x; lastY = y; return true
        }
        override fun performLongPress(x: Float, y: Float, durationMs: Long): Boolean {
            lastAction = "LONG_PRESS"; lastX = x; lastY = y; return true
        }
        override fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
            lastAction = "SWIPE"; lastX = x1; lastY = y1; lastX2 = x2; lastY2 = y2; return true
        }
        override fun performKeyEvent(keyCode: String): Boolean {
            lastAction = "KEY"; lastKey = keyCode; return true
        }
        override fun performTextInput(text: String): Boolean {
            lastAction = "TEXT"; lastText = text; return true
        }
    }

    @Test
    fun enforcesScopedRemoteControlPermissionAndOptInAndEmergencyStop() {
        val now = 2_000_000L
        val pairing = PairingManager(initialNowMs = now)

        // 1. Pair WITHOUT requesting REMOTE_CONTROL (default wantControl = false)
        val viewPin = pairing.getCurrentPin(now)
        val viewOnlyToken = pairing.pairWithPin(
            PairRequest("v1", "Viewer", "WEB", viewPin, wantControl = false),
            now,
            "192.168.1.30"
        ).sessionToken!!

        // 2. Pair WITH REMOTE_CONTROL permission (using newly rotated one-time PIN)
        val ctrlPin = pairing.getCurrentPin(now + 10L)
        val ctrlToken = pairing.pairWithPin(
            PairRequest("p1", "Phone", "PHONE", ctrlPin, wantControl = true),
            now + 10L,
            "192.168.1.31"
        ).sessionToken!!

        var emergencyInvoked = false
        var authPromptCode = ""
        val guard = ControlSafetyGuard(pairing) { emergencyInvoked = true }
        val fakeExec = FakeGestureExecutor()
        val dispatcher = RemoteControlDispatcher(
            safetyGuard = guard,
            executorProvider = { fakeExec },
            geometryProvider = { DisplayGeometry(1000, 2000, 0) },
            onControlAuthorizationNeeded = { code, _ -> authPromptCode = code }
        )

        val tapPayload = ControlInputPayload(action = CastProtocol.ControlAction.TAP, nx = 0.5, ny = 0.25)

        // Default disabled => rejected with structured Chinese error + CONTROL_DISABLED + triggers prompt
        val disabledRes = dispatcher.dispatch(ctrlToken, tapPayload, now + 20L, "192.168.1.31")
        assertFalse(disabledRes.ok)
        assertEquals(ControlErrorCode.CONTROL_DISABLED, disabledRes.code)
        assertTrue(disabledRes.message.contains("未开启"))
        assertEquals(ControlErrorCode.CONTROL_DISABLED, authPromptCode)

        // Enable control => bad token rejected, AND token WITHOUT REMOTE_CONTROL rejected with PERMISSION_DENIED
        guard.setControlEnabled(true)
        assertFalse(dispatcher.dispatch("qc_tok_invalid", tapPayload, now + 20L, "192.168.1.31").ok)
        val noPermRes = dispatcher.dispatch(viewOnlyToken, tapPayload, now + 20L, "192.168.1.30")
        assertFalse(noPermRes.ok)
        assertEquals(ControlErrorCode.PERMISSION_DENIED, noPermRes.code)
        assertTrue(noPermRes.message.contains("未授予远程控制权限"))

        // Accessibility inactive => ACCESSIBILITY_INACTIVE Chinese error + triggers prompt
        fakeExec.ready = false
        val noAccRes = dispatcher.dispatch(ctrlToken, tapPayload, now + 20L, "192.168.1.31")
        assertFalse(noAccRes.ok)
        assertEquals(ControlErrorCode.ACCESSIBILITY_INACTIVE, noAccRes.code)
        assertTrue(noAccRes.message.contains("无障碍"))
        assertEquals(ControlErrorCode.ACCESSIBILITY_INACTIVE, authPromptCode)
        fakeExec.ready = true

        // Valid control token => TAP executes at (500, 500) even if LAN IP changed
        val tapRes = dispatcher.dispatch(ctrlToken, tapPayload, now + 20L, "192.168.1.99")
        assertTrue(tapRes.ok)
        assertEquals("TAP", fakeExec.lastAction)
        assertEquals(500f, fakeExec.lastX, 1f)
        assertEquals(500f, fakeExec.lastY, 1f)

        // SWIPE
        val swipeRes = dispatcher.dispatch(
            ctrlToken,
            ControlInputPayload(CastProtocol.ControlAction.SWIPE, nx = 0.1, ny = 0.8, nx2 = 0.9, ny2 = 0.2, durationMs = 200),
            now + 30L,
            "192.168.1.31"
        )
        assertTrue(swipeRes.ok)
        assertEquals("SWIPE", fakeExec.lastAction)
        assertEquals(100f, fakeExec.lastX, 1f)
        assertEquals(1600f, fakeExec.lastY, 1f)
        assertEquals(900f, fakeExec.lastX2, 1f)
        assertEquals(400f, fakeExec.lastY2, 1f)

        // KEY_EVENT & TEXT_INPUT
        assertTrue(dispatcher.dispatch(ctrlToken, ControlInputPayload(CastProtocol.ControlAction.KEY_EVENT, keyCode = "BACK"), now + 40L, "192.168.1.31").ok)
        assertEquals("BACK", fakeExec.lastKey)

        assertTrue(dispatcher.dispatch(ctrlToken, ControlInputPayload(CastProtocol.ControlAction.TEXT_INPUT, text = "hello"), now + 50L, "192.168.1.31").ok)
        assertEquals("hello", fakeExec.lastText)

        // Disabling remote control blocks control immediately
        guard.setControlEnabled(false)
        assertFalse(pairing.hasPermission(ctrlToken, CastProtocol.Capability.REMOTE_CONTROL, "192.168.1.31", now + 60L))
        assertFalse(dispatcher.dispatch(ctrlToken, tapPayload, now + 65L, "192.168.1.31").ok)

        // Re-enabling the normal toggle restores REMOTE_CONTROL for trusted allowControl=true sessions
        // (while view-only sessions remain blocked)
        guard.setControlEnabled(true)
        assertTrue(dispatcher.dispatch(ctrlToken, tapPayload, now + 70L, "192.168.1.31").ok)
        assertFalse(dispatcher.dispatch(viewOnlyToken, tapPayload, now + 71L, "192.168.1.30").ok)

        // Emergency stop disables control & permanently revokes REMOTE_CONTROL for active sessions
        // (even after toggling back on) — while preserving trusted devices & viewing sessions!
        guard.emergencyStop()
        assertTrue(emergencyInvoked)
        assertFalse(guard.isControlEnabled())
        assertFalse(pairing.hasPermission(ctrlToken, CastProtocol.Capability.REMOTE_CONTROL, "192.168.1.31", now + 80L))
        guard.setControlEnabled(true)
        assertFalse(dispatcher.dispatch(ctrlToken, tapPayload, now + 85L, "192.168.1.31").ok)
        assertTrue("Emergency stop must keep viewing session alive", pairing.verifyToken(viewOnlyToken, now + 80L, "192.168.1.30"))
        assertTrue("Emergency stop must preserve trusted devices", pairing.listTrustedDevices().isNotEmpty())
    }
}
