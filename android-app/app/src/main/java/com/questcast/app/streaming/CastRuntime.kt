package com.questcast.app.streaming

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import com.questcast.app.BuildConfig
import com.questcast.app.control.CastAccessibilityService
import com.questcast.app.control.ControlSafetyGuard
import com.questcast.app.control.DisplayGeometry
import com.questcast.app.control.RemoteControlDispatcher
import com.questcast.app.control.ShizukuControlManager
import com.questcast.app.data.AppSettingsStore
import com.questcast.app.data.EncryptedKeyValueStore
import com.questcast.app.data.PeerSessionManager
import com.questcast.app.data.PeerTokenResult
import com.questcast.app.data.SharedPreferencesKeyValueStore
import com.questcast.app.data.TrustedDevice
import com.questcast.app.data.TrustedDevicesStore
import com.questcast.app.data.TrustedOutgoingPeer
import com.questcast.app.diag.AppDiagnosticsLog
import com.questcast.app.discovery.DeviceProfileDetector
import com.questcast.app.discovery.LanDiscoveryEngine
import com.questcast.app.discovery.LocalDeviceProfile
import com.questcast.app.discovery.PeerInfo
import com.questcast.app.discovery.PeerRegistry
import com.questcast.app.handoff.AppHandoffManager
import com.questcast.app.handoff.FileTransferStore
import com.questcast.app.handoff.HandoffRouter
import com.questcast.app.handoff.InstalledAppCatalog
import com.questcast.app.protocol.AdaptiveBitrateController
import com.questcast.app.protocol.ApprovalDecision
import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.DiscoveryPacket
import com.questcast.app.protocol.PairingManager
import com.questcast.app.protocol.PendingPairRequest
import com.questcast.app.protocol.SessionInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

data class UnifiedTrustedDevice(
    val deviceId: String,
    val displayName: String,
    val deviceType: String,
    val ipAddress: String,
    val httpPort: Int,
    val isOnline: Boolean,
    val allowControl: Boolean,
    val hasInboundTrust: Boolean,
    val hasOutboundTrust: Boolean,
    val lastSeenMs: Long,
    val fingerprint: String = ""
)

class CastRuntime private constructor(private val appContext: Context) {

    val settingsStore = AppSettingsStore(
        store = SharedPreferencesKeyValueStore(
            appContext.getSharedPreferences("questcast_settings", Context.MODE_PRIVATE)
        ),
        defaultUpdateManifestUrl = BuildConfig.UPDATE_MANIFEST_URL
    )
    val trustedDevicesStore = TrustedDevicesStore(
        store = SharedPreferencesKeyValueStore(
            appContext.getSharedPreferences("questcast_trusted_devices", Context.MODE_PRIVATE)
        )
    )
    val diagnosticsLog = AppDiagnosticsLog()

    @Volatile
    var localProfile: LocalDeviceProfile = resolveLocalProfileWithSettings()
        private set

    val peerSessionManager = PeerSessionManager(
        store = EncryptedKeyValueStore(
            appContext.getSharedPreferences("questcast_peer_sessions", Context.MODE_PRIVATE)
        ),
        localDeviceIdProvider = { localProfile.deviceId },
        localDeviceNameProvider = { localProfile.deviceName },
        localDeviceTypeProvider = { localProfile.deviceType },
        onLog = { tag, msg -> diagnosticsLog.log(tag, msg) }
    )

    val pairingManager = PairingManager(
        requireApprovalHandler = true,
        trustedDevicesStore = trustedDevicesStore,
        localDeviceIdProvider = { localProfile.deviceId },
        localDeviceNameProvider = { localProfile.deviceName },
        localDeviceTypeProvider = { localProfile.deviceType }
    )
    val peerRegistry = PeerRegistry(selfDeviceId = localProfile.deviceId)
    val safetyGuard = ControlSafetyGuard(pairingManager)
    val shizukuManager = ShizukuControlManager(appContext)
    val appCatalog = InstalledAppCatalog(appContext)
    val handoffManager = AppHandoffManager(appContext)
    val handoffRouter = HandoffRouter(pairingManager, handoffManager)
    val fileTransferStore = FileTransferStore(File(appContext.filesDir, "handoff_files"))
    val adaptiveBitrate = AdaptiveBitrateController()

    @Volatile
    private var liveDisplayGeometry: DisplayGeometry? = null

    @Volatile
    var activeControlDisplayId: Int = Display.DEFAULT_DISPLAY

    val controlDispatcher = RemoteControlDispatcher(
        safetyGuard = safetyGuard,
        executorProvider = { CastAccessibilityService.getActiveInstance() },
        geometryProvider = { resolveLiveDisplayGeometry() },
        shizukuExecutorProvider = { shizukuManager.gestureExecutor },
        targetDisplayIdProvider = { activeControlDisplayId }
    )

    @Volatile
    var isStreaming: Boolean = false
        private set

    @Volatile
    var activeCodec: String = CastProtocol.StreamCodecName.H264
        private set

    @Volatile
    var activeEncoderName: String = ""
        private set

    @Volatile
    var activePublisherTargetName: String = ""
        private set

    @Volatile
    var streamWidth: Int = 1280
        private set

    @Volatile
    var streamHeight: Int = 720
        private set

    @Volatile
    var streamFps: Int = 30
        private set

    @Volatile
    var audioSyncActive: Boolean = false
        private set

    @Volatile
    var currentBitrateKbps: Int = AdaptiveBitrateController.DEFAULT_BITRATE_KBPS
        private set

    @Volatile
    var lastAbrReason: String = AdaptiveBitrateController.REASON_STABLE
        private set

    @Volatile
    var lastHandoffMessage: String = ""
        private set

    @Volatile
    var onControlAuthorizationNeeded: ((code: String, message: String) -> Unit)? = null

    @Volatile
    var onIncomingPublisherStarted: ((IncomingPublisherInfo) -> Unit)? = null

    private val lastControlPromptMs = AtomicLong(0L)
    private val stateListeners = CopyOnWriteArrayList<() -> Unit>()
    private val cachedWebHtml: String by lazy { loadWebConsoleAsset() }
    private val cachedHeroImage: ByteArray? by lazy { loadHeroImageAsset() }

    val httpServer: CastHttpServer = CastHttpServer(
        port = CastProtocol.DEFAULT_HTTP_PORT,
        pairingManager = pairingManager,
        peerRegistry = peerRegistry,
        controlDispatcher = controlDispatcher,
        handoffRouter = handoffRouter,
        webHtmlProvider = { cachedWebHtml },
        infoProvider = { buildLocalInfoJson() },
        appsProvider = { appCatalog.listLaunchableApps() },
        heroImageProvider = { cachedHeroImage },
        fileTransferStore = fileTransferStore,
        allowedHostsProvider = { resolveAllowedHosts() },
        isLocalCaptureActiveProvider = { isStreaming },
        aboutProvider = { buildAboutJson() },
        logsExportProvider = { exportDiagnosticsText() }
    )

    val discoveryEngine: LanDiscoveryEngine = LanDiscoveryEngine(
        peerRegistry = peerRegistry,
        discoveryPort = CastProtocol.DEFAULT_DISCOVERY_PORT,
        packetSupplier = { type -> buildDiscoveryPacket(type) },
        appContext = appContext
    )

    init {
        migrateLegacyPreferences()
        val savedSettings = settingsStore.load()
        activeCodec = savedSettings.codecMode
        safetyGuard.setControlEnabled(savedSettings.controlEnabled)
        diagnosticsLog.log(
            "Runtime",
            "Initialized v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) profile=${localProfile.deviceType}/${localProfile.deviceName} controlEnabled=${savedSettings.controlEnabled} channel=${activeControlChannel()} acc=${CastAccessibilityService.isRunning()}"
        )

        shizukuManager.onStateChanged = {
            onControlChannelChanged()
        }
        shizukuManager.startMonitoring()

        peerRegistry.addListener { peers ->
            peerSessionManager.syncDiscoveredPeers(peers)
        }

        pairingManager.onReciprocalTrustAccepted = { clientId, clientName, clientType, clientIp, clientPort, reciprocalSecret, allowControl ->
            if (clientIp.isNotBlank() && reciprocalSecret.isNotBlank()) {
                peerSessionManager.registerReciprocalOutgoingPeer(
                    peerDeviceId = clientId,
                    peerName = clientName,
                    peerType = clientType,
                    lastIp = clientIp,
                    httpPort = clientPort,
                    deviceSecret = reciprocalSecret,
                    allowControl = allowControl
                )
                diagnosticsLog.log("Trust", "Saved reciprocal outgoing trust for $clientName ($clientId @ $clientIp:$clientPort)")
                notifyStateChanged()
            }
        }
        peerSessionManager.onMutualTrustEstablished = { peerId, peerName, peerType, peerIp, reciprocalSecretHash, allowControl, nowMs ->
            pairingManager.registerReciprocalTrustedDevice(
                deviceId = peerId,
                deviceName = peerName,
                deviceType = peerType,
                lastIp = peerIp,
                deviceSecretHash = reciprocalSecretHash,
                allowControl = allowControl,
                nowMs = nowMs
            )
            diagnosticsLog.log("Trust", "Registered reciprocal inbound trust for $peerName ($peerId @ $peerIp)")
            notifyStateChanged()
        }

        httpServer.onLogEvent = { tag, msg ->
            diagnosticsLog.log(tag, msg)
        }
        httpServer.onIncomingPublisherStarted = { info ->
            diagnosticsLog.log(
                "Stream",
                "Incoming publisher ${info.sourceDeviceName} (${info.clientId}/${info.clientType} @ ${info.clientIp}, ${info.width}x${info.height}, ctrl=${info.controlEnabled}, acc=${info.accessibilityActive})"
            )
            onIncomingPublisherStarted?.invoke(info)
            notifyStateChanged()
        }
        httpServer.onAccessibilityEnableRequested = { requesterName ->
            diagnosticsLog.log("Control", "Posting accessibility enable notification requested by $requesterName")
            handoffManager.postEnableAccessibilityNotification(requesterName)
        }
        httpServer.onRequestKeyframe = {
            ScreenCaptureService.requestKeyframeIfActive()
        }
        httpServer.onClientCountChanged = {
            notifyStateChanged()
        }
        httpServer.onStreamMetrics = { metrics ->
            val decision = adaptiveBitrate.evaluate(metrics)
            lastAbrReason = decision.reason
            if (decision.changed) {
                currentBitrateKbps = decision.targetBitrateKbps
                ScreenCaptureService.updateBitrateIfActive(decision.targetBitrateKbps)
                notifyStateChanged()
                decision.toPayload()
            } else {
                null
            }
        }
        httpServer.onFileReceived = { entry ->
            val tag = if (entry.isApk) "APK" else "文件"
            val src = if (entry.sourceDevice.isNotBlank()) "（来自 ${entry.sourceDevice}）" else ""
            lastHandoffMessage = "收到$tag：${entry.fileName}$src"
            notifyStateChanged()
        }
        controlDispatcher.onControlAuditLog = { allowed, code, detail ->
            diagnosticsLog.log("Control", "allowed=$allowed code=$code detail=$detail")
        }
        controlDispatcher.onShizukuInjectionFailed = { reason ->
            shizukuManager.markInjectionFailed(reason)
        }
        controlDispatcher.onControlAuthorizationNeeded = { code, message ->
            val now = System.currentTimeMillis()
            val prev = lastControlPromptMs.get()
            if (now - prev >= CONTROL_PROMPT_THROTTLE_MS && lastControlPromptMs.compareAndSet(prev, now)) {
                diagnosticsLog.log("Control", "Prompting local control authorization: $code ($message)")
                onControlAuthorizationNeeded?.invoke(code, message)
            }
        }
        safetyGuard.onEmergencyStop = {
            // Emergency Stop stops active remote control and revokes REMOTE_CONTROL permission ONLY.
            // It MUST NOT wipe TrustedDevicesStore or PeerSessionManager long-term credentials!
            settingsStore.update { it.copy(controlEnabled = false) }
            diagnosticsLog.log("Security", "Emergency stop triggered: remote control disabled & REMOTE_CONTROL permission revoked")
            httpServer.broadcastStatusUpdate()
            ScreenCaptureService.broadcastStatusToPublisherIfActive()
            notifyStateChanged()
        }
        handoffManager.onHandoffReceived = { summary ->
            lastHandoffMessage = summary
            notifyStateChanged()
        }
        handoffManager.shizukuAvailableProvider = {
            shizukuManager.isReadyForControl()
        }
        handoffManager.shizukuSingleAppLauncher = { packageName, activityClass ->
            launchShizukuSingleAppVirtualDisplay(packageName, activityClass)
        }
    }

    fun startServices() {
        refreshNetworkProfile()
        httpServer.start()
        discoveryEngine.start()
        diagnosticsLog.log("Runtime", "Services started on ${localProfile.ipAddress}:${CastProtocol.DEFAULT_HTTP_PORT}")
        notifyStateChanged()
    }

    fun stopServices() {
        discoveryEngine.stop()
        httpServer.stop()
        diagnosticsLog.log("Runtime", "Services stopped")
        notifyStateChanged()
    }

    fun refreshNetworkProfile() {
        localProfile = resolveLocalProfileWithSettings()
        notifyStateChanged()
    }

    fun updateCustomDeviceName(newName: String) {
        val trimmed = newName.trim()
        settingsStore.update { it.copy(deviceName = trimmed) }
        if (trimmed.isNotEmpty()) {
            DeviceProfileDetector.setCustomDeviceName(appContext, trimmed)
        }
        localProfile = resolveLocalProfileWithSettings()
        diagnosticsLog.log("Settings", "Device name updated to ${localProfile.deviceName}")
        httpServer.broadcastStatusUpdate()
        notifyStateChanged()
    }

    private fun migrateLegacyPreferences() {
        if (!settingsStore.hasBackgroundReceiverKey()) {
            val legacyPrefs = appContext.getSharedPreferences("questcast_prefs", Context.MODE_PRIVATE)
            if (legacyPrefs.contains("allow_background_receiver")) {
                val legacyVal = legacyPrefs.getBoolean("allow_background_receiver", false)
                settingsStore.update { it.copy(backgroundReceiver = legacyVal) }
            }
        }
    }

    private fun resolveLocalProfileWithSettings(): LocalDeviceProfile {
        val base = DeviceProfileDetector.resolveLocalProfile(appContext)
        val customName = settingsStore.load().deviceName.trim()
        return if (customName.isNotEmpty()) {
            base.copy(deviceName = customName)
        } else {
            base
        }
    }

    fun addStateListener(listener: () -> Unit) {
        stateListeners.add(listener)
    }

    fun removeStateListener(listener: () -> Unit) {
        stateListeners.remove(listener)
    }

    fun updateStreamingState(
        streaming: Boolean,
        codec: String,
        width: Int,
        height: Int,
        fps: Int,
        audioActive: Boolean = false,
        bitrateKbps: Int = currentBitrateKbps,
        encoderName: String = activeEncoderName,
        publisherTargetName: String = activePublisherTargetName
    ) {
        val wasStreaming = isStreaming
        isStreaming = streaming
        activeCodec = codec
        streamWidth = width
        streamHeight = height
        streamFps = fps
        audioSyncActive = audioActive
        currentBitrateKbps = bitrateKbps
        activeEncoderName = if (streaming) encoderName else ""
        activePublisherTargetName = if (streaming) publisherTargetName else ""
        if (!streaming) {
            lastAbrReason = AdaptiveBitrateController.REASON_STABLE
        }
        if (wasStreaming && !streaming) {
            httpServer.broadcastStatusUpdate(
                streamEnded = true,
                endedDeviceName = localProfile.deviceName,
                extraMessage = "${localProfile.deviceName} 已结束投屏"
            )
        } else {
            httpServer.broadcastStatusUpdate()
        }
        notifyStateChanged()
    }

    fun updateActiveBitrateKbps(bitrateKbps: Int) {
        currentBitrateKbps = bitrateKbps
        notifyStateChanged()
    }

    fun updateDisplayGeometry(width: Int, height: Int, rotationDegrees: Int) {
        if (width > 0 && height > 0) {
            liveDisplayGeometry = DisplayGeometry(width = width, height = height, rotationDegrees = rotationDegrees)
        }
    }

    fun clearLiveDisplayGeometry() {
        liveDisplayGeometry = null
    }

    private fun resolveLiveDisplayGeometry(): DisplayGeometry {
        val currentLive = liveDisplayGeometry
        if (currentLive != null) {
            // On Quest 3, Service WindowManager maximumWindowMetrics can report VR compositor size (4128x2208)
            // while stream capture or 2D panel bounds differ; keep geometry aligned with captured stream aspect/bounds.
            if (localProfile.deviceType == CastProtocol.DeviceType.QUEST && isStreaming && streamWidth > 0 && streamHeight > 0) {
                val liveAspect = currentLive.width.toDouble() / currentLive.height.coerceAtLeast(1).toDouble()
                val streamAspect = streamWidth.toDouble() / streamHeight.coerceAtLeast(1).toDouble()
                if (kotlin.math.abs(liveAspect - streamAspect) > 0.15 || currentLive.width > 2560) {
                    val dm = appContext.resources.displayMetrics
                    val alignedW = if (dm.widthPixels in 640..2560) dm.widthPixels else streamWidth
                    val alignedH = if (dm.heightPixels in 480..2560) dm.heightPixels else streamHeight
                    return DisplayGeometry(width = alignedW, height = alignedH, rotationDegrees = currentLive.rotationDegrees)
                }
            }
            return currentLive
        }
        var w = appContext.resources.displayMetrics.widthPixels
        var h = appContext.resources.displayMetrics.heightPixels
        try {
            val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.maximumWindowMetrics.bounds
                if (bounds.width() > 0 && bounds.height() > 0) {
                    w = bounds.width()
                    h = bounds.height()
                }
            }
        } catch (_: Exception) {
        }
        val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val rotEnum = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        val rotDeg = ScreenCaptureService.surfaceRotationToDegrees(rotEnum)
        return DisplayGeometry(width = w, height = h, rotationDegrees = rotDeg)
    }

    fun activeControlChannel(): String = controlDispatcher.activeControlChannel()

    fun launchShizukuSingleAppVirtualDisplay(
        packageName: String,
        activityClass: String?
    ): com.questcast.app.handoff.SingleAppLaunchResult {
        if (!shizukuManager.isReadyForControl()) {
            val reason = shizukuManager.injectionBlockedReason.ifBlank { "稳定控制模式（Shizuku）未就绪" }
            return com.questcast.app.handoff.SingleAppLaunchResult(ok = false, errorMessage = reason)
        }
        val existingDisplayId = ScreenCaptureService.activeShizukuVirtualDisplayId()
        if (existingDisplayId > Display.DEFAULT_DISPLAY) {
            diagnosticsLog.log("Handoff", "Reusing active Shizuku VirtualDisplay #$existingDisplayId for $packageName")
            val launched = shizukuManager.launchAppOnDisplay(packageName, activityClass, existingDisplayId)
            return if (launched) {
                com.questcast.app.handoff.SingleAppLaunchResult(ok = true)
            } else {
                com.questcast.app.handoff.SingleAppLaunchResult(ok = false, errorMessage = "在独立虚拟屏启动应用失败")
            }
        }
        val preset = settingsStore.load().qualityPreset
        val (w, h, fps, bitrate) = when (preset) {
            AppSettingsStore.QUALITY_1080P_60 -> listOf(1080, 1920, 60, 8_000_000)
            AppSettingsStore.QUALITY_1080P_30 -> listOf(1080, 1920, 30, 6_000_000)
            else -> listOf(720, 1280, 30, 4_000_000)
        }
        diagnosticsLog.log("Handoff", "Starting Shizuku single-app VirtualDisplay for $packageName (${w}x${h}@${fps}fps)")
        return ScreenCaptureService.startShizukuSingleApp(
            context = appContext,
            packageName = packageName,
            activityClass = activityClass,
            width = w,
            height = h,
            fps = fps,
            bitrate = bitrate
        )
    }

    fun setRemoteControlEnabled(enabled: Boolean) {
        settingsStore.update { it.copy(controlEnabled = enabled) }
        safetyGuard.setControlEnabled(enabled)
        diagnosticsLog.log("Control", "Remote control enabled=$enabled channel=${activeControlChannel()} acc=${CastAccessibilityService.isRunning()}")
        httpServer.broadcastStatusUpdate()
        ScreenCaptureService.broadcastStatusToPublisherIfActive()
        notifyStateChanged()
    }

    fun onAccessibilityStateChanged(active: Boolean) {
        diagnosticsLog.log("Control", "Accessibility state changed: active=$active channel=${activeControlChannel()}")
        httpServer.broadcastStatusUpdate()
        ScreenCaptureService.broadcastStatusToPublisherIfActive()
        notifyStateChanged()
    }

    fun onControlChannelChanged() {
        diagnosticsLog.log("Control", "Control channel changed: channel=${activeControlChannel()} shizuku=${shizukuManager.getStatus()} acc=${CastAccessibilityService.isRunning()}")
        httpServer.broadcastStatusUpdate()
        ScreenCaptureService.broadcastStatusToPublisherIfActive()
        notifyStateChanged()
    }

    fun emergencyStop() {
        safetyGuard.emergencyStop()
    }

    fun triggerEmergencyStop() {
        emergencyStop()
    }

    fun setPairApprovalHandler(handler: ((PendingPairRequest) -> ApprovalDecision)?) {
        pairingManager.approvalHandler = handler
    }

    fun listActiveSessions(): List<SessionInfo> = pairingManager.listActiveSessions()
        .filterNot { it.clientId == PairingManager.LOCAL_LOOPBACK_CLIENT_ID }

    fun listTrustedDevices(): List<TrustedDevice> = pairingManager.listTrustedDevices()

    fun listTrustedOutgoingPeers(): List<TrustedOutgoingPeer> = peerSessionManager.listTrustedOutgoingPeers()

    fun issueLocalLoopbackToken(): String = pairingManager.issueLocalLoopbackToken()

    /**
     * Silently establishes/renews a reverse outbound session token to a peer that just started
     * casting to us, so direct peer calls (/api/apps, /api/handoff, /api/control/request-accessibility)
     * succeed immediately without prompting "Add Device".
     */
    fun prewarmReversePeerSessionAsync(peerDeviceId: String, peerIp: String, peerPort: Int) {
        val lookupKey = peerDeviceId.trim().ifBlank { peerIp.trim() }
        val cleanIp = peerIp.trim()
        if (lookupKey.isEmpty() || cleanIp.isEmpty()) return
        val safePort = peerPort.coerceIn(1, 65535)
        Thread({
            try {
                when (val result = peerSessionManager.ensureValidToken(
                    peerIdOrIp = lookupKey,
                    port = safePort,
                    forceRefresh = false,
                    currentIp = cleanIp
                )) {
                    is PeerTokenResult.Ready -> {
                        diagnosticsLog.log("PeerSession", "Prewarmed reverse session token for ${result.peer.peerName} ($cleanIp:$safePort)")
                    }
                    is PeerTokenResult.RequiresPairing -> {
                        diagnosticsLog.log("PeerSession", "No reverse credential for $lookupKey ($cleanIp:$safePort): ${result.reason}")
                    }
                    is PeerTokenResult.NetworkError -> {
                        diagnosticsLog.log("PeerSession", "Reverse session prewarm network error for $cleanIp:$safePort: ${result.message}")
                    }
                }
            } catch (e: Exception) {
                diagnosticsLog.log("PeerSession", "Reverse session prewarm failed: ${e.message}")
            }
        }, "QuestCast-ReversePrewarm").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Single source of truth for all trusted devices across inbound (`TrustedDevicesStore`)
     * and outbound (`PeerSessionManager`), strictly deduplicated by `deviceId`.
     */
    fun listUnifiedTrustedDevices(onlinePeers: List<PeerInfo> = peerRegistry.getOnlinePeers()): List<UnifiedTrustedDevice> {
        val inboundList = pairingManager.listTrustedDevices()
        val outboundList = peerSessionManager.listTrustedOutgoingPeers()
        val onlineById = onlinePeers.associateBy { it.deviceId }
        val activeSessionDeviceIds = listActiveSessions().map { it.clientId }.toSet()

        val inboundById = inboundList.associateBy { it.deviceId }
        val outboundById = outboundList.associateBy { it.peerDeviceId }

        val allIds = LinkedHashSet<String>().apply {
            inboundList.forEach { add(it.deviceId) }
            outboundList.forEach { add(it.peerDeviceId) }
        }

        val merged = ArrayList<UnifiedTrustedDevice>(allIds.size)
        for (id in allIds) {
            val inc = inboundById[id]
            val out = outboundById[id]
            val live = onlineById[id]

            val displayName = inc?.customName?.trim()?.takeIf { it.isNotEmpty() }
                ?: out?.peerName?.trim()?.takeIf { it.isNotEmpty() }
                ?: inc?.displayName?.trim()?.takeIf { it.isNotEmpty() }
                ?: live?.deviceName?.trim()?.takeIf { it.isNotEmpty() }
                ?: id
            val deviceType = live?.deviceType?.trim()?.takeIf { it.isNotEmpty() }
                ?: out?.peerType?.trim()?.takeIf { it.isNotEmpty() }
                ?: inc?.deviceType?.trim()?.takeIf { it.isNotEmpty() }
                ?: CastProtocol.DeviceType.PHONE
            val ipAddress = live?.ipAddress?.trim()?.takeIf { it.isNotEmpty() }
                ?: out?.lastIp?.trim()?.takeIf { it.isNotEmpty() }
                ?: inc?.lastIp?.trim().orEmpty()
            val httpPort = live?.httpPort ?: out?.httpPort ?: CastProtocol.DEFAULT_HTTP_PORT
            val isOnline = live != null ||
                httpServer.isClientDeviceConnected(id) ||
                activeSessionDeviceIds.contains(id)
            val allowControl = (inc?.allowControl == true) || (out?.allowControl == true)
            val lastSeenMs = maxOf(
                live?.lastSeenMs ?: 0L,
                inc?.lastSeenMs ?: 0L,
                inc?.pairedAtMs ?: 0L,
                out?.pairedAtMs ?: 0L
            )

            merged.add(
                UnifiedTrustedDevice(
                    deviceId = id,
                    displayName = displayName,
                    deviceType = deviceType,
                    ipAddress = ipAddress,
                    httpPort = httpPort,
                    isOnline = isOnline,
                    allowControl = allowControl,
                    hasInboundTrust = inc != null,
                    hasOutboundTrust = out != null,
                    lastSeenMs = lastSeenMs,
                    fingerprint = inc?.fingerprint.orEmpty()
                )
            )
        }
        return merged.sortedWith(
            compareByDescending<UnifiedTrustedDevice> { it.isOnline }
                .thenByDescending { it.lastSeenMs }
        )
    }

    fun removeOutgoingPeer(peerDeviceId: String): Boolean {
        return untrustDevice(peerDeviceId)
    }

    fun renameTrustedDevice(deviceId: String, newName: String): Boolean {
        val okInbound = pairingManager.renameTrustedDevice(deviceId, newName)
        val okOutbound = peerSessionManager.renamePeer(deviceId, newName)
        val ok = okInbound || okOutbound
        if (ok) {
            diagnosticsLog.log("Trust", "Renamed trusted device $deviceId -> ${newName.trim()}")
            notifyStateChanged()
        }
        return ok
    }

    fun untrustDevice(deviceId: String): Boolean {
        val revokedTokens = pairingManager.revokeSessionsForClient(deviceId)
        val removedInbound = pairingManager.untrustDevice(deviceId)
        val removedOutbound = peerSessionManager.removePeer(deviceId)
        if (revokedTokens.isNotEmpty()) {
            httpServer.closeSessionsForTokens(revokedTokens, "Device untrusted")
        }
        httpServer.closeSessionsForClientId(deviceId, "Device untrusted")
        val changed = removedInbound || removedOutbound || revokedTokens.isNotEmpty()
        if (changed) {
            diagnosticsLog.log("Trust", "Untrusted device $deviceId (inbound=$removedInbound, outbound=$removedOutbound, revokedSessions=${revokedTokens.size})")
            notifyStateChanged()
        }
        return changed
    }

    fun revokeAllPairedSessions() {
        pairingManager.revokeAll()
        httpServer.closeAllSessions("All paired devices disconnected")
        diagnosticsLog.log("Security", "Revoked all active paired sessions")
        notifyStateChanged()
    }

    fun buildAboutJson(): JSONObject = JSONObject().apply {
        put("ok", true)
        put("appName", "StarLink Cast / 星链投屏")
        put("versionName", BuildConfig.VERSION_NAME)
        put("versionCode", BuildConfig.VERSION_CODE)
        put("buildCommit", BuildConfig.BUILD_COMMIT)
        put("license", BuildConfig.APP_LICENSE)
        put("privacyPolicy", "All casting, audio sync, remote control, and file transfers stay strictly on your local Wi-Fi network. Zero cloud relay or telemetry.")
        put("feedback", BuildConfig.FEEDBACK_URL)
    }

    fun exportDiagnosticsText(): String {
        val profileSummary = "${localProfile.deviceName} (${localProfile.deviceType}, ${localProfile.ipAddress}, id=${localProfile.deviceId})"
        return diagnosticsLog.exportSnapshot(
            appVersion = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            deviceProfile = profileSummary,
            buildCommit = BuildConfig.BUILD_COMMIT
        )
    }

    private fun resolveAllowedHosts(): Set<String> {
        val hosts = LinkedHashSet(DeviceProfileDetector.resolveAllLocalIpAddresses())
        val ip = localProfile.ipAddress.trim()
        if (ip.isNotEmpty()) {
            hosts.add(ip)
        }
        return hosts
    }

    fun currentCapabilities(): List<String> {
        val caps = mutableListOf(
            CastProtocol.Capability.CAST_SEND,
            CastProtocol.Capability.CAST_RECEIVE,
            CastProtocol.Capability.APP_HANDOFF
        )
        if (safetyGuard.isControlEnabled() && activeControlChannel() != CastProtocol.ControlChannel.NONE) {
            caps.add(CastProtocol.Capability.REMOTE_CONTROL)
        }
        return caps
    }

    fun buildDiscoveryPacket(type: String): DiscoveryPacket = DiscoveryPacket(
        type = type,
        protocolVersion = CastProtocol.PROTOCOL_VERSION,
        deviceId = localProfile.deviceId,
        deviceName = localProfile.deviceName,
        deviceType = localProfile.deviceType,
        httpPort = CastProtocol.DEFAULT_HTTP_PORT,
        capabilities = currentCapabilities(),
        streaming = isStreaming,
        controlEnabled = safetyGuard.isControlEnabled(),
        timestampMs = System.currentTimeMillis()
    )

    fun buildLocalInfoJson(): JSONObject = JSONObject().apply {
        put("protocolVersion", CastProtocol.PROTOCOL_VERSION)
        put("deviceId", localProfile.deviceId)
        put("deviceName", localProfile.deviceName)
        put("deviceType", localProfile.deviceType)
        put("ipAddress", localProfile.ipAddress)
        put("httpPort", CastProtocol.DEFAULT_HTTP_PORT)
        put("capabilities", JSONArray(currentCapabilities()))
        put("streaming", isStreaming)
        put("audioSync", audioSyncActive)
        put("bitrateKbps", currentBitrateKbps)
        val channel = activeControlChannel()
        put("controlEnabled", safetyGuard.isControlEnabled())
        put("accessibilityActive", CastAccessibilityService.isRunning())
        put("controlChannel", channel)
        put("shizukuReady", shizukuManager.isReadyForControl())
        put("codec", activeCodec)
        if (activeEncoderName.isNotBlank()) put("encoderName", activeEncoderName)
        put("width", streamWidth)
        put("height", streamHeight)
        put("fps", streamFps)
        put("connectedClients", httpServer.connectedClientCount())
        put("pairedSessions", pairingManager.activeSessionCount())
    }

    private fun notifyStateChanged() {
        for (listener in stateListeners) {
            try {
                listener()
            } catch (_: Exception) {
            }
        }
    }

    private fun loadWebConsoleAsset(): String {
        return try {
            appContext.assets.open("web/index.html").use { stream ->
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).readText()
            }
        } catch (_: Exception) {
            "<!doctype html><html><body><h1>星链投屏</h1><p>index.html asset missing.</p></body></html>"
        }
    }

    private fun loadHeroImageAsset(): ByteArray? {
        return try {
            appContext.assets.open("web/hero-devices.webp").use { stream ->
                stream.readBytes()
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val CONTROL_PROMPT_THROTTLE_MS = 10_000L

        @Volatile
        private var instance: CastRuntime? = null

        fun getInstance(context: Context): CastRuntime {
            return instance ?: synchronized(this) {
                instance ?: CastRuntime(context.applicationContext).also { instance = it }
            }
        }
    }
}
