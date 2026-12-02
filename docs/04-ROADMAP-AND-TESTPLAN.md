# 04. 开发里程碑与验收测试方案 —— QuestLinkCast

## 1. 阶段里程碑

### Milestone 1（MVP 完整可运行基线 —— 本轮交付）
- **文档与仓库初始化**：完成 PRD、架构、协议规范、测试方案并建立干净 Git 历史。
- **Android 统一端（`android-app/`）**：
  - 协议层（JSON 模型 + 24 字节 `QCF1` 帧编解码 + 归一化坐标变换 + PIN 配对鉴权）及完整 JVM 单元测试；
  - UDP 18766 局域网设备自动发现与心跳淘汰机制；
  - `MediaProjection` + `MediaCodec` H.264/JPEG 双通道屏幕推流前台服务 + 原生硬件解码观看界面；
  - 内置 HTTP + WebSocket 服务端（含零安装 Web 控制台）；
  - 标准 Android `AccessibilityService` 远程手势与按键反控（带授权开关与急停保护）；
  - 应用流转模块（已装 App 列表、远程拉起并自动串流、URL 打开、双向剪贴板）；
  - 自适应 Quest / 手机 / Android TV UI，成功编译 `app-debug.apk` 并通过全部单测。
- **Go 桌面伴侣 + 通用 Web 控制台（`desktop-agent/`）**：
  - 与 Android 端字节对齐的协议层与 UDP 18766 局域网发现服务；
  - HTTP + WebSocket 中继/信令/状态服务端，支持多客户端接入与双向画面推拉；
  - Windows 原生 `SendInput` 键鼠反控实现（默认安全关闭、可一键开关）；
  - 现代化暗黑毛玻璃 Web 控制台（支持 WebCodecs H.264 + JPEG 兼容观看、PC 浏览器 `getDisplayMedia()` 推屏给 Quest/手机/电视、鼠标/触控反控、远程应用流转、URL/剪贴板互传）；
  - 通过完整 `go test ./...` 与 Windows 可执行文件 `questcast-desktop.exe` 编译。

### Milestone 2（深度体验升级 —— 当前推进）
- **实时音频同步推流与播放（`QCF1` `PCM_S16LE` 48kHz Stereo）**：
  - Android 发送端接入 `AudioPlaybackCapture` + `AudioRecord` 20ms 低延迟系统内录音频推流；
  - Android 接收端新增低延迟 `AudioTrack` 实时播放 + 静音控制；
  - Web 控制台接入 Web Audio API 低延迟 PCM 播放与一键静音开关。
- **局域网大文件 / APK 快传与一键安装流转**：
  - Android 与 Go 双端实现流式分块上传（`POST /api/files/upload`）、SHA-256 校验、Range 断点下载、列表查询与清理；
  - Android 端接入 `FileProvider` 一键拉起系统安装器安装接收到的 APK；
  - Web 控制台与 Android「应用流转」页新增拖拽/选择文件快传进度条与已收文件管理。
- **网络自适应码率（ABR）与低延迟健康监控**：
  - `STREAM_METRICS` / `STREAM_ADJUST` 实时监控丢帧、队列深度与 RTT；
  - Android `ScreenCaptureService` 动态调节硬件编码器码率（`PARAMETER_KEY_VIDEO_BITRATE`）保低延迟流畅。
- **单应用虚拟屏流转策略（`VIRTUAL_SINGLE_APP`）**：
  - Android 接入 `VirtualDisplayLaunchPolicy` 与 Shizuku 独立虚拟屏（支持将单个应用独立启动并串流到远端设备，手机主屏不受影响；未开启 Shizuku 时优雅降级为 `MIRROR`）。

---

## 2. 自动化验证清单

| 模块 | 验证命令 | 通过标准 |
| :--- | :--- | :--- |
| Go 协议、发现、服务端、流转单测 | `cd desktop-agent && go test -v ./...` | 全部用例 100% PASS，无竞态/异常 |
| Go Windows 可执行文件编译 | `cd desktop-agent && go build -o bin/questcast-desktop.exe ./cmd/questcast-desktop` | 成功生成零依赖 `.exe` |
| Android 协议、发现、配对、坐标、流转单测 | `cd android-app && .\gradlew.bat testDebugUnitTest` | 全部用例 100% PASS |
| Android APK 编译构建 | `cd android-app && .\gradlew.bat assembleDebug` | 成功产出 `app-debug.apk` |
| 跨端协议一致性检查 | 比对 `QCF1` 24 字节帧头向量、端口 `18765/18766`、JSON 消息类型与字段名 | Android / Go / Web JS 三端完全一致 |

---

## 3. 真机联调步骤（供用户实机体验）

1. **电脑端启动**：运行 `desktop-agent\bin\questcast-desktop.exe`（如需允许 Quest/手机反控电脑，加参数 `--allow-control` 或在控制台界面开启）。
2. **头显 / 手机 / 电视安装**：安装 `android-app\app\build\outputs\apk\debug\app-debug.apk`。
3. **Quest 投电视 / 电脑 / 手机**：
   - 在 Quest 打开 QuestLinkCast，点击「开始投屏」，手机/电视/电脑端会自动在设备列表看到 Quest，点一下即可看画面；
   - 也可直接在电视或电脑浏览器打开 Quest 屏幕上显示的 `http://<Quest局域网IP>:18765` 零安装观看。
4. **反控与应用流转**：
   - 在被控端开启「允许远程控制」并按指引开启无障碍服务；
   - 在控制端输入被控端显示的 6 位 PIN 码完成配对，即可点击画面反控、远程输入中文、或在「应用流转」面板直接拉起对方已装应用。
