# 03. 跨端通信协议规范（v1.2）—— QuestLinkCast（星链投屏）

本规范是 **Android 统一客户端**、**Go 桌面伴侣** 与 **内嵌 Web 控制台** 之间的唯一事实标准，任何字段名、端口、二进制字节序与安全约束必须严格一致。

---

## 1. 通用约定

- **默认服务端口（HTTP + WebSocket）**：`18765`
- **默认发现端口（UDP 广播/单播）**：`18766`
- **协议版本号**：`1`
- **编码**：所有 JSON 文本消息使用 UTF-8 编码；所有二进制头部整数均采用 **大端序（Big-Endian / Network Byte Order）**。

---

## 2. 局域网设备发现协议（UDP 18766）

设备每 **2 秒** 向局域网广播地址（`255.255.255.255` 及各活跃 IPv4 网卡子网广播地址）发送一次 JSON 心跳包；节点超过 **8 秒** 未收到心跳则标记离线。

### 2.1 发现信标（`ANNOUNCE`）与主动探测（`PROBE`）

```json
{
  "type": "ANNOUNCE",
  "protocolVersion": 1,
  "deviceId": "quest-3-a1b2c3d4",
  "deviceName": "客厅的 Quest 3",
  "deviceType": "QUEST",
  "httpPort": 18765,
  "capabilities": [
    "CAST_SEND",
    "CAST_RECEIVE",
    "REMOTE_CONTROL",
    "APP_HANDOFF"
  ],
  "streaming": false,
  "controlEnabled": true,
  "timestampMs": 1732690000000
}
```

- `type`：`ANNOUNCE`（周期广播）或 `PROBE`（新上线设备发送，收到 `PROBE` 的节点应立即向源地址回复一条 `ANNOUNCE`）。
- `deviceType`：`QUEST` | `PHONE` | `TV` | `PC` | `WEB`。
- `capabilities`：字符串数组，按当前设备实际状态动态上报。

---

## 3. HTTP REST 接口与安全基线（端口 18765）

### 3.0 强制安全约束（v1.2）
- **DNS Rebinding 防护**：全局校验 `Host` 请求头，仅放行 `127.0.0.1`、`localhost`、`[::1]` 及本机活跃局域网 IP，其余返回 `421 Misdirected Request`。
- **禁用通配 CORS**：严禁返回 `Access-Control-Allow-Origin: *`；存在 `Origin` 头时仅放行同源/已验证本机局域网来源，否则返回 `403 Forbidden`。
- **局域网接入边界**：服务端校验对端地址属于回环或私有局域网（RFC1918 / Link-Local / ULA），拒绝公网/蜂窝来源（`403`）。
- **本地特权管理接口鉴权（桌面端）**：仅回环来源可获取 `qc_admin`（`HttpOnly; SameSite=Strict`）Cookie，所有写操作要求 `Content-Type: application/json`、`Sec-Fetch-Site: same-origin|none` 与同源 `Origin`。
- **仅 Header 鉴权**：禁止在 URL 查询参数（如 `?token=`）传递会话令牌，文件下载统一通过 `X-Cast-Token` Header（Web 端使用 `fetch` + `Blob` 下载）。

| 方法与路径 | 说明 | 鉴权 |
| :--- | :--- | :--- |
| `GET /` | 返回内嵌 Web 控制台页面（回环访问桌面端时签发 `qc_admin` Cookie） | 无 |
| `GET /hero-devices.webp` | 返回透明压缩主视觉资源 | 无 |
| `GET /api/info` | 返回本机设备公开状态（**严禁返回 PIN 码**） | 无 |
| `POST /api/pair/request` | 提交 6 位一次性 PIN 请求配对（支持 `wantControl`；5 次失败轮换 PIN 并指数退避返回 `429`；支持本机二次确认） | PIN + 限速 |
| `GET /api/apps` | 获取本机已安装的可流转应用列表 | 需 `X-Cast-Token` |
| `POST /api/handoff` | 提交应用流转指令（拉起 App / 打开 URL / 写入剪贴板） | 需 `X-Cast-Token` (`APP_HANDOFF`) |
| `GET /api/peers` | 返回当前节点发现的局域网设备列表（最多 64 台） | 无 |
| `POST /api/files/upload` | 流式上传局域网文件 / APK（单文件 ≤ 4 GiB，总配额桌面 8 GiB / Android 4 GiB） | 需 `X-Cast-Token` (`FILE_TRANSFER`) |
| `GET /api/files` | 列出本机已接收的局域网流转文件 / APK 列表 | 需 `X-Cast-Token` |
| `GET /api/files/download?id=<fileId>` | 下载指定文件（支持 `Range` 206 断点续传，仅接受 Header 鉴权） | 需 `X-Cast-Token` / 本地管理 |
| `DELETE /api/files?id=<fileId>` | 删除指定已接收文件释放空间 | 需 `X-Cast-Token` |
| `GET /api/admin/pin` | 读取当前 6 位配对码（桌面端本机仪表盘专用） | 需本机 `qc_admin` |
| `POST /api/admin/session` | 为本机回环控制台签发受信任本地会话 Token | 需本机 `qc_admin` |
| `GET /api/admin/pair/pending` / `POST /api/admin/pair/decide` | 查询与审批待确认的局域网配对请求（含 IP + 指纹 + 是否授反控） | 需本机 `qc_admin` |
| `GET /api/admin/sessions` / `POST /api/admin/sessions/revoke` | 查看活跃会话与单个/全部吊销（立即断开对应 WS） | 需本机 `qc_admin` |
| `POST /api/control/toggle` / `POST /api/pin/refresh` | 开关本机远控授权（关闭时撤销所有会话反控权限）/ 手动刷新 PIN | 需本机 `qc_admin` |

### 3.1 配对请求与响应

请求 `POST /api/pair/request`：
```json
{
  "clientId": "phone-9988",
  "clientName": "小米 14",
  "clientType": "PHONE",
  "pin": "482910",
  "wantControl": false
}
```

成功响应 `200 OK`（默认最小权限，仅批准时附带 `REMOTE_CONTROL`；会话默认 2 小时，空闲滑动续期上限 8 小时）：
```json
{
  "ok": true,
  "sessionToken": "qc_tok_8f3a9d...",
  "expiresAtMs": 1732776400000,
  "permissions": ["CAST_RECEIVE", "CAST_SEND", "APP_HANDOFF"]
}
```

---

## 4. WebSocket 全双工信道（`ws://<ip>:18765/ws`）

单条 WebSocket 连接同时承载两类帧：
- **Text Frame（UTF-8 JSON）**：信令、鉴权、投屏参数协商、远程控制事件、应用流转事件、应用列表（`APPS_LIST`）、剪贴板同步。
- **Binary Frame（24 字节定长帧头 + Payload）**：低延迟视频帧与音频帧（**仅允许已鉴权的当前 `PUBLISHER` 发送**）。

### 4.0 WS 安全与背压约定（v1.2）
- **握手与 3 秒鉴权门禁**：握手校验 `Origin`；客户端可通过握手 Header `X-Cast-Token` 或建连后 **3 秒内** 发送 `AUTH` 完成鉴权，否则返回 `1008 Policy Violation` 断开；除 `HELLO`/`AUTH` 外每条消息均校验有效 Token 与对应权限。
- **帧大小与连接限制**：未鉴权与文本帧上限 `64 KiB`（超限返回 `1009`）；客户端到服务端强制 RFC 6455 Mask（未 Mask 返回 `1002`）；全局连接上限 32、单 IP 上限 8（超限 `503`）。
- **心跳与保活**：服务端每 `10s` 发送 WS `Ping`，读超时 `30s`，休眠/断网发布者自动清理。
- **独立写线程/协程与双队列背压**：每个观看端拥有独立写循环，文本控制优先，视频队列上限 `4` 帧、音频独立队列上限 `8` 帧；视频溢出时清空旧 P 帧并进入 **Wait-for-IDR**（永不丢配置帧与关键帧），限频（≤ 1 次/秒）向发布者请求 `REQUEST_KEYFRAME`。

### 4.1 文本消息公共信封

```json
{
  "type": "HELLO | AUTH | AUTH_OK | AUTH_FAIL | STREAM_START | STREAM_STOP | REQUEST_KEYFRAME | STREAM_METRICS | STREAM_ADJUST | CONTROL_INPUT | HANDOFF_LAUNCH_APP | HANDOFF_OPEN_URL | HANDOFF_CLIPBOARD | HANDOFF_FILE_RECEIVED | APPS_LIST | STATUS_UPDATE | ERROR",
  "requestId": "req-001",
  "token": "qc_tok_...",
  "payload": {}
}
```

### 4.2 关键消息 Payload 规范

#### (1) `STREAM_START`
```json
{
  "role": "VIEWER | PUBLISHER",
  "codec": "H264 | JPEG",
  "width": 1280,
  "height": 720,
  "fps": 30,
  "bitrateKbps": 4000,
  "audio": true,
  "displayMode": "MIRROR"
}
```

#### (2) `CONTROL_INPUT`（归一化输入控制）
```json
{
  "action": "TAP | LONG_PRESS | SWIPE | POINTER_MOVE | POINTER_DOWN | POINTER_UP | SCROLL | KEY_EVENT | TEXT_INPUT",
  "nx": 0.52,
  "ny": 0.38,
  "nx2": 0.52,
  "ny2": 0.12,
  "durationMs": 220,
  "button": "LEFT | RIGHT | MIDDLE",
  "deltaX": 0.0,
  "deltaY": -120.0,
  "keyCode": "BACK | HOME | RECENTS | ENTER | ESC | VOLUME_UP | VOLUME_DOWN | DPAD_UP | DPAD_DOWN | DPAD_LEFT | DPAD_RIGHT",
  "text": "你好 Quest 3"
}
```
- 坐标 `nx`, `ny`, `nx2`, `ny2` 均被钳制在 `[0.0, 1.0]`，相对于有效视频画面的左上角 `(0,0)` 到右下角 `(1,1)`。

#### (3) `HANDOFF_LAUNCH_APP`
```json
{
  "packageName": "tv.danmaku.bili",
  "appName": "哔哩哔哩",
  "autoStartCast": true,
  "displayMode": "MIRROR"
}
```

#### (4) `HANDOFF_OPEN_URL` & `HANDOFF_CLIPBOARD`
```json
{
  "url": "https://www.bilibili.com/video/BV1xx411c7mD",
  "title": "流转链接"
}
```
```json
{
  "text": "需要同步到另一台设备的文本",
  "sourceDevice": "客厅的 Quest 3"
}
```

---

## 5. 二进制音视频帧协议（24 字节定长头）

用于 WebSocket Binary Frame，零解析开销，Kotlin / Go / Browser JS 三端字节级严格一致：

| 偏移 (Bytes) | 长度 | 类型 (Big-Endian) | 字段名 | 说明 |
| :---: | :---: | :--- | :--- | :--- |
| `0..3` | 4 | ASCII `char[4]` | `magic` | 固定为 `"QCF1"` (`0x51 0x43 0x46 0x31`) |
| `4` | 1 | `uint8` | `frameType` | `1 = VIDEO`, `2 = AUDIO` |
| `5` | 1 | `uint8` | `codec` | `1 = H264_ANNEXB`, `2 = JPEG`, `3 = PCM_S16LE` |
| `6` | 1 | `uint8` | `flags` | bit0 (`0x01`): Keyframe / IDR; bit1 (`0x02`): Codec Config (SPS/PPS) |
| `7` | 1 | `uint8` | `rotationDeg` | 旋转枚举：`0=0°`, `1=90°`, `2=180°`, `3=270°` |
| `8..15` | 8 | `int64` | `timestampUs` | 微秒级 PTS 时间戳 |
| `16..17` | 2 | `uint16` | `width` | 视频宽度像素（音频为采样率/100，如 48000 → `480`） |
| `18..19` | 2 | `uint16` | `height` | 视频高度像素（音频为声道数，如 `2`） |
| `20..23` | 4 | `uint32` | `payloadLen` | 紧随其后的载荷字节长度 |
| `24..` | `payloadLen` | `byte[]` | `payload` | 原始音视频编码数据 |

### 关键帧、音频帧与自适应码率约定（v1.1）
- 发送端在建立 H.264 编码后，必须缓存最新一条 `flags = 0x02`（SPS/PPS 配置包），并在任意新观看端连接时立即下发 `SPS/PPS` 并向编码器请求立即输出一个 IDR 关键帧，保证新端 **秒出画面**。
- **音频帧（`frameType = 2`, `codec = 3`）**：采用 `48000 Hz`、`2` 声道（Stereo）、有符号 16 位小端 PCM（`PCM_S16LE`），帧头 `width = 480`（表示 `48000 / 100`）、`height = 2`（声道数），每帧建议 `20ms`（`3840` 字节），接收端通过低延迟 `AudioTrack` 或 Web Audio API 实时播放并自动丢弃积压超限的旧帧。
- **自适应码率信令（`STREAM_METRICS` / `STREAM_ADJUST`）**：
  - 观看端可定期发送 `STREAM_METRICS`（`fps`, `rttMs`, `droppedFrames`, `queueDepth`）；
  - 发送端或中继端根据排队/丢帧状况通过 `AdaptiveBitrateController` 动态调整目标码率（范围 `1500 ~ 12000 kbps`）并通过 `STREAM_ADJUST` 通知客户端。
- **文件与 APK 局域网快传（`FileTransferEntry` / `HANDOFF_FILE_RECEIVED`）**：
  ```json
  {
    "fileId": "f_1732700000_a1b2",
    "fileName": "BeatSaber_Mod.apk",
    "sizeBytes": 42819402,
    "sha256": "e3b0c442...",
    "isApk": true,
    "sourceDevice": "我的电脑",
    "receivedAtMs": 1732700000123
  }
  ```
  服务端必须净化 `X-File-Name`（禁止目录穿越 `..` / `/` / `\`），并限制单文件上限（默认 `4 GiB`）。
- **单应用虚拟屏流转回执（`displayMode`）**：
  `HANDOFF_LAUNCH_APP` 响应中同时返回 `requestedDisplayMode` 与 `effectiveDisplayMode`（`MIRROR` 或 `VIRTUAL_SINGLE_APP`），当设备暂无可用独立虚拟屏时自动优雅降级为 `MIRROR` 并给出提示。
