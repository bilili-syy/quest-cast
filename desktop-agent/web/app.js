(() => {
  "use strict";

  // Binary QCF1 protocol constants (24-byte big-endian header)
  const MAGIC = [0x51, 0x43, 0x46, 0x31]; // "QCF1"
  const HEADER_SIZE = 24;
  const FRAME_VIDEO = 1;
  const FRAME_AUDIO = 2;
  const CODEC_H264 = 1;
  const CODEC_JPEG = 2;
  const CODEC_PCM = 3;
  const FLAG_KEYFRAME = 0x01;
  const FLAG_CONFIG = 0x02;

  const state = {
    activeTab: "home", // home | cast | handoff | control | settings
    localInfo: null,
    peers: [],
    targetHttpBase: window.location.origin,
    targetWsUrl: "",
    targetLabel: "",
    ws: null,
    token: "",
    authenticated: false,
    remoteControlOn: false,
    rotationQuarter: 0, // 0, 1, 2, 3
    videoWidth: 0,
    videoHeight: 0,
    fpsCount: 0,
    fpsLastTs: performance.now(),
    lastMeasuredFps: 0,
    droppedFramesWindow: 0,
    targetBitrateKbps: 0,
    lastCodecName: "--",
    // Real-time Web Audio (PCM_S16LE) playback state
    audioCtx: null,
    audioEnabled: false,
    audioNextTime: 0,
    // Handoff display mode & file transfer state
    handoffDisplayMode: "MIRROR",
    uploadingFile: false,
    // WebCodecs H.264 decoder state
    h264Decoder: null,
    h264Configured: false,
    h264ConfigAnnexB: null,
    h264WaitingKey: true,
    // Screen publishing state (PC -> Quest/Phone/TV)
    castingStream: null,
    castTimer: null,
    castVideoEl: null,
    castCanvas: null,
    castCtx: null,
    castEncoding: false,
    // Pointer dragging state
    pointerDown: false,
    lastMoveSentMs: 0,
    connMode: "idle", // idle | online | streaming | error
    lastQrUrl: "",
    // Batch 1 Security: WS role deferred until AUTH_OK + pending reconnect after pair
    pendingWsRole: null,
    pendingConnectAfterPair: null,
    localAdminSessions: [],
    // Round 4+: Persistent settings, trusted devices, update, system, i18n
    lang: "zh",
    settings: null,
    trustedDevices: [],
    trustedCount: 0,
    onlineTrustedCount: 0,
    pendingPairings: [],
    activeIncomingPairId: "",
    receivedFiles: [],
    remoteApps: null,
    systemInfo: null,
    aboutInfo: null,
    lastUpdateResult: null,
    lastUpdateError: "",
    onboardingPrompted: false,
    // Real-device E2E fixes: auto-connect, reconnect, RTT, control sync, error throttle, unified modal, file progress
    autoConnectedLocal: false,
    manualDisconnect: false,
    reconnectTimer: null,
    reconnectAttempt: 0,
    autoSwitchedForStream: false,
    lastRttMs: 0,
    activeStreamInfo: null,
    targetControlReady: true,
    targetDeviceId: "",
    initiatingPeerKey: "",
    errorThrottleMap: new Map(),
    lastModalQrUrl: "",
    activeIncomingTransfer: null,
    incomingHideTimer: null,
  };

  function getOrCreateClientId() {
    try {
      let id = localStorage.getItem("questcast_client_id");
      if (!id) {
        const rand = Math.random().toString(16).slice(2, 10) + Date.now().toString(16).slice(-4);
        id = "web-" + rand;
        localStorage.setItem("questcast_client_id", id);
      }
      return id;
    } catch {
      return "web-" + (navigator.platform || "browser");
    }
  }

  const $ = (id) => document.getElementById(id);

  // Navigation & Views
  const desktopNavItems = Array.from(document.querySelectorAll(".nav-item[data-tab]"));
  const mobileNavItems = Array.from(document.querySelectorAll(".mobile-tab-item[data-tab]"));
  const allNavItems = [...desktopNavItems, ...mobileNavItems];
  const elViewHome = $("view-home");
  const elViewCast = $("view-cast");
  const elViewHandoff = $("view-handoff");
  const elViewControl = $("view-control");
  const elViewSettings = $("view-settings");
  const elNavLiveBadge = $("navLiveBadge");
  const elMobileLiveBadge = $("mobileLiveBadge");

  // Sidebar / Mobile Status Pills & Unified Add Device Modal
  const elDeviceStatusPill = $("btnDeviceStatusPill");
  const elSidebarStatusText = $("sidebarStatusText");
  const elMobileStatusPill = $("btnMobileStatusPill");
  const elMobileStatusText = $("mobileStatusText");
  const elDeviceModal = $("deviceModal");
  const elFallbackPairDetails = $("fallbackPairDetails");
  const elModalInitiateStatus = $("modalInitiateStatus");
  const elModalInitiateStatusText = $("modalInitiateStatusText");
  const elModalHostPinCard = $("modalHostPinCard");
  const elModalLocalPinLabel = $("modalLocalPinLabel");
  const elModalLocalPinValue = $("modalLocalPinValue");
  const elBtnModalRefreshPin = $("btnModalRefreshPin");
  const elModalHostRemoteNote = $("modalHostRemoteNote");
  const elModalQrBox = $("modalQrBox");
  const elModalLocalHubAddr = $("modalLocalHubAddr");
  const elBtnModalCopyUrl = $("btnModalCopyUrl");
  const elModalConnectLocalAddr = $("modalConnectLocalAddr");
  const elModalPeerCount = $("modalPeerCount");
  const elModalAuthBadge = $("modalAuthBadge");
  const elBtnFallbackInitiate = $("btnFallbackInitiate");

  // Prominent Incoming Pair Approval Modal
  const elIncomingPairModal = $("incomingPairModal");
  const elIncomingPairTypeBadge = $("incomingPairTypeBadge");
  const elIncomingPairModeBadge = $("incomingPairModeBadge");
  const elIncomingPairTitle = $("incomingPairTitle");
  const elIncomingPairName = $("incomingPairName");
  const elIncomingPairIp = $("incomingPairIp");
  const elIncomingPairFp = $("incomingPairFp");
  const elIncomingPairDesc = $("incomingPairDesc");
  const elIncomingPairQueueHint = $("incomingPairQueueHint");
  const elBtnIncomingApproveRemember = $("btnIncomingApproveRemember");
  const elBtnIncomingApproveViewOnly = $("btnIncomingApproveViewOnly");
  const elBtnIncomingDeny = $("btnIncomingDeny");

  // Home Live Status Bar & Home Received Files Card
  const elBtnHomeOnlineDevices = $("btnHomeOnlineDevices");
  const elHomeOnlineDot = $("homeOnlineDot");
  const elHomeOnlineCount = $("homeOnlineCount");
  const elHomeSessionDot = $("homeSessionDot");
  const elHomeSessionText = $("homeSessionText");
  const elBtnHomeAddDevice = $("btnHomeAddDevice");
  const elBtnHomeQuickCast = $("btnHomeQuickCast");
  const elBtnHomeQuickCastText = $("btnHomeQuickCastText");
  const elHomeFilesCountBadge = $("homeFilesCountBadge");
  const elBtnHomeRefreshFiles = $("btnHomeRefreshFiles");
  const elBtnHomeSendFile = $("btnHomeSendFile");
  const elHomeIncomingProgressBox = $("homeIncomingProgressBox");
  const elHomeIncomingFileName = $("homeIncomingFileName");
  const elHomeIncomingProgressMeta = $("homeIncomingProgressMeta");
  const elHomeIncomingProgressBar = $("homeIncomingProgressBar");
  const elHomeFilesList = $("homeFilesList");

  // Stage (Cast tab — single unified video viewer)
  const elConnPill = $("connPill");
  const elConnText = $("connText");
  const elTargetLabel = $("targetLabel");
  const elPairStatusBadge = $("pairStatusBadge");
  const elHudFriendlyPill = $("hudFriendlyPill");
  const elHudQualityLabel = $("hudQualityLabel");
  const elHudModeLabel = $("hudModeLabel");
  const elRemoteControlPill = $("remoteControlPill");
  const elToggleRemoteControl = $("toggleRemoteControl");
  const elRemoteControlUnavailableBar = $("remoteControlUnavailableBar");
  const elRemoteControlUnavailableText = $("remoteControlUnavailableText");
  const elBtnToggleAudio = $("btnToggleAudio");
  const elBtnCastDesktop = $("btnCastDesktop");
  const elBtnCastDesktopText = $("btnCastDesktopText");
  const elBtnStageMore = $("btnStageMore");
  const elStageMoreMenu = $("stageMoreMenu");
  const elBtnDisconnect = $("btnDisconnect");
  const elStagePairHintBar = $("stagePairHintBar");
  const elBtnStageAddDevice = $("btnStageAddDevice");
  const elCastControlFooter = $("castControlFooter");
  const elCanvas = $("videoCanvas");
  const ctx2d = elCanvas.getContext("2d");
  const elPlaceholder = $("stagePlaceholder");
  const elStageEmptyQrCard = $("stageEmptyQrCard");
  const elStageWaitingPeerCard = $("stageWaitingPeerCard");
  const elWaitingPeerTitle = $("waitingPeerTitle");
  const elWaitingPeerReason = $("waitingPeerReason");
  const elWaitingPeerStep1 = $("waitingPeerStep1");
  const elWaitingPeerStep2 = $("waitingPeerStep2");
  const elBtnWaitingCastToPeer = $("btnWaitingCastToPeer");
  const elBtnWaitingSwitchDevice = $("btnWaitingSwitchDevice");
  const elBtnWaitingRefresh = $("btnWaitingRefresh");
  const elStageContainer = $("stageContainer");
  const elStageQrBox = $("stageQrBox");
  const elStageLocalUrl = $("stageLocalUrl");
  const elQuickPeersChips = $("quickPeersChips");

  // Screen Control Hub tab (non-duplicated control center)
  const elLocalControlStatusBadge = $("localControlStatusBadge");
  const elControlLocalToggleCard = $("controlLocalToggleCard");
  const elControlRemoteNote = $("controlRemoteNote");
  const elToggleLocalControlQuick = $("toggleLocalControlQuick");
  const elBtnEmergencyStop = $("btnEmergencyStop");
  const elControlPeerCountBadge = $("controlPeerCountBadge");
  const elControlPeersList = $("controlPeersList");

  // Settings & Advanced Telemetry
  const elLocalName = $("localName");
  const elLocalAddr = $("localAddr");
  const elLocalAdminBox = $("localAdminBox");
  const elRemoteAccessNote = $("remoteAccessNote");
  const elBtnSettingsAddDevice = $("btnSettingsAddDevice");
  const elToggleLocalControl = $("toggleLocalControl");
  const elAdvHttpPort = $("advHttpPort");
  const elAdvCodec = $("advCodec");
  const elAdvRes = $("advRes");
  const elAdvFps = $("advFps");
  const elAdvBitrate = $("advBitrate");
  const elSessionsCountBadge = $("sessionsCountBadge");
  const elSessionsList = $("sessionsList");
  const elBtnRefreshSessions = $("btnRefreshSessions");
  const elBtnRevokeAllSessions = $("btnRevokeAllSessions");
  const elPairApprovalStack = $("pairApprovalStack");
  const elPairApprovalList = $("pairApprovalList");

  // Global Incoming Transfer Toast
  const elGlobalTransferToast = $("globalTransferToast");
  const elGlobalTransferTitle = $("globalTransferTitle");
  const elGlobalTransferMeta = $("globalTransferMeta");
  const elGlobalTransferBar = $("globalTransferBar");

  // Round 4 UI Elements
  const elBtnLangZh = $("btnLangZh");
  const elBtnLangEn = $("btnLangEn");
  const elPrefLocalControls = $("prefLocalControls");
  const elPrefRemoteNote = $("prefRemoteNote");
  const elPrefDeviceName = $("prefDeviceName");
  const elPrefQuality = $("prefQuality");
  const elPrefDownloadsDir = $("prefDownloadsDir");
  const elPrefCodec = $("prefCodec");
  const elPrefAutoReconnect = $("prefAutoReconnect");
  const elPrefBackgroundResident = $("prefBackgroundResident");
  const elPrefAutoStart = $("prefAutoStart");
  const elBtnSavePreferences = $("btnSavePreferences");

  const elTrustedDevicesCountBadge = $("trustedDevicesCountBadge");
  const elTrustedDevicesAdminWrap = $("trustedDevicesAdminWrap");
  const elTrustedDevicesRemoteNote = $("trustedDevicesRemoteNote");
  const elTrustedDevicesList = $("trustedDevicesList");
  const elBtnRefreshTrustedDevices = $("btnRefreshTrustedDevices");

  const elAdvLocalPrefsWrap = $("advLocalPrefsWrap");
  const elBtnSaveAdvancedPrefs = $("btnSaveAdvancedPrefs");
  const elAboutBuildBadge = $("aboutBuildBadge");
  const elAboutVersionText = $("aboutVersionText");
  const elUpdateUrlRow = $("updateUrlRow");
  const elPrefUpdateUrl = $("prefUpdateUrl");
  const elBtnCheckUpdate = $("btnCheckUpdate");
  const elBtnExportLogs = $("btnExportLogs");
  const elBtnReopenOnboarding = $("btnReopenOnboarding");
  const elUpdateResultBox = $("updateResultBox");
  const elUpdateStatusTitle = $("updateStatusTitle");
  const elUpdateStatusDesc = $("updateStatusDesc");
  const elUpdateReleaseNotes = $("updateReleaseNotes");
  const elUpdateSha256Wrap = $("updateSha256Wrap");
  const elUpdateSha256Code = $("updateSha256Code");
  const elBtnCopyUpdateSha256 = $("btnCopyUpdateSha256");
  const elBtnDownloadUpdate = $("btnDownloadUpdate");
  const elSettingsFirewallCmd = $("settingsFirewallCmd");
  const elBtnCopyFirewallCmd = $("btnCopyFirewallCmd");
  const elAboutNoticesList = $("aboutNoticesList");
  const elAboutPrivacyText = $("aboutPrivacyText");
  const elAboutFeedbackList = $("aboutFeedbackList");

  const elOnboardingModal = $("onboardingModal");
  const elBtnCloseOnboarding = $("btnCloseOnboarding");
  const elOnboardingFirewallCmd = $("onboardingFirewallCmd");
  const elBtnCopyOnboardingFw = $("btnCopyOnboardingFw");
  const elBtnCompleteOnboarding = $("btnCompleteOnboarding");

  // =========================================================================
  // Bilingual i18n Dictionary (zh / en)
  // =========================================================================
  const I18N = {
    zh: {
      "doc.title": "星链投屏 — 跨设备投屏 · 应用流转 · 屏幕控制",
      "brand.name": "星链投屏",
      "nav.home": "首页",
      "nav.cast": "投屏",
      "nav.handoff": "应用流转",
      "nav.control": "屏幕控制",
      "nav.settings": "设置",
      "nav.homeShort": "首页",
      "nav.castShort": "投屏",
      "nav.handoffShort": "流转",
      "nav.controlShort": "控制",
      "nav.settingsShort": "设置",
      "status.waiting": "等待设备连接",
      "hero.title": "跨设备投屏 · 无缝流转",
      "hero.subtitle": "让画面、应用与文件在电脑、手机、电视与 Quest 3 之间自由流动",
      "home.onlineLabel": "信任与在线",
      "home.sessionLabel": "当前会话",
      "home.deviceManageLabel": "设备互联",
      "home.receivedFilesTitle": "收到的文件",
      "home.receivedFilesSub": "局域网直传文件将自动保存原文件名，支持实时进度与一键打开所在文件夹",
      "home.sendFile": "发送文件",
      "home.quickCast": "一键投屏",
      "home.stopCast": "停止投屏",
      "common.addDevice": "+ 添加设备",
      "cast.controlUnavailable": "仅观看模式：如需远程反控，请在对方「屏幕控制」页开启远程控制与无障碍服务（不影响正常观看画面）",
      "cast.controlUnavailableQuest": "仅观看模式：Quest 沉浸式 3D 视图仅支持观看；如需反控 2D 面板请在 Quest 上开启远程控制与无障碍服务（不影响正常观看画面）",
      "cast.waitingBadge": "已配对并连接 · 等待对方推送画面",
      "cast.waitingReason": "受手机 / Quest 系统隐私限制，电脑端无法远程静默开启对方录屏。",
      "cast.waitingStep2": "点击「开始投屏本机画面」并允许系统录屏弹窗，画面与声音将自动显示在此处",
      "cast.waitingCastDesktop": "改为投射电脑屏幕",
      "cast.waitingSwitchDevice": "切换其他设备",
      "settings.openAddDevice": "添加设备 / 附近互联",
      "settings.prefDownloadsDir": "接收文件保存目录",
      "settings.prefDownloadsDirPh": "留空使用默认 Downloads/QuestLinkCast-Downloads 目录",
      "modal.addDeviceTitle": "添加设备",
      "modal.addDeviceSub": "自动发现同一局域网设备，点击即连，对方点一次「允许并记住」双方永久互信",
      "modal.fallbackSummary": "找不到设备或对方无法确认？",
      "modal.qrTitle": "扫码或输入下方地址快速访问",
      "modal.qrHint": "手机或 Quest 3 浏览器访问下方地址，即可免安装使用或进行备用配对。",
      "modal.connectFormTitle": "手动输入对方 IP 连接",
      "modal.manualIpPlaceholder": "对方 IP，例如 192.168.1.50:18765",
      "modal.optionalPinPlaceholder": "对方 6 位配对码（留空将向对方弹窗请求确认）",
      "modal.initiateConnect": "发起连接",
      "incoming.deviceName": "请求设备",
      "incoming.sourceIp": "局域网地址",
      "incoming.fingerprint": "安全核验码",
      "incoming.desc": "允许一次后，双方将永久互相记住，后续连接与投屏无需再次确认，也可随时在设置中取消信任。",
      "incoming.allowRemember": "允许并记住",
      "incoming.allowViewOnly": "仅允许观看",
      "incoming.deny": "拒绝",
      "bento.castTitle": "投屏",
      "bento.castDesc": "将内容投到大屏",
      "bento.handoffTitle": "应用流转",
      "bento.handoffDesc": "在设备间接续使用应用",
      "bento.controlTitle": "屏幕控制",
      "bento.controlDesc": "远程操控另一台设备",
      "bento.controlCta": "开始控制",
      "cast.pageTitle": "跨设备投屏",
      "cast.pageSub": "低延迟观看手机 / 电视 / Quest 3 画面，或将本机屏幕一键投送到局域网大屏",
      "cast.pickDevice": "选择附近设备",
      "cast.disconnected": "未连接设备",
      "cast.noTarget": "未选择设备",
      "cast.remoteControl": "远程反控",
      "cast.audioMuted": "静音",
      "cast.audioOn": "声音已开",
      "cast.castDesktop": "投射本机屏幕",
      "cast.stopCast": "停止投屏",
      "cast.fullscreen": "全屏",
      "cast.more": "更多 ▾",
      "cast.refreshFrame": "刷新画面",
      "cast.rotate": "旋转 90°",
      "cast.copyUrl": "复制访问地址",
      "cast.disconnect": "断开连接",
      "cast.pairHintTitle": "尚未完成设备配对",
      "cast.pairHintDesc": "点击「+ 添加设备」选择附近设备并完成一次确认，即可解锁触控点击、键鼠操作与远程文字输入。",
      "cast.qrCaption": "扫码免安装打开",
      "cast.emptyTitle": "扫码或选择设备，即刻开始投屏",
      "cast.loadingUrl": "正在获取本机地址...",
      "cast.step1": "确保手机、电视或 Quest 3 与电脑连接同一 Wi-Fi",
      "cast.step2": "用设备扫码或浏览器输入上方地址，免装软件即可观看",
      "cast.step3": "点击下方「投射本机屏幕」或选择附近设备立即互联",
      "cast.textPlaceholder": "输入中文或英文发送到远端设备...",
      "cast.sendText": "发送文字",
      "cast.nearbyLabel": "附近设备",
      "key.back": "◀ 返回",
      "key.home": "⌂ 主页",
      "key.recents": "▢ 多任务",
      "key.enter": "↵ 确认",
      "key.volDown": "音量-",
      "key.volUp": "音量+",
      "auth.paired": "已配对",
      "auth.unpaired": "未配对",
      "auth.readOnly": "只读预览",
      "auth.controlReady": "已允许控制",
      "handoff.pageTitle": "应用流转",
      "handoff.pageSub": "跨设备一键打开远端应用并自动投屏，支持网页链接接续、剪贴板同步与局域网文件快传",
      "handoff.targetPrefix": "目标：",
      "handoff.switchDevice": "切换设备",
      "handoff.pairTitle": "尚未配对目标设备",
      "handoff.pairDesc": "点击「+ 添加设备」完成一次确认后，即可获取远端应用列表、流转网页链接与同步剪贴板。",
      "handoff.appsTitle": "远端应用一键流转",
      "handoff.appsSub": "点击任意应用将在目标设备打开并自动切入实时画面",
      "handoff.refreshApps": "刷新列表",
      "handoff.displayModeLabel": "流转模式",
      "handoff.modeMirror": "全屏镜像",
      "handoff.modeVirtual": "单应用独立屏",
      "handoff.appsEmptyInit": "完成一次设备添加与确认后点击「刷新列表」，即可浏览并一键打开远端应用。",
      "handoff.urlTitle": "链接流转",
      "handoff.urlSub": "在 Quest 3 / 电视 / 手机 / 电脑上立即接续浏览",
      "handoff.openUrlBtn": "在远端设备打开链接",
      "handoff.clipTitle": "双向剪贴板同步",
      "handoff.clipSub": "跨设备实时互传文本与片段",
      "handoff.pullClip": "从远端拉取",
      "handoff.clipPlaceholder": "输入或粘贴文本，一键推送到远端设备剪贴板...",
      "handoff.pushClip": "推送到远端",
      "handoff.copyLocalClip": "复制本地",
      "handoff.filesTitle": "文件 / APK 局域网快传",
      "handoff.filesSub": "拖拽或选择任意文件与安装包直传目标设备，不走公网、原速传输",
      "handoff.refreshFiles": "刷新文件列表",
      "handoff.dropTitle": "拖拽文件或 .apk 到此处发送",
      "handoff.dropSub": "同一 Wi-Fi 直传 · 单文件最高支持 4 GB · 自动完整性校验",
      "handoff.chooseFile": "选择本地文件 / APK",
      "handoff.uploading": "上传中...",
      "handoff.receivedTitle": "已接收文件列表",
      "handoff.filesEmpty": "暂无已接收文件，可从左侧上传或由手机 / Quest 3 发送至此设备。",
      "control.pageTitle": "屏幕控制与安全开关",
      "control.pageSub": "集中管理本机反控权限，或一键选择附近设备进入实时反控画面",
      "control.localTitle": "本机反控安全开关",
      "control.localSub": "控制是否允许其他局域网设备操作本机 Windows 鼠标与键盘",
      "control.badgeOff": "已安全关闭",
      "control.badgeOn": "已开启反控",
      "control.badgeLocalOnly": "仅本机可设置",
      "control.remoteNote": "当前正通过其他设备远程访问控制台。出于安全保护，仅在本机电脑浏览器中可以开启或关闭本机键鼠反控权限。",
      "control.emergencyTitle": "紧急安全断开",
      "control.emergencyDesc": "遇到异常操作时，立刻关闭本机键鼠反控并断开当前所有连接。",
      "control.emergencyBtn": "一键急停断开",
      "control.peersTitle": "操控附近设备",
      "control.peersSub": "点击「开始控制」自动切入投屏画面并开启远程反控",
      "control.peersSearching": "正在搜索附近可控制的设备...",
      "control.manualBtn": "手动输入地址连接",
      "control.scopeTitle": "反控适用范围提示（含 Quest 3 2D / 3D 说明）",
      "control.scopeSub": "清晰了解不同设备与应用形态的反控支持情况",
      "control.scopeOkTitle": "支持远程触控 / 键鼠反控",
      "control.scopeOkDesc": "Windows 电脑桌面（开启本机反控开关后）、Android 手机常规应用、Quest 3 的 2D 应用面板 / 浏览器 / 系统设置，以及返回、主页、音量和中文文字输入。",
      "control.scopeInfoTitle": "仅支持高清投屏观看",
      "control.scopeInfoDesc": "Quest 3 沉浸式 3D VR 游戏受头显系统安全机制限制，无法接收外部虚拟触控事件；此时仍可流畅投屏观看画面并同步声音。",
      "common.refreshPeers": "刷新附近设备",
      "common.copyUrl": "复制地址",
      "common.refresh": "刷新",
      "common.connect": "连接",
      "common.connectNow": "立即连接",
      "common.connectLocal": "连接本机服务",
      "common.viewNearby": "查看附近设备",
      "common.localService": "本机服务",
      "common.loading": "加载中...",
      "common.pairNow": "立即配对",
      "common.searchingPeers": "正在搜索附近设备...",
      "common.pinPlaceholder": "输入 6 位配对码",
      "common.pinPlaceholderShort": "6 位配对码",
      "common.manualHostPh": "例如 192.168.1.50:18765",
      "settings.pageTitle": "设置与设备信息",
      "settings.pageSub": "管理设备名称、安全配对、日常偏好、信任设备与版本更新",
      "settings.localServiceTitle": "本机星链投屏服务",
      "settings.localServiceSub": "纯局域网直连 · 数据不经公网",
      "settings.deviceNameLabel": "设备名称",
      "settings.lanUrlLabel": "局域网访问地址",
      "settings.pinLabel": "本机 6 位安全配对码",
      "settings.refreshPin": "刷新配对码",
      "settings.allowControlTitle": "允许远程键鼠控制本机电脑",
      "settings.allowControlHint": "默认关闭 · 仅本机电脑浏览器可修改此安全开关",
      "settings.remoteAccessNote": "当前正通过其他设备访问控制台。出于安全保护，本机 6 位配对码与本机管理设置仅在本机电脑浏览器可见与修改。",
      "settings.prefTitle": "基本偏好",
      "settings.prefSub": "自定义可见设备名、自动重连、托盘驻留与开机自启",
      "settings.prefDeviceName": "可见设备名称",
      "settings.prefDeviceNamePh": "例如：客厅主机 PC",
      "settings.prefQuality": "默认画质偏好",
      "settings.prefCodec": "编码偏好（H.264 / JPEG）",
      "settings.prefAutoReconnect": "断线自动重连",
      "settings.prefAutoReconnectHint": "Wi-Fi 抖动时自动尝试恢复连接",
      "settings.prefTray": "系统托盘驻留",
      "settings.prefTrayHint": "关闭浏览器窗口后服务仍在托盘后台运行",
      "settings.prefAutoStart": "Windows 开机自启",
      "settings.prefAutoStartHint": "登录 Windows 时自动静默启动星链投屏",
      "settings.savePrefs": "保存偏好设置",
      "settings.saveAdvancedPrefs": "保存高级配置",
      "settings.prefRemoteOnly": "仅在本机电脑控制台可编辑持久化偏好设置；右上角语言切换可随时生效。",
      "settings.trustedTitle": "已配对与信任设备",
      "settings.trustedSub": "重命名或取消信任已配对设备，或立即吊销当前活跃会话",
      "settings.trustedListTitle": "信任设备列表",
      "settings.noTrusted": "暂无已信任设备",
      "settings.sessionsTitle": "当前活跃会话",
      "settings.revokeAll": "全部踢出",
      "settings.noSessions": "暂无活跃会话",
      "settings.trustedRemoteNote": "信任设备与活跃会话管理仅在本机电脑浏览器中可用。",
      "settings.manualTitle": "手动连接远端设备",
      "settings.manualSub": "未自动搜索到设备时，输入对方显示的局域网地址直连",
      "settings.manualHostLabel": "设备局域网地址",
      "settings.aboutTitle": "检查更新、本地日志与关于",
      "settings.aboutSub": "版本信息、更新检查、脱敏诊断日志导出、MIT 开源许可与隐私说明",
      "settings.versionLabel": "当前版本与构建号",
      "settings.checkUpdate": "检查更新",
      "settings.exportLogs": "一键导出本地日志",
      "settings.reopenGuide": "查看使用引导",
      "settings.updateUrlLabel": "更新源 Manifest URL（仅支持 HTTPS）",
      "settings.downloadUpdate": "下载新版本",
      "settings.copySha256": "复制 SHA-256",
      "settings.fwTitle": "Windows 防火墙快速放行命令（管理员 PowerShell / CMD）",
      "settings.fwSub": "若其他设备搜索不到本机，复制以下命令在管理员终端执行以放行专用网络端口",
      "settings.fwCopy": "复制命令",
      "settings.ossTitle": "开源许可（MIT）与第三方声明",
      "settings.privacyTitle": "隐私政策与数据安全说明",
      "settings.feedbackTitle": "问题反馈与支持",
      "settings.feedbackDefault": "导出本地日志后发给开发者",
      "settings.faqTitle": "常见问题与使用指南",
      "settings.advSummary": "高级设置（编码偏好、更新源、防火墙命令与技术参数）",
      "settings.advCodecUpdateTitle": "编码偏好与更新源配置",
      "settings.advTechTitle": "ABR、端口与协议技术参数",
      "quality.720p30": "流畅 (720p 30帧)",
      "quality.1080p30": "高清 (1080p 30帧)",
      "quality.1080p60": "超清 (1080p 60帧)",
      "codec.h264": "H.264 极速硬件加速",
      "codec.jpeg": "JPEG 兼容模式",
      "update.doneTitle": "检查完成",
      "adv.httpPort": "HTTP / WS 服务端口",
      "adv.discPort": "局域网发现端口",
      "adv.protocol": "流媒体封装协议",
      "adv.audioFormat": "音频编码格式",
      "adv.videoCodec": "当前视频解码",
      "adv.telemetry": "当前分辨率 / 帧率 / ABR 码率",
      "adv.capWebCodecs": "WebCodecs H.264 硬件解码",
      "adv.capDisplayMedia": "浏览器屏幕共享（getDisplayMedia）",
      "adv.capClipboard": "系统剪贴板 API",
      "adv.detecting": "检测中",
      "faq.q1": "Quest 3 玩 3D 游戏时为什么无法远程反控？",
      "faq.a1": "Quest 3 运行 2D 应用面板、系统设置和网页浏览器时，支持通过星链投屏进行触控点击与远程文字输入。进入全沉浸 3D VR 游戏后，头显系统会隔离外部平面触控输入以确保 VR 交互安全，此时仍可保持高清低延迟投屏观看。",
      "faq.q2": "搜索不到附近设备怎么办？",
      "faq.a2": "请依次检查：① 所有设备已连接同一台 Wi-Fi 路由器（建议 5GHz 频段且关闭路由器「AP 隔离」）；② 电脑 Windows 防火墙已放行星链投屏通过专用网络；③ 若处于跨网段环境，可直接在上方「手动连接远端设备」中输入对方的局域网地址连接。",
      "faq.q3": "电视或 Quest 3 如何免安装软件直接观看电脑投屏？",
      "faq.a3": "只需 3 步：① 在电脑上打开星链投屏并点击首页「一键投屏」共享画面；② 打开智能电视或 Quest 3 自带浏览器，扫描「投屏」页二维码或输入上方局域网访问地址；③ 页面加载后点击「连接本机服务」即可免安装实时观看。",
      "modal.devicesTitle": "附近设备与快速连接",
      "modal.devicesSub": "自动搜索同一 Wi-Fi 下的星链投屏设备，点击即可一键连接；无法确认时可展开底部备用配对码",
      "modal.connectLocalTitle": "连接本机服务观看 / 协作",
      "modal.connectLocalSub": "当前控制台所在设备",
      "modal.nearbyOnline": "附近在线设备",
      "modal.pinTitle": "6 位配对码验证",
      "modal.pinHint": "输入目标设备屏幕上显示的 6 位配对码，解锁远程控制、应用流转与剪贴板同步。",
      "modal.pinPlaceholder": "输入 6 位数字配对码",
      "modal.pairSubmit": "配对",
      "guide.title": "欢迎使用星链投屏 · 快速上手指南",
      "guide.sub": "首次启动 4 项关键提示，助你一分钟开启局域网超低延迟互联",
      "guide.step1Title": "同一局域网 Wi-Fi（推荐 5GHz）",
      "guide.step1Desc": "请确保电脑、手机、智能电视与 Quest 3 连接在同一台路由器下，并关闭路由器的「AP 隔离」功能；所有数据仅走本地局域网，不经过公网。",
      "guide.step2Title": "点一下设备 + 对方允许即可长期互信",
      "guide.step2Desc": "在「添加设备」中点击附近设备，对方点一次「允许并记住」即建立双向长期信任，无需重复输入配对码；本机键鼠反控默认关闭，可按需开启或一键急停。",
      "guide.step3Title": "Windows 防火墙快速放行",
      "guide.step3Desc": "若附近设备列表为空，可在管理员 PowerShell 中运行以下命令放行专用网络 TCP 18765 与 UDP 18766 端口：",
      "guide.step4Title": "Quest 3 3D 应用与 DRM 受保护内容边界",
      "guide.step4Desc": "Quest 3 2D 面板与浏览器支持完整触控反控；沉浸式 3D VR 游戏及受系统 DRM 保护的视频受平台安全机制限制，仅支持投屏观看或按系统策略显示。",
      "guide.doneBtn": "我知道了，开始使用",
      "action.rename": "改名",
      "action.untrust": "取消信任",
    },
    en: {
      "doc.title": "QuestLinkCast — Cross-Device Casting · App Handoff · Remote Control",
      "brand.name": "QuestLinkCast",
      "nav.home": "Home",
      "nav.cast": "Cast",
      "nav.handoff": "Handoff",
      "nav.control": "Control",
      "nav.settings": "Settings",
      "nav.homeShort": "Home",
      "nav.castShort": "Cast",
      "nav.handoffShort": "Handoff",
      "nav.controlShort": "Control",
      "nav.settingsShort": "Settings",
      "status.waiting": "Waiting for devices",
      "hero.title": "Cross-Device Cast · Seamless Flow",
      "hero.subtitle": "Stream screens, hand off apps, and transfer files across PC, Phone, TV, and Quest 3 on your LAN",
      "home.onlineLabel": "Trusted & Online",
      "home.sessionLabel": "Session",
      "home.deviceManageLabel": "Devices",
      "home.receivedFilesTitle": "Received Files",
      "home.receivedFilesSub": "Files are saved with original names over LAN, with live progress and Reveal in Folder",
      "home.sendFile": "Send File",
      "home.quickCast": "Quick Cast",
      "home.stopCast": "Stop Cast",
      "common.addDevice": "+ Add Device",
      "cast.controlUnavailable": "View-only mode: to enable mouse/keyboard control, turn on Remote Control & Accessibility on the target device (viewing works without it)",
      "cast.controlUnavailableQuest": "View-only mode: Quest 3D views are view-only; enable Remote Control & Accessibility on Quest for 2D panels (viewing works without it)",
      "cast.waitingBadge": "Connected & Paired · Waiting for Cast",
      "cast.waitingReason": "Due to Phone / Quest privacy rules, this PC cannot silently start screen recording remotely.",
      "cast.waitingStep2": "Tap \"Start Casting This Screen\" and accept the system capture prompt — video and audio will appear automatically here",
      "cast.waitingCastDesktop": "Cast PC Screen Instead",
      "cast.waitingSwitchDevice": "Switch Device",
      "settings.openAddDevice": "Add Device / Nearby LAN",
      "settings.prefDownloadsDir": "Received Files Save Directory",
      "settings.prefDownloadsDirPh": "Leave blank to use default Downloads/QuestLinkCast-Downloads",
      "modal.addDeviceTitle": "Add Device",
      "modal.addDeviceSub": "Auto-discover LAN devices — click to connect and approve once for permanent mutual trust",
      "modal.fallbackSummary": "Can't find device or unable to approve?",
      "modal.qrTitle": "Scan QR or Open LAN URL",
      "modal.qrHint": "Open this LAN URL on your phone or Quest 3 browser for zero-install viewing or fallback pairing.",
      "modal.connectFormTitle": "Manual IP Connect",
      "modal.manualIpPlaceholder": "Target IP, e.g. 192.168.1.50:18765",
      "modal.optionalPinPlaceholder": "Optional 6-digit PIN (leave blank for one-tap approval)",
      "modal.initiateConnect": "Connect",
      "incoming.deviceName": "Device",
      "incoming.sourceIp": "LAN Address",
      "incoming.fingerprint": "Verification Code",
      "incoming.desc": "Approving once remembers both devices permanently for seamless future reconnects. You can untrust anytime in Settings.",
      "incoming.allowRemember": "Allow & Remember",
      "incoming.allowViewOnly": "View Only",
      "incoming.deny": "Deny",
      "bento.castTitle": "Cast",
      "bento.castDesc": "Mirror content to any big screen",
      "bento.handoffTitle": "App Handoff",
      "bento.handoffDesc": "Continue apps & files across devices",
      "bento.controlTitle": "Remote Control",
      "bento.controlDesc": "Control another device seamlessly",
      "bento.controlCta": "Start Control",
      "cast.pageTitle": "Cross-Device Cast",
      "cast.pageSub": "Low-latency viewing for Phone / TV / Quest 3, or cast this PC screen to any LAN display",
      "cast.pickDevice": "Nearby Devices",
      "cast.disconnected": "Disconnected",
      "cast.noTarget": "No device selected",
      "cast.remoteControl": "Remote Control",
      "cast.audioMuted": "Muted",
      "cast.audioOn": "Audio On",
      "cast.castDesktop": "Cast Desktop",
      "cast.stopCast": "Stop Cast",
      "cast.fullscreen": "Fullscreen",
      "cast.more": "More ▾",
      "cast.refreshFrame": "Refresh Frame",
      "cast.rotate": "Rotate 90°",
      "cast.copyUrl": "Copy LAN URL",
      "cast.disconnect": "Disconnect",
      "cast.pairHintTitle": "Device Not Paired Yet",
      "cast.pairHintDesc": "Click \"+ Add Device\" to connect and approve once to unlock touch, mouse/keyboard control, and remote text input.",
      "cast.qrCaption": "Scan to open without install",
      "cast.emptyTitle": "Scan QR or pick a device to start casting",
      "cast.loadingUrl": "Loading local LAN URL...",
      "cast.step1": "Make sure Phone, TV, or Quest 3 is on the same Wi-Fi as this PC",
      "cast.step2": "Scan the QR code or open the URL above in any browser",
      "cast.step3": "Click \"Cast Desktop\" or select a nearby device below to connect",
      "cast.textPlaceholder": "Type text to send to the remote device...",
      "cast.sendText": "Send Text",
      "cast.nearbyLabel": "Nearby",
      "key.back": "◀ Back",
      "key.home": "⌂ Home",
      "key.recents": "▢ Recents",
      "key.enter": "↵ Enter",
      "key.volDown": "Vol -",
      "key.volUp": "Vol +",
      "auth.paired": "Paired",
      "auth.unpaired": "Unpaired",
      "auth.readOnly": "Read-Only",
      "auth.controlReady": "Control Ready",
      "handoff.pageTitle": "App Handoff",
      "handoff.pageSub": "Launch remote apps with auto-cast, share URLs, sync clipboard, and fast LAN file/APK transfer",
      "handoff.targetPrefix": "Target: ",
      "handoff.switchDevice": "Switch Device",
      "handoff.pairTitle": "Target Device Not Paired",
      "handoff.pairDesc": "Click \"+ Add Device\" and approve once to browse remote apps, open links, and sync clipboard.",
      "handoff.appsTitle": "One-Tap Remote App Launch",
      "handoff.appsSub": "Click any app to launch it remotely and switch straight into live viewing",
      "handoff.refreshApps": "Refresh Apps",
      "handoff.displayModeLabel": "Display Mode",
      "handoff.modeMirror": "Full Mirror",
      "handoff.modeVirtual": "Single-App Screen",
      "handoff.appsEmptyInit": "Add & approve a device, then click \"Refresh Apps\" to launch remote apps.",
      "handoff.urlTitle": "URL Handoff",
      "handoff.urlSub": "Continue browsing immediately on Quest 3, TV, Phone, or PC",
      "handoff.openUrlBtn": "Open URL on Remote Device",
      "handoff.clipTitle": "Two-Way Clipboard Sync",
      "handoff.clipSub": "Share text snippets across LAN devices in real time",
      "handoff.pullClip": "Pull Remote",
      "handoff.clipPlaceholder": "Type or paste text to push to the remote device clipboard...",
      "handoff.pushClip": "Push to Remote",
      "handoff.copyLocalClip": "Copy Local",
      "handoff.filesTitle": "Fast LAN File / APK Transfer",
      "handoff.filesSub": "Drag & drop or pick any file or APK directly over LAN with full-speed integrity checks",
      "handoff.refreshFiles": "Refresh Files",
      "handoff.dropTitle": "Drop a file or .apk here to send",
      "handoff.dropSub": "Direct Wi-Fi transfer · Up to 4 GB per file · Automatic SHA-256 check",
      "handoff.chooseFile": "Choose Local File / APK",
      "handoff.uploading": "Uploading...",
      "handoff.receivedTitle": "Received Files",
      "handoff.filesEmpty": "No received files yet. Upload from the left or send from Phone / Quest 3.",
      "control.pageTitle": "Remote Control & Safety",
      "control.pageSub": "Manage local PC input control or jump straight into controlling a nearby device",
      "control.localTitle": "Local PC Input Safety Switch",
      "control.localSub": "Control whether paired LAN devices can move this PC's mouse and keyboard",
      "control.badgeOff": "Safely Off",
      "control.badgeOn": "Control On",
      "control.badgeLocalOnly": "Local PC Only",
      "control.remoteNote": "Viewing remotely. For security, local PC mouse/keyboard control can only be toggled from the local PC browser.",
      "control.emergencyTitle": "Emergency Disconnect",
      "control.emergencyDesc": "Immediately disable local PC input control and close all active connections.",
      "control.emergencyBtn": "Emergency Stop",
      "control.peersTitle": "Control Nearby Devices",
      "control.peersSub": "Click \"Start Control\" to enter live viewing with remote control armed",
      "control.peersSearching": "Searching for nearby controllable devices...",
      "control.manualBtn": "Connect Manually by IP",
      "control.scopeTitle": "Remote Control Scope (Quest 3 2D / 3D)",
      "control.scopeSub": "Clear overview of supported devices and app modes",
      "control.scopeOkTitle": "Full Touch / Mouse & Keyboard Control",
      "control.scopeOkDesc": "Windows desktop (when enabled locally), Android apps, Quest 3 2D panels / browser / settings, plus Back, Home, Volume, and text input.",
      "control.scopeInfoTitle": "HD Viewing & Audio Only",
      "control.scopeInfoDesc": "Quest 3 immersive 3D VR games isolate external 2D touch events by platform policy; live HD viewing and audio remain fully available.",
      "common.refreshPeers": "Refresh Peers",
      "common.copyUrl": "Copy URL",
      "common.refresh": "Refresh",
      "common.connect": "Connect",
      "common.connectNow": "Connect Now",
      "common.connectLocal": "Connect Local Hub",
      "common.viewNearby": "Nearby Devices",
      "common.localService": "Local Service",
      "common.loading": "Loading...",
      "common.pairNow": "Pair Now",
      "common.searchingPeers": "Searching nearby devices...",
      "common.pinPlaceholder": "Enter 6-digit PIN",
      "common.pinPlaceholderShort": "6-digit PIN",
      "common.manualHostPh": "e.g. 192.168.1.50:18765",
      "settings.pageTitle": "Settings & Device Info",
      "settings.pageSub": "Manage device name, pairing, everyday preferences, trusted devices, and updates",
      "settings.localServiceTitle": "Local QuestLinkCast Service",
      "settings.localServiceSub": "100% LAN Direct · Zero Cloud Relay",
      "settings.deviceNameLabel": "Device Name",
      "settings.lanUrlLabel": "LAN Access URL",
      "settings.pinLabel": "Local 6-Digit Pairing PIN",
      "settings.refreshPin": "Rotate PIN",
      "settings.allowControlTitle": "Allow remote mouse & keyboard control",
      "settings.allowControlHint": "Off by default · Only editable on local PC browser",
      "settings.remoteAccessNote": "Viewing remotely. For security, the 6-digit PIN and host controls are only visible on the local PC browser.",
      "settings.prefTitle": "General Preferences",
      "settings.prefSub": "Customize device name, auto-reconnect, tray resident, and Windows auto-start",
      "settings.prefDeviceName": "Visible Device Name",
      "settings.prefDeviceNamePh": "e.g. Living Room PC",
      "settings.prefQuality": "Default Quality Preset",
      "settings.prefCodec": "Codec Preference (H.264 / JPEG)",
      "settings.prefAutoReconnect": "Auto-Reconnect",
      "settings.prefAutoReconnectHint": "Automatically recover when Wi-Fi drops briefly",
      "settings.prefTray": "System Tray Resident",
      "settings.prefTrayHint": "Keep service running in tray after closing browser",
      "settings.prefAutoStart": "Start with Windows",
      "settings.prefAutoStartHint": "Launch QuestLinkCast silently when signing into Windows",
      "settings.savePrefs": "Save Preferences",
      "settings.saveAdvancedPrefs": "Save Advanced Settings",
      "settings.prefRemoteOnly": "Persistent host preferences can only be modified from the local PC console; language switch applies immediately.",
      "settings.trustedTitle": "Trusted & Paired Devices",
      "settings.trustedSub": "Rename or untrust paired devices, and revoke active sessions immediately",
      "settings.trustedListTitle": "Trusted Devices",
      "settings.noTrusted": "No trusted devices yet",
      "settings.sessionsTitle": "Active Sessions",
      "settings.revokeAll": "Revoke All",
      "settings.noSessions": "No active sessions",
      "settings.trustedRemoteNote": "Trusted devices and session controls are only available on the local PC browser.",
      "settings.manualTitle": "Manual Remote Connect",
      "settings.manualSub": "Enter another device's LAN host:port directly when discovery is unavailable",
      "settings.manualHostLabel": "Device LAN Address",
      "settings.aboutTitle": "Updates, Local Logs & About",
      "settings.aboutSub": "Version info, update checks, redacted log export, MIT license, and privacy policy",
      "settings.versionLabel": "Version & Build",
      "settings.checkUpdate": "Check Updates",
      "settings.exportLogs": "Export Local Logs",
      "settings.reopenGuide": "Quick Guide",
      "settings.updateUrlLabel": "Update Manifest URL (HTTPS required)",
      "settings.downloadUpdate": "Download Update",
      "settings.copySha256": "Copy SHA-256",
      "settings.fwTitle": "Windows Firewall Allow Commands (Admin PowerShell / CMD)",
      "settings.fwSub": "If nearby devices cannot discover this PC, run these commands as Administrator to allow Private LAN ports",
      "settings.fwCopy": "Copy Commands",
      "settings.ossTitle": "Open Source License (MIT) & Notices",
      "settings.privacyTitle": "Privacy Policy & Local Security",
      "settings.feedbackTitle": "Feedback & Support",
      "settings.feedbackDefault": "Export local logs and send to the developer",
      "settings.faqTitle": "FAQ & Troubleshooting",
      "settings.advSummary": "Advanced Settings (Codec, Update Feed, Firewall & Telemetry)",
      "settings.advCodecUpdateTitle": "Codec Preference & Update Feed",
      "settings.advTechTitle": "ABR, Ports & Protocol Telemetry",
      "quality.720p30": "Smooth (720p 30fps)",
      "quality.1080p30": "HD (1080p 30fps)",
      "quality.1080p60": "Ultra HD (1080p 60fps)",
      "codec.h264": "H.264 Hardware Accelerated",
      "codec.jpeg": "JPEG Compatibility Mode",
      "update.doneTitle": "Check Complete",
      "adv.httpPort": "HTTP / WS Service Port",
      "adv.discPort": "LAN Discovery Port",
      "adv.protocol": "Media Framing Protocol",
      "adv.audioFormat": "Audio Format",
      "adv.videoCodec": "Active Video Decoder",
      "adv.telemetry": "Resolution / FPS / ABR Bitrate",
      "adv.capWebCodecs": "WebCodecs H.264 Hardware Decode",
      "adv.capDisplayMedia": "Browser Screen Capture (getDisplayMedia)",
      "adv.capClipboard": "System Clipboard API",
      "adv.detecting": "Checking",
      "faq.q1": "Why can't I remote control immersive 3D VR games on Quest 3?",
      "faq.a1": "Quest 3 supports full remote touch and text input for 2D app panels, settings, and browsers. Immersive 3D VR games isolate external 2D touch events for VR safety, while HD low-latency viewing and audio continue smoothly.",
      "faq.q2": "What if nearby devices don't show up?",
      "faq.a2": "Check: (1) All devices are on the same Wi-Fi router (5GHz recommended, AP Isolation off); (2) Windows Firewall allows QuestLinkCast on Private networks; (3) On separate subnets, use Manual Remote Connect with the peer's LAN IP:port.",
      "faq.q3": "How can a TV or Quest 3 watch my PC screen without installing an app?",
      "faq.a3": "3 steps: (1) Click Quick Cast on this PC; (2) Open the TV or Quest 3 browser and scan the QR code or enter the LAN URL; (3) Click \"Connect Local Hub\" to watch live right in the browser.",
      "modal.devicesTitle": "Nearby Devices & Quick Connect",
      "modal.devicesSub": "Auto-discover QuestLinkCast devices on the same Wi-Fi — click to connect, or expand fallback PIN if needed",
      "modal.connectLocalTitle": "Connect Local Service (View / Collaborate)",
      "modal.connectLocalSub": "This host console device",
      "modal.nearbyOnline": "Online Nearby Devices",
      "modal.pinTitle": "6-Digit PIN Pairing",
      "modal.pinHint": "Enter the 6-digit PIN shown on the target device to unlock remote control, app handoff, and clipboard sync.",
      "modal.pinPlaceholder": "Enter 6-digit numeric PIN",
      "modal.pairSubmit": "Pair",
      "guide.title": "Welcome to QuestLinkCast · Quick Start",
      "guide.sub": "4 essential tips to get ultra-low-latency LAN casting running in under a minute",
      "guide.step1Title": "Same LAN Wi-Fi (5GHz Recommended)",
      "guide.step1Desc": "Connect PC, Phone, TV, and Quest 3 to the same router with AP Isolation disabled. All media stays strictly on your local network.",
      "guide.step2Title": "One-Tap Device Approval & Long-Term Trust",
      "guide.step2Desc": "Click a nearby device and tap \"Allow & Remember\" once on the target screen for permanent mutual trust—no PIN needed. Remote input stays OFF by default until enabled.",
      "guide.step3Title": "Windows Firewall Quick Allow",
      "guide.step3Desc": "If nearby discovery is empty, run these commands in an Administrator PowerShell to allow Private network TCP 18765 & UDP 18766:",
      "guide.step4Title": "Quest 3 3D Games & DRM Boundaries",
      "guide.step4Desc": "Quest 3 2D panels and browsers support full remote touch control. Immersive 3D VR games and DRM-protected video follow platform security boundaries.",
      "guide.doneBtn": "Got it, Let's Start",
      "action.rename": "Rename",
      "action.untrust": "Untrust",
    },
  };

  function t(key) {
    const dict = I18N[state.lang] || I18N.zh;
    return dict[key] || I18N.zh[key] || key;
  }

  function msg(zh, en) {
    return state.lang === "en" ? en : zh;
  }

  function isSafeExternalUrl(raw) {
    if (typeof raw !== "string") return false;
    try {
      const u = new URL(raw.trim());
      if (u.protocol === "https:") return true;
      if (u.protocol === "http:") {
        const h = u.hostname.toLowerCase();
        return h === "127.0.0.1" || h === "localhost" || h === "::1" || h === "[::1]";
      }
      return false;
    } catch {
      return false;
    }
  }

  function setEmptyMessage(container, className, text) {
    if (!container) return;
    container.textContent = "";
    const box = document.createElement("div");
    box.className = className;
    box.textContent = text;
    container.appendChild(box);
  }

  function applyLanguage(lang, persistToServer = false) {
    const next = lang === "en" ? "en" : "zh";
    state.lang = next;
    try {
      localStorage.setItem("questcast_lang", next);
    } catch {}
    document.documentElement.lang = next === "en" ? "en" : "zh-CN";
    document.title = t("doc.title");

    document.querySelectorAll("[data-i18n]").forEach((el) => {
      const key = el.getAttribute("data-i18n");
      if (key) el.textContent = t(key);
    });
    document.querySelectorAll("[data-i18n-placeholder]").forEach((el) => {
      const key = el.getAttribute("data-i18n-placeholder");
      if (key) el.setAttribute("placeholder", t(key));
    });

    if (elBtnLangZh) elBtnLangZh.classList.toggle("active", next === "zh");
    if (elBtnLangEn) elBtnLangEn.classList.toggle("active", next === "en");

    updateAudioButtonUI();
    updateAuthUI(state.authenticated);
    updateCapabilitiesUI();
    if (state.localInfo) {
      updateLocalControlBadges(Boolean(state.localInfo.isLocal), Boolean(state.localInfo.controlEnabled));
      if (!state.targetLabel) {
        elHandoffTargetName.textContent = state.localInfo.deviceName || t("common.localService");
      }
    }
    if (state.castingStream) {
      elBtnCastDesktopText.textContent = t("cast.stopCast");
    } else {
      elBtnCastDesktopText.textContent = t("cast.castDesktop");
    }
    renderPeers(state.peers);
    renderTrustedDevices(state.trustedDevices);
    renderAdminSessions(state.localAdminSessions);
    renderPendingPairings(state.pendingPairings);
    renderReceivedFiles(state.receivedFiles);
    if (Array.isArray(state.remoteApps)) {
      renderApps(state.remoteApps);
    }
    renderAboutInfo();
    renderUpdateResult();
    updateLocalPinLabel();
    updateStagePlaceholderMode();
    refreshStatusIndicators();

    if (persistToServer && state.localInfo && state.localInfo.isLocal) {
      fetch("/api/admin/settings", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ language: next }),
      }).catch(() => {});
    }
  }

  // Peers & Manual Connect
  const elPeersList = $("peersList");
  const elManualHost = $("manualHost");
  const elSettingsManualHost = $("settingsManualHost");

  // Handoff & File Transfer
  const elHandoffTargetName = $("handoffTargetName");
  const elAuthStateTag = $("authStateTag");
  const elHandoffPairBanner = $("handoffPairBanner");
  const elBtnHandoffAddDevice = $("btnHandoffAddDevice");
  const elAppsGrid = $("appsGrid");
  const elClipboardInput = $("clipboardInput");
  const elBtnModeMirror = $("btnModeMirror");
  const elBtnModeVirtual = $("btnModeVirtual");
  const elFileDropZone = $("fileDropZone");
  const elFileUploadInput = $("fileUploadInput");
  const elBtnChooseFile = $("btnChooseFile");
  const elBtnRefreshFiles = $("btnRefreshFiles");
  const elUploadProgressBox = $("uploadProgressBox");
  const elUploadFileName = $("uploadFileName");
  const elUploadProgressMeta = $("uploadProgressMeta");
  const elUploadProgressBar = $("uploadProgressBar");
  const elIncomingTransferBox = $("incomingTransferBox");
  const elIncomingTransferName = $("incomingTransferName");
  const elIncomingTransferMeta = $("incomingTransferMeta");
  const elIncomingTransferBar = $("incomingTransferBar");
  const elFilesList = $("filesList");
  const elFilesCountBadge = $("filesCountBadge");

  // =========================================================================
  // Offline Pure-JS ISO/IEC 18004 QR Code SVG Generator (Versions 1-5, EC-L)
  // =========================================================================
  const QR_VERSIONS_L = [
    null,
    { size: 21, dataBytes: 19, ecBytes: 7, align: [] },
    { size: 25, dataBytes: 34, ecBytes: 10, align: [6, 18] },
    { size: 29, dataBytes: 55, ecBytes: 15, align: [6, 22] },
    { size: 33, dataBytes: 80, ecBytes: 20, align: [6, 26] },
    { size: 37, dataBytes: 108, ecBytes: 26, align: [6, 30] },
  ];

  const GF_EXP = new Uint8Array(512);
  const GF_LOG = new Uint8Array(256);
  (() => {
    let x = 1;
    for (let i = 0; i < 255; i++) {
      GF_EXP[i] = x;
      GF_LOG[x] = i;
      x <<= 1;
      if (x & 0x100) x ^= 0x11d;
    }
    for (let i = 255; i < 512; i++) GF_EXP[i] = GF_EXP[i - 255];
  })();

  function gfMul(a, b) {
    return a === 0 || b === 0 ? 0 : GF_EXP[GF_LOG[a] + GF_LOG[b]];
  }

  function rsEncode(data, ecCount) {
    let gen = [1];
    for (let i = 0; i < ecCount; i++) {
      const next = new Array(gen.length + 1).fill(0);
      const factor = GF_EXP[i];
      for (let j = 0; j < gen.length; j++) {
        next[j] ^= gen[j];
        next[j + 1] ^= gfMul(gen[j], factor);
      }
      gen = next;
    }
    const rem = new Uint8Array(ecCount);
    for (let i = 0; i < data.length; i++) {
      const lead = data[i] ^ rem[0];
      for (let j = 0; j < ecCount - 1; j++) {
        rem[j] = rem[j + 1] ^ gfMul(gen[j + 1], lead);
      }
      rem[ecCount - 1] = gfMul(gen[ecCount], lead);
    }
    return rem;
  }

  function encodeQrMatrix(text) {
    const bytes = Array.from(new TextEncoder().encode(text));
    let ver = 1;
    while (ver <= 5 && bytes.length + 2 > QR_VERSIONS_L[ver].dataBytes) {
      ver++;
    }
    if (ver > 5) ver = 5;
    const spec = QR_VERSIONS_L[ver];
    const maxPayload = spec.dataBytes - 2;
    const payload = bytes.slice(0, maxPayload);

    // Bit buffer: Mode 0100 (4b) + CharCount (8b) + Data + Terminator + Padding
    const bits = [];
    const pushBits = (val, len) => {
      for (let i = len - 1; i >= 0; i--) bits.push((val >> i) & 1);
    };
    pushBits(0b0100, 4);
    pushBits(payload.length, 8);
    for (const b of payload) pushBits(b, 8);

    const totalDataBits = spec.dataBytes * 8;
    const termLen = Math.min(4, totalDataBits - bits.length);
    pushBits(0, termLen);
    while (bits.length % 8 !== 0) bits.push(0);

    const dataCw = new Uint8Array(spec.dataBytes);
    for (let i = 0; i < bits.length / 8; i++) {
      let v = 0;
      for (let b = 0; b < 8; b++) v = (v << 1) | bits[i * 8 + b];
      dataCw[i] = v;
    }
    let padIdx = bits.length / 8;
    let padToggle = 0;
    while (padIdx < spec.dataBytes) {
      dataCw[padIdx++] = padToggle ? 0x11 : 0xec;
      padToggle ^= 1;
    }

    const ecCw = rsEncode(dataCw, spec.ecBytes);
    const codewords = new Uint8Array(dataCw.length + ecCw.length);
    codewords.set(dataCw, 0);
    codewords.set(ecCw, dataCw.length);

    const size = spec.size;
    const grid = Array.from({ length: size }, () => new Int8Array(size).fill(-1));
    const isFunc = Array.from({ length: size }, () => new Uint8Array(size));

    const setFunc = (r, c, dark) => {
      if (r < 0 || c < 0 || r >= size || c >= size) return;
      grid[r][c] = dark ? 1 : 0;
      isFunc[r][c] = 1;
    };

    // Finder patterns + separators
    const drawFinder = (top, left) => {
      for (let r = -1; r <= 7; r++) {
        for (let c = -1; c <= 7; c++) {
          const rr = top + r;
          const cc = left + c;
          if (rr < 0 || cc < 0 || rr >= size || cc >= size) continue;
          const inOuter = r >= 0 && r <= 6 && c >= 0 && c <= 6;
          const dark =
            inOuter &&
            (r === 0 || r === 6 || c === 0 || c === 6 || (r >= 2 && r <= 4 && c >= 2 && c <= 4));
          setFunc(rr, cc, dark);
        }
      }
    };
    drawFinder(0, 0);
    drawFinder(0, size - 7);
    drawFinder(size - 7, 0);

    // Alignment pattern (V2..V5 have single alignment at [max, max])
    if (spec.align.length >= 2) {
      const center = spec.align[1];
      for (let dr = -2; dr <= 2; dr++) {
        for (let dc = -2; dc <= 2; dc++) {
          const dark = Math.max(Math.abs(dr), Math.abs(dc)) !== 1;
          setFunc(center + dr, center + dc, dark);
        }
      }
    }

    // Timing patterns
    for (let i = 8; i < size - 8; i++) {
      if (!isFunc[6][i]) setFunc(6, i, i % 2 === 0);
      if (!isFunc[i][6]) setFunc(i, 6, i % 2 === 0);
    }

    // Reserve format info strips & dark module
    for (let i = 0; i <= 8; i++) {
      if (!isFunc[8][i]) setFunc(8, i, false);
      if (!isFunc[i][8]) setFunc(i, 8, false);
    }
    for (let i = size - 8; i < size; i++) {
      if (!isFunc[8][i]) setFunc(8, i, false);
      if (!isFunc[i][8]) setFunc(i, 8, false);
    }
    setFunc(size - 8, 8, true);

    // Zig-zag bit placement
    let bitIdx = 0;
    const totalBits = codewords.length * 8;
    let upward = true;
    for (let right = size - 1; right >= 1; right -= 2) {
      if (right === 6) right = 5;
      for (let vert = 0; vert < size; vert++) {
        const r = upward ? size - 1 - vert : vert;
        for (let dx = 0; dx < 2; dx++) {
          const c = right - dx;
          if (isFunc[r][c]) continue;
          let bit = 0;
          if (bitIdx < totalBits) {
            bit = (codewords[bitIdx >> 3] >> (7 - (bitIdx & 7))) & 1;
            bitIdx++;
          }
          grid[r][c] = bit;
        }
      }
      upward = !upward;
    }

    const maskFn = (m, r, c) => {
      switch (m) {
        case 0: return (r + c) % 2 === 0;
        case 1: return r % 2 === 0;
        case 2: return c % 3 === 0;
        case 3: return (r + c) % 3 === 0;
        case 4: return (Math.floor(r / 2) + Math.floor(c / 3)) % 2 === 0;
        case 5: return ((r * c) % 2) + ((r * c) % 3) === 0;
        case 6: return (((r * c) % 2) + ((r * c) % 3)) % 2 === 0;
        default: return (((r + c) % 2) + ((r * c) % 3)) % 2 === 0;
      }
    };

    const applyFormat = (mat, mask) => {
      const d = (1 << 3) | mask; // EC Level L = 01
      let rem = d << 10;
      for (let i = 14; i >= 10; i--) {
        if ((rem >> i) & 1) rem ^= 0x537 << (i - 10);
      }
      const fmt = ((d << 10) | rem) ^ 0x5412;
      const strip1 = [
        [8, 0], [8, 1], [8, 2], [8, 3], [8, 4], [8, 5], [8, 7], [8, 8],
        [7, 8], [5, 8], [4, 8], [3, 8], [2, 8], [1, 8], [0, 8],
      ];
      const strip2 = [
        [size - 1, 8], [size - 2, 8], [size - 3, 8], [size - 4, 8], [size - 5, 8], [size - 6, 8], [size - 7, 8],
        [8, size - 8], [8, size - 7], [8, size - 6], [8, size - 5], [8, size - 4], [8, size - 3], [8, size - 2], [8, size - 1],
      ];
      for (let i = 0; i < 15; i++) {
        const bit = (fmt >> (14 - i)) & 1;
        mat[strip1[i][0]][strip1[i][1]] = bit;
        mat[strip2[i][0]][strip2[i][1]] = bit;
      }
    };

    const scoreMatrix = (mat) => {
      let penalty = 0;
      for (let r = 0; r < size; r++) {
        let run = 1;
        for (let c = 1; c < size; c++) {
          if (mat[r][c] === mat[r][c - 1]) {
            run++;
            if (run === 5) penalty += 3;
            else if (run > 5) penalty += 1;
          } else run = 1;
        }
      }
      for (let c = 0; c < size; c++) {
        let run = 1;
        for (let r = 1; r < size; r++) {
          if (mat[r][c] === mat[r - 1][c]) {
            run++;
            if (run === 5) penalty += 3;
            else if (run > 5) penalty += 1;
          } else run = 1;
        }
      }
      for (let r = 0; r < size - 1; r++) {
        for (let c = 0; c < size - 1; c++) {
          const v = mat[r][c];
          if (v === mat[r][c + 1] && v === mat[r + 1][c] && v === mat[r + 1][c + 1]) {
            penalty += 3;
          }
        }
      }
      return penalty;
    };

    let bestMat = null;
    let bestScore = Infinity;
    for (let m = 0; m < 8; m++) {
      const mat = grid.map((row) => Int8Array.from(row));
      for (let r = 0; r < size; r++) {
        for (let c = 0; c < size; c++) {
          if (!isFunc[r][c] && maskFn(m, r, c)) {
            mat[r][c] ^= 1;
          }
        }
      }
      applyFormat(mat, m);
      const s = scoreMatrix(mat);
      if (s < bestScore) {
        bestScore = s;
        bestMat = mat;
      }
    }
    return bestMat;
  }

  function renderQrCodeSvg(container, urlText, cacheKey = "lastQrUrl") {
    if (!container || !urlText || state[cacheKey] === urlText) return;
    state[cacheKey] = urlText;
    const mat = encodeQrMatrix(urlText);
    const size = mat.length;
    const quiet = 3;
    const total = size + quiet * 2;
    let pathD = "";
    for (let r = 0; r < size; r++) {
      for (let c = 0; c < size; c++) {
        if (mat[r][c] === 1) {
          pathD += `M${c + quiet},${r + quiet}h1v1h-1z`;
        }
      }
    }
    container.innerHTML =
      `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${total} ${total}" shape-rendering="crispEdges" role="img" aria-label="局域网连接二维码">` +
      `<rect width="${total}" height="${total}" fill="#FFFFFF"/>` +
      `<path d="${pathD}" fill="#172036"/>` +
      `</svg>`;
  }

  // ---- Toast + Chinese Error Translation & 10s Code Deduplication ----
  function toast(message, isError = false) {
    const box = document.createElement("div");
    box.className = "toast" + (isError ? " error" : "");
    box.textContent = message;
    $("toastContainer").appendChild(box);
    setTimeout(() => box.remove(), 3600);
  }

  function translateError(code, rawMessage) {
    const c = (code || "").toUpperCase();
    const raw = (rawMessage || "").trim();
    const lower = raw.toLowerCase();

    if (c === "CONTROL_UNAVAILABLE" || lower.includes("accessibility") || lower.includes("无障碍")) {
      return t("cast.controlUnavailable");
    }
    if (c === "CONTROL_DISABLED" || lower.includes("control is disabled") || lower.includes("control disabled")) {
      return msg("目标设备尚未开启远程反控开关", "Remote control is disabled on the target device");
    }
    if (c === "FORBIDDEN" || lower.includes("remote_control permission") || lower.includes("lacks remote_control")) {
      return msg("当前连接未授予远程控制权限，请重新配对并允许反控", "Session lacks remote control permission");
    }
    if (c === "DEVICE_UNTRUSTED" || lower.includes("untrusted") || lower.includes("取消信任")) {
      return msg("该设备已取消信任，请重新配对", "This device has been untrusted; please pair again");
    }
    if (c === "UNAUTHORIZED" || lower.includes("invalid or expired") || lower.includes("session token") || lower.includes("session revoked")) {
      return msg("会话已失效，正在重新验证连接", "Session expired or invalid; please reconnect");
    }
    if (c === "PUBLISHER_OCCUPIED" || lower.includes("publisher slot")) {
      return msg("已有其他设备正在投屏，请先停止对方投屏", "Another device is currently casting");
    }
    if (c === "FEATURE_LOCKED") {
      return msg("该功能当前未启用", "This feature is currently locked");
    }
    if (c === "TEXT_TOO_LONG") {
      return msg("发送文本过长（单次最多 4096 字节）", "Text is too long (max 4096 bytes)");
    }
    if (c === "CONTROL_OVERLOADED") {
      return msg("操作过于频繁，请稍后再试", "Control input queue is busy; try again");
    }
    if (c === "HANDOFF_FAILED") {
      return msg("应用或链接流转失败，请检查目标设备状态", "Handoff failed; check target device");
    }
    if (lower.includes("incorrect pin")) {
      return msg("配对码错误，请核对后重试", "Incorrect 6-digit PIN");
    }
    if (lower.includes("pin expired")) {
      return msg("配对码已过期，请在目标设备上刷新配对码", "PIN expired; please refresh on target device");
    }
    if (lower.includes("denied by local user")) {
      return msg("目标设备已拒绝本次配对请求", "Pairing request was denied on target device");
    }
    if (lower.includes("timed out")) {
      return msg("等待目标设备确认超时，请重试", "Pairing approval timed out; please retry");
    }
    if (lower.includes("file exceeds maximum") || lower.includes("too large")) {
      return msg("文件超过单文件大小上限", "File exceeds maximum allowed size");
    }
    if (lower.includes("quota exceeded")) {
      return msg("接收目录存储空间配额已满，请先清理旧文件", "Storage quota exceeded; delete old files first");
    }
    if (lower.includes("invalid or unsafe file name")) {
      return msg("文件名包含非法字符，已拒绝保存", "Invalid or unsafe filename rejected");
    }
    if (raw) {
      return state.lang === "en" ? raw : (/[a-zA-Z]/.test(raw) && !/[\u4e00-\u9fa5]/.test(raw) ? msg(`操作未完成（${c || "错误"}）`, raw) : raw);
    }
    return msg("操作失败，请稍后重试", "Operation failed; please try again");
  }

  function toastErrorThrottled(code, rawMessage, windowMs = 10000) {
    const key = (code || rawMessage || "GENERIC_ERR").toUpperCase();
    const now = Date.now();
    const prev = state.errorThrottleMap.get(key) || 0;
    if (now - prev < windowMs) return;
    state.errorThrottleMap.set(key, now);
    toast(translateError(code, rawMessage), true);
  }

  // ---- Friendly Helpers ----
  function getLocalAccessUrl() {
    if (state.localInfo && state.localInfo.lanIp && state.localInfo.httpPort) {
      return `http://${state.localInfo.lanIp}:${state.localInfo.httpPort}`;
    }
    return window.location.origin;
  }

  async function copyTextToClipboard(text, successMsg) {
    try {
      await navigator.clipboard.writeText(text);
      toast(successMsg);
    } catch {
      const ta = document.createElement("textarea");
      ta.value = text;
      ta.style.position = "fixed";
      ta.style.opacity = "0";
      document.body.appendChild(ta);
      ta.select();
      try {
        document.execCommand("copy");
        toast(successMsg);
      } catch {
        toast(msg("访问地址：", "LAN URL: ") + text);
      } finally {
        ta.remove();
      }
    }
  }

  function copyLocalAccessUrl() {
    const url = getLocalAccessUrl();
    copyTextToClipboard(url, msg("已复制局域网地址：", "Copied LAN URL: ") + url);
  }

  function formatFriendlyQuality(w, h, fps, codecName) {
    const maxDim = Math.max(w || 0, h || 0);
    let quality = msg("标清", "SD");
    if (maxDim >= 1800 && fps >= 45) quality = msg("超清 (1080p 60帧)", "Ultra HD (1080p 60fps)");
    else if (maxDim >= 1500) quality = msg("高清 (1080p)", "HD (1080p)");
    else if (maxDim >= 960) quality = msg("流畅 (720p)", "Smooth (720p)");
    else if (w > 0 && h > 0) quality = `${msg("标清", "SD")} (${w}×${h})`;

    let mode = msg("兼容模式", "Compat");
    if (codecName === "H264") mode = msg("极速画质", "HW H.264");
    else if (codecName === "CAST-JPEG") mode = msg("本机投屏", "Desktop Cast");
    return { quality, mode };
  }

  // ---- Navigation Tabs ----
  function switchTab(tab) {
    state.activeTab = tab;
    closeMoreMenu();

    allNavItems.forEach((btn) => {
      const active = btn.getAttribute("data-tab") === tab;
      btn.classList.toggle("active", active);
      btn.setAttribute("aria-selected", active ? "true" : "false");
    });

    elViewHome.classList.toggle("active", tab === "home");
    elViewCast.classList.toggle("active", tab === "cast");
    elViewHandoff.classList.toggle("active", tab === "handoff");
    elViewControl.classList.toggle("active", tab === "control");
    elViewSettings.classList.toggle("active", tab === "settings");

    if (tab === "handoff") {
      elHandoffTargetName.textContent = state.targetLabel || (state.localInfo && state.localInfo.deviceName) || t("common.localService");
      loadReceivedFiles(true);
    } else if (tab === "control") {
      fetchPeers();
      fetchLocalInfo();
    } else if (tab === "settings") {
      fetchLocalInfo();
      fetchAdminSessions(true);
      fetchTrustedDevices(true);
      fetchAdminSettings();
      fetchAdminSystemInfo();
      fetchAboutInfo();
    }
  }

  allNavItems.forEach((btn) => {
    btn.addEventListener("click", () => switchTab(btn.getAttribute("data-tab")));
  });

  const bindHomeClick = (el) => {
    if (!el) return;
    el.addEventListener("click", () => switchTab("home"));
    el.addEventListener("keydown", (ev) => {
      if (ev.key === "Enter" || ev.key === " ") {
        ev.preventDefault();
        switchTab("home");
      }
    });
  };
  bindHomeClick($("btnBrandHome"));
  bindHomeClick($("btnMobileBrandHome"));

  document.querySelectorAll("[data-jump-tab]").forEach((el) => {
    const go = () => switchTab(el.getAttribute("data-jump-tab"));
    el.addEventListener("click", go);
    el.addEventListener("keydown", (ev) => {
      if (ev.key === "Enter" || ev.key === " ") {
        ev.preventDefault();
        go();
      }
    });
  });

  // ---- In-page 「远程反控」 Toggle (on Cast view) & Target Control Readiness Sync ----
  function controlUnavailableMessage() {
    const si = state.activeStreamInfo;
    const srcName = String((si && si.sourceDeviceName) || state.connectedPeerName || "").toLowerCase();
    const isQuest = srcName.includes("quest") || (state.peers || []).some(
      (p) => String(p.deviceType || "").toUpperCase() === "QUEST" &&
        (String(p.deviceName || "").toLowerCase() === srcName || p.streaming)
    );
    return isQuest ? t("cast.controlUnavailableQuest") : t("cast.controlUnavailable");
  }

  function syncRemoteControlAvailability() {
    let available = true;
    const si = state.activeStreamInfo;
    if (si && (si.controlEnabled === false || si.accessibilityActive === false)) {
      available = false;
    } else if (state.targetHttpBase !== window.location.origin && state.remoteTargetControlCapable === false) {
      available = false;
    }
    state.targetControlReady = available;

    if (elRemoteControlPill) {
      elRemoteControlPill.classList.toggle("is-unavailable", !available);
    }
    if (elRemoteControlUnavailableBar) {
      // Only show the control-unavailable banner while actively viewing live video,
      // so users waiting for a peer to start casting never mistake it for a video blocker.
      const showBar = !available && state.connMode === "streaming";
      elRemoteControlUnavailableBar.classList.toggle("hidden", !showBar);
    }
    if (elRemoteControlUnavailableText) {
      elRemoteControlUnavailableText.textContent = controlUnavailableMessage();
    }
    if (!available) {
      state.remoteControlOn = false;
      elToggleRemoteControl.checked = false;
      elToggleRemoteControl.disabled = true;
      elCastControlFooter.classList.add("hidden");
      elCanvas.classList.remove("control-armed");
      updateStagePairHintVisibility();
    } else {
      elToggleRemoteControl.disabled = false;
    }
  }

  function setRemoteControlMode(enabled, notify = false) {
    if (enabled && !state.targetControlReady) {
      state.remoteControlOn = false;
      elToggleRemoteControl.checked = false;
      elCastControlFooter.classList.add("hidden");
      elCanvas.classList.remove("control-armed");
      toastErrorThrottled("CONTROL_UNAVAILABLE", t("cast.controlUnavailable"));
      return;
    }
    state.remoteControlOn = Boolean(enabled);
    elToggleRemoteControl.checked = state.remoteControlOn;
    elCastControlFooter.classList.toggle("hidden", !state.remoteControlOn);
    elCanvas.classList.toggle("control-armed", state.remoteControlOn);
    updateStagePairHintVisibility();
    if (notify) {
      toast(
        state.remoteControlOn
          ? msg("已开启远程反控，可直接在画面上操作设备", "Remote control enabled; interact directly on the screen")
          : msg("已关闭远程反控，恢复纯净观看模式", "Remote control disabled; view-only mode restored")
      );
    }
  }

  elToggleRemoteControl.addEventListener("change", () => {
    setRemoteControlMode(elToggleRemoteControl.checked, true);
  });

  if (elRemoteControlPill) {
    elRemoteControlPill.addEventListener("click", (ev) => {
      if (!state.targetControlReady) {
        ev.preventDefault();
        toastErrorThrottled("CONTROL_UNAVAILABLE", t("cast.controlUnavailable"));
      }
    });
  }

  // ---- 「更多 ▾」 Dropdown Menu ----
  function closeMoreMenu() {
    elStageMoreMenu.classList.add("hidden");
    elBtnStageMore.setAttribute("aria-expanded", "false");
  }

  function toggleMoreMenu() {
    const willOpen = elStageMoreMenu.classList.contains("hidden");
    elStageMoreMenu.classList.toggle("hidden", !willOpen);
    elBtnStageMore.setAttribute("aria-expanded", willOpen ? "true" : "false");
  }

  elBtnStageMore.addEventListener("click", (ev) => {
    ev.stopPropagation();
    toggleMoreMenu();
  });

  document.addEventListener("click", (ev) => {
    if (!elStageMoreMenu.classList.contains("hidden") && !ev.target.closest(".more-menu-wrap")) {
      closeMoreMenu();
    }
  });

  // ---- Single Unified「添加设备」Modal (Nearby Primary + Collapsible Fallback) ----
  function updateLocalPinLabel() {
    if (!elModalLocalPinLabel) return;
    const hostName = (state.localInfo && state.localInfo.deviceName) || msg("本机电脑", "this PC");
    elModalLocalPinLabel.textContent = msg(
      `这是本机（${hostName}）的配对码，请在对方设备的备用配对中输入`,
      `This PC's (${hostName}) fallback PIN — enter it on the other device`
    );
  }

  function setModalInitiateStatus(active, text = "") {
    if (!elModalInitiateStatus || !elModalInitiateStatusText) return;
    if (active) {
      elModalInitiateStatusText.textContent = text || msg("正在等待对方点击「允许并记住」...", "Waiting for the other device to tap Allow & Remember...");
      elModalInitiateStatus.classList.remove("hidden");
    } else {
      elModalInitiateStatus.classList.add("hidden");
    }
  }

  function openDeviceModal(expandFallback = false) {
    elDeviceModal.classList.remove("hidden");
    updateLocalPinLabel();
    fetchPeers();
    if (state.localInfo && state.localInfo.isLocal) {
      fetchLocalAdminPin();
      fetchTrustedDevices(true);
    }
    if (elFallbackPairDetails) {
      elFallbackPairDetails.open = expandFallback === true;
    }
    if (expandFallback === true) {
      setTimeout(() => $("manualHost")?.focus(), 40);
    }
  }

  function closeDeviceModal() {
    elDeviceModal.classList.add("hidden");
  }

  elDeviceStatusPill.addEventListener("click", () => openDeviceModal(false));
  elMobileStatusPill.addEventListener("click", () => openDeviceModal(false));
  elBtnHomeOnlineDevices.addEventListener("click", () => openDeviceModal(false));
  if (elBtnHomeAddDevice) elBtnHomeAddDevice.addEventListener("click", () => openDeviceModal(false));
  if (elBtnStageAddDevice) elBtnStageAddDevice.addEventListener("click", () => openDeviceModal(false));
  if (elBtnHandoffAddDevice) elBtnHandoffAddDevice.addEventListener("click", () => openDeviceModal(false));
  if (elBtnSettingsAddDevice) elBtnSettingsAddDevice.addEventListener("click", () => openDeviceModal(false));
  $("btnCloseDeviceModal").addEventListener("click", closeDeviceModal);
  $("btnOpenDevicesFromStage").addEventListener("click", () => openDeviceModal(false));
  $("btnOpenDevicesFromHandoff").addEventListener("click", () => openDeviceModal(false));
  $("btnPlaceholderOpenModal").addEventListener("click", () => openDeviceModal(false));
  if (elBtnWaitingSwitchDevice) elBtnWaitingSwitchDevice.addEventListener("click", () => openDeviceModal(false));
  if (elBtnWaitingRefresh) {
    elBtnWaitingRefresh.addEventListener("click", () => {
      if (state.ws && state.ws.readyState === WebSocket.OPEN) {
        sendEnvelope("REQUEST_KEYFRAME", {});
        toast(msg("已请求刷新对方画面，如对方尚未开始投屏请在对方设备点击「开始投屏本机画面」", "Requested frame refresh; start casting on the target device if idle"));
      }
    });
  }
  $("btnSettingsOpenDevices").addEventListener("click", () => openDeviceModal(false));
  $("btnControlOpenModal").addEventListener("click", () => openDeviceModal(true));
  elPairStatusBadge.addEventListener("click", () => openDeviceModal(false));
  if (elBtnModalCopyUrl) elBtnModalCopyUrl.addEventListener("click", copyLocalAccessUrl);

  elDeviceModal.addEventListener("click", (ev) => {
    if (ev.target === elDeviceModal) closeDeviceModal();
  });

  if (elBtnIncomingApproveRemember) {
    elBtnIncomingApproveRemember.addEventListener("click", () => {
      if (state.activeIncomingPairId) decidePairing(state.activeIncomingPairId, true, true);
    });
  }
  if (elBtnIncomingApproveViewOnly) {
    elBtnIncomingApproveViewOnly.addEventListener("click", () => {
      if (state.activeIncomingPairId) decidePairing(state.activeIncomingPairId, true, false);
    });
  }
  if (elBtnIncomingDeny) {
    elBtnIncomingDeny.addEventListener("click", () => {
      if (state.activeIncomingPairId) decidePairing(state.activeIncomingPairId, false, false);
    });
  }

  document.addEventListener("keydown", (ev) => {
    if (ev.key === "Escape") {
      if (!elDeviceModal.classList.contains("hidden")) closeDeviceModal();
      if (elOnboardingModal && !elOnboardingModal.classList.contains("hidden")) closeOnboardingModal(false);
      if (!elStageMoreMenu.classList.contains("hidden")) closeMoreMenu();
    }
  });

  // ---- Home Live Status Bar + Sidebar/Mobile Status Sync ----
  function refreshStatusIndicators() {
    const wsOpen = state.ws && state.ws.readyState === WebSocket.OPEN;
    const peerCount = state.peers.length;
    const isLocal = Boolean(state.localInfo && state.localInfo.isLocal);

    // 1. Home unified trusted & online device count (single source of truth: /api/admin/devices)
    if (isLocal) {
      elHomeOnlineCount.textContent = msg(
        `已信任 ${state.trustedCount} 台 · 在线 ${state.onlineTrustedCount} 台`,
        `${state.trustedCount} Trusted · ${state.onlineTrustedCount} Online`
      );
      elHomeOnlineDot.className = "mini-dot " + (state.onlineTrustedCount > 0 || peerCount > 0 ? "dot-online" : "dot-idle");
    } else {
      elHomeOnlineCount.textContent = state.lang === "en" ? `${peerCount} Online` : `在线 ${peerCount} 台设备`;
      elHomeOnlineDot.className = "mini-dot " + (peerCount > 0 ? "dot-online" : "dot-idle");
    }

    // 2. Home current session & Quick Cast CTA
    if (state.castingStream) {
      elHomeSessionText.textContent = state.lang === "en" ? "Casting..." : "正在投屏中";
      elHomeSessionDot.className = "mini-dot dot-streaming";
      elBtnHomeQuickCastText.textContent = t("home.stopCast");
      elBtnHomeQuickCast.classList.remove("btn-primary");
      elBtnHomeQuickCast.classList.add("btn-danger");
    } else if (wsOpen) {
      const label = state.targetLabel || (state.lang === "en" ? "LAN Device" : "局域网设备");
      elHomeSessionText.textContent =
        state.connMode === "streaming"
          ? (state.lang === "en" ? `Viewing · ${label}` : `正在观看 · ${label}`)
          : (state.lang === "en" ? `Connected · ${label}` : `已连接 · ${label}`);
      elHomeSessionDot.className = "mini-dot " + (state.connMode === "streaming" ? "dot-streaming" : "dot-online");
      elBtnHomeQuickCastText.textContent = t("home.quickCast");
      elBtnHomeQuickCast.classList.remove("btn-danger");
      elBtnHomeQuickCast.classList.add("btn-primary");
    } else {
      elHomeSessionText.textContent = state.lang === "en" ? "Standby" : "待机中";
      elHomeSessionDot.className = "mini-dot dot-idle";
      elBtnHomeQuickCastText.textContent = t("home.quickCast");
      elBtnHomeQuickCast.classList.remove("btn-danger");
      elBtnHomeQuickCast.classList.add("btn-primary");
    }

    // 3. Sidebar & Mobile status pills
    const pills = [elDeviceStatusPill, elMobileStatusPill];
    const texts = [elSidebarStatusText, elMobileStatusText];
    const setPill = (cls, text, showLiveDot) => {
      pills.forEach((p) => {
        p.classList.remove("status-idle", "status-online", "status-streaming", "status-error");
        p.classList.add(cls);
      });
      texts.forEach((t) => {
        t.textContent = text;
      });
      elNavLiveBadge.classList.toggle("hidden", !showLiveDot);
      elMobileLiveBadge.classList.toggle("hidden", !showLiveDot);
    };

    if (state.castingStream) {
      setPill("status-streaming", state.lang === "en" ? "Casting · Desktop" : "投屏中 · 本机屏幕", true);
    } else if (wsOpen) {
      const live = state.connMode === "streaming";
      setPill(
        live ? "status-streaming" : "status-online",
        state.targetLabel ? `${state.lang === "en" ? "Connected" : "已连接"} · ${state.targetLabel}` : (state.lang === "en" ? "Connected" : "设备已连接"),
        live
      );
    } else if (state.connMode === "error") {
      setPill("status-error", state.lang === "en" ? "Connection lost" : "连接中断，请重试", false);
    } else if (peerCount > 0) {
      setPill("status-online", state.lang === "en" ? `${peerCount} nearby` : `附近 ${peerCount} 台设备`, false);
    } else {
      setPill("status-idle", t("status.waiting"), false);
    }
  }

  function updateStagePlaceholderMode() {
    if (!elStageEmptyQrCard || !elStageWaitingPeerCard) return;
    const wsOpen = Boolean(state.ws && state.ws.readyState === WebSocket.OPEN);
    const isRemotePeer = Boolean(state.targetHttpBase && state.targetHttpBase !== window.location.origin);
    const showWaitingPeer = wsOpen && isRemotePeer && !state.castingStream && state.connMode !== "streaming";

    elStageEmptyQrCard.classList.toggle("hidden", showWaitingPeer);
    elStageWaitingPeerCard.classList.toggle("hidden", !showWaitingPeer);

    if (showWaitingPeer) {
      const peerName = state.targetLabel || msg("对方设备", "target device");
      if (elWaitingPeerTitle) {
        elWaitingPeerTitle.textContent = state.lang === "en"
          ? `Connected to "${peerName}" — Waiting for Screen Cast`
          : `已连接「${peerName}」，等待对方开始投屏`;
      }
      if (elWaitingPeerStep1) {
        elWaitingPeerStep1.textContent = state.lang === "en"
          ? `Open QuestLinkCast on "${peerName}" and go to the Cast tab`
          : `请在「${peerName}」打开「星链投屏」App，进入「投屏」页`;
      }
    }
  }

  function setConnStatus(mode, text) {
    state.connMode = mode;
    elConnPill.className = "status-chip chip-" + mode;
    elConnText.textContent = text;
    updateStagePlaceholderMode();
    syncRemoteControlAvailability();
    refreshStatusIndicators();
  }

  function storageKeyForTarget(httpBase) {
    return "questcast_token_" + httpBase;
  }

  function credKeyForTarget(httpBase) {
    return "questcast_cred_" + httpBase;
  }

  function loadSavedToken(httpBase) {
    try {
      return localStorage.getItem(storageKeyForTarget(httpBase)) || "";
    } catch {
      return "";
    }
  }

  function saveToken(httpBase, tok) {
    try {
      if (tok) localStorage.setItem(storageKeyForTarget(httpBase), tok);
      else localStorage.removeItem(storageKeyForTarget(httpBase));
    } catch {
      // ignore storage errors
    }
  }

  function loadDeviceCred(httpBase) {
    try {
      const raw = localStorage.getItem(credKeyForTarget(httpBase));
      return raw ? JSON.parse(raw) : null;
    } catch {
      return null;
    }
  }

  function saveDeviceCred(httpBase, cred) {
    try {
      if (cred && cred.deviceSecret) {
        localStorage.setItem(credKeyForTarget(httpBase), JSON.stringify(cred));
      } else {
        localStorage.removeItem(credKeyForTarget(httpBase));
      }
    } catch {
      // ignore storage errors
    }
  }

  async function trySilentDeviceAuth(httpBase) {
    const cred = loadDeviceCred(httpBase);
    if (!cred || !cred.deviceId || !cred.deviceSecret) return "";
    try {
      const res = await fetch(`${httpBase}/api/pair/auth-device`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          deviceId: cred.deviceId,
          deviceSecret: cred.deviceSecret,
          clientName: (state.localInfo && state.localInfo.deviceName) ? `${state.localInfo.deviceName} (Console)` : "QuestLinkCast Console",
          clientType: "WEB",
          wantControl: Boolean(state.remoteControlOn),
        }),
      });
      const data = await res.json();
      if (res.ok && data && data.ok && data.sessionToken) {
        saveToken(httpBase, data.sessionToken);
        return data.sessionToken;
      }
      if (res.status === 401 && data && data.code === "DEVICE_UNTRUSTED") {
        saveDeviceCred(httpBase, null);
        saveToken(httpBase, "");
        toastErrorThrottled("DEVICE_UNTRUSTED", data.error);
      }
    } catch {
      // ignore network error; caller will handle
    }
    return "";
  }

  function updateStagePairHintVisibility() {
    const wsOpen = state.ws && state.ws.readyState === WebSocket.OPEN;
    const show = state.remoteControlOn && wsOpen && !state.authenticated && !state.castingStream;
    elStagePairHintBar.classList.toggle("hidden", !show);
  }

  function updateAuthUI(authed) {
    state.authenticated = authed;
    if (authed) {
      elPairStatusBadge.textContent = t("auth.paired");
      elPairStatusBadge.className = "badge badge-ok badge-clickable";
      elAuthStateTag.textContent = t("auth.controlReady");
      elAuthStateTag.className = "badge badge-ok";
      if (elModalAuthBadge) {
        elModalAuthBadge.textContent = t("auth.controlReady");
        elModalAuthBadge.className = "badge badge-ok";
      }
      if (elHandoffPairBanner) elHandoffPairBanner.classList.add("hidden");
    } else {
      elPairStatusBadge.textContent = t("auth.unpaired");
      elPairStatusBadge.className = "badge badge-muted badge-clickable";
      elAuthStateTag.textContent = t("auth.readOnly");
      elAuthStateTag.className = "badge badge-muted";
      if (elModalAuthBadge) {
        elModalAuthBadge.textContent = t("auth.unpaired");
        elModalAuthBadge.className = "badge badge-muted";
      }
      if (elHandoffPairBanner) elHandoffPairBanner.classList.remove("hidden");
    }
    updateStagePairHintVisibility();
  }

  // ---- Capabilities Display (inside Advanced accordion) ----
  function updateCapabilitiesUI() {
    const wc = hasWebCodecs();
    const dm = Boolean(navigator.mediaDevices && navigator.mediaDevices.getDisplayMedia);
    const cb = Boolean(navigator.clipboard && navigator.clipboard.writeText);

    const setCap = (id, ok, yesText, noText) => {
      const el = $(id);
      if (!el) return;
      el.textContent = ok ? yesText : noText;
      el.className = "badge " + (ok ? "badge-ok" : "badge-muted");
    };
    setCap("capWebCodecs", wc, msg("支持硬解", "HW Supported"), msg("使用兼容模式", "Compat Mode"));
    setCap("capDisplayMedia", dm, msg("已就绪", "Ready"), msg("需本机浏览器", "Local Browser Only"));
    setCap("capClipboard", cb, msg("可用", "Available"), msg("兼容模式", "Compat Mode"));
  }

  function updateLocalControlBadges(isLocal, enabled) {
    if (!isLocal) {
      elLocalControlStatusBadge.textContent = t("control.badgeLocalOnly");
      elLocalControlStatusBadge.className = "badge badge-muted";
      return;
    }
    if (enabled) {
      elLocalControlStatusBadge.textContent = t("control.badgeOn");
      elLocalControlStatusBadge.className = "badge badge-ok";
    } else {
      elLocalControlStatusBadge.textContent = t("control.badgeOff");
      elLocalControlStatusBadge.className = "badge badge-muted";
    }
  }

  // ---- Local Admin PIN, Session Issuance, Active Sessions & Pairing Approval ----
  async function fetchLocalAdminPin() {
    try {
      const res = await fetch("/api/admin/pin");
      if (!res.ok) return;
      const data = await res.json();
      if (data.ok && data.pin && elModalLocalPinValue) {
        elModalLocalPinValue.textContent = data.pin;
      }
    } catch {
      // ignore
    }
  }

  async function ensureLocalSessionToken(forceNew = false) {
    if (!state.localInfo || !state.localInfo.isLocal) return "";
    const existing = loadSavedToken(window.location.origin);
    if (existing && !forceNew) {
      if (state.targetHttpBase === window.location.origin && !state.token) {
        state.token = existing;
        updateAuthUI(true);
      }
      return existing;
    }
    try {
      const res = await fetch("/api/admin/session", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          clientId: "local-web-console",
          clientName: (state.localInfo && state.localInfo.deviceName) ? `${state.localInfo.deviceName} (Console)` : "QuestLinkCast Console",
        }),
      });
      if (!res.ok) return "";
      const data = await res.json();
      if (data.ok && data.sessionToken) {
        saveToken(window.location.origin, data.sessionToken);
        if (state.targetHttpBase === window.location.origin) {
          state.token = data.sessionToken;
          updateAuthUI(true);
        }
        return data.sessionToken;
      }
    } catch {
      // ignore
    }
    return "";
  }

  async function fetchAdminSessions(silent = true) {
    if (!state.localInfo || !state.localInfo.isLocal) return;
    try {
      const res = await fetch("/api/admin/sessions");
      if (!res.ok) return;
      const data = await res.json();
      const sessions = Array.isArray(data.sessions) ? data.sessions : [];
      state.localAdminSessions = sessions;
      renderAdminSessions(sessions);
    } catch {
      if (!silent) toast(msg("获取活跃会话列表失败", "Failed to load active sessions"), true);
    }
  }

  function renderAdminSessions(sessions) {
    if (!elSessionsList || !elSessionsCountBadge) return;
    const list = Array.isArray(sessions) ? sessions : [];
    elSessionsCountBadge.textContent = msg(`${list.length} 台`, `${list.length}`);
    if (!list.length) {
      setEmptyMessage(elSessionsList, "empty-hint", t("settings.noSessions"));
      return;
    }
    elSessionsList.textContent = "";
    for (const s of list) {
      const row = document.createElement("div");
      row.className = "session-row";

      const info = document.createElement("div");
      info.className = "session-info";

      const nameEl = document.createElement("div");
      nameEl.className = "session-name";
      const meta = deviceBadgeMeta(s.clientType);
      const titleSpan = document.createElement("span");
      titleSpan.textContent = s.clientName || s.clientId || msg("远端设备", "Remote Device");
      nameEl.appendChild(titleSpan);

      const typeBadge = document.createElement("span");
      typeBadge.className = `badge ${meta.cls}`;
      typeBadge.textContent = meta.label;
      nameEl.appendChild(typeBadge);

      const perms = Array.isArray(s.permissions) ? s.permissions : [];
      if (perms.includes("REMOTE_CONTROL")) {
        const ctrlBadge = document.createElement("span");
        ctrlBadge.className = "badge badge-ok";
        ctrlBadge.textContent = msg("含反控", "Control");
        nameEl.appendChild(ctrlBadge);
      }
      if (s.isLocal) {
        const localBadge = document.createElement("span");
        localBadge.className = "badge badge-pc";
        localBadge.textContent = msg("本机", "Local");
        nameEl.appendChild(localBadge);
      }

      const sub = document.createElement("div");
      sub.className = "session-meta";
      const ipSpan = document.createElement("span");
      ipSpan.textContent = s.clientIp ? `IP: ${s.clientIp}` : msg("局域网会话", "LAN Session");
      const idSpan = document.createElement("span");
      idSpan.textContent = `ID: ${s.tokenId || "--"}`;
      sub.append(ipSpan, idSpan);

      info.append(nameEl, sub);

      const revokeBtn = document.createElement("button");
      revokeBtn.className = "btn btn-xs btn-danger";
      revokeBtn.type = "button";
      revokeBtn.textContent = msg("断开", "Revoke");
      revokeBtn.addEventListener("click", () => revokeAdminSession(s.tokenId, false));

      row.append(info, revokeBtn);
      elSessionsList.appendChild(row);
    }
  }

  async function revokeAdminSession(tokenId, revokeAll = false) {
    try {
      const body = revokeAll ? { all: true } : { tokenId };
      const res = await fetch("/api/admin/sessions/revoke", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(body),
      });
      const data = await res.json();
      if (!res.ok || !data.ok) {
        toast(data.error || msg("断开会话失败", "Failed to revoke session"), true);
        return;
      }
      toast(revokeAll ? msg("已踢出全部活跃会话", "All active sessions revoked") : msg("已断开该设备连接", "Session revoked"));
      if (revokeAll) {
        saveToken(window.location.origin, "");
        if (state.targetHttpBase === window.location.origin) {
          state.token = "";
          updateAuthUI(false);
        }
      }
      fetchAdminSessions(true);
    } catch {
      toast(msg("断开会话请求失败", "Revoke request failed"), true);
    }
  }

  async function pollPendingPairings() {
    if (!state.localInfo || !state.localInfo.isLocal) return;
    try {
      const res = await fetch("/api/admin/pair/pending");
      if (!res.ok) return;
      const data = await res.json();
      const pending = Array.isArray(data.pending) ? data.pending : [];
      state.pendingPairings = pending;
      renderPendingPairings(pending);
    } catch {
      // ignore polling hiccups
    }
  }

  function buildPendingApprovalCard(p) {
    const card = document.createElement("div");
    card.className = "pair-approval-card";

    const head = document.createElement("div");
    head.className = "pair-approval-head";
    const title = document.createElement("div");
    title.className = "pair-approval-title";
    title.textContent = msg("新设备请求配对", "New Pairing Request");
    const meta = deviceBadgeMeta(p.clientType);
    const badge = document.createElement("span");
    badge.className = `badge ${meta.cls}`;
    badge.textContent = meta.label;
    head.append(title, badge);

    const detail = document.createElement("div");
    detail.className = "pair-approval-detail";
    const rowName = document.createElement("div");
    rowName.textContent = msg(`设备名称：${p.clientName || p.clientId || "未知设备"}`, `Device: ${p.clientName || p.clientId || "Unknown"}`);
    const rowIp = document.createElement("div");
    rowIp.textContent = msg(`来源 IP：${p.clientIp || "局域网"}`, `Source IP: ${p.clientIp || "LAN"}`);
    const rowFp = document.createElement("div");
    rowFp.append(msg("安全指纹：", "Fingerprint: "));
    const fpCode = document.createElement("span");
    fpCode.className = "pair-approval-fp";
    fpCode.textContent = p.fingerprint || "----";
    rowFp.appendChild(fpCode);
    detail.append(rowName, rowIp, rowFp);

    if (p.wantControl) {
      const wantNote = document.createElement("div");
      wantNote.textContent = msg("该设备同时请求了远程反控权限", "This device also requested remote control permission");
      detail.appendChild(wantNote);
    }

    const actions = document.createElement("div");
    actions.className = "pair-approval-actions";

    const btnAllow = document.createElement("button");
    btnAllow.className = "btn btn-primary btn-xs";
    btnAllow.type = "button";
    btnAllow.textContent = msg("允许连接", "Allow");
    btnAllow.addEventListener("click", () => decidePairing(p.requestId, true, false));

    const btnAllowCtrl = document.createElement("button");
    btnAllowCtrl.className = "btn btn-soft btn-xs";
    btnAllowCtrl.type = "button";
    btnAllowCtrl.textContent = msg("允许并授反控", "Allow + Control");
    btnAllowCtrl.addEventListener("click", () => decidePairing(p.requestId, true, true));

    const btnDeny = document.createElement("button");
    btnDeny.className = "btn btn-danger btn-xs";
    btnDeny.type = "button";
    btnDeny.textContent = msg("拒绝", "Deny");
    btnDeny.addEventListener("click", () => decidePairing(p.requestId, false, false));

    actions.append(btnAllow, btnAllowCtrl, btnDeny);
    card.append(head, detail, actions);
    return card;
  }

  function renderPendingPairings(pending) {
    const list = Array.isArray(pending) ? pending : [];
    if (elPairApprovalStack && elPairApprovalList) {
      elPairApprovalStack.classList.add("hidden");
      elPairApprovalList.textContent = "";
    }
    if (!elIncomingPairModal) return;
    if (!list.length) {
      state.activeIncomingPairId = "";
      elIncomingPairModal.classList.add("hidden");
      return;
    }
    const p = list[0];
    state.activeIncomingPairId = p.requestId;
    const name = p.clientName || p.clientId || msg("未知设备", "Unknown Device");
    const meta = deviceBadgeMeta(p.clientType);

    if (elIncomingPairTypeBadge) {
      elIncomingPairTypeBadge.className = `badge ${meta.cls}`;
      elIncomingPairTypeBadge.textContent = meta.label;
    }
    if (elIncomingPairModeBadge) {
      const isPin = String(p.mode || "").toUpperCase() === "PIN";
      elIncomingPairModeBadge.textContent = isPin ? msg("配对码验证", "PIN Pair") : msg("一键连接", "One-Tap");
    }
    if (elIncomingPairTitle) {
      elIncomingPairTitle.textContent = msg(`「${name}」请求连接，允许？`, `Allow "${name}" to connect?`);
    }
    if (elIncomingPairName) elIncomingPairName.textContent = name;
    if (elIncomingPairIp) elIncomingPairIp.textContent = p.clientIp || msg("局域网", "LAN");
    if (elIncomingPairFp) elIncomingPairFp.textContent = p.fingerprint || "----";
    if (elIncomingPairQueueHint) {
      if (list.length > 1) {
        elIncomingPairQueueHint.textContent = msg(
          `还有 ${list.length - 1} 台设备正在等待确认`,
          `${list.length - 1} more device(s) waiting for approval`
        );
        elIncomingPairQueueHint.classList.remove("hidden");
      } else {
        elIncomingPairQueueHint.classList.add("hidden");
      }
    }
    elIncomingPairModal.classList.remove("hidden");
  }

  async function decidePairing(requestId, approve, grantControl) {
    try {
      const res = await fetch("/api/admin/pair/decide", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ requestId, approve, grantControl }),
      });
      const data = await res.json();
      if (!res.ok || !data.ok) {
        toast(data.error || msg("处理配对请求失败", "Failed to process pairing request"), true);
      } else if (!approve) {
        toast(msg("已拒绝该设备的连接请求", "Connection request denied"));
      } else if (grantControl) {
        toast(msg("已允许并记住该设备，双方已永久互信", "Device approved & remembered permanently"));
      } else {
        toast(msg("已允许该设备观看（仅观看与流转）", "Device approved (view & handoff only)"));
      }
      await pollPendingPairings();
      fetchLocalAdminPin();
      fetchTrustedDevices(true);
      fetchAdminSessions(true);
      fetchPeers();
    } catch {
      toast(msg("发送确认指令失败", "Failed to send decision"), true);
    }
  }

  // ---- Local Agent Info & Discovery Polling ----
  async function fetchLocalInfo() {
    try {
      const res = await fetch("/api/info");
      if (!res.ok) return;
      const info = await res.json();
      state.localInfo = info;
      elLocalName.textContent = info.deviceName || msg("星链投屏桌面端", "QuestLinkCast Desktop");
      const addr = `${info.lanIp}:${info.httpPort}`;
      const fullUrl = `http://${addr}`;
      elLocalAddr.textContent = fullUrl;
      if (elModalLocalHubAddr) elModalLocalHubAddr.textContent = fullUrl;
      if (elModalConnectLocalAddr) elModalConnectLocalAddr.textContent = fullUrl;
      elStageLocalUrl.textContent = fullUrl;
      elAdvHttpPort.textContent = String(info.httpPort || 18765);
      renderQrCodeSvg(elStageQrBox, fullUrl, "lastQrUrl");
      renderQrCodeSvg(elModalQrBox, fullUrl, "lastModalQrUrl");
      updateLocalPinLabel();

      if (!state.targetLabel) {
        elHandoffTargetName.textContent = info.deviceName || t("common.localService");
      }

      if (info.version && elAboutBuildBadge) {
        elAboutBuildBadge.textContent = `v${info.version}`;
      }

      if (info.isLocal) {
        const enabled = Boolean(info.controlEnabled);
        elLocalAdminBox.classList.remove("hidden");
        elRemoteAccessNote.classList.add("hidden");
        elControlLocalToggleCard.classList.remove("hidden");
        elControlRemoteNote.classList.add("hidden");
        if (elModalHostPinCard) elModalHostPinCard.classList.remove("hidden");
        if (elModalHostRemoteNote) elModalHostRemoteNote.classList.add("hidden");
        if (elPrefLocalControls) elPrefLocalControls.classList.remove("hidden");
        if (elPrefRemoteNote) elPrefRemoteNote.classList.add("hidden");
        if (elTrustedDevicesAdminWrap) elTrustedDevicesAdminWrap.classList.remove("hidden");
        if (elTrustedDevicesRemoteNote) elTrustedDevicesRemoteNote.classList.add("hidden");
        if (elAdvLocalPrefsWrap) elAdvLocalPrefsWrap.classList.remove("hidden");
        if (elUpdateUrlRow) elUpdateUrlRow.classList.remove("hidden");
        elToggleLocalControl.checked = enabled;
        elToggleLocalControlQuick.checked = enabled;
        updateLocalControlBadges(true, enabled);
        fetchLocalAdminPin();
        const tok = await ensureLocalSessionToken(false);
        fetchAdminSessions(true);
        fetchTrustedDevices(true);
        if (!state.settings) {
          fetchAdminSettings();
        }
        if (!state.systemInfo) {
          fetchAdminSystemInfo();
        }
        // Root Cause #1: Auto-connect local console as VIEWER immediately on startup so incoming phone casts render automatically!
        if (tok && !state.autoConnectedLocal && !state.manualDisconnect && (!state.ws || state.ws.readyState === WebSocket.CLOSED)) {
          state.autoConnectedLocal = true;
          connectToHost(window.location.host, info.deviceName || t("common.localService"), "VIEWER", true);
        }
      } else {
        elLocalAdminBox.classList.add("hidden");
        elRemoteAccessNote.classList.remove("hidden");
        elControlLocalToggleCard.classList.add("hidden");
        elControlRemoteNote.classList.remove("hidden");
        if (elModalHostPinCard) elModalHostPinCard.classList.add("hidden");
        if (elModalHostRemoteNote) elModalHostRemoteNote.classList.remove("hidden");
        if (elPrefLocalControls) elPrefLocalControls.classList.add("hidden");
        if (elPrefRemoteNote) elPrefRemoteNote.classList.remove("hidden");
        if (elTrustedDevicesAdminWrap) elTrustedDevicesAdminWrap.classList.add("hidden");
        if (elTrustedDevicesRemoteNote) elTrustedDevicesRemoteNote.classList.remove("hidden");
        if (elAdvLocalPrefsWrap) elAdvLocalPrefsWrap.classList.add("hidden");
        if (elUpdateUrlRow) elUpdateUrlRow.classList.add("hidden");
        updateLocalControlBadges(false, false);
      }
      refreshStatusIndicators();
    } catch {
      // ignore polling hiccups
    }
  }

  function deviceBadgeMeta(type) {
    switch ((type || "").toUpperCase()) {
      case "QUEST": return { cls: "badge-quest", label: "Quest 3" };
      case "PHONE": return { cls: "badge-phone", label: msg("手机", "Phone") };
      case "TV": return { cls: "badge-tv", label: msg("电视", "TV") };
      default: return { cls: "badge-pc", label: msg("电脑", "PC") };
    }
  }

  async function fetchPeers() {
    try {
      const res = await fetch("/api/peers");
      if (!res.ok) return;
      const data = await res.json();
      const peers = Array.isArray(data.peers) ? data.peers : [];
      state.peers = peers;
      renderPeers(peers);
      refreshStatusIndicators();
    } catch {
      // ignore
    }
  }

  function findTrustedForPeer(peer) {
    const trusted = Array.isArray(state.trustedDevices) ? state.trustedDevices : [];
    if (peer.deviceId) {
      const byId = trusted.find((d) => d.deviceId === peer.deviceId);
      if (byId) return byId;
    }
    if (peer.ip) {
      const byIp = trusted.find((d) => d.lastIp === peer.ip);
      if (byIp) return byIp;
    }
    return null;
  }

  function buildCombinedNearbyPeers(peers) {
    const discovered = Array.isArray(peers) ? peers : [];
    const seenIds = new Set();
    const out = [];
    for (const p of discovered) {
      const id = p.deviceId || `${p.ip}:${p.httpPort}`;
      seenIds.add(id);
      const trusted = findTrustedForPeer(p);
      out.push({
        deviceId: p.deviceId || (trusted && trusted.deviceId) || "",
        deviceName: (trusted && (trusted.customName || trusted.displayName)) || p.deviceName || p.deviceId || p.ip,
        deviceType: p.deviceType || (trusted && trusted.deviceType) || "PHONE",
        ip: p.ip,
        httpPort: p.httpPort || (trusted && trusted.httpPort) || 18765,
        streaming: Boolean(p.streaming),
        trusted: Boolean(trusted),
        canDirectConnect: Boolean(trusted && trusted.canDirectConnect),
      });
    }
    // Also surface online trusted devices that are connected via WS even if UDP broadcast is filtered
    for (const d of (state.trustedDevices || [])) {
      if (!d.online || !d.lastIp) continue;
      if (seenIds.has(d.deviceId)) continue;
      seenIds.add(d.deviceId);
      out.push({
        deviceId: d.deviceId,
        deviceName: d.customName || d.displayName || d.originalName || d.deviceId,
        deviceType: d.deviceType || "PHONE",
        ip: d.lastIp,
        httpPort: d.httpPort || 18765,
        streaming: Boolean(d.streaming),
        trusted: true,
        canDirectConnect: Boolean(d.canDirectConnect),
      });
    }
    return out;
  }

  function buildTroubleshootingBox() {
    const box = document.createElement("div");
    box.className = "troubleshooting-box";

    const title = document.createElement("div");
    title.className = "troubleshooting-title";
    title.textContent = msg("暂未搜索到附近设备，请依次排查：", "No nearby devices found. Quick checklist:");

    const ol = document.createElement("ol");
    ol.className = "troubleshooting-list";
    const steps = state.lang === "en"
      ? [
          "Ensure both devices are connected to the same Wi-Fi / LAN network.",
          "Check if your router has \"AP Isolation\" or Guest Wi-Fi enabled.",
          "Allow QuestLinkCast through Windows Firewall (TCP 18765 / UDP 18766).",
        ]
      : [
          "确认设备连接同一 Wi-Fi / 局域网，且对方已打开星链投屏；",
          "检查路由器是否开启「AP 隔离 / 访客网络」；",
          "检查 Windows 防火墙是否放行星链投屏（TCP 18765 / UDP 18766）。",
        ];
    for (const s of steps) {
      const li = document.createElement("li");
      li.textContent = s;
      ol.appendChild(li);
    }
    box.append(title, ol);
    return box;
  }

  function startControlForPeer(peer) {
    const hostPort = `${peer.ip}:${peer.httpPort || 18765}`;
    const displayName = peer.deviceName || peer.deviceId || hostPort;
    connectToHost(hostPort, displayName, "VIEWER", false, {
      deviceId: peer.deviceId || "",
      initiateIfUnpaired: true,
      peerType: peer.deviceType || "PHONE",
      enableControlAfterConnect: true,
    });
    switchTab("cast");
    setRemoteControlMode(true, false);
  }

  function renderPeers(peers) {
    const list = buildCombinedNearbyPeers(peers);
    elModalPeerCount.textContent = msg(`${list.length} 台`, `${list.length}`);
    elControlPeerCountBadge.textContent = msg(`${list.length} 台在线`, `${list.length} Online`);

    if (!list.length) {
      if (elPeersList) {
        elPeersList.textContent = "";
        elPeersList.appendChild(buildTroubleshootingBox());
      }
      elQuickPeersChips.textContent = "";
      const emptyInline = document.createElement("span");
      emptyInline.className = "muted-inline";
      emptyInline.textContent = msg("暂未搜索到附近设备，可点击「选择附近设备」排查或手动连接", "No nearby devices found yet. Click Nearby Devices to troubleshoot or connect.");
      elQuickPeersChips.appendChild(emptyInline);
      setEmptyMessage(
        elControlPeersList,
        "empty-state-box",
        msg("暂未搜索到附近可控制设备。确认设备已连入同一 Wi-Fi 后，点击右上角「刷新附近设备」。", "No controllable devices found. Ensure devices are on the same Wi-Fi and click Refresh Peers.")
      );
      return;
    }

    elPeersList.textContent = "";
    elQuickPeersChips.textContent = "";
    elControlPeersList.textContent = "";

    for (const peer of list) {
      const meta = deviceBadgeMeta(peer.deviceType);
      const hostPort = `${peer.ip}:${peer.httpPort}`;
      const displayName = peer.deviceName || peer.deviceId || peer.ip;
      const peerKey = peer.deviceId || hostPort;
      const isInitiating = state.initiatingPeerKey === peerKey;

      // 1. Primary Modal item (Auto-discovered LAN device with One-Tap Connect or Trusted Connect)
      const item = document.createElement("div");
      item.className = "peer-item";

      const left = document.createElement("div");
      left.className = "peer-meta";

      const nameRow = document.createElement("div");
      nameRow.className = "peer-name-row";
      const dot = document.createElement("span");
      dot.className = "peer-online-dot";
      dot.title = msg("在线", "Online");
      const nameEl = document.createElement("div");
      nameEl.className = "peer-name";
      nameEl.textContent = displayName;
      nameRow.append(dot, nameEl);

      const subEl = document.createElement("div");
      subEl.className = "peer-sub";
      const badge = document.createElement("span");
      badge.className = `badge ${meta.cls}`;
      badge.textContent = meta.label;
      const addr = document.createElement("span");
      addr.textContent = hostPort;
      subEl.append(badge, addr);
      if (peer.streaming) {
        const live = document.createElement("span");
        live.className = "badge badge-ok";
        live.textContent = msg("投屏中", "Live");
        subEl.appendChild(live);
      }
      left.append(nameRow, subEl);

      const btn = document.createElement("button");
      btn.className = "btn btn-primary btn-xs";
      btn.type = "button";
      btn.disabled = Boolean(state.initiatingPeerKey);
      if (isInitiating) {
        btn.textContent = msg("等待确认...", "Waiting...");
      } else if (peer.trusted && peer.canDirectConnect) {
        btn.textContent = msg("已信任 · 连接", "Trusted · Connect");
      } else {
        btn.textContent = msg("点击连接", "Tap to Connect");
      }
      btn.addEventListener("click", () => {
        if (peer.trusted && peer.canDirectConnect) {
          connectToHost(hostPort, displayName, "VIEWER", false, { deviceId: peer.deviceId });
          closeDeviceModal();
          if (state.activeTab !== "handoff") {
            switchTab("cast");
          }
        } else {
          initiatePeerPairing({
            ip: peer.ip,
            port: peer.httpPort,
            peerDeviceId: peer.deviceId,
            peerName: displayName,
            peerType: peer.deviceType,
            mode: "ONE_TAP",
            wantControl: true,
          });
        }
      });

      item.append(left, btn);
      elPeersList.appendChild(item);

      // 2. Quick strip chip in Cast view (avoid duplicate prefix like "Quest 3 · Quest 3")
      const chip = document.createElement("button");
      chip.className = "peer-chip";
      chip.type = "button";
      const chipBase = displayName.toLowerCase().startsWith(String(meta.label || "").toLowerCase())
        ? displayName
        : `${meta.label} · ${displayName}`;
      chip.textContent = chipBase + (peer.streaming ? msg(" · 投屏中", " · Live") : "");
      chip.addEventListener("click", () => {
        connectToHost(hostPort, displayName, "VIEWER", false, {
          deviceId: peer.deviceId,
          initiateIfUnpaired: true,
          peerType: peer.deviceType,
        });
      });
      elQuickPeersChips.appendChild(chip);

      // 3. Controllable device card in Screen Control tab
      const ctrlCard = document.createElement("div");
      ctrlCard.className = "control-peer-card";

      const ctrlMeta = document.createElement("div");
      ctrlMeta.className = "peer-meta";
      const ctrlName = document.createElement("div");
      ctrlName.className = "peer-name";
      ctrlName.textContent = displayName;

      const ctrlSub = document.createElement("div");
      ctrlSub.className = "peer-sub";
      const ctrlBadge = document.createElement("span");
      ctrlBadge.className = `badge ${meta.cls}`;
      ctrlBadge.textContent = meta.label;
      const ctrlAddr = document.createElement("span");
      ctrlAddr.textContent = hostPort;
      ctrlSub.append(ctrlBadge, ctrlAddr);
      if (peer.streaming) {
        const live2 = document.createElement("span");
        live2.className = "badge badge-ok";
        live2.textContent = msg("投屏中", "Live");
        ctrlSub.appendChild(live2);
      }
      ctrlMeta.append(ctrlName, ctrlSub);

      const ctrlBtn = document.createElement("button");
      ctrlBtn.className = "btn btn-primary btn-sm";
      ctrlBtn.type = "button";
      ctrlBtn.textContent = msg("开始控制 ›", "Start Control ›");
      ctrlBtn.addEventListener("click", () => startControlForPeer(peer));

      ctrlCard.append(ctrlMeta, ctrlBtn);
      elControlPeersList.appendChild(ctrlCard);
    }
  }

  // ---- WebSocket Connection & Signaling ----
  function normalizeHostPort(raw) {
    let s = (raw || "").trim();
    s = s.replace(/^https?:\/\//i, "").replace(/^wss?:\/\//i, "").replace(/\/.*$/, "");
    if (!s) return "";
    if (!s.includes(":")) s += ":18765";
    return s;
  }

  function clearReconnectTimer() {
    if (state.reconnectTimer) {
      clearTimeout(state.reconnectTimer);
      state.reconnectTimer = null;
    }
  }

  function scheduleAutoReconnect() {
    const enabled = state.settings ? Boolean(state.settings.autoReconnect) : true;
    if (!enabled || state.manualDisconnect || !state.targetHttpBase) return;
    if (state.ws && (state.ws.readyState === WebSocket.OPEN || state.ws.readyState === WebSocket.CONNECTING)) return;
    clearReconnectTimer();
    const delays = [1500, 2500, 3500, 5000];
    const delay = delays[Math.min(state.reconnectAttempt, delays.length - 1)];
    state.reconnectAttempt++;
    state.reconnectTimer = setTimeout(() => {
      state.reconnectTimer = null;
      if (state.manualDisconnect) return;
      const hostPort = state.targetHttpBase.replace(/^https?:\/\//i, "");
      if (hostPort) {
        connectToHost(hostPort, state.targetLabel || hostPort, "VIEWER", true);
      }
    }, delay);
  }

  function parseHostAndPort(cleanHostPort) {
    const clean = normalizeHostPort(cleanHostPort);
    if (!clean) return { ip: "", port: 18765 };
    const idx = clean.lastIndexOf(":");
    if (idx > 0 && !clean.endsWith("]")) {
      const ip = clean.slice(0, idx).replace(/^\[|\]$/g, "");
      const port = parseInt(clean.slice(idx + 1), 10) || 18765;
      return { ip, port };
    }
    return { ip: clean.replace(/^\[|\]$/g, ""), port: 18765 };
  }

  async function requestAdminPeerToken({ deviceId = "", ip = "", port = 18765, forceRefresh = false }) {
    if (!state.localInfo || !state.localInfo.isLocal) {
      return { ok: false, requiresPairing: true };
    }
    try {
      const res = await fetch("/api/admin/peer/token", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ deviceId, ip, port, forceRefresh }),
      });
      const data = await res.json();
      if (res.ok && data && data.ok && data.sessionToken) {
        return data;
      }
      if (data && data.untrusted) {
        fetchTrustedDevices(true);
      }
      return data || { ok: false, requiresPairing: res.status === 404 || res.status === 401 };
    } catch {
      return { ok: false, networkError: true };
    }
  }

  async function initiatePeerPairing({
    ip,
    port = 18765,
    peerDeviceId = "",
    peerName = "",
    peerType = "PHONE",
    mode = "ONE_TAP",
    pin = "",
    wantControl = true,
  }) {
    const cleanHost = normalizeHostPort(port ? `${ip}:${port}` : ip);
    const parsed = parseHostAndPort(cleanHost);
    if (!parsed.ip) {
      toast(msg("请输入有效的设备局域网 IP 地址", "Please enter a valid LAN IP address"), true);
      return false;
    }

    const peerKey = peerDeviceId || `${parsed.ip}:${parsed.port}`;
    state.initiatingPeerKey = peerKey;
    const isPin = mode === "PIN" || Boolean(pin);
    const targetDisplay = peerName || parsed.ip;
    setModalInitiateStatus(
      true,
      isPin
        ? msg(`正在验证「${targetDisplay}」的 6 位配对码...`, `Verifying PIN on ${targetDisplay}...`)
        : msg(`正在等待「${targetDisplay}」点击「允许并记住」...`, `Waiting for ${targetDisplay} to tap "Allow & Remember"...`)
    );
    if (elBtnFallbackInitiate) elBtnFallbackInitiate.disabled = true;
    renderPeers(state.peers);

    try {
      if (state.localInfo && state.localInfo.isLocal) {
        const res = await fetch("/api/admin/pair/initiate", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            ip: parsed.ip,
            port: parsed.port,
            peerDeviceId,
            peerName,
            peerType,
            mode: isPin ? "PIN" : "ONE_TAP",
            pin: pin || "",
            wantControl: Boolean(wantControl),
          }),
        });
        const data = await res.json();
        if (res.status === 429 || (data && data.rateLimited)) {
          const sec = Math.max(1, Math.ceil(((data && data.retryAfterMs) || 3000) / 1000));
          toast(msg(`请求过于频繁，请 ${sec} 秒后重试`, `Too many requests; retry in ${sec}s`), true);
          return false;
        }
        if (!res.ok || !data || !data.ok) {
          toast(translateError(data && data.code, data && data.error), true);
          return false;
        }
        const hostPort = `${data.ip || parsed.ip}:${data.port || parsed.port}`;
        const finalName = data.deviceName || targetDisplay;
        saveToken(`http://${hostPort}`, data.sessionToken);
        if ($("pinInput")) $("pinInput").value = "";
        closeDeviceModal();
        fetchTrustedDevices(true);
        const nextRole = (state.pendingConnectAfterPair && state.pendingConnectAfterPair.asRole) || "VIEWER";
        state.pendingConnectAfterPair = null;
        await connectToHost(hostPort, finalName, nextRole, false, {
          deviceId: data.deviceId || peerDeviceId,
          prefilledToken: data.sessionToken,
        });
        if (state.activeTab !== "handoff") {
          switchTab("cast");
        }
        toast(msg(`已与「${finalName}」建立永久互信并连接！`, `Paired & connected to ${finalName}!`));
        return true;
      }

      // Remote browser fallback: direct POST /api/pair/request
      const clientId = getOrCreateClientId();
      const httpBase = `http://${parsed.ip}:${parsed.port}`;
      const res = await fetch(`${httpBase}/api/pair/request`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          mode: isPin ? "PIN" : "ONE_TAP",
          clientId,
          clientName: (state.localInfo && state.localInfo.deviceName) ? `${state.localInfo.deviceName} (Console)` : "QuestLinkCast Console",
          clientType: "WEB",
          pin: pin || "",
          wantControl: Boolean(wantControl),
        }),
      });
      const data = await res.json();
      if (res.status === 429 || (data && data.rateLimited)) {
        const sec = Math.max(1, Math.ceil(((data && data.retryAfterMs) || 2000) / 1000));
        toast(msg(`请求过于频繁，请 ${sec} 秒后重试`, `Too many requests; retry in ${sec}s`), true);
        return false;
      }
      if (!res.ok || !data || !data.ok) {
        toast(translateError(data && data.code, data && data.error), true);
        return false;
      }
      saveToken(httpBase, data.sessionToken);
      if (data.deviceSecret) {
        saveDeviceCred(httpBase, {
          deviceId: clientId,
          deviceSecret: data.deviceSecret,
          hostDeviceId: data.deviceId || "",
          hostDeviceName: data.deviceName || targetDisplay,
        });
      }
      if ($("pinInput")) $("pinInput").value = "";
      closeDeviceModal();
      await connectToHost(`${parsed.ip}:${parsed.port}`, data.deviceName || targetDisplay, "VIEWER", false, {
        deviceId: data.deviceId || peerDeviceId,
        prefilledToken: data.sessionToken,
      });
      toast(msg("配对成功，已保存永久信任凭证！", "Paired successfully; permanent credential saved!"));
      return true;
    } catch (err) {
      toast(msg("发起连接失败：", "Connection request failed: ") + (err && err.message ? err.message : err), true);
      return false;
    } finally {
      state.initiatingPeerKey = "";
      setModalInitiateStatus(false);
      if (elBtnFallbackInitiate) elBtnFallbackInitiate.disabled = false;
      renderPeers(state.peers);
    }
  }

  async function connectToHost(hostPort, label, asRole = "VIEWER", silent = false, opts = {}) {
    const clean = normalizeHostPort(hostPort);
    if (!clean) {
      if (!silent) toast(msg("请输入有效的设备局域网地址", "Please enter a valid LAN device address"), true);
      return;
    }
    clearReconnectTimer();
    state.manualDisconnect = false;
    disconnectWS(false, false);

    const httpBase = `http://${clean}`;
    const wsUrl = `ws://${clean}/ws`;
    const parsed = parseHostAndPort(clean);
    state.targetHttpBase = httpBase;
    state.targetWsUrl = wsUrl;
    state.targetLabel = label || clean;
    state.targetDeviceId = opts.deviceId || "";
    state.token = opts.prefilledToken || loadSavedToken(httpBase);
    state.activeStreamInfo = null;
    state.remoteTargetControlCapable = true;
    syncRemoteControlAvailability();
    elTargetLabel.textContent = state.targetLabel;
    elHandoffTargetName.textContent = state.targetLabel;
    updateAuthUI(false);

    // Local loopback admin auto-issues a local session token seamlessly (keeps E2E local hub auto-VIEWER 100% intact).
    if (!state.token && httpBase === window.location.origin && state.localInfo && state.localInfo.isLocal) {
      state.token = await ensureLocalSessionToken(false);
    }

    // Remote targets on local PC console: ALWAYS prefer /api/admin/peer/token so trusted peers connect with ZERO PIN!
    if (httpBase !== window.location.origin && !opts.prefilledToken && state.localInfo && state.localInfo.isLocal) {
      const tokRes = await requestAdminPeerToken({
        deviceId: state.targetDeviceId,
        ip: parsed.ip,
        port: parsed.port,
        forceRefresh: Boolean(opts.forceRefresh),
      });
      if (tokRes && tokRes.ok && tokRes.sessionToken) {
        state.token = tokRes.sessionToken;
        if (tokRes.deviceId) state.targetDeviceId = tokRes.deviceId;
        if (tokRes.deviceName) {
          state.targetLabel = tokRes.deviceName;
          elTargetLabel.textContent = state.targetLabel;
          elHandoffTargetName.textContent = state.targetLabel;
        }
        saveToken(httpBase, state.token);
      } else if (tokRes && tokRes.requiresPairing) {
        saveToken(httpBase, "");
        state.token = "";
        if (!silent && opts.initiateIfUnpaired) {
          state.pendingConnectAfterPair = { hostPort: clean, label: state.targetLabel, asRole };
          openDeviceModal(false);
          await initiatePeerPairing({
            ip: parsed.ip,
            port: parsed.port,
            peerDeviceId: state.targetDeviceId,
            peerName: state.targetLabel,
            peerType: opts.peerType || "PHONE",
            mode: "ONE_TAP",
            wantControl: true,
          });
          return;
        }
      }
    } else if (!state.token && httpBase !== window.location.origin) {
      state.token = await trySilentDeviceAuth(httpBase);
    }

    // Remote targets require a valid session token before opening authenticated WS.
    if (!state.token) {
      state.pendingConnectAfterPair = { hostPort: clean, label: state.targetLabel, asRole };
      setConnStatus("idle", msg("请先完成设备确认", "Approval required"));
      if (!silent) {
        toast(msg("请在「添加设备」中点击设备发起一键连接确认", "Click the device in Add Device to initiate one-tap approval"));
        if (elManualHost) elManualHost.value = clean;
        openDeviceModal(false);
      }
      return;
    }

    state.pendingConnectAfterPair = null;
    state.pendingWsRole = asRole;
    setConnStatus("idle", msg("正在连接...", "Connecting..."));

    const ws = new WebSocket(wsUrl);
    ws.binaryType = "arraybuffer";
    state.ws = ws;

    ws.onopen = () => {
      if (state.ws !== ws) return;
      elBtnDisconnect.classList.remove("hidden");
      setConnStatus("online", msg("正在认证...", "Authenticating..."));
      updateStagePairHintVisibility();
      sendEnvelope("HELLO", {
        deviceName: (state.localInfo && state.localInfo.deviceName) || "QuestLinkCast Console",
        deviceType: "WEB",
      });
      // Always authenticate immediately on open BEFORE sending STREAM_START.
      sendEnvelope("AUTH", { token: state.token }, state.token);
    };

    ws.onmessage = (ev) => {
      if (state.ws !== ws) return;
      if (typeof ev.data === "string") {
        handleTextEnvelope(ev.data);
      } else if (ev.data instanceof ArrayBuffer) {
        handleBinaryMediaFrame(ev.data);
      }
    };

    ws.onerror = () => {
      if (state.ws !== ws) return;
      setConnStatus("error", msg("连接中断，请检查网络", "Connection error"));
    };

    ws.onclose = () => {
      if (state.ws !== ws) return;
      state.ws = null;
      state.pendingWsRole = null;
      state.autoSwitchedForStream = false;
      elBtnDisconnect.classList.add("hidden");
      setConnStatus("idle", t("cast.disconnected"));
      updateAuthUI(false);
      resetH264Decoder();
      if (state.castingStream) {
        stopDesktopCast();
      }
      scheduleAutoReconnect();
    };
  }

  function disconnectWS(showNotice = true, userInitiated = true) {
    if (userInitiated) {
      state.manualDisconnect = true;
      clearReconnectTimer();
    }
    if (state.castingStream) {
      stopDesktopCast(false);
    }
    if (state.ws) {
      const old = state.ws;
      state.ws = null;
      try { old.close(); } catch {}
    }
    resetH264Decoder();
    state.audioNextTime = 0;
    state.lastMeasuredFps = 0;
    state.lastRttMs = 0;
    state.droppedFramesWindow = 0;
    state.targetBitrateKbps = 0;
    state.activeStreamInfo = null;
    state.autoSwitchedForStream = false;
    elCanvas.classList.remove("active");
    elPlaceholder.classList.remove("hidden");
    elStageContainer.classList.remove("has-video");
    elHudFriendlyPill.classList.add("hidden");
    elAdvCodec.textContent = "--";
    elAdvRes.textContent = "0×0";
    elAdvFps.textContent = "0 FPS";
    elAdvBitrate.textContent = "-- Mbps";
    elBtnDisconnect.classList.add("hidden");
    setConnStatus("idle", t("cast.disconnected"));
    updateAuthUI(false);
    if (showNotice) toast(msg("已断开设备连接", "Disconnected"));
  }

  function sendEnvelope(type, payload = {}, tokenOverride = null) {
    if (!state.ws || state.ws.readyState !== WebSocket.OPEN) return false;
    const env = {
      type,
      requestId: "web-" + Date.now().toString(36),
      token: tokenOverride !== null ? tokenOverride : state.token || undefined,
      payload,
    };
    state.ws.send(JSON.stringify(env));
    return true;
  }

  function renderStreamTelemetryHud() {
    const si = state.activeStreamInfo;
    const decW = state.videoWidth || 0;
    const decH = state.videoHeight || 0;
    const encW = (si && si.width) || decW;
    const encH = (si && si.height) || decH;
    const fps = state.lastMeasuredFps || (si && si.fps) || 0;
    const codec = (state.lastCodecName && state.lastCodecName !== "--") ? state.lastCodecName : ((si && si.codec) || "H264");
    const bitrateKbps = state.targetBitrateKbps || (si && si.bitrateKbps) || 0;

    if (encW > 0 && encH > 0) {
      const friendly = formatFriendlyQuality(encW, encH, fps, codec);
      const sizeText = (decW > 0 && decH > 0 && (decW !== encW || decH !== encH))
        ? `${encW}×${encH} → ${decW}×${decH}`
        : `${encW}×${encH}`;
      const bpsText = bitrateKbps > 0 ? ` · ${(bitrateKbps / 1000).toFixed(1)}Mbps` : "";
      const fpsText = fps > 0 ? ` · ${fps}fps` : "";
      elHudQualityLabel.textContent = `${sizeText}${fpsText}${bpsText}`;
      elHudModeLabel.textContent = `${codec}${si && si.encoderName ? " · " + si.encoderName : ""}` || friendly.mode;
      elHudFriendlyPill.classList.remove("hidden");

      elAdvCodec.textContent = codec === "H264" ? "WebCodecs H.264" : codec;
      elAdvRes.textContent = sizeText;
      elAdvFps.textContent = `${fps} FPS`;
      if (bitrateKbps > 0) {
        elAdvBitrate.textContent = `${(bitrateKbps / 1000).toFixed(1)} Mbps`;
      }
    }
  }

  function updateIncomingTransferUI(p) {
    if (!p) return;
    if (state.incomingHideTimer) {
      clearTimeout(state.incomingHideTimer);
      state.incomingHideTimer = null;
    }
    const status = (p.status || "").toUpperCase();
    const boxes = [
      { box: elHomeIncomingProgressBox, name: elHomeIncomingFileName, meta: elHomeIncomingProgressMeta, bar: elHomeIncomingProgressBar },
      { box: elIncomingTransferBox, name: elIncomingTransferName, meta: elIncomingTransferMeta, bar: elIncomingTransferBar },
      { box: elGlobalTransferToast, name: elGlobalTransferTitle, meta: elGlobalTransferMeta, bar: elGlobalTransferBar },
    ];

    if (status === "FAILED") {
      boxes.forEach((b) => b.box && b.box.classList.add("hidden"));
      toastErrorThrottled("FILE_TRANSFER_FAILED", p.error || msg(`接收文件失败：${p.fileName || ""}`, `File receive failed: ${p.fileName || ""}`), 4000);
      return;
    }

    const total = Number(p.totalBytes) || 0;
    const received = Number(p.receivedBytes) || 0;
    const pct = status === "COMPLETED"
      ? 100
      : (total > 0 ? Math.min(99, Math.round((received / total) * 100)) : 50);
    const labelName = p.sourceDevice
      ? msg(`正在接收（${p.sourceDevice}）：${p.fileName || "文件"}`, `Receiving (${p.sourceDevice}): ${p.fileName || "file"}`)
      : (p.fileName || msg("正在接收文件...", "Receiving file..."));
    const metaText = status === "COMPLETED"
      ? msg(`100% · 已保存 (${formatFileSize(received || total)})`, `100% · Saved (${formatFileSize(received || total)})`)
      : (total > 0
        ? `${pct}% · ${formatFileSize(received)} / ${formatFileSize(total)}`
        : `${formatFileSize(received)}`);

    boxes.forEach((b) => {
      if (!b.box) return;
      b.box.classList.remove("hidden");
      if (b.name) b.name.textContent = labelName;
      if (b.meta) b.meta.textContent = metaText;
      if (b.bar) b.bar.style.width = `${pct}%`;
    });

    if (status === "COMPLETED") {
      loadReceivedFiles(true);
      state.incomingHideTimer = setTimeout(() => {
        boxes.forEach((b) => b.box && b.box.classList.add("hidden"));
      }, 2400);
    }
  }

  function handleTextEnvelope(raw) {
    let env;
    try {
      env = JSON.parse(raw);
    } catch {
      return;
    }
    const p = env.payload || {};
    switch (env.type) {
      case "AUTH_OK": {
        state.reconnectAttempt = 0;
        updateAuthUI(true);
        const isRemoteTarget = state.targetHttpBase !== window.location.origin;
        setConnStatus(
          "online",
          isRemoteTarget
            ? msg("已连接 · 等待对方投屏", "Connected · Waiting for cast")
            : msg("已连接", "Connected")
        );
        if (state.pendingWsRole === "VIEWER") {
          sendEnvelope("STREAM_START", {
            role: "VIEWER",
            codec: hasWebCodecs() ? "H264" : "JPEG",
            audio: true,
            displayMode: state.handoffDisplayMode || "MIRROR",
          });
        }
        state.pendingWsRole = null;
        if (isRemoteTarget) {
          toast(msg("已安全连接至 ", "Connected to ") + (state.targetLabel || msg("目标设备", "target device")));
        }
        loadRemoteApps();
        loadReceivedFiles(true);
        break;
      }
      case "AUTH_FAIL": {
        const wasLocal = state.targetHttpBase === window.location.origin && state.localInfo && state.localInfo.isLocal;
        updateAuthUI(false);
        saveToken(state.targetHttpBase, "");
        state.token = "";
        if (wasLocal) {
          ensureLocalSessionToken(true).then((freshTok) => {
            if (freshTok && !state.manualDisconnect) {
              scheduleAutoReconnect();
            }
          });
        } else if (state.localInfo && state.localInfo.isLocal) {
          const parsed = parseHostAndPort(state.targetHttpBase);
          requestAdminPeerToken({
            deviceId: state.targetDeviceId,
            ip: parsed.ip,
            port: parsed.port,
            forceRefresh: true,
          }).then((tokRes) => {
            if (tokRes && tokRes.ok && tokRes.sessionToken && !state.manualDisconnect) {
              saveToken(state.targetHttpBase, tokRes.sessionToken);
              scheduleAutoReconnect();
            } else {
              toastErrorThrottled("AUTH_FAIL", msg("设备信任已失效，请在「添加设备」中重新点击连接", "Trust expired; tap the device again in Add Device"));
              fetchTrustedDevices(true);
            }
          });
        } else {
          trySilentDeviceAuth(state.targetHttpBase).then((freshTok) => {
            if (freshTok && !state.manualDisconnect) {
              scheduleAutoReconnect();
            } else {
              toastErrorThrottled("AUTH_FAIL", msg("配对已失效，请在「添加设备」中重新配对", "Pairing invalid; please pair again in Add Device"));
            }
          });
        }
        break;
      }
      case "PAIR_PENDING":
        if (p && p.requestId) {
          const exists = state.pendingPairings.some((item) => item.requestId === p.requestId);
          if (!exists) {
            state.pendingPairings = [...state.pendingPairings, p];
          }
          renderPendingPairings(state.pendingPairings);
        }
        pollPendingPairings();
        break;
      case "PONG":
        if (typeof p.ts === "number") {
          state.lastRttMs = Math.max(1, Math.round(performance.now() - p.ts));
        }
        break;
      case "STATUS_UPDATE":
        if (p.streamInfo) {
          state.activeStreamInfo = p.streamInfo;
          if (p.streamInfo.sourceDeviceName) {
            state.targetLabel = p.streamInfo.sourceDeviceName;
            elTargetLabel.textContent = p.streamInfo.sourceDeviceName;
          }
          if (typeof p.streamInfo.bitrateKbps === "number" && p.streamInfo.bitrateKbps > 0) {
            state.targetBitrateKbps = p.streamInfo.bitrateKbps;
          }
        } else if (p.streaming === false) {
          state.activeStreamInfo = null;
        }
        if (state.targetHttpBase !== window.location.origin && typeof p.controlEnabled === "boolean") {
          state.remoteTargetControlCapable = p.controlEnabled && (p.accessibilityActive !== false);
        }
        syncRemoteControlAvailability();

        if (p.streaming) {
          setConnStatus("streaming", msg("正在观看", "Viewing"));
          renderStreamTelemetryHud();
          // Root Cause #1: Auto-switch to Cast view immediately when an incoming phone/device stream starts!
          if (!state.castingStream && !state.autoSwitchedForStream) {
            state.autoSwitchedForStream = true;
            if (state.activeTab !== "cast") {
              switchTab("cast");
            }
          }
        } else if (state.ws && state.ws.readyState === WebSocket.OPEN) {
          const wasStreaming = state.connMode === "streaming" || Boolean(p.streamEnded);
          state.autoSwitchedForStream = false;
          const endedName = (p.endedDeviceName || p.sourceDeviceName || state.targetLabel || "").trim();
          const isRemoteTarget = state.targetHttpBase !== window.location.origin;
          if (wasStreaming && !state.castingStream) {
            resetH264Decoder();
            try { ctx2d.clearRect(0, 0, elCanvas.width, elCanvas.height); } catch {}
            state.lastMeasuredFps = 0;
          }
          setConnStatus(
            "online",
            wasStreaming
              ? msg("对方已结束投屏", "Cast ended")
              : (isRemoteTarget
                ? msg("已连接 · 等待对方投屏", "Connected · Waiting for cast")
                : msg("已连接", "Connected"))
          );
          if (!state.castingStream) {
            elCanvas.classList.remove("active");
            elPlaceholder.classList.remove("hidden");
            elStageContainer.classList.remove("has-video");
            elHudFriendlyPill.classList.add("hidden");
            if (wasStreaming) {
              const label = endedName || msg("对方设备", "Remote device");
              toast(msg(`「${label}」已结束投屏`, `"${label}" stopped casting`));
              if (elWaitingPeerTitle && !elStageWaitingPeerCard.classList.contains("hidden")) {
                elWaitingPeerTitle.textContent = state.lang === "en"
                  ? `"${label}" stopped casting`
                  : `「${label}」已结束投屏`;
              }
            }
          }
        }
        if (p.requestedDisplayMode === "VIRTUAL_SINGLE_APP" && p.effectiveDisplayMode === "MIRROR") {
          toast(msg("目标设备暂不支持独立单应用屏，已自动切换为全屏镜像", "Target does not support single-app screen; switched to full mirror"));
        } else if (p.handoffResult && p.handoffResult.summary) {
          toast(msg("流转完成：", "Handoff done: ") + p.handoffResult.summary);
        }
        break;
      case "STREAM_ADJUST":
        if (typeof p.targetBitrateKbps === "number" && p.targetBitrateKbps > 0) {
          state.targetBitrateKbps = p.targetBitrateKbps;
          elAdvBitrate.textContent = `${(p.targetBitrateKbps / 1000).toFixed(1)} Mbps`;
          renderStreamTelemetryHud();
        }
        break;
      case "FILE_TRANSFER_PROGRESS":
        updateIncomingTransferUI(p);
        break;
      case "HANDOFF_FILE_RECEIVED":
        toast(msg(`收到新文件：${p.fileName || "未命名文件"}`, `File received: ${p.fileName || "unnamed"}`));
        loadReceivedFiles(true);
        break;
      case "HANDOFF_CLIPBOARD":
        if (p.text) {
          elClipboardInput.value = p.text;
          toast(msg(`收到来自 ${p.sourceDevice || "远端设备"} 的剪贴板内容`, `Clipboard synced from ${p.sourceDevice || "remote device"}`));
        }
        break;
      case "ERROR":
        toastErrorThrottled(p.code, p.message || p.code);
        break;
      default:
        break;
    }
  }

  // ---- Binary QCF1 Decoding (WebCodecs H.264 + JPEG Fallback) ----
  function hasWebCodecs() {
    return typeof window.VideoDecoder === "function" && typeof window.EncodedVideoChunk === "function";
  }

  function resetH264Decoder() {
    if (state.h264Decoder) {
      try { state.h264Decoder.close(); } catch {}
    }
    state.h264Decoder = null;
    state.h264Configured = false;
    state.h264ConfigAnnexB = null;
    state.h264WaitingKey = true;
  }

  function extractAvcCodecString(annexB) {
    for (let i = 0; i < annexB.length - 6; i++) {
      let nalStart = -1;
      if (annexB[i] === 0 && annexB[i + 1] === 0 && annexB[i + 2] === 1) {
        nalStart = i + 3;
      } else if (annexB[i] === 0 && annexB[i + 1] === 0 && annexB[i + 2] === 0 && annexB[i + 3] === 1) {
        nalStart = i + 4;
      }
      if (nalStart > 0 && nalStart + 3 < annexB.length) {
        const nalType = annexB[nalStart] & 0x1f;
        if (nalType === 7) {
          const hex = (b) => b.toString(16).padStart(2, "0");
          return `avc1.${hex(annexB[nalStart + 1])}${hex(annexB[nalStart + 2])}${hex(annexB[nalStart + 3])}`;
        }
      }
    }
    return "avc1.42E01F";
  }

  function ensureH264Decoder(width, height, configBytes) {
    if (!hasWebCodecs()) return false;
    if (!state.h264Decoder || state.h264Decoder.state === "closed") {
      state.h264Decoder = new VideoDecoder({
        output: (frame) => {
          renderVideoSource(frame, frame.displayWidth || width, frame.displayHeight || height, "H264");
          frame.close();
        },
        error: () => {
          resetH264Decoder();
          sendEnvelope("REQUEST_KEYFRAME", {});
        },
      });
      state.h264Configured = false;
    }

    if (!state.h264Configured) {
      const codecStr = configBytes ? extractAvcCodecString(configBytes) : "avc1.42E01F";
      try {
        state.h264Decoder.configure({
          codec: codecStr,
          codedWidth: width || undefined,
          codedHeight: height || undefined,
          optimizeForLatency: true,
        });
        state.h264Configured = true;
        state.h264WaitingKey = true;
      } catch {
        return false;
      }
    }
    return true;
  }

  function handleBinaryMediaFrame(buffer) {
    if (buffer.byteLength < HEADER_SIZE) return;
    const view = new DataView(buffer);
    if (
      view.getUint8(0) !== MAGIC[0] ||
      view.getUint8(1) !== MAGIC[1] ||
      view.getUint8(2) !== MAGIC[2] ||
      view.getUint8(3) !== MAGIC[3]
    ) {
      return;
    }

    const frameType = view.getUint8(4);
    const codec = view.getUint8(5);
    const flags = view.getUint8(6);
    const width = view.getUint16(16, false);
    const height = view.getUint16(18, false);
    const payloadLen = view.getUint32(20, false);
    if (HEADER_SIZE + payloadLen > buffer.byteLength) return;

    const payload = new Uint8Array(buffer, HEADER_SIZE, payloadLen);

    if (frameType === FRAME_AUDIO) {
      if (codec === CODEC_PCM) {
        playPcmAudioFrame(payload, width, height);
      }
      return;
    }

    if (frameType !== FRAME_VIDEO) return;

    if (codec === CODEC_JPEG) {
      decodeJpegFrame(payload, width, height);
    } else if (codec === CODEC_H264) {
      const tsUs = Number(view.getBigInt64(8, false));
      decodeH264Frame(payload, flags, tsUs, width, height);
    }
  }

  // ---- Real-Time Web Audio Playback ----
  function updateAudioButtonUI() {
    if (state.audioEnabled) {
      elBtnToggleAudio.textContent = t("cast.audioOn");
      elBtnToggleAudio.classList.add("btn-audio-on");
    } else {
      elBtnToggleAudio.textContent = t("cast.audioMuted");
      elBtnToggleAudio.classList.remove("btn-audio-on");
    }
  }

  async function toggleAudioPlayback() {
    if (state.audioEnabled) {
      state.audioEnabled = false;
      state.audioNextTime = 0;
      updateAudioButtonUI();
      toast(msg("已静音声音播放", "Audio muted"));
      return;
    }

    const AudioCtx = window.AudioContext || window.webkitAudioContext;
    if (!AudioCtx) {
      toast(msg("当前浏览器暂不支持声音播放", "Web Audio is not supported in this browser"), true);
      return;
    }
    try {
      if (!state.audioCtx || state.audioCtx.state === "closed") {
        state.audioCtx = new AudioCtx({ sampleRate: 48000, latencyHint: "interactive" });
      }
      if (state.audioCtx.state === "suspended") {
        await state.audioCtx.resume();
      }
      state.audioEnabled = true;
      state.audioNextTime = 0;
      updateAudioButtonUI();
      toast(msg("已开启实时声音", "Live audio enabled"));
    } catch (err) {
      toast(msg("声音启动失败：", "Audio start failed: ") + (err && err.message ? err.message : err), true);
    }
  }

  function playPcmAudioFrame(payload, width, height) {
    if (!state.audioEnabled || !state.audioCtx || state.audioCtx.state !== "running") return;

    const sampleRate = width > 0 ? width * 100 : 48000;
    const channels = height >= 1 && height <= 2 ? height : 2;
    const bytesPerFrame = channels * 2;
    const sampleCount = Math.floor(payload.byteLength / bytesPerFrame);
    if (sampleCount <= 0) return;

    const dv = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
    let audioBuf;
    try {
      audioBuf = state.audioCtx.createBuffer(channels, sampleCount, sampleRate);
    } catch {
      return;
    }

    for (let ch = 0; ch < channels; ch++) {
      const chData = audioBuf.getChannelData(ch);
      for (let i = 0; i < sampleCount; i++) {
        const byteOffset = (i * channels + ch) * 2;
        chData[i] = dv.getInt16(byteOffset, true) / 32768.0;
      }
    }

    const now = state.audioCtx.currentTime;
    if (state.audioNextTime < now || state.audioNextTime - now > 0.14) {
      state.audioNextTime = now + 0.03;
    }

    const src = state.audioCtx.createBufferSource();
    src.buffer = audioBuf;
    src.connect(state.audioCtx.destination);
    src.start(state.audioNextTime);
    state.audioNextTime += audioBuf.duration;
  }

  function decodeH264Frame(payload, flags, tsUs, width, height) {
    const isConfig = (flags & FLAG_CONFIG) !== 0;
    const isKey = (flags & FLAG_KEYFRAME) !== 0;

    if (isConfig) {
      state.h264ConfigAnnexB = new Uint8Array(payload);
      resetH264Decoder();
      state.h264ConfigAnnexB = new Uint8Array(payload);
      ensureH264Decoder(width, height, state.h264ConfigAnnexB);
      return;
    }

    if (!ensureH264Decoder(width, height, state.h264ConfigAnnexB)) {
      return;
    }

    if (state.h264WaitingKey && !isKey) {
      return;
    }

    let chunkData = payload;
    if (isKey && state.h264ConfigAnnexB) {
      const combined = new Uint8Array(state.h264ConfigAnnexB.length + payload.length);
      combined.set(state.h264ConfigAnnexB, 0);
      combined.set(payload, state.h264ConfigAnnexB.length);
      chunkData = combined;
      state.h264WaitingKey = false;
    } else if (isKey) {
      state.h264WaitingKey = false;
    }

    try {
      const chunk = new EncodedVideoChunk({
        type: isKey ? "key" : "delta",
        timestamp: tsUs >= 0 ? tsUs : Math.floor(performance.now() * 1000),
        data: chunkData,
      });
      state.h264Decoder.decode(chunk);
    } catch {
      state.droppedFramesWindow++;
      state.h264WaitingKey = true;
      sendEnvelope("REQUEST_KEYFRAME", {});
    }
  }

  let jpegBusy = false;
  function decodeJpegFrame(payload, width, height) {
    if (jpegBusy) {
      state.droppedFramesWindow++;
      return;
    }
    jpegBusy = true;
    const blob = new Blob([payload], { type: "image/jpeg" });

    if (typeof window.createImageBitmap === "function") {
      createImageBitmap(blob)
        .then((bmp) => {
          renderVideoSource(bmp, bmp.width || width, bmp.height || height, "JPEG");
          bmp.close();
          jpegBusy = false;
        })
        .catch(() => {
          jpegBusy = false;
        });
    } else {
      const url = URL.createObjectURL(blob);
      const img = new Image();
      img.onload = () => {
        renderVideoSource(img, img.naturalWidth || width, img.naturalHeight || height, "JPEG");
        URL.revokeObjectURL(url);
        jpegBusy = false;
      };
      img.onerror = () => {
        URL.revokeObjectURL(url);
        jpegBusy = false;
      };
      img.src = url;
    }
  }

  function renderVideoSource(source, srcW, srcH, codecName) {
    if (!srcW || !srcH) return;
    if (!state.castingStream && !state.autoSwitchedForStream) {
      state.autoSwitchedForStream = true;
      if (state.activeTab !== "cast") {
        switchTab("cast");
      }
    }
    elPlaceholder.classList.add("hidden");
    elCanvas.classList.add("active");
    elStageContainer.classList.add("has-video");

    const rotatedOdd = state.rotationQuarter % 2 === 1;
    const drawW = rotatedOdd ? srcH : srcW;
    const drawH = rotatedOdd ? srcW : srcH;

    // Keep backing resolution razor-sharp matching native decoded pixels & HiDPI devicePixelRatio
    const dpr = Math.max(1, Math.min(window.devicePixelRatio || 1, 2));
    const rect = elStageContainer.getBoundingClientRect();
    const minBackingW = rect.width > 0 ? Math.min(drawW, Math.round(rect.width * dpr)) : drawW;
    const targetW = Math.max(drawW, minBackingW);
    const targetH = Math.round((targetW * drawH) / Math.max(drawW, 1));

    if (elCanvas.width !== targetW || elCanvas.height !== targetH) {
      elCanvas.width = targetW;
      elCanvas.height = targetH;
    }

    ctx2d.save();
    ctx2d.imageSmoothingEnabled = true;
    ctx2d.imageSmoothingQuality = "high";
    ctx2d.clearRect(0, 0, targetW, targetH);
    const scaleX = targetW / drawW;
    const scaleY = targetH / drawH;
    ctx2d.scale(scaleX, scaleY);
    if (state.rotationQuarter !== 0) {
      ctx2d.translate(drawW / 2, drawH / 2);
      ctx2d.rotate((state.rotationQuarter * Math.PI) / 2);
      ctx2d.drawImage(source, -srcW / 2, -srcH / 2, srcW, srcH);
    } else {
      ctx2d.drawImage(source, 0, 0, srcW, srcH);
    }
    ctx2d.restore();

    state.videoWidth = drawW;
    state.videoHeight = drawH;
    state.lastCodecName = codecName;
    state.fpsCount++;
    const now = performance.now();
    if (now - state.fpsLastTs >= 1000) {
      const fps = Math.round((state.fpsCount * 1000) / (now - state.fpsLastTs));
      state.lastMeasuredFps = fps;
      renderStreamTelemetryHud();
      state.fpsCount = 0;
      state.fpsLastTs = now;
    }
  }

  function emitViewerMetrics() {
    if (!state.ws || state.ws.readyState !== WebSocket.OPEN || !state.authenticated) return;
    // Measure real RTT via PING/PONG every 2s
    sendEnvelope("PING", { ts: Math.round(performance.now()) });
    if (state.castingStream || state.connMode !== "streaming") return;
    const queueDepth = state.h264Decoder ? (state.h264Decoder.decodeQueueSize || 0) : (jpegBusy ? 1 : 0);
    sendEnvelope("STREAM_METRICS", {
      fps: state.lastMeasuredFps,
      rttMs: state.lastRttMs || 0,
      droppedFrames: state.droppedFramesWindow,
      queueDepth,
    });
    state.droppedFramesWindow = 0;
  }

  // ---- PC Screen Casting (getDisplayMedia -> QCF1 JPEG Binary Frames) ----
  function encodeQCF1Frame(jpegBytes, width, height, tsUs) {
    const out = new Uint8Array(HEADER_SIZE + jpegBytes.byteLength);
    const view = new DataView(out.buffer);
    out[0] = MAGIC[0];
    out[1] = MAGIC[1];
    out[2] = MAGIC[2];
    out[3] = MAGIC[3];
    out[4] = FRAME_VIDEO;
    out[5] = CODEC_JPEG;
    out[6] = FLAG_KEYFRAME;
    out[7] = 0;
    view.setBigInt64(8, BigInt(tsUs), false);
    view.setUint16(16, width, false);
    view.setUint16(18, height, false);
    view.setUint32(20, jpegBytes.byteLength, false);
    out.set(jpegBytes, HEADER_SIZE);
    return out.buffer;
  }

  async function startDesktopCast() {
    if (!navigator.mediaDevices || !navigator.mediaDevices.getDisplayMedia) {
      toast(msg("当前浏览器暂不支持投射屏幕（请在本机电脑使用 Chrome 或 Edge 浏览器）", "Screen capture is unavailable (use Chrome or Edge on the local PC)"), true);
      return;
    }

    try {
      const stream = await navigator.mediaDevices.getDisplayMedia({
        video: { frameRate: { ideal: 20, max: 30 } },
        audio: false,
      });

      if (!state.ws || state.ws.readyState !== WebSocket.OPEN || !state.authenticated) {
        await connectToHost(window.location.host, t("common.localService"), "PUBLISHER");
        await waitForWsAuth(4000);
      }

      state.castingStream = stream;
      const video = document.createElement("video");
      video.srcObject = stream;
      video.muted = true;
      video.playsInline = true;
      await video.play();

      const offCanvas = document.createElement("canvas");
      const offCtx = offCanvas.getContext("2d");
      state.castVideoEl = video;
      state.castCanvas = offCanvas;
      state.castCtx = offCtx;

      const rawW = video.videoWidth || 1280;
      const rawH = video.videoHeight || 720;
      const scale = Math.min(1, 1280 / Math.max(rawW, 1));
      const outW = Math.max(2, Math.round(rawW * scale) & ~1);
      const outH = Math.max(2, Math.round(rawH * scale) & ~1);
      offCanvas.width = outW;
      offCanvas.height = outH;

      sendEnvelope("STREAM_START", {
        role: "PUBLISHER",
        codec: "JPEG",
        width: outW,
        height: outH,
        fps: 20,
        bitrateKbps: 3500,
        audio: false,
        displayMode: "MIRROR",
        sourceDeviceName: (state.localInfo && state.localInfo.deviceName) || "PC",
      });

      elBtnCastDesktopText.textContent = t("cast.stopCast");
      elBtnCastDesktop.classList.remove("btn-primary");
      elBtnCastDesktop.classList.add("btn-danger");
      setConnStatus("streaming", msg("正在投屏中", "Casting"));
      updateStagePairHintVisibility();
      toast(msg("已开始投射本机屏幕，手机 / 电视 / Quest 3 连接本机即可观看", "Desktop casting started; Phone / TV / Quest 3 can now connect and watch"));

      const track = stream.getVideoTracks()[0];
      if (track) {
        track.addEventListener("ended", () => stopDesktopCast(true));
      }

      const sendCanvasFrame = () => {
        if (!state.castingStream || state.castEncoding || !state.ws || state.ws.readyState !== WebSocket.OPEN) {
          return;
        }
        if (state.ws.bufferedAmount > 2 * 1024 * 1024) return;
        state.castEncoding = true;
        renderVideoSource(offCanvas, outW, outH, "CAST-JPEG");
        offCanvas.toBlob(
          (blob) => {
            if (!blob || !state.ws || state.ws.readyState !== WebSocket.OPEN) {
              state.castEncoding = false;
              return;
            }
            blob.arrayBuffer().then((ab) => {
              const packet = encodeQCF1Frame(new Uint8Array(ab), outW, outH, Math.floor(performance.now() * 1000));
              if (state.ws && state.ws.readyState === WebSocket.OPEN) {
                state.ws.send(packet);
              }
              state.castEncoding = false;
            }).catch(() => {
              state.castEncoding = false;
            });
          },
          "image/jpeg",
          0.72
        );
      };

      // Use MediaStreamTrackProcessor when available so PC screen cast stays ~20fps even in background tabs
      if (track && typeof window.MediaStreamTrackProcessor === "function") {
        try {
          const processor = new window.MediaStreamTrackProcessor({ track });
          const reader = processor.readable.getReader();
          state.castReader = reader;
          let lastSentMs = 0;
          (async () => {
            try {
              while (state.castingStream === stream) {
                const { value: frame, done } = await reader.read();
                if (done || !frame) break;
                const nowMs = performance.now();
                if (nowMs - lastSentMs >= 48 && !state.castEncoding && state.ws && state.ws.readyState === WebSocket.OPEN && state.ws.bufferedAmount <= 2 * 1024 * 1024) {
                  lastSentMs = nowMs;
                  try {
                    offCtx.drawImage(frame, 0, 0, outW, outH);
                    sendCanvasFrame();
                  } catch (_) {}
                }
                frame.close();
              }
            } catch (_) {}
          })();
          return;
        } catch (_) {
          // Fall back to Worker/interval ticker below
        }
      }

      const tickFallback = () => {
        if (!state.castingStream || state.castEncoding || !state.ws || state.ws.readyState !== WebSocket.OPEN) return;
        if (state.ws.bufferedAmount > 2 * 1024 * 1024) return;
        offCtx.drawImage(video, 0, 0, outW, outH);
        sendCanvasFrame();
      };

      try {
        const wBlob = new Blob(["setInterval(() => postMessage(1), 50);"], { type: "application/javascript" });
        const wUrl = URL.createObjectURL(wBlob);
        const worker = new Worker(wUrl);
        URL.revokeObjectURL(wUrl);
        worker.onmessage = tickFallback;
        state.castWorker = worker;
      } catch (_) {
        state.castTimer = setInterval(tickFallback, 50);
      }
    } catch (err) {
      toast(msg("已取消或未能启动屏幕共享：", "Screen sharing cancelled or failed: ") + (err && err.message ? err.message : err), true);
    }
  }

  function stopDesktopCast(showNotice = true) {
    if (state.castReader) {
      try { state.castReader.cancel(); } catch (_) {}
      state.castReader = null;
    }
    if (state.castWorker) {
      try { state.castWorker.terminate(); } catch (_) {}
      state.castWorker = null;
    }
    if (state.castTimer) {
      clearInterval(state.castTimer);
      state.castTimer = null;
    }
    if (state.castingStream) {
      state.castingStream.getTracks().forEach((t) => t.stop());
      state.castingStream = null;
    }
    state.castEncoding = false;
    if (state.ws && state.ws.readyState === WebSocket.OPEN) {
      sendEnvelope("STREAM_STOP", {});
      sendEnvelope("STREAM_START", { role: "VIEWER", codec: hasWebCodecs() ? "H264" : "JPEG" });
      setConnStatus("online", msg("已连接", "Connected"));
    } else {
      setConnStatus("idle", t("cast.disconnected"));
    }
    elBtnCastDesktopText.textContent = t("cast.castDesktop");
    elBtnCastDesktop.classList.remove("btn-danger");
    elBtnCastDesktop.classList.add("btn-primary");
    updateStagePairHintVisibility();
    if (showNotice) toast(msg("已停止投射本机屏幕", "Desktop casting stopped"));
  }

  function waitForWsAuth(timeoutMs) {
    return new Promise((resolve, reject) => {
      const start = Date.now();
      const check = () => {
        if (state.ws && state.ws.readyState === WebSocket.OPEN && state.authenticated) return resolve();
        if (Date.now() - start > timeoutMs) return reject(new Error(msg("设备认证超时", "Authentication timed out")));
        setTimeout(check, 50);
      };
      check();
    });
  }

  // ---- Canvas Remote Control Input (armed ONLY when 远程反控 toggle is ON) ----
  function mapCanvasEventToNorm(ev) {
    const rect = elCanvas.getBoundingClientRect();
    if (!rect.width || !rect.height) return { nx: 0, ny: 0 };
    const nx = Math.max(0, Math.min(1, (ev.clientX - rect.left) / rect.width));
    const ny = Math.max(0, Math.min(1, (ev.clientY - rect.top) / rect.height));
    return { nx, ny };
  }

  function mouseButtonName(btn) {
    if (btn === 2) return "RIGHT";
    if (btn === 1) return "MIDDLE";
    return "LEFT";
  }

  function canSendControl() {
    return state.targetControlReady && state.remoteControlOn && state.ws && state.ws.readyState === WebSocket.OPEN && !state.castingStream;
  }

  elCanvas.addEventListener("contextmenu", (ev) => ev.preventDefault());

  elCanvas.addEventListener("pointerdown", (ev) => {
    if (!state.targetControlReady && state.ws && state.ws.readyState === WebSocket.OPEN && !state.castingStream) {
      toastErrorThrottled("CONTROL_UNAVAILABLE", t("cast.controlUnavailable"));
      return;
    }
    if (!canSendControl()) return;
    elCanvas.setPointerCapture(ev.pointerId);
    state.pointerDown = true;
    const { nx, ny } = mapCanvasEventToNorm(ev);
    sendEnvelope("CONTROL_INPUT", {
      action: "POINTER_DOWN",
      nx,
      ny,
      button: mouseButtonName(ev.button),
    });
  });

  elCanvas.addEventListener("pointermove", (ev) => {
    if (!canSendControl() || !state.pointerDown) return;
    const now = performance.now();
    if (now - state.lastMoveSentMs < 28) return;
    state.lastMoveSentMs = now;
    const { nx, ny } = mapCanvasEventToNorm(ev);
    sendEnvelope("CONTROL_INPUT", {
      action: "POINTER_MOVE",
      nx,
      ny,
    });
  });

  elCanvas.addEventListener("pointerup", (ev) => {
    if (!canSendControl() || !state.pointerDown) return;
    state.pointerDown = false;
    const { nx, ny } = mapCanvasEventToNorm(ev);
    sendEnvelope("CONTROL_INPUT", {
      action: "POINTER_UP",
      nx,
      ny,
      button: mouseButtonName(ev.button),
    });
  });

  elCanvas.addEventListener("wheel", (ev) => {
    if (!canSendControl()) return;
    ev.preventDefault();
    const { nx, ny } = mapCanvasEventToNorm(ev);
    sendEnvelope("CONTROL_INPUT", {
      action: "SCROLL",
      nx,
      ny,
      deltaX: ev.deltaX,
      deltaY: -ev.deltaY,
    });
  }, { passive: false });

  // Quick nav keys
  document.querySelectorAll("[data-key]").forEach((btn) => {
    btn.addEventListener("click", () => {
      if (!state.targetControlReady) {
        toastErrorThrottled("CONTROL_UNAVAILABLE", t("cast.controlUnavailable"));
        return;
      }
      if (!state.ws || state.ws.readyState !== WebSocket.OPEN) {
        toast(msg("请先连接目标设备", "Connect to a target device first"), true);
        return;
      }
      sendEnvelope("CONTROL_INPUT", {
        action: "KEY_EVENT",
        keyCode: btn.getAttribute("data-key"),
      });
    });
  });

  // Remote Text Input
  $("textInputForm").addEventListener("submit", (ev) => {
    ev.preventDefault();
    const inputEl = $("remoteTextInput");
    const text = inputEl.value;
    if (!text) return;
    if (!state.targetControlReady) {
      toastErrorThrottled("CONTROL_UNAVAILABLE", t("cast.controlUnavailable"));
      return;
    }
    if (!state.ws || state.ws.readyState !== WebSocket.OPEN) {
      toast(msg("请先连接目标设备", "Connect to a target device first"), true);
      return;
    }
    sendEnvelope("CONTROL_INPUT", {
      action: "TEXT_INPUT",
      text,
    });
    inputEl.value = "";
  });

  // ---- Fallback Manual IP + Optional 6-Digit PIN Pairing Handler ----
  async function submitFallbackPairing() {
    const hostInputVal = elManualHost ? elManualHost.value.trim() : "";
    const fallbackHost = hostInputVal || (state.targetHttpBase !== window.location.origin ? state.targetHttpBase : "");
    const cleanHost = normalizeHostPort(fallbackHost);
    if (!cleanHost) {
      toast(msg("请输入对方设备的局域网 IP 地址", "Please enter the target device's LAN IP"), true);
      if (elManualHost) elManualHost.focus();
      return;
    }
    const pinEl = $("pinInput");
    const pin = pinEl ? pinEl.value.trim() : "";
    if (pin && !/^\d{6}$/.test(pin)) {
      toast(msg("配对码应为 6 位数字，或留空使用弹窗确认", "PIN must be 6 digits, or leave blank for one-tap approval"), true);
      if (pinEl) pinEl.focus();
      return;
    }
    const parsed = parseHostAndPort(cleanHost);
    await initiatePeerPairing({
      ip: parsed.ip,
      port: parsed.port,
      peerName: cleanHost,
      mode: pin ? "PIN" : "ONE_TAP",
      pin,
      wantControl: true,
    });
  }

  if ($("pairForm")) {
    $("pairForm").addEventListener("submit", (ev) => {
      ev.preventDefault();
      submitFallbackPairing();
    });
  }

  // ---- App Handoff, URL & Clipboard ----
  async function loadRemoteApps() {
    if (!state.token) {
      toast(msg("请先在「添加设备」中点击目标设备并完成一次确认", "Please connect and approve the device in Add Device first"), true);
      return;
    }
    try {
      const res = await fetch(`${state.targetHttpBase}/api/apps`, {
        headers: { "X-Cast-Token": state.token },
      });
      const data = await res.json();
      if (!res.ok) {
        toast(data.error || msg("获取远端应用列表失败", "Failed to load remote apps"), true);
        return;
      }
      const apps = Array.isArray(data.apps) ? data.apps : [];
      state.remoteApps = apps;
      renderApps(apps);
    } catch (err) {
      toast(msg("加载远端应用列表失败：", "Failed to load remote apps: ") + err.message, true);
    }
  }

  function safeAppIcon(icon, appName) {
    const fallback = (typeof appName === "string" && appName.trim())
      ? Array.from(appName.trim())[0].toUpperCase()
      : "A";
    if (typeof icon !== "string") return fallback;
    const trimmed = icon.trim();
    if (!trimmed || /[<>&"'`/\\]/.test(trimmed)) return fallback;
    const chars = Array.from(trimmed);
    if (chars.length === 0 || chars.length > 4) return fallback;
    return trimmed;
  }

  function renderApps(apps) {
    if (!Array.isArray(apps) || !apps.length) {
      setEmptyMessage(
        elAppsGrid,
        "empty-state-box",
        msg("远端设备暂未返回可流转的应用。", "No launchable apps returned by the remote device.")
      );
      return;
    }
    elAppsGrid.textContent = "";
    for (const app of apps) {
      const name = typeof app.appName === "string" ? app.appName : "";
      const btn = document.createElement("button");
      btn.className = "app-tile";
      btn.type = "button";
      btn.title = msg(`打开 ${name}`, `Open ${name}`);

      const iconSpan = document.createElement("span");
      iconSpan.className = "app-icon";
      iconSpan.textContent = safeAppIcon(app.icon, name);

      const nameSpan = document.createElement("span");
      nameSpan.className = "app-name";
      nameSpan.textContent = name;

      btn.append(iconSpan, nameSpan);
      btn.addEventListener("click", () => launchRemoteApp(app));
      elAppsGrid.appendChild(btn);
    }
  }

  function setHandoffDisplayMode(mode) {
    state.handoffDisplayMode = mode === "VIRTUAL_SINGLE_APP" ? "VIRTUAL_SINGLE_APP" : "MIRROR";
    elBtnModeMirror.classList.toggle("active", state.handoffDisplayMode === "MIRROR");
    elBtnModeVirtual.classList.toggle("active", state.handoffDisplayMode === "VIRTUAL_SINGLE_APP");
  }

  elBtnModeMirror.addEventListener("click", () => setHandoffDisplayMode("MIRROR"));
  elBtnModeVirtual.addEventListener("click", () => setHandoffDisplayMode("VIRTUAL_SINGLE_APP"));

  async function launchRemoteApp(app) {
    const payload = {
      packageName: app.packageName,
      appName: app.appName,
      autoStartCast: true,
      displayMode: state.handoffDisplayMode || "MIRROR",
    };
    if (state.ws && state.ws.readyState === WebSocket.OPEN) {
      sendEnvelope("HANDOFF_LAUNCH_APP", payload);
      toast(msg(`已在远端打开 ${app.appName}，正在切入投屏画面`, `Launched ${app.appName}; switching to live view`));
      switchTab("cast");
      return;
    }
    try {
      const res = await fetch(`${state.targetHttpBase}/api/handoff`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Cast-Token": state.token,
        },
        body: JSON.stringify({ type: "HANDOFF_LAUNCH_APP", payload }),
      });
      const data = await res.json();
      if (!res.ok || !data.ok) {
        toast(data.error || msg("打开远端应用失败", "Failed to launch remote app"), true);
      } else {
        if (data.requestedDisplayMode === "VIRTUAL_SINGLE_APP" && data.effectiveDisplayMode === "MIRROR") {
          toast(msg(`已在远端打开 ${app.appName}（目标设备已自动切换为全屏镜像）`, `Launched ${app.appName} (switched to full mirror)`));
        } else {
          toast(msg(`已在远端打开 ${app.appName}`, `Launched ${app.appName}`));
        }
        switchTab("cast");
      }
    } catch (err) {
      toast(msg("应用流转失败：", "App handoff failed: ") + err.message, true);
    }
  }

  // ---- LAN File & APK Fast Transfer ----
  function formatFileSize(bytes) {
    if (!Number.isFinite(bytes) || bytes < 0) return "0 B";
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
    return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
  }

  function uploadFileToTarget(file) {
    if (!file) return;
    if (state.uploadingFile) {
      toast(msg("已有文件正在传输中，请稍候", "Another file upload is in progress"), true);
      return;
    }
    const isRemoteTarget = state.targetHttpBase !== window.location.origin;
    if (isRemoteTarget && !state.token) {
      toast(msg("向远端设备发送文件前，请先在「添加设备」中点击目标设备并完成一次确认", "Please connect and approve the target device in Add Device before sending files"), true);
      return;
    }

    state.uploadingFile = true;
    elUploadProgressBox.classList.remove("hidden");
    elUploadFileName.textContent = file.name;
    elUploadProgressMeta.textContent = msg("0% · 计算速率...", "0% · Measuring...");
    elUploadProgressBar.style.width = "0%";

    const xhr = new XMLHttpRequest();
    const startTs = performance.now();
    xhr.open("POST", `${state.targetHttpBase}/api/files/upload`, true);
    xhr.setRequestHeader("X-File-Name", encodeURIComponent(file.name));
    const srcName = (state.localInfo && state.localInfo.deviceName) || "QuestLinkCast Console";
    xhr.setRequestHeader("X-Source-Device", encodeURIComponent(srcName));
    if (state.token) {
      xhr.setRequestHeader("X-Cast-Token", state.token);
    }

    xhr.upload.onprogress = (ev) => {
      if (!ev.lengthComputable) return;
      const pct = Math.min(100, Math.round((ev.loaded / Math.max(ev.total, 1)) * 100));
      const elapsedSec = Math.max(0.05, (performance.now() - startTs) / 1000);
      const speedMBs = ev.loaded / (1024 * 1024) / elapsedSec;
      elUploadProgressBar.style.width = `${pct}%`;
      elUploadProgressMeta.textContent = `${pct}% · ${speedMBs.toFixed(1)} MB/s`;
    };

    xhr.onload = () => {
      state.uploadingFile = false;
      let resp = null;
      try { resp = JSON.parse(xhr.responseText); } catch {}
      if (xhr.status >= 200 && xhr.status < 300 && resp && resp.ok) {
        elUploadProgressBar.style.width = "100%";
        elUploadProgressMeta.textContent = msg("100% · 发送完成", "100% · Complete");
        toast(msg(`文件发送成功：${file.name}`, `File sent: ${file.name}`));
        loadReceivedFiles(true);
        setTimeout(() => {
          if (!state.uploadingFile) elUploadProgressBox.classList.add("hidden");
        }, 1600);
      } else {
        elUploadProgressBox.classList.add("hidden");
        toast((resp && resp.error) || msg(`文件发送失败 (${xhr.status})`, `File upload failed (${xhr.status})`), true);
      }
    };

    xhr.onerror = () => {
      state.uploadingFile = false;
      elUploadProgressBox.classList.add("hidden");
      toast(msg("文件传输中断，请检查目标设备连接", "File transfer interrupted; check connection"), true);
    };

    xhr.send(file);
  }

  async function loadReceivedFiles(silent = false) {
    try {
      const headers = state.token ? { "X-Cast-Token": state.token } : {};
      const res = await fetch(`${state.targetHttpBase}/api/files`, { headers });
      const data = await res.json();
      if (!res.ok || !data.ok) {
        if (!silent) toast(data.error || msg("获取文件列表失败", "Failed to load files"), true);
        return;
      }
      const list = Array.isArray(data.files) ? data.files : [];
      state.receivedFiles = list;
      renderReceivedFiles(list);
    } catch (err) {
      if (!silent) toast(msg("获取文件列表失败：", "Failed to load files: ") + err.message, true);
    }
  }

  async function revealReceivedFile(fileID) {
    try {
      const res = await fetch("/api/admin/files/reveal", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ fileId: fileID }),
      });
      const data = await res.json();
      if (!res.ok || !data.ok) {
        toast(translateError("", data && data.error) || msg("打开文件夹失败", "Failed to reveal file"), true);
        return;
      }
      toast(msg("已在文件资源管理器中定位文件", "Revealed file in Explorer"));
    } catch (err) {
      toast(msg("打开文件夹失败：", "Failed to reveal file: ") + err.message, true);
    }
  }

  function buildReceivedFileRow(f, canReveal) {
    const row = document.createElement("div");
    row.className = "file-row";

    const info = document.createElement("div");
    info.className = "file-row-info";

    const nameWrap = document.createElement("div");
    nameWrap.className = "file-row-name";
    const nameSpan = document.createElement("span");
    nameSpan.className = "file-row-name-text";
    nameSpan.textContent = f.fileName;
    nameSpan.title = f.fileName;
    nameWrap.appendChild(nameSpan);
    if (f.isApk) {
      const apkBadge = document.createElement("span");
      apkBadge.className = "badge badge-quest";
      apkBadge.textContent = "APK";
      nameWrap.appendChild(apkBadge);
    }

    const meta = document.createElement("div");
    meta.className = "file-row-meta";
    const sizeSpan = document.createElement("span");
    sizeSpan.textContent = formatFileSize(f.sizeBytes);
    const srcSpan = document.createElement("span");
    srcSpan.textContent = msg(`来源：${f.sourceDevice || "局域网设备"}`, `From: ${f.sourceDevice || "LAN Device"}`);
    meta.append(sizeSpan, srcSpan);

    info.append(nameWrap, meta);

    if (f.savedPath) {
      const pathEl = document.createElement("div");
      pathEl.className = "file-row-path";
      pathEl.textContent = f.savedPath;
      pathEl.title = f.savedPath;
      info.appendChild(pathEl);
    }

    const actions = document.createElement("div");
    actions.className = "file-row-actions";

    if (canReveal) {
      const revealBtn = document.createElement("button");
      revealBtn.className = "btn btn-primary btn-xs";
      revealBtn.type = "button";
      revealBtn.textContent = msg("打开文件夹", "Reveal Folder");
      revealBtn.addEventListener("click", () => revealReceivedFile(f.fileId));
      actions.appendChild(revealBtn);
    }

    const dlBtn = document.createElement("button");
    dlBtn.className = "btn btn-soft btn-xs";
    dlBtn.type = "button";
    dlBtn.textContent = msg("下载", "Download");
    dlBtn.addEventListener("click", () => downloadReceivedFile(f.fileId, f.fileName));

    const delBtn = document.createElement("button");
    delBtn.className = "btn btn-xs btn-danger";
    delBtn.type = "button";
    delBtn.textContent = msg("删除", "Delete");
    delBtn.addEventListener("click", () => deleteReceivedFile(f.fileId, f.fileName));

    actions.append(dlBtn, delBtn);
    row.append(info, actions);
    return row;
  }

  function renderReceivedFiles(list) {
    const items = Array.isArray(list) ? list : [];
    const badgeText = msg(`${items.length} 项`, `${items.length}`);
    if (elFilesCountBadge) elFilesCountBadge.textContent = badgeText;
    if (elHomeFilesCountBadge) elHomeFilesCountBadge.textContent = badgeText;

    const canReveal = Boolean(state.localInfo && state.localInfo.isLocal && state.targetHttpBase === window.location.origin);
    const targets = [elFilesList, elHomeFilesList].filter(Boolean);
    for (const container of targets) {
      if (!items.length) {
        setEmptyMessage(container, "empty-state-box", t("handoff.filesEmpty"));
        continue;
      }
      container.textContent = "";
      for (const f of items) {
        container.appendChild(buildReceivedFileRow(f, canReveal));
      }
    }
  }

  async function downloadReceivedFile(fileID, fileName) {
    try {
      const headers = state.token ? { "X-Cast-Token": state.token } : {};
      const res = await fetch(`${state.targetHttpBase}/api/files/download?id=${encodeURIComponent(fileID)}`, {
        headers,
      });
      if (!res.ok) {
        let errText = msg(`下载文件失败 (${res.status})`, `Download failed (${res.status})`);
        try {
          const data = await res.json();
          if (data && data.error) errText = data.error;
        } catch {}
        toast(errText, true);
        return;
      }
      const blob = await res.blob();
      const blobUrl = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = blobUrl;
      a.download = fileName || "download";
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(blobUrl), 10000);
    } catch (err) {
      toast(msg("下载文件失败：", "Download failed: ") + err.message, true);
    }
  }

  async function deleteReceivedFile(fileID, fileName) {
    try {
      const headers = state.token ? { "X-Cast-Token": state.token } : {};
      const res = await fetch(`${state.targetHttpBase}/api/files?id=${encodeURIComponent(fileID)}`, {
        method: "DELETE",
        headers,
      });
      const data = await res.json();
      if (!res.ok || !data.ok) {
        toast(data.error || msg("删除文件失败", "Delete failed"), true);
        return;
      }
      toast(msg(`已删除：${fileName}`, `Deleted: ${fileName}`));
      loadReceivedFiles(true);
    } catch (err) {
      toast(msg("删除文件失败：", "Delete failed: ") + err.message, true);
    }
  }

  elBtnChooseFile.addEventListener("click", (ev) => {
    ev.stopPropagation();
    elFileUploadInput.click();
  });

  elFileDropZone.addEventListener("click", () => {
    elFileUploadInput.click();
  });

  elFileDropZone.addEventListener("keydown", (ev) => {
    if (ev.key === "Enter" || ev.key === " ") {
      ev.preventDefault();
      elFileUploadInput.click();
    }
  });

  elFileUploadInput.addEventListener("change", () => {
    const file = elFileUploadInput.files && elFileUploadInput.files[0];
    if (file) uploadFileToTarget(file);
    elFileUploadInput.value = "";
  });

  elFileDropZone.addEventListener("dragover", (ev) => {
    ev.preventDefault();
    elFileDropZone.classList.add("drag-over");
  });

  elFileDropZone.addEventListener("dragleave", () => {
    elFileDropZone.classList.remove("drag-over");
  });

  elFileDropZone.addEventListener("drop", (ev) => {
    ev.preventDefault();
    elFileDropZone.classList.remove("drag-over");
    const file = ev.dataTransfer && ev.dataTransfer.files && ev.dataTransfer.files[0];
    if (file) uploadFileToTarget(file);
  });

  elBtnRefreshFiles.addEventListener("click", () => loadReceivedFiles(false));
  if (elBtnHomeRefreshFiles) elBtnHomeRefreshFiles.addEventListener("click", () => loadReceivedFiles(false));
  if (elBtnHomeSendFile) elBtnHomeSendFile.addEventListener("click", () => switchTab("handoff"));

  $("urlHandoffForm").addEventListener("submit", async (ev) => {
    ev.preventDefault();
    const urlInput = $("handoffUrlInput");
    const targetUrl = urlInput.value.trim();
    if (!targetUrl) return;
    if (!state.token) {
      toast(msg("请先在「添加设备」中点击目标设备并完成一次确认", "Please connect and approve the device in Add Device first"), true);
      return;
    }
    const payload = { url: targetUrl, title: "QuestLinkCast URL Handoff" };
    if (state.ws && state.ws.readyState === WebSocket.OPEN) {
      sendEnvelope("HANDOFF_OPEN_URL", payload);
      urlInput.value = "";
      toast(msg("已发送链接至远端设备", "URL sent to remote device"));
      return;
    }
    try {
      const res = await fetch(`${state.targetHttpBase}/api/handoff`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Cast-Token": state.token,
        },
        body: JSON.stringify({ type: "HANDOFF_OPEN_URL", payload }),
      });
      const data = await res.json();
      if (!res.ok || !data.ok) toast(data.error || msg("打开链接失败", "Failed to open URL"), true);
      else {
        toast(msg("已在远端打开链接", "URL opened on remote device"));
        urlInput.value = "";
      }
    } catch (err) {
      toast(msg("链接流转失败：", "URL handoff failed: ") + err.message, true);
    }
  });

  $("btnPushClipboard").addEventListener("click", async () => {
    const text = elClipboardInput.value;
    if (!text) return;
    if (!state.token) {
      toast(msg("请先在「添加设备」中点击目标设备并完成一次确认", "Please connect and approve the device in Add Device first"), true);
      return;
    }
    const payload = {
      text,
      sourceDevice: (state.localInfo && state.localInfo.deviceName) || "QuestLinkCast Console",
    };
    if (state.ws && state.ws.readyState === WebSocket.OPEN) {
      sendEnvelope("HANDOFF_CLIPBOARD", payload);
      toast(msg("已推送剪贴板至远端设备", "Clipboard pushed to remote device"));
      return;
    }
    try {
      const res = await fetch(`${state.targetHttpBase}/api/handoff`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Cast-Token": state.token,
        },
        body: JSON.stringify({ type: "HANDOFF_CLIPBOARD", payload }),
      });
      const data = await res.json();
      if (!res.ok || !data.ok) toast(data.error || msg("同步剪贴板失败", "Clipboard sync failed"), true);
      else toast(msg("剪贴板同步成功", "Clipboard synced"));
    } catch (err) {
      toast(msg("剪贴板同步失败：", "Clipboard sync failed: ") + err.message, true);
    }
  });

  $("btnPullClipboard").addEventListener("click", async () => {
    try {
      const headers = state.token ? { "X-Cast-Token": state.token } : {};
      const res = await fetch(`${state.targetHttpBase}/api/clipboard`, { headers });
      const data = await res.json();
      if (!res.ok || !data.ok) {
        toast(data.error || msg("拉取远端剪贴板失败", "Failed to pull remote clipboard"), true);
        return;
      }
      elClipboardInput.value = data.text || "";
      toast(data.text ? msg("已拉取远端剪贴板内容", "Remote clipboard pulled") : msg("远端剪贴板为空", "Remote clipboard is empty"));
    } catch (err) {
      toast(msg("拉取失败：", "Pull failed: ") + err.message, true);
    }
  });

  $("btnCopyLocalClip").addEventListener("click", () => {
    if (!elClipboardInput.value) return;
    copyTextToClipboard(elClipboardInput.value, msg("已复制到本机剪贴板", "Copied to local clipboard"));
  });

  // ---- Local Admin Actions (Synced across Settings, Home & Control tab) ----
  async function setLocalControlEnabled(enabled, silent = false) {
    elToggleLocalControl.checked = enabled;
    elToggleLocalControlQuick.checked = enabled;
    try {
      const res = await fetch("/api/control/toggle", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ enabled }),
      });
      const data = await res.json();
      if (!res.ok || !data.ok) {
        elToggleLocalControl.checked = !enabled;
        elToggleLocalControlQuick.checked = !enabled;
        if (!silent) toast(data.error || msg("切换本机反控开关失败", "Failed to toggle local input control"), true);
        return false;
      }
      const next = Boolean(data.controlEnabled);
      if (state.localInfo) state.localInfo.controlEnabled = next;
      elToggleLocalControl.checked = next;
      elToggleLocalControlQuick.checked = next;
      updateLocalControlBadges(true, next);
      if (!silent) {
        toast(
          next
            ? msg("已允许远程键鼠控制本机电脑", "Remote mouse & keyboard control enabled")
            : msg("已安全关闭远程键鼠控制本机电脑", "Remote mouse & keyboard control disabled")
        );
      }
      return true;
    } catch {
      elToggleLocalControl.checked = !enabled;
      elToggleLocalControlQuick.checked = !enabled;
      if (!silent) toast(msg("无法连接本机星链投屏服务", "Cannot reach local QuestLinkCast service"), true);
      return false;
    }
  }

  elToggleLocalControl.addEventListener("change", () => setLocalControlEnabled(elToggleLocalControl.checked));
  elToggleLocalControlQuick.addEventListener("change", () => setLocalControlEnabled(elToggleLocalControlQuick.checked));

  // Prominent Emergency Stop Button on Screen Control page
  elBtnEmergencyStop.addEventListener("click", async () => {
    setRemoteControlMode(false, false);
    if (state.localInfo && state.localInfo.isLocal) {
      await setLocalControlEnabled(false, true);
    }
    disconnectWS(false);
    toast(msg("已急停：本机反控已关闭且所有连接已断开", "Emergency stop: local control disabled and connections closed"));
  });

  async function refreshLocalPin() {
    try {
      const res = await fetch("/api/pin/refresh", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: "{}",
      });
      const data = await res.json();
      if (res.ok && data.ok) {
        if (elModalLocalPinValue) elModalLocalPinValue.textContent = data.pin;
        toast(msg("已刷新本机 6 位配对码", "Local 6-digit PIN rotated"));
      } else {
        toast((data && data.error) || msg("刷新配对码失败", "Failed to rotate PIN"), true);
      }
    } catch {
      toast(msg("刷新配对码失败", "Failed to rotate PIN"), true);
    }
  }

  if (elBtnModalRefreshPin) elBtnModalRefreshPin.addEventListener("click", refreshLocalPin);
  if (elBtnRefreshSessions) {
    elBtnRefreshSessions.addEventListener("click", () => fetchAdminSessions(false));
  }
  if (elBtnRevokeAllSessions) {
    elBtnRevokeAllSessions.addEventListener("click", () => revokeAdminSession("", true));
  }

  $("btnCopyLocalUrl").addEventListener("click", copyLocalAccessUrl);
  $("btnCopyEmptyUrl").addEventListener("click", copyLocalAccessUrl);
  $("btnCopyStageUrl").addEventListener("click", () => {
    closeMoreMenu();
    copyLocalAccessUrl();
  });

  // ---- Home 「一键投屏」 Primary CTA ----
  elBtnHomeQuickCast.addEventListener("click", () => {
    if (state.castingStream) {
      stopDesktopCast(true);
      return;
    }
    const canShareLocal =
      Boolean(navigator.mediaDevices && navigator.mediaDevices.getDisplayMedia) &&
      (!state.localInfo || state.localInfo.isLocal);
    if (canShareLocal) {
      switchTab("cast");
      startDesktopCast();
    } else if (state.ws && state.ws.readyState === WebSocket.OPEN) {
      switchTab("cast");
    } else {
      openDeviceModal(false);
    }
  });

  // ---- Toolbar & Quick Connect Events ----
  function connectLocalHubAndView() {
    connectToHost(window.location.host, (state.localInfo && state.localInfo.deviceName) || t("common.localService"));
    closeDeviceModal();
    if (state.activeTab !== "handoff") {
      switchTab("cast");
    }
  }

  function manualConnectFromInput(inputEl) {
    const val = inputEl.value;
    if (!normalizeHostPort(val)) {
      toast(msg("请输入有效的局域网地址", "Please enter a valid LAN address"), true);
      return;
    }
    connectToHost(val, val);
    closeDeviceModal();
    if (state.activeTab !== "handoff") {
      switchTab("cast");
    }
  }

  $("btnRefreshPeers").addEventListener("click", () => {
    fetchPeers();
    toast(t("common.searchingPeers"));
  });
  $("btnControlRefreshPeers").addEventListener("click", () => {
    fetchPeers();
    toast(t("common.searchingPeers"));
  });
  $("btnConnectLocalHub").addEventListener("click", connectLocalHubAndView);
  $("btnPlaceholderConnectLocal").addEventListener("click", connectLocalHubAndView);
  $("btnSettingsConnectHub").addEventListener("click", connectLocalHubAndView);

  if ($("btnManualConnect")) {
    $("btnManualConnect").addEventListener("click", () => manualConnectFromInput(elManualHost));
  }
  if (elManualHost) {
    elManualHost.addEventListener("keydown", (ev) => {
      if (ev.key === "Enter") {
        ev.preventDefault();
        submitFallbackPairing();
      }
    });
  }

  $("btnSettingsManualConnect").addEventListener("click", () => manualConnectFromInput(elSettingsManualHost));
  elSettingsManualHost.addEventListener("keydown", (ev) => {
    if (ev.key === "Enter") manualConnectFromInput(elSettingsManualHost);
  });

  elBtnDisconnect.addEventListener("click", () => {
    closeMoreMenu();
    disconnectWS(true);
  });
  elBtnToggleAudio.addEventListener("click", toggleAudioPlayback);
  $("btnLoadApps").addEventListener("click", loadRemoteApps);

  $("btnRequestKeyframe").addEventListener("click", () => {
    closeMoreMenu();
    if (sendEnvelope("REQUEST_KEYFRAME", {})) toast(msg("已请求刷新画面", "Keyframe requested"));
    else toast(msg("尚未连接设备", "Not connected to a device"), true);
  });

  $("btnRotate").addEventListener("click", () => {
    closeMoreMenu();
    state.rotationQuarter = (state.rotationQuarter + 1) % 4;
    toast(msg(`画面已旋转 ${state.rotationQuarter * 90}°`, `Rotated ${state.rotationQuarter * 90}°`));
  });

  $("btnFullscreen").addEventListener("click", () => {
    if (!document.fullscreenElement) {
      elStageContainer.requestFullscreen?.().catch(() => {});
    } else {
      document.exitFullscreen?.().catch(() => {});
    }
  });

  const handleCastToggle = () => {
    if (state.castingStream) stopDesktopCast(true);
    else startDesktopCast();
  };
  elBtnCastDesktop.addEventListener("click", handleCastToggle);
  $("btnPlaceholderCastDesktop").addEventListener("click", handleCastToggle);
  if (elBtnWaitingCastToPeer) elBtnWaitingCastToPeer.addEventListener("click", handleCastToggle);

  // =========================================================================
  // Persistent Settings, Trusted Devices, Update Card, Logs, About & Onboarding
  // =========================================================================
  async function fetchAdminSettings() {
    if (!state.localInfo || !state.localInfo.isLocal) return;
    try {
      const res = await fetch("/api/admin/settings");
      if (!res.ok) return;
      const data = await res.json();
      if (!data.ok || !data.settings) return;
      const st = data.settings;
      state.settings = st;

      if (elPrefDeviceName && document.activeElement !== elPrefDeviceName) {
        elPrefDeviceName.value = st.deviceName || "";
      }
      if (elPrefQuality) elPrefQuality.value = st.qualityPreset || "1080P_30";
      if (elPrefDownloadsDir && document.activeElement !== elPrefDownloadsDir) {
        elPrefDownloadsDir.value = st.downloadsDir || "";
      }
      if (elPrefCodec) elPrefCodec.value = st.codecMode || "H264";
      if (elPrefAutoReconnect) elPrefAutoReconnect.checked = Boolean(st.autoReconnect);
      if (elPrefBackgroundResident) elPrefBackgroundResident.checked = Boolean(st.backgroundResident);
      if (elPrefAutoStart) elPrefAutoStart.checked = Boolean(st.autoStart);
      if (elPrefUpdateUrl && document.activeElement !== elPrefUpdateUrl) {
        elPrefUpdateUrl.value = st.updateManifestUrl || "";
      }
      if (st.language && st.language !== state.lang) {
        applyLanguage(st.language, false);
      }
      if (!st.onboardingCompleted && !state.onboardingPrompted) {
        state.onboardingPrompted = true;
        openOnboardingModal();
      }
    } catch {
      // ignore
    }
  }

  async function savePreferences() {
    if (!state.localInfo || !state.localInfo.isLocal) return;
    const payload = {
      deviceName: elPrefDeviceName ? elPrefDeviceName.value.trim() : "",
      qualityPreset: elPrefQuality ? elPrefQuality.value : "1080P_30",
      downloadsDir: elPrefDownloadsDir ? elPrefDownloadsDir.value.trim() : "",
      codecMode: elPrefCodec ? elPrefCodec.value : "H264",
      autoReconnect: elPrefAutoReconnect ? elPrefAutoReconnect.checked : true,
      backgroundResident: elPrefBackgroundResident ? elPrefBackgroundResident.checked : true,
      autoStart: elPrefAutoStart ? elPrefAutoStart.checked : false,
      language: state.lang,
      updateManifestUrl: elPrefUpdateUrl ? elPrefUpdateUrl.value.trim() : "",
    };
    try {
      const res = await fetch("/api/admin/settings", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      });
      const data = await res.json();
      if (!res.ok || !data.ok) {
        toast((data && data.error) || msg("保存偏好设置失败", "Failed to save preferences"), true);
        return;
      }
      state.settings = data.settings;
      if (data.settings && data.settings.deviceName) {
        elLocalName.textContent = data.settings.deviceName;
      }
      if (data.autoStartWarning) {
        toast(msg(`已保存（自启提示：${data.autoStartWarning}）`, `Saved (Auto-Start notice: ${data.autoStartWarning})`));
      } else {
        toast(msg("偏好设置已保存并立即生效", "Preferences saved"));
      }
      fetchLocalInfo();
    } catch {
      toast(msg("保存偏好请求失败", "Request failed while saving preferences"), true);
    }
  }

  async function fetchTrustedDevices(silent = true) {
    if (!state.localInfo || !state.localInfo.isLocal) return;
    try {
      const res = await fetch("/api/admin/devices");
      if (!res.ok) return;
      const data = await res.json();
      const list = Array.isArray(data.devices) ? data.devices : [];
      state.trustedDevices = list;
      state.trustedCount = typeof data.trustedCount === "number" ? data.trustedCount : list.length;
      state.onlineTrustedCount = typeof data.onlineCount === "number"
        ? data.onlineCount
        : list.filter((d) => Boolean(d.online)).length;
      renderTrustedDevices(list);
      renderPeers(state.peers);
      refreshStatusIndicators();
    } catch {
      if (!silent) toast(msg("获取信任设备列表失败", "Failed to load trusted devices"), true);
    }
  }

  function renderTrustedDevices(devices) {
    if (!elTrustedDevicesList || !elTrustedDevicesCountBadge) return;
    const list = Array.isArray(devices) ? devices : [];
    const totalCount = typeof state.trustedCount === "number" ? state.trustedCount : list.length;
    const onlineCount = typeof state.onlineTrustedCount === "number"
      ? state.onlineTrustedCount
      : list.filter((d) => Boolean(d.online)).length;
    elTrustedDevicesCountBadge.textContent = msg(
      `已信任 ${totalCount} 台 · 在线 ${onlineCount} 台`,
      `${totalCount} Trusted · ${onlineCount} Online`
    );
    if (!list.length) {
      setEmptyMessage(elTrustedDevicesList, "empty-hint", t("settings.noTrusted"));
      return;
    }
    elTrustedDevicesList.textContent = "";
    for (const d of list) {
      const row = document.createElement("div");
      row.className = "session-row";

      const info = document.createElement("div");
      info.className = "session-info";

      const nameEl = document.createElement("div");
      nameEl.className = "session-name";
      const dot = document.createElement("span");
      dot.className = d.online ? "peer-online-dot" : "peer-offline-dot";
      nameEl.appendChild(dot);

      const meta = deviceBadgeMeta(d.deviceType);
      const displayName = d.customName || d.displayName || d.originalName || d.deviceId;
      const titleSpan = document.createElement("span");
      titleSpan.textContent = displayName;
      nameEl.appendChild(titleSpan);

      const typeBadge = document.createElement("span");
      typeBadge.className = `badge ${meta.cls}`;
      typeBadge.textContent = meta.label;
      nameEl.appendChild(typeBadge);

      const statusBadge = document.createElement("span");
      statusBadge.className = d.online ? "badge badge-ok" : "badge badge-muted";
      statusBadge.textContent = d.connected
        ? msg("已连接", "Connected")
        : (d.online ? msg("在线", "Online") : msg("离线", "Offline"));
      nameEl.appendChild(statusBadge);

      if (d.allowControl) {
        const ctrlBadge = document.createElement("span");
        ctrlBadge.className = "badge badge-lavender";
        ctrlBadge.textContent = msg("含反控", "Control");
        nameEl.appendChild(ctrlBadge);
      }

      const sub = document.createElement("div");
      sub.className = "session-meta";
      const ipSpan = document.createElement("span");
      ipSpan.textContent = `IP: ${d.lastIp || "--"}`;
      const fpSpan = document.createElement("span");
      fpSpan.textContent = `${msg("指纹", "FP")}: ${d.fingerprint || "--"}`;
      sub.append(ipSpan, fpSpan);
      info.append(nameEl, sub);

      const actions = document.createElement("div");
      actions.className = "trusted-row-actions";

      if (d.online && d.lastIp) {
        const connBtn = document.createElement("button");
        connBtn.className = "btn btn-xs btn-primary";
        connBtn.type = "button";
        connBtn.textContent = t("common.connect");
        connBtn.addEventListener("click", () => {
          const hp = `${d.lastIp}:${d.httpPort || 18765}`;
          connectToHost(hp, displayName, "VIEWER", false, {
            deviceId: d.deviceId,
            initiateIfUnpaired: !d.canDirectConnect,
            peerType: d.deviceType || "PHONE",
          });
          switchTab("cast");
        });
        actions.appendChild(connBtn);
      }

      const renameBtn = document.createElement("button");
      renameBtn.className = "btn btn-xs btn-soft";
      renameBtn.type = "button";
      renameBtn.textContent = t("action.rename");
      renameBtn.addEventListener("click", () => renameTrustedDevicePrompt(d));

      const untrustBtn = document.createElement("button");
      untrustBtn.className = "btn btn-xs btn-danger";
      untrustBtn.type = "button";
      untrustBtn.textContent = t("action.untrust");
      untrustBtn.addEventListener("click", () => untrustDevice(d.deviceId));

      actions.append(renameBtn, untrustBtn);
      row.append(info, actions);
      elTrustedDevicesList.appendChild(row);
    }
  }

  async function renameTrustedDevicePrompt(device) {
    const promptText = msg(
      `请输入「${device.originalName || device.deviceId}」的新备注名：`,
      `Enter custom name for ${device.originalName || device.deviceId}:`
    );
    const nextName = window.prompt(promptText, device.customName || device.originalName || "");
    if (nextName === null) return;
    try {
      const res = await fetch("/api/admin/devices/rename", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ deviceId: device.deviceId, customName: nextName.trim() }),
      });
      const data = await res.json();
      if (!res.ok || !data.ok) {
        toast((data && data.error) || msg("改名失败", "Rename failed"), true);
        return;
      }
      toast(msg("设备已改名", "Device renamed"));
      fetchTrustedDevices(true);
      fetchAdminSessions(true);
    } catch {
      toast(msg("改名请求失败", "Rename request failed"), true);
    }
  }

  async function untrustDevice(deviceId) {
    try {
      const res = await fetch("/api/admin/devices/untrust", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ deviceId }),
      });
      const data = await res.json();
      if (!res.ok || !data.ok) {
        toast((data && data.error) || msg("取消信任失败", "Untrust failed"), true);
        return;
      }
      toast(msg("已取消信任并断开该设备的活跃连接", "Device untrusted & active sessions disconnected"));
      fetchTrustedDevices(true);
      fetchAdminSessions(true);
    } catch {
      toast(msg("取消信任请求失败", "Untrust request failed"), true);
    }
  }

  function renderUpdateResult() {
    if (!elUpdateResultBox) return;
    if (state.lastUpdateError) {
      elUpdateResultBox.classList.remove("hidden");
      if (elUpdateStatusTitle) elUpdateStatusTitle.textContent = msg("检查更新失败", "Update Check Failed");
      if (elUpdateStatusDesc) elUpdateStatusDesc.textContent = state.lastUpdateError;
      if (elUpdateReleaseNotes) elUpdateReleaseNotes.classList.add("hidden");
      if (elUpdateSha256Wrap) elUpdateSha256Wrap.classList.add("hidden");
      if (elBtnDownloadUpdate) elBtnDownloadUpdate.classList.add("hidden");
      return;
    }
    const data = state.lastUpdateResult;
    if (!data) return;
    elUpdateResultBox.classList.remove("hidden");

    if (data.updateAvailable && data.latest) {
      if (elUpdateStatusTitle) {
        elUpdateStatusTitle.textContent = msg(
          `发现新版本 v${data.latest.versionName} (Build ${data.latest.buildNumber})`,
          `New version v${data.latest.versionName} (Build ${data.latest.buildNumber})`
        );
      }
      if (elUpdateStatusDesc) {
        elUpdateStatusDesc.textContent = data.mandatory
          ? msg("建议立即下载安装此重要更新。", "Recommended mandatory update available.")
          : msg("检测到新版本，可点击右侧按钮下载并用 SHA-256 校验完整性。", "A newer version is ready. Download and verify integrity with SHA-256.");
      }
      if (elUpdateReleaseNotes) {
        elUpdateReleaseNotes.textContent = data.releaseNotes || "";
        elUpdateReleaseNotes.classList.toggle("hidden", !data.releaseNotes);
      }
      if (elUpdateSha256Wrap && elUpdateSha256Code) {
        elUpdateSha256Code.textContent = data.sha256 || "--";
        elUpdateSha256Wrap.classList.toggle("hidden", !data.sha256);
      }
      if (elBtnDownloadUpdate && isSafeExternalUrl(data.downloadUrl)) {
        elBtnDownloadUpdate.dataset.downloadUrl = data.downloadUrl;
        elBtnDownloadUpdate.classList.remove("hidden");
      } else if (elBtnDownloadUpdate) {
        delete elBtnDownloadUpdate.dataset.downloadUrl;
        elBtnDownloadUpdate.classList.add("hidden");
      }
    } else {
      if (elUpdateStatusTitle) {
        elUpdateStatusTitle.textContent = data.configured
          ? msg("当前已是最新版本", "Up to Date")
          : msg("未配置更新源", "Update Feed Not Configured");
      }
      if (elUpdateStatusDesc) {
        if (!data.configured) {
          elUpdateStatusDesc.textContent = msg(
            "可在下方「高级设置」中填写 HTTPS version.json 地址并保存。",
            "Configure an HTTPS version.json URL in Advanced Settings below."
          );
        } else {
          elUpdateStatusDesc.textContent = msg(
            `当前版本 v${data.currentVersion} (Build ${data.currentBuild}) 已是最新。`,
            `Current version v${data.currentVersion} (Build ${data.currentBuild}) is up to date.`
          );
        }
      }
      if (elUpdateReleaseNotes) elUpdateReleaseNotes.classList.add("hidden");
      if (elUpdateSha256Wrap) elUpdateSha256Wrap.classList.add("hidden");
      if (elBtnDownloadUpdate) elBtnDownloadUpdate.classList.add("hidden");
    }
  }

  async function checkUpdates() {
    if (!state.localInfo || !state.localInfo.isLocal) {
      toast(msg("检查更新仅在本机电脑浏览器可用", "Update check is only available on the local PC console"), true);
      return;
    }
    if (elBtnCheckUpdate) elBtnCheckUpdate.disabled = true;
    try {
      // Security: never pass arbitrary ?url= query overrides; backend reads only persisted settings.
      const res = await fetch("/api/admin/update/check");
      const data = await res.json();
      if (!res.ok || !data.ok) {
        state.lastUpdateResult = null;
        state.lastUpdateError = (data && data.error) || "HTTP error";
        renderUpdateResult();
        return;
      }
      state.lastUpdateError = "";
      state.lastUpdateResult = data;
      renderUpdateResult();
    } catch (err) {
      toast(msg("检查更新出错：", "Update check error: ") + err.message, true);
    } finally {
      if (elBtnCheckUpdate) elBtnCheckUpdate.disabled = false;
    }
  }

  async function exportDiagnosticLogs() {
    if (!state.localInfo || !state.localInfo.isLocal) {
      toast(msg("导出诊断日志仅在本机电脑浏览器可用", "Log export is only available on the local PC console"), true);
      return;
    }
    try {
      const res = await fetch("/api/admin/logs/export");
      if (!res.ok) {
        toast(msg("导出日志失败", "Failed to export logs"), true);
        return;
      }
      const blob = await res.blob();
      const blobUrl = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = blobUrl;
      a.download = "questcast-desktop-logs.txt";
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(blobUrl), 10000);
      toast(msg("已导出脱敏本地诊断日志", "Redacted diagnostic log exported"));
    } catch (err) {
      toast(msg("导出失败：", "Export failed: ") + err.message, true);
    }
  }

  async function fetchAdminSystemInfo() {
    if (!state.localInfo || !state.localInfo.isLocal) return;
    try {
      const res = await fetch("/api/admin/system");
      if (!res.ok) return;
      const data = await res.json();
      if (!data.ok || !data.system) return;
      state.systemInfo = data.system;
      const fwText = data.system.firewallScript || "";
      if (fwText) {
        if (elSettingsFirewallCmd) elSettingsFirewallCmd.textContent = fwText;
        if (elOnboardingFirewallCmd) elOnboardingFirewallCmd.textContent = fwText;
      }
    } catch {
      // ignore
    }
  }

  function renderAboutInfo() {
    const data = state.aboutInfo;
    if (!data) return;
    if (elAboutBuildBadge) elAboutBuildBadge.textContent = `v${data.version || "1.0.0"}`;
    if (elAboutVersionText) {
      elAboutVersionText.textContent = `v${data.version || "1.0.0"} (Build ${data.buildNumber || "100"} · ${data.commit || "dev"} · ${data.license || "MIT"})`;
    }
    if (elAboutPrivacyText) {
      elAboutPrivacyText.textContent = msg(
        data.privacyPolicy || "星链投屏所有画面流、音频、剪贴板与文件快传均仅在本地局域网点对点直连传输，不上传任何用户数据至云端。",
        "All video streams, audio, clipboard, and LAN file transfers stay strictly on your local network. Zero cloud relay or user tracking; exported diagnostic logs are automatically redacted."
      );
    }
    if (elAboutNoticesList && Array.isArray(data.openSourceNotices)) {
      elAboutNoticesList.textContent = "";
      const ul = document.createElement("ul");
      ul.className = "about-list-ul";
      for (const item of data.openSourceNotices) {
        const li = document.createElement("li");
        li.textContent = `${item.name} (${item.license}) — ${item.note}`;
        ul.appendChild(li);
      }
      elAboutNoticesList.appendChild(ul);
    }
    if (elAboutFeedbackList) {
      elAboutFeedbackList.textContent = "";
      const ul = document.createElement("ul");
      ul.className = "about-list-ul";
      const liMain = document.createElement("li");
      liMain.textContent = msg(
        data.feedbackText || "导出本地日志后发给开发者",
        "Export local logs and send to the developer"
      );
      ul.appendChild(liMain);
      if (data.feedbackUrl && isSafeExternalUrl(data.feedbackUrl)) {
        const liLink = document.createElement("li");
        const a = document.createElement("a");
        a.href = data.feedbackUrl;
        a.target = "_blank";
        a.rel = "noopener noreferrer";
        a.textContent = data.feedbackUrl;
        liLink.appendChild(a);
        ul.appendChild(liLink);
      }
      elAboutFeedbackList.appendChild(ul);
    }
  }

  async function fetchAboutInfo() {
    try {
      const res = await fetch("/api/about");
      if (!res.ok) return;
      const data = await res.json();
      if (!data.ok) return;
      state.aboutInfo = data;
      renderAboutInfo();
    } catch {
      // ignore
    }
  }

  function openOnboardingModal() {
    if (elOnboardingModal) elOnboardingModal.classList.remove("hidden");
  }

  function closeOnboardingModal(markDone = false) {
    if (elOnboardingModal) elOnboardingModal.classList.add("hidden");
    if (markDone) {
      try { localStorage.setItem("questcast_onboarding_done", "1"); } catch {}
      if (state.localInfo && state.localInfo.isLocal) {
        fetch("/api/admin/settings", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ onboardingCompleted: true }),
        }).then(() => {
          if (state.settings) state.settings.onboardingCompleted = true;
        }).catch(() => {});
      }
    }
  }

  if (elBtnLangZh) elBtnLangZh.addEventListener("click", () => applyLanguage("zh", true));
  if (elBtnLangEn) elBtnLangEn.addEventListener("click", () => applyLanguage("en", true));
  if (elBtnSavePreferences) elBtnSavePreferences.addEventListener("click", savePreferences);
  if (elBtnSaveAdvancedPrefs) elBtnSaveAdvancedPrefs.addEventListener("click", savePreferences);
  if (elBtnRefreshTrustedDevices) elBtnRefreshTrustedDevices.addEventListener("click", () => fetchTrustedDevices(false));
  if (elBtnCheckUpdate) elBtnCheckUpdate.addEventListener("click", checkUpdates);
  if (elBtnDownloadUpdate) {
    elBtnDownloadUpdate.addEventListener("click", () => {
      const url = elBtnDownloadUpdate.dataset.downloadUrl || "";
      if (!isSafeExternalUrl(url)) {
        toast(msg("下载地址无效或非 HTTPS 链接", "Invalid or non-HTTPS download URL"), true);
        return;
      }
      window.open(url, "_blank", "noopener,noreferrer");
    });
  }
  if (elBtnCopyUpdateSha256) {
    elBtnCopyUpdateSha256.addEventListener("click", () => {
      const sha = elUpdateSha256Code ? elUpdateSha256Code.textContent.trim() : "";
      if (!sha || sha === "--") return;
      copyTextToClipboard(sha, msg("已复制 SHA-256 校验值", "SHA-256 checksum copied"));
    });
  }
  if (elBtnExportLogs) elBtnExportLogs.addEventListener("click", exportDiagnosticLogs);
  if (elBtnReopenOnboarding) elBtnReopenOnboarding.addEventListener("click", openOnboardingModal);
  if (elBtnCopyFirewallCmd) {
    elBtnCopyFirewallCmd.addEventListener("click", () => {
      const text = elSettingsFirewallCmd ? elSettingsFirewallCmd.textContent : "";
      copyTextToClipboard(text, msg("已复制 Windows 防火墙放行命令", "Firewall commands copied"));
    });
  }
  if (elBtnCopyOnboardingFw) {
    elBtnCopyOnboardingFw.addEventListener("click", () => {
      const text = elOnboardingFirewallCmd ? elOnboardingFirewallCmd.textContent : "";
      copyTextToClipboard(text, msg("已复制 Windows 防火墙放行命令", "Firewall commands copied"));
    });
  }
  if (elBtnCloseOnboarding) elBtnCloseOnboarding.addEventListener("click", () => closeOnboardingModal(false));
  if (elBtnCompleteOnboarding) elBtnCompleteOnboarding.addEventListener("click", () => closeOnboardingModal(true));
  if (elOnboardingModal) {
    elOnboardingModal.addEventListener("click", (ev) => {
      if (ev.target === elOnboardingModal) closeOnboardingModal(false);
    });
  }

  // ---- Boot ----
  try {
    const savedLang = localStorage.getItem("questcast_lang");
    if (savedLang === "en" || savedLang === "zh") {
      applyLanguage(savedLang, false);
    }
  } catch {}
  updateCapabilitiesUI();
  updateAudioButtonUI();
  elStageLocalUrl.textContent = window.location.origin;
  renderQrCodeSvg(elStageQrBox, window.location.origin);
  state.token = loadSavedToken(state.targetHttpBase);
  if (state.token) {
    updateAuthUI(true);
  }
  refreshStatusIndicators();
  fetchLocalInfo();
  fetchAboutInfo();
  fetchPeers();
  loadReceivedFiles(true);
  setInterval(() => {
    fetchPeers();
    fetchTrustedDevices(true);
  }, 3000);
  setInterval(fetchLocalInfo, 10000);
  setInterval(pollPendingPairings, 2000);
  setInterval(emitViewerMetrics, 2000);
})();
