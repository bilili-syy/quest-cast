package com.questcast.app.streaming

import android.util.Log
import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.ControlInputPayload
import com.questcast.app.protocol.HandoffClipboardPayload
import com.questcast.app.protocol.HandoffLaunchAppPayload
import com.questcast.app.protocol.HandoffOpenUrlPayload
import com.questcast.app.protocol.MediaFrame
import com.questcast.app.protocol.MediaFrameCodec
import com.questcast.app.protocol.StreamMetricsPayload
import com.questcast.app.protocol.StreamStartPayload
import com.questcast.app.protocol.WsEnvelope
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

interface CastWsClientListener {
    fun onConnected()
    fun onDisconnected(reason: String)
    fun onTextEnvelope(envelope: WsEnvelope)
    fun onMediaFrame(frame: MediaFrame)
}

class CastWsClient(
    private val listener: CastWsClientListener,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val pingIntervalMs: Long = DEFAULT_PING_INTERVAL_MS
) {
    private class ActiveConnection(
        val generationId: Long,
        val socket: Socket,
        val output: OutputStream
    ) {
        val writeLock = Any()
        val closed = AtomicBoolean(false)

        fun closeQuietly() {
            if (closed.compareAndSet(false, true)) {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private val generationCounter = AtomicLong(0L)
    private val currentAttemptGeneration = AtomicLong(0L)
    private val random = SecureRandom()

    @Volatile
    private var activeConnection: ActiveConnection? = null
    private var readerThread: Thread? = null
    private var pingThread: Thread? = null

    @Volatile
    var sessionToken: String? = null

    @Volatile
    var lastRttMs: Int = 0
        private set

    fun isConnected(): Boolean {
        val conn = activeConnection ?: return false
        return !conn.closed.get() && !conn.socket.isClosed
    }

    fun connect(host: String, port: Int = CastProtocol.DEFAULT_HTTP_PORT, path: String = "/ws") {
        disconnect()
        val genId = generationCounter.incrementAndGet()
        currentAttemptGeneration.set(genId)

        val t = Thread({
            var conn: ActiveConnection? = null
            try {
                val s = Socket()
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(host, port), 6_000)
                s.soTimeout = HANDSHAKE_TIMEOUT_MS
                val out = s.getOutputStream()
                val rawIn = BufferedInputStream(s.getInputStream())

                performClientHandshake(genId, host, port, path, rawIn, out)

                // If superseded by a newer connect()/disconnect() while handshaking, abort quietly
                if (currentAttemptGeneration.get() != genId) {
                    try {
                        s.close()
                    } catch (_: Exception) {
                    }
                    return@Thread
                }

                s.soTimeout = readTimeoutMs
                val established = ActiveConnection(genId, s, out)
                conn = established
                activeConnection = established
                startPingLoop(established)
                listener.onConnected()

                val closeReason = readLoop(established, DataInputStream(rawIn))
                if (activeConnection === established) {
                    activeConnection = null
                    established.closeQuietly()
                    listener.onDisconnected(closeReason)
                } else {
                    established.closeQuietly()
                }
            } catch (e: Exception) {
                Log.w(TAG, "WebSocket connection closed/failed (gen=$genId): ${e.message}")
                val established = conn
                if (established != null) {
                    established.closeQuietly()
                    if (activeConnection === established) {
                        activeConnection = null
                        listener.onDisconnected(e.message ?: "Disconnected")
                    }
                } else if (currentAttemptGeneration.get() == genId && activeConnection == null) {
                    listener.onDisconnected(e.message ?: "Connection failed")
                }
            }
        }, "QuestCast-WS-Client-$genId").apply {
            isDaemon = true
            start()
        }
        readerThread = t
    }

    fun disconnect() {
        currentAttemptGeneration.incrementAndGet()
        val conn = activeConnection
        activeConnection = null
        if (conn != null) {
            if (!conn.closed.get()) {
                try {
                    sendMaskedFrameOn(conn, 0x8, byteArrayOf(0x03, 0xE8.toByte()))
                } catch (_: Exception) {
                }
            }
            conn.closeQuietly()
        }
        try {
            pingThread?.interrupt()
        } catch (_: Exception) {
        }
        pingThread = null
        try {
            readerThread?.interrupt()
        } catch (_: Exception) {
        }
        readerThread = null
    }

    private fun startPingLoop(conn: ActiveConnection) {
        if (pingIntervalMs <= 0L) return
        val pt = Thread({
            while (activeConnection === conn && !conn.closed.get()) {
                try {
                    Thread.sleep(pingIntervalMs)
                } catch (_: InterruptedException) {
                    break
                }
                if (activeConnection !== conn || conn.closed.get()) break
                val tsBytes = encodeLongBe(System.currentTimeMillis())
                if (!sendMaskedFrameOn(conn, 0x9, tsBytes)) {
                    break
                }
            }
        }, "QuestCast-WS-Ping-${conn.generationId}").apply {
            isDaemon = true
            start()
        }
        pingThread = pt
    }

    fun sendEnvelope(envelope: WsEnvelope): Boolean {
        return sendText(envelope.toJsonString())
    }

    fun sendAuth(token: String): Boolean {
        sessionToken = token
        return sendEnvelope(
            WsEnvelope(
                type = CastProtocol.MsgType.AUTH,
                token = token,
                payload = JSONObject().put("token", token)
            )
        )
    }

    fun sendStreamStart(payload: StreamStartPayload = StreamStartPayload()): Boolean {
        return sendEnvelope(
            WsEnvelope(
                type = CastProtocol.MsgType.STREAM_START,
                token = sessionToken,
                payload = payload.toJson()
            )
        )
    }

    fun sendRequestKeyframe(): Boolean {
        return sendEnvelope(
            WsEnvelope(
                type = CastProtocol.MsgType.REQUEST_KEYFRAME,
                token = sessionToken
            )
        )
    }

    fun sendStreamMetrics(payload: StreamMetricsPayload): Boolean {
        return sendEnvelope(
            WsEnvelope(
                type = CastProtocol.MsgType.STREAM_METRICS,
                token = sessionToken,
                payload = payload.toJson()
            )
        )
    }

    fun sendControlInput(payload: ControlInputPayload): Boolean {
        return sendEnvelope(
            WsEnvelope(
                type = CastProtocol.MsgType.CONTROL_INPUT,
                token = sessionToken,
                payload = payload.toJson()
            )
        )
    }

    fun sendLaunchApp(payload: HandoffLaunchAppPayload): Boolean {
        return sendEnvelope(
            WsEnvelope(
                type = CastProtocol.MsgType.HANDOFF_LAUNCH_APP,
                token = sessionToken,
                payload = payload.toJson()
            )
        )
    }

    fun sendOpenUrl(payload: HandoffOpenUrlPayload): Boolean {
        return sendEnvelope(
            WsEnvelope(
                type = CastProtocol.MsgType.HANDOFF_OPEN_URL,
                token = sessionToken,
                payload = payload.toJson()
            )
        )
    }

    fun sendClipboard(payload: HandoffClipboardPayload): Boolean {
        return sendEnvelope(
            WsEnvelope(
                type = CastProtocol.MsgType.HANDOFF_CLIPBOARD,
                token = sessionToken,
                payload = payload.toJson()
            )
        )
    }

    fun sendText(text: String): Boolean {
        return sendMaskedFrame(0x1, text.toByteArray(StandardCharsets.UTF_8))
    }

    fun sendBinary(bytes: ByteArray): Boolean {
        return sendMaskedFrame(0x2, bytes)
    }

    fun sendBinaryFrame(bytes: ByteArray): Boolean {
        return sendBinary(bytes)
    }

    fun sendPing(): Boolean {
        val nowMs = System.currentTimeMillis()
        val okWs = sendMaskedFrame(0x9, encodeLongBe(nowMs))
        val okJson = sendEnvelope(
            WsEnvelope(
                type = CastProtocol.MsgType.PING,
                token = sessionToken,
                payload = JSONObject().put("ts", nowMs)
            )
        )
        return okWs || okJson
    }

    fun sendPong(requestId: String? = null, payload: JSONObject = JSONObject()): Boolean {
        return sendEnvelope(
            WsEnvelope(
                type = CastProtocol.MsgType.PONG,
                requestId = requestId,
                token = sessionToken,
                payload = payload
            )
        )
    }

    fun sendStreamStop(): Boolean {
        return sendEnvelope(
            WsEnvelope(
                type = CastProtocol.MsgType.STREAM_STOP,
                token = sessionToken
            )
        )
    }

    private fun performClientHandshake(
        genId: Long,
        host: String,
        port: Int,
        path: String,
        input: BufferedInputStream,
        out: OutputStream
    ) {
        val nonce = ByteArray(16).also { random.nextBytes(it) }
        val key = Base64.getEncoder().encodeToString(nonce)
        val expectedAccept = computeExpectedAcceptKey(key)

        val req = buildString {
            append("GET ").append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(host).append(':').append(port).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(key).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            sessionToken?.takeIf { it.isNotBlank() }?.let { tok ->
                append(CastProtocol.HEADER_TOKEN).append(": ").append(tok).append("\r\n")
            }
            append("\r\n")
        }
        out.write(req.toByteArray(StandardCharsets.US_ASCII))
        out.flush()

        val statusLine = readAsciiLine(input) ?: throw IOException("Empty handshake response")
        if (!statusLine.contains("101")) {
            if (statusLine.contains(" 401") && currentAttemptGeneration.get() == genId) {
                try {
                    listener.onTextEnvelope(
                        WsEnvelope(
                            type = CastProtocol.MsgType.AUTH_FAIL,
                            payload = JSONObject()
                                .put("ok", false)
                                .put("error", statusLine)
                                .put("httpStatus", 401)
                        )
                    )
                } catch (_: Exception) {
                }
            }
            throw IOException("WebSocket upgrade failed: $statusLine")
        }
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readAsciiLine(input) ?: break
            if (line.isEmpty()) break
            val colonIdx = line.indexOf(':')
            if (colonIdx > 0) {
                val hKey = line.substring(0, colonIdx).trim().lowercase(Locale.US)
                val hVal = line.substring(colonIdx + 1).trim()
                headers[hKey] = hVal
            }
        }
        val serverAccept = headers["sec-websocket-accept"]?.trim()
        if (serverAccept != expectedAccept) {
            throw IOException("RFC 6455 Sec-WebSocket-Accept mismatch")
        }
    }

    private fun readLoop(conn: ActiveConnection, input: DataInputStream): String {
        val fragBuffer = ByteArrayOutputStream()
        var fragOpcode = -1

        while (activeConnection === conn && !conn.closed.get()) {
            val b0 = try {
                input.readUnsignedByte()
            } catch (_: SocketTimeoutException) {
                return "Read heartbeat timeout"
            } catch (_: EOFException) {
                return "Server closed connection"
            }
            val b1 = input.readUnsignedByte()

            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var payloadLen = (b1 and 0x7F).toLong()

            if (payloadLen == 126L) {
                payloadLen = input.readUnsignedShort().toLong()
            } else if (payloadLen == 127L) {
                payloadLen = input.readLong()
            }

            if (payloadLen < 0 || payloadLen > MAX_WS_FRAME_BYTES) {
                throw IOException("Frame exceeds limit: $payloadLen")
            }

            val maskKey = if (masked) ByteArray(4).also { input.readFully(it) } else null
            val payload = ByteArray(payloadLen.toInt())
            if (payload.isNotEmpty()) {
                input.readFully(payload)
                if (maskKey != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
                    }
                }
            }

            when (opcode) {
                0x8 -> return "Server closed connection"
                0x9 -> sendMaskedFrameOn(conn, 0xA, payload) // Pong
                0xA -> {
                    if (payload.size == 8) {
                        val sentMs = decodeLongBe(payload)
                        val rtt = (System.currentTimeMillis() - sentMs).toInt()
                        if (rtt in 0..60_000) {
                            lastRttMs = rtt
                        }
                    }
                }
                0x1, 0x2 -> {
                    if (fin) {
                        if (activeConnection === conn) {
                            dispatchFrame(opcode, payload)
                        }
                    } else {
                        fragBuffer.reset()
                        fragBuffer.write(payload)
                        fragOpcode = opcode
                    }
                }
                0x0 -> {
                    if (fragOpcode != -1) {
                        if (fragBuffer.size() + payload.size > MAX_WS_FRAME_BYTES) {
                            throw IOException("Fragmented message exceeds limit")
                        }
                        fragBuffer.write(payload)
                        if (fin) {
                            val combined = fragBuffer.toByteArray()
                            val op = fragOpcode
                            fragBuffer.reset()
                            fragOpcode = -1
                            if (activeConnection === conn) {
                                dispatchFrame(op, combined)
                            }
                        }
                    }
                }
            }
        }
        return "Disconnected"
    }

    private fun dispatchFrame(opcode: Int, payload: ByteArray) {
        if (opcode == 0x1) {
            try {
                val envelope = WsEnvelope.fromJsonString(String(payload, StandardCharsets.UTF_8))
                if (envelope.type == CastProtocol.MsgType.PONG) {
                    val sentMs = envelope.payload.optLong("ts", 0L)
                    if (sentMs > 0L) {
                        val rtt = (System.currentTimeMillis() - sentMs).toInt()
                        if (rtt in 0..60_000) {
                            lastRttMs = rtt
                        }
                    }
                }
                listener.onTextEnvelope(envelope)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to parse WsEnvelope: ${e.message}")
            }
        } else if (opcode == 0x2) {
            try {
                val frame = MediaFrameCodec.decode(payload)
                listener.onMediaFrame(frame)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to decode QCF1 frame: ${e.message}")
            }
        }
    }

    private fun sendMaskedFrame(opcode: Int, payload: ByteArray): Boolean {
        val conn = activeConnection ?: return false
        return sendMaskedFrameOn(conn, opcode, payload)
    }

    private fun sendMaskedFrameOn(conn: ActiveConnection, opcode: Int, payload: ByteArray): Boolean {
        if (conn.closed.get()) return false
        synchronized(conn.writeLock) {
            if (conn.closed.get()) return false
            return try {
                val mask = ByteArray(4).also { random.nextBytes(it) }
                val len = payload.size
                val header = ByteArrayOutputStream(14)
                header.write(0x80 or (opcode and 0x0F))
                when {
                    len < 126 -> header.write(0x80 or len)
                    len <= 0xFFFF -> {
                        header.write(0x80 or 126)
                        header.write((len ushr 8) and 0xFF)
                        header.write(len and 0xFF)
                    }
                    else -> {
                        val longLen = len.toLong()
                        header.write(0x80 or 127)
                        for (shift in 56 downTo 0 step 8) {
                            header.write(((longLen ushr shift) and 0xFF).toInt())
                        }
                    }
                }
                header.write(mask)
                val maskedPayload = ByteArray(len)
                for (i in 0 until len) {
                    maskedPayload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
                conn.output.write(header.toByteArray())
                if (maskedPayload.isNotEmpty()) {
                    conn.output.write(maskedPayload)
                }
                conn.output.flush()
                true
            } catch (_: IOException) {
                false
            }
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream(128)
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

    companion object {
        private const val TAG = "CastWsClient"
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val HANDSHAKE_TIMEOUT_MS = 6_000
        const val DEFAULT_READ_TIMEOUT_MS = 30_000
        const val DEFAULT_PING_INTERVAL_MS = 10_000L
        private const val MAX_WS_FRAME_BYTES = 16 * 1024 * 1024

        fun computeExpectedAcceptKey(secWebSocketKey: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1")
                .digest((secWebSocketKey + WS_GUID).toByteArray(StandardCharsets.US_ASCII))
            return Base64.getEncoder().encodeToString(sha1)
        }

        private fun encodeLongBe(value: Long): ByteArray = byteArrayOf(
            ((value ushr 56) and 0xFF).toByte(),
            ((value ushr 48) and 0xFF).toByte(),
            ((value ushr 40) and 0xFF).toByte(),
            ((value ushr 32) and 0xFF).toByte(),
            ((value ushr 24) and 0xFF).toByte(),
            ((value ushr 16) and 0xFF).toByte(),
            ((value ushr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte()
        )

        private fun decodeLongBe(bytes: ByteArray): Long {
            var v = 0L
            for (i in 0 until 8) {
                v = (v shl 8) or (bytes[i].toLong() and 0xFFL)
            }
            return v
        }
    }
}
