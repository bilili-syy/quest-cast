package com.questcast.app.handoff

import com.questcast.app.protocol.CastProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplayLaunchPolicyTest {

    @Test
    fun mirrorModeAlwaysTargetsDefaultWithoutFallback() {
        val decision = VirtualDisplayLaunchPolicy.resolve(
            requestedDisplayMode = CastProtocol.DisplayMode.MIRROR,
            availableDisplayIds = listOf(0, 2, 3),
            defaultDisplayId = 0
        )
        assertEquals(CastProtocol.DisplayMode.MIRROR, decision.requestedDisplayMode)
        assertEquals(CastProtocol.DisplayMode.MIRROR, decision.effectiveDisplayMode)
        assertNull(decision.targetDisplayId)
        assertFalse(decision.fallbackUsed)
    }

    @Test
    fun virtualSingleAppSelectsSecondaryDisplayWhenAvailable() {
        val decision = VirtualDisplayLaunchPolicy.resolve(
            requestedDisplayMode = CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP,
            availableDisplayIds = listOf(0, 4, 7),
            defaultDisplayId = 0
        )
        assertEquals(CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP, decision.requestedDisplayMode)
        assertEquals(CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP, decision.effectiveDisplayMode)
        assertEquals(4, decision.targetDisplayId)
        assertFalse(decision.fallbackUsed)
    }

    @Test
    fun virtualSingleAppFallsBackGracefullyWhenNoSecondaryDisplayExists() {
        val decision = VirtualDisplayLaunchPolicy.resolve(
            requestedDisplayMode = CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP,
            availableDisplayIds = listOf(0),
            defaultDisplayId = 0,
            shizukuAvailable = false
        )
        assertEquals(CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP, decision.requestedDisplayMode)
        assertEquals(CastProtocol.DisplayMode.MIRROR, decision.effectiveDisplayMode)
        assertNull(decision.targetDisplayId)
        assertTrue(decision.fallbackUsed)
        assertFalse(decision.useShizukuVirtualDisplay)
        assertTrue(decision.note.contains("降级"))
        assertFalse(VirtualDisplayLaunchPolicy.isSingleAppWindowSelectable(shizukuAvailable = false))
    }

    @Test
    fun virtualSingleAppUsesShizukuVirtualDisplayWhenShizukuIsAvailable() {
        val decision = VirtualDisplayLaunchPolicy.resolve(
            requestedDisplayMode = CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP,
            availableDisplayIds = listOf(0),
            defaultDisplayId = 0,
            shizukuAvailable = true
        )
        assertEquals(CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP, decision.requestedDisplayMode)
        assertEquals(CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP, decision.effectiveDisplayMode)
        assertFalse(decision.fallbackUsed)
        assertTrue(decision.useShizukuVirtualDisplay)
        assertTrue(VirtualDisplayLaunchPolicy.isSingleAppWindowSelectable(shizukuAvailable = true))
    }
}
