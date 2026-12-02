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
import com.questcast.app.protocol.MediaFrameCodec
import com.questcast.app.protocol.PairRequest
import com.questcast.app.protocol.PairingManager
import com.questcast.app.protocol.StreamStartPayload
import com.questcast.app.protocol.WsEnvelope
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64

class CastHttpServerSecurityTest {

    private lateinit var tempDir: File
    private lateinit var fileStore: FileTransferStore
    private lateinit var pairingManager: PairingManager
    private lateinit var server: CastHttpServer
    private var port: Int = 0
    @Volatile
    private var localCaptureActive = false

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("qc_sec_test").toFile()
        fileStore = FileTransferStore(tempDir)
        pairingManager = PairingManager()
        val peerRegistry = PeerRegistry("self-test-id")
        val safetyGuard = ControlSafetyGuard(pairingManager)
        val controlDispatcher = RemoteControlDispatcher(
            safetyGuard = safetyGuard,
            executorProvider = {
                object : GestureExecutor {
                    override fun isReady(): Boolean = true
                    override fun performTap(x: Float, y: Float, durationMs: Long): Boolean = true
                    override fun performLongPress(x: Float, y: Float, durationMs: Long): Boolean = true
                    override fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean = true
                    override fun performKeyEvent(keyCode: String): Boolean = true
                    override fun performTextInput(text: String): Boolean = true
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
            webHtmlProvider = { "<html><body>QuestCast</body></html>" },
            infoProvider = {
                JSONObject()
                    .put("deviceId", "self-test-id")
                    .put("streaming", localCaptureActive)
                    .put("controlEnabled", safetyGuard.isControlEnabled())
                    .put("accessibilityActive", false)
            },
            appsProvider = { listOf(AppEntry("com.example.demo", "Demo")) },
            fileTransferStore = fileStore,
            allowedHostsProvider = { setOf("127.0.0.1", "localhost", "::1") },
            isLocalCaptureActiveProvider = { localCaptureActive },
            aboutProvider = {
                JSONObject()
                    .put("ok", true)
                    .put("versionName", "1.0.0")
                    .put("versionCode", 100)
                    .put("license", "MIT")
                    .put("feedback", "")
            },
            logsExportProvider = { "=== Diagnostics ===\n[Auth] token=qc_tok_***REDACTED***\n" }
        )
        server.start()
        port = server.getBoundPort()
        assertTrue("Server must bind to ephemeral port", port > 0)
    }

    @After
    fun tearDown() {
        server.stop()
        tempDir.deleteRecursively()
    }

    private data class RawHttpResponse(
        val statusCode: Int,
        val headers: Map<String, String>,
        val body: ByteArray
    ) {
        val bodyText: String get() = String(body, StandardCharsets.UTF_8)
    }

    private fun sendRawHttp(
        method: String,
        path: String,
        hostHeader: String = "127.0.0.1:$port",
        extraHeaders: Map<String, String> = emptyMap(),
        body: String = ""
    ): RawHttpResponse {
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 5_000
            val out = sock.getOutputStream()
            val req = buildString {
                append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                if (hostHeader.isNotEmpty()) {
                    append("Host: ").append(hostHeader).append("\r\n")
                }
                for ((k, v) in extraHeaders) {
                    append(k).append(": ").append(v).append("\r\n")
                }
                if (bodyBytes.isNotEmpty()) {
                    append("Content-Length: ").append(bodyBytes.size).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            out.write(req.toByteArray(StandardCharsets.US_ASCII))
            if (bodyBytes.isNotEmpty()) out.write(bodyBytes)
            out.flush()

            val input = BufferedInputStream(sock.getInputStream())
            val statusLine = readLine(input) ?: error("Empty HTTP response")
            val code = statusLine.split(" ")[1].toInt()
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }
            val respBody = input.readBytes()
            return RawHttpResponse(code, headers, respBody)
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("US-ASCII")
            if (b == '\n'.code) {
                val raw = baos.toByteArray()
                val len = if (prev == '\r'.code && raw.isNotEmpty()) raw.size - 1 else raw.size
                return String(raw, 0, len, StandardCharsets.US_ASCII)
            }
            baos.write(b)
            prev = b
        }
    }

    private data class WsFrame(val opcode: Int, val payload: ByteArray)

    private fun openWsSocket(
        extraHeaders: Map<String, String> = emptyMap(),
        hostHeader: String = "127.0.0.1:$port"
    ): Pair<Socket, Pair<Int, BufferedInputStream>> {
        val sock = Socket("127.0.0.1", port)
        sock.soTimeout = 5_000
        val out = sock.getOutputStream()
        val key = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
        val req = buildString {
            append("GET /ws HTTP/1.1\r\n")
            append("Host: ").append(hostHeader).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(key).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            for ((k, v) in extraHeaders) {
                append(k).append(": ").append(v).append("\r\n")
            }
            append("\r\n")
        }
        out.write(req.toByteArray(StandardCharsets.US_ASCII))
        out.flush()

        val input = BufferedInputStream(sock.getInputStream())
        val statusLine = readLine(input) ?: error("Empty WS upgrade response")
        val code = statusLine.split(" ")[1].toInt()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
        }
        return sock to (code to input)
    }

    private fun writeMaskedWsFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        val mask = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        val header = ByteArrayOutputStream()
        header.write(0x80 or (opcode and 0x0F))
        val len = payload.size
        when {
            len < 126 -> header.write(0x80 or len)
            len <= 0xFFFF -> {
                header.write(0x80 or 126)
                header.write((len ushr 8) and 0xFF)
                header.write(len and 0xFF)
            }
            else -> error("Large test frame not needed")
        }
        header.write(mask)
        val masked = ByteArray(len) { i -> (payload[i].toInt() xor mask[i % 4].toInt()).toByte() }
        out.write(header.toByteArray())
        out.write(masked)
        out.flush()
    }

    private fun readServerWsFrame(din: DataInputStream): WsFrame {
        val b0 = din.readUnsignedByte()
        val b1 = din.readUnsignedByte()
        val opcode = b0 and 0x0F
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) len = din.readUnsignedShort().toLong()
        else if (len == 127L) len = din.readLong()
        val payload = ByteArray(len.toInt())
        if (payload.isNotEmpty()) din.readFully(payload)
        return WsFrame(opcode, payload)
    }

    private fun readCloseCode(din: DataInputStream): Int {
        repeat(5) {
            val frame = readServerWsFrame(din)
            if (frame.opcode == 0x8 && frame.payload.size >= 2) {
                return ((frame.payload[0].toInt() and 0xFF) shl 8) or (frame.payload[1].toInt() and 0xFF)
            }
        }
        error("Expected WebSocket Close frame")
    }

    private fun issueLoopbackToken(): String {
        val pin = pairingManager.getCurrentPin()
        val res = pairingManager.pairWithPin(
            PairRequest("test-client", "Test Client", "WEB", pin),
            clientIp = "127.0.0.1"
        )
        assertTrue(res.ok)
        return res.sessionToken!!
    }

    @Test
    fun dnsRebindingForeignHostReturns421() {
        val res = sendRawHttp("GET", "/api/info", hostHeader = "evil.com:$port")
        assertEquals(421, res.statusCode)
    }

    @Test
    fun noWildcardCorsAndForeignOriginRejectedOnHttpAndWs() {
        // Without Origin header: 200 OK and NO Access-Control-Allow-Origin header at all
        val cleanRes = sendRawHttp("GET", "/api/info")
        assertEquals(200, cleanRes.statusCode)
        assertNull(cleanRes.headers["access-control-allow-origin"])

        // Same-origin local Origin: 200 OK with exact origin echoed (never "*")
        val sameOrigin = "http://127.0.0.1:$port"
        val localOriginRes = sendRawHttp("GET", "/api/info", extraHeaders = mapOf("Origin" to sameOrigin))
        assertEquals(200, localOriginRes.statusCode)
        assertEquals(sameOrigin, localOriginRes.headers["access-control-allow-origin"])
        assertFalse(localOriginRes.headers["access-control-allow-origin"] == "*")

        // Foreign Origin on /api/info -> 403 Forbidden
        val evilHttpRes = sendRawHttp("GET", "/api/info", extraHeaders = mapOf("Origin" to "https://evil.com"))
        assertEquals(403, evilHttpRes.statusCode)
        assertNull(evilHttpRes.headers["access-control-allow-origin"])

        // Foreign Origin on /ws -> 403 Forbidden
        val (sock, result) = openWsSocket(extraHeaders = mapOf("Origin" to "https://evil.com"))
        sock.use {
            assertEquals(403, result.first)
        }
    }

    @Test
    fun unauthenticatedWsSendingStreamStartClosedWith1008() {
        val (sock, result) = openWsSocket()
        sock.use {
            assertEquals(101, result.first)
            val env = WsEnvelope(
                type = CastProtocol.MsgType.STREAM_START,
                payload = StreamStartPayload(role = CastProtocol.StreamRole.VIEWER).toJson()
            )
            writeMaskedWsFrame(sock.getOutputStream(), 0x1, env.toJsonString().toByteArray(StandardCharsets.UTF_8))

            val din = DataInputStream(result.second)
            val closeCode = readCloseCode(din)
            assertEquals(1008, closeCode)
        }
    }

    @Test
    fun unauthenticatedWsSendingBinaryFrameClosedWith1008() {
        val (sock, result) = openWsSocket()
        sock.use {
            assertEquals(101, result.first)
            val fakeQcf = MediaFrameCodec.encode(
                frameType = CastProtocol.FRAME_TYPE_VIDEO,
                codec = CastProtocol.CODEC_JPEG,
                flags = CastProtocol.FLAG_KEYFRAME,
                rotationEnum = CastProtocol.ROTATION_0,
                timestampUs = 1000L,
                width = 320,
                height = 180,
                payload = byteArrayOf(1, 2, 3, 4)
            )
            writeMaskedWsFrame(sock.getOutputStream(), 0x2, fakeQcf)

            val din = DataInputStream(result.second)
            val closeCode = readCloseCode(din)
            assertEquals(1008, closeCode)
        }
    }

    @Test
    fun authenticatedWsSucceedsAndProtectsPublisherSlot() {
        val token1 = issueLoopbackToken()
        val token2 = issueLoopbackToken()

        val (sock1, res1) = openWsSocket()
        sock1.use {
            assertEquals(101, res1.first)
            val din1 = DataInputStream(res1.second)

            // Authenticate via AUTH message
            val authEnv = WsEnvelope(
                type = CastProtocol.MsgType.AUTH,
                token = token1,
                payload = JSONObject().put("token", token1)
            )
            writeMaskedWsFrame(sock1.getOutputStream(), 0x1, authEnv.toJsonString().toByteArray(StandardCharsets.UTF_8))
            val authResp = WsEnvelope.fromJsonString(String(readServerWsFrame(din1).payload, StandardCharsets.UTF_8))
            assertEquals(CastProtocol.MsgType.AUTH_OK, authResp.type)

            // Claim PUBLISHER role
            val startPub = WsEnvelope(
                type = CastProtocol.MsgType.STREAM_START,
                payload = StreamStartPayload(role = CastProtocol.StreamRole.PUBLISHER).toJson()
            )
            writeMaskedWsFrame(sock1.getOutputStream(), 0x1, startPub.toJsonString().toByteArray(StandardCharsets.UTF_8))
            val statusResp = WsEnvelope.fromJsonString(String(readServerWsFrame(din1).payload, StandardCharsets.UTF_8))
            assertEquals(CastProtocol.MsgType.STATUS_UPDATE, statusResp.type)

            // Second authenticated client (via X-Cast-Token upgrade header) tries to hijack PUBLISHER -> rejected with ERROR
            val (sock2, res2) = openWsSocket(extraHeaders = mapOf(CastProtocol.HEADER_TOKEN to token2))
            sock2.use {
                assertEquals(101, res2.first)
                val din2 = DataInputStream(res2.second)
                writeMaskedWsFrame(sock2.getOutputStream(), 0x1, startPub.toJsonString().toByteArray(StandardCharsets.UTF_8))
                val hijackResp = WsEnvelope.fromJsonString(String(readServerWsFrame(din2).payload, StandardCharsets.UTF_8))
                assertEquals(CastProtocol.MsgType.ERROR, hijackResp.type)
                assertTrue(hijackResp.payload.optString("message").contains("already active"))
            }
        }
    }

    @Test
    fun fileDownloadRejectsQueryTokenAndAcceptsHeaderToken() {
        val token = issueLoopbackToken()
        val content = "Hello QuestCast Secure Download!".toByteArray(StandardCharsets.UTF_8)
        val entry = fileStore.saveUpload(
            rawFileName = "hello.txt",
            sourceDevice = "Test",
            inputStream = ByteArrayInputStream(content),
            contentLength = content.size.toLong()
        )

        // Query param ?token= MUST be rejected with 401
        val queryRes = sendRawHttp("GET", "/api/files/download?id=${entry.fileId}&token=$token")
        assertEquals(401, queryRes.statusCode)

        // X-Cast-Token header MUST succeed with 200 and full body
        val headerRes = sendRawHttp(
            "GET",
            "/api/files/download?id=${entry.fileId}",
            extraHeaders = mapOf(CastProtocol.HEADER_TOKEN to token)
        )
        assertEquals(200, headerRes.statusCode)
        assertEquals("Hello QuestCast Secure Download!", headerRes.bodyText)
        assertNull(headerRes.headers["access-control-allow-origin"])
    }

    @Test
    fun pairRequestReturns429AfterFiveFailures() {
        val pin = pairingManager.getCurrentPin()
        val wrongPin = if (pin == "000000") "111111" else "000000"
        val reqBody = PairRequest("brute", "Brute", "WEB", wrongPin).toJson().toString()

        for (i in 1..4) {
            val res = sendRawHttp("POST", "/api/pair/request", body = reqBody)
            assertEquals(401, res.statusCode)
        }
        val fifth = sendRawHttp("POST", "/api/pair/request", body = reqBody)
        assertEquals(429, fifth.statusCode)
        assertNotNull(fifth.headers["retry-after"])
        val json = JSONObject(fifth.bodyText)
        assertFalse(json.optBoolean("ok"))
        assertTrue(json.optLong("retryAfterMs") > 0L)
    }

    @Test
    fun privateAndLoopbackIpGuardRejectsPublicAddresses() {
        assertTrue(CastHttpServer.isPrivateOrLoopbackAddress(InetAddress.getByName("127.0.0.1")))
        assertTrue(CastHttpServer.isPrivateOrLoopbackAddress(InetAddress.getByName("10.0.0.5")))
        assertTrue(CastHttpServer.isPrivateOrLoopbackAddress(InetAddress.getByName("172.16.1.2")))
        assertTrue(CastHttpServer.isPrivateOrLoopbackAddress(InetAddress.getByName("192.168.1.10")))
        assertTrue(CastHttpServer.isPrivateOrLoopbackAddress(InetAddress.getByName("169.254.1.1")))
        assertTrue(CastHttpServer.isPrivateOrLoopbackAddress(InetAddress.getByName("::1")))
        assertTrue(CastHttpServer.isPrivateOrLoopbackAddress(InetAddress.getByName("fc00::1")))
        assertTrue(CastHttpServer.isPrivateOrLoopbackAddress(InetAddress.getByName("fd12:3456:789a::1")))

        assertFalse(CastHttpServer.isPrivateOrLoopbackAddress(InetAddress.getByName("8.8.8.8")))
        assertFalse(CastHttpServer.isPrivateOrLoopbackAddress(InetAddress.getByName("1.1.1.1")))
        assertFalse(CastHttpServer.isPrivateOrLoopbackAddress(InetAddress.getByName("172.32.0.1")))
        assertFalse(CastHttpServer.isPrivateOrLoopbackAddress(InetAddress.getByName("2001:4860:4860::8888")))
    }

    @Test
    fun aboutEndpointPublicAndLogsExportRequiresAuthToken() {
        val aboutRes = sendRawHttp("GET", "/api/about")
        assertEquals(200, aboutRes.statusCode)
        val aboutJson = JSONObject(aboutRes.bodyText)
        assertTrue(aboutJson.optBoolean("ok"))
        assertEquals("1.0.0", aboutJson.optString("versionName"))
        assertEquals(100, aboutJson.optInt("versionCode"))
        assertEquals("MIT", aboutJson.optString("license"))
        assertFalse(CastHttpServer.defaultAboutJson().optString("feedback").contains("questlinkcast"))
        assertEquals("MIT", CastHttpServer.defaultAboutJson().optString("license"))

        // Unauthenticated log export MUST return 401
        val unauthLogs = sendRawHttp("GET", "/api/logs/export")
        assertEquals(401, unauthLogs.statusCode)

        // Authenticated log export with X-Cast-Token MUST return 200 text/plain
        val token = issueLoopbackToken()
        val authLogs = sendRawHttp(
            "GET",
            "/api/logs/export",
            extraHeaders = mapOf(CastProtocol.HEADER_TOKEN to token)
        )
        assertEquals(200, authLogs.statusCode)
        assertTrue(authLogs.bodyText.contains("Diagnostics"))
        assertTrue(authLogs.headers["content-disposition"]?.contains("questcast-android-logs.txt") == true)
    }

    @Test
    fun authDeviceEndpointRenewsSessionAndRejectsUntrustedAndInfoReportsAccessibility() {
        // /api/info includes controlEnabled and accessibilityActive
        val infoRes = sendRawHttp("GET", "/api/info")
        assertEquals(200, infoRes.statusCode)
        val infoJson = JSONObject(infoRes.bodyText)
        assertTrue(infoJson.has("controlEnabled"))
        assertTrue(infoJson.has("accessibilityActive"))

        // Pair via PIN to obtain deviceSecret
        val pin = pairingManager.getCurrentPin()
        val pairReq = PairRequest("trusted-pc", "Desktop PC", "PC", pin, wantControl = true).toJson().toString()
        val pairHttp = sendRawHttp("POST", "/api/pair/request", body = pairReq)
        assertEquals(200, pairHttp.statusCode)
        val pairJson = JSONObject(pairHttp.bodyText)
        val secret = pairJson.optString("deviceSecret")
        assertTrue(secret.startsWith("qc_sec_"))

        // Revoke active session token, then authenticate via POST /api/pair/auth-device
        pairingManager.revokeAll()
        val authBody = JSONObject()
            .put("deviceId", "trusted-pc")
            .put("deviceSecret", secret)
            .put("clientName", "Desktop PC")
            .put("clientType", "PC")
            .toString()
        val authHttp = sendRawHttp("POST", "/api/pair/auth-device", body = authBody)
        assertEquals(200, authHttp.statusCode)
        val authJson = JSONObject(authHttp.bodyText)
        assertTrue(authJson.optBoolean("ok"))
        assertTrue(authJson.optString("sessionToken").startsWith("qc_tok_"))

        // Untrust device -> POST /api/pair/auth-device returns 401 DEVICE_UNTRUSTED
        assertTrue(pairingManager.untrustDevice("trusted-pc"))
        val rejectedHttp = sendRawHttp("POST", "/api/pair/auth-device", body = authBody)
        assertEquals(401, rejectedHttp.statusCode)
        val rejectedJson = JSONObject(rejectedHttp.bodyText)
        assertFalse(rejectedJson.optBoolean("ok"))
        assertEquals(PairingManager.CODE_DEVICE_UNTRUSTED, rejectedJson.optString("code"))
    }
}
