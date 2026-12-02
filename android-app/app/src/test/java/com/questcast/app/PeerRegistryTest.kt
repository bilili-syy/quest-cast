package com.questcast.app.discovery

import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.DiscoveryPacket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerRegistryTest {

    @Test
    fun filtersSelfUpdatesAndPrunesStalePeers() {
        val registry = PeerRegistry(selfDeviceId = "quest-self", staleTimeoutMs = 8_000L)
        val t0 = 100_000L

        // Self packet must be ignored
        val selfPkt = DiscoveryPacket(
            deviceId = "quest-self",
            deviceName = "My Quest",
            deviceType = CastProtocol.DeviceType.QUEST
        )
        assertFalse(registry.upsert(selfPkt, "192.168.1.10", t0))
        assertEquals(0, registry.getOnlinePeers(t0).size)

        // Add two remote peers
        val phonePkt = DiscoveryPacket(
            deviceId = "phone-1",
            deviceName = "Xiaomi 14",
            deviceType = CastProtocol.DeviceType.PHONE,
            streaming = false
        )
        val tvPkt = DiscoveryPacket(
            deviceId = "tv-1",
            deviceName = "Living Room TV",
            deviceType = CastProtocol.DeviceType.TV,
            streaming = true,
            controlEnabled = true
        )
        assertTrue(registry.upsert(phonePkt, "192.168.1.20", t0))
        assertTrue(registry.upsert(tvPkt, "192.168.1.30", t0 + 1_000L))

        // Streaming peer sorts first
        val list = registry.getOnlinePeers(t0 + 2_000L)
        assertEquals(2, list.size)
        assertEquals("tv-1", list[0].deviceId)
        assertEquals("phone-1", list[1].deviceId)

        // At t0 + 8500ms, phone-1 (seen at t0) expires while tv-1 (seen at t0+1000) stays online
        val afterPrune = registry.getOnlinePeers(t0 + 8_500L)
        assertEquals(1, afterPrune.size)
        assertEquals("tv-1", afterPrune[0].deviceId)

        // At t0 + 10000ms, tv-1 also expires
        assertEquals(0, registry.getOnlinePeers(t0 + 10_000L).size)
    }

    @Test
    fun capsRegistryAt64PeersAndEvictsStalestEntries() {
        val registry = PeerRegistry(selfDeviceId = "self-cap", staleTimeoutMs = 60_000L)
        val baseTime = 500_000L

        for (i in 1..70) {
            val pkt = DiscoveryPacket(
                deviceId = "peer-$i",
                deviceName = "Device $i",
                deviceType = CastProtocol.DeviceType.PHONE
            )
            assertTrue(registry.upsert(pkt, "192.168.1.${i % 250 + 1}", nowMs = baseTime + i * 10L))
        }

        val online = registry.getOnlinePeers(nowMs = baseTime + 1_000L)
        assertEquals(PeerRegistry.DEFAULT_MAX_PEERS, online.size)
        assertEquals(64, online.size)

        val ids = online.map { it.deviceId }.toSet()
        // Oldest 6 peers (peer-1..peer-6) must have been evicted
        for (evicted in 1..6) {
            assertFalse("Expected stalest peer-$evicted to be evicted", "peer-$evicted" in ids)
        }
        // Newest 64 peers (peer-7..peer-70) must be retained
        for (kept in 7..70) {
            assertTrue("Expected newer peer-$kept to be kept", "peer-$kept" in ids)
        }
    }
}
