package com.questcast.app.control

import android.view.KeyEvent
import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.ControlInputPayload
import com.questcast.app.protocol.PairRequest
import com.questcast.app.protocol.PairingManager
import com.questcast.app.protocol.StreamStartPayload
import com.questcast.app.ui.RemoteViewerActivity
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase2ShizukuControlChannelTest {

    private class FakeDisplayAwareExecutor(
        var ready: Boolean = true,
        var succeed: Boolean = true
    ) : DisplayAwareGestureExecutor {
        var calls = 0
        var lastDisplayId = -1
        var lastX = 0f
        var lastY = 0f
        var lastKey = ""
        var lastText = ""

        override fun isReady(): Boolean = ready
        override fun performTap(x: Float, y: Float, durationMs: Long, displayId: Int): Boolean {
            calls++; lastDisplayId = displayId; lastX = x; lastY = y; return succeed
        }
        override fun performLongPress(x: Float, y: Float, durationMs: Long, displayId: Int): Boolean {
            calls++; lastDisplayId = displayId; lastX = x; lastY = y; return succeed
        }
        override fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long, displayId: Int): Boolean {
            calls++; lastDisplayId = displayId; lastX = x2; lastY = y2; return succeed
        }
        override fun performKeyEvent(keyCode: String, displayId: Int): Boolean {
            calls++; lastDisplayId = displayId; lastKey = keyCode; return succeed
        }
        override fun performTextInput(text: String, displayId: Int): Boolean {
            calls++; lastDisplayId = displayId; lastText = text; return succeed
        }
    }

    @Test
    fun dispatcherPrioritizesShizukuFallsBackToAccessibilityAndRoutesDisplayId() {
        val now = 3_000_000L
        val pairing = PairingManager(initialNowMs = now)
        val pin = pairing.getCurrentPin(now)
        val token = pairing.pairWithPin(
            PairRequest("q1", "Quest 3", CastProtocol.DeviceType.QUEST, pin, wantControl = true),
            now,
            "192.168.1.50"
        ).sessionToken!!

        val guard = ControlSafetyGuard(pairing)
        guard.setControlEnabled(true)

        val shizukuExec = FakeDisplayAwareExecutor(ready = true)
        val accExec = FakeDisplayAwareExecutor(ready = true)
        var targetDisplayId = 0

        val dispatcher = RemoteControlDispatcher(
            safetyGuard = guard,
            executorProvider = { accExec },
            geometryProvider = { DisplayGeometry(1000, 2000, 0) },
            shizukuExecutorProvider = { shizukuExec },
            targetDisplayIdProvider = { targetDisplayId }
        )

        // 1. Both ready -> Shizuku wins, uses shared CoordinateMapper (0.5, 0.25) -> (500, 500)
        assertEquals(CastProtocol.ControlChannel.SHIZUKU, dispatcher.activeControlChannel())
        val r1 = dispatcher.dispatch(token, ControlInputPayload(CastProtocol.ControlAction.TAP, nx = 0.5, ny = 0.25), now + 10, "192.168.1.50")
        assertTrue(r1.ok)
        assertEquals(CastProtocol.ControlChannel.SHIZUKU, r1.channel)
        assertEquals(1, shizukuExec.calls)
        assertEquals(0, accExec.calls)
        assertEquals(500f, shizukuExec.lastX, 1f)
        assertEquals(500f, shizukuExec.lastY, 1f)
        assertEquals(0, shizukuExec.lastDisplayId)

        // 2. Single-app virtual display active (displayId = 7) -> Shizuku injects onto display #7
        targetDisplayId = 7
        val r2 = dispatcher.dispatch(token, ControlInputPayload(CastProtocol.ControlAction.KEY_EVENT, keyCode = CastProtocol.KeyCode.BACK), now + 20, "192.168.1.50")
        assertTrue(r2.ok)
        assertEquals(7, shizukuExec.lastDisplayId)
        assertEquals(CastProtocol.KeyCode.BACK, shizukuExec.lastKey)

        // 3. Turn off Accessibility while Shizuku is ON -> Shizuku continues working
        accExec.ready = false
        assertEquals(CastProtocol.ControlChannel.SHIZUKU, dispatcher.activeControlChannel())
        val r3 = dispatcher.dispatch(token, ControlInputPayload(CastProtocol.ControlAction.TEXT_INPUT, text = "hi"), now + 30, "192.168.1.50")
        assertTrue(r3.ok)
        assertEquals("hi", shizukuExec.lastText)

        // 4. Stop Shizuku, turn Accessibility ON -> falls back seamlessly to Accessibility
        shizukuExec.ready = false
        accExec.ready = true
        targetDisplayId = 0
        assertEquals(CastProtocol.ControlChannel.ACCESSIBILITY, dispatcher.activeControlChannel())
        val r4 = dispatcher.dispatch(token, ControlInputPayload(CastProtocol.ControlAction.TAP, nx = 0.2, ny = 0.4), now + 40, "192.168.1.50")
        assertTrue(r4.ok)
        assertEquals(CastProtocol.ControlChannel.ACCESSIBILITY, r4.channel)
        assertEquals(1, accExec.calls)
        assertEquals(200f, accExec.lastX, 1f)
        assertEquals(800f, accExec.lastY, 1f)

        // 5. Both OFF -> channel == none and returns ACCESSIBILITY_INACTIVE
        accExec.ready = false
        assertEquals(CastProtocol.ControlChannel.NONE, dispatcher.activeControlChannel())
        val r5 = dispatcher.dispatch(token, ControlInputPayload(CastProtocol.ControlAction.TAP, nx = 0.5, ny = 0.5), now + 50, "192.168.1.50")
        assertFalse(r5.ok)
        assertEquals(ControlErrorCode.ACCESSIBILITY_INACTIVE, r5.code)
        assertEquals(CastProtocol.ControlChannel.NONE, r5.channel)
    }

    @Test
    fun controlChannelProtocolAndViewerRecoveryRules() {
        // Shizuku active with Accessibility OFF must NOT show lost-control banner and MUST allow auto-control
        val startJson = StreamStartPayload(
            role = CastProtocol.StreamRole.PUBLISHER,
            controlEnabled = true,
            accessibilityActive = false,
            controlChannel = CastProtocol.ControlChannel.SHIZUKU
        ).toJson()
        val parsed = StreamStartPayload.fromJson(startJson)
        assertEquals(CastProtocol.ControlChannel.SHIZUKU, parsed.controlChannel)
        assertTrue(
            RemoteViewerActivity.shouldAutoEnableControl(
                pairingAllowsControl = true,
                hostControlEnabled = parsed.controlEnabled,
                hostControlChannel = parsed.controlChannel
            )
        )

        // STATUS_UPDATE with controlChannel=shizuku & accessibilityActive=false resolves to shizuku
        val shizukuStatus = JSONObject()
            .put("controlChannel", CastProtocol.ControlChannel.SHIZUKU)
            .put("accessibilityActive", false)
        assertEquals(
            CastProtocol.ControlChannel.SHIZUKU,
            RemoteViewerActivity.resolveControlChannelFromStatus(shizukuStatus, CastProtocol.ControlChannel.NONE)
        )

        // STATUS_UPDATE with controlChannel=none resolves to none -> triggers Phase 1 banner
        val noneStatus = JSONObject()
            .put("controlChannel", CastProtocol.ControlChannel.NONE)
            .put("accessibilityActive", false)
        assertEquals(
            CastProtocol.ControlChannel.NONE,
            RemoteViewerActivity.resolveControlChannelFromStatus(noneStatus, CastProtocol.ControlChannel.SHIZUKU)
        )
        assertFalse(
            RemoteViewerActivity.shouldAutoEnableControl(
                pairingAllowsControl = true,
                hostControlEnabled = true,
                hostControlChannel = CastProtocol.ControlChannel.NONE
            )
        )

        // Legacy peer without controlChannel falls back to accessibilityActive
        val legacyStatus = JSONObject().put("accessibilityActive", true)
        assertEquals(
            CastProtocol.ControlChannel.ACCESSIBILITY,
            RemoteViewerActivity.resolveControlChannelFromStatus(legacyStatus, CastProtocol.ControlChannel.NONE)
        )

        // Keycode mapping sanity check
        assertEquals(KeyEvent.KEYCODE_BACK, ShizukuControlManager.mapKeyCode(CastProtocol.KeyCode.BACK))
        assertEquals(KeyEvent.KEYCODE_HOME, ShizukuControlManager.mapKeyCode(CastProtocol.KeyCode.HOME))
        assertEquals(KeyEvent.KEYCODE_APP_SWITCH, ShizukuControlManager.mapKeyCode(CastProtocol.KeyCode.RECENTS))

        // Xiaomi / Redmi / POCO detection
        assertTrue(ShizukuControlManager.isXiaomiFamily("Xiaomi"))
        assertTrue(ShizukuControlManager.isXiaomiFamily("Redmi"))
        assertTrue(ShizukuControlManager.isXiaomiFamily("POCO"))
        assertFalse(ShizukuControlManager.isXiaomiFamily("Samsung"))
        assertFalse(ShizukuControlManager.isXiaomiFamily("Oculus"))
    }

    @Test
    fun singleAppDisplayRejectsInputWhenShizukuDisconnectsWithoutLeakingToAccessibility() {
        val now = 4_000_000L
        val pairing = PairingManager(initialNowMs = now)
        val pin = pairing.getCurrentPin(now)
        val token = pairing.pairWithPin(
            PairRequest("q1", "Quest 3", CastProtocol.DeviceType.QUEST, pin, wantControl = true),
            now,
            "192.168.1.51"
        ).sessionToken!!

        val guard = ControlSafetyGuard(pairing)
        guard.setControlEnabled(true)

        val shizukuExec = FakeDisplayAwareExecutor(ready = false)
        val accExec = FakeDisplayAwareExecutor(ready = true)

        val dispatcher = RemoteControlDispatcher(
            safetyGuard = guard,
            executorProvider = { accExec },
            geometryProvider = { DisplayGeometry(1080, 1920, 0) },
            shizukuExecutorProvider = { shizukuExec },
            targetDisplayIdProvider = { 7 }
        )

        // Even though Accessibility is READY, targetDisplayId = 7 MUST refuse to fall back to Display 0
        val res = dispatcher.dispatch(
            token,
            ControlInputPayload(CastProtocol.ControlAction.TAP, nx = 0.5, ny = 0.5),
            now + 10L,
            "192.168.1.51"
        )
        assertFalse(res.ok)
        assertEquals(ControlErrorCode.SINGLE_APP_CHANNEL_LOST, res.code)
        assertEquals(CastProtocol.ControlChannel.NONE, res.channel)
        assertEquals("Accessibility must NEVER receive clicks intended for virtual display #7", 0, accExec.calls)
    }

    @Test
    fun shizukuFirstInjectionFailureMarksChannelUnavailableAndFallsBackToAccessibilityOnDisplay0() {
        val now = 5_000_000L
        val pairing = PairingManager(initialNowMs = now)
        val pin = pairing.getCurrentPin(now)
        val token = pairing.pairWithPin(
            PairRequest("q1", "Quest 3", CastProtocol.DeviceType.QUEST, pin, wantControl = true),
            now,
            "192.168.1.52"
        ).sessionToken!!

        val guard = ControlSafetyGuard(pairing)
        guard.setControlEnabled(true)

        // Shizuku reports ready, but first injection returns false (e.g. Xiaomi missing USB debugging security settings)
        val shizukuExec = FakeDisplayAwareExecutor(ready = true, succeed = false)
        val accExec = FakeDisplayAwareExecutor(ready = true, succeed = true)
        var reportedFailReason = ""

        val dispatcher = RemoteControlDispatcher(
            safetyGuard = guard,
            executorProvider = { accExec },
            geometryProvider = { DisplayGeometry(1080, 2400, 0) },
            shizukuExecutorProvider = { shizukuExec },
            targetDisplayIdProvider = { 0 },
            onShizukuInjectionFailed = { reason ->
                reportedFailReason = reason
                shizukuExec.ready = false
            }
        )

        val res = dispatcher.dispatch(
            token,
            ControlInputPayload(CastProtocol.ControlAction.TAP, nx = 0.5, ny = 0.5),
            now + 10L,
            "192.168.1.52"
        )
        assertTrue("Tap on Display 0 must fall back seamlessly to Accessibility", res.ok)
        assertEquals(CastProtocol.ControlChannel.ACCESSIBILITY, res.channel)
        assertEquals(1, shizukuExec.calls)
        assertEquals(1, accExec.calls)
        assertTrue("Failure reason must be reported", reportedFailReason.isNotBlank())
        assertEquals(CastProtocol.ControlChannel.ACCESSIBILITY, dispatcher.activeControlChannel())
    }
}
