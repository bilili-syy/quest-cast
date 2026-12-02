# 星链投屏（QuestLinkCast）

面向 **Meta Quest（Quest 2 / 3 / 3S）↔ Android 手机 / 平板 ↔ Android TV / 电视盒子 ↔ Windows / macOS / Linux 电脑** 的纯局域网、免梯子低延迟多端互投、声音同步、单应用独立窗口流转、远程触控与文件 / APK 快传套件。

> **MIT 开源项目**：完全本地局域网直连，无云端中转、无账号登录、无广告。安装包可直接在 [GitHub Releases](https://github.com/bilili-syy/quest-cast/releases/latest) 下载使用，详细图文上手步骤请看 [**使用文档（USER-GUIDE.md）**](docs/USER-GUIDE.md)。

---

## 界面预览

### 电脑端 Web 控制台 & 同局域网一键发现
| 主控制台 | 附近设备自动发现 & 一键互信 |
| :---: | :---: |
| ![主控制台](docs/images/desktop-home.png) | ![自动发现](docs/images/lan-discovery.png) |

### 扫码免装看屏 & 单应用独立窗口（Shizuku）
| 扫码浏览器免装直看 | 单应用独立虚拟屏（手机主屏照常使用） |
| :---: | :---: |
| ![扫码免装](docs/images/qr-browser-cast.png) | ![单应用独立屏](docs/images/single-app-window.png) |

### 跨设备应用流转 / APK 无线快传 & Shizuku 稳定模式
| 远端应用流转 · 链接 & 剪贴板同步 · APK 快传 | 手机端 Shizuku 稳定控制模式 |
| :---: | :---: |
| ![应用流转与快传](docs/images/handoff-quest-apps.png) | <img src="docs/images/phone-shizuku-ready.png" alt="Shizuku 稳定控制模式" width="240" /> |

---

## 核心特性

1. **多端低延迟互投 & 48kHz 立体声同步**
   - 局域网自动发现附近设备（UDP `18766` + Android `MulticastLock`），自动区分 `QUEST` / `PHONE` / `TV` / `PC`，一键点击并在对方确认「允许并记住」即可永久互信。
   - Android 统一单包覆盖 Quest / 手机 / Android TV（分端独立 `layout` 与 `dimens`，电视 10 英尺大字号与遥控器焦点缩放），硬件 H.264 / JPEG 编解码 + `AudioPlaybackCapture` 实时内录音频。
   - **零安装 Web 接收与电脑反投**：任意电脑、电视或手机浏览器访问 `http://<设备IP>:18765`，或直接扫本机二维码即可免装观看（无需相机权限、不依赖 Google Play 服务，完美兼容 Meta Quest Horizon OS）。
   - 独立观看端写队列背压 + Wait-for-IDR + 滑窗自适应码率（ABR），慢端不拖累快端、丢帧不花屏。

2. **单应用独立窗口流转（Shizuku 稳定模式）**
   - 手机免 Root 开启 **Shizuku** 后，在「设置 → 稳定控制模式（Shizuku）」点击授权即可启用独立虚拟屏（`VIRTUAL_SINGLE_APP`）。
   - 支持把手机里的单个 App 独立投送到头显或电脑并精准反控，**手机物理主屏返回桌面照常刷其他应用、互不干扰**。
   - 小米 / 红米（HyperOS / MIUI）用户请在手机「开发者选项」中同时开启 **「USB 调试（安全设置）」**，避免系统拦截远程触控事件。

3. **安全可控的屏幕反向控制**
   - **Android 手机 / Android TV**：支持 **Shizuku 稳定通道** 与标准 Android `AccessibilityService` 注入归一化手势与系统按键（免 Root）。
   - **Windows 电脑被控**：桌面端采用纯标准库调用 User32 `SendInput`（默认关闭，仅本机显式授权生效），支持鼠标、滚轮、快捷键与中文输入，断线/急停自动松开已按下鼠标键。
   - **Quest 3 能力边界与提示**：
     - Quest 沉浸式 OpenXR 3D 游戏支持投屏观看，不支持 2D 触控反控；
     - **Quest 3 头显端平时无需开启无障碍服务**（部分新版 Meta Horizon OS 开启带手势能力的无障碍服务可能影响窗口底部 `×` 关闭按钮弹出，仅需在被控手机/电视端开启）；
     - 受 DRM / `FLAG_SECURE` 保护的内容录屏黑屏属系统正常安全机制。

4. **应用流转与局域网文件 / APK 快传**
   - 双向剪贴板同步、URL 一键在目标设备打开、跨设备远程应用列表与拉起串流。
   - 流式分块文件/APK 互传（实时 SHA-256 校验、Range `206` 断点下载、全局总配额保护、Android `FileProvider` 一键安装，告别数据线侧载）。

5. **本地安全基线与完整产品能力**
   - **安全加固**：DNS Rebinding `Host` 防护（`421`）、零通配 `*` CORS、本机 `qc_admin` (`SameSite=Strict`) Cookie、WS 3 秒鉴权门禁（`1008`）、一次性 6 位 PIN + 5 次失败轮换与指数退避（`429`）、本机二次确认弹窗（含 IP + 设备指纹）、最小权限与信任设备管理（列表/改名/取消信任/会话吊销）。
   - **安全检查更新与诊断**：更新清单与下载地址默认强制 `HTTPS`（仅 Debug/本地回环允许 `HTTP`），Android 下载 APK 后强制校验 SHA-256 方可调起安装；支持一键导出脱敏本地诊断日志。
   - **系统集成与多语言**：Windows 系统托盘 / HKCU 开机自启 / 单实例防多开 / 防火墙放行命令；三端完整支持中文与 English 实时切换。

---

## 快速使用

直接前往 [Releases 页面](https://github.com/bilili-syy/quest-cast/releases/latest) 下载对应安装包：

### 1. 电脑端（Windows）
运行 `QuestLinkCast-Windows-v1.0.0-amd64.exe`（或自行编译后的 `desktop-agent\bin\questcast-desktop.exe`），首次启动会自动在浏览器打开 `http://127.0.0.1:18765` 并驻留系统托盘：

```powershell
# 默认启动（带系统托盘、单实例保护、默认关闭本机远控）
.\questcast-desktop.exe

# 可选参数示例
.\questcast-desktop.exe --name "书房电脑" --port 18765 --no-tray
```

**Windows 防火墙放行命令**（若同 Wi-Fi 下头显/手机搜不到电脑，可在管理员 PowerShell 执行）：
```powershell
netsh advfirewall firewall add rule name="QuestLinkCast TCP" dir=in action=allow protocol=TCP localport=18765
netsh advfirewall firewall add rule name="QuestLinkCast UDP" dir=in action=allow protocol=UDP localport=18766
```

### 2. Quest / Android 手机 / Android TV
直接安装 `QuestLinkCast-Android-v1.0.0.apk`（Quest 2/3/3S、手机、平板、电视一包通用），确保与目标设备连接同一 Wi-Fi 局域网（关闭路由器 AP 隔离），打开 **星链投屏** 按首次引导完成授权即可互投。

---

## 从源码构建与验证

### 一键全量验证（推荐）
```powershell
# 自动注入版本号与 Git Commit，运行 Go (Windows+Linux vet / -race 全包测试 / 编译) + Web JS 校验 + Android (全量单测 / APK 构建)
pwsh -File scripts/verify-all.ps1 -VersionName 1.0.0 -VersionCode 100
```

### Android Release 签名打包
在 `android-app/local.properties`（已 `.gitignore`）或环境变量中配置签名参数：
```properties
signing.storeFile=C:\\path\\to\\release.keystore
signing.storePassword=YOUR_STORE_PASSWORD
signing.keyAlias=questcast
signing.keyPassword=YOUR_KEY_PASSWORD
update.manifestUrl=https://example.com/questcast/version.json
```
或通过环境变量 `QUESTCAST_STORE_FILE`、`QUESTCAST_STORE_PASSWORD`、`QUESTCAST_KEY_ALIAS`、`QUESTCAST_KEY_PASSWORD` 注入后执行：
```powershell
cd android-app
.\gradlew.bat assembleRelease -PappVersionName=1.0.0 -PappVersionCode=100
```

### 更新清单（`version.json`）
参考示例文件 [docs/version.example.json](docs/version.example.json) 部署到 **HTTPS** 静态托管站点即可启用启动检查更新与 SHA-256 哈希校验安装。

---

## 开源许可与反馈

本项目基于仓库根目录的 [MIT License](LICENSE) 开源。遇到问题可在任意端的「设置 → 关于」中点击 **「一键导出本地日志」**，脱敏后附带在 Issue 中反馈排查。
