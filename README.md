# ColorOS 17 有线 CarPlay 直连（USB Gadget iPhone 仿真 + OCar Car+ 虚拟车机屏）

> 把一台 **ColorOS 17 / OPPO（PKJ110，SM8750，KernelSU root）** 手机伪装成
> **USB iPhone 发送端**，插到原生支持有线 CarPlay 的车机 USB 口，完成 USB 角色切换、
> iAP2 / MFi 3.0、AirPlay 配对与 RTSP 会话，并用 **OCar Car+** 在虚拟车机屏上渲染界面，
> 把 H.264 视频、音频与触控送到车机。

> **English** — Turn a rooted ColorOS 17 / OPPO phone into a wired USB iPhone sender:
> iPhone USB descriptors + FunctionFS, iAP2/Apple authentication, AirPlay RTSP/H.264/audio/RTP,
> plus an OCar Car+ virtual car display and an all-in-one control APK.

<p align="center">
  <img src="docs/showcase.jpg" width="300" alt="CarPlay 直连展示 1">
  &nbsp;&nbsp;
  <img src="docs/showcase2.jpg" width="300" alt="CarPlay 直连展示 2">
</p>

---

## 1. 状态

**已在 Toyota Allion / Desay SV 车机上实车跑通完整有线 CarPlay 会话。**
不是只跑通电脑回环；当前主流程是「手机做 USB device，车机做 host」。

已打通 / 已验证：

- USB gadget：iPhone `0x05AC:0x12A8` 描述符、`0x53` / `0x51` 厂商请求、角色切换与重枚举
- iAP2 / MFi 3.0 认证，以及 NCM 网络与设备侧 TCP
- AirPlay：mDNS、RTSP、pair-setup / pair-verify、`/setup`、UDP timing、SETUP stream 110、dataPort
- H.264 视频：MediaCodec 编码、Annex-B 发送、车机解码
- 触控：车机 HID event channel（uuid 2，5 字节触摸报告）→ 虚拟显示坐标 → Android 输入注入
- 音频：`REMOTE_SUBMIX` 采集 + AirPlay 音频流（PCM 48k 首选，AAC-LC 备选），已验证持续发送
  （实测一次会话已发送 31,000+ 个 RTP 包）
- Car+ 界面：OCar 以真实的非零 VirtualDisplay ID 启动，在 `1024×600@129dpi` 虚拟屏上渲染并编码
- 高德地图：卡片点击后把 `UcarMapActivity` 拉到虚拟车机屏；首次协议页期间短暂停掉 OCar 去掉底栏遮挡，
  退出高德后自动恢复 Car+ 桌面
- 应用内返回：虚拟车机屏左上角悬浮玻璃“←”按钮
- “返回车机”：结束 AirPlay 会话并恢复手机 USB
- 手机分辨率保护：运行中持续兜底，helper 退出后由独立 root 守护恢复 `1080×2376 / 480dpi`
- 拔掉 USB 自动断开：检测 `ACTION_POWER_DISCONNECTED` 与 `USB_STATE` 丢失，自动停止会话并恢复 USB / 分辨率
- 统一 APK：界面、Root 服务、daemon、helper、OverlayService、脚本、图标全部打包为一个 APK

当前未实现 / 后续项：

- 无线连接第一阶段：蓝牙 RFCOMM iAP2 监听 / 连接、0x5703 热点凭据与 0x4301 AirPlay 端点解析；
  AirPlay over Wi‑Fi 视频/音频/触控通道下一阶段接入
- 不同车机 / 不同 ColorOS 版本的兼容性适配
- 更多第三方车机 App 的弹窗和全屏行为适配

---

## 2. 工作原理

```
┌──────────────────────────────── Android 手机 (ColorOS 17, KernelSU root) ──────────────────────────────┐
│                                                                                                       │
│  CarPlay 直连 APK (com.n.ocarhost)                                                                    │
│   ├─ MainActivity / CarPlayService / 通知与日志                                                        │
│   ├─ APK assets → /data/local/tmp/carplay/（daemon、.so、dex、脚本）                                   │
│   └─ apk_session.sh (root) 管理会话                                                                │
│                                                                                                       │
│  carplay_usb_daemon                                                                                   │
│   ├─ USB gadget / FunctionFS：iPhone 描述符、0x53/0x51 重枚举、角色切换                               │
│   ├─ iphone_stack：usbmux / Lockdown / TLS / iAP2 / NCM-TCP                                            │
│   └─ AirPlay 会话（airplay_carplay_session）                                                           │
│         RTSP / pair-verify / /setup / SETUP stream 110 / 视频 / 音频 / 触控                            │
│                                                                                                       │
│  OcarCastHost (app_process helper)                                                                    │
│   ├─ VirtualDisplay 1024×600 + MediaCodec H.264 输入 surface                                          │
│   ├─ 通过 OCar Provider 以非零 displayId 启动 Car+ Launcher                                            │
│   ├─ 监听车机 HID 触控并注入虚拟屏；高德跳转；返回车机卡片                                               │
│   └─ 启动 AudioCaptureHost（REMOTE_SUBMIX）采集音频                                                    │
│                                                                                                       │
│  OverlayService (com.n.ocarhost)                                                                      │
│   └─ 虚拟车机屏左上角液态玻璃“←”返回按钮                                                              │
│                                                                                                       │
└───────────────────────────────────────────────────────────────────────────────────────────────────────┘
                                    │ USB-C (device 模式) / NCM + USB
                                    ▼
                     车机 USB 口（原生有线 CarPlay 主机，host 模式）
```

关键点：

- 手机保持在 **USB device / peripheral** 模式，由车机 host 枚举。
- 车机 `/info` 报告显示区为 `1024×600`；OCar 以 `launchDisplayId` + 屏幕尺寸参数启动。
- 应用必须运行在真实的非零虚拟显示 ID 上，使用 `launchDisplayId=0` 时 OCar 会拒绝启动应用。
- 音频使用车机 `dataPort` 发送 RTP，`streamType=100` 为 PCM，`102` 为 AAC；支持
  `nativeAirplayAudioCandidates` 自动选档。
- 该方案下手机主屏保持用户桌面，不修改主屏分辨率；分辨率保护只恢复系统显示模式与密度。

---

## 3. 仓库结构

```
ocarhost/                       OCar 虚拟车机屏 helper + 悬浮返回按钮
  src/com/n/ocarhost/
    OcarCastHost.java           VirtualDisplay / MediaCodec / OCar 启动 / 触控注入 / 高德与返回车机逻辑
    AudioCaptureHost.java       REMOTE_SUBMIX PCM / AAC-LC 采集
    OverlayService.java         虚拟屏悬浮返回按钮
    GlassOverlayButton.java     液态玻璃圆形返回按钮
    HostActivity.java / SurfaceProvider.java / RootBridge.java
  AndroidManifest.xml
  build_host.ps1               构建 helper APK / dex

carplay_app/                    统一 APK 源码与构建
  src/com/n/ocarhost/
    MainActivity.java           Liquid Glass 主界面
    CarPlayService.java         前台服务、Root 授权、资产释放、会话状态
    AssetInstaller.java         APK assets → /data/local/tmp/carplay
    Shell.java                  /system/bin/su -c 执行器
    WirelessActivity.java       无线连接：蓝牙 RFCOMM iAP2 发现、热点与端点解析
    LogActivity.java / LogReader.java
    AuroraBackgroundView.java   极光动态背景
    GlassPanel.java             玻璃卡片
    LiquidButton.java           交互胶囊按钮
    StatusOrbView.java          状态球
    LiquidBottomBar.java        玻璃底部栏
  scripts/apk_session.sh        root 会话守护与清理
  res/                          自适应 / 单色 / 传统图标资源
  AndroidManifest.xml
  build_app.ps1
  make_icon.py
  README.md

scripts/
  start_carplay_wired.sh        手动启动：配置 Apple iPhone gadget、挂 FunctionFS、起 daemon、看门狗
  restore_oppo_usb.sh           恢复原始 OPPO USB（VID/PID、mtp,adb、描述符）
  restore_phone_resolution.sh   恢复手机 FHD 1080×2376 / 480dpi

src/
  carplay_usb_daemon.cpp        主守护进程
  airplay_carplay_session.cpp/.hpp  AirPlay 视频 / 音频 / 触控 / OCar helper 调度
  iphone_stack.cpp/.hpp         usbmux / Lockdown / TLS / iAP2 / NCM
  iap2_protocol.cpp/.hpp        内置 iAP2 引擎（遗留）
  usb_host_iap2.cpp/.hpp        早期 Host 模式（遗留）
  airplay_fallback_h264.inc     自测 H.264 帧

docs/                           协议与阶段说明
bin/                            本地构建产物（不提交）
logs/                           本地日志（不提交）
```

---

## 4. 构建

依赖：

- Android NDK r29（`aarch64-linux-android35-clang++`，C++17）
- Android SDK build-tools 37.0.0、android-36 平台
- JDK 25（`C:\Program Files\Java\jdk-25.0.3`，当前脚本路径）
- 本机准备 `libcardeck_protocol.so`（DiPlay 协议库；仓库不提交第三方二进制）

### 4.1 daemon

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

### 4.2 helper

```powershell
powershell -ExecutionPolicy Bypass -File ocarhost\build_host.ps1
```

产物：`ocarhost\ocarhost.dex`、`ocarhost\ocarhost.apk`。

### 4.3 统一 APK

需要本机已有的以下文件（不在 Git 跟踪范围内）：

- `bin\carplay_usb_daemon`
- `libcardeck_protocol.so`
- `ocarhost\ocarhost.dex`
- `scripts\start_carplay_wired.sh`
- `scripts\restore_oppo_usb.sh`
- `scripts\restore_phone_resolution.sh`

```powershell
powershell -ExecutionPolicy Bypass -File carplay_app\build_app.ps1
```

产物：`carplay_app\CarPlay-APP.apk`（包名 `com.n.ocarhost`，debug 签名）。

---

## 5. 使用

手机要求：ColorOS 17 / OPPO PKJ110、KernelSU root、USB 可切 gadget、`/config/usb_gadget/g1` 可写。

### 5.1 推荐方式：APK

1. 安装 `CarPlay-APP.apk`。
2. 打开 **CarPlay 直连**；若 Root 未授权，点“打开 KernelSU 授权”并在 KernelSU 超级用户中允许
   `com.n.ocarhost`；Root 已授权时状态卡片会显示“已授权”。
3. Root 授权后，**打开 App 会自动开始连接**（也可点“开始连接车机”或轻触状态球手动启动）。
   首次启动会切换 USB gadget，电脑端 ADB 会暂时断开，这是正常的。
4. 手动断开后不会立刻自动重连，并会记住“上次手动断开”：再次打开 App 也不会自动连接，
   点 **开始连接车机** 或状态球即可再次连接（手动连接成功后恢复自动连接）；连接过程中由车机断开则不受影响。
4. 连接后：
   - 车机显示 Car+ 桌面；
   - 音频走车机；
   - 第三方应用左上角出现液态玻璃“←”返回按钮；
   - 高德卡片打开导航；首次协议页按钮不被 Car+ 底栏遮挡；
   - 点“返回车机”卡片结束 AirPlay 会话。
5. 停止：在 APK 点“断开连接”、点通知栏“停止”，或点车机上的“返回车机”。

### 5.2 手动脚本方式（调试用）

```sh
adb push bin/carplay_usb_daemon /data/local/tmp/carplay/
adb push scripts/start_carplay_wired.sh scripts/restore_oppo_usb.sh \
         scripts/restore_phone_resolution.sh /data/local/tmp/carplay/
adb shell su -c 'chmod 755 /data/local/tmp/carplay/*.sh /data/local/tmp/carplay/carplay_usb_daemon'

# 手机上以 root 运行；timeout 单位秒，到时会自动 restore
/system/bin/sh /data/local/tmp/carplay/start_carplay_wired.sh --timeout 3600
```

日志：`/data/local/tmp/carplay/daemon.log`、`start.log`、`ocarhost.log`、`apk_session.log`。

### 5.3 自测

```sh
/data/local/tmp/carplay/carplay_usb_daemon --selftest-m3       # AirPlay 回环自测
/data/local/tmp/carplay/carplay_usb_daemon --selftest-iphone   # usbmux/Lockdown/iAP2 自测
```

---

## 6. 已知事项

- **无线连接**：当前已完成蓝牙 RFCOMM iAP2 发现与 0x5703/0x4301 参数解析（`WirelessActivity`），
  支持启动 iPhone 角色 iAP2 服务等待 WinPlay/测试台回连，或点击已配对车机发起连接；
  AirPlay over Wi‑Fi 的视频、音频、触控和 mDNS ctrl 会话仍在接入中。
- **高德首次协议页**：打开高德时临时 `force-stop com.oplus.ocar` 移除 Car+ 底栏遮挡；
  高德退出后 helper 会自动重启 OCar 桌面。协议确认一次后可正常使用。
- **返回车机**：点应用页“返回车机”卡片会向 daemon 发送 `SIGTERM` 结束 AirPlay 会话并恢复 USB；
  具体车机是否立即回到原界面取决于车机自身策略。
- **OCar 首页分页**：Car+ 多应用页面滑动仍沿用 OCar 自身分页逻辑，回主页面以 OCar 的 Home 按钮为准。
- **分辨率保护**：APK / helper 会保存并恢复 `oplus_customize_screen_resolution_adjust` 与 `wm density`；
  `restore_oppo_usb.sh` 已移除 `wm size reset` / `wm density reset`，避免清理时覆盖 480dpi。
- **USB 拔出自动断开**：CarPlayService 监听电源断开广播，并在运行中 USB 连接持续丢失时兜底执行自动停止；
  自动停止不会写入“手动断开暂停自动连接”标记，恢复后重新打开 App 仍可自动连接。
- `libcardeck_protocol.so`、日志、抓包、签名私钥、第三方二进制不提交到仓库。
- 早期 USB Host 模式代码（`usb_host_iap2.cpp` / `iap2_protocol.cpp`）仅作为遗留参考保留。
