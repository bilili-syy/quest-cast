package com.questcast.app.data

import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.PairRequest
import com.questcast.app.protocol.PairingManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrustedDevicesStoreTest {

    @Test
    fun upsertRenameAndUntrustRevokesActiveSessionsInPairingManager() {
        val kv = InMemoryKeyValueStore()
        val trustedStore = TrustedDevicesStore(kv)
        val t0 = 10_000_000L
        val mgr = PairingManager(
            initialNowMs = t0,
            trustedDevicesStore = trustedStore
        )

        // Pair device A with control
        val pin1 = mgr.getCurrentPin(t0)
        val res1 = mgr.pairWithPin(
            PairRequest("quest-01", "Meta Quest 3", CastProtocol.DeviceType.QUEST, pin1, wantControl = true),
            nowMs = t0 + 100L,
            clientIp = "192.168.1.50"
        )
        assertTrue(res1.ok)
        val tokenA = res1.sessionToken!!

        // Pair device B
        val pin2 = mgr.getCurrentPin(t0 + 200L)
        val res2 = mgr.pairWithPin(
            PairRequest("phone-02", "Pixel 9", CastProtocol.DeviceType.PHONE, pin2, wantControl = false),
            nowMs = t0 + 300L,
            clientIp = "192.168.1.51"
        )
        assertTrue(res2.ok)
        val tokenB = res2.sessionToken!!

        // Verify persisted via reload
        val reloadedStore = TrustedDevicesStore(kv)
        val list = reloadedStore.listAll()
        assertEquals(2, list.size)
        val questEntry = reloadedStore.findById("quest-01")
        assertNotNull(questEntry)
        assertEquals("Meta Quest 3", questEntry!!.displayName)
        assertEquals("192.168.1.50", questEntry.lastIp)
        assertTrue(questEntry.allowControl)

        // Rename trusted device and verify active session reflects new alias
        assertTrue(mgr.renameTrustedDevice("quest-01", "My VR Headset"))
        assertEquals("My VR Headset", reloadedStore.findById("quest-01")!!.displayName)
        assertEquals("My VR Headset", mgr.getSession(tokenA, t0 + 400L, "192.168.1.50")!!.clientName)

        // Untrust quest-01 -> removes from store AND immediately revokes tokenA while keeping tokenB valid!
        assertTrue(mgr.untrustDevice("quest-01"))
        assertNull(reloadedStore.findById("quest-01"))
        assertEquals(1, mgr.listTrustedDevices().size)
        assertFalse(mgr.verifyToken(tokenA, t0 + 500L, "192.168.1.50"))
        assertTrue(mgr.verifyToken(tokenB, t0 + 500L, "192.168.1.51"))
    }
}
