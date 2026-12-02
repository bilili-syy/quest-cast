package com.questcast.app.handoff

import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.HandoffClipboardPayload
import com.questcast.app.protocol.HandoffLaunchAppPayload
import com.questcast.app.protocol.HandoffOpenUrlPayload
import com.questcast.app.protocol.PairRequest
import com.questcast.app.protocol.PairingManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffRouterTest {

    private class FakeHandoffExecutor : HandoffActionExecutor {
        var launchedPkg = ""
        var openedUrl = ""
        var clipboardText = ""

        override fun launchApp(payload: HandoffLaunchAppPayload): Boolean {
            launchedPkg = payload.packageName
            return payload.packageName != "missing.app"
        }

        override fun openUrl(payload: HandoffOpenUrlPayload): Boolean {
            openedUrl = payload.url
            return true
        }

        override fun writeClipboard(payload: HandoffClipboardPayload): Boolean {
            clipboardText = payload.text
            return true
        }

        override fun readClipboard(): String = clipboardText
    }

    @Test
    fun validatesTokensUrlsAndRoutesAllHandoffActions() {
        val now = 3_000_000L
        val pairing = PairingManager(initialNowMs = now)
        val pin = pairing.getCurrentPin(now)
        val token = pairing.pairWithPin(PairRequest("q1", "Quest 3", "QUEST", pin), now).sessionToken!!

        val fake = FakeHandoffExecutor()
        val router = HandoffRouter(pairing, fake)

        // Unauthorized rejected
        val unauth = router.route("bad-token", CastProtocol.MsgType.HANDOFF_OPEN_URL, HandoffOpenUrlPayload("https://example.com").toJson(), now)
        assertFalse(unauth.ok)

        // Unsafe URL scheme (javascript:, file:) rejected
        val jsUrl = router.route(token, CastProtocol.MsgType.HANDOFF_OPEN_URL, HandoffOpenUrlPayload("javascript:alert(1)").toJson(), now)
        assertFalse(jsUrl.ok)
        val fileUrl = router.route(token, CastProtocol.MsgType.HANDOFF_OPEN_URL, HandoffOpenUrlPayload("file:///etc/passwd").toJson(), now)
        assertFalse(fileUrl.ok)

        // Valid https URL succeeds
        val okUrl = router.route(token, CastProtocol.MsgType.HANDOFF_OPEN_URL, HandoffOpenUrlPayload("https://www.bilibili.com/video/BV1xx").toJson(), now)
        assertTrue(okUrl.ok)
        assertEquals("https://www.bilibili.com/video/BV1xx", fake.openedUrl)

        // Launch App
        val okApp = router.route(token, CastProtocol.MsgType.HANDOFF_LAUNCH_APP, HandoffLaunchAppPayload("tv.danmaku.bili", "Bilibili").toJson(), now)
        assertTrue(okApp.ok)
        assertEquals("tv.danmaku.bili", fake.launchedPkg)
        assertEquals(CastProtocol.DisplayMode.MIRROR, okApp.requestedDisplayMode)
        assertEquals(CastProtocol.DisplayMode.MIRROR, okApp.effectiveDisplayMode)

        // Virtual display request reports requestedDisplayMode and graceful fallback effectiveDisplayMode
        val virtualApp = router.route(
            token,
            CastProtocol.MsgType.HANDOFF_LAUNCH_APP,
            HandoffLaunchAppPayload("tv.danmaku.bili", "Bilibili", true, CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP).toJson(),
            now
        )
        assertTrue(virtualApp.ok)
        assertEquals(CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP, virtualApp.requestedDisplayMode)
        assertEquals(CastProtocol.DisplayMode.MIRROR, virtualApp.effectiveDisplayMode)
        val virtualJson = virtualApp.toJson()
        assertEquals(CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP, virtualJson.getString("requestedDisplayMode"))
        assertEquals(CastProtocol.DisplayMode.MIRROR, virtualJson.getString("effectiveDisplayMode"))

        // Missing App returns false cleanly
        val missingApp = router.route(token, CastProtocol.MsgType.HANDOFF_LAUNCH_APP, HandoffLaunchAppPayload("missing.app", "Missing").toJson(), now)
        assertFalse(missingApp.ok)

        // Clipboard
        val okClip = router.route(token, CastProtocol.MsgType.HANDOFF_CLIPBOARD, HandoffClipboardPayload("sync text", "Quest 3").toJson(), now)
        assertTrue(okClip.ok)
        assertEquals("sync text", fake.clipboardText)

        // Empty clipboard rejected
        val emptyClip = router.route(token, CastProtocol.MsgType.HANDOFF_CLIPBOARD, HandoffClipboardPayload("", "Quest 3").toJson(), now)
        assertFalse(emptyClip.ok)
    }
}
