package com.questcast.app.streaming

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.questcast.app.R
import com.questcast.app.control.CastAccessibilityService
import com.questcast.app.data.PeerTokenResult
import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.ControlInputPayload
import com.questcast.app.protocol.MediaFrame
import com.questcast.app.protocol.MediaFrameCodec
import com.questcast.app.protocol.StreamAdjustPayload
import com.questcast.app.protocol.StreamStartPayload
import com.questcast.app.protocol.WsEnvelope
import com.questcast.app.ui.MainActivity
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCaptureService : Service() {

    private val pipelineLock = Any()
    private val publisherLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var mediaCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var imageReader: ImageReader? = null
    private var captureThread: Thread? = null
    private var imageHandlerThread: HandlerThread? = null

    private var audioRecord: AudioRecord? = null
    private var audioCaptureThread: Thread? = null
    private var displayListener: DisplayManager.DisplayListener? = null

    private val capturing = AtomicBoolean(false)
    private val videoRunning = AtomicBoolean(false)

    // Requested quality target from user preset (used as max long/short edge bounds)
    private var requestedWidth = 1280
    private var requestedHeight = 720

    // Effective aspect-preserving, 16-aligned capture dimensions
    @Volatile
    private var streamWidth = 1280
    @Volatile
    private var streamHeight = 720
    @Volatile
    private var currentCaptureDpi = 320
    @Volatile
    private var currentRotationDegrees = 0
    @Volatile
    private var currentRotationEnum = CastProtocol.ROTATION_0
    @Volatile
    private var lastRawScreenWidth = 0
    @Volatile
    private var lastRawScreenHeight = 0
    @Volatile
    private var singleAppCaptureActive = false

    @Volatile
    private var shizukuVirtualDisplayId: Int = Display.DEFAULT_DISPLAY

    private var streamFps = 30
    private var streamBitrate = 4_000_000
    private var streamCodec = CastProtocol.StreamCodecName.H264
    @Volatile
    private var activeEncoderName = ""
    private var audioEnabled = true
    @Volatile
    private var audioCapturing = false

    // Outgoing active publisher target (e.g. Phone -> PC)
    @Volatile
    private var targetIp: String = ""
    @Volatile
    private var targetPort: Int = CastProtocol.DEFAULT_HTTP_PORT
    @Volatile
    private var targetDeviceId: String = ""
    @Volatile
    private var targetName: String = ""
    @Volatile
    private var lastObservedControlChannel: String? = null

    private val controlChannelMonitorRunnable = object : Runnable {
        override fun run() {
            if (!capturing.get()) return
            val runtime = CastRuntime.getInstance(applicationContext)
            val currentChannel = runtime.activeControlChannel()
            val prev = lastObservedControlChannel
            if (prev != null && currentChannel != prev) {
                lastObservedControlChannel = currentChannel
                runtime.onControlChannelChanged()
            } else if (prev == null) {
                lastObservedControlChannel = currentChannel
            }
            if (capturing.get()) {
                mainHandler.postDelayed(this, CONTROL_CHANNEL_MONITOR_INTERVAL_MS)
            }
        }
    }
    @Volatile
    private var targetAllowControl: Boolean = true

    @Volatile
    private var publisherWsClient: CastWsClient? = null
    private val publisherAuthenticated = AtomicBoolean(false)
    private val publisherStreamStarted = AtomicBoolean(false)
    private val publisherConnecting = AtomicBoolean(false)
    @Volatile
    private var publisherUntrusted = false
    @Volatile
    private var cachedCodecConfigPacket: ByteArray? = null

    private val pendingRebuildRunnable = Runnable {
        rebuildVideoPipelineIfActive(null, null, isSingleAppResize = false)
    }

    private val publisherReconnectRunnable = Runnable {
        if (capturing.get() && targetIp.isNotBlank() && !publisherUntrusted) {
            connectPublisherAsync(CastRuntime.getInstance(applicationContext), forceRefresh = false)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCaptureInternal()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        // Always call startForeground at the VERY TOP of onStartCommand BEFORE
        // any resultData == null or validation check, because Android throws
        // ForegroundServiceDidNotStartInTimeException once startForegroundService() was used.
        if (intent != null) {
            requestedWidth = intent.getIntExtra(EXTRA_WIDTH, requestedWidth)
            requestedHeight = intent.getIntExtra(EXTRA_HEIGHT, requestedHeight)
            streamFps = intent.getIntExtra(EXTRA_FPS, streamFps)
            streamBitrate = intent.getIntExtra(EXTRA_BITRATE, streamBitrate)
            streamCodec = intent.getStringExtra(EXTRA_CODEC) ?: CastProtocol.StreamCodecName.H264
            audioEnabled = intent.getBooleanExtra(EXTRA_AUDIO_ENABLED, true)
            targetIp = intent.getStringExtra(EXTRA_TARGET_IP)?.trim().orEmpty()
            targetPort = intent.getIntExtra(EXTRA_TARGET_PORT, CastProtocol.DEFAULT_HTTP_PORT)
            targetDeviceId = intent.getStringExtra(EXTRA_TARGET_DEVICE_ID)?.trim().orEmpty()
            targetName = intent.getStringExtra(EXTRA_TARGET_NAME)?.trim().orEmpty()
        }
        val isShizukuSingleAppAction = intent?.action == ACTION_START_SHIZUKU_SINGLE_APP
        startForegroundNotification(useDataSyncType = isShizukuSingleAppAction)

        if (isShizukuSingleAppAction) {
            val pkg = intent?.getStringExtra(EXTRA_SINGLE_APP_PACKAGE)?.trim().orEmpty()
            val cls = intent?.getStringExtra(EXTRA_SINGLE_APP_ACTIVITY)?.trim()
            if (pkg.isEmpty()) {
                Log.w(TAG, "ACTION_START_SHIZUKU_SINGLE_APP missing package name")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            startShizukuSingleAppCapture(pkg, cls)
            return START_NOT_STICKY
        }

        if (intent?.action != ACTION_START) {
            Log.w(TAG, "Unexpected or null intent action: ${intent?.action}; stopping cleanly")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val dataIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_DATA_INTENT, Intent::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_DATA_INTENT)
        }
        if (resultCode != Activity.RESULT_OK || dataIntent == null) {
            Log.e(TAG, "Invalid MediaProjection permission result")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        startCapture(resultCode, dataIntent)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopCaptureInternal()
        super.onDestroy()
    }

    private fun startForegroundNotification(useDataSyncType: Boolean = false) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val maxEdge = maxOf(requestedWidth, requestedHeight)
        val qualityLabel = when {
            maxEdge >= 1920 && streamFps >= 60 -> "超清 60帧"
            maxEdge >= 1920 -> "高清"
            else -> "流畅"
        }
        val audioNote = if (audioEnabled && !useDataSyncType) " · 声音同步中" else ""
        val targetSuffix = if (targetName.isNotBlank()) " -> $targetName" else ""
        val statusText = if (useDataSyncType) {
            "单应用独立窗口流转中$targetSuffix（手机主屏可照常使用）"
        } else {
            "正在投屏本机画面$targetSuffix（$qualityLabel$audioNote）"
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast_notify)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, "停止投屏", stopIntent)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val svcType = if (useDataSyncType) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
                startForeground(NOTIFICATION_ID, notification, svcType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "startForeground rejected (useDataSyncType=$useDataSyncType): ${e.message}")
        }
    }

    private fun startShizukuSingleAppCapture(packageName: String, activityClass: String?) {
        val runtime = CastRuntime.getInstance(applicationContext)
        if (!runtime.shizukuManager.isReadyForControl()) {
            runtime.diagnosticsLog.log("Capture", "Cannot start Shizuku single-app capture: Shizuku not ready")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        if (capturing.get()) {
            stopCaptureInternal()
        }

        val alignedW = (((requestedWidth.coerceIn(360, 1920) + 8) / 16) * 16).coerceAtLeast(368)
        val alignedH = (((requestedHeight.coerceIn(640, 2400) + 8) / 16) * 16).coerceAtLeast(640)
        streamWidth = alignedW
        streamHeight = alignedH
        currentCaptureDpi = if (maxOf(alignedW, alignedH) >= 1800) 420 else 320
        currentRotationDegrees = 0
        currentRotationEnum = CastProtocol.ROTATION_0
        streamCodec = CastProtocol.StreamCodecName.H264
        audioCapturing = false
        singleAppCaptureActive = true
        capturing.set(true)
        activeServiceInstance = this
        cachedCodecConfigPacket = null

        val createdDisplayId = synchronized(pipelineLock) {
            try {
                val encoder = configureH264EncoderWithFallback()
                val surface = encoder.createInputSurface()
                encoder.start()
                val dispId = runtime.shizukuManager.createVirtualDisplay(
                    name = "QuestLinkCast-SingleApp",
                    width = streamWidth,
                    height = streamHeight,
                    dpi = currentCaptureDpi,
                    surface = surface
                )
                if (dispId <= Display.DEFAULT_DISPLAY) {
                    try { encoder.stop() } catch (_: Exception) {}
                    try { encoder.release() } catch (_: Exception) {}
                    try { surface.release() } catch (_: Exception) {}
                    -1
                } else {
                    mediaCodec = encoder
                    inputSurface = surface
                    shizukuVirtualDisplayId = dispId
                    videoRunning.set(true)
                    captureThread = Thread({ drainH264Loop(encoder, runtime) }, "QuestCast-Shizuku-H264").apply {
                        isDaemon = true
                        start()
                    }
                    dispId
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start Shizuku single-app virtual display", e)
                runtime.diagnosticsLog.log("Capture", "Shizuku single-app VD error: ${e.message}")
                -1
            }
        }

        if (createdDisplayId <= Display.DEFAULT_DISPLAY) {
            capturing.set(false)
            singleAppCaptureActive = false
            if (activeServiceInstance === this) activeServiceInstance = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        runtime.activeControlDisplayId = createdDisplayId
        runtime.updateDisplayGeometry(streamWidth, streamHeight, 0)
        val initialKbps = (streamBitrate / 1000).coerceAtLeast(1500)
        runtime.adaptiveBitrate.reset(initialKbps)
        runtime.updateStreamingState(
            streaming = true,
            codec = streamCodec,
            width = streamWidth,
            height = streamHeight,
            fps = streamFps,
            audioActive = false,
            bitrateKbps = initialKbps,
            encoderName = activeEncoderName,
            publisherTargetName = targetName
        )

        lastObservedControlChannel = runtime.activeControlChannel()
        mainHandler.removeCallbacks(controlChannelMonitorRunnable)
        mainHandler.postDelayed(controlChannelMonitorRunnable, CONTROL_CHANNEL_MONITOR_INTERVAL_MS)

        Thread({
            val launched = runtime.shizukuManager.launchAppOnDisplay(packageName, activityClass, createdDisplayId)
            runtime.diagnosticsLog.log(
                "Capture",
                "Shizuku single-app VD #$createdDisplayId (${streamWidth}x${streamHeight}@${currentCaptureDpi}dpi) launch $packageName ok=$launched"
            )
        }, "QuestCast-Shizuku-Launch").apply {
            isDaemon = true
            start()
        }
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        stopCaptureInternal()
        val runtime = CastRuntime.getInstance(applicationContext)

        val projManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projManager.getMediaProjection(resultCode, data) ?: run {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        mediaProjection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopCaptureInternal()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                if (width > 0 && height > 0) {
                    singleAppCaptureActive = true
                    Log.i(TAG, "MediaProjection onCapturedContentResize (single-app): ${width}x${height}")
                    runtime.diagnosticsLog.log("Capture", "Single-app onCapturedContentResize: ${width}x${height}")
                    mainHandler.post {
                        rebuildVideoPipelineIfActive(width, height, isSingleAppResize = true)
                    }
                }
            }
        }, mainHandler)

        capturing.set(true)
        singleAppCaptureActive = false
        publisherUntrusted = false
        cachedCodecConfigPacket = null
        activeServiceInstance = this

        // Resolve real screen bounds & rotation preserving actual device aspect ratio
        val (rawW, rawH, rotDeg) = readLiveDisplayMetrics()
        lastRawScreenWidth = rawW
        lastRawScreenHeight = rawH
        currentRotationDegrees = rotDeg
        currentRotationEnum = MediaFrameCodec.degreesToRotationEnum(rotDeg)
        val (alignedW, alignedH) = computeAspectPreservingSize(rawW, rawH, requestedWidth, requestedHeight)
        streamWidth = alignedW
        streamHeight = alignedH
        currentCaptureDpi = computeScaledDpi(
            baseDpi = resources.displayMetrics.densityDpi,
            windowW = rawW,
            windowH = rawH,
            targetW = streamWidth,
            targetH = streamHeight
        )
        runtime.updateDisplayGeometry(rawW, rawH, rotDeg)

        registerDisplayChangeListener()

        val initialKbps = (streamBitrate / 1000).coerceAtLeast(1500)
        runtime.adaptiveBitrate.reset(initialKbps)

        audioCapturing = if (audioEnabled) {
            startAudioPlaybackCapture(projection, runtime)
        } else {
            false
        }

        synchronized(pipelineLock) {
            startVideoPipelineLocked(projection, runtime)
        }

        val encLog = "Started capture: ${streamWidth}x${streamHeight} @ ${streamFps}fps, ${initialKbps}kbps, codec=$streamCodec, encoder=$activeEncoderName, dpi=$currentCaptureDpi, target=${targetIp.ifBlank { "local-only" }}"
        Log.i(TAG, encLog)
        runtime.diagnosticsLog.log("Capture", encLog)

        runtime.updateStreamingState(
            streaming = true,
            codec = streamCodec,
            width = streamWidth,
            height = streamHeight,
            fps = streamFps,
            audioActive = audioCapturing,
            bitrateKbps = initialKbps,
            encoderName = activeEncoderName,
            publisherTargetName = targetName
        )

        // Actively connect to remote PC / TV / peer as PUBLISHER when a target is selected
        if (targetIp.isNotBlank()) {
            connectPublisherAsync(runtime, forceRefresh = false)
        }

        lastObservedControlChannel = runtime.activeControlChannel()
        mainHandler.removeCallbacks(controlChannelMonitorRunnable)
        mainHandler.postDelayed(controlChannelMonitorRunnable, CONTROL_CHANNEL_MONITOR_INTERVAL_MS)
    }

    private fun connectPublisherAsync(runtime: CastRuntime, forceRefresh: Boolean) {
        if (!capturing.get() || targetIp.isBlank() || publisherUntrusted) return
        if (!publisherConnecting.compareAndSet(false, true)) return

        val ipSnapshot = targetIp
        val portSnapshot = targetPort
        val peerLookup = targetDeviceId.ifBlank { ipSnapshot }
        val nameSnapshot = targetName.ifBlank { ipSnapshot }

        Thread({
            try {
                runtime.diagnosticsLog.log(
                    "Publisher",
                    "Connecting publisher WS to $nameSnapshot ($ipSnapshot:$portSnapshot, forceRefresh=$forceRefresh)"
                )
                val tokenResult = runtime.peerSessionManager.ensureValidToken(
                    peerIdOrIp = peerLookup,
                    port = portSnapshot,
                    forceRefresh = forceRefresh,
                    currentIp = ipSnapshot
                )
                if (!capturing.get()) return@Thread

                when (tokenResult) {
                    is PeerTokenResult.Ready -> {
                        val token = tokenResult.token
                        val resolvedPeerId = tokenResult.peer.peerDeviceId.ifBlank { targetDeviceId }
                        targetAllowControl = resolvePublisherInboundAllowControl(
                            trustedDevicesStore = runtime.trustedDevicesStore,
                            peerDeviceId = resolvedPeerId,
                            peerIp = ipSnapshot,
                            fallbackOutboundAllowControl = tokenResult.peer.allowControl
                        )
                        runtime.diagnosticsLog.log(
                            "Publisher",
                            "Resolved inbound control permission for ${resolvedPeerId.ifBlank { ipSnapshot }}: allowControl=$targetAllowControl (outboundAllowControl=${tokenResult.peer.allowControl})"
                        )
                        val client = CastWsClient(object : CastWsClientListener {
                            override fun onConnected() {
                                runtime.diagnosticsLog.log("Publisher", "WS connected to $ipSnapshot:$portSnapshot; sending AUTH")
                                publisherWsClient?.sendAuth(token)
                            }

                            override fun onDisconnected(reason: String) {
                                publisherAuthenticated.set(false)
                                publisherStreamStarted.set(false)
                                runtime.diagnosticsLog.log("Publisher", "WS disconnected from $ipSnapshot:$portSnapshot: $reason")
                                if (capturing.get() && !publisherUntrusted) {
                                    mainHandler.removeCallbacks(publisherReconnectRunnable)
                                    mainHandler.postDelayed(publisherReconnectRunnable, PUBLISHER_RECONNECT_DELAY_MS)
                                }
                            }

                            override fun onTextEnvelope(envelope: WsEnvelope) {
                                handlePublisherTextEnvelope(runtime, envelope)
                            }

                            override fun onMediaFrame(frame: MediaFrame) {
                                // Publisher does not decode inbound frames
                            }
                        })
                        synchronized(publisherLock) {
                            publisherWsClient?.disconnect()
                            publisherWsClient = client
                            publisherAuthenticated.set(false)
                            publisherStreamStarted.set(false)
                        }
                        client.sessionToken = token
                        client.connect(ipSnapshot, portSnapshot)
                    }

                    is PeerTokenResult.RequiresPairing -> {
                        runtime.diagnosticsLog.log("Publisher", "Publisher requires pairing (${tokenResult.reason}, untrusted=${tokenResult.untrusted})")
                        if (tokenResult.untrusted) {
                            publisherUntrusted = true
                        }
                    }

                    is PeerTokenResult.NetworkError -> {
                        runtime.diagnosticsLog.log("Publisher", "Publisher auth network error: ${tokenResult.message}; retrying")
                        if (capturing.get()) {
                            mainHandler.removeCallbacks(publisherReconnectRunnable)
                            mainHandler.postDelayed(publisherReconnectRunnable, PUBLISHER_RECONNECT_DELAY_MS)
                        }
                    }
                }
            } finally {
                publisherConnecting.set(false)
            }
        }, "QuestCast-Publisher-Connect").apply {
            isDaemon = true
            start()
        }
    }

    private fun handlePublisherTextEnvelope(runtime: CastRuntime, envelope: WsEnvelope) {
        when (envelope.type) {
            CastProtocol.MsgType.AUTH_OK -> {
                publisherAuthenticated.set(true)
                val startPayload = buildPublisherStreamStartPayload(runtime)
                val sent = publisherWsClient?.sendStreamStart(startPayload) == true
                if (sent) {
                    publisherStreamStarted.set(true)
                    runtime.diagnosticsLog.log(
                        "Publisher",
                        "STREAM_START sent as PUBLISHER (${streamWidth}x${streamHeight}@${streamFps}fps, ${streamBitrate / 1000}kbps, codec=$streamCodec, encoder=$activeEncoderName)"
                    )
                    // Immediately push cached SPS/PPS + request IDR so PC renders first frame instantly
                    cachedCodecConfigPacket?.let { cfg ->
                        publisherWsClient?.sendBinaryFrame(cfg)
                    }
                    requestSyncFrame()
                }
            }

            CastProtocol.MsgType.AUTH_FAIL -> {
                publisherAuthenticated.set(false)
                publisherStreamStarted.set(false)
                val err = envelope.payload.optString("error", "AUTH_FAIL")
                runtime.diagnosticsLog.log("Publisher", "Publisher AUTH_FAIL ($err); refreshing token via auth-device")
                val peerKey = targetDeviceId.ifBlank { targetIp }
                runtime.peerSessionManager.invalidateSessionToken(peerKey)
                disconnectPublisherLocked()
                if (capturing.get() && !publisherUntrusted) {
                    connectPublisherAsync(runtime, forceRefresh = true)
                }
            }

            CastProtocol.MsgType.REQUEST_KEYFRAME -> {
                cachedCodecConfigPacket?.let { cfg ->
                    publisherWsClient?.sendBinaryFrame(cfg)
                }
                requestSyncFrame()
            }

            CastProtocol.MsgType.STREAM_ADJUST -> {
                val adjust = StreamAdjustPayload.fromJson(envelope.payload)
                updateVideoBitrateKbps(adjust.targetBitrateKbps)
            }

            CastProtocol.MsgType.CONTROL_INPUT -> {
                val input = ControlInputPayload.fromJson(envelope.payload)
                val result = runtime.controlDispatcher.dispatchFromTrustedPublisher(
                    payload = input,
                    allowControl = targetAllowControl
                )
                if (!result.ok) {
                    publisherWsClient?.sendEnvelope(
                        WsEnvelope(
                            type = CastProtocol.MsgType.ERROR,
                            requestId = envelope.requestId,
                            token = publisherWsClient?.sessionToken,
                            payload = JSONObject().apply {
                                put("message", result.message)
                                if (result.code.isNotBlank()) put("code", result.code)
                            }
                        )
                    )
                }
            }

            CastProtocol.MsgType.PING -> {
                publisherWsClient?.sendPong(envelope.requestId, envelope.payload)
            }
        }
    }

    private fun buildPublisherStreamStartPayload(runtime: CastRuntime): StreamStartPayload {
        return StreamStartPayload(
            role = CastProtocol.StreamRole.PUBLISHER,
            codec = streamCodec,
            width = streamWidth,
            height = streamHeight,
            fps = streamFps,
            bitrateKbps = (streamBitrate / 1000).coerceAtLeast(1500),
            audio = audioCapturing,
            displayMode = if (singleAppCaptureActive) {
                CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP
            } else {
                CastProtocol.DisplayMode.MIRROR
            },
            sourceDeviceName = runtime.localProfile.deviceName,
            encoderName = activeEncoderName,
            controlEnabled = runtime.safetyGuard.isControlEnabled(),
            accessibilityActive = CastAccessibilityService.isRunning(),
            controlChannel = runtime.activeControlChannel()
        )
    }

    private fun buildLiveStatusPayload(runtime: CastRuntime): JSONObject {
        return runtime.buildLocalInfoJson().apply {
            put("streaming", capturing.get())
            put("codec", streamCodec)
            put("width", streamWidth)
            put("height", streamHeight)
            put("fps", streamFps)
            put("bitrateKbps", (streamBitrate / 1000).coerceAtLeast(1500))
            put("audioSync", audioCapturing)
            put("encoderName", activeEncoderName)
            put("sourceDeviceName", runtime.localProfile.deviceName)
            put("controlEnabled", runtime.safetyGuard.isControlEnabled())
            put("accessibilityActive", CastAccessibilityService.isRunning())
            put("controlChannel", runtime.activeControlChannel())
        }
    }

    fun broadcastStatusToPublisher() {
        if (!capturing.get() || !publisherAuthenticated.get()) return
        val client = publisherWsClient ?: return
        val runtime = CastRuntime.getInstance(applicationContext)
        val payload = buildLiveStatusPayload(runtime)
        Thread {
            client.sendEnvelope(
                WsEnvelope(
                    type = CastProtocol.MsgType.STATUS_UPDATE,
                    token = client.sessionToken,
                    payload = payload
                )
            )
        }.start()
    }

    private fun emitMediaFrame(runtime: CastRuntime, packet: ByteArray, isCodecConfig: Boolean = false) {
        if (isCodecConfig) {
            cachedCodecConfigPacket = packet.copyOf()
        }
        runtime.httpServer.broadcastMediaFrame(packet)
        if (publisherStreamStarted.get()) {
            publisherWsClient?.sendBinaryFrame(packet)
        }
    }

    private fun disconnectPublisherLocked() {
        mainHandler.removeCallbacks(publisherReconnectRunnable)
        val client: CastWsClient?
        synchronized(publisherLock) {
            client = publisherWsClient
            publisherWsClient = null
            publisherAuthenticated.set(false)
            publisherStreamStarted.set(false)
        }
        if (client != null) {
            try {
                if (client.isConnected()) {
                    client.sendStreamStop()
                    Thread.sleep(40L)
                }
            } catch (_: Exception) {
            }
            try {
                client.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun readLiveDisplayMetrics(): Triple<Int, Int, Int> {
        var rawW = requestedWidth
        var rawH = requestedHeight
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (wm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val bounds = wm.maximumWindowMetrics.bounds
                    if (bounds.width() > 0 && bounds.height() > 0) {
                        rawW = bounds.width()
                        rawH = bounds.height()
                    }
                } else {
                    val dm = DisplayMetrics()
                    @Suppress("DEPRECATION")
                    wm.defaultDisplay?.getRealMetrics(dm)
                    if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                        rawW = dm.widthPixels
                        rawH = dm.heightPixels
                    }
                }
            }
        } catch (_: Exception) {
            val dm = resources.displayMetrics
            if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                rawW = dm.widthPixels
                rawH = dm.heightPixels
            }
        }

        val dmService = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = dmService?.getDisplay(Display.DEFAULT_DISPLAY)
        val rotDeg = surfaceRotationToDegrees(display?.rotation ?: Surface.ROTATION_0)
        return Triple(rawW, rawH, rotDeg)
    }

    private fun registerDisplayChangeListener() {
        unregisterDisplayChangeListener()
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY || !capturing.get()) return
                val (rawW, rawH, rotDeg) = readLiveDisplayMetrics()
                if (rawW != lastRawScreenWidth || rawH != lastRawScreenHeight || rotDeg != currentRotationDegrees) {
                    mainHandler.removeCallbacks(pendingRebuildRunnable)
                    mainHandler.postDelayed(pendingRebuildRunnable, 120L)
                }
            }
        }
        displayListener = listener
        dm.registerDisplayListener(listener, mainHandler)
    }

    private fun unregisterDisplayChangeListener() {
        mainHandler.removeCallbacks(pendingRebuildRunnable)
        val listener = displayListener
        displayListener = null
        if (listener != null) {
            try {
                val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                dm?.unregisterDisplayListener(listener)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Reconfigures ONLY the MediaCodec encoder (or ImageReader) and resizes the existing
     * VirtualDisplay in-place via `virtualDisplay.resize(...)` + `virtualDisplay.setSurface(...)`.
     * NEVER releases and recreates VirtualDisplay via `projection.createVirtualDisplay(...)`,
     * which throws SecurityException on Android 14 (targetSdk=34) single-app capture!
     */
    private fun rebuildVideoPipelineIfActive(
        overrideRawW: Int?,
        overrideRawH: Int?,
        isSingleAppResize: Boolean
    ) {
        if (!capturing.get()) return
        val projection = mediaProjection ?: return
        val runtime = CastRuntime.getInstance(applicationContext)

        val (liveW, liveH, rotDeg) = readLiveDisplayMetrics()
        val rawW = overrideRawW?.takeIf { it > 0 } ?: liveW
        val rawH = overrideRawH?.takeIf { it > 0 } ?: liveH

        val maxLongEdge = maxOf(requestedWidth, requestedHeight).coerceAtLeast(1280)
        val (newW, newH) = if (isSingleAppResize || singleAppCaptureActive) {
            computeSingleAppCaptureSize(rawW, rawH, maxLongEdge)
        } else {
            computeAspectPreservingSize(rawW, rawH, requestedWidth, requestedHeight)
        }
        val newDpi = computeScaledDpi(
            baseDpi = resources.displayMetrics.densityDpi,
            windowW = rawW,
            windowH = rawH,
            targetW = newW,
            targetH = newH
        )
        val newRotEnum = MediaFrameCodec.degreesToRotationEnum(rotDeg)

        val dimensionsChanged = (newW != streamWidth || newH != streamHeight || newDpi != currentCaptureDpi)
        val rotationChanged = (rotDeg != currentRotationDegrees)

        lastRawScreenWidth = rawW
        lastRawScreenHeight = rawH
        currentRotationDegrees = rotDeg
        currentRotationEnum = newRotEnum
        runtime.updateDisplayGeometry(rawW, rawH, rotDeg)

        if (!dimensionsChanged && !rotationChanged) return

        val resizeSummary = "In-place encoder rebuild (singleApp=${isSingleAppResize || singleAppCaptureActive}): " +
            "window=${rawW}x${rawH} -> ${newW}x${newH} @ ${streamFps}fps, dpi=$newDpi, bitrate=${streamBitrate / 1000}kbps, rot=${rotDeg}deg"
        Log.i(TAG, resizeSummary)
        runtime.diagnosticsLog.log("Capture", resizeSummary)

        synchronized(pipelineLock) {
            if (!capturing.get()) return
            // Keep VirtualDisplay alive! Stop only the encoder / ImageReader surface consumer.
            stopEncoderKeepVirtualDisplayLocked()
            streamWidth = newW
            streamHeight = newH
            currentCaptureDpi = newDpi
            cachedCodecConfigPacket = null
            runtime.httpServer.clearCachedFrames()
            startVideoPipelineLocked(projection, runtime)
        }

        val encInfo = "Active encoder after resize: ${streamWidth}x${streamHeight} @ ${streamFps}fps, ${streamBitrate / 1000}kbps, codec=$streamCodec, encoder=$activeEncoderName"
        Log.i(TAG, encInfo)
        runtime.diagnosticsLog.log("Capture", encInfo)

        runtime.updateStreamingState(
            streaming = true,
            codec = streamCodec,
            width = streamWidth,
            height = streamHeight,
            fps = streamFps,
            audioActive = audioCapturing,
            bitrateKbps = (streamBitrate / 1000).coerceAtLeast(1500),
            encoderName = activeEncoderName,
            publisherTargetName = targetName
        )
        broadcastStatusToPublisher()
    }

    private fun startVideoPipelineLocked(projection: MediaProjection, runtime: CastRuntime) {
        videoRunning.set(true)
        if (streamCodec == CastProtocol.StreamCodecName.JPEG) {
            startJpegCaptureLocked(projection, runtime)
        } else {
            startH264CaptureLocked(projection, runtime)
        }
    }

    /**
     * Stops encoder/ImageReader and detaches surface from VirtualDisplay while keeping
     * the VirtualDisplay instance alive so Android 14 `resize() + setSurface()` succeeds.
     */
    private fun stopEncoderKeepVirtualDisplayLocked() {
        videoRunning.set(false)

        try {
            virtualDisplay?.setSurface(null)
        } catch (_: Exception) {
        }

        val encThread = captureThread
        captureThread = null
        if (encThread != null && Thread.currentThread() !== encThread) {
            try {
                encThread.join(THREAD_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
            }
            if (encThread.isAlive) {
                try {
                    encThread.interrupt()
                    encThread.join(300L)
                } catch (_: Exception) {
                }
            }
        }

        try {
            mediaCodec?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaCodec?.release()
        } catch (_: Exception) {
        }
        mediaCodec = null

        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }
        inputSurface = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            imageHandlerThread?.quitSafely()
        } catch (_: Exception) {
        }
        imageHandlerThread = null
    }

    private fun stopVideoPipelineLocked() {
        stopEncoderKeepVirtualDisplayLocked()
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null
    }

    private fun attachOrCreateVirtualDisplayLocked(
        projection: MediaProjection,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        handler: Handler?
    ) {
        val existing = virtualDisplay
        if (existing != null) {
            existing.resize(width, height, dpi)
            existing.setSurface(surface)
        } else {
            virtualDisplay = projection.createVirtualDisplay(
                name,
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                handler
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioPlaybackCapture(projection: MediaProjection, runtime: CastRuntime): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Log.i(TAG, "AudioPlaybackCapture requires Android 10+; continuing video-only")
            return false
        }
        val hasPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            Log.w(TAG, "RECORD_AUDIO permission not granted; continuing video-only capture")
            return false
        }

        return try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(CastProtocol.AUDIO_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                CastProtocol.AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(CastProtocol.AUDIO_FRAME_BYTES * 2)

            val record = AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(maxOf(minBuf, CastProtocol.AUDIO_FRAME_BYTES * 4))
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "AudioRecord failed to initialize; continuing video-only")
                record.release()
                return false
            }

            record.startRecording()
            audioRecord = record
            audioCaptureThread = Thread({ drainAudioLoop(record, runtime) }, "QuestCast-Audio-Capture").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "AudioPlaybackCapture started (48kHz Stereo PCM_S16LE 20ms frames)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "AudioPlaybackCapture unavailable (${e.message}); continuing video-only")
            stopAudioCaptureInternal()
            false
        }
    }

    private fun drainAudioLoop(record: AudioRecord, runtime: CastRuntime) {
        val pcmBuf = ByteArray(CastProtocol.AUDIO_FRAME_BYTES)
        val sampleRateEncoded = CastProtocol.AUDIO_SAMPLE_RATE / 100 // 48000 -> 480
        while (capturing.get() && audioCapturing) {
            val read = try {
                record.read(pcmBuf, 0, pcmBuf.size, AudioRecord.READ_BLOCKING)
            } catch (_: Exception) {
                break
            }
            if (read <= 0) {
                if (read < 0) break
                continue
            }
            if (!capturing.get()) break
            val packet = MediaFrameCodec.encode(
                frameType = CastProtocol.FRAME_TYPE_AUDIO,
                codec = CastProtocol.CODEC_PCM_S16LE,
                flags = 0,
                rotationEnum = CastProtocol.ROTATION_0,
                timestampUs = SystemClock.elapsedRealtimeNanos() / 1000L,
                width = sampleRateEncoded,
                height = CastProtocol.AUDIO_CHANNELS,
                payload = pcmBuf,
                payloadOffset = 0,
                payloadLength = read
            )
            emitMediaFrame(runtime, packet, isCodecConfig = false)
        }
    }

    private fun buildH264MediaFormat(bitrateMode: Int?): MediaFormat {
        return MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, streamWidth, streamHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, streamBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, streamFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L) // 100ms static screen refresh
            setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime priority
            if (bitrateMode != null) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }
    }

    private fun configureH264EncoderWithFallback(): MediaCodec {
        val modes = listOf(
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            null
        )
        var lastError: Exception? = null
        for (mode in modes) {
            var encoder: MediaCodec? = null
            try {
                encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                val fmt = buildH264MediaFormat(mode)
                encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                activeEncoderName = try {
                    encoder.name
                } catch (_: Exception) {
                    "MediaCodec-H264"
                }
                return encoder
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "H.264 configure failed for bitrateMode=$mode (${e.message}), trying fallback")
                try {
                    encoder?.release()
                } catch (_: Exception) {
                }
            }
        }
        throw lastError ?: IllegalStateException("Failed to configure H.264 encoder")
    }

    private fun startH264CaptureLocked(projection: MediaProjection, runtime: CastRuntime) {
        try {
            val encoder = configureH264EncoderWithFallback()
            val surface = encoder.createInputSurface()
            encoder.start()

            mediaCodec = encoder
            inputSurface = surface

            attachOrCreateVirtualDisplayLocked(
                projection = projection,
                name = "QuestLinkCast-H264",
                width = streamWidth,
                height = streamHeight,
                dpi = currentCaptureDpi,
                surface = surface,
                handler = null
            )

            captureThread = Thread({ drainH264Loop(encoder, runtime) }, "QuestCast-H264-Encoder").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            Log.e(TAG, "H.264 encoder failed, falling back to JPEG", e)
            runtime.diagnosticsLog.log("Capture", "H.264 encoder failed (${e.message}), falling back to JPEG")
            streamCodec = CastProtocol.StreamCodecName.JPEG
            activeEncoderName = "Software-JPEG"
            runtime.updateStreamingState(
                streaming = true,
                codec = streamCodec,
                width = streamWidth,
                height = streamHeight,
                fps = streamFps,
                audioActive = audioCapturing,
                bitrateKbps = streamBitrate / 1000,
                encoderName = activeEncoderName,
                publisherTargetName = targetName
            )
            startJpegCaptureLocked(projection, runtime)
        }
    }

    private fun drainH264Loop(encoder: MediaCodec, runtime: CastRuntime) {
        val info = MediaCodec.BufferInfo()
        val widthSnapshot = streamWidth
        val heightSnapshot = streamHeight

        while (capturing.get() && videoRunning.get()) {
            val outIndex = try {
                encoder.dequeueOutputBuffer(info, 25_000L)
            } catch (_: Exception) {
                break
            }

            if (outIndex >= 0) {
                try {
                    val outBuf = encoder.getOutputBuffer(outIndex)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        outBuf.get(bytes)

                        var flags = 0
                        val isCodecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if ((info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                            flags = flags or CastProtocol.FLAG_KEYFRAME
                        }
                        if (isCodecConfig) {
                            flags = flags or CastProtocol.FLAG_CODEC_CONFIG
                        }

                        val packet = MediaFrameCodec.encode(
                            frameType = CastProtocol.FRAME_TYPE_VIDEO,
                            codec = CastProtocol.CODEC_H264,
                            flags = flags,
                            rotationEnum = currentRotationEnum,
                            timestampUs = info.presentationTimeUs,
                            width = widthSnapshot,
                            height = heightSnapshot,
                            payload = bytes
                        )
                        emitMediaFrame(runtime, packet, isCodecConfig = isCodecConfig)
                    }
                } finally {
                    try {
                        encoder.releaseOutputBuffer(outIndex, false)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun startJpegCaptureLocked(projection: MediaProjection, runtime: CastRuntime) {
        activeEncoderName = "Software-JPEG"
        val widthSnapshot = streamWidth
        val heightSnapshot = streamHeight
        val reader = ImageReader.newInstance(widthSnapshot, heightSnapshot, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        val handlerThread = HandlerThread("QuestCast-JPEG-Capture").apply { start() }
        imageHandlerThread = handlerThread
        val handler = Handler(handlerThread.looper)

        val minIntervalMs = (1000L / streamFps.coerceIn(5, 30)).coerceAtLeast(33L)
        var lastSentMs = 0L
        val jpegOut = ByteArrayOutputStream(65536)

        reader.setOnImageAvailableListener({ r ->
            if (!capturing.get() || !videoRunning.get()) return@setOnImageAvailableListener
            val image = try {
                r.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener

            try {
                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs - lastSentMs < minIntervalMs) return@setOnImageAvailableListener
                lastSentMs = nowMs

                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * widthSnapshot
                val bitmapWidth = widthSnapshot + rowPadding / pixelStride

                val rawBitmap = Bitmap.createBitmap(bitmapWidth, heightSnapshot, Bitmap.Config.ARGB_8888)
                rawBitmap.copyPixelsFromBuffer(buffer)
                val finalBitmap = if (bitmapWidth != widthSnapshot) {
                    Bitmap.createBitmap(rawBitmap, 0, 0, widthSnapshot, heightSnapshot).also {
                        rawBitmap.recycle()
                    }
                } else {
                    rawBitmap
                }

                jpegOut.reset()
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, 82, jpegOut)
                finalBitmap.recycle()

                val packet = MediaFrameCodec.encode(
                    frameType = CastProtocol.FRAME_TYPE_VIDEO,
                    codec = CastProtocol.CODEC_JPEG,
                    flags = CastProtocol.FLAG_KEYFRAME,
                    rotationEnum = currentRotationEnum,
                    timestampUs = nowMs * 1000L,
                    width = widthSnapshot,
                    height = heightSnapshot,
                    payload = jpegOut.toByteArray()
                )
                emitMediaFrame(runtime, packet, isCodecConfig = false)
            } catch (e: Exception) {
                Log.w(TAG, "JPEG frame encode error: ${e.message}")
            } finally {
                image.close()
            }
        }, handler)

        attachOrCreateVirtualDisplayLocked(
            projection = projection,
            name = "QuestLinkCast-JPEG",
            width = widthSnapshot,
            height = heightSnapshot,
            dpi = currentCaptureDpi,
            surface = reader.surface,
            handler = handler
        )
    }

    fun requestSyncFrame() {
        val codec = mediaCodec ?: return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            codec.setParameters(params)
        } catch (_: Exception) {
        }
    }

    fun updateVideoBitrateKbps(targetBitrateKbps: Int) {
        val clamped = targetBitrateKbps.coerceIn(1500, 12000)
        streamBitrate = clamped * 1000
        val codec = mediaCodec
        if (codec != null) {
            try {
                val params = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped * 1000)
                }
                codec.setParameters(params)
                Log.i(TAG, "Adaptive bitrate applied to encoder: $clamped kbps")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to update encoder bitrate: ${e.message}")
            }
        }
        CastRuntime.getInstance(applicationContext).updateActiveBitrateKbps(clamped)
    }

    private fun stopAudioCaptureInternal() {
        audioCapturing = false
        val record = audioRecord
        val thread = audioCaptureThread
        audioCaptureThread = null

        // Unblock READ_BLOCKING gently and join thread BEFORE calling record.release()
        if (thread != null && Thread.currentThread() !== thread) {
            try {
                thread.join(300L)
            } catch (_: InterruptedException) {
            }
            if (thread.isAlive) {
                try {
                    record?.stop()
                } catch (_: Exception) {
                }
                try {
                    thread.join(1_200L)
                } catch (_: InterruptedException) {
                }
            }
            if (thread.isAlive) {
                try {
                    thread.interrupt()
                } catch (_: Exception) {
                }
            }
        }

        audioRecord = null
        if (record != null) {
            try {
                record.stop()
            } catch (_: Exception) {
            }
            try {
                record.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun stopCaptureInternal() {
        if (!capturing.compareAndSet(true, false)) return
        if (activeServiceInstance === this) {
            activeServiceInstance = null
        }

        val runtime = CastRuntime.getInstance(applicationContext)
        runtime.diagnosticsLog.log("Capture", "Stopping capture (target=${targetIp.ifBlank { "local-only" }})")

        mainHandler.removeCallbacks(controlChannelMonitorRunnable)
        lastObservedControlChannel = null
        unregisterDisplayChangeListener()
        disconnectPublisherLocked()
        stopAudioCaptureInternal()

        synchronized(pipelineLock) {
            stopVideoPipelineLocked()
        }

        val activeShizukuVd = shizukuVirtualDisplayId
        if (activeShizukuVd > Display.DEFAULT_DISPLAY) {
            shizukuVirtualDisplayId = Display.DEFAULT_DISPLAY
            runtime.shizukuManager.releaseVirtualDisplay(activeShizukuVd)
        }
        runtime.activeControlDisplayId = Display.DEFAULT_DISPLAY

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
        cachedCodecConfigPacket = null
        singleAppCaptureActive = false

        runtime.clearLiveDisplayGeometry()
        runtime.httpServer.clearCachedFrames()
        runtime.updateStreamingState(
            streaming = false,
            codec = streamCodec,
            width = streamWidth,
            height = streamHeight,
            fps = streamFps,
            audioActive = false,
            bitrateKbps = streamBitrate / 1000,
            encoderName = "",
            publisherTargetName = ""
        )
    }

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "questlinkcast_capture"
        private const val NOTIFICATION_ID = 18765
        private const val THREAD_JOIN_TIMEOUT_MS = 1_500L
        private const val PUBLISHER_RECONNECT_DELAY_MS = 1_500L
        private const val CONTROL_CHANNEL_MONITOR_INTERVAL_MS = 1_500L

        const val ACTION_START = "com.questcast.app.action.START_CAPTURE"
        const val ACTION_START_SHIZUKU_SINGLE_APP = "com.questcast.app.action.START_SHIZUKU_SINGLE_APP"
        const val ACTION_STOP = "com.questcast.app.action.STOP_CAPTURE"
        const val EXTRA_SINGLE_APP_PACKAGE = "single_app_package"
        const val EXTRA_SINGLE_APP_ACTIVITY = "single_app_activity"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA_INTENT = "data_intent"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_CODEC = "codec"
        const val EXTRA_AUDIO_ENABLED = "audio_enabled"
        const val EXTRA_TARGET_IP = "target_ip"
        const val EXTRA_TARGET_PORT = "target_port"
        const val EXTRA_TARGET_DEVICE_ID = "target_device_id"
        const val EXTRA_TARGET_NAME = "target_name"

        @Volatile
        private var activeServiceInstance: ScreenCaptureService? = null

        fun surfaceRotationToDegrees(surfaceRotation: Int): Int = when (surfaceRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

        /**
         * Scales full-screen display bounds to fit within the requested preset envelope while
         * preserving exact device aspect ratio and rounding both dimensions to multiples of 16.
         */
        fun computeAspectPreservingSize(
            rawWidth: Int,
            rawHeight: Int,
            presetWidth: Int,
            presetHeight: Int
        ): Pair<Int, Int> {
            val srcW = rawWidth.coerceAtLeast(320)
            val srcH = rawHeight.coerceAtLeast(240)
            val maxLong = maxOf(presetWidth, presetHeight).coerceAtLeast(320)
            val maxShort = minOf(presetWidth, presetHeight).coerceAtLeast(240)

            val srcLong = maxOf(srcW, srcH)
            val srcShort = minOf(srcW, srcH)
            val scale = minOf(
                1.0,
                maxLong.toDouble() / srcLong.toDouble(),
                maxShort.toDouble() / srcShort.toDouble()
            )
            val scaledW = (srcW * scale).toInt()
            val scaledH = (srcH * scale).toInt()
            val alignedW = (((scaledW + 8) / 16) * 16).coerceAtLeast(240)
            val alignedH = (((scaledH + 8) / 16) * 16).coerceAtLeast(240)
            return alignedW to alignedH
        }

        /**
         * Computes crisp 16-aligned capture dimensions for Android 14 single-app projection:
         * preserves the exact window aspect ratio and ensures the long edge matches [maxLongEdge]
         * (e.g. 1920 for HD/Ultra, 1280 for Smooth) — upscaling small reported app windows or
         * keeping native pixels instead of shrinking single-app windows to blurry tiny sizes.
         */
        fun computeSingleAppCaptureSize(
            windowW: Int,
            windowH: Int,
            maxLongEdge: Int
        ): Pair<Int, Int> {
            val srcW = windowW.coerceAtLeast(16)
            val srcH = windowH.coerceAtLeast(16)
            val targetLong = ((((maxLongEdge.coerceAtLeast(320)) + 8) / 16) * 16).coerceAtLeast(320)
            val srcLong = maxOf(srcW, srcH)
            val scale = targetLong.toDouble() / srcLong.toDouble()
            val rawTargetW = (srcW * scale).toInt()
            val rawTargetH = (srcH * scale).toInt()
            var alignedW = (((rawTargetW + 8) / 16) * 16).coerceAtLeast(240)
            var alignedH = (((rawTargetH + 8) / 16) * 16).coerceAtLeast(240)
            if (srcW >= srcH) {
                alignedW = targetLong
            } else {
                alignedH = targetLong
            }
            return alignedW to alignedH
        }

        /**
         * Computes proportionally scaled virtual display DPI so text and UI controls inside a
         * resized single-app VirtualDisplay remain sharp and properly scaled.
         */
        fun computeScaledDpi(
            baseDpi: Int,
            windowW: Int,
            windowH: Int,
            targetW: Int,
            targetH: Int
        ): Int {
            val srcLong = maxOf(1, maxOf(windowW, windowH))
            val targetLong = maxOf(1, maxOf(targetW, targetH))
            val safeBase = baseDpi.coerceIn(120, 640)
            return ((safeBase.toLong() * targetLong.toLong()) / srcLong.toLong())
                .toInt()
                .coerceIn(120, 640)
        }

        fun requestKeyframeIfActive() {
            activeServiceInstance?.requestSyncFrame()
        }

        fun updateBitrateIfActive(targetBitrateKbps: Int) {
            activeServiceInstance?.updateVideoBitrateKbps(targetBitrateKbps)
        }

        fun broadcastStatusToPublisherIfActive() {
            activeServiceInstance?.broadcastStatusToPublisher()
        }

        fun activeShizukuVirtualDisplayId(): Int =
            activeServiceInstance?.shizukuVirtualDisplayId ?: Display.DEFAULT_DISPLAY

        fun startShizukuSingleApp(
            context: Context,
            packageName: String,
            activityClass: String?,
            width: Int = 720,
            height: Int = 1280,
            fps: Int = 30,
            bitrate: Int = 4_000_000
        ): com.questcast.app.handoff.SingleAppLaunchResult {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START_SHIZUKU_SINGLE_APP
                putExtra(EXTRA_SINGLE_APP_PACKAGE, packageName)
                if (!activityClass.isNullOrBlank()) {
                    putExtra(EXTRA_SINGLE_APP_ACTIVITY, activityClass)
                }
                putExtra(EXTRA_WIDTH, width)
                putExtra(EXTRA_HEIGHT, height)
                putExtra(EXTRA_FPS, fps)
                putExtra(EXTRA_BITRATE, bitrate)
                putExtra(EXTRA_CODEC, CastProtocol.StreamCodecName.H264)
                putExtra(EXTRA_AUDIO_ENABLED, false)
            }
            return try {
                androidx.core.content.ContextCompat.startForegroundService(context, intent)
                com.questcast.app.handoff.SingleAppLaunchResult(ok = true)
            } catch (e: Exception) {
                val isFgsBlocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is android.app.ForegroundServiceStartNotAllowedException
                val reason = if (isFgsBlocked || e is IllegalStateException) {
                    "对方 App 处于后台受系统限制，无法直接启动单应用投屏服务；请先在对方设备上打开星链投屏（或在设置中开启「后台接收服务」）后重试"
                } else {
                    "启动单应用投屏服务失败：${e.message ?: e.javaClass.simpleName}"
                }
                Log.w(TAG, "startShizukuSingleApp failed ($isFgsBlocked): ${e.message}")
                com.questcast.app.handoff.SingleAppLaunchResult(ok = false, errorMessage = reason)
            }
        }

        fun stopCapture(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        /**
         * Resolves whether the remote peer receiving our outgoing publisher stream is allowed
         * to send REMOTE_CONTROL input back to THIS device.
         *
         * Outgoing peer `allowControl` reflects the opposite direction (whether the remote peer
         * lets US control THEM). Inbound control permission lives in our own [TrustedDevicesStore].
         */
        fun resolvePublisherInboundAllowControl(
            trustedDevicesStore: com.questcast.app.data.TrustedDevicesStore,
            peerDeviceId: String,
            peerIp: String,
            fallbackOutboundAllowControl: Boolean
        ): Boolean {
            val trimmedId = peerDeviceId.trim()
            val inboundById = if (trimmedId.isNotEmpty()) trustedDevicesStore.findById(trimmedId) else null
            if (inboundById != null) {
                return inboundById.allowControl
            }
            val trimmedIp = peerIp.trim()
            if (trimmedIp.isNotEmpty()) {
                val inboundByIp = trustedDevicesStore.listAll().firstOrNull { it.lastIp == trimmedIp }
                if (inboundByIp != null) {
                    return inboundByIp.allowControl
                }
            }
            return fallbackOutboundAllowControl
        }
    }
}
