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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.OutputStream
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class CastHttpServerBackpressureTest {

    private lateinit var tempDir: File
    private lateinit var pairingManager: PairingManager
    private val servers = ArrayList<CastHttpServer>()

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("qc_bp_test").toFile()
        pairingManager = PairingManager()
    }

    @After
    fun tearDown() {
        for (s in servers) {
            try {
                s.stop()
            } catch (_: Exception) {
            }
        }
        servers.clear()
        tempDir.deleteRecursively()
    }

    private fun startServer(
        maxConcurrentClients: Int = CastHttpServer.DEFAULT_MAX_CONCURRENT_CLIENTS,
        maxClientsPerIp: Int = CastHttpServer.DEFAULT_MAX_CLIENTS_PER_IP,
        readTimeoutMs: Int = CastHttpServer.DEFAULT_WS_READ_TIMEOUT_MS,
        pingIntervalMs: Long = CastHttpServer.DEFAULT_WS_PING_INTERVAL_MS,
        writeDelayMsForTest: Long = 0L
    ): CastHttpServer {
        val fileStore = FileTransferStore(File(tempDir, "store_${servers.size}"))
        val peerRegistry = PeerRegistry("self-bp-test")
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
        val server = CastHttpServer(
            port = 0,
            pairingManager = pairingManager,
            peerRegistry = peerRegistry,
            controlDispatcher = controlDispatcher,
            handoffRouter = handoffRouter,
            webHtmlProvider = { "<html></html>" },
            infoProvider = { JSONObject().put("deviceId", "self-bp-test") },
            appsProvider = { listOf(AppEntry("com.demo", "Demo")) },
            fileTransferStore = fileStore,
            allowedHostsProvider = { setOf("127.0.0.1", "localhost", "::1") },
            maxConcurrentClients = maxConcurrentClients,
            maxClientsPerIp = maxClientsPerIp,
            readTimeoutMs = readTimeoutMs,
            pingIntervalMs = pingIntervalMs,
            writeDelayMsForTest = writeDelayMsForTest
        )
        server.start()
        servers.add(server)
        return server
    }

    private fun issueLoopbackToken(): String {
        val pin = pairingManager.getCurrentPin()
        val res = pairingManager.pairWithPin(
            PairRequest("bp-client", "BP Client", "WEB", pin),
            clientIp = "127.0.0.1"
        )
        assertTrue(res.ok)
        return res.sessionToken!!
    }

    private data class WsFrame(val opcode: Int, val payload: ByteArray)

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

    private fun openWs(
        port: Int,
        extraHeaders: Map<String, String> = emptyMap(),
        soTimeoutMs: Int = 5_000
    ): Pair<Socket, Pair<Int, BufferedInputStream>> {
        val sock = Socket("127.0.0.1", port)
        sock.soTimeout = soTimeoutMs
        val out = sock.getOutputStream()
        val key = Base64.getEncoder().encodeToString(ByteArray(16) { (it + 1).toByte() })
        val req = buildString {
            append("GET /ws HTTP/1.1\r\n")
            append("Host: 127.0.0.1:").append(port).append("\r\n")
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
        val statusLine = readLine(input) ?: error("Empty WS response")
        val code = statusLine.split(" ")[1].toInt()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
        }
        return sock to (code to input)
    }

    private fun writeWsFrame(
        out: OutputStream,
        opcode: Int,
        payload: ByteArray,
        masked: Boolean = true,
        fin: Boolean = true
    ) {
        val header = ByteArrayOutputStream()
        val b0 = (if (fin) 0x80 else 0x00) or (opcode and 0x0F)
        header.write(b0)
        val maskBit = if (masked) 0x80 else 0x00
        val len = payload.size
        when {
            len < 126 -> header.write(maskBit or len)
            len <= 0xFFFF -> {
                header.write(maskBit or 126)
                header.write((len ushr 8) and 0xFF)
                header.write(len and 0xFF)
            }
            else -> {
                val longLen = len.toLong()
                header.write(maskBit or 127)
                for (shift in 56 downTo 0 step 8) {
                    header.write(((longLen ushr shift) and 0xFF).toInt())
                }
            }
        }
        if (masked) {
            val mask = byteArrayOf(0x37, 0xFA.toByte(), 0x21, 0x3D)
            header.write(mask)
            out.write(header.toByteArray())
            val maskedPayload = ByteArray(len) { i -> (payload[i].toInt() xor mask[i % 4].toInt()).toByte() }
            out.write(maskedPayload)
        } else {
            out.write(header.toByteArray())
            out.write(payload)
        }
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
        repeat(8) {
            val frame = readServerWsFrame(din)
            if (frame.opcode == 0x8 && frame.payload.size >= 2) {
                return ((frame.payload[0].toInt() and 0xFF) shl 8) or (frame.payload[1].toInt() and 0xFF)
            }
        }
        error("Expected WebSocket Close frame")
    }

    @Test
    fun unmaskedClientFrameClosedWith1002() {
        val server = startServer()
        val (sock, res) = openWs(server.getBoundPort())
        sock.use {
            assertEquals(101, res.first)
            val hello = WsEnvelope(type = CastProtocol.MsgType.HELLO).toJsonString().toByteArray(StandardCharsets.UTF_8)
            // RFC 6455 violation: masked = false
            writeWsFrame(sock.getOutputStream(), 0x1, hello, masked = false)

            val din = DataInputStream(res.second)
            assertEquals(CastHttpServer.WS_CLOSE_PROTOCOL_ERROR, readCloseCode(din))
        }
    }

    @Test
    fun preAuthFrameExceeding64KiBClosedWith1009() {
        val server = startServer()
        val (sock, res) = openWs(server.getBoundPort())
        sock.use {
            assertEquals(101, res.first)
            // Single unauthenticated frame > 64 KiB
            val oversized = ByteArray(CastHttpServer.MAX_PREAUTH_OR_TEXT_WS_BYTES + 128) { 'A'.code.toByte() }
            writeWsFrame(sock.getOutputStream(), 0x1, oversized, masked = true)

            val din = DataInputStream(res.second)
            assertEquals(CastHttpServer.WS_CLOSE_MESSAGE_TOO_BIG, readCloseCode(din))
        }
    }

    @Test
    fun slowViewerVideoQueueOverflowEntersWaitForIdrPreservesConfigAndIdrAndRateLimitsKeyframe() {
        // 80ms simulated writer delay makes slow-viewer backpressure 100% deterministic over real loopback TCP
        val server = startServer(writeDelayMsForTest = 80L, pingIntervalMs = 0L)
        val keyframeCalls = AtomicInteger(0)
        server.onRequestKeyframe = { keyframeCalls.incrementAndGet() }

        val token = issueLoopbackToken()
        val (sock, res) = openWs(
            server.getBoundPort(),
            extraHeaders = mapOf(CastProtocol.HEADER_TOKEN to token),
            soTimeoutMs = 5_000
        )
        sock.use {
            assertEquals(101, res.first)
            val din = DataInputStream(res.second)

            // Subscribe as VIEWER
            val startViewer = WsEnvelope(
                type = CastProtocol.MsgType.STREAM_START,
                payload = StreamStartPayload(role = CastProtocol.StreamRole.VIEWER).toJson()
            )
            writeWsFrame(sock.getOutputStream(), 0x1, startViewer.toJsonString().toByteArray(StandardCharsets.UTF_8))
            val statusFrame = readServerWsFrame(din)
            assertEquals(0x1, statusFrame.opcode)

            // Reset keyframe counter after initial STREAM_START request
            keyframeCalls.set(0)

            fun videoFrame(flags: Int, tsUs: Long, tag: Byte): ByteArray {
                return MediaFrameCodec.encode(
                    frameType = CastProtocol.FRAME_TYPE_VIDEO,
                    codec = CastProtocol.CODEC_H264,
                    flags = flags,
                    rotationEnum = CastProtocol.ROTATION_0,
                    timestampUs = tsUs,
                    width = 1280,
                    height = 720,
                    payload = byteArrayOf(0x00, 0x00, 0x00, 0x01, tag)
                )
            }

            val broadcastStartMs = System.currentTimeMillis()
            // Frame 1: SPS/PPS config (ts=100) — must NEVER be dropped
            server.broadcastMediaFrame(videoFrame(CastProtocol.FLAG_CODEC_CONFIG, 100L, 0x67))
            // Burst of 10 P-frames (ts=201..210) while writer is busy -> overflows videoQueue (cap 4) -> enters Wait-for-IDR
            for (i in 1..10) {
                server.broadcastMediaFrame(videoFrame(0, 200L + i, 0x41))
            }
            // Subsequent config (ts=300) + IDR keyframe (ts=400) — MUST be preserved & exit Wait-for-IDR
            server.broadcastMediaFrame(videoFrame(CastProtocol.FLAG_CODEC_CONFIG, 300L, 0x68))
            server.broadcastMediaFrame(videoFrame(CastProtocol.FLAG_KEYFRAME, 400L, 0x65))
            // Post-IDR P-frame (ts=500) — delivered normally once Wait-for-IDR clears
            server.broadcastMediaFrame(videoFrame(0, 500L, 0x41))

            val broadcastElapsedMs = System.currentTimeMillis() - broadcastStartMs
            // Encoder thread must never block on slow socket writes
            assertTrue("broadcastMediaFrame must be non-blocking (took ${broadcastElapsedMs}ms)", broadcastElapsedMs < 200L)

            // Read all delivered binary frames until ts=500 arrives
            val receivedTimestamps = ArrayList<Long>()
            val receivedFlags = ArrayList<Int>()
            while (true) {
                val frame = readServerWsFrame(din)
                if (frame.opcode != 0x2) continue
                val decoded = MediaFrameCodec.decode(frame.payload)
                receivedTimestamps.add(decoded.header.timestampUs)
                receivedFlags.add(decoded.header.flags)
                if (decoded.header.timestampUs == 500L) break
            }

            // Config frames (100, 300), IDR (400), and post-IDR P-frame (500) MUST all arrive
            assertTrue("Initial config frame must be preserved", 100L in receivedTimestamps)
            assertTrue("Second config frame must be preserved", 300L in receivedTimestamps)
            assertTrue("IDR keyframe must be preserved", 400L in receivedTimestamps)
            assertTrue("Post-IDR P-frame must resume delivery", 500L in receivedTimestamps)

            // Overflow must have dropped most of the 10 burst P-frames (ts=201..210)
            val deliveredBurstPFrames = receivedTimestamps.count { it in 201L..210L }
            assertTrue(
                "Expected burst P-frames to be flushed/dropped during Wait-for-IDR, got $deliveredBurstPFrames",
                deliveredBurstPFrames < 5
            )

            // Keyframe request callback must have fired and been rate-limited to <= 1 within 1000ms
            assertEquals("Keyframe callback must be rate-limited to once per 1000ms", 1, keyframeCalls.get())
        }
    }

    @Test
    fun idleHeartbeatTimeoutDisconnectsSilentAuthenticatedClient() {
        val server = startServer(readTimeoutMs = 350, pingIntervalMs = 100L)
        val token = issueLoopbackToken()
        val (sock, res) = openWs(
            server.getBoundPort(),
            extraHeaders = mapOf(CastProtocol.HEADER_TOKEN to token),
            soTimeoutMs = 3_000
        )
        sock.use {
            assertEquals(101, res.first)
            val din = DataInputStream(res.second)

            // Stay completely silent (never reply Pong) — server should send Ping(s) then Close 1001 after ~350ms
            var sawPing = false
            var sawCloseOrEof: Boolean
            try {
                while (true) {
                    val frame = readServerWsFrame(din)
                    if (frame.opcode == 0x9) {
                        sawPing = true
                    } else if (frame.opcode == 0x8) {
                        sawCloseOrEof = true
                        break
                    }
                }
            } catch (_: EOFException) {
                sawCloseOrEof = true
            }

            assertTrue("Expected server heartbeat Ping before timeout", sawPing)
            assertTrue("Expected server to close silent client on heartbeat timeout", sawCloseOrEof)

            // Wait briefly for server cleanup and verify connectedClientCount drops to 0
            Thread.sleep(150L)
            assertEquals(0, server.connectedClientCount())
        }
    }

    @Test
    fun perIpConnectionCapReturns503ServiceUnavailable() {
        val server = startServer(maxConcurrentClients = 4, maxClientsPerIp = 2, pingIntervalMs = 0L)
        val token = issueLoopbackToken()

        val (s1, r1) = openWs(server.getBoundPort(), extraHeaders = mapOf(CastProtocol.HEADER_TOKEN to token))
        val (s2, r2) = openWs(server.getBoundPort(), extraHeaders = mapOf(CastProtocol.HEADER_TOKEN to token))
        try {
            assertEquals(101, r1.first)
            assertEquals(101, r2.first)

            // 3rd connection from same IP must receive 503 Service Unavailable
            Socket("127.0.0.1", server.getBoundPort()).use { s3 ->
                s3.soTimeout = 3_000
                s3.getOutputStream().write(
                    "GET /api/info HTTP/1.1\r\nHost: 127.0.0.1:${server.getBoundPort()}\r\nConnection: close\r\n\r\n"
                        .toByteArray(StandardCharsets.US_ASCII)
                )
                s3.getOutputStream().flush()
                val statusLine = readLine(BufferedInputStream(s3.getInputStream())) ?: error("Empty 503 response")
                assertTrue("Expected 503 Service Unavailable, got: $statusLine", statusLine.contains("503"))
            }
        } finally {
            s1.close()
            s2.close()
        }
    }
}
