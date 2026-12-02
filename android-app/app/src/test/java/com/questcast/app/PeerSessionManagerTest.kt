package com.questcast.app.data

import com.questcast.app.discovery.PeerInfo
import com.questcast.app.protocol.ApprovalDecision
import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.DeviceAuthRequest
import com.questcast.app.protocol.PairRequest
import com.questcast.app.protocol.PairingManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerSessionManagerTest {

    @Test
    fun pairPersistSurvivesRestartSilentRenewalAcrossIpChangeAndUntrustClearsCredential() {
        val kv = InMemoryKeyValueStore()
        val remoteTrustedStore = TrustedDevicesStore(InMemoryKeyValueStore())
        val remotePairing = PairingManager(
            trustedDevicesStore = remoteTrustedStore,
            localDeviceIdProvider = { "pc-host-001" },
            localDeviceNameProvider = { "My Desktop PC" },
            localDeviceTypeProvider = { CastProtocol.DeviceType.PC }
        )

        var simulatedClientIp = "192.168.1.50"
        val transport = object : PeerSessionHttpTransport {
            override fun postJson(url: String, body: String, readTimeoutMs: Int): Pair<Int, String> {
                return when {
                    url.endsWith("/api/pair/request") -> {
                        val req = PairRequest.fromJsonString(body)
                        val res = remotePairing.pairWithPin(req, clientIp = simulatedClientIp)
                        val code = if (res.ok) 200 else 401
                        code to res.toJson().toString()
                    }
                    url.endsWith("/api/pair/auth-device") -> {
                        val req = DeviceAuthRequest.fromJsonString(body)
                        val res = remotePairing.authenticateWithDeviceSecret(
                            deviceId = req.deviceId,
                            deviceSecret = req.deviceSecret,
                            clientName = req.clientName,
                            clientType = req.clientType,
                            clientIp = simulatedClientIp
                        )
                        val code = if (res.ok) 200 else 401
                        code to res.toJson().toString()
                    }
                    else -> 404 to """{"ok":false,"error":"not found"}"""
                }
            }
        }

        val mgr1 = PeerSessionManager(
            store = kv,
            localDeviceIdProvider = { "phone-pixel-9" },
            localDeviceNameProvider = { "Pixel 9" },
            localDeviceTypeProvider = { CastProtocol.DeviceType.PHONE },
            transport = transport
        )

        // 1. Pair once via PIN -> persists deviceSecret + sessionToken
        val pin = remotePairing.getCurrentPin()
        val pairRes = mgr1.pairWithPin(
            ip = "192.168.1.100",
            port = 18765,
            pin = pin,
            wantControl = true
        )
        assertTrue(pairRes.ok)
        assertNotNull(pairRes.sessionToken)
        assertNotNull(pairRes.deviceSecret)
        assertTrue(pairRes.deviceSecret!!.startsWith("qc_sec_"))
        assertEquals("pc-host-001", pairRes.deviceId)
        assertEquals("My Desktop PC", pairRes.deviceName)

        // 2. Simulate full app restart (brand new PeerSessionManager backed by same KeyValueStore)
        val mgr2 = PeerSessionManager(
            store = kv,
            localDeviceIdProvider = { "phone-pixel-9" },
            localDeviceNameProvider = { "Pixel 9" },
            localDeviceTypeProvider = { CastProtocol.DeviceType.PHONE },
            transport = transport
        )
        val persisted = mgr2.listTrustedOutgoingPeers()
        assertEquals(1, persisted.size)
        assertEquals("pc-host-001", persisted[0].peerDeviceId)
        assertEquals("My Desktop PC", persisted[0].peerName)
        assertEquals(pairRes.deviceSecret, persisted[0].deviceSecret)

        // Preferred target auto-selects when exactly 1 trusted peer exists (and updates IP from discovery)
        val preferred = mgr2.getPreferredTargetPeer(
            onlinePeers = listOf(
                PeerInfo(
                    deviceId = "pc-host-001",
                    deviceName = "My Desktop PC",
                    deviceType = CastProtocol.DeviceType.PC,
                    ipAddress = "192.168.1.222",
                    httpPort = 18765,
                    capabilities = listOf(CastProtocol.Capability.CAST_RECEIVE),
                    streaming = false,
                    controlEnabled = true,
                    lastSeenMs = System.currentTimeMillis()
                )
            )
        )
        assertNotNull(preferred)
        assertEquals("192.168.1.222", preferred!!.lastIp)

        // 3. Simulate server restart / 401 session revocation + Wi-Fi IP change
        remotePairing.revokeAll()
        mgr2.invalidateSessionToken("pc-host-001")
        simulatedClientIp = "192.168.1.99"

        // Silent auth-device renewal succeeds with ZERO PIN prompt even after IP changed!
        val renewed = mgr2.ensureValidToken(
            peerIdOrIp = "pc-host-001",
            port = 18765,
            currentIp = "192.168.1.222"
        )
        assertTrue("Expected silent renewal to succeed, got $renewed", renewed is PeerTokenResult.Ready)
        val ready = renewed as PeerTokenResult.Ready
        assertNotEquals(pairRes.sessionToken, ready.token)
        assertTrue(remotePairing.verifyToken(ready.token, clientIp = simulatedClientIp))
        assertTrue(remotePairing.hasPermission(ready.token, CastProtocol.Capability.REMOTE_CONTROL))

        // 4. Remote device explicitly untrusts our phone -> 401 DEVICE_UNTRUSTED clears local credential!
        assertTrue(remotePairing.untrustDevice("phone-pixel-9"))
        mgr2.invalidateSessionToken("pc-host-001")
        val afterUntrust = mgr2.ensureValidToken("pc-host-001", port = 18765, forceRefresh = true)
        assertTrue("Expected RequiresPairing after untrust, got $afterUntrust", afterUntrust is PeerTokenResult.RequiresPairing)
        assertTrue((afterUntrust as PeerTokenResult.RequiresPairing).untrusted)
        assertNull(mgr2.findPeer("pc-host-001"))
        assertEquals(0, mgr2.listTrustedOutgoingPeers().size)
    }

    @Test
    fun oneTapPairingEstablishesBidirectionalMutualTrustAndSilentRenewal() {
        // Device A = Phone, Device B = Quest 3
        val phoneInboundStore = TrustedDevicesStore(InMemoryKeyValueStore())
        val phonePairing = PairingManager(
            requireApprovalHandler = true,
            trustedDevicesStore = phoneInboundStore,
            localDeviceIdProvider = { "phone-a" },
            localDeviceNameProvider = { "Xiaomi 14" },
            localDeviceTypeProvider = { CastProtocol.DeviceType.PHONE }
        )
        val questInboundStore = TrustedDevicesStore(InMemoryKeyValueStore())
        val questPairing = PairingManager(
            requireApprovalHandler = true,
            trustedDevicesStore = questInboundStore,
            localDeviceIdProvider = { "quest-b" },
            localDeviceNameProvider = { "Quest 3" },
            localDeviceTypeProvider = { CastProtocol.DeviceType.QUEST }
        )
        questPairing.approvalHandler = { ApprovalDecision(approved = true, grantControl = true) }

        val phoneToQuestTransport = object : PeerSessionHttpTransport {
            override fun postJson(url: String, body: String, readTimeoutMs: Int): Pair<Int, String> {
                return when {
                    url.endsWith("/api/pair/request") -> {
                        val req = PairRequest.fromJsonString(body)
                        val res = questPairing.pairWithPin(req, clientIp = "192.168.1.20")
                        (if (res.ok) 200 else 401) to res.toJson().toString()
                    }
                    url.endsWith("/api/pair/auth-device") -> {
                        val req = DeviceAuthRequest.fromJsonString(body)
                        val res = questPairing.authenticateWithDeviceSecret(
                            deviceId = req.deviceId,
                            deviceSecret = req.deviceSecret,
                            clientName = req.clientName,
                            clientType = req.clientType,
                            clientIp = "192.168.1.20"
                        )
                        (if (res.ok) 200 else 401) to res.toJson().toString()
                    }
                    else -> 404 to """{"ok":false}"""
                }
            }
        }

        val questToPhoneTransport = object : PeerSessionHttpTransport {
            override fun postJson(url: String, body: String, readTimeoutMs: Int): Pair<Int, String> {
                return when {
                    url.endsWith("/api/pair/auth-device") -> {
                        val req = DeviceAuthRequest.fromJsonString(body)
                        val res = phonePairing.authenticateWithDeviceSecret(
                            deviceId = req.deviceId,
                            deviceSecret = req.deviceSecret,
                            clientName = req.clientName,
                            clientType = req.clientType,
                            clientIp = "192.168.1.30"
                        )
                        (if (res.ok) 200 else 401) to res.toJson().toString()
                    }
                    else -> 404 to """{"ok":false}"""
                }
            }
        }

        val phonePeers = PeerSessionManager(
            store = InMemoryKeyValueStore(),
            localDeviceIdProvider = { "phone-a" },
            localDeviceNameProvider = { "Xiaomi 14" },
            localDeviceTypeProvider = { CastProtocol.DeviceType.PHONE },
            transport = phoneToQuestTransport
        )
        val questPeers = PeerSessionManager(
            store = InMemoryKeyValueStore(),
            localDeviceIdProvider = { "quest-b" },
            localDeviceNameProvider = { "Quest 3" },
            localDeviceTypeProvider = { CastProtocol.DeviceType.QUEST },
            transport = questToPhoneTransport
        )

        // Wire mutual trust callbacks identically to CastRuntime
        questPairing.onReciprocalTrustAccepted = { cid, cname, ctype, cip, cport, rSecret, allowCtrl ->
            questPeers.registerReciprocalOutgoingPeer(cid, cname, ctype, cip, cport, rSecret, allowCtrl)
        }
        phonePeers.onMutualTrustEstablished = { pid, pname, ptype, pip, rHash, allowCtrl, nowMs ->
            phonePairing.registerReciprocalTrustedDevice(pid, pname, ptype, pip, rHash, allowCtrl, nowMs)
        }

        // Phone initiates ONE_TAP pairing to Quest 3 (ZERO PIN!)
        val res = phonePeers.pairOneTap(
            ip = "192.168.1.30",
            port = 18765,
            wantControl = true,
            fallbackPeerId = "quest-b",
            fallbackPeerName = "Quest 3",
            fallbackPeerType = CastProtocol.DeviceType.QUEST
        )
        assertTrue(res.ok)
        assertNotNull(res.sessionToken)

        // Both sides now have outbound + inbound trust!
        assertNotNull(phonePeers.findPeer("quest-b"))
        assertNotNull(phoneInboundStore.findById("quest-b"))
        assertNotNull(questPeers.findPeer("phone-a"))
        assertNotNull(questInboundStore.findById("phone-a"))

        // Quest 3 can IMMEDIATELY connect back to Phone via silent auth-device with ZERO second pairing!
        val questToPhoneTok = questPeers.ensureValidToken("phone-a", port = 18765, currentIp = "192.168.1.20")
        assertTrue("Expected Quest -> Phone silent auth to succeed, got $questToPhoneTok", questToPhoneTok is PeerTokenResult.Ready)
        val readyBack = questToPhoneTok as PeerTokenResult.Ready
        assertTrue(phonePairing.verifyToken(readyBack.token, clientIp = "192.168.1.30"))

        // Rename updates outgoing peer cleanly
        assertTrue(phonePeers.renamePeer("quest-b", "Living Room Quest"))
        assertEquals("Living Room Quest", phonePeers.findPeer("quest-b")?.peerName)
    }
}
