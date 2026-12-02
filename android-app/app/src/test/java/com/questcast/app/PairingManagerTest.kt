package com.questcast.app.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingManagerTest {

    @Test
    fun pinGenerationOneTimeUseAndSlidingSessionLifecycle() {
        val t0 = 1_000_000L
        val mgr = PairingManager(
            pinTtlMs = 60_000L,
            sessionTtlMs = 300_000L,
            sessionMaxLifetimeMs = 700_000L,
            initialNowMs = t0
        )
        val pin = mgr.getCurrentPin(t0)

        assertEquals(6, pin.length)
        assertTrue(pin.all { it.isDigit() })

        // Wrong PIN rejected
        val wrongPin = if (pin == "000000") "111111" else "000000"
        val badRes = mgr.pairWithPin(PairRequest("c1", "Phone", "PHONE", wrongPin), t0 + 1000L, "192.168.1.20")
        assertFalse(badRes.ok)

        // Valid PIN accepted -> default permissions do NOT include REMOTE_CONTROL
        val okRes = mgr.pairWithPin(PairRequest("c1", "Phone", "PHONE", pin), t0 + 1000L, "192.168.1.20")
        assertTrue(okRes.ok)
        val token = okRes.sessionToken
        assertNotNull(token)
        assertTrue(token!!.startsWith("qc_tok_"))
        assertTrue(okRes.permissions.contains(CastProtocol.Capability.CAST_RECEIVE))
        assertTrue(okRes.permissions.contains(CastProtocol.Capability.CAST_SEND))
        assertTrue(okRes.permissions.contains(CastProtocol.Capability.APP_HANDOFF))
        assertFalse(okRes.permissions.contains(CastProtocol.Capability.REMOTE_CONTROL))

        // One-time PIN: reusing the same PIN immediately fails and PIN has rotated
        val newPin = mgr.getCurrentPin(t0 + 1500L)
        assertNotEquals(pin, newPin)
        val reuseRes = mgr.pairWithPin(PairRequest("c2", "Tablet", "PHONE", pin), t0 + 1500L, "192.168.1.21")
        assertFalse(reuseRes.ok)

        // Verify token + sliding renewal within maxLifetime
        assertTrue(mgr.verifyToken(token, t0 + 200_000L, "192.168.1.20"))
        assertEquals(1, mgr.activeSessionCount(t0 + 200_000L))
        // Because verifyToken renewed at t0 + 200_000, token is still valid at t0 + 400_000 (< 500_000)
        assertTrue(mgr.verifyToken(token, t0 + 400_000L, "192.168.1.20"))
        // Idle expiry after 300_000ms of inactivity (400_000 + 300_001 = 700_001)
        // Also hits hard maxLifetime (t0 + 1000 + 700_000 = t0 + 701_000)
        assertTrue(mgr.verifyToken(token, t0 + 699_000L, "192.168.1.20"))
        assertFalse(mgr.verifyToken(token, t0 + 701_001L, "192.168.1.20"))
        assertEquals(0, mgr.activeSessionCount(t0 + 701_001L))
    }

    @Test
    fun fiveConsecutiveFailuresRotatePinAndEnforceExponentialBackoff() {
        val t0 = 2_000_000L
        val mgr = PairingManager(pinTtlMs = 300_000L, initialNowMs = t0)
        val initialPin = mgr.getCurrentPin(t0)
        val badPin = if (initialPin == "999999") "888888" else "999999"

        // First 4 failures -> Incorrect PIN, no lockout yet
        for (i in 1..4) {
            val res = mgr.pairWithPin(PairRequest("atk", "Attacker", "WEB", badPin), t0 + i * 100L, "10.0.0.99")
            assertFalse(res.ok)
            assertEquals("Incorrect PIN", res.error)
            assertEquals(0L, res.retryAfterMs)
        }
        assertEquals(initialPin, mgr.getCurrentPin(t0 + 450L))

        // 5th failure -> immediate PIN rotation + 2s backoff
        val fifth = mgr.pairWithPin(PairRequest("atk", "Attacker", "WEB", badPin), t0 + 500L, "10.0.0.99")
        assertFalse(fifth.ok)
        assertEquals("Too many failed attempts", fifth.error)
        assertEquals(2_000L, fifth.retryAfterMs)
        val rotatedPin1 = mgr.getCurrentPin(t0 + 600L)
        assertNotEquals(initialPin, rotatedPin1)

        // Attempt during backoff (even with valid rotated PIN!) is blocked with remaining retryAfterMs
        val duringLockout = mgr.pairWithPin(PairRequest("atk", "Attacker", "WEB", rotatedPin1), t0 + 1_000L, "10.0.0.99")
        assertFalse(duringLockout.ok)
        assertEquals("Too many failed attempts", duringLockout.error)
        assertEquals(1_500L, duringLockout.retryAfterMs)

        // 6th failure after backoff expires -> 4s backoff + rotate again
        val badPin2 = if (rotatedPin1 == "123456") "654321" else "123456"
        val sixth = mgr.pairWithPin(PairRequest("atk", "Attacker", "WEB", badPin2), t0 + 2_600L, "10.0.0.99")
        assertFalse(sixth.ok)
        assertEquals("Too many failed attempts", sixth.error)
        assertEquals(4_000L, sixth.retryAfterMs)
        val rotatedPin2 = mgr.getCurrentPin(t0 + 2_700L)
        assertNotEquals(rotatedPin1, rotatedPin2)

        // 7th failure after 4s backoff -> 8s backoff
        val badPin3 = if (rotatedPin2 == "111222") "222111" else "111222"
        val seventh = mgr.pairWithPin(PairRequest("atk", "Attacker", "WEB", badPin3), t0 + 6_700L, "10.0.0.99")
        assertFalse(seventh.ok)
        assertEquals(8_000L, seventh.retryAfterMs)
    }

    @Test
    fun approvalHandlerControlsGrantAndFailClosedWhenRequired() {
        val t0 = 3_000_000L
        // Fail closed when requireApprovalHandler = true and no UI attached
        val headlessMgr = PairingManager(initialNowMs = t0, requireApprovalHandler = true)
        val headlessPin = headlessMgr.getCurrentPin(t0)
        val headlessRes = headlessMgr.pairWithPin(PairRequest("c1", "Web", "WEB", headlessPin), t0 + 100L, "192.168.1.5")
        assertFalse(headlessRes.ok)

        // Attach approval handler: deny
        var capturedFingerprint = ""
        var capturedIp = ""
        headlessMgr.approvalHandler = { pending ->
            capturedFingerprint = pending.fingerprint
            capturedIp = pending.clientIp
            ApprovalDecision(approved = false, grantControl = false)
        }
        val deniedRes = headlessMgr.pairWithPin(
            PairRequest("c1", "Web", "WEB", headlessPin, wantControl = true),
            t0 + 200L,
            "192.168.1.5"
        )
        assertFalse(deniedRes.ok)
        assertEquals("192.168.1.5", capturedIp)
        assertTrue(capturedFingerprint.matches(Regex("[0-9A-F]{4}-[0-9A-F]{4}")))

        // Approve WITHOUT control even though client requested wantControl = true
        headlessMgr.approvalHandler = { ApprovalDecision(approved = true, grantControl = false) }
        val viewOnlyPin = headlessMgr.getCurrentPin(t0 + 300L)
        val viewOnlyRes = headlessMgr.pairWithPin(
            PairRequest("c2", "Web", "WEB", viewOnlyPin, wantControl = true),
            t0 + 300L,
            "192.168.1.6"
        )
        assertTrue(viewOnlyRes.ok)
        assertTrue(headlessMgr.hasPermission(viewOnlyRes.sessionToken, CastProtocol.Capability.CAST_RECEIVE, "192.168.1.6", t0 + 400L))
        assertFalse(headlessMgr.hasPermission(viewOnlyRes.sessionToken, CastProtocol.Capability.REMOTE_CONTROL, "192.168.1.6", t0 + 400L))

        // Approve WITH control
        headlessMgr.approvalHandler = { ApprovalDecision(approved = true, grantControl = true) }
        val ctrlPin = headlessMgr.getCurrentPin(t0 + 500L)
        val ctrlRes = headlessMgr.pairWithPin(
            PairRequest("c3", "Quest", "QUEST", ctrlPin, wantControl = true),
            t0 + 500L,
            "192.168.1.7"
        )
        assertTrue(ctrlRes.ok)
        assertTrue(headlessMgr.hasPermission(ctrlRes.sessionToken, CastProtocol.Capability.REMOTE_CONTROL, "192.168.1.7", t0 + 600L))

        // revokePermissionAll strips REMOTE_CONTROL without revoking CAST_RECEIVE
        headlessMgr.revokePermissionAll(CastProtocol.Capability.REMOTE_CONTROL)
        assertFalse(headlessMgr.hasPermission(ctrlRes.sessionToken, CastProtocol.Capability.REMOTE_CONTROL, "192.168.1.7", t0 + 700L))
        assertTrue(headlessMgr.hasPermission(ctrlRes.sessionToken, CastProtocol.Capability.CAST_RECEIVE, "192.168.1.7", t0 + 700L))
    }

    @Test
    fun trustedSessionSurvivesLongDurationAndIpChangeAndAuthDeviceRenewalWorks() {
        val t0 = 5_000_000L
        val mgr = PairingManager(
            pinTtlMs = 10_000L,
            initialNowMs = t0,
            localDeviceIdProvider = { "android-host-1" },
            localDeviceNameProvider = { "Xiaomi 14" }
        )
        val pin1 = mgr.getCurrentPin(t0)

        // Expired PIN rejected by pairWithPin
        val expiredRes = mgr.pairWithPin(PairRequest("c1", "TV", "TV", pin1), t0 + 15_000L, "192.168.1.10")
        assertFalse(expiredRes.ok)
        assertEquals("PIN expired", expiredRes.error)

        // Refresh PIN generates fresh valid PIN and returns long-term deviceSecret
        val pin2 = mgr.refreshPin(t0 + 16_000L)
        val res = mgr.pairWithPin(PairRequest("c1", "TV", "TV", pin2, wantControl = true), t0 + 17_000L, "192.168.1.10")
        assertTrue(res.ok)
        val token = res.sessionToken!!
        val secret = res.deviceSecret!!
        assertTrue(secret.startsWith("qc_sec_"))
        assertEquals("android-host-1", res.deviceId)
        assertEquals("Xiaomi 14", res.deviceName)

        // Trusted sessions do NOT break after 2h/8h or Wi-Fi IP changes!
        val twoDaysLater = t0 + 48L * 60L * 60L * 1000L
        assertTrue(mgr.verifyToken(token, twoDaysLater, "192.168.1.99"))
        assertEquals(1, mgr.listActiveSessions(twoDaysLater).size)

        // Revoking session token does NOT untrust device: auth-device silently issues a fresh token!
        assertTrue(mgr.revokeToken(token))
        assertFalse(mgr.verifyToken(token, twoDaysLater, "192.168.1.99"))
        val authRes = mgr.authenticateWithDeviceSecret("c1", secret, "TV", "TV", "192.168.1.88", twoDaysLater + 1000L)
        assertTrue(authRes.ok)
        assertNotNull(authRes.sessionToken)
        assertTrue(authRes.permissions.contains(CastProtocol.Capability.REMOTE_CONTROL))

        // Untrusting device revokes active sessions AND causes auth-device to fail with DEVICE_UNTRUSTED
        assertTrue(mgr.untrustDevice("c1"))
        assertFalse(mgr.verifyToken(authRes.sessionToken, twoDaysLater + 2000L, "192.168.1.88"))
        val rejected = mgr.authenticateWithDeviceSecret("c1", secret, "TV", "TV", "192.168.1.88", twoDaysLater + 3000L)
        assertFalse(rejected.ok)
        assertEquals(PairingManager.CODE_DEVICE_UNTRUSTED, rejected.code)
    }

    @Test
    fun oneTapModeRequiresApprovalSucceedsWithoutPinEnforcesRateLimitAndFiresReciprocalTrust() {
        val t0 = 8_000_000L
        val mgr = PairingManager(
            initialNowMs = t0,
            requireApprovalHandler = true,
            localDeviceIdProvider = { "quest-host-3" },
            localDeviceNameProvider = { "Quest 3" },
            localDeviceTypeProvider = { CastProtocol.DeviceType.QUEST }
        )
        val initialPin = mgr.getCurrentPin(t0)

        // 1. Fail-closed when no approvalHandler attached
        val headlessRes = mgr.pairWithPin(
            PairRequest(
                clientId = "phone-1",
                clientName = "Xiaomi 14",
                clientType = CastProtocol.DeviceType.PHONE,
                pin = "",
                wantControl = true,
                mode = PairingManager.MODE_ONE_TAP
            ),
            nowMs = t0 + 100L,
            clientIp = "192.168.1.55"
        )
        assertFalse(headlessRes.ok)
        assertEquals("Local confirmation required", headlessRes.error)

        // 2. Approval handler receives ONE_TAP mode & clientPort; approval succeeds without consuming PIN
        var capturedMode = ""
        var capturedPort = 0
        var reciprocalCapturedSecret = ""
        var reciprocalCapturedClientId = ""
        var reciprocalCapturedPort = 0
        mgr.approvalHandler = { pending ->
            capturedMode = pending.mode
            capturedPort = pending.clientPort
            ApprovalDecision(approved = true, grantControl = true)
        }
        mgr.onReciprocalTrustAccepted = { cid, _, _, _, cPort, rSecret, _ ->
            reciprocalCapturedClientId = cid
            reciprocalCapturedPort = cPort
            reciprocalCapturedSecret = rSecret
        }

        val reciprocalSecret = PairingManager.generateDeviceSecret()
        val okRes = mgr.pairWithPin(
            PairRequest(
                clientId = "phone-1",
                clientName = "Xiaomi 14",
                clientType = CastProtocol.DeviceType.PHONE,
                pin = "",
                wantControl = true,
                mode = PairingManager.MODE_ONE_TAP,
                clientPort = 18765,
                reciprocalDeviceSecret = reciprocalSecret
            ),
            nowMs = t0 + 200L,
            clientIp = "192.168.1.55"
        )
        assertTrue(okRes.ok)
        assertNotNull(okRes.sessionToken)
        assertNotNull(okRes.deviceSecret)
        assertEquals(PairingManager.MODE_ONE_TAP, capturedMode)
        assertEquals(18765, capturedPort)
        assertEquals("phone-1", reciprocalCapturedClientId)
        assertEquals(18765, reciprocalCapturedPort)
        assertEquals(reciprocalSecret, reciprocalCapturedSecret)
        // 6-digit PIN was NOT consumed or rotated by ONE_TAP pairing
        assertEquals(initialPin, mgr.getCurrentPin(t0 + 250L))

        // 3. Per-IP rate limit: max 5 one-tap requests per 60s window (we already made 2 from 192.168.1.55)
        for (i in 3..5) {
            val r = mgr.pairWithPin(
                PairRequest("phone-1", "Xiaomi 14", CastProtocol.DeviceType.PHONE, "", true, PairingManager.MODE_ONE_TAP),
                nowMs = t0 + i * 100L,
                clientIp = "192.168.1.55"
            )
            assertTrue("Attempt #$i should succeed before rate limit", r.ok)
        }
        val sixth = mgr.pairWithPin(
            PairRequest("phone-1", "Xiaomi 14", CastProtocol.DeviceType.PHONE, "", true, PairingManager.MODE_ONE_TAP),
            nowMs = t0 + 600L,
            clientIp = "192.168.1.55"
        )
        assertFalse(sixth.ok)
        assertTrue(sixth.retryAfterMs > 0L)
        assertEquals("请求过于频繁，请稍后再试", sixth.error)

        // After 60s window slides past, IP is allowed again
        val afterWindow = mgr.pairWithPin(
            PairRequest("phone-1", "Xiaomi 14", CastProtocol.DeviceType.PHONE, "", true, PairingManager.MODE_ONE_TAP),
            nowMs = t0 + PairingManager.ONE_TAP_WINDOW_MS + 1_000L,
            clientIp = "192.168.1.55"
        )
        assertTrue(afterWindow.ok)

        // 4. registerReciprocalTrustedDevice allows inbound auth-device immediately
        val recSecret2 = PairingManager.generateDeviceSecret()
        mgr.registerReciprocalTrustedDevice(
            deviceId = "pc-recip-1",
            deviceName = "Work PC",
            deviceType = CastProtocol.DeviceType.PC,
            lastIp = "192.168.1.80",
            deviceSecretHash = PairingManager.sha256Hex(recSecret2),
            allowControl = true,
            nowMs = t0 + 70_000L
        )
        val authBack = mgr.authenticateWithDeviceSecret(
            deviceId = "pc-recip-1",
            deviceSecret = recSecret2,
            clientName = "Work PC",
            clientType = CastProtocol.DeviceType.PC,
            clientIp = "192.168.1.80",
            nowMs = t0 + 71_000L
        )
        assertTrue(authBack.ok)
        assertNotNull(authBack.sessionToken)
        assertTrue(authBack.permissions.contains(CastProtocol.Capability.REMOTE_CONTROL))

        // 5. Toggling remote control OFF then back ON restores REMOTE_CONTROL on existing trusted sessions
        val guard = com.questcast.app.control.ControlSafetyGuard(mgr)
        guard.setControlEnabled(false)
        assertFalse(mgr.hasPermission(authBack.sessionToken, CastProtocol.Capability.REMOTE_CONTROL, clientIp = "192.168.1.80", nowMs = t0 + 72_000L))
        guard.setControlEnabled(true)
        assertTrue(mgr.hasPermission(authBack.sessionToken, CastProtocol.Capability.REMOTE_CONTROL, clientIp = "192.168.1.80", nowMs = t0 + 73_000L))
        val check = guard.authorize(authBack.sessionToken, nowMs = t0 + 73_000L, clientIp = "192.168.1.80")
        assertTrue("Expected control to work immediately after re-enabling toggle: ${check.reason}", check.allowed)
    }
}
