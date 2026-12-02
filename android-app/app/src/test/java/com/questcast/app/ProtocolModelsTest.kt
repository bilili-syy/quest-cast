package com.questcast.app.protocol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolModelsTest {

    @Test
    fun discoveryPacketJsonRoundTrip() {
        val original = DiscoveryPacket(
            type = CastProtocol.DiscoveryType.ANNOUNCE,
            protocolVersion = 1,
            deviceId = "quest-3-a1b2c3d4",
            deviceName = "客厅的 Quest 3",
            deviceType = CastProtocol.DeviceType.QUEST,
            httpPort = 18765,
            capabilities = listOf(CastProtocol.Capability.CAST_SEND, CastProtocol.Capability.APP_HANDOFF),
            streaming = true,
            controlEnabled = true,
            timestampMs = 1732690000000L
        )
        val parsed = DiscoveryPacket.fromJsonString(original.toJsonString())
        assertEquals(original, parsed)
    }

    @Test
    fun wsEnvelopeAndPayloadsRoundTrip() {
        val control = ControlInputPayload(
            action = CastProtocol.ControlAction.SWIPE,
            nx = 0.52,
            ny = 0.38,
            nx2 = 0.52,
            ny2 = 0.12,
            durationMs = 220,
            button = CastProtocol.MouseButton.LEFT,
            deltaX = 0.0,
            deltaY = -120.0,
            keyCode = CastProtocol.KeyCode.BACK,
            text = "你好 Quest 3"
        )
        val env = WsEnvelope(
            type = CastProtocol.MsgType.CONTROL_INPUT,
            requestId = "req-001",
            token = "qc_tok_abc",
            payload = control.toJson()
        )
        val parsedEnv = WsEnvelope.fromJsonString(env.toJsonString())
        assertEquals(CastProtocol.MsgType.CONTROL_INPUT, parsedEnv.type)
        assertEquals("req-001", parsedEnv.requestId)
        assertEquals("qc_tok_abc", parsedEnv.token)

        val parsedControl = ControlInputPayload.fromJson(parsedEnv.payload)
        assertEquals(control, parsedControl)
    }

    @Test
    fun pairAndHandoffAndAppEntryRoundTrip() {
        val req = PairRequest("phone-9988", "小米 14", "PHONE", "482910", wantControl = true)
        assertEquals(req, PairRequest.fromJson(req.toJson()))

        val oneTapReq = PairRequest(
            clientId = "phone-9988",
            clientName = "小米 14",
            clientType = "PHONE",
            pin = "",
            wantControl = true,
            mode = PairingManager.MODE_ONE_TAP,
            clientPort = 18765,
            reciprocalDeviceSecret = "qc_sec_reciprocal_test"
        )
        assertEquals(oneTapReq, PairRequest.fromJson(oneTapReq.toJson()))

        val res = PairResponse(
            ok = true,
            sessionToken = "qc_tok_123",
            expiresAtMs = 1732776400000L,
            permissions = listOf("CAST_RECEIVE", "REMOTE_CONTROL"),
            retryAfterMs = 4000L
        )
        assertEquals(res, PairResponse.fromJson(res.toJson()))

        val launch = HandoffLaunchAppPayload("tv.danmaku.bili", "哔哩哔哩", true, "MIRROR")
        assertEquals(launch, HandoffLaunchAppPayload.fromJson(launch.toJson()))

        val openUrl = HandoffOpenUrlPayload("https://example.com/watch", "视频")
        assertEquals(openUrl, HandoffOpenUrlPayload.fromJson(openUrl.toJson()))

        val clip = HandoffClipboardPayload("同步文本", "Quest 3")
        assertEquals(clip, HandoffClipboardPayload.fromJson(clip.toJson()))

        val stream = StreamStartPayload("VIEWER", "H264", 1920, 1080, 60, 8000, true, "MIRROR")
        assertEquals(stream, StreamStartPayload.fromJson(stream.toJson()))

        val apps = listOf(AppEntry("com.foo", "Foo"), AppEntry("com.bar", "Bar"))
        val parsedApps = AppEntry.listFromJsonArray(AppEntry.listToJsonArray(apps))
        assertEquals(apps, parsedApps)

        val envNoToken = WsEnvelope.fromJson(JSONObject("""{"type":"HELLO","payload":{}}"""))
        assertTrue(envNoToken.token == null)
    }

    @Test
    fun milestone2ProtocolV11ModelsRoundTrip() {
        assertEquals("STREAM_METRICS", CastProtocol.MsgType.STREAM_METRICS)
        assertEquals("STREAM_ADJUST", CastProtocol.MsgType.STREAM_ADJUST)
        assertEquals("HANDOFF_FILE_RECEIVED", CastProtocol.MsgType.HANDOFF_FILE_RECEIVED)
        assertEquals("X-File-Name", CastProtocol.HEADER_FILE_NAME)
        assertEquals("X-Source-Device", CastProtocol.HEADER_SOURCE_DEVICE)

        val metrics = StreamMetricsPayload(fps = 60, rttMs = 18, droppedFrames = 2, queueDepth = 3)
        assertEquals(metrics, StreamMetricsPayload.fromJson(metrics.toJson()))

        val adjust = StreamAdjustPayload(targetBitrateKbps = 5200, reason = AdaptiveBitrateController.REASON_CONGESTION)
        assertEquals(adjust, StreamAdjustPayload.fromJson(adjust.toJson()))

        val file1 = FileTransferEntry(
            fileId = "f_1732700000_a1b2",
            fileName = "BeatSaber_Mod.apk",
            sizeBytes = 42_819_402L,
            sha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            isApk = true,
            sourceDevice = "我的电脑",
            receivedAtMs = 1_732_700_000_123L
        )
        val file2 = FileTransferEntry(
            fileId = "f_1732700005_c3d4",
            fileName = "guide.pdf",
            sizeBytes = 1024L,
            sha256 = "0123456789abcdef",
            isApk = false,
            sourceDevice = "手机",
            receivedAtMs = 1_732_700_005_000L
        )
        assertEquals(file1, FileTransferEntry.fromJson(file1.toJson()))
        val list = listOf(file1, file2)
        assertEquals(list, FileTransferEntry.listFromJsonArray(FileTransferEntry.listToJsonArray(list)))
    }
}
