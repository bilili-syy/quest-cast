package com.questcast.app.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.ViewFlipper
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.os.LocaleListCompat
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import com.questcast.app.BuildConfig
import com.questcast.app.R
import com.questcast.app.control.CastAccessibilityService
import com.questcast.app.control.ShizukuControlManager
import com.questcast.app.control.ShizukuStatus
import com.questcast.app.data.AppSettingsStore
import com.questcast.app.data.PeerTokenResult
import com.questcast.app.data.TrustedDevice
import com.questcast.app.data.TrustedOutgoingPeer
import com.questcast.app.discovery.DeviceProfileDetector
import com.questcast.app.discovery.PeerInfo
import com.questcast.app.protocol.AppEntry
import com.questcast.app.protocol.ApprovalDecision
import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.HandoffClipboardPayload
import com.questcast.app.protocol.HandoffLaunchAppPayload
import com.questcast.app.protocol.HandoffOpenUrlPayload
import com.questcast.app.protocol.PendingPairRequest
import com.questcast.app.streaming.CastReceiverService
import com.questcast.app.streaming.CastRuntime
import com.questcast.app.streaming.ScreenCaptureService
import com.questcast.app.streaming.UnifiedTrustedDevice
import com.questcast.app.update.UpdateArtifact
import com.questcast.app.update.UpdateChecker
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import android.widget.CheckBox

class MainActivity : AppCompatActivity() {

    private lateinit var runtime: CastRuntime
    private lateinit var peerAdapter: PeerAdapter
    private lateinit var controlPeerAdapter: PeerAdapter
    private lateinit var remoteAppsAdapter: AppGridAdapter
    private lateinit var localAppsAdapter: AppGridAdapter
    private lateinit var receivedFileAdapter: ReceivedFileAdapter

    // Navigation & Live Status Pill (Shared across Phone / Quest / TV layouts)
    private lateinit var navContainers: List<LinearLayout>
    private lateinit var navIcons: List<ImageView>
    private lateinit var navLabels: List<TextView>
    private lateinit var sidebarStatusPill: LinearLayout
    private lateinit var viewStatusDot: View
    private lateinit var tvSidebarStatus: TextView
    private lateinit var pageFlipper: ViewFlipper

    // Page 0: Home Hero, Live Status Strip & Bento
    private lateinit var tvHomeOnlineCount: TextView
    private lateinit var tvHomeSessionState: TextView
    private lateinit var tvHomeTrustedCount: TextView
    private lateinit var tvHomeControlMode: TextView
    private lateinit var btnHomeAddDevice: MaterialButton
    private lateinit var btnHomeQuickCast: TextView
    private lateinit var cardHomeCast: View
    private lateinit var cardHomeHandoff: View
    private lateinit var cardHomeControl: View
    private lateinit var btnHomeStartControl: View

    // Page 1: Cast
    private lateinit var tvCastLivePill: TextView
    private lateinit var qualityPills: List<TextView>
    private lateinit var switchAudioSync: SwitchMaterial
    private lateinit var tvCastAudioAbrStatus: TextView
    private lateinit var btnToggleCast: TextView
    private lateinit var boxCopyWebUrl: View
    private var btnShowLocalQr: View? = null
    private lateinit var tvWebUrl: TextView
    private lateinit var btnScanPeers: MaterialButton
    private lateinit var btnManualConnect: MaterialButton
    private lateinit var tvPeersEmpty: TextView
    private lateinit var rvPeers: RecyclerView

    // Page 2: App Handoff
    private lateinit var btnPickHandoffPeer: TextView
    private lateinit var etQuickHandoff: EditText
    private lateinit var btnQuickOpenUrl: MaterialButton
    private lateinit var btnQuickClipboard: MaterialButton
    private lateinit var tvLastHandoff: TextView
    private lateinit var btnBrowseRemoteApps: MaterialButton
    private lateinit var displayModePills: List<TextView>
    private lateinit var tvDisplayModeNote: TextView
    private lateinit var tvRemoteAppsHint: TextView
    private lateinit var rvRemoteApps: RecyclerView
    private lateinit var tvReceivedFilesCount: TextView
    private lateinit var btnPickAndSendFile: MaterialButton
    private lateinit var btnRefreshReceivedFiles: MaterialButton
    private lateinit var progressFileUpload: ProgressBar
    private lateinit var tvFileUploadStatus: TextView
    private lateinit var tvReceivedFilesEmpty: TextView
    private lateinit var rvReceivedFiles: RecyclerView
    private lateinit var headerLocalApps: View
    private lateinit var tvLocalAppsCount: TextView
    private lateinit var tvLocalAppsChevron: TextView
    private lateinit var rvLocalApps: RecyclerView

    // Page 3: Screen Control
    private lateinit var switchRemoteControl: SwitchMaterial
    private lateinit var tvAccessibilityStatus: TextView
    private var tvQuestControlNote: TextView? = null
    private lateinit var btnOpenAccessibility: MaterialButton
    private lateinit var btnEmergencyStop: TextView
    private lateinit var btnControlManualConnect: MaterialButton
    private lateinit var tvControlPeersEmpty: TextView
    private lateinit var rvControlPeers: RecyclerView

    // Page 4: Settings (Add Device, Trusted Devices, Device Prefs, About/Update/Logs, Advanced & FAQ)
    private lateinit var tvDeviceBadge: TextView
    private lateinit var tvDeviceName: TextView
    private lateinit var btnEditDeviceName: MaterialButton
    private lateinit var tvSettingsLanIp: TextView
    private lateinit var switchReceiverService: SwitchMaterial
    private lateinit var switchAutoReconnect: SwitchMaterial
    private lateinit var tvShizukuStatusBadge: TextView
    private lateinit var tvShizukuGuide: TextView
    private lateinit var btnShizukuAction: MaterialButton
    private lateinit var languagePills: List<TextView>
    private lateinit var btnSettingsAddDevice: MaterialButton
    private lateinit var tvActiveSessionsBadge: TextView
    private lateinit var tvPairedSessionsList: TextView
    private lateinit var btnDisconnectAllPaired: MaterialButton
    private lateinit var tvTrustedDevicesEmpty: TextView
    private lateinit var llTrustedDevicesContainer: LinearLayout
    private lateinit var tvAppVersionInfo: TextView
    private lateinit var tvAboutMeta: TextView
    private lateinit var btnCheckUpdate: MaterialButton
    private lateinit var btnExportLogs: MaterialButton
    private lateinit var btnShowOnboarding: MaterialButton
    private lateinit var headerAdvancedSettings: View
    private lateinit var tvAdvancedChevron: TextView
    private lateinit var containerAdvancedSettings: View
    private lateinit var codecPills: List<TextView>
    private lateinit var etUpdateManifestUrl: EditText
    private lateinit var btnSaveUpdateUrl: MaterialButton
    private lateinit var tvServerStatus: TextView
    private lateinit var headerFaq1: View
    private lateinit var tvFaq1Chevron: TextView
    private lateinit var tvFaq1Body: TextView
    private lateinit var headerFaq2: View
    private lateinit var tvFaq2Chevron: TextView
    private lateinit var tvFaq2Body: TextView
    private lateinit var headerFaq3: View
    private lateinit var tvFaq3Chevron: TextView
    private lateinit var tvFaq3Body: TextView

    private var onboardingNotifButtonRef: MaterialButton? = null

    private data class QualityPreset(
        val key: String,
        val labelResId: Int,
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrate: Int
    )

    private val qualityPresets = listOf(
        QualityPreset(AppSettingsStore.QUALITY_720P_30, R.string.quality_720p30, 1280, 720, 30, 4_000_000),
        QualityPreset(AppSettingsStore.QUALITY_1080P_30, R.string.quality_1080p30, 1920, 1080, 30, 6_500_000),
        QualityPreset(AppSettingsStore.QUALITY_1080P_60, R.string.quality_1080p60, 1920, 1080, 60, 10_000_000)
    )

    private val codecOptions = listOf(
        CastProtocol.StreamCodecName.H264,
        CastProtocol.StreamCodecName.JPEG
    )

    private val languageOptions = listOf(
        AppSettingsStore.LANG_SYSTEM,
        AppSettingsStore.LANG_ZH,
        AppSettingsStore.LANG_EN
    )

    private val displayModeOptions = listOf(
        CastProtocol.DisplayMode.MIRROR,
        CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP
    )

    private data class CastTarget(
        val deviceId: String,
        val name: String,
        val ip: String,
        val port: Int
    )

    private var selectedPageIndex = 0
    private var selectedQualityIndex = 0
    private var selectedCodecIndex = 0
    private var selectedLanguageIndex = 0
    private var selectedDisplayModeIndex = 0
    private var audioSyncWanted = true
    private var suppressSwitchCallbacks = false
    private var latestPeers: List<PeerInfo> = emptyList()
    private var selectedHandoffPeerId: String? = null
    private var activeRemoteAppsPeer: PeerInfo? = null
    private var targetPeerShizukuReady: Boolean? = null
    private var lastProbedShizukuPeerKey: String = ""
    private var lastProbedShizukuAtMs: Long = 0L
    private val probingPeerShizuku = java.util.concurrent.atomic.AtomicBoolean(false)
    private var pendingCastTarget: CastTarget? = null
    private var controlAuthDialogRef: AlertDialog? = null
    private val trackedDialogs = LinkedHashSet<AlertDialog>()
    @Volatile
    private var isActivityForeground = false

    private val runtimeListener: () -> Unit = {
        runOnUiThread {
            renderRuntimeState()
            refreshReceivedFilesList()
        }
    }

    private val peersListener: (List<PeerInfo>) -> Unit = { peers ->
        runOnUiThread { renderPeers(peers) }
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val preset = qualityPresets.getOrElse(selectedQualityIndex) { qualityPresets[0] }
            val codec = codecOptions.getOrElse(selectedCodecIndex) { codecOptions[0] }
            val hasRecordAudio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            val enableAudio = audioSyncWanted && hasRecordAudio
            val target = pendingCastTarget
            val startIntent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_DATA_INTENT, result.data)
                putExtra(ScreenCaptureService.EXTRA_WIDTH, preset.width)
                putExtra(ScreenCaptureService.EXTRA_HEIGHT, preset.height)
                putExtra(ScreenCaptureService.EXTRA_FPS, preset.fps)
                putExtra(ScreenCaptureService.EXTRA_BITRATE, preset.bitrate)
                putExtra(ScreenCaptureService.EXTRA_CODEC, codec)
                putExtra(ScreenCaptureService.EXTRA_AUDIO_ENABLED, enableAudio)
                if (target != null) {
                    putExtra(ScreenCaptureService.EXTRA_TARGET_IP, target.ip)
                    putExtra(ScreenCaptureService.EXTRA_TARGET_PORT, target.port)
                    putExtra(ScreenCaptureService.EXTRA_TARGET_DEVICE_ID, target.deviceId)
                    putExtra(ScreenCaptureService.EXTRA_TARGET_NAME, target.name)
                }
            }
            ContextCompat.startForegroundService(this, startIntent)
            val audioLabel = getString(
                if (enableAudio) R.string.toast_cast_started_audio else R.string.toast_cast_started_video_only
            )
            val msg = if (target != null) {
                getString(R.string.toast_cast_started_to_target, target.name, getString(preset.labelResId), audioLabel)
            } else {
                getString(R.string.toast_cast_started, getString(preset.labelResId), audioLabel)
            }
            AppToast.makeText(this, msg, AppToast.LENGTH_SHORT).show()
        } else {
            pendingCastTarget = null
            AppToast.makeText(this, getString(R.string.toast_cast_cancelled), AppToast.LENGTH_SHORT).show()
        }
    }

    private val recordAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            AppToast.makeText(this, getString(R.string.toast_audio_perm_denied), AppToast.LENGTH_SHORT).show()
        }
        launchMediaProjectionPrompt()
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            handlePickedFileForUpload(uri)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        onboardingNotifButtonRef?.let { btn ->
            if (granted) {
                btn.text = getString(R.string.onboarding_notif_granted)
                btn.isEnabled = false
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = CastRuntime.getInstance(applicationContext)
        val savedSettings = runtime.settingsStore.load()
        applyAppLanguageIfNeeded(savedSettings.language)

        setContentView(R.layout.activity_main)

        selectedQualityIndex = qualityPresets.indexOfFirst { it.key == savedSettings.qualityPreset }.coerceAtLeast(0)
        selectedCodecIndex = codecOptions.indexOfFirst { it == savedSettings.codecMode }.coerceAtLeast(0)
        selectedLanguageIndex = languageOptions.indexOfFirst { it == savedSettings.language }.coerceAtLeast(0)

        bindViews()
        installDpadFocusAnimations()
        setupLists()
        setupActions()
        selectPage(0)
        renderQualityAndCodecPills()
        renderLanguagePills()
        renderDisplayModePills()

        etUpdateManifestUrl.setText(savedSettings.updateManifestUrl)
        suppressSwitchCallbacks = true
        switchAutoReconnect.isChecked = savedSettings.autoReconnect
        if (savedSettings.backgroundReceiver && !CastReceiverService.isRunning()) {
            try {
                CastReceiverService.start(this)
            } catch (_: Exception) {
            }
        }
        switchReceiverService.isChecked = savedSettings.backgroundReceiver || CastReceiverService.isRunning()
        switchRemoteControl.isChecked = runtime.safetyGuard.isControlEnabled()
        suppressSwitchCallbacks = false

        runtime.startServices()
        loadLocalAppsPreview()
        refreshReceivedFilesList()

        if (!savedSettings.onboardingCompleted) {
            showOnboardingDialog(markCompletedOnClose = true)
        } else if (!notifPromptAttemptedThisProcess &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPromptAttemptedThisProcess = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (savedSettings.updateManifestUrl.isNotBlank()) {
            checkForUpdateAsync(silent = true)
        }
    }

    override fun onStart() {
        super.onStart()
        isActivityForeground = true
        runtime.setPairApprovalHandler { pending -> confirmIncomingPairRequest(pending) }
        runtime.onControlAuthorizationNeeded = { _, message ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    showControlAuthorizationDialog(message)
                }
            }
        }
        runtime.onIncomingPublisherStarted = { info ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed && isActivityForeground && !RemoteViewerActivity.isActiveViewer) {
                    val pairingAllowsControl =
                        runtime.pairingManager.listTrustedDevices().firstOrNull { it.deviceId == info.clientId }?.allowControl == true ||
                            runtime.peerSessionManager.findPeer(info.clientId)?.allowControl == true
                    val initialControl = RemoteViewerActivity.shouldAutoEnableControl(
                        pairingAllowsControl = pairingAllowsControl,
                        hostControlEnabled = info.controlEnabled,
                        hostControlChannel = info.controlChannel
                    )
                    val resolvedSourcePort =
                        runtime.peerRegistry.getOnlinePeers().firstOrNull { it.deviceId == info.clientId }?.httpPort
                            ?: runtime.peerSessionManager.findPeer(info.clientId)?.httpPort
                            ?: runtime.peerRegistry.getOnlinePeers().firstOrNull { it.ipAddress == info.clientIp }?.httpPort
                            ?: CastProtocol.DEFAULT_HTTP_PORT
                    runtime.prewarmReversePeerSessionAsync(
                        peerDeviceId = info.clientId,
                        peerIp = info.clientIp,
                        peerPort = resolvedSourcePort
                    )
                    AppToast.makeText(
                        this,
                        getString(R.string.toast_incoming_cast_opening, info.sourceDeviceName),
                        AppToast.LENGTH_SHORT
                    ).show()
                    openRemoteViewer(
                        host = "127.0.0.1",
                        port = runtime.httpServer.getBoundPort(),
                        title = info.sourceDeviceName,
                        deviceId = info.clientId,
                        deviceType = info.clientType,
                        sourceIp = info.clientIp,
                        sourcePort = resolvedSourcePort,
                        sessionToken = runtime.issueLocalLoopbackToken(),
                        controlEnabled = initialControl,
                        hostControlEnabled = info.controlEnabled,
                        hostAccessibilityActive = info.accessibilityActive,
                        hostControlChannel = info.controlChannel,
                        pairingAllowsControl = pairingAllowsControl
                    )
                }
            }
        }
        runtime.addStateListener(runtimeListener)
        runtime.peerRegistry.addListener(peersListener)
        runtime.refreshNetworkProfile()
        renderRuntimeState()
        renderPeers(runtime.peerRegistry.getOnlinePeers())
        refreshReceivedFilesList()
    }

    override fun onResume() {
        super.onResume()
        renderRuntimeState()
    }

    override fun onStop() {
        super.onStop()
        isActivityForeground = false
        runtime.setPairApprovalHandler(null)
        runtime.onControlAuthorizationNeeded = null
        runtime.onIncomingPublisherStarted = null
        runtime.removeStateListener(runtimeListener)
        runtime.peerRegistry.removeListener(peersListener)
        dismissAllTrackedDialogs()
        AppToast.dismissInline(this)
    }

    override fun onDestroy() {
        dismissAllTrackedDialogs()
        AppToast.dismissInline(this)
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
        controlAuthDialogRef = null
        onboardingNotifButtonRef = null
    }

    private fun bindViews() {
        navContainers = listOf(
            findViewById(R.id.navHome),
            findViewById(R.id.navCast),
            findViewById(R.id.navHandoff),
            findViewById(R.id.navControl),
            findViewById(R.id.navSettings)
        )
        navIcons = listOf(
            findViewById(R.id.ivNavHome),
            findViewById(R.id.ivNavCast),
            findViewById(R.id.ivNavHandoff),
            findViewById(R.id.ivNavControl),
            findViewById(R.id.ivNavSettings)
        )
        navLabels = listOf(
            findViewById(R.id.tvNavHome),
            findViewById(R.id.tvNavCast),
            findViewById(R.id.tvNavHandoff),
            findViewById(R.id.tvNavControl),
            findViewById(R.id.tvNavSettings)
        )
        sidebarStatusPill = findViewById(R.id.sidebarStatusPill)
        viewStatusDot = findViewById(R.id.viewStatusDot)
        tvSidebarStatus = findViewById(R.id.tvSidebarStatus)
        pageFlipper = findViewById(R.id.pageFlipper)

        // Page 0
        tvHomeOnlineCount = findViewById(R.id.tvHomeOnlineCount)
        tvHomeSessionState = findViewById(R.id.tvHomeSessionState)
        tvHomeTrustedCount = findViewById(R.id.tvHomeTrustedCount)
        tvHomeControlMode = findViewById(R.id.tvHomeControlMode)
        btnHomeAddDevice = findViewById(R.id.btnHomeAddDevice)
        btnHomeQuickCast = findViewById(R.id.btnHomeQuickCast)
        cardHomeCast = findViewById(R.id.cardHomeCast)
        cardHomeHandoff = findViewById(R.id.cardHomeHandoff)
        cardHomeControl = findViewById(R.id.cardHomeControl)
        btnHomeStartControl = findViewById(R.id.btnHomeStartControl)

        // Page 1
        tvCastLivePill = findViewById(R.id.tvCastLivePill)
        qualityPills = listOf(
            findViewById(R.id.pillQuality720p30),
            findViewById(R.id.pillQuality1080p30),
            findViewById(R.id.pillQuality1080p60)
        )
        switchAudioSync = findViewById(R.id.switchAudioSync)
        tvCastAudioAbrStatus = findViewById(R.id.tvCastAudioAbrStatus)
        btnToggleCast = findViewById(R.id.btnToggleCast)
        boxCopyWebUrl = findViewById(R.id.boxCopyWebUrl)
        btnShowLocalQr = findViewById(R.id.btnShowLocalQr)
        tvWebUrl = findViewById(R.id.tvWebUrl)
        btnScanPeers = findViewById(R.id.btnScanPeers)
        btnManualConnect = findViewById(R.id.btnManualConnect)
        tvPeersEmpty = findViewById(R.id.tvPeersEmpty)
        rvPeers = findViewById(R.id.rvPeers)

        // Page 2
        btnPickHandoffPeer = findViewById(R.id.btnPickHandoffPeer)
        etQuickHandoff = findViewById(R.id.etQuickHandoff)
        btnQuickOpenUrl = findViewById(R.id.btnQuickOpenUrl)
        btnQuickClipboard = findViewById(R.id.btnQuickClipboard)
        tvLastHandoff = findViewById(R.id.tvLastHandoff)
        btnBrowseRemoteApps = findViewById(R.id.btnBrowseRemoteApps)
        displayModePills = listOf(
            findViewById(R.id.pillDisplayMirror),
            findViewById(R.id.pillDisplayVirtual)
        )
        tvDisplayModeNote = findViewById(R.id.tvDisplayModeNote)
        tvRemoteAppsHint = findViewById(R.id.tvRemoteAppsHint)
        rvRemoteApps = findViewById(R.id.rvRemoteApps)
        tvReceivedFilesCount = findViewById(R.id.tvReceivedFilesCount)
        btnPickAndSendFile = findViewById(R.id.btnPickAndSendFile)
        btnRefreshReceivedFiles = findViewById(R.id.btnRefreshReceivedFiles)
        progressFileUpload = findViewById(R.id.progressFileUpload)
        tvFileUploadStatus = findViewById(R.id.tvFileUploadStatus)
        tvReceivedFilesEmpty = findViewById(R.id.tvReceivedFilesEmpty)
        rvReceivedFiles = findViewById(R.id.rvReceivedFiles)
        headerLocalApps = findViewById(R.id.headerLocalApps)
        tvLocalAppsCount = findViewById(R.id.tvLocalAppsCount)
        tvLocalAppsChevron = findViewById(R.id.tvLocalAppsChevron)
        rvLocalApps = findViewById(R.id.rvLocalApps)

        // Page 3
        switchRemoteControl = findViewById(R.id.switchRemoteControl)
        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        tvQuestControlNote = findViewById(R.id.tvQuestControlNote)
        val isQuestDevice = DeviceProfileDetector.detectDeviceType(this) == CastProtocol.DeviceType.QUEST
        if (isQuestDevice) {
            tvQuestControlNote?.visibility = View.VISIBLE
            findViewById<View?>(R.id.boxAccKeepAliveTip)?.visibility = View.GONE
        }
        findViewById<View?>(R.id.btnOpenAppInfoKeepAlive)?.setOnClickListener {
            openAppInfoSettings()
        }
        btnOpenAccessibility = findViewById(R.id.btnOpenAccessibility)
        btnEmergencyStop = findViewById(R.id.btnEmergencyStop)
        btnControlManualConnect = findViewById(R.id.btnControlManualConnect)
        tvControlPeersEmpty = findViewById(R.id.tvControlPeersEmpty)
        rvControlPeers = findViewById(R.id.rvControlPeers)

        // Page 4
        tvDeviceBadge = findViewById(R.id.tvDeviceBadge)
        tvDeviceName = findViewById(R.id.tvDeviceName)
        btnEditDeviceName = findViewById(R.id.btnEditDeviceName)
        tvSettingsLanIp = findViewById(R.id.tvSettingsLanIp)
        switchReceiverService = findViewById(R.id.switchReceiverService)
        switchAutoReconnect = findViewById(R.id.switchAutoReconnect)
        tvShizukuStatusBadge = findViewById(R.id.tvShizukuStatusBadge)
        tvShizukuGuide = findViewById(R.id.tvShizukuGuide)
        btnShizukuAction = findViewById(R.id.btnShizukuAction)
        languagePills = listOf(
            findViewById(R.id.pillLangSystem),
            findViewById(R.id.pillLangZh),
            findViewById(R.id.pillLangEn)
        )
        btnSettingsAddDevice = findViewById(R.id.btnSettingsAddDevice)
        tvActiveSessionsBadge = findViewById(R.id.tvActiveSessionsBadge)
        tvPairedSessionsList = findViewById(R.id.tvPairedSessionsList)
        btnDisconnectAllPaired = findViewById(R.id.btnDisconnectAllPaired)
        tvTrustedDevicesEmpty = findViewById(R.id.tvTrustedDevicesEmpty)
        llTrustedDevicesContainer = findViewById(R.id.llTrustedDevicesContainer)
        tvAppVersionInfo = findViewById(R.id.tvAppVersionInfo)
        tvAboutMeta = findViewById(R.id.tvAboutMeta)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        btnExportLogs = findViewById(R.id.btnExportLogs)
        btnShowOnboarding = findViewById(R.id.btnShowOnboarding)
        headerAdvancedSettings = findViewById(R.id.headerAdvancedSettings)
        tvAdvancedChevron = findViewById(R.id.tvAdvancedChevron)
        containerAdvancedSettings = findViewById(R.id.containerAdvancedSettings)
        codecPills = listOf(
            findViewById(R.id.pillCodecH264),
            findViewById(R.id.pillCodecJpeg)
        )
        etUpdateManifestUrl = findViewById(R.id.etUpdateManifestUrl)
        btnSaveUpdateUrl = findViewById(R.id.btnSaveUpdateUrl)
        tvServerStatus = findViewById(R.id.tvServerStatus)
        headerFaq1 = findViewById(R.id.headerFaq1)
        tvFaq1Chevron = findViewById(R.id.tvFaq1Chevron)
        tvFaq1Body = findViewById(R.id.tvFaq1Body)
        headerFaq2 = findViewById(R.id.headerFaq2)
        tvFaq2Chevron = findViewById(R.id.tvFaq2Chevron)
        tvFaq2Body = findViewById(R.id.tvFaq2Body)
        headerFaq3 = findViewById(R.id.headerFaq3)
        tvFaq3Chevron = findViewById(R.id.tvFaq3Chevron)
        tvFaq3Body = findViewById(R.id.tvFaq3Body)
    }

    private fun installDpadFocusAnimations() {
        val views = buildList<View> {
            addAll(navContainers)
            add(sidebarStatusPill)
            add(btnHomeQuickCast); add(btnHomeAddDevice); add(cardHomeCast); add(cardHomeHandoff); add(cardHomeControl); add(btnHomeStartControl)
            addAll(qualityPills)
            add(btnToggleCast); add(boxCopyWebUrl); add(btnScanPeers); add(btnManualConnect)
            btnShowLocalQr?.let { add(it) }
            add(btnPickHandoffPeer); add(btnQuickOpenUrl); add(btnQuickClipboard); add(btnBrowseRemoteApps)
            addAll(displayModePills)
            add(btnPickAndSendFile); add(btnRefreshReceivedFiles)
            add(btnOpenAccessibility); add(btnEmergencyStop); add(btnControlManualConnect)
            add(btnSettingsAddDevice); add(btnDisconnectAllPaired); add(btnEditDeviceName)
            addAll(languagePills)
            add(btnCheckUpdate); add(btnExportLogs); add(btnShowOnboarding)
            add(headerAdvancedSettings); addAll(codecPills); add(btnSaveUpdateUrl)
            add(headerFaq1); add(headerFaq2); add(headerFaq3)
        }
        installFocusScale(*views.toTypedArray())
    }

    private fun setupLists() {
        peerAdapter = PeerAdapter(actionLabel = getString(R.string.peer_action_watch)) { peer ->
            withPeerToken(peer, wantControl = false) { token ->
                val pairedControl = runtime.peerSessionManager.findPeer(peer.deviceId)?.allowControl == true
                openRemoteViewer(
                    host = peer.ipAddress,
                    port = peer.httpPort,
                    title = peer.deviceName,
                    deviceId = peer.deviceId,
                    deviceType = peer.deviceType,
                    sourceIp = peer.ipAddress,
                    sourcePort = peer.httpPort,
                    sessionToken = token,
                    controlEnabled = false,
                    pairingAllowsControl = pairedControl
                )
            }
        }
        rvPeers.layoutManager = LinearLayoutManager(this)
        rvPeers.adapter = peerAdapter

        controlPeerAdapter = PeerAdapter(actionLabel = getString(R.string.peer_action_control)) { peer ->
            withPeerToken(peer, wantControl = true) { token ->
                openRemoteViewer(
                    host = peer.ipAddress,
                    port = peer.httpPort,
                    title = peer.deviceName,
                    deviceId = peer.deviceId,
                    deviceType = peer.deviceType,
                    sourceIp = peer.ipAddress,
                    sourcePort = peer.httpPort,
                    sessionToken = token,
                    controlEnabled = true,
                    pairingAllowsControl = true
                )
            }
        }
        rvControlPeers.layoutManager = LinearLayoutManager(this)
        rvControlPeers.adapter = controlPeerAdapter

        val gridCols = if (resources.configuration.screenWidthDp >= 720) 4 else 3
        remoteAppsAdapter = AppGridAdapter { app ->
            val target = activeRemoteAppsPeer ?: resolveHandoffTargetPeer()
            if (target == null) {
                AppToast.makeText(this, getString(R.string.toast_select_target_first), AppToast.LENGTH_SHORT).show()
                return@AppGridAdapter
            }
            withPeerToken(target, wantControl = true) { token ->
                launchRemoteAppAndOpenViewer(target, token, app)
            }
        }
        rvRemoteApps.layoutManager = GridLayoutManager(this, gridCols)
        rvRemoteApps.adapter = remoteAppsAdapter

        localAppsAdapter = AppGridAdapter { app ->
            AppToast.makeText(
                this,
                getString(R.string.toast_local_app_shareable, app.appName),
                AppToast.LENGTH_SHORT
            ).show()
        }
        rvLocalApps.layoutManager = GridLayoutManager(this, gridCols)
        rvLocalApps.adapter = localAppsAdapter

        receivedFileAdapter = ReceivedFileAdapter(
            onOpenOrInstall = { entry ->
                val file = runtime.fileTransferStore.findFile(entry.fileId)
                if (file == null) {
                    AppToast.makeText(this, getString(R.string.toast_file_missing), AppToast.LENGTH_SHORT).show()
                    refreshReceivedFilesList()
                } else {
                    val ok = if (entry.isApk) {
                        runtime.handoffManager.installApk(file)
                    } else {
                        runtime.handoffManager.openFile(file)
                    }
                    if (!ok) {
                        AppToast.makeText(
                            this,
                            getString(R.string.toast_file_open_failed, entry.fileName),
                            AppToast.LENGTH_SHORT
                        ).show()
                    }
                }
            },
            onDelete = { entry ->
                runtime.fileTransferStore.deleteFile(entry.fileId)
                refreshReceivedFilesList()
                AppToast.makeText(this, getString(R.string.toast_file_deleted, entry.fileName), AppToast.LENGTH_SHORT).show()
            }
        )
        rvReceivedFiles.layoutManager = LinearLayoutManager(this)
        rvReceivedFiles.adapter = receivedFileAdapter
    }

    private fun setupActions() {
        navContainers.forEachIndexed { index, container ->
            container.setOnClickListener { selectPage(index) }
        }

        sidebarStatusPill.setOnClickListener { selectPage(1) }

        // Home Live Status CTA & Bento cards
        btnHomeQuickCast.setOnClickListener {
            selectPage(1)
            if (!runtime.isStreaming) {
                startCastFlow()
            }
        }
        btnHomeAddDevice.setOnClickListener { showAddDeviceDialog() }
        cardHomeCast.setOnClickListener { selectPage(1) }
        cardHomeHandoff.setOnClickListener { selectPage(2) }
        cardHomeControl.setOnClickListener { selectPage(3) }
        btnHomeStartControl.setOnClickListener { selectPage(3) }

        // Quality & Codec pill selectors (persisted to AppSettingsStore)
        qualityPills.forEachIndexed { idx, view ->
            view.setOnClickListener {
                val preset = qualityPresets.getOrElse(idx) { qualityPresets[0] }
                selectedQualityIndex = idx
                runtime.settingsStore.update { it.copy(qualityPreset = preset.key) }
                renderQualityAndCodecPills()
            }
        }
        codecPills.forEachIndexed { idx, view ->
            view.setOnClickListener {
                selectedCodecIndex = idx
                val codec = codecOptions.getOrElse(idx) { CastProtocol.StreamCodecName.H264 }
                runtime.settingsStore.update { it.copy(codecMode = codec) }
                renderQualityAndCodecPills()
            }
        }
        languagePills.forEachIndexed { idx, view ->
            view.setOnClickListener {
                selectedLanguageIndex = idx
                val lang = languageOptions.getOrElse(idx) { AppSettingsStore.LANG_SYSTEM }
                runtime.settingsStore.update { it.copy(language = lang) }
                renderLanguagePills()
                applyAppLanguageIfNeeded(lang)
            }
        }

        switchAudioSync.setOnCheckedChangeListener { _, isChecked ->
            audioSyncWanted = isChecked
        }

        displayModePills.forEachIndexed { idx, view ->
            view.setOnClickListener {
                if (idx == 1 && !isVirtualSingleAppOptionEnabled()) {
                    probeHandoffPeerShizukuAsync(resolveHandoffTargetPeer(), force = true)
                    AppToast.makeText(
                        this,
                        getString(R.string.handoff_mode_virtual_requires_shizuku),
                        AppToast.LENGTH_SHORT
                    ).show()
                    selectedDisplayModeIndex = 0
                    renderDisplayModePills()
                    return@setOnClickListener
                }
                selectedDisplayModeIndex = idx
                renderDisplayModePills()
            }
        }

        headerLocalApps.setOnClickListener {
            val nextVisible = rvLocalApps.visibility != View.VISIBLE
            rvLocalApps.visibility = if (nextVisible) View.VISIBLE else View.GONE
            tvLocalAppsChevron.text = getString(
                if (nextVisible) R.string.action_collapse else R.string.action_expand
            )
        }

        btnToggleCast.setOnClickListener {
            if (runtime.isStreaming) {
                ScreenCaptureService.stopCapture(this)
                AppToast.makeText(this, getString(R.string.toast_cast_stopped), AppToast.LENGTH_SHORT).show()
            } else {
                startCastFlow()
            }
        }

        boxCopyWebUrl.setOnClickListener {
            val url = tvWebUrl.text.toString()
            copyUrlToClipboard(url)
        }

        btnShowLocalQr?.setOnClickListener {
            showAddDeviceDialog()
        }

        btnScanPeers.setOnClickListener {
            runtime.refreshNetworkProfile()
            runtime.discoveryEngine.sendProbeNow()
            AppToast.makeText(this, getString(R.string.toast_scanning_peers), AppToast.LENGTH_SHORT).show()
        }

        btnManualConnect.setOnClickListener { showAddDeviceDialog() }
        btnControlManualConnect.setOnClickListener { showAddDeviceDialog(defaultWantControl = true) }

        btnPickHandoffPeer.setOnClickListener { showPeerPickerDialog() }
        btnQuickOpenUrl.setOnClickListener { sendQuickHandoff(isUrl = true) }
        btnQuickClipboard.setOnClickListener { sendQuickHandoff(isUrl = false) }
        btnBrowseRemoteApps.setOnClickListener { startBrowseRemoteAppsFlow() }
        btnPickAndSendFile.setOnClickListener {
            if (resolveHandoffTargetPeer() == null) {
                runtime.discoveryEngine.sendProbeNow()
                AppToast.makeText(this, getString(R.string.toast_select_target_rescan), AppToast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            filePickerLauncher.launch(arrayOf("*/*"))
        }
        btnRefreshReceivedFiles.setOnClickListener {
            refreshReceivedFilesList()
            AppToast.makeText(this, getString(R.string.toast_files_refreshed), AppToast.LENGTH_SHORT).show()
        }

        switchRemoteControl.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            if (runtime.safetyGuard.isControlEnabled() != isChecked) {
                runtime.setRemoteControlEnabled(isChecked)
                if (isChecked) {
                    // Keep foreground receiver service active while remote control is enabled to
                    // reduce background process eviction on MIUI / Android devices.
                    if (!CastReceiverService.isRunning()) {
                        try {
                            CastReceiverService.start(this)
                            runtime.settingsStore.update { it.copy(backgroundReceiver = true) }
                        } catch (_: Exception) {
                        }
                    }
                    if (!CastAccessibilityService.isRunning()) {
                        if (!runtime.settingsStore.load().accessibilityGuideShown) {
                            showAccessibilityKeepAliveGuideDialog()
                        } else {
                            AppToast.makeText(this, getString(R.string.toast_enable_acc_hint), AppToast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }

        btnOpenAccessibility.setOnClickListener {
            openAccessibilityFlowWithOptionalGuide()
        }

        btnEmergencyStop.setOnClickListener {
            runtime.emergencyStop()
            AppToast.makeText(this, getString(R.string.toast_emergency_stop), AppToast.LENGTH_LONG).show()
        }

        btnSettingsAddDevice.setOnClickListener {
            showAddDeviceDialog()
        }

        btnDisconnectAllPaired.setOnClickListener {
            runtime.revokeAllPairedSessions()
            renderRuntimeState()
            AppToast.makeText(this, getString(R.string.toast_all_sessions_revoked), AppToast.LENGTH_SHORT).show()
        }

        switchReceiverService.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            runtime.settingsStore.update { it.copy(backgroundReceiver = isChecked) }
            if (isChecked) {
                CastReceiverService.start(this)
                AppToast.makeText(this, getString(R.string.toast_receiver_started), AppToast.LENGTH_SHORT).show()
            } else {
                CastReceiverService.stop(this)
                AppToast.makeText(this, getString(R.string.toast_receiver_stopped), AppToast.LENGTH_SHORT).show()
            }
        }

        switchAutoReconnect.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            runtime.settingsStore.update { it.copy(autoReconnect = isChecked) }
        }

        btnShizukuAction.setOnClickListener {
            handleShizukuActionClick()
        }

        btnEditDeviceName.setOnClickListener { showEditDeviceNameDialog() }
        btnCheckUpdate.setOnClickListener { checkForUpdateAsync(silent = false) }
        btnExportLogs.setOnClickListener { exportDiagnosticsLogAndShare() }
        btnShowOnboarding.setOnClickListener { showOnboardingDialog(markCompletedOnClose = false) }
        btnSaveUpdateUrl.setOnClickListener {
            val url = etUpdateManifestUrl.text.toString().trim()
            runtime.settingsStore.update { it.copy(updateManifestUrl = url) }
            AppToast.makeText(this, getString(R.string.toast_update_url_saved), AppToast.LENGTH_SHORT).show()
        }

        // Collapsible Advanced Settings & FAQ toggles
        headerAdvancedSettings.setOnClickListener {
            val nextVisible = containerAdvancedSettings.visibility != View.VISIBLE
            containerAdvancedSettings.visibility = if (nextVisible) View.VISIBLE else View.GONE
            tvAdvancedChevron.text = if (nextVisible) getString(R.string.action_collapse) else getString(R.string.action_expand)
        }

        setupFaqToggle(headerFaq1, tvFaq1Body, tvFaq1Chevron)
        setupFaqToggle(headerFaq2, tvFaq2Body, tvFaq2Chevron)
        setupFaqToggle(headerFaq3, tvFaq3Body, tvFaq3Chevron)
    }

    private fun copyUrlToClipboard(url: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), url))
        AppToast.makeText(this, getString(R.string.toast_url_copied, url), AppToast.LENGTH_SHORT).show()
    }

    private fun setupFaqToggle(header: View, body: TextView, chevron: TextView) {
        header.setOnClickListener {
            val nextVisible = body.visibility != View.VISIBLE
            body.visibility = if (nextVisible) View.VISIBLE else View.GONE
            chevron.text = if (nextVisible) "▴" else "▾"
        }
    }

    private fun selectPage(index: Int) {
        selectedPageIndex = index.coerceIn(0, navContainers.lastIndex)
        pageFlipper.displayedChild = selectedPageIndex

        val activeColor = ContextCompat.getColor(this, R.color.brand_indigo)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_nav_inactive)

        navContainers.forEachIndexed { idx, container ->
            val active = idx == selectedPageIndex
            container.setBackgroundResource(if (active) R.drawable.bg_nav_item_active else R.drawable.bg_nav_item_inactive)
            ImageViewCompat.setImageTintList(
                navIcons[idx],
                ColorStateList.valueOf(if (active) activeColor else inactiveColor)
            )
            navLabels[idx].setTextColor(if (active) activeColor else inactiveColor)
            navLabels[idx].setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
        if (selectedPageIndex == 2) {
            probeHandoffPeerShizukuAsync(resolveHandoffTargetPeer(), force = true)
        }
    }

    private fun renderQualityAndCodecPills() {
        val activeColor = ContextCompat.getColor(this, R.color.brand_indigo)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_nav_inactive)

        qualityPills.forEachIndexed { idx, tv ->
            val active = idx == selectedQualityIndex
            tv.setBackgroundResource(if (active) R.drawable.bg_segment_active else R.drawable.bg_segment_inactive)
            tv.setTextColor(if (active) activeColor else inactiveColor)
            tv.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
        codecPills.forEachIndexed { idx, tv ->
            val active = idx == selectedCodecIndex
            tv.setBackgroundResource(if (active) R.drawable.bg_segment_active else R.drawable.bg_segment_inactive)
            tv.setTextColor(if (active) activeColor else inactiveColor)
            tv.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun renderLanguagePills() {
        val activeColor = ContextCompat.getColor(this, R.color.brand_indigo)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_nav_inactive)
        languagePills.forEachIndexed { idx, tv ->
            val active = idx == selectedLanguageIndex
            tv.setBackgroundResource(if (active) R.drawable.bg_segment_active else R.drawable.bg_segment_inactive)
            tv.setTextColor(if (active) activeColor else inactiveColor)
            tv.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun applyAppLanguageIfNeeded(lang: String) {
        val target = when (AppSettingsStore.normalizeLanguage(lang)) {
            AppSettingsStore.LANG_ZH -> LocaleListCompat.forLanguageTags("zh-CN")
            AppSettingsStore.LANG_EN -> LocaleListCompat.forLanguageTags("en")
            else -> LocaleListCompat.getEmptyLocaleList()
        }
        val current = AppCompatDelegate.getApplicationLocales()
        if (current.toLanguageTags() != target.toLanguageTags()) {
            AppCompatDelegate.setApplicationLocales(target)
        }
    }

    private fun isVirtualSingleAppOptionEnabled(): Boolean {
        val shizukuReady = targetPeerShizukuReady ?: runtime.shizukuManager.isReadyForControl()
        return com.questcast.app.handoff.VirtualDisplayLaunchPolicy.isSingleAppWindowSelectable(shizukuReady)
    }

    private fun probeHandoffPeerShizukuAsync(peer: PeerInfo?, force: Boolean = false) {
        if (peer == null) {
            targetPeerShizukuReady = null
            lastProbedShizukuPeerKey = ""
            lastProbedShizukuAtMs = 0L
            renderDisplayModePills()
            return
        }
        val key = "${peer.deviceId}@${peer.ipAddress}:${peer.httpPort}"
        val now = System.currentTimeMillis()
        val samePeer = key == lastProbedShizukuPeerKey
        if (!force && samePeer && targetPeerShizukuReady != null && (now - lastProbedShizukuAtMs) < 3_000L) {
            return
        }
        if (!probingPeerShizuku.compareAndSet(false, true)) return
        lastProbedShizukuPeerKey = key
        lastProbedShizukuAtMs = now
        Thread({
            try {
                val conn = (URL("http://${peer.ipAddress}:${peer.httpPort}/api/info").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 2500
                    readTimeout = 2500
                }
                val code = conn.responseCode
                val raw = if (code in 200..299) {
                    conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                } else {
                    "{}"
                }
                conn.disconnect()
                val json = JSONObject(raw)
                val ready = json.optBoolean("shizukuReady", false) ||
                    json.optString("controlChannel", "").equals(CastProtocol.ControlChannel.SHIZUKU, ignoreCase = true)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && key == lastProbedShizukuPeerKey) {
                        targetPeerShizukuReady = ready
                        renderDisplayModePills()
                    }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && key == lastProbedShizukuPeerKey) {
                        targetPeerShizukuReady = false
                        renderDisplayModePills()
                    }
                }
            } finally {
                probingPeerShizuku.set(false)
            }
        }, "QuestCast-ProbePeerShizuku").apply {
            isDaemon = true
            start()
        }
    }

    private fun renderDisplayModePills() {
        val virtualAllowed = isVirtualSingleAppOptionEnabled()
        if (!virtualAllowed && selectedDisplayModeIndex == 1) {
            selectedDisplayModeIndex = 0
        }
        val activeColor = ContextCompat.getColor(this, R.color.brand_indigo)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_nav_inactive)
        val disabledColor = ContextCompat.getColor(this, R.color.text_muted)
        displayModePills.forEachIndexed { idx, tv ->
            val disabled = idx == 1 && !virtualAllowed
            val active = idx == selectedDisplayModeIndex && !disabled
            tv.alpha = if (disabled) 0.45f else 1.0f
            tv.setBackgroundResource(if (active) R.drawable.bg_segment_active else R.drawable.bg_segment_inactive)
            tv.setTextColor(
                when {
                    disabled -> disabledColor
                    active -> activeColor
                    else -> inactiveColor
                }
            )
            tv.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
        tvDisplayModeNote.text = getString(
            if (virtualAllowed) R.string.handoff_mode_virtual_ready else R.string.handoff_mode_virtual_requires_shizuku
        )
        tvDisplayModeNote.setTextColor(
            ContextCompat.getColor(
                this,
                if (virtualAllowed) R.color.accent_green_dark else R.color.text_muted
            )
        )
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Exception) {
            AppToast.makeText(this, getString(R.string.toast_acc_open_failed), AppToast.LENGTH_SHORT).show()
        }
    }

    private fun openAppInfoSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(intent)
        } catch (_: Exception) {
            openAccessibilitySettings()
        }
    }

    private fun openAccessibilityFlowWithOptionalGuide() {
        if (!runtime.settingsStore.load().accessibilityGuideShown) {
            showAccessibilityKeepAliveGuideDialog()
        } else {
            openAccessibilitySettings()
        }
    }

    private fun showAccessibilityKeepAliveGuideDialog() {
        runtime.settingsStore.update { it.copy(accessibilityGuideShown = true) }
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.acc_guide_title))
            .setMessage(getString(R.string.acc_guide_body))
            .setPositiveButton(getString(R.string.acc_guide_btn_accessibility)) { _, _ ->
                openAccessibilitySettings()
            }
            .setNeutralButton(getString(R.string.acc_guide_btn_app_info)) { _, _ ->
                openAppInfoSettings()
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .create()
        showTrackedDialog(dlg)
    }

    private fun showControlAuthorizationDialog(reasonMessage: String) {
        if (controlAuthDialogRef?.isShowing == true) return
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.control_auth_prompt_title))
            .setMessage(getString(R.string.control_auth_prompt_body, reasonMessage))
            .setPositiveButton(getString(R.string.control_auth_prompt_btn)) { _, _ ->
                runtime.setRemoteControlEnabled(true)
                if (!CastAccessibilityService.isRunning()) {
                    openAccessibilityFlowWithOptionalGuide()
                }
            }
            .setNegativeButton(getString(R.string.control_auth_prompt_deny), null)
            .create()
        controlAuthDialogRef = dlg
        showTrackedDialog(dlg) { controlAuthDialogRef = null }
    }

    private fun startCastFlow() {
        val onlinePeers = runtime.peerRegistry.getOnlinePeers()
        runtime.peerSessionManager.syncDiscoveredPeers(onlinePeers)
        val trustedPeers = runtime.peerSessionManager.listTrustedOutgoingPeers()

        // If exactly 1 trusted PC/TV/peer exists, automatically target it!
        val preferred = runtime.peerSessionManager.getPreferredTargetPeer(onlinePeers)
        if (preferred != null) {
            pendingCastTarget = CastTarget(
                deviceId = preferred.peerDeviceId,
                name = preferred.peerName,
                ip = preferred.lastIp,
                port = preferred.httpPort
            )
            startCastWithOptionalAudioPermission()
            return
        }

        // Build unified chooser if there are multiple trusted targets or online untrusted peers
        val trustedById = trustedPeers.associateBy { it.peerDeviceId }
        val choices = mutableListOf<Pair<String, () -> Unit>>()
        for (tp in trustedPeers) {
            val live = onlinePeers.firstOrNull { it.deviceId == tp.peerDeviceId }
            val effIp = live?.ipAddress ?: tp.lastIp
            val effPort = live?.httpPort ?: tp.httpPort
            val label = "${tp.peerName} (${friendlyDeviceType(tp.peerType)} · $effIp · ${getString(R.string.cast_chooser_trusted_tag)})"
            choices.add(label to {
                pendingCastTarget = CastTarget(tp.peerDeviceId, tp.peerName, effIp, effPort)
                startCastWithOptionalAudioPermission()
            })
        }
        for (op in onlinePeers) {
            if (trustedById.containsKey(op.deviceId)) continue
            val label = "${op.deviceName} (${friendlyDeviceType(op.deviceType)} · ${op.ipAddress} · ${getString(R.string.cast_chooser_untrusted_tag)})"
            choices.add(label to {
                showAddDeviceDialog(
                    prefillIp = op.ipAddress,
                    prefillPort = op.httpPort,
                    prefillPeerId = op.deviceId,
                    prefillPeerName = op.deviceName,
                    prefillPeerType = op.deviceType,
                    defaultWantControl = true
                ) { peer, _ ->
                    pendingCastTarget = CastTarget(peer.peerDeviceId, peer.peerName, peer.lastIp, peer.httpPort)
                    startCastWithOptionalAudioPermission()
                }
            })
        }

        if (choices.isEmpty()) {
            pendingCastTarget = null
            startCastWithOptionalAudioPermission()
            return
        }

        choices.add(getString(R.string.cast_chooser_local_only) to {
            pendingCastTarget = null
            startCastWithOptionalAudioPermission()
        })

        val chooserDlg = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.cast_chooser_title))
            .setItems(choices.map { it.first }.toTypedArray()) { _, which ->
                choices[which].second.invoke()
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .create()
        showTrackedDialog(chooserDlg)
    }

    private fun startCastWithOptionalAudioPermission() {
        if (audioSyncWanted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return
            }
        }
        launchMediaProjectionPrompt()
    }

    private fun launchMediaProjectionPrompt() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun friendlyDeviceType(raw: String): String = when (raw.uppercase()) {
        "QUEST" -> getString(R.string.device_type_quest)
        "TV" -> getString(R.string.device_type_tv)
        "PHONE" -> getString(R.string.device_type_phone)
        "TABLET" -> getString(R.string.device_type_tablet)
        "DESKTOP", "PC", "WINDOWS", "MACOS", "LINUX" -> getString(R.string.device_type_desktop)
        else -> getString(R.string.device_type_generic)
    }

    private fun currentWebUrl(): String {
        val profile = runtime.localProfile
        return "http://${profile.ipAddress}:${CastProtocol.DEFAULT_HTTP_PORT}"
    }

    private fun renderRuntimeState() {
        val profile = runtime.localProfile
        val clients = runtime.httpServer.connectedClientCount()
        val serverRunning = runtime.httpServer.isRunning()
        val webUrl = currentWebUrl()

        val sessions = runtime.listActiveSessions()
        val unifiedTrusted = runtime.listUnifiedTrustedDevices(latestPeers)
        val onlineUnifiedCount = unifiedTrusted.count { it.isOnline }

        tvDeviceBadge.text = friendlyDeviceType(profile.deviceType)
        tvDeviceName.text = profile.deviceName
        tvWebUrl.text = webUrl
        tvSettingsLanIp.text = getString(R.string.settings_lan_ip_fmt, profile.ipAddress, webUrl)
        tvHomeTrustedCount.text = if (unifiedTrusted.isEmpty()) {
            getString(R.string.home_trusted_none)
        } else {
            getString(R.string.home_trusted_count, unifiedTrusted.size)
        }
        tvActiveSessionsBadge.text = getString(R.string.settings_sessions_badge, unifiedTrusted.size, onlineUnifiedCount)
        tvPairedSessionsList.text = if (unifiedTrusted.isEmpty()) {
            getString(R.string.settings_sessions_empty)
        } else {
            unifiedTrusted.joinToString("\n") { d ->
                val ipLabel = d.ipAddress.ifBlank { getString(R.string.settings_session_lan) }
                val onlineLabel = getString(
                    if (d.isOnline) R.string.settings_trusted_online else R.string.settings_trusted_offline
                )
                val permLabel = getString(
                    if (d.allowControl) R.string.settings_session_perm_control else R.string.settings_session_perm_view
                )
                "• ${d.displayName} (${friendlyDeviceType(d.deviceType)} · $ipLabel) · $onlineLabel · $permLabel"
            }
        }
        btnDisconnectAllPaired.isEnabled = sessions.isNotEmpty() || clients > 0

        // Technical info tucked inside collapsible Advanced Settings
        tvServerStatus.text = if (serverRunning) {
            getString(
                R.string.settings_server_status_running,
                CastProtocol.DEFAULT_HTTP_PORT,
                CastProtocol.DEFAULT_DISCOVERY_PORT,
                CastProtocol.PROTOCOL_VERSION,
                runtime.activeCodec
            )
        } else {
            getString(R.string.settings_server_status_stopped)
        }

        if (runtime.isStreaming) {
            val qualityTag = when {
                runtime.streamHeight >= 1080 && runtime.streamFps >= 60 -> getString(R.string.quality_tag_ultra)
                runtime.streamHeight >= 1080 -> getString(R.string.quality_tag_hd)
                else -> getString(R.string.quality_tag_smooth)
            }
            btnToggleCast.text = getString(R.string.cast_btn_stop, qualityTag)
            btnToggleCast.setBackgroundResource(R.drawable.bg_danger_btn)
            tvCastLivePill.text = getString(R.string.cast_live_pill_casting)
            tvCastLivePill.setBackgroundResource(R.drawable.bg_pill_badge_green)
            tvCastLivePill.setTextColor(ContextCompat.getColor(this, R.color.accent_green_dark))
            val audioState = getString(
                if (runtime.audioSyncActive) R.string.cast_audio_active else R.string.cast_audio_video_only
            )
            tvCastAudioAbrStatus.text = getString(R.string.cast_abr_streaming, audioState)

            tvHomeSessionState.text = getString(R.string.home_session_casting)
            tvHomeSessionState.setTextColor(ContextCompat.getColor(this, R.color.accent_green_dark))
            btnHomeQuickCast.text = getString(R.string.home_btn_casting_view)
        } else {
            btnToggleCast.text = getString(R.string.cast_btn_start)
            btnToggleCast.setBackgroundResource(R.drawable.bg_primary_gradient_btn)
            tvCastLivePill.text = getString(R.string.status_idle_ready)
            tvCastLivePill.setBackgroundResource(R.drawable.bg_pill_badge)
            tvCastLivePill.setTextColor(ContextCompat.getColor(this, R.color.brand_indigo))
            tvCastAudioAbrStatus.text = getString(R.string.cast_audio_desc)

            tvHomeSessionState.text = if (clients > 0) {
                getString(R.string.status_connected_clients, clients)
            } else {
                getString(R.string.home_session_idle)
            }
            tvHomeSessionState.setTextColor(ContextCompat.getColor(this, R.color.brand_indigo))
            btnHomeQuickCast.text = getString(R.string.home_btn_quick_cast)
        }

        if (switchRemoteControl.isChecked != runtime.safetyGuard.isControlEnabled()) {
            suppressSwitchCallbacks = true
            switchRemoteControl.isChecked = runtime.safetyGuard.isControlEnabled()
            suppressSwitchCallbacks = false
        }

        val activeChannel = runtime.activeControlChannel()
        val accActive = CastAccessibilityService.isRunning()
        val accAuthorizedInSettings = !accActive && CastAccessibilityService.isEnabledInSystemSettings(this)
        when {
            activeChannel == CastProtocol.ControlChannel.SHIZUKU -> {
                tvAccessibilityStatus.text = getString(R.string.control_shizuku_active_running)
                tvAccessibilityStatus.setBackgroundResource(R.drawable.bg_pill_badge_green)
                tvAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green_dark))
            }
            accActive -> {
                tvAccessibilityStatus.text = getString(R.string.control_acc_active_running)
                tvAccessibilityStatus.setBackgroundResource(R.drawable.bg_pill_badge_green)
                tvAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green_dark))
            }
            accAuthorizedInSettings -> {
                tvAccessibilityStatus.text = getString(R.string.control_acc_reconnecting)
                tvAccessibilityStatus.setBackgroundResource(R.drawable.bg_pill_badge_amber)
                tvAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
            }
            else -> {
                tvAccessibilityStatus.text = getString(R.string.control_acc_disabled)
                tvAccessibilityStatus.setBackgroundResource(R.drawable.bg_pill_badge_amber)
                tvAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
            }
        }

        // Home status strip control mode indicator: 稳定模式 / 无障碍模式 / 未开启
        when (activeChannel) {
            CastProtocol.ControlChannel.SHIZUKU -> {
                tvHomeControlMode.text = getString(R.string.control_mode_shizuku)
                tvHomeControlMode.setTextColor(ContextCompat.getColor(this, R.color.accent_green_dark))
            }
            CastProtocol.ControlChannel.ACCESSIBILITY -> {
                tvHomeControlMode.text = getString(R.string.control_mode_accessibility)
                tvHomeControlMode.setTextColor(ContextCompat.getColor(this, R.color.brand_indigo))
            }
            else -> {
                tvHomeControlMode.text = getString(R.string.control_mode_none)
                tvHomeControlMode.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }

        renderShizukuSettingsCard()
        renderDisplayModePills()
        probeHandoffPeerShizukuAsync(resolveHandoffTargetPeer())

        if (runtime.lastHandoffMessage.isNotBlank()) {
            tvLastHandoff.text = getString(R.string.handoff_last_fmt, runtime.lastHandoffMessage)
        }

        // Version, real MIT license, honest feedback channel & Trusted Devices
        tvAppVersionInfo.text = getString(
            R.string.settings_version_line,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE,
            BuildConfig.BUILD_COMMIT
        )
        val feedbackDisplay = BuildConfig.FEEDBACK_URL.trim().ifEmpty {
            getString(R.string.settings_feedback_local)
        }
        tvAboutMeta.text = getString(
            R.string.settings_about_meta_fmt,
            BuildConfig.APP_LICENSE,
            feedbackDisplay
        )
        renderTrustedDevices()

        updateSidebarStatusPill(serverRunning, clients)
    }

    private fun renderShizukuSettingsCard() {
        val xiaomiExtra = if (ShizukuControlManager.isXiaomiFamily()) {
            "\n" + getString(R.string.settings_shizuku_xiaomi_extra)
        } else {
            ""
        }
        when (runtime.shizukuManager.getStatus()) {
            ShizukuStatus.READY -> {
                tvShizukuStatusBadge.text = getString(R.string.shizuku_status_ready)
                tvShizukuStatusBadge.setBackgroundResource(R.drawable.bg_pill_badge_green)
                tvShizukuStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green_dark))
                tvShizukuGuide.text = getString(R.string.settings_shizuku_guide_ready) + xiaomiExtra
                btnShizukuAction.text = getString(R.string.settings_shizuku_btn_recheck)
            }
            ShizukuStatus.INJECTION_BLOCKED -> {
                tvShizukuStatusBadge.text = getString(R.string.shizuku_status_injection_blocked)
                tvShizukuStatusBadge.setBackgroundResource(R.drawable.bg_pill_badge_amber)
                tvShizukuStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                val reason = runtime.shizukuManager.injectionBlockedReason.ifBlank {
                    getString(R.string.settings_shizuku_xiaomi_extra)
                }
                tvShizukuGuide.text = reason
                btnShizukuAction.text = getString(R.string.settings_shizuku_btn_recheck)
            }
            ShizukuStatus.CONNECTING -> {
                tvShizukuStatusBadge.text = getString(R.string.shizuku_status_connecting)
                tvShizukuStatusBadge.setBackgroundResource(R.drawable.bg_pill_badge)
                tvShizukuStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.brand_indigo))
                tvShizukuGuide.text = getString(R.string.settings_shizuku_guide_ready) + xiaomiExtra
                btnShizukuAction.text = getString(R.string.settings_shizuku_btn_recheck)
            }
            ShizukuStatus.UNAUTHORIZED -> {
                tvShizukuStatusBadge.text = getString(R.string.shizuku_status_unauthorized)
                tvShizukuStatusBadge.setBackgroundResource(R.drawable.bg_pill_badge_amber)
                tvShizukuStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                tvShizukuGuide.text = getString(R.string.settings_shizuku_guide_unauthorized) + xiaomiExtra
                btnShizukuAction.text = getString(R.string.settings_shizuku_btn_authorize)
            }
            ShizukuStatus.NOT_RUNNING -> {
                tvShizukuStatusBadge.text = getString(R.string.shizuku_status_not_running)
                tvShizukuStatusBadge.setBackgroundResource(R.drawable.bg_pill_badge_amber)
                tvShizukuStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                tvShizukuGuide.text = getString(R.string.settings_shizuku_guide_not_running) + xiaomiExtra
                btnShizukuAction.text = getString(R.string.settings_shizuku_btn_open)
            }
            ShizukuStatus.NOT_INSTALLED -> {
                tvShizukuStatusBadge.text = getString(R.string.shizuku_status_not_installed)
                tvShizukuStatusBadge.setBackgroundResource(R.drawable.bg_pill_badge_amber)
                tvShizukuStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                tvShizukuGuide.text = getString(R.string.settings_shizuku_guide_not_installed) + xiaomiExtra
                btnShizukuAction.text = getString(R.string.settings_shizuku_btn_guide)
            }
        }
    }

    private fun handleShizukuActionClick() {
        when (runtime.shizukuManager.getStatus()) {
            ShizukuStatus.UNAUTHORIZED -> {
                runtime.shizukuManager.requestPermission()
            }
            ShizukuStatus.NOT_RUNNING -> {
                if (!runtime.shizukuManager.openShizukuApp()) {
                    showShizukuGuideDialog()
                }
            }
            ShizukuStatus.NOT_INSTALLED -> {
                showShizukuGuideDialog()
            }
            ShizukuStatus.INJECTION_BLOCKED -> {
                runtime.shizukuManager.clearInjectionBlock()
                runtime.shizukuManager.ensureServiceBound()
                renderRuntimeState()
            }
            ShizukuStatus.CONNECTING,
            ShizukuStatus.READY -> {
                runtime.shizukuManager.ensureServiceBound()
                renderRuntimeState()
            }
        }
    }

    private fun showShizukuGuideDialog() {
        val baseBody = getString(R.string.shizuku_guide_dialog_body)
        val fullBody = if (ShizukuControlManager.isXiaomiFamily()) {
            "$baseBody\n${getString(R.string.shizuku_guide_dialog_xiaomi_extra)}"
        } else {
            baseBody
        }
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.shizuku_guide_dialog_title))
            .setMessage(fullBody)
            .setPositiveButton(getString(R.string.action_close), null)
            .create()
        showTrackedDialog(dlg)
    }

    private fun renderTrustedDevices() {
        val unified = runtime.listUnifiedTrustedDevices(latestPeers)
        if (unified.isEmpty()) {
            tvTrustedDevicesEmpty.visibility = View.VISIBLE
            llTrustedDevicesContainer.visibility = View.GONE
            llTrustedDevicesContainer.removeAllViews()
            return
        }
        tvTrustedDevicesEmpty.visibility = View.GONE
        llTrustedDevicesContainer.visibility = View.VISIBLE
        llTrustedDevicesContainer.removeAllViews()

        val dp = resources.displayMetrics.density

        unified.forEachIndexed { rowIndex, device ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_pin_box)
                setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rowIndex > 0) topMargin = (8 * dp).toInt()
                }
            }

            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val statusDot = View(this).apply {
                setBackgroundResource(if (device.isOnline) R.drawable.bg_dot_connected else R.drawable.bg_dot_idle)
                layoutParams = LinearLayout.LayoutParams((10 * dp).toInt(), (10 * dp).toInt()).apply {
                    marginEnd = (8 * dp).toInt()
                }
            }
            val titleTv = TextView(this).apply {
                text = "${device.displayName} · ${friendlyDeviceType(device.deviceType)}"
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val onlineBadge = TextView(this).apply {
                text = getString(
                    if (device.isOnline) R.string.settings_trusted_online else R.string.settings_trusted_offline
                )
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setPadding((9 * dp).toInt(), (3 * dp).toInt(), (9 * dp).toInt(), (3 * dp).toInt())
                if (device.isOnline) {
                    setBackgroundResource(R.drawable.bg_pill_badge_green)
                    setTextColor(ContextCompat.getColor(context, R.color.accent_green_dark))
                } else {
                    setBackgroundResource(R.drawable.bg_pill_badge)
                    setTextColor(ContextCompat.getColor(context, R.color.text_muted))
                }
            }
            headerRow.addView(statusDot)
            headerRow.addView(titleTv)
            headerRow.addView(onlineBadge)

            val metaParts = buildList {
                if (device.ipAddress.isNotBlank()) add("${device.ipAddress}:${device.httpPort}")
                val permLabel = getString(
                    if (device.allowControl) R.string.settings_session_perm_control else R.string.settings_session_perm_view
                )
                add(permLabel)
            }
            val subTv = TextView(this).apply {
                text = metaParts.joinToString(" · ").ifBlank { device.deviceId }
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                textSize = 13f
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }

            val actionsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * dp).toInt() }
            }

            val btnRename = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = getString(R.string.action_rename)
                textSize = 13f
                isFocusable = true
                setTextColor(ContextCompat.getColor(context, R.color.brand_indigo))
                strokeColor = ColorStateList.valueOf(0xFFC7D4FF.toInt())
                cornerRadius = (10 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (8 * dp).toInt()
                }
                setOnClickListener { showRenameTrustedDeviceDialog(device) }
            }

            val btnUntrust = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = getString(R.string.action_untrust)
                textSize = 13f
                isFocusable = true
                setTextColor(ContextCompat.getColor(context, R.color.accent_red))
                strokeColor = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.accent_red))
                cornerRadius = (10 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    runtime.untrustDevice(device.deviceId)
                    AppToast.makeText(
                        this@MainActivity,
                        getString(R.string.toast_trusted_removed, device.displayName),
                        AppToast.LENGTH_SHORT
                    ).show()
                }
            }

            actionsRow.addView(btnRename)
            actionsRow.addView(btnUntrust)
            row.addView(headerRow)
            row.addView(subTv)
            row.addView(actionsRow)
            llTrustedDevicesContainer.addView(row)
        }
    }

    private fun showRenameTrustedDeviceDialog(device: UnifiedTrustedDevice) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(52, 24, 52, 12)
        }
        val etName = createStyledInput(getString(R.string.dialog_rename_trusted_hint), device.displayName)
        container.addView(etName)
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_rename_trusted_title))
            .setView(container)
            .setPositiveButton(getString(R.string.action_save)) { _, _ ->
                val newName = etName.text.toString().trim()
                if (newName.isNotEmpty() && runtime.renameTrustedDevice(device.deviceId, newName)) {
                    AppToast.makeText(this, getString(R.string.toast_trusted_renamed, newName), AppToast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .create()
        showTrackedDialog(dlg)
    }

    private fun showEditDeviceNameDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(52, 24, 52, 12)
        }
        val etName = createStyledInput(getString(R.string.dialog_device_name_hint), runtime.localProfile.deviceName)
        container.addView(etName)
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_device_name_title))
            .setView(container)
            .setPositiveButton(getString(R.string.action_save)) { _, _ ->
                val newName = etName.text.toString().trim()
                if (newName.isNotEmpty()) {
                    runtime.updateCustomDeviceName(newName)
                    AppToast.makeText(this, getString(R.string.toast_device_name_saved, newName), AppToast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .create()
        showTrackedDialog(dlg)
    }

    private fun showOnboardingDialog(markCompletedOnClose: Boolean) {
        val dp = resources.displayMetrics.density
        val pad = (20 * dp).toInt()
        val scroll = androidx.core.widget.NestedScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * dp).toInt(), pad, (8 * dp).toInt())
        }

        fun addSection(titleRes: Int, bodyRes: Int) {
            val title = TextView(this).apply {
                text = getString(titleRes)
                setTextColor(ContextCompat.getColor(context, R.color.brand_indigo))
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setPadding(0, (10 * dp).toInt(), 0, (4 * dp).toInt())
            }
            val body = TextView(this).apply {
                text = getString(bodyRes)
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                textSize = 14f
                setLineSpacing(0f, 1.35f)
            }
            container.addView(title)
            container.addView(body)
        }

        addSection(R.string.onboarding_section_perms_title, R.string.onboarding_section_perms_body)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val alreadyGranted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            val btnGrantNotif = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = if (alreadyGranted) {
                    getString(R.string.onboarding_notif_granted)
                } else {
                    getString(R.string.onboarding_btn_grant_notif)
                }
                isEnabled = !alreadyGranted
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, R.color.brand_indigo))
                strokeColor = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.brand_indigo))
                cornerRadius = (12 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * dp).toInt() }
                setOnClickListener {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            onboardingNotifButtonRef = btnGrantNotif
            container.addView(btnGrantNotif)
        }

        addSection(R.string.onboarding_section_lan_title, R.string.onboarding_section_lan_body)
        addSection(R.string.onboarding_section_limits_title, R.string.onboarding_section_limits_body)

        scroll.addView(container)

        val onboardingDlg = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.onboarding_title))
            .setView(scroll)
            .setCancelable(!markCompletedOnClose)
            .setPositiveButton(getString(R.string.onboarding_btn_done)) { _, _ ->
                onboardingNotifButtonRef = null
                if (markCompletedOnClose) {
                    runtime.settingsStore.update { it.copy(onboardingCompleted = true) }
                }
            }
            .create()
        showTrackedDialog(onboardingDlg) {
            onboardingNotifButtonRef = null
        }
    }

    private fun checkForUpdateAsync(silent: Boolean) {
        val manifestUrl = runtime.settingsStore.load().updateManifestUrl.trim()
        if (manifestUrl.isEmpty()) {
            if (!silent) {
                AppToast.makeText(this, getString(R.string.update_not_configured), AppToast.LENGTH_LONG).show()
            }
            return
        }
        if (!silent) {
            AppToast.makeText(this, getString(R.string.update_checking), AppToast.LENGTH_SHORT).show()
        }
        runtime.diagnosticsLog.log("Update", "Checking update manifest (silent=$silent)")
        Thread {
            val result = UpdateChecker.checkForUpdate(
                manifestUrl = manifestUrl,
                currentVersionName = BuildConfig.VERSION_NAME,
                currentVersionCode = BuildConfig.VERSION_CODE,
                allowInsecureHttp = BuildConfig.DEBUG
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    result.errorMessage != null -> {
                        runtime.diagnosticsLog.log("Update", "Update check error: ${result.errorMessage}")
                        if (!silent) {
                            AppToast.makeText(
                                this,
                                getString(R.string.update_failed, result.errorMessage),
                                AppToast.LENGTH_LONG
                            ).show()
                        }
                    }
                    result.hasUpdate && result.latest != null -> {
                        runtime.diagnosticsLog.log("Update", "New update found: v${result.latest.versionName}")
                        showUpdateAvailableDialog(result.latest)
                    }
                    !silent -> {
                        AppToast.makeText(
                            this,
                            getString(R.string.update_up_to_date, BuildConfig.VERSION_NAME),
                            AppToast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }.start()
    }

    private fun showUpdateAvailableDialog(artifact: UpdateArtifact) {
        val notes = artifact.releaseNotes.ifBlank { getString(R.string.update_default_notes) }
        val message = getString(
            R.string.update_available_body,
            artifact.versionName,
            artifact.versionCode,
            artifact.sha256.take(16),
            notes
        )
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.update_available_title, artifact.versionName))
            .setMessage(message)
            .setPositiveButton(getString(R.string.update_btn_download_install)) { _, _ ->
                downloadAndInstallUpdateApk(artifact)
            }
        if (!artifact.mandatory) {
            builder.setNegativeButton(getString(R.string.action_cancel), null)
        } else {
            builder.setCancelable(false)
        }
        showTrackedDialog(builder.create())
    }

    private fun downloadAndInstallUpdateApk(artifact: UpdateArtifact) {
        val dp = resources.displayMetrics.density
        val pad = (22 * dp).toInt()
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = false
        }
        val statusText = TextView(this).apply {
            text = getString(R.string.update_downloading, 0)
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            textSize = 14f
            setPadding(0, (12 * dp).toInt(), 0, 0)
        }
        val dialogBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (16 * dp).toInt(), pad, (16 * dp).toInt())
            addView(progressBar)
            addView(statusText)
        }
        val progressDialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.update_available_title, artifact.versionName))
            .setView(dialogBody)
            .setCancelable(false)
            .create()
        showTrackedDialog(progressDialog)

        Thread {
            val updatesDir = File(cacheDir, "updates")
            var lastPctReported = -1
            val outcome = UpdateChecker.downloadAndVerifyApk(
                artifact = artifact,
                destDir = updatesDir,
                allowInsecureHttp = BuildConfig.DEBUG
            ) { downloaded, total ->
                if (total > 0L) {
                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                    if (pct >= lastPctReported + 5 || pct == 100) {
                        lastPctReported = pct
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                progressBar.progress = pct
                                statusText.text = getString(R.string.update_downloading, pct)
                            }
                        }
                    }
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                try {
                    progressDialog.dismiss()
                } catch (_: Exception) {
                }
                outcome.onSuccess { verifiedApk ->
                    runtime.diagnosticsLog.log("Update", "APK SHA-256 verified: ${verifiedApk.name}")
                    AppToast.makeText(this, getString(R.string.update_install_ready), AppToast.LENGTH_SHORT).show()
                    val launched = runtime.handoffManager.installApk(verifiedApk)
                    val isQuest = DeviceProfileDetector.detectDeviceType(this) == CastProtocol.DeviceType.QUEST
                    if (isQuest || !launched) {
                        val sideloadDlg = MaterialAlertDialogBuilder(this)
                            .setTitle(getString(R.string.update_quest_sideload_title))
                            .setMessage(getString(R.string.update_quest_sideload_body, verifiedApk.absolutePath))
                            .setPositiveButton(getString(R.string.action_close), null)
                            .create()
                        showTrackedDialog(sideloadDlg)
                    }
                }.onFailure { err ->
                    runtime.diagnosticsLog.log("Update", "APK verification failed: ${err.message}")
                    AppToast.makeText(
                        this,
                        getString(R.string.update_verify_failed, err.message ?: "unknown"),
                        AppToast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun exportDiagnosticsLogAndShare() {
        try {
            val logsDir = File(cacheDir, "logs")
            val profile = runtime.localProfile
            val profileSummary = "${profile.deviceName} (${profile.deviceType}, ${profile.ipAddress})"
            val file = runtime.diagnosticsLog.exportToFile(
                destDir = logsDir,
                appVersion = BuildConfig.VERSION_NAME,
                versionCode = BuildConfig.VERSION_CODE,
                deviceProfile = profileSummary,
                buildCommit = BuildConfig.BUILD_COMMIT
            )
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, getString(R.string.logs_export_title))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            AppToast.makeText(this, getString(R.string.logs_export_saved, file.name), AppToast.LENGTH_SHORT).show()
            startActivity(Intent.createChooser(shareIntent, getString(R.string.logs_export_title)))
        } catch (e: Exception) {
            AppToast.makeText(
                this,
                getString(R.string.logs_export_failed, e.message ?: "unknown"),
                AppToast.LENGTH_LONG
            ).show()
        }
    }

    private fun updateSidebarStatusPill(serverRunning: Boolean, clients: Int) {
        val peerCount = latestPeers.size
        tvHomeOnlineCount.text = getString(R.string.home_online_count, peerCount)
        viewStatusDot.setBackgroundResource(
            if (serverRunning) R.drawable.bg_dot_connected else R.drawable.bg_dot_idle
        )
        tvSidebarStatus.text = when {
            runtime.isStreaming -> getString(R.string.status_streaming)
            clients > 0 -> getString(R.string.status_connected_clients, clients)
            peerCount > 0 -> getString(R.string.status_discovered_peers, peerCount)
            serverRunning -> getString(R.string.status_idle_ready)
            else -> getString(R.string.status_reconnecting)
        }
    }

    private fun renderPeers(peers: List<PeerInfo>) {
        latestPeers = peers
        peerAdapter.submitList(peers)
        controlPeerAdapter.submitList(peers)

        val empty = peers.isEmpty()
        tvPeersEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        rvPeers.visibility = if (empty) View.GONE else View.VISIBLE

        tvControlPeersEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        rvControlPeers.visibility = if (empty) View.GONE else View.VISIBLE

        val selected = resolveHandoffTargetPeer()
        btnPickHandoffPeer.text = if (selected != null) {
            getString(R.string.handoff_target_selected, selected.deviceName)
        } else {
            getString(R.string.handoff_target_none)
        }
        renderRuntimeState()
    }

    private fun availableHandoffPeers(): List<PeerInfo> {
        val merged = LinkedHashMap<String, PeerInfo>()
        for (p in latestPeers) {
            merged[p.deviceId] = p
        }
        for (tp in runtime.listTrustedOutgoingPeers()) {
            if (!merged.containsKey(tp.peerDeviceId)) {
                merged[tp.peerDeviceId] = PeerInfo(
                    deviceId = tp.peerDeviceId,
                    deviceName = tp.peerName,
                    deviceType = tp.peerType,
                    ipAddress = tp.lastIp,
                    httpPort = tp.httpPort,
                    capabilities = listOf(CastProtocol.Capability.CAST_RECEIVE, CastProtocol.Capability.APP_HANDOFF),
                    streaming = false,
                    controlEnabled = tp.allowControl,
                    lastSeenMs = tp.pairedAtMs
                )
            }
        }
        return merged.values.toList()
    }

    private fun resolveHandoffTargetPeer(): PeerInfo? {
        val candidates = availableHandoffPeers()
        if (candidates.isEmpty()) return null
        candidates.firstOrNull { it.deviceId == selectedHandoffPeerId }?.let { return it }
        val onlineIds = latestPeers.mapTo(HashSet()) { it.deviceId }
        val isTrusted: (PeerInfo) -> Boolean = { peer ->
            runtime.peerSessionManager.findPeer(peer.deviceId) != null ||
                runtime.peerSessionManager.findPeer(peer.ipAddress) != null
        }
        return candidates.firstOrNull { isTrusted(it) && it.deviceId in onlineIds }
            ?: candidates.firstOrNull { isTrusted(it) }
            ?: candidates.first()
    }

    private fun loadLocalAppsPreview() {
        Thread {
            val apps = try {
                runtime.appCatalog.listLaunchableApps()
            } catch (_: Exception) {
                emptyList()
            }
            val preview = apps.take(12)
            runOnUiThread {
                tvLocalAppsCount.text = getString(R.string.handoff_local_apps_count, apps.size)
                localAppsAdapter.submitList(preview)
            }
        }.start()
    }

    private fun openRemoteViewer(
        host: String,
        port: Int,
        title: String,
        deviceId: String? = null,
        deviceType: String? = null,
        sourceIp: String? = null,
        sourcePort: Int = CastProtocol.DEFAULT_HTTP_PORT,
        sessionToken: String? = null,
        controlEnabled: Boolean = false,
        hostControlEnabled: Boolean? = null,
        hostAccessibilityActive: Boolean? = null,
        hostControlChannel: String? = null,
        pairingAllowsControl: Boolean = true
    ) {
        val intent = Intent(this, RemoteViewerActivity::class.java).apply {
            putExtra(RemoteViewerActivity.EXTRA_HOST, host)
            putExtra(RemoteViewerActivity.EXTRA_PORT, port)
            putExtra(RemoteViewerActivity.EXTRA_TITLE, title)
            putExtra(RemoteViewerActivity.EXTRA_CONTROL_ENABLED, controlEnabled)
            putExtra(RemoteViewerActivity.EXTRA_PAIRING_ALLOWS_CONTROL, pairingAllowsControl)
            if (!deviceId.isNullOrBlank()) {
                putExtra(RemoteViewerActivity.EXTRA_DEVICE_ID, deviceId)
            }
            if (!deviceType.isNullOrBlank()) {
                putExtra(RemoteViewerActivity.EXTRA_DEVICE_TYPE, deviceType)
            }
            if (!sourceIp.isNullOrBlank()) {
                putExtra(RemoteViewerActivity.EXTRA_SOURCE_IP, sourceIp)
                putExtra(RemoteViewerActivity.EXTRA_SOURCE_PORT, sourcePort)
            }
            if (hostControlEnabled != null) {
                putExtra(RemoteViewerActivity.EXTRA_HOST_CONTROL_ENABLED, hostControlEnabled)
            }
            if (hostAccessibilityActive != null) {
                putExtra(RemoteViewerActivity.EXTRA_HOST_ACCESSIBILITY_ACTIVE, hostAccessibilityActive)
            }
            if (!hostControlChannel.isNullOrBlank()) {
                putExtra(RemoteViewerActivity.EXTRA_HOST_CONTROL_CHANNEL, hostControlChannel)
            }
            if (!sessionToken.isNullOrBlank()) {
                putExtra(RemoteViewerActivity.EXTRA_SESSION_TOKEN, sessionToken)
            }
        }
        startActivity(intent)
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

    /**
     * Unified single "添加设备" modal:
     * - Primary section: Nearby Online Devices (One-Tap Connect & Mutual Trust, zero IP / zero PIN)
     * - Collapsible fallback section (CLOSED by default): Local 6-digit PIN + QR + Manual IP / optional PIN
     */
    private fun showAddDeviceDialog(
        prefillIp: String = "",
        prefillPort: Int = CastProtocol.DEFAULT_HTTP_PORT,
        prefillPeerId: String = "",
        prefillPeerName: String = "",
        prefillPeerType: String = CastProtocol.DeviceType.PC,
        defaultWantControl: Boolean = true,
        onPaired: ((TrustedOutgoingPeer, String) -> Unit)? = null
    ) {
        runtime.refreshNetworkProfile()
        runtime.discoveryEngine.sendProbeNow()
        val url = currentWebUrl()
        val dp = resources.displayMetrics.density
        val pad = (18 * dp).toInt()
        val qrSizePx = (180 * dp).toInt().coerceIn(280, 480)
        val qrBitmap = QrBitmapRenderer.render(url, targetSizePx = qrSizePx)

        val scroll = androidx.core.widget.NestedScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * dp).toInt(), pad, (12 * dp).toInt())
        }

        // Primary Section: Nearby Online Devices (Tap to Connect)
        val nearbyHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val nearbyTitle = TextView(this).apply {
            text = getString(R.string.add_device_nearby_title)
            setTextColor(ContextCompat.getColor(context, R.color.brand_indigo))
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnRefreshNearby = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.action_refresh)
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(context, R.color.brand_indigo))
            strokeColor = ColorStateList.valueOf(0xFFC7D4FF.toInt())
            cornerRadius = (10 * dp).toInt()
        }
        nearbyHeader.addView(nearbyTitle)
        nearbyHeader.addView(btnRefreshNearby)

        val cbWantControl = CheckBox(this).apply {
            text = getString(R.string.add_device_want_control)
            isChecked = defaultWantControl
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            textSize = 13.5f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * dp).toInt() }
        }

        val tvInlineStatus = TextView(this).apply {
            visibility = View.GONE
            setBackgroundResource(R.drawable.bg_pill_badge)
            setTextColor(ContextCompat.getColor(context, R.color.brand_indigo))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (8 * dp).toInt() }
        }

        val nearbyListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (8 * dp).toInt() }
        }

        // Collapsible Fallback Toggle (CLOSED by default)
        val fallbackToggle = TextView(this).apply {
            text = getString(R.string.add_device_fallback_toggle_closed)
            setTextColor(ContextCompat.getColor(context, R.color.brand_indigo))
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_pin_box)
            setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (14 * dp).toInt() }
        }

        val fallbackContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * dp).toInt() }
        }

        fallbackToggle.setOnClickListener {
            val nextOpen = fallbackContainer.visibility != View.VISIBLE
            fallbackContainer.visibility = if (nextOpen) View.VISIBLE else View.GONE
            fallbackToggle.text = getString(
                if (nextOpen) R.string.add_device_fallback_toggle_open else R.string.add_device_fallback_toggle_closed
            )
        }

        // Fallback (a): Local PIN + QR/URL
        val localPinLabel = TextView(this).apply {
            text = getString(R.string.add_device_local_pin_label, runtime.localProfile.deviceName)
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            textSize = 13f
            setPadding(0, 0, 0, (8 * dp).toInt())
        }
        val pinBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_pin_box)
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
        }
        val tvModalPin = TextView(this).apply {
            text = runtime.pairingManager.getCurrentPin()
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.2f
            textSize = 22f
            setTextColor(ContextCompat.getColor(context, R.color.brand_indigo))
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnModalRefreshPin = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.settings_btn_refresh_pin)
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(context, R.color.brand_indigo))
            strokeColor = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.brand_indigo))
            cornerRadius = (10 * dp).toInt()
            setOnClickListener {
                tvModalPin.text = runtime.pairingManager.refreshPin()
                AppToast.makeText(this@MainActivity, getString(R.string.toast_pin_refreshed), AppToast.LENGTH_SHORT).show()
            }
        }
        pinBox.addView(tvModalPin)
        pinBox.addView(btnModalRefreshPin)

        val qrRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (10 * dp).toInt(), 0, (12 * dp).toInt())
        }
        val qrImage = ImageView(this).apply {
            setImageBitmap(qrBitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundResource(R.drawable.bg_pin_box)
            val p = (6 * dp).toInt()
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams((108 * dp).toInt(), (108 * dp).toInt())
        }
        val urlCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * dp).toInt(), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val urlTv = TextView(this).apply {
            text = url
            typeface = Typeface.MONOSPACE
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            textSize = 13f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val btnCopy = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.action_copy_url)
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(context, R.color.brand_indigo))
            strokeColor = ColorStateList.valueOf(0xFFC7D4FF.toInt())
            cornerRadius = (10 * dp).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * dp).toInt() }
            setOnClickListener { copyUrlToClipboard(url) }
        }
        urlCol.addView(urlTv)
        urlCol.addView(btnCopy)
        qrRow.addView(qrImage)
        qrRow.addView(urlCol)

        val divider = View(this).apply {
            setBackgroundColor(0xFFE4E9F8.toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (1 * dp).toInt()
            ).apply {
                topMargin = (2 * dp).toInt()
                bottomMargin = (12 * dp).toInt()
            }
        }

        // Fallback (b): Manual IP + Optional 6-digit PIN
        val manualTitle = TextView(this).apply {
            text = getString(R.string.add_device_manual_title)
            setTextColor(ContextCompat.getColor(context, R.color.brand_indigo))
            textSize = 14.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, (8 * dp).toInt())
        }
        val initialHostPort = if (prefillIp.isNotBlank()) {
            if (prefillPort != CastProtocol.DEFAULT_HTTP_PORT) "$prefillIp:$prefillPort" else prefillIp
        } else {
            ""
        }
        val etHostPort = createStyledInput(getString(R.string.add_device_ip_hint), initialHostPort)
        val etRemotePin = createStyledInput(getString(R.string.add_device_pin_optional_hint))
        val btnDoPair = MaterialButton(this).apply {
            text = getString(R.string.add_device_btn_initiate)
            setTextColor(0xFFFFFFFF.toInt())
            backgroundTintList = ContextCompat.getColorStateList(context, R.color.selector_primary_btn_bg)
            cornerRadius = (12 * dp).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * dp).toInt() }
        }

        fallbackContainer.addView(localPinLabel)
        fallbackContainer.addView(pinBox)
        fallbackContainer.addView(qrRow)
        fallbackContainer.addView(divider)
        fallbackContainer.addView(manualTitle)
        fallbackContainer.addView(etHostPort)
        fallbackContainer.addView(
            etRemotePin,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * dp).toInt() }
        )
        fallbackContainer.addView(btnDoPair)

        root.addView(nearbyHeader)
        root.addView(cbWantControl)
        root.addView(tvInlineStatus)
        root.addView(nearbyListContainer)
        root.addView(fallbackToggle)
        root.addView(fallbackContainer)
        scroll.addView(root)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.add_device_title))
            .setView(scroll)
            .setNegativeButton(getString(R.string.action_close), null)
            .create()

        var pairingInFlight = false

        fun executePairingRequest(
            targetIp: String,
            targetPort: Int,
            pin: String,
            peerId: String,
            peerName: String,
            peerType: String
        ) {
            if (pairingInFlight) return
            pairingInFlight = true
            val wantCtrl = cbWantControl.isChecked
            val displayTarget = peerName.ifBlank { targetIp }
            btnDoPair.isEnabled = false
            tvInlineStatus.visibility = View.VISIBLE
            tvInlineStatus.text = getString(R.string.add_device_waiting_peer, displayTarget)

            Thread {
                try {
                    val res = if (pin.isBlank()) {
                        runtime.peerSessionManager.pairOneTap(
                            ip = targetIp,
                            port = targetPort,
                            wantControl = wantCtrl,
                            fallbackPeerId = peerId,
                            fallbackPeerName = peerName,
                            fallbackPeerType = peerType,
                            localPort = runtime.httpServer.getBoundPort()
                        )
                    } else {
                        runtime.peerSessionManager.pairWithPin(
                            ip = targetIp,
                            port = targetPort,
                            pin = pin,
                            wantControl = wantCtrl,
                            fallbackPeerId = peerId,
                            fallbackPeerName = peerName,
                            fallbackPeerType = peerType,
                            localPort = runtime.httpServer.getBoundPort()
                        )
                    }
                    runOnUiThread {
                        pairingInFlight = false
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        btnDoPair.isEnabled = true
                        if (res.ok && !res.sessionToken.isNullOrBlank()) {
                            val saved = runtime.peerSessionManager.findPeer(res.deviceId ?: peerId.ifBlank { targetIp })
                                ?: runtime.peerSessionManager.findPeer(targetIp)
                            val name = saved?.peerName ?: res.deviceName ?: displayTarget
                            AppToast.makeText(this, getString(R.string.add_device_toast_ok, name), AppToast.LENGTH_LONG).show()
                            renderRuntimeState()
                            dialog.dismiss()
                            if (saved != null) {
                                onPaired?.invoke(saved, res.sessionToken)
                            }
                        } else if (res.retryAfterMs > 0L) {
                            val sec = ((res.retryAfterMs + 999L) / 1000L).coerceAtLeast(1L)
                            val msg = getString(R.string.toast_pair_rate_limited, sec)
                            tvInlineStatus.text = msg
                            AppToast.makeText(this, msg, AppToast.LENGTH_LONG).show()
                        } else {
                            val reason = res.error ?: getString(R.string.toast_pair_bad_pin)
                            val msg = getString(R.string.toast_pair_failed, reason)
                            tvInlineStatus.text = msg
                            AppToast.makeText(this, msg, AppToast.LENGTH_LONG).show()
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        pairingInFlight = false
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        btnDoPair.isEnabled = true
                        val msg = getString(R.string.toast_connect_failed, e.message ?: "")
                        tvInlineStatus.text = msg
                        AppToast.makeText(this, msg, AppToast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }

        fun renderModalNearbyPeers(peers: List<PeerInfo>) {
            nearbyListContainer.removeAllViews()
            if (peers.isEmpty()) {
                val emptyBox = TextView(this).apply {
                    text = getString(R.string.add_device_empty_troubleshoot)
                    setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                    textSize = 13f
                    setLineSpacing(0f, 1.4f)
                    setBackgroundResource(R.drawable.bg_pin_box)
                    setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
                }
                nearbyListContainer.addView(emptyBox)
                return
            }

            val unifiedIds = runtime.listUnifiedTrustedDevices(peers).map { it.deviceId }.toSet()
            peers.forEachIndexed { idx, peer ->
                val isTrusted = unifiedIds.contains(peer.deviceId) || runtime.peerSessionManager.findPeer(peer.deviceId) != null
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_pin_box)
                    setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (idx > 0) topMargin = (8 * dp).toInt()
                    }
                }

                val typeBadge = TextView(this).apply {
                    text = friendlyDeviceType(peer.deviceType)
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setBackgroundResource(R.drawable.bg_pill_badge)
                    setTextColor(ContextCompat.getColor(context, R.color.brand_indigo))
                    setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = (10 * dp).toInt() }
                }

                val infoCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val nameTv = TextView(this).apply {
                    text = peer.deviceName
                    setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                }
                val subRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, (2 * dp).toInt(), 0, 0)
                }
                val onlineDot = View(this).apply {
                    setBackgroundResource(R.drawable.bg_dot_connected)
                    layoutParams = LinearLayout.LayoutParams((8 * dp).toInt(), (8 * dp).toInt()).apply {
                        marginEnd = (6 * dp).toInt()
                    }
                }
                val ipTv = TextView(this).apply {
                    text = "${peer.ipAddress} · ${getString(R.string.settings_trusted_online)}"
                    setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                    textSize = 12f
                }
                subRow.addView(onlineDot)
                subRow.addView(ipTv)
                infoCol.addView(nameTv)
                infoCol.addView(subRow)

                val actionView: View = if (isTrusted) {
                    TextView(this).apply {
                        text = getString(R.string.add_device_status_trusted)
                        textSize = 12.5f
                        setTypeface(null, Typeface.BOLD)
                        setBackgroundResource(R.drawable.bg_pill_badge_green)
                        setTextColor(ContextCompat.getColor(context, R.color.accent_green_dark))
                        setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
                    }
                } else {
                    TextView(this).apply {
                        text = getString(R.string.add_device_btn_request)
                        textSize = 12.5f
                        setTypeface(null, Typeface.BOLD)
                        setBackgroundResource(R.drawable.bg_primary_gradient_btn)
                        setTextColor(0xFFFFFFFF.toInt())
                        setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
                    }
                }

                val clickAction = {
                    if (isTrusted) {
                        if (onPaired != null) {
                            tvInlineStatus.visibility = View.VISIBLE
                            tvInlineStatus.text = getString(R.string.viewer_connecting)
                            Thread {
                                val tokRes = runtime.peerSessionManager.ensureValidToken(
                                    peerIdOrIp = peer.deviceId,
                                    port = peer.httpPort,
                                    currentIp = peer.ipAddress
                                )
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    when (tokRes) {
                                        is PeerTokenResult.Ready -> {
                                            dialog.dismiss()
                                            onPaired.invoke(tokRes.peer, tokRes.token)
                                        }
                                        is PeerTokenResult.RequiresPairing -> {
                                            executePairingRequest(
                                                targetIp = peer.ipAddress,
                                                targetPort = peer.httpPort,
                                                pin = "",
                                                peerId = peer.deviceId,
                                                peerName = peer.deviceName,
                                                peerType = peer.deviceType
                                            )
                                        }
                                        is PeerTokenResult.NetworkError -> {
                                            tvInlineStatus.text = getString(R.string.toast_connect_failed, tokRes.message)
                                        }
                                    }
                                }
                            }.start()
                        } else {
                            AppToast.makeText(
                                this@MainActivity,
                                getString(R.string.add_device_toast_ok, peer.deviceName),
                                AppToast.LENGTH_SHORT
                            ).show()
                            dialog.dismiss()
                        }
                    } else {
                        executePairingRequest(
                            targetIp = peer.ipAddress,
                            targetPort = peer.httpPort,
                            pin = "",
                            peerId = peer.deviceId,
                            peerName = peer.deviceName,
                            peerType = peer.deviceType
                        )
                    }
                }

                row.setOnClickListener { clickAction() }
                row.addView(typeBadge)
                row.addView(infoCol)
                row.addView(actionView)
                nearbyListContainer.addView(row)
            }
        }

        renderModalNearbyPeers(runtime.peerRegistry.getOnlinePeers())

        val modalPeersListener: (List<PeerInfo>) -> Unit = { updatedPeers ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed && dialog.isShowing) {
                    renderModalNearbyPeers(updatedPeers)
                }
            }
        }
        runtime.peerRegistry.addListener(modalPeersListener)

        btnRefreshNearby.setOnClickListener {
            runtime.refreshNetworkProfile()
            runtime.discoveryEngine.sendProbeNow()
            renderModalNearbyPeers(runtime.peerRegistry.getOnlinePeers())
            AppToast.makeText(this, getString(R.string.toast_scanning_peers), AppToast.LENGTH_SHORT).show()
        }

        btnDoPair.setOnClickListener {
            val rawHost = etHostPort.text.toString().trim()
                .removePrefix("http://")
                .removePrefix("https://")
                .substringBefore("/")
            val parsedHost: String
            val parsedPort: Int
            val colonIdx = rawHost.lastIndexOf(':')
            if (colonIdx > 0 && !rawHost.endsWith("]")) {
                parsedHost = rawHost.substring(0, colonIdx).trim()
                parsedPort = rawHost.substring(colonIdx + 1).trim().toIntOrNull() ?: CastProtocol.DEFAULT_HTTP_PORT
            } else {
                parsedHost = rawHost.trim()
                parsedPort = prefillPort
            }
            val pin = etRemotePin.text.toString().trim()
            if (parsedHost.isEmpty()) {
                AppToast.makeText(this, getString(R.string.toast_enter_ip), AppToast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (pin.isNotEmpty() && (pin.length != 6 || !pin.all { it.isDigit() })) {
                AppToast.makeText(this, getString(R.string.toast_pin_must_6), AppToast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            executePairingRequest(
                targetIp = parsedHost,
                targetPort = parsedPort,
                pin = pin,
                peerId = prefillPeerId,
                peerName = prefillPeerName,
                peerType = prefillPeerType
            )
        }

        showTrackedDialog(dialog) {
            runtime.peerRegistry.removeListener(modalPeersListener)
        }
    }

    /**
     * Resolves a valid session token via application-level [PeerSessionManager] (including
     * automatic silent `POST /api/pair/auth-device` renewal). Only opens the unified
     * "添加设备" dialog when the device has never been paired or explicitly untrusted us.
     */
    private fun withPeerToken(
        peer: PeerInfo,
        wantControl: Boolean = false,
        forceRefresh: Boolean = false,
        onTokenReady: (String) -> Unit
    ) {
        Thread {
            val result = runtime.peerSessionManager.ensureValidToken(
                peerIdOrIp = peer.deviceId,
                port = peer.httpPort,
                forceRefresh = forceRefresh,
                currentIp = peer.ipAddress
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (result) {
                    is PeerTokenResult.Ready -> onTokenReady(result.token)
                    is PeerTokenResult.RequiresPairing -> {
                        showAddDeviceDialog(
                            prefillIp = peer.ipAddress,
                            prefillPort = peer.httpPort,
                            prefillPeerId = peer.deviceId,
                            prefillPeerName = peer.deviceName,
                            prefillPeerType = peer.deviceType,
                            defaultWantControl = wantControl
                        ) { _, token ->
                            onTokenReady(token)
                        }
                    }
                    is PeerTokenResult.NetworkError -> {
                        AppToast.makeText(this, getString(R.string.toast_connect_failed, result.message), AppToast.LENGTH_LONG).show()
                    }
                }
            }
        }.start()
    }

    private fun showPeerPickerDialog() {
        val candidates = availableHandoffPeers()
        if (candidates.isEmpty()) {
            runtime.discoveryEngine.sendProbeNow()
            AppToast.makeText(this, getString(R.string.toast_no_peers_rescan), AppToast.LENGTH_SHORT).show()
            return
        }
        val labels = candidates.map { "${it.deviceName} (${friendlyDeviceType(it.deviceType)} · ${it.ipAddress})" }.toTypedArray()
        val pickerDlg = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_pick_handoff_peer))
            .setItems(labels) { _, which ->
                val picked = candidates[which]
                selectedHandoffPeerId = picked.deviceId
                btnPickHandoffPeer.text = getString(R.string.handoff_target_selected, picked.deviceName)
                targetPeerShizukuReady = null
                lastProbedShizukuPeerKey = ""
                probeHandoffPeerShizukuAsync(picked)
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .create()
        showTrackedDialog(pickerDlg)
    }

    private fun confirmIncomingPairRequest(pending: PendingPairRequest): ApprovalDecision {
        val latch = CountDownLatch(1)
        val decisionRef = AtomicReference(ApprovalDecision(approved = false, grantControl = false))
        val resolved = AtomicBoolean(false)
        val dialogRef = AtomicReference<AlertDialog?>(null)

        fun finishWith(decision: ApprovalDecision) {
            if (resolved.compareAndSet(false, true)) {
                decisionRef.set(decision)
                latch.countDown()
            }
        }

        runOnUiThread {
            if (isFinishing || isDestroyed) {
                finishWith(ApprovalDecision(approved = false, grantControl = false))
                return@runOnUiThread
            }
            val msg = getString(
                R.string.pair_approval_one_tap_body,
                pending.clientName,
                friendlyDeviceType(pending.clientType),
                pending.clientIp
            )
            val dlg = MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.pair_approval_title_fmt, pending.clientName))
                .setMessage(msg)
                .setCancelable(true)
                .setNegativeButton(getString(R.string.pair_btn_reject)) { _, _ ->
                    finishWith(ApprovalDecision(approved = false, grantControl = false))
                }
                .setNeutralButton(getString(R.string.pair_btn_allow_view)) { _, _ ->
                    finishWith(ApprovalDecision(approved = true, grantControl = false))
                }
                .setPositiveButton(getString(R.string.pair_btn_allow_control)) { _, _ ->
                    finishWith(ApprovalDecision(approved = true, grantControl = true))
                }
                .setOnCancelListener {
                    finishWith(ApprovalDecision(approved = false, grantControl = false))
                }
                .create()
            dialogRef.set(dlg)
            showTrackedDialog(dlg) {
                finishWith(ApprovalDecision(approved = false, grantControl = false))
            }
        }

        val completed = try {
            latch.await(30, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!completed && resolved.compareAndSet(false, true)) {
            runOnUiThread {
                try {
                    dialogRef.get()?.dismiss()
                } catch (_: Exception) {
                }
            }
        }
        runOnUiThread { renderRuntimeState() }
        return decisionRef.get()
    }

    private fun sendQuickHandoff(isUrl: Boolean) {
        val peer = resolveHandoffTargetPeer()
        if (peer == null) {
            AppToast.makeText(this, getString(R.string.toast_no_peers_wifi), AppToast.LENGTH_SHORT).show()
            return
        }
        val rawInput = etQuickHandoff.text.toString().trim().ifEmpty {
            runtime.handoffManager.readClipboard().trim()
        }
        if (rawInput.isEmpty()) {
            AppToast.makeText(this, getString(R.string.toast_enter_url_or_text), AppToast.LENGTH_SHORT).show()
            return
        }

        withPeerToken(peer, wantControl = false) { token ->
            performHttpHandoffWithToken(peer, token, isUrl, rawInput, retried = false)
        }
    }

    private fun performHttpHandoffWithToken(
        peer: PeerInfo,
        token: String,
        isUrl: Boolean,
        content: String,
        retried: Boolean
    ) {
        val fromTitle = getString(R.string.handoff_from_device, runtime.localProfile.deviceName)
        Thread {
            try {
                val handoffBody = if (isUrl) {
                    JSONObject().apply {
                        put("type", CastProtocol.MsgType.HANDOFF_OPEN_URL)
                        put("payload", HandoffOpenUrlPayload(url = content, title = fromTitle).toJson())
                    }
                } else {
                    JSONObject().apply {
                        put("type", CastProtocol.MsgType.HANDOFF_CLIPBOARD)
                        put("payload", HandoffClipboardPayload(text = content, sourceDevice = runtime.localProfile.deviceName).toJson())
                    }
                }
                val (code, res) = postJsonWithCode(
                    "http://${peer.ipAddress}:${peer.httpPort}/api/handoff",
                    handoffBody.toString(),
                    token
                )
                if (code == 401 && !retried) {
                    runtime.peerSessionManager.invalidateSessionToken(peer.deviceId)
                    runOnUiThread {
                        withPeerToken(peer, wantControl = false, forceRefresh = true) { fresh ->
                            performHttpHandoffWithToken(peer, fresh, isUrl, content, retried = true)
                        }
                    }
                    return@Thread
                }
                val json = JSONObject(res)
                val ok = json.optBoolean("ok", false)
                runOnUiThread {
                    if (ok) {
                        val kind = getString(if (isUrl) R.string.handoff_kind_url else R.string.handoff_kind_clipboard)
                        tvLastHandoff.text = getString(
                            R.string.handoff_last_fmt,
                            getString(R.string.handoff_sent_summary, peer.deviceName, kind)
                        )
                        AppToast.makeText(this, getString(R.string.toast_handoff_success, peer.deviceName), AppToast.LENGTH_SHORT).show()
                    } else {
                        AppToast.makeText(
                            this,
                            getString(R.string.toast_handoff_failed, json.optString("error", res)),
                            AppToast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    AppToast.makeText(
                        this,
                        getString(R.string.toast_send_failed, e.message ?: ""),
                        AppToast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun startBrowseRemoteAppsFlow() {
        val peer = resolveHandoffTargetPeer()
        if (peer == null) {
            runtime.discoveryEngine.sendProbeNow()
            AppToast.makeText(this, getString(R.string.toast_no_peers_rescan), AppToast.LENGTH_SHORT).show()
            return
        }
        withPeerToken(peer, wantControl = false) { token ->
            fetchRemoteApps(peer, token, retried = false)
        }
    }

    private fun fetchRemoteApps(peer: PeerInfo, token: String, retried: Boolean) {
        Thread {
            try {
                val conn = (URL("http://${peer.ipAddress}:${peer.httpPort}/api/apps").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 5000
                    readTimeout = 5000
                    setRequestProperty(CastProtocol.HEADER_TOKEN, token)
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val raw = stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                if (code == 401 && !retried) {
                    runtime.peerSessionManager.invalidateSessionToken(peer.deviceId)
                    runOnUiThread {
                        withPeerToken(peer, wantControl = false, forceRefresh = true) { fresh ->
                            fetchRemoteApps(peer, fresh, retried = true)
                        }
                    }
                    return@Thread
                }
                val json = JSONObject(raw)
                val appsArr = json.optJSONArray("apps")
                val apps = if (appsArr != null) AppEntry.listFromJsonArray(appsArr) else emptyList()
                val peerShizukuReady = json.optBoolean("shizukuReady", false) ||
                    json.optString("controlChannel", "").equals(CastProtocol.ControlChannel.SHIZUKU, ignoreCase = true)
                runOnUiThread {
                    activeRemoteAppsPeer = peer
                    targetPeerShizukuReady = peerShizukuReady
                    lastProbedShizukuPeerKey = "${peer.deviceId}@${peer.ipAddress}:${peer.httpPort}"
                    renderDisplayModePills()
                    if (apps.isEmpty()) {
                        tvRemoteAppsHint.text = getString(R.string.handoff_remote_apps_empty, peer.deviceName)
                        tvRemoteAppsHint.visibility = View.VISIBLE
                        rvRemoteApps.visibility = View.GONE
                    } else {
                        tvRemoteAppsHint.text = getString(R.string.handoff_remote_apps_loaded, peer.deviceName, apps.size)
                        tvRemoteAppsHint.visibility = View.VISIBLE
                        rvRemoteApps.visibility = View.VISIBLE
                        remoteAppsAdapter.submitList(apps)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    AppToast.makeText(
                        this,
                        getString(R.string.toast_remote_apps_failed, e.message ?: ""),
                        AppToast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun launchRemoteAppAndOpenViewer(peer: PeerInfo, token: String, app: AppEntry, retried: Boolean = false) {
        val displayMode = displayModeOptions.getOrElse(selectedDisplayModeIndex) { CastProtocol.DisplayMode.MIRROR }
        Thread {
            try {
                val body = JSONObject().apply {
                    put("type", CastProtocol.MsgType.HANDOFF_LAUNCH_APP)
                    put(
                        "payload",
                        HandoffLaunchAppPayload(
                            packageName = app.packageName,
                            appName = app.appName,
                            autoStartCast = true,
                            displayMode = displayMode
                        ).toJson()
                    )
                }
                val (code, rawResp) = postJsonWithCode("http://${peer.ipAddress}:${peer.httpPort}/api/handoff", body.toString(), token)
                if (code == 401 && !retried) {
                    runtime.peerSessionManager.invalidateSessionToken(peer.deviceId)
                    runOnUiThread {
                        withPeerToken(peer, wantControl = true, forceRefresh = true) { fresh ->
                            launchRemoteAppAndOpenViewer(peer, fresh, app, retried = true)
                        }
                    }
                    return@Thread
                }
                val respJson = try { JSONObject(rawResp) } catch (_: Exception) { JSONObject() }
                val launchOk = code in 200..299 && respJson.optBoolean("ok", true)
                val respMsg = respJson.optString("message", "").trim()
                    .ifBlank { respJson.optString("error", "").trim() }
                val effectiveMode = respJson.optString("effectiveDisplayMode", displayMode)
                runOnUiThread {
                    if (!launchOk && displayMode == CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP) {
                        val errText = respMsg.ifBlank { getString(R.string.toast_launch_failed, "HTTP $code") }
                        AppToast.makeText(this, errText, AppToast.LENGTH_LONG).show()
                        return@runOnUiThread
                    }
                    val modeTip = if (displayMode == CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP &&
                        effectiveMode != CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP
                    ) {
                        getString(R.string.handoff_mode_fallback_tip)
                    } else if (effectiveMode == CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP) {
                        getString(R.string.handoff_mode_virtual_tip)
                    } else {
                        ""
                    }
                    val summary = getString(R.string.handoff_launched_summary, peer.deviceName, app.appName, modeTip)
                    tvLastHandoff.text = getString(R.string.handoff_last_fmt, summary)
                    AppToast.makeText(
                        this,
                        getString(R.string.toast_launch_requested, peer.deviceName, app.appName, modeTip),
                        AppToast.LENGTH_SHORT
                    ).show()
                    openRemoteViewer(
                        host = peer.ipAddress,
                        port = peer.httpPort,
                        title = peer.deviceName,
                        deviceId = peer.deviceId,
                        deviceType = peer.deviceType,
                        sourceIp = peer.ipAddress,
                        sourcePort = peer.httpPort,
                        sessionToken = token,
                        controlEnabled = true,
                        pairingAllowsControl = true
                    )
                }
            } catch (e: Exception) {
                runOnUiThread {
                    AppToast.makeText(
                        this,
                        getString(R.string.toast_launch_failed, e.message ?: ""),
                        AppToast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun refreshReceivedFilesList() {
        val files = runtime.fileTransferStore.listFiles()
        tvReceivedFilesCount.text = getString(R.string.handoff_files_count, files.size)
        val empty = files.isEmpty()
        tvReceivedFilesEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        rvReceivedFiles.visibility = if (empty) View.GONE else View.VISIBLE
        receivedFileAdapter.submitList(files)
    }

    private fun handlePickedFileForUpload(uri: Uri) {
        val peer = resolveHandoffTargetPeer()
        if (peer == null) {
            AppToast.makeText(this, getString(R.string.toast_select_target_first), AppToast.LENGTH_SHORT).show()
            return
        }
        withPeerToken(peer, wantControl = false) { token ->
            uploadUriToPeer(peer, token, uri, retried = false)
        }
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long> {
        var name = "transfer_file.bin"
        var size = -1L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0 && !c.isNull(nameIdx)) name = c.getString(nameIdx)
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) size = c.getLong(sizeIdx)
            }
        }
        return name to size
    }

    private fun uploadUriToPeer(peer: PeerInfo, token: String, uri: Uri, retried: Boolean) {
        val (fileName, fileSize) = queryFileMeta(uri)
        progressFileUpload.visibility = View.VISIBLE
        progressFileUpload.isIndeterminate = fileSize <= 0L
        progressFileUpload.progress = 0
        tvFileUploadStatus.visibility = View.VISIBLE
        tvFileUploadStatus.text = getString(R.string.upload_starting, fileName, peer.deviceName)
        val readErrMsg = getString(R.string.upload_read_error)

        Thread {
            try {
                runtime.diagnosticsLog.log("FileUpload", "Uploading $fileName (${fileSize}B) to ${peer.deviceName} (${peer.ipAddress}:${peer.httpPort})")
                val inputStream = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException(readErrMsg)
                val entry = inputStream.use { stream ->
                    runtime.handoffManager.uploadFileToPeer(
                        ip = peer.ipAddress,
                        port = peer.httpPort,
                        token = token,
                        fileName = fileName,
                        inputStream = stream,
                        totalBytes = fileSize,
                        sourceDevice = runtime.localProfile.deviceName
                    ) { sent, total ->
                        runOnUiThread {
                            if (total > 0L) {
                                val pct = ((sent * 100L) / total).toInt().coerceIn(0, 100)
                                progressFileUpload.isIndeterminate = false
                                progressFileUpload.progress = pct
                                tvFileUploadStatus.text = getString(
                                    R.string.upload_progress_pct,
                                    fileName,
                                    pct,
                                    ReceivedFileAdapter.formatFileSize(sent),
                                    ReceivedFileAdapter.formatFileSize(total)
                                )
                            } else {
                                tvFileUploadStatus.text = getString(
                                    R.string.upload_progress_bytes,
                                    fileName,
                                    ReceivedFileAdapter.formatFileSize(sent)
                                )
                            }
                        }
                    }
                }
                runtime.diagnosticsLog.log("FileUpload", "Uploaded ${entry.fileName} (${entry.sizeBytes}B) to ${peer.deviceName}")
                runOnUiThread {
                    progressFileUpload.visibility = View.GONE
                    tvFileUploadStatus.text = getString(
                        R.string.upload_done_status,
                        entry.fileName,
                        ReceivedFileAdapter.formatFileSize(entry.sizeBytes),
                        peer.deviceName
                    )
                    tvLastHandoff.text = getString(
                        R.string.handoff_last_fmt,
                        getString(R.string.upload_done_handoff, entry.fileName, peer.deviceName)
                    )
                    AppToast.makeText(this, getString(R.string.toast_upload_success, entry.fileName), AppToast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                if (e.message?.contains("401") == true && !retried) {
                    runtime.peerSessionManager.invalidateSessionToken(peer.deviceId)
                    runOnUiThread {
                        withPeerToken(peer, wantControl = false, forceRefresh = true) { fresh ->
                            uploadUriToPeer(peer, fresh, uri, retried = true)
                        }
                    }
                    return@Thread
                }
                runtime.diagnosticsLog.log("FileUpload", "Upload failed ($fileName -> ${peer.deviceName}): ${e.message}")
                runOnUiThread {
                    progressFileUpload.visibility = View.GONE
                    tvFileUploadStatus.text = getString(R.string.toast_send_failed, e.message ?: "")
                    AppToast.makeText(this, getString(R.string.toast_upload_failed, e.message ?: ""), AppToast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun postJsonWithCode(urlStr: String, body: String, token: String?, readTimeoutMs: Int = 5000): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 5000
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (!token.isNullOrBlank()) {
                setRequestProperty(CastProtocol.HEADER_TOKEN, token)
            }
        }
        OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() } ?: "{}"
        return code to text
    }

    companion object {
        @Volatile
        private var notifPromptAttemptedThisProcess = false
    }
}
