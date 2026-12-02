package com.questcast.app.streaming

import android.util.Log
import com.questcast.app.BuildConfig
import com.questcast.app.control.RemoteControlDispatcher
import com.questcast.app.discovery.DeviceProfileDetector
import com.questcast.app.discovery.PeerRegistry
import com.questcast.app.handoff.FileTransferStore
import com.questcast.app.handoff.HandoffRouter
import com.questcast.app.protocol.AppEntry
import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.ControlInputPayload
import com.questcast.app.protocol.DeviceAuthRequest
import com.questcast.app.protocol.FileTransferEntry
import com.questcast.app.protocol.MediaFrameCodec
import com.questcast.app.protocol.MediaFrameHeader
import com.questcast.app.protocol.PairRequest
import com.questcast.app.protocol.PairingManager
import com.questcast.app.protocol.StreamAdjustPayload
import com.questcast.app.protocol.StreamMetricsPayload
import com.questcast.app.protocol.StreamStartPayload
import com.questcast.app.protocol.WsEnvelope
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

data class IncomingPublisherInfo(
    val clientId: String,
    val sourceDeviceName: String,
    val clientType: String,
    val clientIp: String,
    val width: Int,
    val height: Int,
    val controlEnabled: Boolean,
    val accessibilityActive: Boolean,
    val controlChannel: String = if (accessibilityActive) CastProtocol.ControlChannel.ACCESSIBILITY else CastProtocol.ControlChannel.NONE
)

class CastHttpServer(
    private val port: Int = CastProtocol.DEFAULT_HTTP_PORT,
    private val pairingManager: PairingManager,
    private val peerRegistry: PeerRegistry,
    private val controlDispatcher: RemoteControlDispatcher,
    private val handoffRouter: HandoffRouter,
    private val webHtmlProvider: () -> String,
    private val infoProvider: () -> JSONObject,
    private val appsProvider: () -> List<AppEntry>,
    private val heroImageProvider: () -> ByteArray? = { null },
    private val fileTransferStore: FileTransferStore? = null,
    private val allowedHostsProvider: () -> Set<String> = { DeviceProfileDetector.resolveAllLocalIpAddresses() },
    private val isLocalCaptureActiveProvider: () -> Boolean = { false },
    private val aboutProvider: () -> JSONObject = { defaultAboutJson() },
    private val logsExportProvider: () -> String = { "" },
    private val maxConcurrentClients: Int = DEFAULT_MAX_CONCURRENT_CLIENTS,
    private val maxClientsPerIp: Int = DEFAULT_MAX_CLIENTS_PER_IP,
    private val readTimeoutMs: Int = DEFAULT_WS_READ_TIMEOUT_MS,
    private val pingIntervalMs: Long = DEFAULT_WS_PING_INTERVAL_MS,
    internal val writeDelayMsForTest: Long = 0L,
    internal val accessibilityNotifyCooldownMs: Long = ACCESSIBILITY_NOTIFY_COOLDOWN_MS,
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) {
    @Volatile
    var onRequestKeyframe: (() -> Unit)? = null

    @Volatile
    var onIncomingMediaFrame: ((ByteArray) -> Unit)? = null

    @Volatile
    var onClientCountChanged: ((Int) -> Unit)? = null

    @Volatile
    var onStreamMetrics: ((StreamMetricsPayload) -> StreamAdjustPayload?)? = null

    @Volatile
    var onFileReceived: ((FileTransferEntry) -> Unit)? = null

    @Volatile
    var onLogEvent: ((tag: String, msg: String) -> Unit)? = null

    @Volatile
    var onIncomingPublisherStarted: ((IncomingPublisherInfo) -> Unit)? = null

    @Volatile
    var onAccessibilityEnableRequested: ((requesterName: String) -> Boolean)? = null

    private val running = AtomicBoolean(false)
    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null
    private var pingScheduler: ScheduledExecutorService? = null

    private val activeConnections = AtomicInteger(0)
    private val connectionsPerIp = ConcurrentHashMap<String, AtomicInteger>()
    private val accessibilityNotifyLastMs = ConcurrentHashMap<String, Long>()

    private val wsSessions = CopyOnWriteArrayList<WsClientSession>()
    private val sessionIdGen = AtomicLong(1L)
    private val publisherLock = Any()
    private val lastKeyframeRequestMs = AtomicLong(0L)

    @Volatile
    private var cachedCodecConfigFrame: ByteArray? = null

    @Volatile
    private var cachedKeyframeFrame: ByteArray? = null

    @Volatile
    private var cachedJpegFrame: ByteArray? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            val ss = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
            serverSocket = ss

            val effectiveMax = maxConcurrentClients.coerceAtLeast(1)
            val threadCounter = AtomicInteger(1)
            val tf = ThreadFactory { r ->
                Thread(r, "QuestCast-HTTP-Worker-${threadCounter.getAndIncrement()}").apply { isDaemon = true }
            }
            workerPool = ThreadPoolExecutor(
                minOf(4, effectiveMax),
                effectiveMax,
                30L,
                TimeUnit.SECONDS,
                SynchronousQueue(),
                tf,
                ThreadPoolExecutor.AbortPolicy()
            )

            if (pingIntervalMs > 0L) {
                pingScheduler = Executors.newSingleThreadScheduledExecutor { r ->
                    Thread(r, "QuestCast-WS-Ping").apply { isDaemon = true }
                }.apply {
                    scheduleAtFixedRate(
                        { sendHeartbeatPings() },
                        pingIntervalMs,
                        pingIntervalMs,
                        TimeUnit.MILLISECONDS
                    )
                }
            }

            acceptThread = Thread({ acceptLoop(ss) }, "QuestCast-HTTP-Accept").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "CastHttpServer listening on port ${ss.localPort}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start CastHttpServer on port $port", e)
            stop()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            pingScheduler?.shutdownNow()
        } catch (_: Exception) {
        }
        pingScheduler = null

        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null

        for (session in wsSessions) {
            session.closeQuietly()
        }
        wsSessions.clear()
        notifyClientCount()

        try {
            workerPool?.shutdownNow()
        } catch (_: Exception) {
        }
        workerPool = null
        acceptThread = null
        activeConnections.set(0)
        connectionsPerIp.clear()
    }

    fun isRunning(): Boolean = running.get()

    fun getBoundPort(): Int = serverSocket?.localPort ?: port

    fun connectedClientCount(): Int = wsSessions.count { !it.isClosed() && it.authenticatedToken != null }

    fun isClientDeviceConnected(deviceId: String): Boolean {
        val clean = deviceId.trim()
        if (clean.isEmpty()) return false
        return wsSessions.any { !it.isClosed() && it.authenticatedToken != null && it.clientId == clean }
    }

    fun closeSessionsForClientId(deviceId: String, reason: String = "Device untrusted") {
        val clean = deviceId.trim()
        if (clean.isEmpty()) return
        var closedAny = false
        val snapshot = wsSessions.toList()
        for (session in snapshot) {
            if (session.clientId == clean) {
                try {
                    session.sendClose(WS_CLOSE_POLICY_VIOLATION, reason)
                } catch (_: Exception) {
                    session.closeQuietly()
                }
                wsSessions.remove(session)
                closedAny = true
            }
        }
        if (closedAny) {
            notifyClientCount()
        }
    }

    fun closeAllSessions(reason: String = "Session revoked") {
        val snapshot = wsSessions.toList()
        for (session in snapshot) {
            try {
                session.sendClose(WS_CLOSE_POLICY_VIOLATION, reason)
            } catch (_: Exception) {
                session.closeQuietly()
            }
            wsSessions.remove(session)
        }
        notifyClientCount()
    }

    fun closeSessionsForTokens(tokens: Collection<String>, reason: String = "Device untrusted") {
        if (tokens.isEmpty()) return
        val tokenSet = tokens.toSet()
        var closedAny = false
        val snapshot = wsSessions.toList()
        for (session in snapshot) {
            val tok = session.authenticatedToken
            if (tok != null && tokenSet.contains(tok)) {
                try {
                    session.sendClose(WS_CLOSE_POLICY_VIOLATION, reason)
                } catch (_: Exception) {
                    session.closeQuietly()
                }
                wsSessions.remove(session)
                closedAny = true
            }
        }
        if (closedAny) {
            notifyClientCount()
        }
    }

    fun clearCachedFrames() {
        cachedCodecConfigFrame = null
        cachedKeyframeFrame = null
        cachedJpegFrame = null
    }

    /**
     * Broadcasts a 24-byte-prefixed QCF1 binary frame ONLY to authenticated VIEWER WebSocket clients
     * whose session token is still valid and holds CAST_RECEIVE permission.
     * NEVER performs synchronous socket I/O on the caller (encoder) thread; frames are dispatched
     * into each viewer's dedicated bounded video/audio queues with Wait-for-IDR backpressure.
     */
    fun broadcastMediaFrame(frameBytes: ByteArray, excludeSessionId: Long = -1L) {
        if (frameBytes.size < CastProtocol.FRAME_HEADER_SIZE) return
        val header = try {
            MediaFrameCodec.decodeHeader(frameBytes)
        } catch (_: Exception) {
            return
        }

        if (header.frameType == CastProtocol.FRAME_TYPE_VIDEO) {
            if (header.isCodecConfig) {
                cachedCodecConfigFrame = frameBytes.copyOf()
            } else if (header.isKeyframe && header.codec != CastProtocol.CODEC_JPEG) {
                cachedKeyframeFrame = frameBytes.copyOf()
            } else if (header.codec == CastProtocol.CODEC_JPEG) {
                cachedJpegFrame = frameBytes.copyOf()
            }
        }

        var requestKeyframe = false
        for (session in wsSessions) {
            if (session.id == excludeSessionId) continue
            if (session.isClosed()) {
                removeSession(session)
                continue
            }
            if (session.role != CastProtocol.StreamRole.VIEWER) continue
            val token = session.authenticatedToken ?: continue
            if (!pairingManager.hasPermission(token, CastProtocol.Capability.CAST_RECEIVE, clientIp = session.clientIp)) {
                continue
            }
            val result = session.enqueueMediaFrame(header, frameBytes)
            if (result.closed) {
                removeSession(session)
            } else if (result.requestKeyframe) {
                requestKeyframe = true
            }
        }

        if (requestKeyframe) {
            requestKeyframeRateLimited()
        }
    }

    private fun requestKeyframeRateLimited() {
        val now = System.currentTimeMillis()
        while (true) {
            val prev = lastKeyframeRequestMs.get()
            if (now - prev < KEYFRAME_REQUEST_MIN_INTERVAL_MS) return
            if (lastKeyframeRequestMs.compareAndSet(prev, now)) {
                onRequestKeyframe?.invoke()
                return
            }
        }
    }

    private fun sendHeartbeatPings() {
        if (!running.get()) return
        for (session in wsSessions) {
            if (session.isClosed()) {
                removeSession(session)
                continue
            }
            if (session.authenticatedToken != null) {
                if (!session.enqueuePing()) {
                    removeSession(session)
                }
            }
        }
    }

    /**
     * Broadcasts a JSON envelope ONLY to WebSocket clients whose session token is still valid.
     */
    fun broadcastTextEnvelope(envelope: WsEnvelope) {
        val raw = envelope.toJsonString()
        for (session in wsSessions) {
            val token = session.authenticatedToken ?: continue
            if (!pairingManager.verifyToken(token, clientIp = session.clientIp)) {
                continue
            }
            if (!session.sendText(raw)) {
                removeSession(session)
            }
        }
    }

    fun broadcastStatusUpdate(
        extraMessage: String = "",
        streamEnded: Boolean = false,
        endedDeviceName: String = ""
    ) {
        val payload = JSONObject(infoProvider().toString()).apply {
            if (streamEnded) {
                put("streaming", false)
                put("streamEnded", true)
            }
            if (endedDeviceName.isNotBlank()) {
                put("sourceDeviceName", endedDeviceName)
                put("endedDeviceName", endedDeviceName)
            }
            if (extraMessage.isNotBlank()) {
                put("message", extraMessage)
            }
        }
        broadcastTextEnvelope(
            WsEnvelope(
                type = CastProtocol.MsgType.STATUS_UPDATE,
                payload = payload
            )
        )
    }

    private fun buildEffectiveStatusPayloadForViewer(excludeSessionId: Long = -1L): JSONObject {
        val base = JSONObject(infoProvider().toString())
        if (!isLocalCaptureActiveProvider()) {
            val pub = activePublisherSession(excludeSessionId = excludeSessionId)
            if (pub != null) {
                base.put("streaming", true)
                if (pub.publisherDeviceName.isNotBlank()) {
                    base.put("sourceDeviceName", pub.publisherDeviceName)
                }
                if (pub.publisherDeviceType.isNotBlank()) {
                    base.put("deviceType", pub.publisherDeviceType)
                }
                base.put("controlEnabled", pub.publisherControlEnabled)
                base.put("accessibilityActive", pub.publisherAccessibilityActive)
                base.put("controlChannel", pub.publisherControlChannel)
            }
        }
        return base
    }

    private fun activePublisherSession(excludeSessionId: Long = -1L): WsClientSession? {
        return wsSessions.firstOrNull { other ->
            other.id != excludeSessionId &&
                !other.isClosed() &&
                other.role == CastProtocol.StreamRole.PUBLISHER &&
                other.authenticatedToken != null &&
                pairingManager.verifyToken(other.authenticatedToken, clientIp = other.clientIp)
        }
    }

    private fun broadcastToViewers(envelope: WsEnvelope, excludeSessionId: Long = -1L) {
        val encoded = envelope.toJsonString()
        for (client in wsSessions) {
            if (client.id == excludeSessionId || client.isClosed()) continue
            if (client.role != CastProtocol.StreamRole.VIEWER) continue
            val tok = client.authenticatedToken ?: continue
            if (!pairingManager.verifyToken(tok, clientIp = client.clientIp)) continue
            client.sendText(encoded)
        }
    }

    fun broadcastFileReceived(entry: FileTransferEntry) {
        broadcastTextEnvelope(
            WsEnvelope(
                type = CastProtocol.MsgType.HANDOFF_FILE_RECEIVED,
                payload = entry.toJson()
            )
        )
    }

    private fun tryAcquireConnectionSlot(clientIp: String): Boolean {
        val effectiveGlobalMax = maxConcurrentClients.coerceAtLeast(1)
        val effectiveIpMax = maxClientsPerIp.coerceAtLeast(1)

        while (true) {
            val current = activeConnections.get()
            if (current >= effectiveGlobalMax) return false
            if (activeConnections.compareAndSet(current, current + 1)) break
        }

        val ipCounter = connectionsPerIp.computeIfAbsent(clientIp) { AtomicInteger(0) }
        while (true) {
            val currentIp = ipCounter.get()
            if (currentIp >= effectiveIpMax) {
                activeConnections.decrementAndGet()
                return false
            }
            if (ipCounter.compareAndSet(currentIp, currentIp + 1)) {
                return true
            }
        }
    }

    private fun releaseConnectionSlot(clientIp: String) {
        activeConnections.decrementAndGet()
        val ipCounter = connectionsPerIp[clientIp]
        if (ipCounter != null && ipCounter.decrementAndGet() <= 0) {
            connectionsPerIp.remove(clientIp, ipCounter)
        }
    }

    private fun rejectBusySocket(socket: Socket) {
        try {
            socket.soTimeout = 1_000
            writeHttpResponse(
                socket.getOutputStream(),
                503,
                "Service Unavailable",
                "text/plain; charset=utf-8",
                "Service Unavailable: too many concurrent connections".toByteArray(StandardCharsets.UTF_8),
                corsOrigin = null
            )
        } catch (_: Exception) {
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            try {
                val client = ss.accept()
                client.tcpNoDelay = true
                val clientIp = normalizeIp(client.inetAddress?.hostAddress.orEmpty())
                if (!tryAcquireConnectionSlot(clientIp)) {
                    rejectBusySocket(client)
                    continue
                }
                val pool = workerPool
                if (pool == null) {
                    releaseConnectionSlot(clientIp)
                    rejectBusySocket(client)
                    continue
                }
                try {
                    pool.execute {
                        try {
                            handleClient(client, clientIp)
                        } finally {
                            releaseConnectionSlot(clientIp)
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    releaseConnectionSlot(clientIp)
                    rejectBusySocket(client)
                }
            } catch (_: IOException) {
                if (!running.get()) break
            }
        }
    }

    private fun handleClient(socket: Socket, clientIp: String) {
        var keepOpenForWs = false
        try {
            socket.soTimeout = 15_000
            val input = BufferedInputStream(socket.getInputStream(), 65_536)
            val output = socket.getOutputStream()

            // P1 #15: LAN-only peer address guard
            val peerAddress = socket.inetAddress
            if (!isPrivateOrLoopbackAddress(peerAddress)) {
                writeHttpResponse(
                    output,
                    403,
                    "Forbidden",
                    "text/plain; charset=utf-8",
                    "Forbidden: only local network connections are allowed".toByteArray(StandardCharsets.UTF_8),
                    corsOrigin = null
                )
                return
            }

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                writeHttpResponse(output, 400, "Bad Request", "text/plain", "Bad Request".toByteArray(), corsOrigin = null)
                return
            }

            val method = parts[0].uppercase(Locale.US)
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore("?")
            val queryParams = parseQueryParams(rawTarget.substringAfter("?", ""))

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colonIdx = line.indexOf(':')
                if (colonIdx > 0) {
                    val key = line.substring(0, colonIdx).trim().lowercase(Locale.US)
                    val value = line.substring(colonIdx + 1).trim()
                    headers[key] = value
                }
            }

            // P0 #2: DNS Rebinding Host Guard -> 421 Misdirected Request
            val allowedHosts = resolveAllowedHosts()
            if (!isAllowedHostHeader(headers["host"], allowedHosts)) {
                writeHttpResponse(
                    output,
                    421,
                    "Misdirected Request",
                    "text/plain; charset=utf-8",
                    "Misdirected Request: invalid Host header".toByteArray(StandardCharsets.UTF_8),
                    corsOrigin = null
                )
                return
            }

            // Remove wildcard CORS & enforce strict Origin validation -> 403 Forbidden
            val originHeader = headers["origin"]?.trim()?.takeIf { it.isNotEmpty() }
            val allowedCorsOrigin: String?
            if (originHeader != null) {
                if (!isAllowedOrigin(originHeader, allowedHosts, getBoundPort())) {
                    writeHttpResponse(
                        output,
                        403,
                        "Forbidden",
                        "text/plain; charset=utf-8",
                        "Forbidden: foreign Origin rejected".toByteArray(StandardCharsets.UTF_8),
                        corsOrigin = null
                    )
                    return
                }
                allowedCorsOrigin = originHeader
            } else {
                allowedCorsOrigin = null
            }

            if (method == "OPTIONS") {
                writeHttpResponse(output, 204, "No Content", "text/plain", ByteArray(0), corsOrigin = allowedCorsOrigin)
                return
            }

            // WebSocket Upgrade with Strict Auth Gate (P0 #5)
            val upgrade = headers["upgrade"]?.lowercase(Locale.US)
            if (path == "/ws" && upgrade == "websocket") {
                val wsKey = headers["sec-websocket-key"]
                if (wsKey.isNullOrBlank()) {
                    writeHttpResponse(
                        output,
                        400,
                        "Bad Request",
                        "text/plain",
                        "Missing Sec-WebSocket-Key".toByteArray(),
                        corsOrigin = allowedCorsOrigin
                    )
                    return
                }

                val headerToken = resolveHeaderToken(headers)
                if (headerToken != null && !pairingManager.verifyToken(headerToken, clientIp = clientIp)) {
                    writeJson(
                        output,
                        401,
                        "Unauthorized",
                        JSONObject().put("ok", false).put("error", "Invalid or expired ${CastProtocol.HEADER_TOKEN}"),
                        corsOrigin = allowedCorsOrigin
                    )
                    return
                }

                performWsHandshake(output, wsKey)
                keepOpenForWs = true
                val session = WsClientSession(
                    id = sessionIdGen.getAndIncrement(),
                    socket = socket,
                    output = output,
                    clientIp = clientIp,
                    writeDelayMs = writeDelayMsForTest,
                    onWriteError = { failed -> removeSession(failed) }
                )
                if (headerToken != null) {
                    session.authenticatedToken = headerToken
                    session.clientId = pairingManager.getSession(headerToken, clientIp = clientIp)?.clientId
                    socket.soTimeout = readTimeoutMs
                } else {
                    socket.soTimeout = WS_AUTH_TIMEOUT_MS
                }
                wsSessions.add(session)
                session.startWriter()
                onLogEvent?.invoke("WS", "Client #${session.id} connected from $clientIp (headerAuth=${headerToken != null})")
                notifyClientCount()
                try {
                    runWebSocketLoop(session, DataInputStream(input))
                } finally {
                    removeSession(session)
                    onLogEvent?.invoke("WS", "Client #${session.id} disconnected ($clientIp, role=${session.role})")
                }
                return
            }

            // Streaming file upload endpoint: never buffer full body in memory
            if (method == "POST" && path == "/api/files/upload") {
                handleStreamingFileUpload(socket, clientIp, headers, queryParams, input, output, allowedCorsOrigin)
                return
            }

            val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_HTTP_BODY_BYTES) ?: 0
            val bodyBytes = if (contentLength > 0) readExactBytes(input, contentLength) else ByteArray(0)
            val bodyStr = String(bodyBytes, StandardCharsets.UTF_8)

            handleHttpEndpoint(method, path, queryParams, headers, bodyStr, clientIp, allowedCorsOrigin, output)
        } catch (e: Exception) {
            Log.d(TAG, "Client connection ended: ${e.message}")
        } finally {
            if (!keepOpenForWs) {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun handleStreamingFileUpload(
        socket: Socket,
        clientIp: String,
        headers: Map<String, String>,
        queryParams: Map<String, String>,
        input: BufferedInputStream,
        output: OutputStream,
        corsOrigin: String?
    ) {
        val token = resolveHeaderToken(headers)
        if (!pairingManager.hasPermission(token, CastProtocol.Capability.APP_HANDOFF, clientIp = clientIp)) {
            writeJson(output, 401, "Unauthorized", JSONObject().apply {
                put("ok", false)
                put("error", "Unauthorized: missing or invalid ${CastProtocol.HEADER_TOKEN}")
            }, corsOrigin = corsOrigin)
            return
        }

        val store = fileTransferStore
        if (store == null) {
            writeJson(output, 503, "Service Unavailable", JSONObject().apply {
                put("ok", false)
                put("error", "File transfer store is unavailable")
            }, corsOrigin = corsOrigin)
            return
        }

        val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
        if (contentLength < 0L) {
            writeJson(output, 411, "Length Required", JSONObject().apply {
                put("ok", false)
                put("error", "Content-Length header is required for file upload")
            }, corsOrigin = corsOrigin)
            return
        }

        val rawFileName = decodeHeaderValue(
            headers[CastProtocol.HEADER_FILE_NAME.lowercase(Locale.US)] ?: queryParams["name"] ?: "received_file.bin"
        )
        val sourceDevice = decodeHeaderValue(
            headers[CastProtocol.HEADER_SOURCE_DEVICE.lowercase(Locale.US)] ?: queryParams["source"] ?: "局域网设备"
        )

        try {
            socket.soTimeout = 120_000
            val entry = store.saveUpload(
                rawFileName = rawFileName,
                sourceDevice = sourceDevice,
                inputStream = input,
                contentLength = contentLength
            )
            broadcastFileReceived(entry)
            onFileReceived?.invoke(entry)
            onLogEvent?.invoke("FileUpload", "Received ${entry.fileName} (${entry.sizeBytes}B) from $sourceDevice ($clientIp)")

            writeJson(output, 200, "OK", JSONObject().apply {
                put("ok", true)
                put("file", entry.toJson())
            }, corsOrigin = corsOrigin)
        } catch (e: IllegalArgumentException) {
            writeJson(output, 413, "Payload Too Large", JSONObject().apply {
                put("ok", false)
                put("error", e.message ?: "Upload rejected")
            }, corsOrigin = corsOrigin)
        } catch (e: Exception) {
            Log.w(TAG, "File upload failed: ${e.message}")
            writeJson(output, 500, "Internal Server Error", JSONObject().apply {
                put("ok", false)
                put("error", "Upload failed: ${e.message}")
            }, corsOrigin = corsOrigin)
        }
    }

    private fun handleHttpEndpoint(
        method: String,
        path: String,
        queryParams: Map<String, String>,
        headers: Map<String, String>,
        body: String,
        clientIp: String,
        corsOrigin: String?,
        output: OutputStream
    ) {
        when {
            method == "GET" && (path == "/" || path == "/index.html") -> {
                val html = webHtmlProvider().toByteArray(StandardCharsets.UTF_8)
                writeHttpResponse(output, 200, "OK", "text/html; charset=utf-8", html, corsOrigin = corsOrigin)
            }

            method == "GET" && (path == "/hero-devices.webp" || path == "/hero-devices.jpg") -> {
                val bytes = heroImageProvider()
                if (bytes != null && bytes.isNotEmpty()) {
                    writeHttpResponse(output, 200, "OK", "image/webp", bytes, corsOrigin = corsOrigin)
                } else {
                    writeHttpResponse(output, 404, "Not Found", "text/plain", "Hero image not found".toByteArray(), corsOrigin = corsOrigin)
                }
            }

            method == "GET" && path == "/api/info" -> {
                writeJson(output, 200, "OK", infoProvider(), corsOrigin = corsOrigin)
            }

            method == "GET" && path == "/api/about" -> {
                writeJson(output, 200, "OK", aboutProvider(), corsOrigin = corsOrigin)
            }

            method == "GET" && path == "/api/logs/export" -> {
                val token = resolveHeaderToken(headers)
                if (!pairingManager.verifyToken(token, clientIp = clientIp)) {
                    writeJson(output, 401, "Unauthorized", JSONObject().apply {
                        put("ok", false)
                        put("error", "Unauthorized: ${CastProtocol.HEADER_TOKEN} header required")
                    }, corsOrigin = corsOrigin)
                    return
                }
                val logText = logsExportProvider().toByteArray(StandardCharsets.UTF_8)
                writeHttpResponse(
                    output = output,
                    status = 200,
                    reason = "OK",
                    contentType = "text/plain; charset=utf-8",
                    body = logText,
                    corsOrigin = corsOrigin,
                    extraHeaders = mapOf(
                        "Content-Disposition" to "attachment; filename=\"questcast-android-logs.txt\""
                    )
                )
            }

            method == "GET" && path == "/api/peers" -> {
                val arr = JSONArray()
                for (peer in peerRegistry.getOnlinePeers()) {
                    arr.put(peer.toJson())
                }
                val resp = JSONObject().apply {
                    put("ok", true)
                    put("peers", arr)
                }
                writeJson(output, 200, "OK", resp, corsOrigin = corsOrigin)
            }

            method == "POST" && path == "/api/pair/request" -> {
                try {
                    val req = PairRequest.fromJsonString(body)
                    val res = pairingManager.pairWithPin(req, clientIp = clientIp)
                    val modeLabel = req.mode.ifBlank { if (req.pin.isBlank()) PairingManager.MODE_ONE_TAP else PairingManager.MODE_PIN }
                    onLogEvent?.invoke(
                        "Pairing",
                        "$modeLabel pair request from ${req.clientName} (${req.clientId} @ $clientIp): ok=${res.ok}, err=${res.error ?: "none"}"
                    )
                    when {
                        res.ok -> writeJson(output, 200, "OK", res.toJson(), corsOrigin = corsOrigin)
                        res.retryAfterMs > 0L -> {
                            val retrySec = ceil(res.retryAfterMs / 1000.0).toLong().coerceAtLeast(1L)
                            writeJson(
                                output,
                                429,
                                "Too Many Requests",
                                res.toJson(),
                                corsOrigin = corsOrigin,
                                extraHeaders = mapOf("Retry-After" to retrySec.toString())
                            )
                        }
                        res.error?.contains("rejected", ignoreCase = true) == true ||
                            res.error?.contains("confirmation", ignoreCase = true) == true -> {
                            writeJson(output, 403, "Forbidden", res.toJson(), corsOrigin = corsOrigin)
                        }
                        else -> writeJson(output, 401, "Unauthorized", res.toJson(), corsOrigin = corsOrigin)
                    }
                } catch (e: Exception) {
                    writeJson(output, 400, "Bad Request", JSONObject().apply {
                        put("ok", false)
                        put("error", "Invalid JSON: ${e.message}")
                    }, corsOrigin = corsOrigin)
                }
            }

            method == "POST" && path == "/api/pair/auth-device" -> {
                try {
                    val req = DeviceAuthRequest.fromJsonString(body)
                    val res = pairingManager.authenticateWithDeviceSecret(
                        deviceId = req.deviceId,
                        deviceSecret = req.deviceSecret,
                        clientName = req.clientName,
                        clientType = req.clientType,
                        clientIp = clientIp
                    )
                    onLogEvent?.invoke(
                        "AuthDevice",
                        "Device auth from ${req.deviceId} ($clientIp): ok=${res.ok}, code=${res.code ?: "OK"}"
                    )
                    if (res.ok) {
                        writeJson(output, 200, "OK", res.toJson(), corsOrigin = corsOrigin)
                    } else {
                        writeJson(output, 401, "Unauthorized", res.toJson(), corsOrigin = corsOrigin)
                    }
                } catch (e: Exception) {
                    writeJson(output, 400, "Bad Request", JSONObject().apply {
                        put("ok", false)
                        put("error", "Invalid JSON: ${e.message}")
                    }, corsOrigin = corsOrigin)
                }
            }

            method == "GET" && path == "/api/apps" -> {
                val token = resolveHeaderToken(headers)
                if (!pairingManager.hasPermission(token, CastProtocol.Capability.APP_HANDOFF, clientIp = clientIp)) {
                    writeJson(output, 401, "Unauthorized", JSONObject().apply {
                        put("ok", false)
                        put("error", "Unauthorized: missing or invalid ${CastProtocol.HEADER_TOKEN}")
                    }, corsOrigin = corsOrigin)
                    return
                }
                val apps = appsProvider()
                val localInfo = infoProvider()
                val resp = JSONObject().apply {
                    put("ok", true)
                    put("apps", AppEntry.listToJsonArray(apps))
                    put("shizukuReady", localInfo.optBoolean("shizukuReady", false))
                    put("controlChannel", localInfo.optString("controlChannel", CastProtocol.ControlChannel.NONE))
                }
                writeJson(output, 200, "OK", resp, corsOrigin = corsOrigin)
            }

            method == "POST" && path == "/api/handoff" -> {
                val token = resolveHeaderToken(headers)
                if (!pairingManager.verifyToken(token, clientIp = clientIp)) {
                    writeJson(output, 401, "Unauthorized", JSONObject().apply {
                        put("ok", false)
                        put("error", "Unauthorized")
                    }, corsOrigin = corsOrigin)
                    return
                }
                try {
                    val json = JSONObject(body)
                    val type = json.optString("type", "")
                    val payload = json.optJSONObject("payload") ?: json
                    val result = handoffRouter.route(token, type, payload, clientIp = clientIp)
                    writeJson(
                        output,
                        if (result.ok) 200 else 400,
                        if (result.ok) "OK" else "Bad Request",
                        result.toJson(),
                        corsOrigin = corsOrigin
                    )
                } catch (e: Exception) {
                    writeJson(output, 400, "Bad Request", JSONObject().apply {
                        put("ok", false)
                        put("error", "Invalid handoff request: ${e.message}")
                    }, corsOrigin = corsOrigin)
                }
            }

            method == "POST" && path == "/api/control/request-accessibility" -> {
                val token = resolveHeaderToken(headers)
                if (!pairingManager.verifyToken(token, clientIp = clientIp)) {
                    writeJson(output, 401, "Unauthorized", JSONObject().apply {
                        put("ok", false)
                        put("error", "Unauthorized")
                    }, corsOrigin = corsOrigin)
                    return
                }
                if (!pairingManager.hasPermission(token, CastProtocol.Capability.REMOTE_CONTROL, clientIp = clientIp)) {
                    writeJson(output, 403, "Forbidden", JSONObject().apply {
                        put("ok", false)
                        put("error", "Session lacks REMOTE_CONTROL permission")
                    }, corsOrigin = corsOrigin)
                    return
                }
                val sessionInfo = pairingManager.getSession(token, clientIp = clientIp)
                val deviceKey = sessionInfo?.clientId?.takeIf { it.isNotBlank() } ?: clientIp
                val now = nowProvider()
                val lastSent = accessibilityNotifyLastMs[deviceKey]
                if (lastSent != null && (now - lastSent) < accessibilityNotifyCooldownMs) {
                    writeJson(output, 200, "OK", JSONObject().apply {
                        put("ok", true)
                        put("notified", false)
                        put("throttled", true)
                        put("message", "已提醒过")
                    }, corsOrigin = corsOrigin)
                    return
                }
                val reqJson = try {
                    if (body.isNotBlank()) JSONObject(body) else JSONObject()
                } catch (_: Exception) {
                    JSONObject()
                }
                val requesterName = reqJson.optString("requesterName", "").trim()
                    .ifBlank { sessionInfo?.clientName.orEmpty() }
                    .ifBlank { clientIp }
                onLogEvent?.invoke("Control", "Accessibility re-enable requested by $requesterName ($clientIp)")
                val notified = try {
                    onAccessibilityEnableRequested?.invoke(requesterName) ?: false
                } catch (_: Exception) {
                    false
                }
                if (notified) {
                    accessibilityNotifyLastMs[deviceKey] = now
                }
                writeJson(output, 200, "OK", JSONObject().apply {
                    put("ok", true)
                    put("notified", notified)
                    put("throttled", false)
                    if (!notified) {
                        put("reason", "notifications_disabled")
                    }
                }, corsOrigin = corsOrigin)
            }

            method == "GET" && path == "/api/files" -> {
                val token = resolveHeaderToken(headers)
                if (!pairingManager.hasPermission(token, CastProtocol.Capability.APP_HANDOFF, clientIp = clientIp)) {
                    writeJson(output, 401, "Unauthorized", JSONObject().apply {
                        put("ok", false)
                        put("error", "Unauthorized")
                    }, corsOrigin = corsOrigin)
                    return
                }
                val files = fileTransferStore?.listFiles() ?: emptyList()
                writeJson(output, 200, "OK", JSONObject().apply {
                    put("ok", true)
                    put("files", FileTransferEntry.listToJsonArray(files))
                }, corsOrigin = corsOrigin)
            }

            method == "GET" && path == "/api/files/download" -> {
                // P1 #17 & #28: Strictly require X-Cast-Token header; NEVER accept ?token= in URL
                val token = resolveHeaderToken(headers)
                if (!pairingManager.hasPermission(token, CastProtocol.Capability.APP_HANDOFF, clientIp = clientIp)) {
                    writeJson(output, 401, "Unauthorized", JSONObject().apply {
                        put("ok", false)
                        put("error", "Unauthorized: ${CastProtocol.HEADER_TOKEN} header required")
                    }, corsOrigin = corsOrigin)
                    return
                }
                val fileId = queryParams["id"].orEmpty()
                val store = fileTransferStore
                val entry = if (fileId.isNotBlank()) store?.findEntry(fileId) else null
                val file = if (fileId.isNotBlank()) store?.findFile(fileId) else null
                if (entry == null || file == null) {
                    writeJson(output, 404, "Not Found", JSONObject().apply {
                        put("ok", false)
                        put("error", "File not found: $fileId")
                    }, corsOrigin = corsOrigin)
                    return
                }
                streamFileDownload(output, file, entry, headers["range"], corsOrigin)
            }

            method == "DELETE" && path == "/api/files" -> {
                val token = resolveHeaderToken(headers)
                if (!pairingManager.hasPermission(token, CastProtocol.Capability.APP_HANDOFF, clientIp = clientIp)) {
                    writeJson(output, 401, "Unauthorized", JSONObject().apply {
                        put("ok", false)
                        put("error", "Unauthorized")
                    }, corsOrigin = corsOrigin)
                    return
                }
                val fileId = queryParams["id"].orEmpty()
                val deleted = fileId.isNotBlank() && (fileTransferStore?.deleteFile(fileId) == true)
                if (deleted) {
                    writeJson(output, 200, "OK", JSONObject().apply {
                        put("ok", true)
                        put("deletedId", fileId)
                    }, corsOrigin = corsOrigin)
                } else {
                    writeJson(output, 404, "Not Found", JSONObject().apply {
                        put("ok", false)
                        put("error", "File not found: $fileId")
                    }, corsOrigin = corsOrigin)
                }
            }

            else -> {
                writeJson(output, 404, "Not Found", JSONObject().apply {
                    put("ok", false)
                    put("error", "Not found: $path")
                }, corsOrigin = corsOrigin)
            }
        }
    }

    private fun streamFileDownload(
        output: OutputStream,
        file: File,
        entry: FileTransferEntry,
        rangeHeader: String?,
        corsOrigin: String?
    ) {
        val totalLen = file.length()
        val contentType = if (entry.isApk) {
            "application/vnd.android.package-archive"
        } else {
            "application/octet-stream"
        }
        val safeDispositionName = entry.fileName.replace("\"", "_").replace("\r", "_").replace("\n", "_")

        if (!rangeHeader.isNullOrBlank() && rangeHeader.lowercase(Locale.US).startsWith("bytes=")) {
            val rangeSpec = rangeHeader.substring(6).substringBefore(",").trim()
            val dashIdx = rangeSpec.indexOf('-')
            if (dashIdx < 0) {
                writeHttpResponse(output, 416, "Range Not Satisfiable", "text/plain", ByteArray(0), corsOrigin = corsOrigin)
                return
            }
            val startStr = rangeSpec.substring(0, dashIdx).trim()
            val endStr = rangeSpec.substring(dashIdx + 1).trim()

            val start: Long
            val end: Long
            if (startStr.isEmpty() && endStr.isNotEmpty()) {
                val suffix = endStr.toLongOrNull() ?: -1L
                if (suffix <= 0L) {
                    writeHttpResponse(output, 416, "Range Not Satisfiable", "text/plain", ByteArray(0), corsOrigin = corsOrigin)
                    return
                }
                start = (totalLen - suffix).coerceAtLeast(0L)
                end = (totalLen - 1L).coerceAtLeast(0L)
            } else {
                start = startStr.toLongOrNull() ?: -1L
                end = if (endStr.isEmpty()) totalLen - 1L else (endStr.toLongOrNull() ?: -1L)
            }

            if (totalLen <= 0L || start < 0L || end < start || start >= totalLen) {
                val hdr = buildString {
                    append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                    append("Content-Range: bytes */").append(totalLen).append("\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
                output.flush()
                return
            }

            val clampedEnd = end.coerceAtMost(totalLen - 1L)
            val rangeLen = clampedEnd - start + 1L

            val hdr = buildString {
                append("HTTP/1.1 206 Partial Content\r\n")
                append("Content-Type: ").append(contentType).append("\r\n")
                append("Content-Length: ").append(rangeLen).append("\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Range: bytes ").append(start).append('-').append(clampedEnd).append('/').append(totalLen).append("\r\n")
                append("Content-Disposition: attachment; filename=\"").append(safeDispositionName).append("\"\r\n")
                if (corsOrigin != null) {
                    append("Access-Control-Allow-Origin: ").append(corsOrigin).append("\r\n")
                    append("Vary: Origin\r\n")
                }
                append("Cache-Control: no-store\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(hdr.toByteArray(StandardCharsets.US_ASCII))

            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(65_536)
                var remaining = rangeLen
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = raf.read(buf, 0, toRead)
                    if (n == -1) break
                    output.write(buf, 0, n)
                    remaining -= n
                }
            }
            output.flush()
            return
        }

        val hdr = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(totalLen).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Disposition: attachment; filename=\"").append(safeDispositionName).append("\"\r\n")
            if (corsOrigin != null) {
                append("Access-Control-Allow-Origin: ").append(corsOrigin).append("\r\n")
                append("Vary: Origin\r\n")
            }
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
        FileInputStream(file).use { fis ->
            val buf = ByteArray(65_536)
            while (true) {
                val n = fis.read(buf)
                if (n == -1) break
                output.write(buf, 0, n)
            }
        }
        output.flush()
    }

    private fun performWsHandshake(output: OutputStream, secKey: String) {
        val acceptSource = secKey + WS_GUID
        val sha1 = MessageDigest.getInstance("SHA-1").digest(acceptSource.toByteArray(StandardCharsets.US_ASCII))
        val acceptKey = Base64.getEncoder().encodeToString(sha1)
        val response = buildString {
            append("HTTP/1.1 101 Switching Protocols\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Accept: ").append(acceptKey).append("\r\n")
            append("\r\n")
        }
        output.write(response.toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    private fun maxAllowedWsPayloadBytes(session: WsClientSession, effectiveOpcode: Int): Int {
        val isPublisherBinary = effectiveOpcode == 0x2 &&
            session.authenticatedToken != null &&
            session.role == CastProtocol.StreamRole.PUBLISHER
        return if (isPublisherBinary) MAX_PUBLISHER_BINARY_WS_BYTES else MAX_PREAUTH_OR_TEXT_WS_BYTES
    }

    private fun runWebSocketLoop(session: WsClientSession, input: DataInputStream) {
        val fragBuffer = ByteArrayOutputStream()
        var fragOpcode = -1
        val authDeadlineMs = System.currentTimeMillis() + WS_AUTH_TIMEOUT_MS

        while (running.get() && !session.isClosed()) {
            if (session.authenticatedToken == null) {
                val remaining = authDeadlineMs - System.currentTimeMillis()
                if (remaining <= 0L) {
                    rejectUnauthenticatedSession(session, "Authentication timeout")
                    break
                }
                session.setSocketTimeout(remaining.coerceIn(1L, WS_AUTH_TIMEOUT_MS.toLong()).toInt())
            }

            val b0 = try {
                input.readUnsignedByte()
            } catch (_: SocketTimeoutException) {
                if (session.authenticatedToken == null) {
                    rejectUnauthenticatedSession(session, "Authentication timeout")
                } else {
                    session.sendClose(WS_CLOSE_GOING_AWAY, "Idle heartbeat timeout")
                }
                break
            } catch (_: EOFException) {
                break
            } catch (_: IOException) {
                break
            }
            val b1 = input.readUnsignedByte()

            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var payloadLen = (b1 and 0x7F).toLong()

            // RFC 6455 §5.1: All client->server frames MUST be masked
            if (!masked) {
                session.sendClose(WS_CLOSE_PROTOCOL_ERROR, "Client frames must be masked")
                break
            }

            if (payloadLen == 126L) {
                payloadLen = input.readUnsignedShort().toLong()
            } else if (payloadLen == 127L) {
                payloadLen = input.readLong()
            }

            val effectiveOpcode = if (opcode == 0x0) fragOpcode else opcode
            val maxAllowed = maxAllowedWsPayloadBytes(session, effectiveOpcode)
            if (payloadLen < 0 || payloadLen > maxAllowed) {
                session.sendClose(WS_CLOSE_MESSAGE_TOO_BIG, "Message too big")
                break
            }

            val maskKey = ByteArray(4).also { input.readFully(it) }
            val payload = ByteArray(payloadLen.toInt())
            if (payload.isNotEmpty()) {
                input.readFully(payload)
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
                }
            }

            when (opcode) {
                0x8 -> { // Close
                    session.sendClose(WS_CLOSE_NORMAL, "Normal closure")
                    break
                }
                0x9 -> { // Ping
                    session.sendPong(payload)
                }
                0xA -> { // Pong
                    // Alive signal received; socket read timer reset automatically
                }
                0x1, 0x2 -> {
                    if (fin) {
                        dispatchWsPayload(session, opcode, payload)
                    } else {
                        if (payload.size > maxAllowed) {
                            session.sendClose(WS_CLOSE_MESSAGE_TOO_BIG, "Message too big")
                            break
                        }
                        fragBuffer.reset()
                        fragBuffer.write(payload)
                        fragOpcode = opcode
                    }
                }
                0x0 -> { // Continuation
                    if (fragOpcode != -1) {
                        val contMax = maxAllowedWsPayloadBytes(session, fragOpcode)
                        if (fragBuffer.size() + payload.size > contMax) {
                            fragBuffer.reset()
                            session.sendClose(WS_CLOSE_MESSAGE_TOO_BIG, "Fragmented message too big")
                            break
                        }
                        fragBuffer.write(payload)
                        if (fin) {
                            val combined = fragBuffer.toByteArray()
                            val op = fragOpcode
                            fragBuffer.reset()
                            fragOpcode = -1
                            dispatchWsPayload(session, op, combined)
                        }
                    }
                }
            }
        }
    }

    private fun rejectUnauthenticatedSession(session: WsClientSession, reason: String, requestId: String? = null) {
        session.authenticatedToken = null
        session.clientId = null
        session.role = ROLE_IDLE
        session.sendText(
            WsEnvelope(
                type = CastProtocol.MsgType.AUTH_FAIL,
                requestId = requestId,
                payload = JSONObject().put("ok", false).put("error", reason)
            ).toJsonString()
        )
        session.sendClose(WS_CLOSE_POLICY_VIOLATION, reason)
    }

    private fun dispatchWsPayload(session: WsClientSession, opcode: Int, payload: ByteArray) {
        if (opcode == 0x1) {
            val text = String(payload, StandardCharsets.UTF_8)
            handleWsTextMessage(session, text)
        } else if (opcode == 0x2) {
            handleWsBinaryFrame(session, payload)
        }
    }

    private fun handleWsTextMessage(session: WsClientSession, rawText: String) {
        val envelope = try {
            WsEnvelope.fromJsonString(rawText)
        } catch (e: Exception) {
            if (session.authenticatedToken == null) {
                rejectUnauthenticatedSession(session, "Malformed frame before authentication")
                return
            }
            session.sendText(
                WsEnvelope(
                    type = CastProtocol.MsgType.ERROR,
                    payload = JSONObject().put("message", "Malformed JSON envelope: ${e.message}")
                ).toJsonString()
            )
            return
        }

        // Strict WebSocket Authentication Gate (P0 #5):
        // Before authentication, ONLY HELLO and AUTH are permitted. Any other message closes with 1008.
        if (session.authenticatedToken == null) {
            when (envelope.type) {
                CastProtocol.MsgType.HELLO -> {
                    session.sendText(
                        WsEnvelope(
                            type = CastProtocol.MsgType.STATUS_UPDATE,
                            requestId = envelope.requestId,
                            payload = infoProvider()
                        ).toJsonString()
                    )
                    return
                }

                CastProtocol.MsgType.AUTH -> {
                    handleWsAuth(session, envelope)
                    return
                }

                else -> {
                    rejectUnauthenticatedSession(
                        session,
                        "Authentication required before ${envelope.type}",
                        envelope.requestId
                    )
                    return
                }
            }
        }

        if (envelope.type == CastProtocol.MsgType.AUTH) {
            handleWsAuth(session, envelope)
            return
        }

        if (envelope.type == CastProtocol.MsgType.HELLO) {
            session.sendText(
                WsEnvelope(
                    type = CastProtocol.MsgType.STATUS_UPDATE,
                    requestId = envelope.requestId,
                    payload = infoProvider()
                ).toJsonString()
            )
            return
        }

        // Re-verify token on EVERY authenticated message
        val effectiveToken = envelope.token?.takeIf { it.isNotBlank() } ?: session.authenticatedToken
        if (!pairingManager.verifyToken(effectiveToken, clientIp = session.clientIp)) {
            rejectUnauthenticatedSession(session, "Session token expired or revoked", envelope.requestId)
            return
        }

        when (envelope.type) {
            CastProtocol.MsgType.STREAM_START -> {
                val start = StreamStartPayload.fromJson(envelope.payload)
                if (start.role == CastProtocol.StreamRole.PUBLISHER) {
                    if (!pairingManager.hasPermission(effectiveToken, CastProtocol.Capability.CAST_SEND, clientIp = session.clientIp)) {
                        session.sendText(
                            WsEnvelope(
                                type = CastProtocol.MsgType.ERROR,
                                requestId = envelope.requestId,
                                payload = JSONObject().put("message", "Session lacks CAST_SEND permission")
                            ).toJsonString()
                        )
                        return
                    }
                    // P0 #4: Publisher Protection — prevent competing publishers or hijacking active local capture
                    val claimed = synchronized(publisherLock) {
                        val localActive = isLocalCaptureActiveProvider()
                        val otherPublisher = wsSessions.any { other ->
                            other.id != session.id &&
                                !other.isClosed() &&
                                other.role == CastProtocol.StreamRole.PUBLISHER &&
                                other.authenticatedToken != null &&
                                pairingManager.verifyToken(other.authenticatedToken, clientIp = other.clientIp)
                        }
                        if (localActive || otherPublisher) {
                            false
                        } else {
                            session.role = CastProtocol.StreamRole.PUBLISHER
                            true
                        }
                    }
                    if (!claimed) {
                        session.sendText(
                            WsEnvelope(
                                type = CastProtocol.MsgType.ERROR,
                                requestId = envelope.requestId,
                                payload = JSONObject().put("message", "Another publisher or local screen capture is already active")
                            ).toJsonString()
                        )
                        return
                    }
                    val pubSessionInfo = pairingManager.getSession(effectiveToken, clientIp = session.clientIp)
                    val pubClientId = session.clientId ?: pubSessionInfo?.clientId.orEmpty()
                    val pubName = start.sourceDeviceName.trim()
                        .ifBlank { pubSessionInfo?.clientName.orEmpty() }
                        .ifBlank { session.clientIp }
                    val pubType = pubSessionInfo?.clientType?.trim()?.takeIf { it.isNotEmpty() }
                        ?: peerRegistry.getOnlinePeers().firstOrNull { it.deviceId == pubClientId }?.deviceType
                        ?: pairingManager.listTrustedDevices().firstOrNull { it.deviceId == pubClientId }?.deviceType
                        ?: CastProtocol.DeviceType.PHONE
                    session.publisherDeviceName = pubName
                    session.publisherDeviceType = pubType
                    session.publisherControlEnabled = start.controlEnabled
                    session.publisherAccessibilityActive = start.accessibilityActive
                    session.publisherControlChannel = start.controlChannel
                    onLogEvent?.invoke(
                        "WS",
                        "Incoming PUBLISHER started: $pubName ($pubClientId/$pubType @ ${session.clientIp}, ${start.width}x${start.height}, ctrl=${start.controlEnabled}, channel=${start.controlChannel})"
                    )
                    try {
                        onIncomingPublisherStarted?.invoke(
                            IncomingPublisherInfo(
                                clientId = pubClientId,
                                sourceDeviceName = pubName,
                                clientType = pubType,
                                clientIp = session.clientIp,
                                width = start.width,
                                height = start.height,
                                controlEnabled = start.controlEnabled,
                                accessibilityActive = start.accessibilityActive,
                                controlChannel = start.controlChannel
                            )
                        )
                    } catch (_: Exception) {
                    }
                } else {
                    if (!pairingManager.hasPermission(effectiveToken, CastProtocol.Capability.CAST_RECEIVE, clientIp = session.clientIp)) {
                        session.sendText(
                            WsEnvelope(
                                type = CastProtocol.MsgType.ERROR,
                                requestId = envelope.requestId,
                                payload = JSONObject().put("message", "Session lacks CAST_RECEIVE permission")
                            ).toJsonString()
                        )
                        return
                    }
                    session.role = CastProtocol.StreamRole.VIEWER
                    cachedCodecConfigFrame?.let { cfg ->
                        try {
                            session.enqueueMediaFrame(MediaFrameCodec.decodeHeader(cfg), cfg)
                        } catch (_: Exception) {
                        }
                    }
                    cachedKeyframeFrame?.let { idr ->
                        try {
                            session.enqueueMediaFrame(MediaFrameCodec.decodeHeader(idr), idr)
                        } catch (_: Exception) {
                        }
                    }
                    cachedJpegFrame?.let { jpg ->
                        try {
                            session.enqueueMediaFrame(MediaFrameCodec.decodeHeader(jpg), jpg)
                        } catch (_: Exception) {
                        }
                    }
                    onRequestKeyframe?.invoke()
                }
                val statusPayload = if (session.role == CastProtocol.StreamRole.VIEWER) {
                    buildEffectiveStatusPayloadForViewer(excludeSessionId = session.id)
                } else {
                    infoProvider()
                }
                session.sendText(
                    WsEnvelope(
                        type = CastProtocol.MsgType.STATUS_UPDATE,
                        requestId = envelope.requestId,
                        payload = statusPayload
                    ).toJsonString()
                )
            }

            CastProtocol.MsgType.STREAM_STOP -> {
                val wasPublisher = session.role == CastProtocol.StreamRole.PUBLISHER
                val endedName = session.publisherDeviceName.ifBlank { session.clientIp }
                session.role = ROLE_IDLE
                session.publisherDeviceName = ""
                if (wasPublisher) {
                    clearCachedFrames()
                    onLogEvent?.invoke("WS", "Incoming PUBLISHER stopped: $endedName")
                    broadcastStatusUpdate(
                        extraMessage = "${endedName} 已结束投屏",
                        streamEnded = true,
                        endedDeviceName = endedName
                    )
                }
            }

            CastProtocol.MsgType.REQUEST_KEYFRAME -> {
                if (session.role == CastProtocol.StreamRole.VIEWER) {
                    cachedCodecConfigFrame?.let { cfg ->
                        try {
                            session.enqueueMediaFrame(MediaFrameCodec.decodeHeader(cfg), cfg)
                        } catch (_: Exception) {
                        }
                    }
                    cachedKeyframeFrame?.let { idr ->
                        try {
                            session.enqueueMediaFrame(MediaFrameCodec.decodeHeader(idr), idr)
                        } catch (_: Exception) {
                        }
                    }
                    val activePub = activePublisherSession(excludeSessionId = session.id)
                    if (activePub != null && !isLocalCaptureActiveProvider()) {
                        activePub.sendText(
                            WsEnvelope(
                                type = CastProtocol.MsgType.REQUEST_KEYFRAME,
                                requestId = envelope.requestId,
                                payload = JSONObject().put("reason", "viewer_request")
                            ).toJsonString()
                        )
                    } else {
                        onRequestKeyframe?.invoke()
                    }
                }
            }

            CastProtocol.MsgType.STREAM_METRICS -> {
                val metrics = StreamMetricsPayload.fromJson(envelope.payload)
                val adjust = onStreamMetrics?.invoke(metrics)
                if (adjust != null) {
                    broadcastTextEnvelope(
                        WsEnvelope(
                            type = CastProtocol.MsgType.STREAM_ADJUST,
                            payload = adjust.toJson()
                        )
                    )
                }
            }

            CastProtocol.MsgType.CONTROL_INPUT -> {
                val activePub = if (!isLocalCaptureActiveProvider()) {
                    activePublisherSession(excludeSessionId = session.id)
                } else {
                    null
                }
                if (activePub != null) {
                    // Viewer (e.g. Quest 3 local viewer) is controlling an incoming PUBLISHER (e.g. Phone).
                    // The local loopback viewer acts on behalf of the receiver device itself; the incoming
                    // PUBLISHER enforces whether this receiver is authorized to control it.
                    val senderSession = pairingManager.getSession(effectiveToken, clientIp = session.clientIp)
                    val isLocalLoopbackViewer =
                        (senderSession?.clientId == PairingManager.LOCAL_LOOPBACK_CLIENT_ID) &&
                            (session.clientIp == "127.0.0.1" || session.clientIp == "::1")
                    if (!isLocalLoopbackViewer && !pairingManager.hasPermission(effectiveToken, CastProtocol.Capability.REMOTE_CONTROL, clientIp = session.clientIp)) {
                        session.sendText(
                            WsEnvelope(
                                type = CastProtocol.MsgType.ERROR,
                                requestId = envelope.requestId,
                                payload = JSONObject()
                                    .put("code", com.questcast.app.control.ControlErrorCode.PERMISSION_DENIED)
                                    .put("message", "当前配对未授予远程控制权限")
                            ).toJsonString()
                        )
                        return
                    }
                    activePub.sendText(
                        WsEnvelope(
                            type = CastProtocol.MsgType.CONTROL_INPUT,
                            requestId = envelope.requestId,
                            payload = envelope.payload
                        ).toJsonString()
                    )
                    return
                }

                val input = ControlInputPayload.fromJson(envelope.payload)
                val result = controlDispatcher.dispatch(effectiveToken, input, clientIp = session.clientIp)
                if (!result.ok) {
                    session.sendText(
                        WsEnvelope(
                            type = CastProtocol.MsgType.ERROR,
                            requestId = envelope.requestId,
                            payload = JSONObject().apply {
                                put("message", result.message)
                                if (result.code.isNotBlank()) put("code", result.code)
                            }
                        ).toJsonString()
                    )
                }
            }

            CastProtocol.MsgType.STATUS_UPDATE -> {
                if (session.role == CastProtocol.StreamRole.PUBLISHER) {
                    if (envelope.payload.has("controlEnabled")) {
                        session.publisherControlEnabled = envelope.payload.optBoolean("controlEnabled", session.publisherControlEnabled)
                    }
                    if (envelope.payload.has("accessibilityActive")) {
                        session.publisherAccessibilityActive = envelope.payload.optBoolean("accessibilityActive", session.publisherAccessibilityActive)
                    }
                    if (envelope.payload.has("controlChannel")) {
                        val reportedChannel = envelope.payload.optString("controlChannel", "").trim()
                        if (reportedChannel.isNotEmpty()) {
                            session.publisherControlChannel = reportedChannel
                        }
                    } else if (envelope.payload.has("accessibilityActive")) {
                        session.publisherControlChannel = if (session.publisherAccessibilityActive) {
                            CastProtocol.ControlChannel.ACCESSIBILITY
                        } else {
                            CastProtocol.ControlChannel.NONE
                        }
                    }
                    val reportedType = envelope.payload.optString("deviceType", "").trim()
                    if (reportedType.isNotEmpty()) {
                        session.publisherDeviceType = reportedType
                    }
                    broadcastToViewers(envelope, excludeSessionId = session.id)
                }
            }

            CastProtocol.MsgType.ERROR -> {
                if (session.role == CastProtocol.StreamRole.PUBLISHER) {
                    broadcastToViewers(envelope, excludeSessionId = session.id)
                }
            }

            CastProtocol.MsgType.PING -> {
                session.sendText(
                    WsEnvelope(
                        type = CastProtocol.MsgType.PONG,
                        requestId = envelope.requestId,
                        payload = envelope.payload
                    ).toJsonString()
                )
            }

            CastProtocol.MsgType.PONG -> {
                // RTT echo acknowledged
            }

            CastProtocol.MsgType.HANDOFF_LAUNCH_APP,
            CastProtocol.MsgType.HANDOFF_OPEN_URL,
            CastProtocol.MsgType.HANDOFF_CLIPBOARD -> {
                val result = handoffRouter.route(effectiveToken, envelope.type, envelope.payload, clientIp = session.clientIp)
                session.sendText(
                    WsEnvelope(
                        type = if (result.ok) CastProtocol.MsgType.STATUS_UPDATE else CastProtocol.MsgType.ERROR,
                        requestId = envelope.requestId,
                        payload = result.toJson()
                    ).toJsonString()
                )
            }

            CastProtocol.MsgType.APPS_LIST -> {
                if (!pairingManager.hasPermission(effectiveToken, CastProtocol.Capability.APP_HANDOFF, clientIp = session.clientIp)) {
                    session.sendText(
                        WsEnvelope(
                            type = CastProtocol.MsgType.ERROR,
                            requestId = envelope.requestId,
                            payload = JSONObject().put("message", "Unauthorized")
                        ).toJsonString()
                    )
                    return
                }
                val apps = appsProvider()
                session.sendText(
                    WsEnvelope(
                        type = CastProtocol.MsgType.APPS_LIST,
                        requestId = envelope.requestId,
                        payload = JSONObject().put("apps", AppEntry.listToJsonArray(apps))
                    ).toJsonString()
                )
            }

            else -> {
                session.sendText(
                    WsEnvelope(
                        type = CastProtocol.MsgType.ERROR,
                        requestId = envelope.requestId,
                        payload = JSONObject().put("message", "Unsupported message type: ${envelope.type}")
                    ).toJsonString()
                )
            }
        }
    }

    private fun handleWsAuth(session: WsClientSession, envelope: WsEnvelope) {
        val tok = envelope.token?.takeIf { it.isNotBlank() }
            ?: envelope.payload.optString("token", "")
        val info = pairingManager.getSession(tok, clientIp = session.clientIp)
        if (info != null) {
            val wasUnauth = session.authenticatedToken == null
            session.authenticatedToken = tok
            session.clientId = info.clientId
            session.setSocketTimeout(readTimeoutMs)
            if (wasUnauth) {
                notifyClientCount()
            }
            onLogEvent?.invoke("WS", "Client #${session.id} authenticated (${info.clientName} @ ${session.clientIp})")
            session.sendText(
                WsEnvelope(
                    type = CastProtocol.MsgType.AUTH_OK,
                    requestId = envelope.requestId,
                    payload = JSONObject()
                        .put("ok", true)
                        .put("permissions", JSONArray(info.permissions))
                ).toJsonString()
            )
        } else {
            rejectUnauthenticatedSession(session, "Invalid or expired token", envelope.requestId)
        }
    }

    private fun handleWsBinaryFrame(session: WsClientSession, frameBytes: ByteArray) {
        // P0 #4 & #5: Unauthenticated clients or non-PUBLISHER sessions MUST NEVER inject binary frames
        val token = session.authenticatedToken
        if (token.isNullOrBlank() || !pairingManager.verifyToken(token, clientIp = session.clientIp)) {
            rejectUnauthenticatedSession(session, "Authentication required for binary media frames")
            return
        }
        if (session.role != CastProtocol.StreamRole.PUBLISHER) {
            session.sendText(
                WsEnvelope(
                    type = CastProtocol.MsgType.ERROR,
                    payload = JSONObject().put("message", "Only an authenticated PUBLISHER may send binary media frames")
                ).toJsonString()
            )
            session.sendClose(WS_CLOSE_POLICY_VIOLATION, "Publisher role required")
            return
        }
        if (!pairingManager.hasPermission(token, CastProtocol.Capability.CAST_SEND, clientIp = session.clientIp)) {
            session.sendClose(WS_CLOSE_POLICY_VIOLATION, "Missing CAST_SEND permission")
            return
        }
        if (frameBytes.size < CastProtocol.FRAME_HEADER_SIZE) return
        try {
            MediaFrameCodec.decodeHeader(frameBytes)
        } catch (_: Exception) {
            return
        }
        onIncomingMediaFrame?.invoke(frameBytes)
        broadcastMediaFrame(frameBytes, excludeSessionId = session.id)
    }

    private fun removeSession(session: WsClientSession) {
        val wasPublisher = session.role == CastProtocol.StreamRole.PUBLISHER
        val endedName = session.publisherDeviceName.ifBlank { session.clientIp }
        val removed = wsSessions.remove(session)
        session.closeQuietly()
        if (removed) {
            if (wasPublisher) {
                clearCachedFrames()
                onLogEvent?.invoke("WS", "Incoming PUBLISHER disconnected: $endedName")
                broadcastStatusUpdate(
                    extraMessage = "${endedName} 已结束投屏",
                    streamEnded = true,
                    endedDeviceName = endedName
                )
            }
            notifyClientCount()
        }
    }

    private fun notifyClientCount() {
        onClientCountChanged?.invoke(connectedClientCount())
    }

    private fun resolveHeaderToken(headers: Map<String, String>): String? {
        return headers[CastProtocol.HEADER_TOKEN.lowercase(Locale.US)]?.takeIf { it.isNotBlank() }
    }

    private fun resolveAllowedHosts(): Set<String> {
        val normalized = LinkedHashSet<String>()
        normalized.add("127.0.0.1")
        normalized.add("localhost")
        normalized.add("::1")
        for (raw in allowedHostsProvider()) {
            val clean = raw.trim().removePrefix("[").removeSuffix("]").removeSuffix(".").lowercase(Locale.US)
            if (clean.isNotEmpty()) {
                normalized.add(clean)
            }
        }
        return normalized
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isBlank()) continue
            val idx = pair.indexOf('=')
            val key = decodeHeaderValue(if (idx >= 0) pair.substring(0, idx) else pair)
            val value = decodeHeaderValue(if (idx >= 0) pair.substring(idx + 1) else "")
            if (key.isNotBlank()) {
                result[key] = value
            }
        }
        return result
    }

    private fun decodeHeaderValue(raw: String): String {
        return try {
            URLDecoder.decode(raw, "UTF-8")
        } catch (_: Exception) {
            raw
        }
    }

    private fun writeJson(
        output: OutputStream,
        status: Int,
        reason: String,
        json: JSONObject,
        corsOrigin: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
        writeHttpResponse(
            output,
            status,
            reason,
            "application/json; charset=utf-8",
            bytes,
            corsOrigin = corsOrigin,
            extraHeaders = extraHeaders
        )
    }

    private fun writeHttpResponse(
        output: OutputStream,
        status: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        corsOrigin: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            if (corsOrigin != null) {
                append("Access-Control-Allow-Origin: ").append(corsOrigin).append("\r\n")
                append("Vary: Origin\r\n")
                append("Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n")
                append("Access-Control-Allow-Headers: Content-Type, ")
                    .append(CastProtocol.HEADER_TOKEN).append(", ")
                    .append(CastProtocol.HEADER_FILE_NAME).append(", ")
                    .append(CastProtocol.HEADER_SOURCE_DEVICE).append("\r\n")
            }
            for ((k, v) in extraHeaders) {
                append(k).append(": ").append(v).append("\r\n")
            }
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        if (body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("US-ASCII")
            }
            if (b == '\n'.code) {
                val raw = baos.toByteArray()
                val len = if (prev == '\r'.code && raw.isNotEmpty()) raw.size - 1 else raw.size
                return String(raw, 0, len, StandardCharsets.US_ASCII)
            }
            baos.write(b)
            prev = b
            if (baos.size() > 8192) {
                throw IOException("HTTP header line too long")
            }
        }
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buf, offset, length - offset)
            if (read == -1) break
            offset += read
        }
        return if (offset == length) buf else buf.copyOf(offset)
    }

    private data class OutboundFrame(
        val opcode: Int,
        val payload: ByteArray
    )

    private data class QueuedVideoFrame(
        val isCodecConfig: Boolean,
        val isKeyframe: Boolean,
        val bytes: ByteArray
    )

    private data class EnqueueResult(
        val closed: Boolean = false,
        val requestKeyframe: Boolean = false
    )

    private class WsClientSession(
        val id: Long,
        private val socket: Socket,
        private val output: OutputStream,
        val clientIp: String,
        private val writeDelayMs: Long,
        private val onWriteError: (WsClientSession) -> Unit
    ) {
        private val queueLock = Object()
        private val textQueue = ArrayDeque<OutboundFrame>(MAX_TEXT_QUEUE)
        private val videoQueue = ArrayDeque<QueuedVideoFrame>(MAX_VIDEO_QUEUE + 2)
        private val audioQueue = ArrayDeque<ByteArray>(MAX_AUDIO_QUEUE)

        private val closed = AtomicBoolean(false)
        private val closing = AtomicBoolean(false)
        private val closeFlushLatch = CountDownLatch(1)
        @Volatile
        private var writerThread: Thread? = null

        @Volatile
        var authenticatedToken: String? = null

        @Volatile
        var clientId: String? = null

        @Volatile
        var role: String = ROLE_IDLE

        @Volatile
        var publisherDeviceName: String = ""

        @Volatile
        var publisherDeviceType: String = ""

        @Volatile
        var publisherControlEnabled: Boolean = false

        @Volatile
        var publisherAccessibilityActive: Boolean = false

        @Volatile
        var publisherControlChannel: String = CastProtocol.ControlChannel.NONE

        @Volatile
        var waitingForIDR: Boolean = false

        fun startWriter() {
            val t = Thread({ writerLoop() }, "QuestCast-WS-Writer-$id").apply {
                isDaemon = true
                start()
            }
            writerThread = t
        }

        fun isClosed(): Boolean = closed.get() || socket.isClosed

        fun setSocketTimeout(timeoutMs: Int) {
            try {
                if (!isClosed()) {
                    socket.soTimeout = timeoutMs
                }
            } catch (_: Exception) {
            }
        }

        fun sendText(text: String): Boolean {
            return enqueueControlFrame(OutboundFrame(0x1, text.toByteArray(StandardCharsets.UTF_8)))
        }

        fun sendPong(payload: ByteArray): Boolean {
            return enqueueControlFrame(OutboundFrame(0xA, payload))
        }

        fun enqueuePing(): Boolean {
            return enqueueControlFrame(OutboundFrame(0x9, ByteArray(0)))
        }

        private fun enqueueControlFrame(frame: OutboundFrame): Boolean {
            if (isClosed() || closing.get()) return false
            synchronized(queueLock) {
                if (isClosed() || closing.get()) return false
                while (textQueue.size >= MAX_TEXT_QUEUE) {
                    textQueue.pollFirst()
                }
                textQueue.addLast(frame)
                queueLock.notifyAll()
            }
            return true
        }

        fun enqueueMediaFrame(header: MediaFrameHeader, frameBytes: ByteArray): EnqueueResult {
            if (isClosed() || closing.get()) return EnqueueResult(closed = true)

            var needKeyframe = false
            synchronized(queueLock) {
                if (isClosed() || closing.get()) return EnqueueResult(closed = true)

                if (header.frameType == CastProtocol.FRAME_TYPE_AUDIO) {
                    while (audioQueue.size >= MAX_AUDIO_QUEUE) {
                        audioQueue.pollFirst()
                    }
                    audioQueue.addLast(frameBytes)
                    queueLock.notifyAll()
                    return EnqueueResult()
                }

                // Video frame with dual-queue isolation & Wait-for-IDR backpressure
                val isConfig = header.isCodecConfig
                val isKeyframe = header.isKeyframe

                when {
                    isConfig -> {
                        // NEVER drop FLAG_CODEC_CONFIG; evict oldest non-config frame if full
                        if (videoQueue.size >= MAX_VIDEO_QUEUE) {
                            val iter = videoQueue.iterator()
                            while (iter.hasNext()) {
                                if (!iter.next().isCodecConfig) {
                                    iter.remove()
                                    break
                                }
                            }
                        }
                        videoQueue.addLast(QueuedVideoFrame(isCodecConfig = true, isKeyframe = false, bytes = frameBytes))
                        queueLock.notifyAll()
                    }

                    isKeyframe -> {
                        // NEVER drop FLAG_KEYFRAME; exit Wait-for-IDR and discard stale non-config frames if full
                        waitingForIDR = false
                        if (videoQueue.size >= MAX_VIDEO_QUEUE) {
                            val iter = videoQueue.iterator()
                            while (iter.hasNext()) {
                                if (!iter.next().isCodecConfig) {
                                    iter.remove()
                                }
                            }
                        }
                        videoQueue.addLast(QueuedVideoFrame(isCodecConfig = false, isKeyframe = true, bytes = frameBytes))
                        queueLock.notifyAll()
                    }

                    else -> {
                        // Inter-frame (P-frame)
                        if (waitingForIDR) {
                            // Drop non-IDR P-frame until next IDR arrives
                            needKeyframe = true
                        } else if (videoQueue.size >= MAX_VIDEO_QUEUE) {
                            // Overflow: clear queued non-config frames, enter Wait-for-IDR, request keyframe
                            val iter = videoQueue.iterator()
                            while (iter.hasNext()) {
                                if (!iter.next().isCodecConfig) {
                                    iter.remove()
                                }
                            }
                            waitingForIDR = true
                            needKeyframe = true
                        } else {
                            videoQueue.addLast(QueuedVideoFrame(isCodecConfig = false, isKeyframe = false, bytes = frameBytes))
                            queueLock.notifyAll()
                        }
                    }
                }
            }
            return EnqueueResult(closed = false, requestKeyframe = needKeyframe)
        }

        fun sendClose(code: Int, reason: String) {
            if (isClosed()) return
            if (!closing.compareAndSet(false, true)) return

            val reasonBytes = reason.toByteArray(StandardCharsets.UTF_8)
            val maxReason = reasonBytes.size.coerceAtMost(123)
            val payload = ByteArray(2 + maxReason)
            payload[0] = ((code ushr 8) and 0xFF).toByte()
            payload[1] = (code and 0xFF).toByte()
            System.arraycopy(reasonBytes, 0, payload, 2, maxReason)

            synchronized(queueLock) {
                videoQueue.clear()
                audioQueue.clear()
                textQueue.addLast(OutboundFrame(0x8, payload))
                queueLock.notifyAll()
            }

            if (Thread.currentThread() !== writerThread) {
                try {
                    closeFlushLatch.await(800L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                }
            }
            closeQuietly()
        }

        private fun writerLoop() {
            try {
                while (!closed.get()) {
                    val nextFrame: OutboundFrame = synchronized(queueLock) {
                        while (!closed.get() && textQueue.isEmpty() && videoQueue.isEmpty() && audioQueue.isEmpty()) {
                            try {
                                queueLock.wait(250L)
                            } catch (_: InterruptedException) {
                                if (closed.get()) return
                            }
                        }
                        if (closed.get()) {
                            null
                        } else if (textQueue.isNotEmpty()) {
                            textQueue.pollFirst()
                        } else if (videoQueue.isNotEmpty()) {
                            OutboundFrame(0x2, videoQueue.pollFirst()!!.bytes)
                        } else if (audioQueue.isNotEmpty()) {
                            OutboundFrame(0x2, audioQueue.pollFirst()!!)
                        } else {
                            null
                        }
                    } ?: break

                    if (writeDelayMs > 0L && nextFrame.opcode == 0x2) {
                        try {
                            Thread.sleep(writeDelayMs)
                        } catch (_: InterruptedException) {
                            if (closed.get()) break
                        }
                    }

                    if (!writeFrameRaw(nextFrame.opcode, nextFrame.payload)) {
                        onWriteError(this)
                        break
                    }
                    if (nextFrame.opcode == 0x8) {
                        // Half-close output (TCP FIN) and non-blockingly drain any arrived RX bytes
                        // before closing so peer reliably reads the Close frame without TCP RST.
                        try {
                            socket.shutdownOutput()
                        } catch (_: Exception) {
                        }
                        try {
                            val rawIn = socket.getInputStream()
                            var drained = 0L
                            while (drained < 262_144L) {
                                val avail = rawIn.available()
                                if (avail <= 0) break
                                val skipped = rawIn.skip(minOf(avail.toLong(), 262_144L - drained))
                                if (skipped <= 0L) break
                                drained += skipped
                            }
                        } catch (_: Exception) {
                        }
                        closeQuietly()
                        break
                    }
                }
            } finally {
                closeFlushLatch.countDown()
            }
        }

        private fun writeFrameRaw(opcode: Int, payload: ByteArray): Boolean {
            if (isClosed()) return false
            return try {
                val header = buildServerFrameHeader(opcode, payload.size)
                output.write(header)
                if (payload.isNotEmpty()) {
                    output.write(payload)
                }
                output.flush()
                true
            } catch (_: IOException) {
                closeQuietly()
                false
            }
        }

        fun closeQuietly() {
            if (closed.compareAndSet(false, true)) {
                closing.set(true)
                synchronized(queueLock) {
                    textQueue.clear()
                    videoQueue.clear()
                    audioQueue.clear()
                    queueLock.notifyAll()
                }
                try {
                    socket.close()
                } catch (_: Exception) {
                }
                if (Thread.currentThread() !== writerThread) {
                    try {
                        writerThread?.interrupt()
                    } catch (_: Exception) {
                    }
                }
                closeFlushLatch.countDown()
            }
        }

        private fun buildServerFrameHeader(opcode: Int, len: Int): ByteArray {
            val b0 = (0x80 or (opcode and 0x0F)).toByte()
            return when {
                len < 126 -> byteArrayOf(b0, len.toByte())
                len <= 0xFFFF -> byteArrayOf(
                    b0,
                    126.toByte(),
                    ((len ushr 8) and 0xFF).toByte(),
                    (len and 0xFF).toByte()
                )
                else -> {
                    val longLen = len.toLong()
                    byteArrayOf(
                        b0,
                        127.toByte(),
                        ((longLen ushr 56) and 0xFF).toByte(),
                        ((longLen ushr 48) and 0xFF).toByte(),
                        ((longLen ushr 40) and 0xFF).toByte(),
                        ((longLen ushr 32) and 0xFF).toByte(),
                        ((longLen ushr 24) and 0xFF).toByte(),
                        ((longLen ushr 16) and 0xFF).toByte(),
                        ((longLen ushr 8) and 0xFF).toByte(),
                        (longLen and 0xFF).toByte()
                    )
                }
            }
        }
    }

    companion object {
        private const val TAG = "CastHttpServer"
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_HTTP_BODY_BYTES = 1 * 1024 * 1024

        const val MAX_PREAUTH_OR_TEXT_WS_BYTES = 65_536          // 64 KiB cap for pre-auth & text frames
        const val MAX_PUBLISHER_BINARY_WS_BYTES = 16 * 1024 * 1024 // 16 MiB ONLY for authenticated PUBLISHER binary
        const val DEFAULT_MAX_CONCURRENT_CLIENTS = 32
        const val DEFAULT_MAX_CLIENTS_PER_IP = 8
        const val DEFAULT_WS_READ_TIMEOUT_MS = 30_000
        const val DEFAULT_WS_PING_INTERVAL_MS = 10_000L
        const val WS_AUTH_TIMEOUT_MS = 3_000

        const val WS_CLOSE_NORMAL = 1000
        const val WS_CLOSE_GOING_AWAY = 1001
        const val WS_CLOSE_PROTOCOL_ERROR = 1002
        const val WS_CLOSE_POLICY_VIOLATION = 1008
        const val WS_CLOSE_MESSAGE_TOO_BIG = 1009

        private const val MAX_TEXT_QUEUE = 32
        private const val MAX_VIDEO_QUEUE = 4
        private const val MAX_AUDIO_QUEUE = 8
        private const val KEYFRAME_REQUEST_MIN_INTERVAL_MS = 1_000L
        private const val ROLE_IDLE = "IDLE"

        fun normalizeIp(raw: String): String {
            return raw.trim().substringBefore('%').removePrefix("[").removeSuffix("]").lowercase(Locale.US)
        }

        fun isPrivateOrLoopbackAddress(addr: InetAddress?): Boolean {
            if (addr == null) return false
            if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress) {
                return true
            }
            val bytes = addr.address ?: return false
            return when (bytes.size) {
                4 -> isPrivateIpv4Bytes(bytes, 0)
                16 -> {
                    // IPv6 ULA fc00::/7
                    if ((bytes[0].toInt() and 0xFE) == 0xFC) return true
                    // IPv4-mapped IPv6 ::ffff:a.b.c.d
                    val isV4Mapped = (0..9).all { bytes[it] == 0.toByte() } &&
                        bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
                    if (isV4Mapped) isPrivateIpv4Bytes(bytes, 12) else false
                }
                else -> false
            }
        }

        private fun isPrivateIpv4Bytes(bytes: ByteArray, offset: Int): Boolean {
            val b0 = bytes[offset].toInt() and 0xFF
            val b1 = bytes[offset + 1].toInt() and 0xFF
            return when {
                b0 == 127 -> true                         // 127.0.0.0/8 loopback
                b0 == 10 -> true                          // 10.0.0.0/8 RFC1918
                b0 == 172 && b1 in 16..31 -> true         // 172.16.0.0/12 RFC1918
                b0 == 192 && b1 == 168 -> true            // 192.168.0.0/16 RFC1918
                b0 == 169 && b1 == 254 -> true            // 169.254.0.0/16 link-local
                else -> false
            }
        }

        fun extractHostFromHeader(hostHeader: String?): String? {
            val trimmed = hostHeader?.trim() ?: return null
            if (trimmed.isEmpty()) return null
            val hostPart = if (trimmed.startsWith("[")) {
                val closeIdx = trimmed.indexOf(']')
                if (closeIdx <= 1) return null
                trimmed.substring(1, closeIdx)
            } else {
                // Reject multiple colons without brackets (malformed IPv6 Host)
                val firstColon = trimmed.indexOf(':')
                val lastColon = trimmed.lastIndexOf(':')
                if (firstColon != lastColon) return null
                if (firstColon >= 0) trimmed.substring(0, firstColon) else trimmed
            }
            val clean = hostPart.removeSuffix(".").lowercase(Locale.US)
            return clean.takeIf { it.isNotEmpty() }
        }

        fun isAllowedHostHeader(hostHeader: String?, allowedHosts: Set<String>): Boolean {
            val host = extractHostFromHeader(hostHeader) ?: return false
            return host in allowedHosts
        }

        fun isAllowedOrigin(originHeader: String, allowedHosts: Set<String>, serverPort: Int): Boolean {
            val trimmed = originHeader.trim()
            if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return false
            return try {
                val uri = URI(trimmed)
                val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
                if (scheme != "http" && scheme != "https") return false
                val rawHost = uri.host ?: return false
                val cleanHost = rawHost.removePrefix("[").removeSuffix("]").removeSuffix(".").lowercase(Locale.US)
                if (cleanHost !in allowedHosts) return false
                val originPort = if (uri.port != -1) uri.port else if (scheme == "https") 443 else 80
                originPort == serverPort
            } catch (_: Exception) {
                false
            }
        }

        private const val ACCESSIBILITY_NOTIFY_COOLDOWN_MS = 30_000L

        fun defaultAboutJson(): JSONObject = JSONObject().apply {
            put("ok", true)
            put("appName", "StarLink Cast / 星链投屏")
            put("versionName", BuildConfig.VERSION_NAME)
            put("versionCode", BuildConfig.VERSION_CODE)
            put("buildCommit", BuildConfig.BUILD_COMMIT)
            put("license", BuildConfig.APP_LICENSE)
            put("privacyPolicy", "Local LAN only, zero cloud relay")
            put("feedback", BuildConfig.FEEDBACK_URL)
        }
    }
}
