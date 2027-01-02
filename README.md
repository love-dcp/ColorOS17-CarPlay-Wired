# CarPlay 直连（有线 / 无线 · 三引擎车机投屏与自研 iOS 27 液态玻璃 CarPlay）

> 当前版本：**`V2.1.32`**
>
> 把一台已 Root 的 Android 手机（实测 **OPPO ColorOS 17 / Android 17**、**小米 HyperOS / Android 15**）伪装成 **iPhone CarPlay 发送端**，通过 **有线 USB-NCM** 或 **无线 Wi-Fi（蓝牙 iAP2 + AirPlay）** 直连原生支持 CarPlay 的车机（及 WinPlay 测试端），提供 **OPPO Car+**、**小米 CarWith** 与 **自研 iOS 27 Liquid Glass CarPlay** 三套车机界面引擎自由切换，完整打通 H.264 视频、双路音频、多点触控与方向盘/旋钮交互。

> **English** — Turn a rooted Android phone (verified on OPPO ColorOS 17 & Xiaomi HyperOS / Android 15) into a wired (USB-NCM) and wireless (Bluetooth iAP2 + Wi-Fi AirPlay) Apple CarPlay sender, featuring three selectable car UI engines: **OPPO Car+**, **Xiaomi CarWith**, and a custom **iOS 27 Liquid Glass CarPlay UI**, complete with 60fps H.264 video, audio streaming, touch injection, and rotary/steering-wheel controls.

<p align="center">
  <img src="docs/showcase.jpg" width="300" alt="CarPlay 直连展示 1">
  &nbsp;&nbsp;
  <img src="docs/showcase2.jpg" width="300" alt="CarPlay 直连展示 2">
</p>

---

## 1. 核心功能一览（V2.1.32）

### 1.1 连接与协议栈（有线 + 无线双模）
- **有线 CarPlay 直连（USB Gadget iPhone 仿真）**：
  - 模拟 iPhone `0x05AC:0x12A8` 描述符、FunctionFS、`0x53` / `0x51` 厂商请求、角色切换与重枚举。
  - 完整实现 iAP2 / MFi 3.0 认证、NCM 网络、usbmux / Lockdown / TLS 与 AirPlay RTSP 会话。
  - 已在 **Toyota Allion / Desay SV 实车车机（`1024×600`）** 实车跑通。
- **无线 CarPlay 直连（Bluetooth iAP2 + AirPlay over Wi-Fi）**：
  - 支持蓝牙 RFCOMM iAP2 发现与建链、热点凭据（`0x5703`）与 AirPlay 端点（`0x4301`）解析。
  - 已打通 AirPlay over Wi-Fi 视频、音频与触控全链路（实测 WinPlay `1920×1080@60fps`），支持多车型档案管理（`WirelessVehicleProfile`）。
- **高质量音视频与触控引擎**：
  - MediaCodec 硬件 H.264 编码（自适应分辨率与 30/60fps、CBR 低延迟、静态补帧、有界队列保 IDR 关键帧防黑屏）。
  - `REMOTE_SUBMIX` 音频采集 + AirPlay RTP 音频流（PCM 48k 首选，AAC-LC 备选）。
  - 进程内 `InputManagerGlobal` 低延迟触控注入（支持点击、拖动、滑动手势）及硬件按键映射。
- **安全与守护机制**：
  - 手机主屏分辨率/密度自动保护与恢复；拔掉 USB 自动断开会话并恢复原始 USB 配置（`mtp,adb`）；支持记住“手动断开后暂停自动重连”。

### 1.2 三套车机界面引擎自由切换
手机端 **车机系统** 页面（`cast_source.conf`）可一键切换：
1. **OPPO Car+（`source=ocar`）**：以真实非零 VirtualDisplay 启动 OCar 桌面，适配高德地图卡片跳转、首次协议页防遮挡、返回车机卡片。
2. **小米 CarWith（`source=carwith`）**：原生桥接小米 CarWith 车机投屏，支持完整触控、音频与导航/音乐生态。
3. **自研 CarPlay UI（`source=selfui`）**：高保真复刻 **iOS 27 Liquid Glass 液态玻璃 CarPlay**，不依赖厂商车机框架，跨品牌 Android 通用。

### 1.3 自研 iOS 27 Liquid Glass CarPlay 界面亮点
- **原厂级液态玻璃视觉与物理动效**：
  - 零分配 `drawLiquidGlass` 折射渲染引擎：预模糊壁纸折射层 + 材质底色 + 顶部高光 + 定向边缘反光。
  - 内置 12 套 iOS 27 原厂明/暗双版壁纸（6 款主题 × 深浅色）、原厂风格图标，支持**跟随系统 / 浅色 / 深色**外观自动切换，图标风格支持**默认 / 深色 / 透明（Clear Liquid Glass）**。
  - 真正半透明圆胶囊侧边 Dock（左右舵驾驶位对称可调），桌面翻页时图标从 Dock 下方清晰透出；全界面采用物理弹簧（`SpringPhysics`）跟手交互与连接提示音（`carplay_connect.wav`）。
- **原厂并排嵌入式应用视口（无遮挡）**：
  - 独立 `OcarSelfUiApp` 虚拟副屏渲染在 Dock 旁侧的圆角容器内，与侧边 Dock 零重叠；支持 Dock 圆形 `<` 返回键（自动防空栈黑屏）与底部边缘上滑返回桌面。
  - **跨系统横屏全宽强制适配**：结合 `wm set-ignore-orientation-request`、`wm fixed-to-user-rotation`、`--windowingMode 1` 与 Android 15/16/17 兼容策略（`FORCE_RESIZE_APP`、`OVERRIDE_ANY_ORIENTATION_TO_USER`、`UNIVERSAL_RESIZABLE_BY_DEFAULT` 等），强制微信、QQ、抖音、短信、日历等竖屏应用全宽横屏铺满。
- **Dashboard 仪表盘 + 小组件页 + 智能叠放**：
  - **真·高德实时地图卡片**：启动即在 Dashboard 左侧圆角卡片内实时渲染高德地图（等比中心裁剪零拉伸），支持在卡片内直接手指拖动/缩放地图，单击瞬间全屏展开。
  - **智能叠放 & 实时活动（Live Activities）**：右上角卡片支持**日历日程**与**实时活动**一键切换（`日历 ↕`），原生支持 **ColorOS 17 计时器实时倒计时**（解析 `TIMER.ALERT` `whenElapsed`）与 12 小时内闹钟提醒。
  - **iOS 27 小组件页**：Dashboard 左侧页面提供模拟/数字时钟、电池电量环与实时温度、日程/实时活动与迷你媒体控制卡片。
- **音乐与 AuraPlay 深度融合**：
  - 支持连接自研 **AuraPlay**（车机多平台音乐首页、同步歌词）并自动回退标准 `MediaSessionManager`（兼容网易云、QQ 音乐、汽水音乐等）。
  - 正在播放页面支持浅/深色主题联动、60fps 实时同步歌词、5 键控制栏（含播放队列与收藏红心）。
- **通信、通知与语音联动**：
  - **原生风格电话页**（最近通话 / 通讯录 / 拨号盘），来电/通话中在右侧弹出**底部紧凑液态玻璃胶囊**（实时通话计时、接听/挂断/静音，不遮挡左侧导航卡片）。
  - **微信 / QQ / 短信顶部通知横幅**：弹簧动画弹出，支持点击横幅或开启**自动中文 TTS 语音播报**（自动压低媒体音量）。
  - **长按 Home 键呼出语音助手**（OPPO 小布 / 小米小爱等系统语音）。
- **车机应用管理 & 12 项原厂设置**：
  - 支持手机端与车机端自由勾选/管理显示在 CarPlay 桌面的第三方应用，自动多页 4×2 网格排布。
  - 车机内 60fps 流畅滚动设置页：外观、6 套壁纸、图标风格、左右驾驶位、专辑插图、同步歌词、消息横幅、自动语音播报、驾驶专注模式、4 档文字大小、粗体文本、显示小组件、车机应用管理。
- **实车硬件适配**：
  - 针对 `1024×600` 有线实车屏与 `1920×1080` 大屏自适应布局，完整支持方向盘按键与中控旋钮焦点导航（`DPAD_*`、`ENTER`、`BACK`、`MEDIA_*`、`CALL/ENDCALL`、`VOICE_ASSIST`）。

### 1.4 手机端控制 App（`CarPlay-APP.apk`）
- 全自绘 Liquid Glass 极光动态背景界面，内置底部毛玻璃导航栏（连接 / 无线 / 车机系统 / 日志），带底部渐变防遮罩保护。
- 一键查看版本号（`V2.1.32`）、KernelSU Root 状态、实时连接日志、无线配对、三引擎切换与车机应用管理。

### 1.5 V2.1.30–V2.1.32 新增特性
- **「返回原车」图标（`oem`）**：桌面内置原厂车标风格液态玻璃图标（适配默认/深色/透明三套风格），一键优雅退出有线/无线 CarPlay 会话返回原车系统。
- **自定义应用排序 & 隐藏内置图标**：车机端（设置 → 车机应用管理）与手机端（自定义车机应用）双向实时支持 `▲ / ▼` 混排排序、隐藏/恢复内置图标（`设置` 常驻防误藏）与「恢复默认」一键重置。
- **原厂 CarPlay + OCar+ + 小米 CarWith 全生态应用适配**：
  - 导航：高德（含车机版）、百度（含汽车/车机版）、腾讯（含智驾地图）全系覆盖与实时导航活动识别。
  - 音乐/听书/电台：AuraPlay、QQ音乐（含车机/HD版与 `QQMusicApiService`）、网易云（含 IoT/精简版与 `UCarService`）、汽水、小米/系统音乐、酷狗全系、酷我全系、咪咕、喜马拉雅（含极速版）、云听、番茄畅听、帆书、蜻蜓FM/小米电台、凤凰FM（共 36+ 音频包识别，第三方内置项按“已安装自动上桌面，未安装不占位置”智能展示）。
  - 办公/会议/生活/天气：腾讯会议、飞书、钉钉、Zoom、米家、天气专属液态玻璃内置入口；消息横幅 + 自动中文 TTS 白名单覆盖微信、QQ（含 TIM/轻聊/国际版）、短信、企业微信、钉钉、飞书、腾讯会议、Zoom、TeamTalk、小天才、米家；美团（含备用包）/饿了么/滴滴/京东实时活动。
  - 短视频方向盘控制：抖音全系（原版/极速/火山/精选）与快手全系支持方向盘上一曲/下一曲滑动切视频。
  - 逐分辨率自适应 DPI：`OcarSelfUiApp` 按分辨率自动选档（1080p→280dpi、720p→220dpi、600p→160–200dpi），兼容高系统字体缩放与实车屏。

---

## 2. 工作原理

```
┌──────────────────────────── Android 手机 (ColorOS 17 / HyperOS, Root) ────────────────────────────┐
│                                                                                                   │
│  CarPlay 直连 APK (com.n.ocarhost)                                                                │
│   ├─ MainActivity / WirelessActivity / CarSystemActivity / CustomAppsActivity / LogActivity       │
│   ├─ CarPlayService：前台服务、Root 授权、资产释放、有线/无线会话生命周期管理                     │
│   └─ CarUiActivity：自研 iOS 27 Liquid Glass CarPlay 主视图 + 副屏圆角应用容器                    │
│                                                                                                   │
│  carplay_usb_daemon / 无线 AirPlay 会话                                                           │
│   ├─ 有线：USB gadget / FunctionFS (0x05AC:0x12A8) + usbmux / Lockdown / TLS / iAP2 / NCM         │
│   ├─ 无线：蓝牙 RFCOMM iAP2 + Wi-Fi AirPlay RTSP / pair-verify / 视频 / 音频 / 触控               │
│   └─ airplay_carplay_session：H.264 视频帧、RTP 音频、HID 触控与按键转发                          │
│                                                                                                   │
│  OcarCastHost (app_process helper)                                                                │
│   ├─ 主虚拟屏 + MediaCodec H.264 编码 + InputManager 进程内触控注入                               │
│   ├─ 三引擎调度：OPPO Car+ (ocar) / 小米 CarWith (carwith) / 自研 CarPlay (selfui)                │
│   ├─ selfui 模式额外创建 OcarSelfUiApp 副屏，实现原厂侧边 Dock + 嵌入式圆角应用视口               │
│   └─ AudioCaptureHost（REMOTE_SUBMIX PCM/AAC 采集）                                               │
│                                                                                                   │
└───────────────────────────────────────────────────────────────────────────────────────────────────┘
                          │ 有线 USB-NCM  或  无线 Wi-Fi + 蓝牙 iAP2
                          ▼
               原厂 CarPlay 车机主机（有线 / 无线）或 WinPlay 测试端
```

---

## 3. 仓库结构

```
ocarhost/                           虚拟屏 helper、音频采集、三引擎调度与自研 CarPlay UI
  src/com/n/ocarhost/
    OcarCastHost.java               VirtualDisplay / MediaCodec / 三引擎启动 / 触控与按键注入
    CarWithBridgeHost.java          小米 CarWith 桥接宿主
    CarUiActivity.java              自研 CarPlay 宿主 Activity 与嵌入式副屏 Surface 容器
    AudioCaptureHost.java           REMOTE_SUBMIX PCM / AAC-LC 音频采集
    TouchInjectHost.java            进程内 InputManager 触控注入
    SurfaceProvider.java            跨进程 Surface / DisplayId IPC 通道
    OverlayService.java / GlassOverlayButton.java
    carui/                          自研 iOS 27 Liquid Glass CarPlay 核心引擎
      CarPlayDesktopView.java       主桌面、Dock、Dashboard、小组件页、设置、弹窗与全部交互
      CarPlayTheme.java             液态玻璃材质、明/暗主题与壁纸管理
      CarPlayIcons.java             原厂图标与第三方应用圆角图标缓存
      CarPlaySystemState.java       系统状态、日历、媒体与 ColorOS 17 计时器实时活动采集
      CarPlayMediaBrowser.java      AuraPlay / MediaSessionManager 音乐控制与同步歌词
      CarPlayNotificationListener.java 微信/QQ/短信通知横幅与实时活动监听
      CarPlayPhoneManager.java      通话记录、联系人、拨号与实时通话控制
      CarPlayTtsAnnouncer.java      中文 TTS 消息语音播报
      CarPlayCustomApps.java        车机自定义应用列表管理
      SpringPhysics.java            60fps 弹簧物理动效
  build_host.ps1                    构建 ocarhost.dex / ocarhost.apk

carplay_app/                        统一控制 APK 源码与资源
  src/com/n/ocarhost/
    MainActivity.java               有线连接主界面（Liquid Glass 风格）
    WirelessActivity.java           无线 CarPlay 配对与连接管理
    CarSystemActivity.java          三引擎切换（OCar+ / CarWith / 自研 CarPlay）
    CustomAppsActivity.java         手机端车机应用选择管理
    LogActivity.java / LogReader.java 日志查看器
    CarPlayService.java             前台服务与会话管理
    WirelessController.java / WirelessIap2Session.java / WirelessAirplayLauncher.java
    WirelessVehicleProfile.java / CastSourceConfig.java / AssetInstaller.java / Shell.java
    AuroraBackgroundView.java / GlassPanel.java / LiquidButton.java / LiquidBottomBar.java / StatusOrbView.java
  wallpapers/                       12 张 iOS 27 原厂明/暗壁纸
  icons/                            提取的 iOS 27 原厂风格图标
  sounds/                           carplay_connect.wav 连接提示音
  scripts/                          apk_session.sh / run_shell_helper.sh
  AndroidManifest.xml
  build_app.ps1

src/                                C++ 原生守护进程与 CarPlay 协议栈
  carplay_usb_daemon.cpp            USB Gadget / 主守护进程
  airplay_carplay_session.cpp/.hpp  AirPlay 视频 / 音频 / 触控 / helper 调度
  iphone_stack.cpp/.hpp             usbmux / Lockdown / TLS / iAP2 / NCM
  airplay_fallback_h264.inc         自测 H.264 帧

scripts/                            有线启动、USB 恢复与分辨率保护脚本
xposed/                             可选 Hook 辅助模块源码
docs/                               协议文档与展示图
```

---

## 4. 构建

依赖：
- Android NDK r29（`aarch64-linux-android35-clang++`，C++17）
- Android SDK build-tools 37.0.0、android-36 平台
- JDK 25
- 本机准备 `libcardeck_protocol.so`（不提交到 Git 仓库）

### 4.1 构建原生 daemon
Windows：
```bat
set ANDROID_NDK_HOME=C:\Android\Sdk\ndk\29.0.14206865
build.bat
```
Linux / macOS：
```sh
export ANDROID_NDK_HOME=$HOME/Android/Sdk/ndk/29.0.14206865
bash build.sh
```
产物：`bin/carplay_usb_daemon`。

### 4.2 构建 ocarhost helper
```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File ocarhost\build_host.ps1
```
产物：`ocarhost\ocarhost.dex`、`ocarhost\ocarhost.apk`。

### 4.3 构建统一 APK
```powershell
cmd /c "powershell -NoProfile -ExecutionPolicy Bypass -File carplay_app\build_app.ps1"
```
产物：`carplay_app\CarPlay-APP.apk`（包名 `com.n.ocarhost`）。

---

## 5. 使用说明

### 5.1 设备要求
- 已获取 Root 权限（推荐 KernelSU）的 Android 手机：
  - **有线直连**：需内核支持 USB Gadget / FunctionFS（`/config/usb_gadget/g1` 可写），已验证 ColorOS 17（OPPO PKJ110）。
  - **无线直连**：支持蓝牙 + Wi-Fi 即可，已验证 OPPO ColorOS 17 与小米 HyperOS（Android 15）。

### 5.2 快速上手
1. 安装 `CarPlay-APP.apk`，打开后授予 **Root 权限**（以及通知使用权、通话/联系人/日历权限以启用横幅、来电与日程卡片）。
2. 在底部 **车机系统** 页选择要使用的界面引擎：**自研 CarPlay（推荐）**、**OPPO Car+** 或 **小米 CarWith**。
3. **有线连接**：将手机插入车机原生 CarPlay USB 口，App 会自动发起连接（或手动点击状态球/“开始连接车机”）。
4. **无线连接**：切至底部 **无线** 页，与车机（或 WinPlay）完成蓝牙配对后启动无线服务即可自动建立 Wi-Fi AirPlay 投屏。
5. **自定义应用**：在手机端或车机设置 → **车机应用管理** 中勾选任意已装 App，即可在自研 CarPlay 桌面以横屏全宽方式运行。

---

## 6. 注意事项
- `libcardeck_protocol.so`、`keys/` 签名私钥、编译产物（`bin/`、`*.apk`）、日志与抓包文件均已配置在 `.gitignore` 中，不提交到仓库。
- 临时 Root 设备请勿在调试期间执行硬重启，热更新安装 APK 后重新发起会话即可生效。
