package com.questcast.app.streaming

import com.questcast.app.control.ControlSafetyGuard
import com.questcast.app.control.DisplayGeometry
import com.questcast.app.control.GestureExecutor
import com.questcast.app.control.RemoteControlDispatcher
import com.questcast.app.discovery.PeerRegistry
import com.questcast.app.handoff.FileTransferStore
import com.questcast.app.handoff.HandoffActionExecutor
import com.questcast.app.handoff.HandoffRouter
import com.questcast.app.protocol.AppEntry
import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.HandoffClipboardPayload
import com.questcast.app.protocol.HandoffLaunchAppPayload
import com.questcast.app.protocol.HandoffOpenUrlPayload
import com.questcast.app.protocol.PairRequest
import com.questcast.app.protocol.PairingManager
import com.questcast.app.protocol.StreamStartPayload
import com.questcast.app.protocol.WsEnvelope
import com.questcast.app.ui.RemoteViewerActivity
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class Phase1RelayAndControlRecoveryTest {

    private lateinit var tempDir: File
    private lateinit var fileStore: FileTransferStore
    private lateinit var pairingManager: PairingManager
    private lateinit var server: CastHttpServer
    private val fakeClockMs = AtomicLong(1_000_000L)
    private var port: Int = 0

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("qc_phase1_test").toFile()
        fileStore = FileTransferStore(tempDir)
        pairingManager = PairingManager()
        val peerRegistry = PeerRegistry("quest-self-id")
        val safetyGuard = ControlSafetyGuard(pairingManager)
        val controlDispatcher = RemoteControlDispatcher(
            safetyGuard = safetyGuard,
            executorProvider = {
                object : GestureExecutor {
                    override fun isReady(): Boolean = false
                    override fun performTap(x: Float, y: Float, durationMs: Long): Boolean = false
                    override fun performLongPress(x: Float, y: Float, durationMs: Long): Boolean = false
                    override fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean = false
                    override fun performKeyEvent(keyCode: String): Boolean = false
                    override fun performTextInput(text: String): Boolean = false
                }
            },
            geometryProvider = { DisplayGeometry(1280, 720, 0) }
        )
        val handoffRouter = HandoffRouter(
            pairingManager = pairingManager,
            executor = object : HandoffActionExecutor {
                override fun launchApp(payload: HandoffLaunchAppPayload): Boolean = true
                override fun openUrl(payload: HandoffOpenUrlPayload): Boolean = true
                override fun writeClipboard(payload: HandoffClipboardPayload): Boolean = true
                override fun readClipboard(): String = ""
            }
        )

        server = CastHttpServer(
            port = 0,
            pairingManager = pairingManager,
            peerRegistry = peerRegistry,
            controlDispatcher = controlDispatcher,
            handoffRouter = handoffRouter,
            webHtmlProvider = { "<html></html>" },
            infoProvider = {
                // Simulate Quest 3 local state: control OFF, accessibility OFF
                JSONObject()
                    .put("deviceId", "quest-self-id")
                    .put("deviceType", CastProtocol.DeviceType.QUEST)
                    .put("streaming", false)
                    .put("controlEnabled", false)
                    .put("accessibilityActive", false)
            },
            appsProvider = { listOf(AppEntry("com.quest.only", "QuestApp")) },
            fileTransferStore = fileStore,
            allowedHostsProvider = { setOf("127.0.0.1", "localhost", "::1") },
            isLocalCaptureActiveProvider = { false },
            accessibilityNotifyCooldownMs = 30_000L,
            nowProvider = { fakeClockMs.get() }
        )
        server.start()
        port = server.getBoundPort()
    }

    @After
    fun tearDown() {
        server.stop()
        tempDir.deleteRecursively()
    }

    @Test
    fun requestAccessibilityEndpointRequiresControlPermissionChecksNotifyStateAndRateLimits() {
        val requestedBy = AtomicReference<String?>()
        val invokeCount = AtomicInteger(0)
        var notificationsEnabled = false
        server.onAccessibilityEnableRequested = { name ->
            requestedBy.set(name)
            invokeCount.incrementAndGet()
            notificationsEnabled
        }

        // 1. Unauthenticated request must return 401
        val (unauthCode, _) = postRequestAccessibility(token = null, requesterName = "Quest 3")
        assertEquals(401, unauthCode)

        // 2. View-only paired client (wantControl = false) must return 403
        val viewOnlyToken = pairClient("viewer-only-1", "Guest Tablet", CastProtocol.DeviceType.PHONE, wantControl = false)
        val (forbiddenCode, _) = postRequestAccessibility(token = viewOnlyToken, requesterName = "Guest Tablet")
        assertEquals(403, forbiddenCode)
        assertEquals(0, invokeCount.get())

        // 3. Control-permitted client when notifications disabled -> 200 with notified=false
        val controlToken = pairClient("quest-peer-1", "Quest 3", CastProtocol.DeviceType.QUEST, wantControl = true)
        val (disabledCode, disabledJson) = postRequestAccessibility(token = controlToken, requesterName = "Meta Quest 3")
        assertEquals(200, disabledCode)
        assertTrue(disabledJson.optBoolean("ok"))
        assertFalse(disabledJson.optBoolean("notified", true))
        assertFalse(disabledJson.optBoolean("throttled", true))
        assertEquals(1, invokeCount.get())

        // 4. Notifications enabled -> 200 with notified=true
        notificationsEnabled = true
        val (okCode, okJson) = postRequestAccessibility(token = controlToken, requesterName = "Meta Quest 3")
        assertEquals(200, okCode)
        assertTrue(okJson.optBoolean("ok"))
        assertTrue(okJson.optBoolean("notified", false))
        assertFalse(okJson.optBoolean("throttled", true))
        assertEquals("Meta Quest 3", requestedBy.get())
        assertEquals(2, invokeCount.get())

        // 5. Repeat within 30 seconds -> throttled=true, callback NOT called again
        fakeClockMs.addAndGet(10_000L)
        val (throttledCode, throttledJson) = postRequestAccessibility(token = controlToken, requesterName = "Meta Quest 3")
        assertEquals(200, throttledCode)
        assertTrue(throttledJson.optBoolean("ok"))
        assertFalse(throttledJson.optBoolean("notified", true))
        assertTrue(throttledJson.optBoolean("throttled", false))
        assertEquals("已提醒过", throttledJson.optString("message"))
        assertEquals(2, invokeCount.get())

        // 6. After 30 seconds cooldown -> allowed again
        fakeClockMs.addAndGet(25_000L)
        val (afterCode, afterJson) = postRequestAccessibility(token = controlToken, requesterName = "Meta Quest 3")
        assertEquals(200, afterCode)
        assertTrue(afterJson.optBoolean("notified", false))
        assertFalse(afterJson.optBoolean("throttled", true))
        assertEquals(3, invokeCount.get())
    }

    private fun postRequestAccessibility(token: String?, requesterName: String): Pair<Int, JSONObject> {
        val conn = (URL("http://127.0.0.1:$port/api/control/request-accessibility").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            if (!token.isNullOrBlank()) {
                setRequestProperty(CastProtocol.HEADER_TOKEN, token)
            }
        }
        conn.outputStream.use { it.write("""{"requesterName":"$requesterName"}""".toByteArray(StandardCharsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val raw = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() } ?: "{}"
        conn.disconnect()
        return code to JSONObject(raw)
    }

    @Test
    fun incomingPublisherMetadataAndViewerStatusOverlayPublisherControlState() {
        val pubLatch = CountDownLatch(1)
        val capturedInfo = AtomicReference<IncomingPublisherInfo?>()
        server.onIncomingPublisherStarted = { info ->
            capturedInfo.set(info)
            pubLatch.countDown()
        }

        val phoneToken = pairClient("phone-xiaomi-14", "Xiaomi 14", CastProtocol.DeviceType.PHONE)
        val loopbackToken = pairingManager.issueLocalLoopbackToken()

        val pubWs = openWs()
        val viewerWs = openWs()
        try {
            // Publisher authenticates and starts stream with controlEnabled=true, accessibilityActive=true
            sendWsText(pubWs.second, WsEnvelope(type = CastProtocol.MsgType.AUTH, token = phoneToken).toJsonString())
            val pubAuth = WsEnvelope.fromJsonString(readWsText(pubWs.first))
            assertEquals(CastProtocol.MsgType.AUTH_OK, pubAuth.type)

            sendWsText(
                pubWs.second,
                WsEnvelope(
                    type = CastProtocol.MsgType.STREAM_START,
                    token = phoneToken,
                    payload = StreamStartPayload(
                        role = CastProtocol.StreamRole.PUBLISHER,
                        width = 1080,
                        height = 2400,
                        sourceDeviceName = "Xiaomi 14",
                        controlEnabled = true,
                        accessibilityActive = true
                    ).toJson()
                ).toJsonString()
            )
            // Read publisher's own STATUS_UPDATE response
            val pubStatus = WsEnvelope.fromJsonString(readWsText(pubWs.first))
            assertEquals(CastProtocol.MsgType.STATUS_UPDATE, pubStatus.type)

            assertTrue("IncomingPublisherInfo callback must fire", pubLatch.await(3, TimeUnit.SECONDS))
            val info = capturedInfo.get()
            assertNotNull(info)
            assertEquals("phone-xiaomi-14", info!!.clientId)
            assertEquals("Xiaomi 14", info.sourceDeviceName)
            assertEquals(CastProtocol.DeviceType.PHONE, info.clientType)
            assertTrue(info.controlEnabled)
            assertTrue(info.accessibilityActive)

            // Local viewer joins via 127.0.0.1 and must receive publisher's control/acc state (NOT Quest's false/false)
            sendWsText(viewerWs.second, WsEnvelope(type = CastProtocol.MsgType.AUTH, token = loopbackToken).toJsonString())
            val viewerAuth = WsEnvelope.fromJsonString(readWsText(viewerWs.first))
            assertEquals(CastProtocol.MsgType.AUTH_OK, viewerAuth.type)

            sendWsText(
                viewerWs.second,
                WsEnvelope(
                    type = CastProtocol.MsgType.STREAM_START,
                    token = loopbackToken,
                    payload = StreamStartPayload(role = CastProtocol.StreamRole.VIEWER, audio = true).toJson()
                ).toJsonString()
            )
            val viewerInitialStatus = WsEnvelope.fromJsonString(readWsText(viewerWs.first))
            assertEquals(CastProtocol.MsgType.STATUS_UPDATE, viewerInitialStatus.type)
            assertTrue("Viewer must see streaming=true from active publisher", viewerInitialStatus.payload.optBoolean("streaming"))
            assertTrue("Viewer must see publisher controlEnabled=true", viewerInitialStatus.payload.optBoolean("controlEnabled"))
            assertTrue("Viewer must see publisher accessibilityActive=true", viewerInitialStatus.payload.optBoolean("accessibilityActive"))
            assertEquals(CastProtocol.DeviceType.PHONE, viewerInitialStatus.payload.optString("deviceType"))

            // Publisher reports accessibility turned OFF -> forwarded immediately to viewer
            sendWsText(
                pubWs.second,
                WsEnvelope(
                    type = CastProtocol.MsgType.STATUS_UPDATE,
                    token = phoneToken,
                    payload = JSONObject()
                        .put("streaming", true)
                        .put("controlEnabled", true)
                        .put("accessibilityActive", false)
                ).toJsonString()
            )
            val forwardedLoss = WsEnvelope.fromJsonString(readWsText(viewerWs.first))
            assertEquals(CastProtocol.MsgType.STATUS_UPDATE, forwardedLoss.type)
            assertFalse("Viewer must receive accessibilityActive=false", forwardedLoss.payload.optBoolean("accessibilityActive", true))
        } finally {
            pubWs.third.close()
            viewerWs.third.close()
        }
    }

    @Test
    fun viewerControlInheritanceAndDeviceCategoryRules() {
        assertTrue(
            RemoteViewerActivity.shouldAutoEnableControl(
                pairingAllowsControl = true,
                hostControlEnabled = true,
                hostAccessibilityActive = true
            )
        )
        assertFalse(
            RemoteViewerActivity.shouldAutoEnableControl(
                pairingAllowsControl = false,
                hostControlEnabled = true,
                hostAccessibilityActive = true
            )
        )
        assertFalse(
            RemoteViewerActivity.shouldAutoEnableControl(
                pairingAllowsControl = true,
                hostControlEnabled = true,
                hostAccessibilityActive = false
            )
        )
        assertFalse(
            RemoteViewerActivity.shouldAutoEnableControl(
                pairingAllowsControl = true,
                hostControlEnabled = false,
                hostAccessibilityActive = true
            )
        )

        assertEquals(RemoteViewerActivity.DEVICE_CAT_PHONE, RemoteViewerActivity.normalizeDeviceCategory(CastProtocol.DeviceType.PHONE))
        assertEquals(RemoteViewerActivity.DEVICE_CAT_PC, RemoteViewerActivity.normalizeDeviceCategory(CastProtocol.DeviceType.PC))
        assertEquals(RemoteViewerActivity.DEVICE_CAT_PC, RemoteViewerActivity.normalizeDeviceCategory("DESKTOP"))
        assertEquals(RemoteViewerActivity.DEVICE_CAT_QUEST, RemoteViewerActivity.normalizeDeviceCategory(CastProtocol.DeviceType.QUEST))
        assertEquals(RemoteViewerActivity.DEVICE_CAT_TV, RemoteViewerActivity.normalizeDeviceCategory(CastProtocol.DeviceType.TV))
        assertEquals(RemoteViewerActivity.DEVICE_CAT_OTHER, RemoteViewerActivity.normalizeDeviceCategory(""))
    }

    @Test
    fun publisherInboundControlUsesInboundTrustedDeviceNotOutboundFlag() {
        val store = com.questcast.app.data.TrustedDevicesStore(com.questcast.app.data.InMemoryKeyValueStore())

        // Quest 3 is trusted to control Phone (inbound allowControl=true),
        // even though Quest 3 does NOT let Phone control Quest 3 (outbound allowControl=false).
        store.upsert(
            com.questcast.app.data.TrustedDevice(
                deviceId = "quest-6e36503f",
                originalName = "Quest 3",
                deviceType = CastProtocol.DeviceType.QUEST,
                lastIp = "192.168.100.222",
                allowControl = true
            )
        )
        assertTrue(
            ScreenCaptureService.resolvePublisherInboundAllowControl(
                trustedDevicesStore = store,
                peerDeviceId = "quest-6e36503f",
                peerIp = "192.168.100.222",
                fallbackOutboundAllowControl = false
            )
        )

        // View-only inbound pairing MUST still deny control even if outbound allowControl=true
        store.upsert(
            com.questcast.app.data.TrustedDevice(
                deviceId = "viewer-only",
                originalName = "Guest Quest",
                deviceType = CastProtocol.DeviceType.QUEST,
                lastIp = "192.168.100.225",
                allowControl = false
            )
        )
        assertFalse(
            ScreenCaptureService.resolvePublisherInboundAllowControl(
                trustedDevicesStore = store,
                peerDeviceId = "viewer-only",
                peerIp = "192.168.100.225",
                fallbackOutboundAllowControl = true
            )
        )

        // Legacy one-way outbound peer with no inbound record falls back to outbound flag
        assertTrue(
            ScreenCaptureService.resolvePublisherInboundAllowControl(
                trustedDevicesStore = store,
                peerDeviceId = "legacy-pc",
                peerIp = "192.168.100.218",
                fallbackOutboundAllowControl = true
            )
        )
    }

    @Test
    fun localLoopbackViewerRelaysControlInputToIncomingPublisherEvenWhenLocalControlIsDisabled() {
        val phoneToken = pairClient("phone-relay-ctrl", "Xiaomi 14", CastProtocol.DeviceType.PHONE)
        val loopbackToken = pairingManager.issueLocalLoopbackToken()

        val pubWs = openWs()
        val viewerWs = openWs()
        try {
            sendWsText(pubWs.second, WsEnvelope(type = CastProtocol.MsgType.AUTH, token = phoneToken).toJsonString())
            assertEquals(CastProtocol.MsgType.AUTH_OK, WsEnvelope.fromJsonString(readWsText(pubWs.first)).type)
            sendWsText(
                pubWs.second,
                WsEnvelope(
                    type = CastProtocol.MsgType.STREAM_START,
                    token = phoneToken,
                    payload = StreamStartPayload(
                        role = CastProtocol.StreamRole.PUBLISHER,
                        width = 1080,
                        height = 2400,
                        sourceDeviceName = "Xiaomi 14",
                        controlEnabled = true,
                        accessibilityActive = true
                    ).toJson()
                ).toJsonString()
            )
            assertEquals(CastProtocol.MsgType.STATUS_UPDATE, WsEnvelope.fromJsonString(readWsText(pubWs.first)).type)

            sendWsText(viewerWs.second, WsEnvelope(type = CastProtocol.MsgType.AUTH, token = loopbackToken).toJsonString())
            assertEquals(CastProtocol.MsgType.AUTH_OK, WsEnvelope.fromJsonString(readWsText(viewerWs.first)).type)
            sendWsText(
                viewerWs.second,
                WsEnvelope(
                    type = CastProtocol.MsgType.STREAM_START,
                    token = loopbackToken,
                    payload = StreamStartPayload(role = CastProtocol.StreamRole.VIEWER).toJson()
                ).toJsonString()
            )
            assertEquals(CastProtocol.MsgType.STATUS_UPDATE, WsEnvelope.fromJsonString(readWsText(viewerWs.first)).type)

            // Loopback viewer sends HOME key -> must be forwarded to active publisher (NOT rejected with PERMISSION_DENIED)
            sendWsText(
                viewerWs.second,
                WsEnvelope(
                    type = CastProtocol.MsgType.CONTROL_INPUT,
                    token = loopbackToken,
                    requestId = "req-home-1",
                    payload = JSONObject()
                        .put("action", CastProtocol.ControlAction.KEY_EVENT)
                        .put("keyCode", CastProtocol.KeyCode.HOME)
                ).toJsonString()
            )
            val relayed = WsEnvelope.fromJsonString(readWsText(pubWs.first))
            assertEquals(CastProtocol.MsgType.CONTROL_INPUT, relayed.type)
            assertEquals("req-home-1", relayed.requestId)
            assertEquals(CastProtocol.KeyCode.HOME, relayed.payload.optString("keyCode"))
        } finally {
            pubWs.third.close()
            viewerWs.third.close()
        }
    }

    private fun pairClient(
        clientId: String,
        clientName: String,
        clientType: String,
        wantControl: Boolean = true
    ): String {
        val pin = pairingManager.getCurrentPin()
        val reqBody = PairRequest(
            clientId = clientId,
            clientName = clientName,
            clientType = clientType,
            pin = pin,
            wantControl = wantControl
        ).toJson().toString()
        val conn = (URL("http://127.0.0.1:$port/api/pair/request").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(reqBody.toByteArray(StandardCharsets.UTF_8)) }
        assertEquals(200, conn.responseCode)
        val raw = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        conn.disconnect()
        val json = JSONObject(raw)
        assertTrue("Pairing must succeed", json.optBoolean("ok"))
        return json.getString("sessionToken")
    }

    private fun openWs(): Triple<DataInputStream, OutputStream, Socket> {
        val socket = Socket("127.0.0.1", port).apply { soTimeout = 4_000 }
        val out = socket.getOutputStream()
        val key = Base64.getEncoder().encodeToString("0123456789abcdef".toByteArray(StandardCharsets.US_ASCII))
        val handshake = buildString {
            append("GET /ws HTTP/1.1\r\n")
            append("Host: 127.0.0.1:$port\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: $key\r\n")
            append("Sec-WebSocket-Version: 13\r\n\r\n")
        }
        out.write(handshake.toByteArray(StandardCharsets.US_ASCII))
        out.flush()
        val bis = BufferedInputStream(socket.getInputStream())
        val statusLine = readLine(bis)
        assertTrue("Expected 101 Switching Protocols, got $statusLine", statusLine.contains("101"))
        while (readLine(bis).isNotEmpty()) {
            // drain headers
        }
        return Triple(DataInputStream(bis), out, socket)
    }

    private fun readLine(input: BufferedInputStream): String {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) break
            if (b == '\n'.code) {
                val arr = baos.toByteArray()
                val len = if (prev == '\r'.code && arr.isNotEmpty()) arr.size - 1 else arr.size
                return String(arr, 0, len, StandardCharsets.US_ASCII)
            }
            baos.write(b)
            prev = b
        }
        return baos.toString("US-ASCII")
    }

    private fun sendWsText(out: OutputStream, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        val mask = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        val header = ByteArrayOutputStream()
        header.write(0x81)
        when {
            bytes.size < 126 -> header.write(0x80 or bytes.size)
            bytes.size <= 65535 -> {
                header.write(0x80 or 126)
                header.write((bytes.size shr 8) and 0xFF)
                header.write(bytes.size and 0xFF)
            }
            else -> throw IllegalArgumentException("Payload too large")
        }
        header.write(mask)
        val masked = ByteArray(bytes.size) { i -> (bytes[i].toInt() xor mask[i % 4].toInt()).toByte() }
        header.write(masked)
        out.write(header.toByteArray())
        out.flush()
    }

    private fun readWsText(input: DataInputStream): String {
        while (true) {
            val b0 = input.readUnsignedByte()
            val b1 = input.readUnsignedByte()
            val opcode = b0 and 0x0F
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) len = input.readUnsignedShort().toLong()
            else if (len == 127L) len = input.readLong()
            val payload = ByteArray(len.toInt())
            if (payload.isNotEmpty()) input.readFully(payload)
            if (opcode == 0x1) {
                return String(payload, StandardCharsets.UTF_8)
            }
        }
    }
}
