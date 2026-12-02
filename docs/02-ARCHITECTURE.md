# 02. 系统总体架构设计 —— QuestLinkCast

## 1. 设计原则

1. **一包覆盖三端（Android 统一端）**：Quest / Android 手机 / Android TV 共用一套 Kotlin 代码与单个 APK，通过运行时设备形态检测（`DeviceProfileDetector`）自动切换横屏空间布局、手机竖屏布局与 TV 遥控器焦点导航。
2. **零安装即开即用**：发送端与桌面伴侣均内置轻量 HTTP + WebSocket 服务及现代单页 Web 控制台，任何带浏览器的电视、电脑、iPhone 打开网页即可观看、反向推流、反控与流转。
3. **原生桌面伴侣增强**：提供 Go 编写的单文件零依赖桌面程序（`desktop-agent`），补齐浏览器无法实现的 Windows 原生全局键鼠反控（`SendInput`）、局域网广播发现、本机 URL/应用拉起与剪贴板同步。
4. **纯局域网去中心化**：无需公网服务器、无需梯子、零云端带宽成本，所有音视频与控制数据在局域网直连传输。
5. **高内聚低耦合、高可测性**：协议封包、设备发现状态机、坐标归一化映射、PIN 配对鉴权、流转路由全部抽离为纯逻辑模块，保证在 JVM 和 Go 测试环境中 100% 可单测验证。

---

## 2. 总体拓扑图

```mermaid
flowchart LR
    subgraph LAN["本地局域网 (Wi-Fi / Ethernet, 无需公网)"]
        Q["Meta Quest 3/3S/2\n(Android 统一 APK)"]
        P["Android 手机 / 平板\n(Android 统一 APK)"]
        T["Android TV / 电视盒子\n(Android 统一 APK 或 TV 浏览器)"]
        D["Windows / macOS / Linux\n(Go 桌面伴侣 + 内置 Web 控制台)"]
    end

    Q <-->|"UDP 18766 广播发现\nTCP/WS 18765 信令+媒体+控制+流转"| P
    Q <-->|"同协议互通"| T
    Q <-->|"同协议互通"| D
    P <-->|"同协议互通"| T
    P <-->|"同协议互通"| D
```

---

## 3. 端口规划

| 端口 | 协议 | 用途 |
| :--- | :--- | :--- |
| `18766` | UDP 广播 / 单播 | 局域网设备发现信标（Heartbeat Beacon）与即时探测（Discover Probe） |
| `18765` | TCP (HTTP + WebSocket) | 内置 Web 控制台静态资源、REST 查询接口（`/api/info`, `/api/apps`, `/api/pair`, `/api/handoff`）、全双工 WebSocket 通道（`/ws`：控制信令、应用流转、以及二进制媒体帧流） |
| mDNS `_questcast._tcp.` | UDP 5353 | 辅助服务发现（与 UDP 18766 并行互补） |

---

## 4. 模块分层设计

### 4.1 Android 统一客户端（`android-app/`）

```text
com.questcast.app/
├── protocol/
│   ├── CastProtocol.kt          # 常量、端口、设备角色、消息类型、能力枚举
│   ├── ProtocolModels.kt        # 发现包、配对、流控、手势输入、应用流转 JSON 序列化/反序列化
│   ├── MediaFrameCodec.kt       # 二进制音视频帧头（24字节）编解码器（零歧义跨语言对齐）
│   ├── CoordinateMapper.kt      # 归一化坐标 <-> 屏幕像素映射（含旋转角度与黑边裁切补偿）
│   └── PairingManager.kt        # 6位 PIN 生成、限时校验、会话 Token 签发与吊销
├── discovery/
│   ├── LanDiscoveryEngine.kt    # UDP 18766 周期广播 + 监听 + 超时淘汰
│   ├── PeerRegistry.kt          # 线程安全在线设备列表状态机
│   └── DeviceProfileDetector.kt # 自动识别 QUEST / TV / PHONE 形态与本机 LAN IP
├── streaming/
│   ├── ScreenCaptureService.kt  # 前台服务：MediaProjection + MediaCodec H.264/JPEG 双通道输出
│   ├── VideoDecoderView.kt      # 原生低延迟 SurfaceView + MediaCodec H.264 / JPEG 解码渲染器
│   ├── CastHttpServer.kt        # 纯标准库轻量多连接 HTTP + RFC 6455 WebSocket 服务端
│   └── CastWsClient.kt          # 轻量 WebSocket 客户端（连接远端设备拉流 + 发控制/流转指令）
├── control/
│   ├── CastAccessibilityService.kt # 标准 Android 无障碍手势注入与全局动作执行
│   ├── RemoteControlDispatcher.kt  # 接收端输入事件验证、坐标转换与派发
│   └── ControlSafetyGuard.kt       # 远程控制授权开关、Token 校验与急停锁
├── handoff/
│   ├── InstalledAppCatalog.kt   # 扫描已装可启动应用列表（名称、包名、过滤系统底层包）
│   ├── AppHandoffManager.kt     # 处理远程拉起 App、打开 URL、剪贴板读写、文件接收
│   └── HandoffRouter.kt         # 流转请求校验与状态回调
└── ui/
    ├── MainActivity.kt          # 三端自适应主界面（发现、投屏控制、远程视图、应用流转、设置）
    ├── RemoteViewerActivity.kt  # 全屏投屏观看 + 触控/键盘反控 + 悬浮工具栏
    ├── PeerAdapter.kt           # 局域网设备卡片列表
    └── AppGridAdapter.kt        # 跨设备应用流转网格列表
```

### 4.2 Go 跨平台桌面伴侣（`desktop-agent/`）

```text
desktop-agent/
├── cmd/questcast-desktop/main.go # CLI 入口（支持端口、设备名、是否开启远程控制、自动打开控制台）
├── internal/
│   ├── protocol/                 # 与 Android 100% 字节对齐的帧头与 JSON 协议
│   ├── discovery/                # UDP 18766 局域网广播发送与监听、设备表维护
│   ├── server/                   # HTTP + WebSocket 服务端（静态 Web UI、REST API、WS 房间广播/转发）
│   ├── input/                    # Windows User32 SendInput 鼠标/滚轮/键盘实现 + 非 Windows 优雅降级
│   └── handoff/                  # 跨平台默认浏览器打开 URL、剪贴板读写、应用流转记录
└── web/                          # 内嵌单页现代 Web 控制台（HTML/CSS/JS，零外部 CDN 依赖）
```

---

## 5. 双引擎低延迟传输策略

为了同时兼顾 **极低延迟（原生端）** 与 **全浏览器零兼容坑（电视/PC/iOS 浏览器）**：
1. **原生 H.264 Annex-B 硬件流（`CODEC_H264 = 1`）**：
   - Android 发送端使用 `MediaCodec` 硬件编码输出 Annex-B SPS/PPS + IDR/P 帧，封装 24 字节二进制帧头，经 WebSocket Binary Frame 直推；
   - Android 原生接收端直接喂给硬件 `MediaCodec` 解码渲染到 `SurfaceView`；
   - 现代桌面浏览器（Chrome / Edge）通过 **WebCodecs `VideoDecoder`** 硬件解码并渲染到 `<canvas>`，延迟可压至 **60~150ms**。
2. **兼容回退帧流（`CODEC_JPEG = 2`）**：
   - 当浏览器不支持 WebCodecs（如老旧智能电视内置浏览器）或浏览器通过 `getDisplayMedia()` 反向推流时，无缝切换为轻量高频 JPEG/WebP 帧流（可调帧率与质量），确保任何设备打开即看、不黑屏不报错。

---

## 6. 关键边界与安全性设计

- **绝不绕过系统权限**：Android 端所有截屏严格走系统 `MediaProjection` 授权弹窗，所有反控严格走系统 `AccessibilityService` 用户显式授权；Windows 端默认禁用远程键鼠控制，需启动参数或界面明确打开授权开关。
- **鉴权闭环**：所有敏感操作（`CONTROL_INPUT`、`HANDOFF_LAUNCH_APP`、`HANDOFF_OPEN_URL`、`HANDOFF_CLIPBOARD`）均校验 `sessionToken` 与对应的功能授权状态，未配对客户端只能查看公开的设备基本信息与只读预览（若开启免密观看）。
