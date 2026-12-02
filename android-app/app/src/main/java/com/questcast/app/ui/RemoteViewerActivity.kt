package com.questcast.app.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.questcast.app.R
import com.questcast.app.control.ControlErrorCode
import com.questcast.app.data.PeerTokenResult
import com.questcast.app.discovery.DeviceProfileDetector
import com.questcast.app.protocol.AppEntry
import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.ControlInputPayload
import com.questcast.app.protocol.HandoffClipboardPayload
import com.questcast.app.protocol.HandoffLaunchAppPayload
import com.questcast.app.protocol.HandoffOpenUrlPayload
import com.questcast.app.protocol.MediaFrame
import com.questcast.app.protocol.StreamAdjustPayload
import com.questcast.app.protocol.StreamMetricsPayload
import com.questcast.app.protocol.StreamStartPayload
import com.questcast.app.protocol.WsEnvelope
import com.questcast.app.streaming.AudioStreamPlayer
import com.questcast.app.streaming.CastRuntime
import com.questcast.app.streaming.CastWsClient
import com.questcast.app.streaming.CastWsClientListener
import com.questcast.app.streaming.VideoDecoderView
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class RemoteViewerActivity : AppCompatActivity(), CastWsClientListener {

    private lateinit var runtime: CastRuntime
    private lateinit var wsClient: CastWsClient
    private lateinit var audioPlayer: AudioStreamPlayer

    private lateinit var videoDecoderView: VideoDecoderView
    private lateinit var viewerWaitingOverlay: View
    private lateinit var tvViewerWaitingTitle: TextView
    private lateinit var tvViewerWaitingDesc: TextView
    private lateinit var btnViewerReturnHome: MaterialButton
    private lateinit var viewViewerLiveDot: View
    private lateinit var tvRemoteTitle: TextView
    private lateinit var tvStreamStats: TextView
    private lateinit var controlLostBanner: View
    private lateinit var tvControlLostMessage: TextView
    private lateinit var btnRequestEnableControl: MaterialButton
    private lateinit var bottomToolbar: HorizontalScrollView
    private lateinit var btnToggleToolbar: MaterialButton
    private lateinit var btnDisconnect: MaterialButton

    private lateinit var btnToggleControl: MaterialButton
    private lateinit var btnToggleAudio: MaterialButton
    private lateinit var btnKeyBack: MaterialButton
    private lateinit var btnKeyHome: MaterialButton
    private lateinit var btnKeyRecents: MaterialButton
    private lateinit var btnTextInput: MaterialButton
    private lateinit var btnSendHandoff: MaterialButton
    private lateinit var btnRemoteApps: MaterialButton

    private var targetHost: String = "127.0.0.1"
    private var targetPort: Int = CastProtocol.DEFAULT_HTTP_PORT
    private var targetTitle: String = ""
    private var targetDeviceId: String = ""
    private var targetDeviceType: String = ""
    private var sourcePeerIp: String = ""
    private var sourcePeerPort: Int = CastProtocol.DEFAULT_HTTP_PORT

    @Volatile
    private var sessionToken: String? = null
    @Volatile
    private var remoteControlEnabled: Boolean = false
    @Volatile
    private var pairingAllowsControl: Boolean = true
    @Volatile
    private var hostControlEnabled: Boolean = true
    @Volatile
    private var hostControlChannel: String = CastProtocol.ControlChannel.ACCESSIBILITY
    @Volatile
    private var autoRestoreControlOnRecovery: Boolean = false

    private var toolbarVisible = true
    private var retriedSilentRenewal = false

    private val frameCounter = AtomicInteger(0)
    private val audioFrameCounter = AtomicInteger(0)
    private var lastFpsTickMs = System.currentTimeMillis()
    @Volatile
    private var currentFps = 0
    @Volatile
    private var currentBitrateKbps = 0
    @Volatile
    private var audioStreamActive = false
    private var lastResolutionText = ""
    @Volatile
    private var manualDisconnect = false
    @Volatile
    private var hasReceivedVideoFrame = false
    private var reconnectAttempts = 0
    private val trackedDialogs = LinkedHashSet<AlertDialog>()

    private val metricsHandler = Handler(Looper.getMainLooper())
    private val reconnectRunnable = Runnable {
        if (!manualDisconnect && !isFinishing && !isDestroyed && !sessionToken.isNullOrBlank()) {
            wsClient.sessionToken = sessionToken
            wsClient.connect(targetHost, targetPort)
        }
    }
    private val metricsEmitter = object : Runnable {
        override fun run() {
            if (wsClient.isConnected()) {
                val droppedVideo = videoDecoderView.consumeDroppedFrames()
                val droppedAudio = audioPlayer.consumeDroppedFrames()
                val queueDepth = audioPlayer.getQueuedFrameCount()
                val measuredRtt = wsClient.lastRttMs
                val metrics = StreamMetricsPayload(
                    fps = currentFps,
                    rttMs = measuredRtt,
                    droppedFrames = droppedVideo + droppedAudio,
                    queueDepth = queueDepth
                )
                Thread {
                    wsClient.sendPing()
                    wsClient.sendStreamMetrics(metrics)
                }.start()
            }
            metricsHandler.postDelayed(this, METRICS_INTERVAL_MS)
        }
    }

    private val isRelayMode: Boolean
        get() = targetHost == "127.0.0.1" || targetHost.equals("localhost", ignoreCase = true)

    private val isHostControlAvailable: Boolean
        get() = pairingAllowsControl && hostControlEnabled &&
            !hostControlChannel.equals(CastProtocol.ControlChannel.NONE, ignoreCase = true)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (DeviceProfileDetector.detectDeviceType(this) == CastProtocol.DeviceType.QUEST) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
        setContentView(R.layout.activity_remote_viewer)

        runtime = CastRuntime.getInstance(applicationContext)
        audioPlayer = AudioStreamPlayer()

        targetHost = intent.getStringExtra(EXTRA_HOST) ?: "127.0.0.1"
        targetPort = intent.getIntExtra(EXTRA_PORT, CastProtocol.DEFAULT_HTTP_PORT)
        targetTitle = intent.getStringExtra(EXTRA_TITLE) ?: getString(R.string.viewer_default_remote)
        targetDeviceId = intent.getStringExtra(EXTRA_DEVICE_ID)?.trim().orEmpty()
        targetDeviceType = intent.getStringExtra(EXTRA_DEVICE_TYPE)?.trim().orEmpty()
        sourcePeerIp = intent.getStringExtra(EXTRA_SOURCE_IP)?.trim().orEmpty()
        sourcePeerPort = intent.getIntExtra(EXTRA_SOURCE_PORT, CastProtocol.DEFAULT_HTTP_PORT)
            .coerceIn(1, 65535)
        sessionToken = intent.getStringExtra(EXTRA_SESSION_TOKEN)?.takeIf { it.isNotBlank() }
        pairingAllowsControl = intent.getBooleanExtra(EXTRA_PAIRING_ALLOWS_CONTROL, true)
        hostControlEnabled = if (intent.hasExtra(EXTRA_HOST_CONTROL_ENABLED)) {
            intent.getBooleanExtra(EXTRA_HOST_CONTROL_ENABLED, true)
        } else {
            true
        }
        hostControlChannel = when {
            intent.hasExtra(EXTRA_HOST_CONTROL_CHANNEL) -> {
                intent.getStringExtra(EXTRA_HOST_CONTROL_CHANNEL)?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: CastProtocol.ControlChannel.NONE
            }
            intent.hasExtra(EXTRA_HOST_ACCESSIBILITY_ACTIVE) -> {
                if (intent.getBooleanExtra(EXTRA_HOST_ACCESSIBILITY_ACTIVE, true)) {
                    CastProtocol.ControlChannel.ACCESSIBILITY
                } else {
                    CastProtocol.ControlChannel.NONE
                }
            }
            else -> CastProtocol.ControlChannel.ACCESSIBILITY
        }
        remoteControlEnabled = intent.getBooleanExtra(EXTRA_CONTROL_ENABLED, false) && isHostControlAvailable
        if (pairingAllowsControl && (!hostControlEnabled || hostControlChannel == CastProtocol.ControlChannel.NONE)) {
            autoRestoreControlOnRecovery = true
        }

        if (targetDeviceType.isBlank()) {
            targetDeviceType = resolveKnownPeerDeviceType()
        }

        bindViews()
        setupListeners()
        updateDeviceTypeLabels()
        updateControlToggleBadge()
        updateControlLostBanner()
        updateAudioBadge()

        tvRemoteTitle.text = getString(R.string.viewer_title_fmt, getString(R.string.app_name), targetTitle)
        wsClient = CastWsClient(this)
        val initialToken = sessionToken
        if (!initialToken.isNullOrBlank()) {
            wsClient.sessionToken = initialToken
            wsClient.connect(targetHost, targetPort)
        } else {
            resolveTokenAndConnectAsync(forceRefresh = false)
        }
        metricsHandler.postDelayed(metricsEmitter, METRICS_INTERVAL_MS)
    }

    override fun onStart() {
        super.onStart()
        isActiveViewer = true
    }

    override fun onStop() {
        super.onStop()
        isActiveViewer = false
        dismissAllTrackedDialogs()
        AppToast.dismissInline(this)
    }

    override fun onDestroy() {
        isActiveViewer = false
        manualDisconnect = true
        dismissAllTrackedDialogs()
        AppToast.dismissInline(this)
        metricsHandler.removeCallbacks(reconnectRunnable)
        metricsHandler.removeCallbacks(metricsEmitter)
        wsClient.disconnect()
        audioPlayer.release()
        videoDecoderView.release()
        super.onDestroy()
    }

    private fun showTrackedDialog(dialog: AlertDialog, onDismiss: (() -> Unit)? = null) {
        trackedDialogs.add(dialog)
        dialog.setOnDismissListener {
            trackedDialogs.remove(dialog)
            onDismiss?.invoke()
        }
        val isQuest = DeviceProfileDetector.detectDeviceType(this) == CastProtocol.DeviceType.QUEST
        if (isQuest) {
            dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            dialog.window?.setDimAmount(0f)
        }
        dialog.show()
        if (isQuest) {
            dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            dialog.window?.setDimAmount(0f)
        }
    }

    private fun dismissAllTrackedDialogs() {
        val snapshot = trackedDialogs.toList()
        trackedDialogs.clear()
        for (dlg in snapshot) {
            try {
                if (dlg.isShowing) dlg.dismiss()
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveKnownPeerDeviceType(): String {
        if (targetDeviceId.isNotBlank()) {
            runtime.peerRegistry.getOnlinePeers().firstOrNull { it.deviceId == targetDeviceId }?.deviceType
                ?.takeIf { it.isNotBlank() }?.let { return it }
            runtime.peerSessionManager.findPeer(targetDeviceId)?.peerType
                ?.takeIf { it.isNotBlank() }?.let { return it }
            runtime.pairingManager.listTrustedDevices().firstOrNull { it.deviceId == targetDeviceId }?.deviceType
                ?.takeIf { it.isNotBlank() }?.let { return it }
        }
        val ipCandidate = if (isRelayMode) sourcePeerIp else targetHost
        if (ipCandidate.isNotBlank()) {
            runtime.peerRegistry.getOnlinePeers().firstOrNull { it.ipAddress == ipCandidate }?.deviceType
                ?.takeIf { it.isNotBlank() }?.let { return it }
            runtime.peerSessionManager.findPeer(ipCandidate)?.peerType
                ?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return ""
    }

    private fun deviceShortLabel(): String {
        val normalized = normalizeDeviceCategory(targetDeviceType)
        return when (normalized) {
            DEVICE_CAT_PHONE -> getString(R.string.viewer_device_label_phone)
            DEVICE_CAT_PC -> getString(R.string.viewer_device_label_pc)
            DEVICE_CAT_QUEST -> getString(R.string.viewer_device_label_quest)
            DEVICE_CAT_TV -> getString(R.string.viewer_device_label_tv)
            else -> getString(R.string.viewer_device_label_remote)
        }
    }

    private fun updateDeviceTypeLabels() {
        val normalized = normalizeDeviceCategory(targetDeviceType)
        btnRemoteApps.text = when (normalized) {
            DEVICE_CAT_PHONE -> getString(R.string.viewer_btn_apps_phone)
            DEVICE_CAT_PC -> getString(R.string.viewer_btn_apps_pc)
            DEVICE_CAT_QUEST -> getString(R.string.viewer_btn_apps_quest)
            DEVICE_CAT_TV -> getString(R.string.viewer_btn_apps_tv)
            else -> getString(R.string.viewer_btn_apps_remote)
        }
        btnRequestEnableControl.text = getString(R.string.viewer_btn_request_enable_control, deviceShortLabel())
    }

    private fun updateControlLostBanner() {
        if (!pairingAllowsControl) {
            tvControlLostMessage.text = getString(R.string.viewer_control_lost_no_permission, deviceShortLabel())
            btnRequestEnableControl.visibility = View.GONE
            controlLostBanner.visibility = if (isRelayMode) View.VISIBLE else View.GONE
            return
        }
        when {
            hostControlChannel.equals(CastProtocol.ControlChannel.NONE, ignoreCase = true) -> {
                tvControlLostMessage.text = getString(R.string.viewer_control_lost_accessibility, deviceShortLabel())
                btnRequestEnableControl.text = getString(R.string.viewer_btn_request_enable_control, deviceShortLabel())
                btnRequestEnableControl.visibility = View.VISIBLE
                controlLostBanner.visibility = View.VISIBLE
            }
            !hostControlEnabled -> {
                tvControlLostMessage.text = getString(R.string.viewer_control_lost_switch, deviceShortLabel())
                btnRequestEnableControl.text = getString(R.string.viewer_btn_request_enable_control, deviceShortLabel())
                btnRequestEnableControl.visibility = View.VISIBLE
                controlLostBanner.visibility = View.VISIBLE
            }
            else -> {
                controlLostBanner.visibility = View.GONE
            }
        }
    }

    private fun showControlUnavailablePrompt() {
        val channelNone = hostControlChannel.equals(CastProtocol.ControlChannel.NONE, ignoreCase = true)
        if (pairingAllowsControl && (channelNone || !hostControlEnabled)) {
            autoRestoreControlOnRecovery = true
        }
        updateControlLostBanner()
        controlLostBanner.visibility = View.VISIBLE
        val shortLabel = deviceShortLabel()
        val msg = when {
            !pairingAllowsControl -> getString(R.string.viewer_control_lost_no_permission, shortLabel)
            channelNone -> getString(R.string.viewer_toast_control_lost_prompt, shortLabel)
            !hostControlEnabled -> getString(R.string.viewer_control_lost_switch, shortLabel)
            else -> getString(R.string.viewer_toast_view_only)
        }
        AppToast.makeText(this, msg, AppToast.LENGTH_SHORT).show()
    }

    private fun resolveTokenAndConnectAsync(forceRefresh: Boolean) {
        val lookupKey = targetDeviceId.ifBlank { targetHost }
        Thread {
            val result = runtime.peerSessionManager.ensureValidToken(
                peerIdOrIp = lookupKey,
                port = targetPort,
                forceRefresh = forceRefresh,
                currentIp = targetHost
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (result) {
                    is PeerTokenResult.Ready -> {
                        sessionToken = result.token
                        wsClient.sessionToken = result.token
                        wsClient.connect(targetHost, targetPort)
                    }
                    is PeerTokenResult.RequiresPairing -> {
                        manualDisconnect = true
                        AppToast.makeText(this, getString(R.string.viewer_toast_need_add_device), AppToast.LENGTH_LONG).show()
                        finish()
                    }
                    is PeerTokenResult.NetworkError -> {
                        tvStreamStats.text = getString(R.string.toast_connect_failed, result.message)
                        AppToast.makeText(this, getString(R.string.toast_connect_failed, result.message), AppToast.LENGTH_LONG).show()
                    }
                }
            }
        }.start()
    }

    private data class DirectPeerEndpoint(
        val ip: String,
        val port: Int,
        val lookupKey: String
    )

    private fun resolveDirectPeerEndpoint(): DirectPeerEndpoint? {
        if (!isRelayMode) {
            return DirectPeerEndpoint(
                ip = targetHost,
                port = targetPort,
                lookupKey = targetDeviceId.ifBlank { targetHost }
            )
        }
        val online = runtime.peerRegistry.getOnlinePeers()
        if (targetDeviceId.isNotBlank()) {
            online.firstOrNull { it.deviceId == targetDeviceId && it.ipAddress.isNotBlank() }?.let { peer ->
                return DirectPeerEndpoint(peer.ipAddress, peer.httpPort, peer.deviceId)
            }
            runtime.peerSessionManager.findPeer(targetDeviceId)?.let { saved ->
                val ip = sourcePeerIp.ifBlank { saved.lastIp }
                if (ip.isNotBlank()) {
                    return DirectPeerEndpoint(ip, saved.httpPort, saved.peerDeviceId)
                }
            }
        }
        if (sourcePeerIp.isNotBlank()) {
            online.firstOrNull { it.ipAddress == sourcePeerIp }?.let { peer ->
                return DirectPeerEndpoint(peer.ipAddress, peer.httpPort, peer.deviceId.ifBlank { peer.ipAddress })
            }
            runtime.peerSessionManager.findPeer(sourcePeerIp)?.let { saved ->
                return DirectPeerEndpoint(sourcePeerIp, saved.httpPort, saved.peerDeviceId)
            }
            return DirectPeerEndpoint(sourcePeerIp, sourcePeerPort, targetDeviceId.ifBlank { sourcePeerIp })
        }
        return null
    }

    /**
     * Resolves the real source device IP, port, and valid session token via PeerSessionManager.
     * In relay mode (`127.0.0.1`), this bypasses the local relay server and connects directly
     * to the source peer so app list, app launch, URL/clipboard handoff, and recovery alerts
     * always execute on the remote device instead of the local Quest/viewer.
     */
    private fun withDirectPeerAuth(
        forceRefresh: Boolean = false,
        onReady: (ip: String, port: Int, token: String, lookupKey: String) -> Unit
    ) {
        val endpoint = resolveDirectPeerEndpoint()
        if (endpoint == null) {
            runOnUiThread {
                AppToast.makeText(this, getString(R.string.viewer_toast_direct_peer_missing), AppToast.LENGTH_LONG).show()
            }
            return
        }
        if (!isRelayMode && !forceRefresh) {
            val tok = sessionToken
            if (!tok.isNullOrBlank()) {
                onReady(endpoint.ip, endpoint.port, tok, endpoint.lookupKey)
                return
            }
        }
        Thread {
            val result = runtime.peerSessionManager.ensureValidToken(
                peerIdOrIp = endpoint.lookupKey,
                port = endpoint.port,
                forceRefresh = forceRefresh,
                currentIp = endpoint.ip
            )
            when (result) {
                is PeerTokenResult.Ready -> {
                    if (!isRelayMode) {
                        sessionToken = result.token
                    }
                    onReady(result.peer.lastIp.ifBlank { endpoint.ip }, result.peer.httpPort, result.token, result.peer.peerDeviceId)
                }
                is PeerTokenResult.RequiresPairing -> {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            AppToast.makeText(this, getString(R.string.viewer_toast_need_add_device), AppToast.LENGTH_LONG).show()
                        }
                    }
                }
                is PeerTokenResult.NetworkError -> {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            AppToast.makeText(this, getString(R.string.toast_connect_failed, result.message), AppToast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }.start()
    }

    private fun postJsonWithCode(urlStr: String, body: String, token: String): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 5000
            readTimeout = 8000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty(CastProtocol.HEADER_TOKEN, token)
        }
        try {
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() } ?: "{}"
            return code to text
        } finally {
            conn.disconnect()
        }
    }

    private fun bindViews() {
        videoDecoderView = findViewById(R.id.videoDecoderView)
        viewerWaitingOverlay = findViewById(R.id.viewerWaitingOverlay)
        tvViewerWaitingTitle = findViewById(R.id.tvViewerWaitingTitle)
        tvViewerWaitingDesc = findViewById(R.id.tvViewerWaitingDesc)
        btnViewerReturnHome = findViewById(R.id.btnViewerReturnHome)
        viewViewerLiveDot = findViewById(R.id.viewViewerLiveDot)
        tvRemoteTitle = findViewById(R.id.tvRemoteTitle)
        tvStreamStats = findViewById(R.id.tvStreamStats)
        controlLostBanner = findViewById(R.id.controlLostBanner)
        tvControlLostMessage = findViewById(R.id.tvControlLostMessage)
        btnRequestEnableControl = findViewById(R.id.btnRequestEnableControl)
        bottomToolbar = findViewById(R.id.bottomToolbar)
        btnToggleToolbar = findViewById(R.id.btnToggleToolbar)
        btnDisconnect = findViewById(R.id.btnDisconnect)

        btnToggleControl = findViewById(R.id.btnToggleControl)
        btnToggleAudio = findViewById(R.id.btnToggleAudio)
        btnKeyBack = findViewById(R.id.btnKeyBack)
        btnKeyHome = findViewById(R.id.btnKeyHome)
        btnKeyRecents = findViewById(R.id.btnKeyRecents)
        btnTextInput = findViewById(R.id.btnTextInput)
        btnSendHandoff = findViewById(R.id.btnSendHandoff)
        btnRemoteApps = findViewById(R.id.btnRemoteApps)

        installFocusScale(
            btnToggleToolbar, btnDisconnect, btnRequestEnableControl,
            btnToggleControl, btnKeyBack, btnKeyHome, btnKeyRecents,
            btnRemoteApps, btnToggleAudio, btnTextInput, btnSendHandoff
        )
    }

    private fun updateControlToggleBadge() {
        if (remoteControlEnabled) {
            btnToggleControl.text = getString(R.string.viewer_control_on)
            btnToggleControl.setTextColor(0xFFFFFFFF.toInt())
            btnToggleControl.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.brand_indigo))
            btnToggleControl.strokeColor = ColorStateList.valueOf(0xFF93A8FF.toInt())
        } else {
            btnToggleControl.text = getString(R.string.viewer_control_off)
            btnToggleControl.setTextColor(0xFFB8C5E6.toInt())
            btnToggleControl.backgroundTintList = ColorStateList.valueOf(0x00000000)
            btnToggleControl.strokeColor = ColorStateList.valueOf(0x668E99B3)
        }
    }

    private fun updateAudioBadge() {
        if (audioPlayer.isMuted()) {
            btnToggleAudio.text = getString(R.string.viewer_audio_muted)
            btnToggleAudio.setTextColor(0xFFB8C5E6.toInt())
            btnToggleAudio.strokeColor = ColorStateList.valueOf(0x668E99B3)
        } else {
            btnToggleAudio.text = getString(R.string.viewer_audio_on)
            btnToggleAudio.setTextColor(0xFF7CEFD4.toInt())
            btnToggleAudio.strokeColor = ColorStateList.valueOf(0x8018C19B.toInt())
        }
    }

    private fun setupListeners() {
        videoDecoderView.onKeyframeNeeded = {
            if (wsClient.isConnected()) {
                Thread { wsClient.sendRequestKeyframe() }.start()
            }
        }

        videoDecoderView.onControlInput = { payload ->
            if (!isHostControlAvailable) {
                runOnUiThread { showControlUnavailablePrompt() }
            } else if (!remoteControlEnabled) {
                runOnUiThread {
                    AppToast.makeText(this, getString(R.string.viewer_toast_view_only), AppToast.LENGTH_SHORT).show()
                }
            } else if (sessionToken.isNullOrBlank()) {
                runOnUiThread {
                    AppToast.makeText(this, getString(R.string.viewer_toast_need_add_device), AppToast.LENGTH_SHORT).show()
                }
            } else {
                Thread { wsClient.sendControlInput(payload) }.start()
            }
        }

        videoDecoderView.onVideoStats = { w, h, _ ->
            val frames = frameCounter.incrementAndGet()
            val now = System.currentTimeMillis()
            val dt = now - lastFpsTickMs
            if (dt >= 1000L) {
                currentFps = ((frames * 1000L) / dt).toInt()
                frameCounter.set(0)
                val audioFrames = audioFrameCounter.getAndSet(0)
                audioStreamActive = audioFrames > 0
                lastFpsTickMs = now
                val qualityText = when {
                    maxOf(w, h) >= 1920 -> getString(R.string.quality_tag_hd)
                    maxOf(w, h) >= 1280 -> getString(R.string.quality_tag_smooth)
                    else -> "${w}×${h}"
                }
                val controlBadge = getString(
                    if (remoteControlEnabled) R.string.viewer_stats_control_on else R.string.viewer_stats_view_only
                )
                val audioBadge = when {
                    audioPlayer.isMuted() -> " · ${getString(R.string.viewer_audio_muted)}"
                    audioStreamActive -> " · ${getString(R.string.cast_audio_active)}"
                    else -> ""
                }
                lastResolutionText = getString(
                    R.string.viewer_stats_fmt,
                    qualityText,
                    currentFps,
                    audioBadge,
                    controlBadge
                )
                runOnUiThread { tvStreamStats.text = lastResolutionText }
            }
        }

        btnRequestEnableControl.setOnClickListener {
            requestRemoteAccessibilityEnable(retried = false)
        }

        btnToggleControl.setOnClickListener {
            if (!isHostControlAvailable) {
                showControlUnavailablePrompt()
                return@setOnClickListener
            }
            if (!remoteControlEnabled) {
                if (sessionToken.isNullOrBlank()) {
                    AppToast.makeText(this, getString(R.string.viewer_toast_need_add_device), AppToast.LENGTH_SHORT).show()
                } else {
                    remoteControlEnabled = true
                    autoRestoreControlOnRecovery = false
                    updateControlToggleBadge()
                    AppToast.makeText(this, getString(R.string.viewer_toast_control_on), AppToast.LENGTH_SHORT).show()
                }
            } else {
                remoteControlEnabled = false
                autoRestoreControlOnRecovery = false
                updateControlToggleBadge()
                AppToast.makeText(this, getString(R.string.viewer_toast_control_off), AppToast.LENGTH_SHORT).show()
            }
        }

        btnToggleToolbar.setOnClickListener {
            toolbarVisible = !toolbarVisible
            bottomToolbar.visibility = if (toolbarVisible) View.VISIBLE else View.GONE
            btnToggleToolbar.text = getString(
                if (toolbarVisible) R.string.viewer_btn_hide_bar else R.string.viewer_btn_show_bar
            )
        }

        btnDisconnect.setOnClickListener {
            manualDisconnect = true
            metricsHandler.removeCallbacks(reconnectRunnable)
            finish()
        }

        btnViewerReturnHome.setOnClickListener {
            manualDisconnect = true
            metricsHandler.removeCallbacks(reconnectRunnable)
            finish()
        }

        btnToggleAudio.setOnClickListener {
            val nextMuted = !audioPlayer.isMuted()
            audioPlayer.setMuted(nextMuted)
            updateAudioBadge()
            AppToast.makeText(
                this,
                getString(if (nextMuted) R.string.viewer_toast_audio_muted else R.string.viewer_toast_audio_on),
                AppToast.LENGTH_SHORT
            ).show()
        }

        btnKeyBack.setOnClickListener { sendKey(CastProtocol.KeyCode.BACK) }
        btnKeyHome.setOnClickListener { sendKey(CastProtocol.KeyCode.HOME) }
        btnKeyRecents.setOnClickListener { sendKey(CastProtocol.KeyCode.RECENTS) }

        btnTextInput.setOnClickListener { showRemoteTextDialog() }
        btnSendHandoff.setOnClickListener { showHandoffDialog() }
        btnRemoteApps.setOnClickListener { fetchAndShowRemoteApps(retried = false) }
    }

    override fun onConnected() {
        reconnectAttempts = 0
        metricsHandler.removeCallbacks(reconnectRunnable)
        val tok = sessionToken
        if (!tok.isNullOrBlank()) {
            wsClient.sendAuth(tok)
            wsClient.sendStreamStart(StreamStartPayload(role = CastProtocol.StreamRole.VIEWER, audio = true))
            wsClient.sendPing()
        }
        runOnUiThread {
            viewViewerLiveDot.setBackgroundResource(R.drawable.bg_dot_connected)
            tvStreamStats.text = getString(R.string.viewer_connected_waiting)
            updateWaitingOverlay(visible = true, ended = false)
        }
    }

    private fun updateWaitingOverlay(
        visible: Boolean,
        ended: Boolean = false,
        disconnected: Boolean = false,
        endedDeviceName: String = ""
    ) {
        viewerWaitingOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            val peerName = endedDeviceName.ifBlank { targetTitle.ifBlank { getString(R.string.viewer_default_remote) } }
            when {
                ended -> {
                    tvViewerWaitingTitle.text = getString(R.string.viewer_stream_ended_title, peerName)
                    tvViewerWaitingDesc.text = getString(R.string.viewer_stream_ended_desc, peerName)
                    btnViewerReturnHome.visibility = View.VISIBLE
                }
                disconnected -> {
                    tvViewerWaitingTitle.text = getString(R.string.viewer_disconnected_title)
                    tvViewerWaitingDesc.text = getString(R.string.viewer_disconnected_desc, peerName)
                    btnViewerReturnHome.visibility = View.VISIBLE
                }
                else -> {
                    tvViewerWaitingTitle.text = getString(R.string.viewer_waiting_overlay_title)
                    tvViewerWaitingDesc.text = getString(R.string.viewer_waiting_overlay_desc, peerName)
                    btnViewerReturnHome.visibility = View.GONE
                }
            }
        }
    }

    override fun onDisconnected(reason: String) {
        val hadVideo = hasReceivedVideoFrame
        hasReceivedVideoFrame = false
        currentFps = 0
        frameCounter.set(0)
        videoDecoderView.clearStream()
        val shouldAutoReconnect = !manualDisconnect &&
            !isFinishing &&
            !isDestroyed &&
            !sessionToken.isNullOrBlank() &&
            runtime.settingsStore.load().autoReconnect
        runOnUiThread {
            viewViewerLiveDot.setBackgroundResource(R.drawable.bg_dot_idle)
            if (shouldAutoReconnect) {
                reconnectAttempts++
                val delayMs = minOf(3_000L * reconnectAttempts.coerceAtMost(4), 10_000L)
                tvStreamStats.text = getString(R.string.viewer_reconnecting)
                updateWaitingOverlay(visible = true, disconnected = true)
                if (hadVideo && reconnectAttempts == 1) {
                    AppToast.makeText(this, getString(R.string.viewer_toast_stream_ended_or_lost), AppToast.LENGTH_SHORT).show()
                }
                metricsHandler.removeCallbacks(reconnectRunnable)
                metricsHandler.postDelayed(reconnectRunnable, delayMs)
            } else {
                tvStreamStats.text = getString(R.string.viewer_disconnected)
                updateWaitingOverlay(visible = true, disconnected = true)
            }
        }
    }

    private fun handleHostControlStateUpdate(nextCtrl: Boolean, nextChannel: String) {
        val wasAvailable = hostControlEnabled &&
            !hostControlChannel.equals(CastProtocol.ControlChannel.NONE, ignoreCase = true)
        hostControlEnabled = nextCtrl
        hostControlChannel = nextChannel
        val nowAvailable = hostControlEnabled &&
            !hostControlChannel.equals(CastProtocol.ControlChannel.NONE, ignoreCase = true)

        if (!nowAvailable) {
            if (remoteControlEnabled) {
                autoRestoreControlOnRecovery = true
                remoteControlEnabled = false
                updateControlToggleBadge()
            } else if (pairingAllowsControl && wasAvailable) {
                autoRestoreControlOnRecovery = true
            }
            updateControlLostBanner()
        } else {
            controlLostBanner.visibility = View.GONE
            if (!wasAvailable && pairingAllowsControl && autoRestoreControlOnRecovery) {
                remoteControlEnabled = true
                autoRestoreControlOnRecovery = false
                updateControlToggleBadge()
                AppToast.makeText(
                    this,
                    getString(R.string.viewer_toast_control_restored, deviceShortLabel()),
                    AppToast.LENGTH_SHORT
                ).show()
            } else {
                updateControlLostBanner()
            }
        }
    }

    override fun onTextEnvelope(envelope: WsEnvelope) {
        runOnUiThread {
            when (envelope.type) {
                CastProtocol.MsgType.AUTH_OK -> {
                    retriedSilentRenewal = false
                    AppToast.makeText(this, getString(R.string.viewer_toast_auth_ok), AppToast.LENGTH_SHORT).show()
                }
                CastProtocol.MsgType.AUTH_FAIL -> {
                    metricsHandler.removeCallbacks(reconnectRunnable)
                    sessionToken = null
                    val lookupKey = targetDeviceId.ifBlank { targetHost }
                    runtime.peerSessionManager.invalidateSessionToken(lookupKey)
                    if (!retriedSilentRenewal) {
                        retriedSilentRenewal = true
                        resolveTokenAndConnectAsync(forceRefresh = true)
                    } else {
                        remoteControlEnabled = false
                        updateControlToggleBadge()
                        AppToast.makeText(this, getString(R.string.viewer_toast_need_add_device), AppToast.LENGTH_LONG).show()
                    }
                }
                CastProtocol.MsgType.STREAM_ADJUST -> {
                    val adjust = StreamAdjustPayload.fromJson(envelope.payload)
                    currentBitrateKbps = adjust.targetBitrateKbps
                }
                CastProtocol.MsgType.HANDOFF_FILE_RECEIVED -> {
                    val name = envelope.payload.optString("fileName", getString(R.string.file_kind_regular))
                    AppToast.makeText(this, getString(R.string.viewer_toast_file_received, name), AppToast.LENGTH_SHORT).show()
                }
                CastProtocol.MsgType.ERROR -> {
                    val code = envelope.payload.optString("code", "").trim()
                    val msg = envelope.payload.optString("message", getString(R.string.viewer_toast_remote_denied))
                    when (code) {
                        ControlErrorCode.SINGLE_APP_CHANNEL_LOST -> {
                            handleHostControlStateUpdate(
                                nextCtrl = hostControlEnabled,
                                nextChannel = CastProtocol.ControlChannel.NONE
                            )
                            tvControlLostMessage.text = getString(R.string.viewer_toast_single_app_channel_lost)
                            controlLostBanner.visibility = View.VISIBLE
                            AppToast.makeText(
                                this,
                                getString(R.string.viewer_toast_single_app_channel_lost),
                                AppToast.LENGTH_LONG
                            ).show()
                            return@runOnUiThread
                        }
                        ControlErrorCode.ACCESSIBILITY_INACTIVE -> {
                            handleHostControlStateUpdate(
                                nextCtrl = hostControlEnabled,
                                nextChannel = CastProtocol.ControlChannel.NONE
                            )
                        }
                        ControlErrorCode.CONTROL_DISABLED -> {
                            handleHostControlStateUpdate(
                                nextCtrl = false,
                                nextChannel = hostControlChannel
                            )
                        }
                        ControlErrorCode.PERMISSION_DENIED -> {
                            pairingAllowsControl = false
                            remoteControlEnabled = false
                            updateControlToggleBadge()
                            updateControlLostBanner()
                        }
                    }
                    AppToast.makeText(this, msg, AppToast.LENGTH_SHORT).show()
                }
                CastProtocol.MsgType.STATUS_UPDATE -> {
                    val br = envelope.payload.optInt("bitrateKbps", 0)
                    if (br > 0) currentBitrateKbps = br
                    val streamInfoObj = envelope.payload.optJSONObject("streamInfo")
                    val srcName = streamInfoObj?.optString("sourceDeviceName", "")?.trim().orEmpty()
                        .ifBlank { envelope.payload.optString("sourceDeviceName", "").trim() }
                    if (srcName.isNotEmpty() && !srcName.equals(targetTitle, ignoreCase = true)) {
                        targetTitle = srcName
                        tvRemoteTitle.text = getString(R.string.viewer_title_fmt, getString(R.string.app_name), srcName)
                    }
                    val reportedDeviceType = envelope.payload.optString("deviceType", "").trim()
                    if (reportedDeviceType.isNotEmpty() && targetDeviceType.isBlank()) {
                        targetDeviceType = reportedDeviceType
                        updateDeviceTypeLabels()
                    }
                    if (envelope.payload.has("controlEnabled") ||
                        envelope.payload.has("controlChannel") ||
                        envelope.payload.has("accessibilityActive")
                    ) {
                        val nextCtrl = if (envelope.payload.has("controlEnabled")) {
                            envelope.payload.optBoolean("controlEnabled", hostControlEnabled)
                        } else {
                            hostControlEnabled
                        }
                        val nextChannel = resolveControlChannelFromStatus(envelope.payload, hostControlChannel)
                        handleHostControlStateUpdate(nextCtrl = nextCtrl, nextChannel = nextChannel)
                    }
                    val streamEndedFlag = envelope.payload.optBoolean("streamEnded", false)
                    val endedName = envelope.payload.optString("endedDeviceName", "").trim()
                        .ifBlank { srcName }
                    val streamingFalse = envelope.payload.has("streaming") && !envelope.payload.optBoolean("streaming", true)
                    if (streamEndedFlag || streamingFalse) {
                        val wasStreaming = hasReceivedVideoFrame || streamEndedFlag
                        hasReceivedVideoFrame = false
                        currentFps = 0
                        frameCounter.set(0)
                        videoDecoderView.clearStream()
                        viewViewerLiveDot.setBackgroundResource(R.drawable.bg_dot_idle)
                        if (wasStreaming) {
                            val displayName = endedName.ifBlank { targetTitle.ifBlank { getString(R.string.viewer_default_remote) } }
                            tvStreamStats.text = getString(R.string.viewer_stream_ended_stats, displayName)
                            updateWaitingOverlay(visible = true, ended = true, endedDeviceName = displayName)
                        } else {
                            tvStreamStats.text = getString(R.string.viewer_connected_waiting)
                            updateWaitingOverlay(visible = true, ended = false)
                        }
                    }
                    val msg = envelope.payload.optString("message", "")
                    if (msg.isNotBlank()) {
                        AppToast.makeText(this, msg, AppToast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    override fun onMediaFrame(frame: MediaFrame) {
        when (frame.header.frameType) {
            CastProtocol.FRAME_TYPE_VIDEO -> {
                hasReceivedVideoFrame = true
                if (viewerWaitingOverlay.visibility == View.VISIBLE) {
                    runOnUiThread {
                        viewViewerLiveDot.setBackgroundResource(R.drawable.bg_dot_connected)
                        viewerWaitingOverlay.visibility = View.GONE
                    }
                }
                videoDecoderView.submitFrame(frame)
            }
            CastProtocol.FRAME_TYPE_AUDIO -> {
                if (frame.header.codec == CastProtocol.CODEC_PCM_S16LE) {
                    val sampleRateHz = (frame.header.width * 100).coerceAtLeast(8_000)
                    val channels = frame.header.height.coerceIn(1, 2)
                    audioFrameCounter.incrementAndGet()
                    audioPlayer.enqueuePcmFrame(sampleRateHz, channels, frame.payload)
                }
            }
        }
    }

    private fun sendKey(keyCode: String) {
        if (!isHostControlAvailable) {
            showControlUnavailablePrompt()
            return
        }
        if (!remoteControlEnabled) {
            AppToast.makeText(this, getString(R.string.viewer_toast_view_only), AppToast.LENGTH_SHORT).show()
            return
        }
        if (sessionToken.isNullOrBlank()) {
            AppToast.makeText(this, getString(R.string.viewer_toast_need_add_device), AppToast.LENGTH_SHORT).show()
            return
        }
        Thread {
            wsClient.sendControlInput(
                ControlInputPayload(
                    action = CastProtocol.ControlAction.KEY_EVENT,
                    keyCode = keyCode
                )
            )
        }.start()
    }

    private fun requestRemoteAccessibilityEnable(retried: Boolean) {
        withDirectPeerAuth(forceRefresh = retried) { ip, port, token, lookupKey ->
            Thread {
                try {
                    val body = JSONObject().apply {
                        put("requesterName", runtime.localProfile.deviceName)
                    }
                    val (code, rawResp) = postJsonWithCode(
                        "http://$ip:$port/api/control/request-accessibility",
                        body.toString(),
                        token
                    )
                    if (code == 401 && !retried) {
                        runtime.peerSessionManager.invalidateSessionToken(lookupKey)
                        requestRemoteAccessibilityEnable(retried = true)
                        return@Thread
                    }
                    val ok = code in 200..299
                    val respJson = try { JSONObject(rawResp) } catch (_: Exception) { JSONObject() }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (ok) {
                            val notified = respJson.optBoolean("notified", true)
                            val throttled = respJson.optBoolean("throttled", false)
                            val toastMsg = when {
                                throttled -> getString(R.string.viewer_toast_control_request_throttled)
                                !notified -> getString(R.string.viewer_toast_control_manual_enable, deviceShortLabel())
                                else -> getString(R.string.viewer_toast_control_request_sent, deviceShortLabel())
                            }
                            AppToast.makeText(this, toastMsg, AppToast.LENGTH_LONG).show()
                        } else {
                            val err = respJson.optString("error", "HTTP $code")
                            AppToast.makeText(
                                this,
                                getString(R.string.viewer_toast_control_request_failed, err),
                                AppToast.LENGTH_LONG
                            ).show()
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            AppToast.makeText(
                                this,
                                getString(R.string.viewer_toast_control_request_failed, e.message ?: ""),
                                AppToast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }.start()
        }
    }

    private fun createStyledInput(hintText: String, initialValue: String = ""): EditText {
        return EditText(this).apply {
            hint = hintText
            setText(initialValue)
            isSingleLine = true
            setBackgroundResource(R.drawable.bg_input_light)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.text_muted))
            textSize = 15f
            setPadding(36, 26, 36, 26)
        }
    }

    private fun wrapDialogContent(vararg views: View): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(52, 24, 52, 12)
            views.forEachIndexed { idx, v ->
                if (idx > 0) {
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = 20 }
                    addView(v, lp)
                } else {
                    addView(v)
                }
            }
        }
    }

    private fun showRemoteTextDialog() {
        if (!isHostControlAvailable) {
            showControlUnavailablePrompt()
            return
        }
        if (!remoteControlEnabled) {
            AppToast.makeText(this, getString(R.string.viewer_toast_view_only), AppToast.LENGTH_SHORT).show()
            return
        }
        if (sessionToken.isNullOrBlank()) {
            AppToast.makeText(this, getString(R.string.viewer_toast_need_add_device), AppToast.LENGTH_SHORT).show()
            return
        }
        val etText = createStyledInput(getString(R.string.viewer_dialog_text_hint))
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.viewer_dialog_text_title))
            .setView(wrapDialogContent(etText))
            .setPositiveButton(getString(R.string.action_send)) { _, _ ->
                val text = etText.text.toString()
                if (text.isNotEmpty()) {
                    Thread {
                        wsClient.sendControlInput(
                            ControlInputPayload(
                                action = CastProtocol.ControlAction.TEXT_INPUT,
                                text = text
                            )
                        )
                    }.start()
                }
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .create()
        showTrackedDialog(dlg)
    }

    private fun showHandoffDialog() {
        val etContent = createStyledInput(
            getString(R.string.viewer_dialog_handoff_hint),
            runtime.handoffManager.readClipboard()
        )
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.viewer_dialog_handoff_title, targetTitle))
            .setView(wrapDialogContent(etContent))
            .setPositiveButton(getString(R.string.handoff_btn_open_url)) { _, _ ->
                val url = etContent.text.toString().trim()
                if (url.isNotEmpty()) {
                    val title = getString(R.string.handoff_from_device, runtime.localProfile.deviceName)
                    sendDirectHandoff(
                        type = CastProtocol.MsgType.HANDOFF_OPEN_URL,
                        payload = HandoffOpenUrlPayload(url = url, title = title).toJson(),
                        successToast = getString(R.string.viewer_toast_handoff_url_sent, targetTitle),
                        retried = false
                    )
                }
            }
            .setNeutralButton(getString(R.string.handoff_btn_clipboard)) { _, _ ->
                val text = etContent.text.toString()
                if (text.isNotEmpty()) {
                    sendDirectHandoff(
                        type = CastProtocol.MsgType.HANDOFF_CLIPBOARD,
                        payload = HandoffClipboardPayload(
                            text = text,
                            sourceDevice = runtime.localProfile.deviceName
                        ).toJson(),
                        successToast = getString(R.string.viewer_toast_handoff_clip_sent, targetTitle),
                        retried = false
                    )
                }
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .create()
        showTrackedDialog(dlg)
    }

    private fun sendDirectHandoff(
        type: String,
        payload: JSONObject,
        successToast: String,
        retried: Boolean
    ) {
        withDirectPeerAuth(forceRefresh = retried) { ip, port, token, lookupKey ->
            Thread {
                try {
                    val body = JSONObject().apply {
                        put("type", type)
                        put("payload", payload)
                    }
                    val (code, rawResp) = postJsonWithCode(
                        "http://$ip:$port/api/handoff",
                        body.toString(),
                        token
                    )
                    if (code == 401 && !retried) {
                        runtime.peerSessionManager.invalidateSessionToken(lookupKey)
                        sendDirectHandoff(type, payload, successToast, retried = true)
                        return@Thread
                    }
                    val respJson = try { JSONObject(rawResp) } catch (_: Exception) { JSONObject() }
                    val ok = code in 200..299 && respJson.optBoolean("ok", true)
                    val msg = respJson.optString("message", "").trim()
                        .ifBlank { respJson.optString("error", "").trim() }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        val toastText = if (ok) {
                            msg.ifBlank { successToast }
                        } else {
                            msg.ifBlank { getString(R.string.toast_send_failed, "HTTP $code") }
                        }
                        AppToast.makeText(this, toastText, AppToast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            AppToast.makeText(
                                this,
                                getString(R.string.toast_send_failed, e.message ?: ""),
                                AppToast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }.start()
        }
    }

    private fun fetchAndShowRemoteApps(retried: Boolean) {
        withDirectPeerAuth(forceRefresh = retried) { ip, port, token, lookupKey ->
            Thread {
                try {
                    val conn = (URL("http://$ip:$port/api/apps").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 5000
                        readTimeout = 5000
                        setRequestProperty(CastProtocol.HEADER_TOKEN, token)
                    }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val raw = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() } ?: "{}"
                    conn.disconnect()

                    if (code == 401 && !retried) {
                        runtime.peerSessionManager.invalidateSessionToken(lookupKey)
                        fetchAndShowRemoteApps(retried = true)
                        return@Thread
                    }

                    val json = JSONObject(raw)
                    val appsArr = json.optJSONArray("apps")
                    val apps = if (appsArr != null) AppEntry.listFromJsonArray(appsArr) else emptyList()

                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            showRemoteAppsDialog(apps)
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            AppToast.makeText(
                                this,
                                getString(R.string.toast_remote_apps_failed, e.message ?: ""),
                                AppToast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }.start()
        }
    }

    private fun showRemoteAppsDialog(apps: List<AppEntry>) {
        if (apps.isEmpty()) {
            AppToast.makeText(this, getString(R.string.viewer_toast_apps_empty), AppToast.LENGTH_SHORT).show()
            return
        }
        lateinit var dialog: AlertDialog
        val rv = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@RemoteViewerActivity, 3)
            setPadding(24, 16, 24, 16)
            adapter = AppGridAdapter { app ->
                launchRemoteAppInCurrentStream(app, retried = false)
                dialog.dismiss()
            }.also { it.submitList(apps) }
        }

        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.viewer_dialog_apps_title, apps.size))
            .setView(rv)
            .setNegativeButton(getString(R.string.action_close), null)
            .create()
        showTrackedDialog(dialog)
    }

    /**
     * While already watching the peer, launching an app switches it in the foreground
     * (`autoStartCast = false`, `displayMode = MIRROR`) directly on the source device without
     * restarting capture, reopening the viewer, or changing the remote-control toggle.
     */
    private fun launchRemoteAppInCurrentStream(app: AppEntry, retried: Boolean) {
        val payload = HandoffLaunchAppPayload(
            packageName = app.packageName,
            appName = app.appName,
            autoStartCast = false,
            displayMode = CastProtocol.DisplayMode.MIRROR
        ).toJson()
        sendDirectHandoff(
            type = CastProtocol.MsgType.HANDOFF_LAUNCH_APP,
            payload = payload,
            successToast = getString(R.string.viewer_toast_app_switched, targetTitle, app.appName),
            retried = retried
        )
    }

    companion object {
        @Volatile
        var isActiveViewer: Boolean = false
            private set
        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_DEVICE_ID = "extra_device_id"
        const val EXTRA_DEVICE_TYPE = "extra_device_type"
        const val EXTRA_SOURCE_IP = "extra_source_ip"
        const val EXTRA_SOURCE_PORT = "extra_source_port"
        const val EXTRA_SESSION_TOKEN = "extra_session_token"
        const val EXTRA_CONTROL_ENABLED = "extra_control_enabled"
        const val EXTRA_HOST_CONTROL_ENABLED = "extra_host_control_enabled"
        const val EXTRA_HOST_ACCESSIBILITY_ACTIVE = "extra_host_accessibility_active"
        const val EXTRA_HOST_CONTROL_CHANNEL = "extra_host_control_channel"
        const val EXTRA_PAIRING_ALLOWS_CONTROL = "extra_pairing_allows_control"

        internal const val DEVICE_CAT_PHONE = "phone"
        internal const val DEVICE_CAT_PC = "pc"
        internal const val DEVICE_CAT_QUEST = "quest"
        internal const val DEVICE_CAT_TV = "tv"
        internal const val DEVICE_CAT_OTHER = "other"

        private const val METRICS_INTERVAL_MS = 2_000L

        internal fun shouldAutoEnableControl(
            pairingAllowsControl: Boolean,
            hostControlEnabled: Boolean,
            hostAccessibilityActive: Boolean
        ): Boolean {
            return pairingAllowsControl && hostControlEnabled && hostAccessibilityActive
        }

        internal fun shouldAutoEnableControl(
            pairingAllowsControl: Boolean,
            hostControlEnabled: Boolean,
            hostControlChannel: String
        ): Boolean {
            return pairingAllowsControl &&
                hostControlEnabled &&
                !hostControlChannel.equals(CastProtocol.ControlChannel.NONE, ignoreCase = true)
        }

        internal fun resolveControlChannelFromStatus(payload: JSONObject, fallback: String): String {
            if (payload.has("controlChannel")) {
                val raw = payload.optString("controlChannel", "").trim().lowercase(Locale.US)
                if (raw == CastProtocol.ControlChannel.SHIZUKU ||
                    raw == CastProtocol.ControlChannel.ACCESSIBILITY ||
                    raw == CastProtocol.ControlChannel.NONE
                ) {
                    return raw
                }
            }
            if (payload.has("accessibilityActive")) {
                return if (payload.optBoolean("accessibilityActive", false)) {
                    CastProtocol.ControlChannel.ACCESSIBILITY
                } else {
                    CastProtocol.ControlChannel.NONE
                }
            }
            return fallback
        }

        internal fun normalizeDeviceCategory(rawDeviceType: String?): String {
            val upper = rawDeviceType?.trim()?.uppercase(Locale.US).orEmpty()
            return when {
                upper == CastProtocol.DeviceType.PHONE || upper == "ANDROID" || upper == "MOBILE" -> DEVICE_CAT_PHONE
                upper == CastProtocol.DeviceType.PC || upper == "DESKTOP" || upper == "WINDOWS" || upper == "MAC" -> DEVICE_CAT_PC
                upper == CastProtocol.DeviceType.QUEST || upper == "VR" -> DEVICE_CAT_QUEST
                upper == CastProtocol.DeviceType.TV || upper == "ANDROID_TV" -> DEVICE_CAT_TV
                else -> DEVICE_CAT_OTHER
            }
        }
    }
}
