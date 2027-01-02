# CarPlay 直连 APK（`com.n.ocarhost` · V2.1.32）

一个 APK 集成：Liquid Glass 控制界面、有线/无线双模连接、三车机引擎切换（OPPO Car+ / 小米 CarWith / 自研 iOS 27 液态玻璃 CarPlay）、Root 会话守护、USB Gadget 启动与恢复、AirPlay daemon、虚拟车机屏 helper、远程音频采集、分辨率保护、车机应用管理与实时日志。

## 核心功能

- **有线 + 无线双模连接**：
  - 有线 USB-NCM（iPhone USB 描述符 + MFi/iAP2 + CarPlay AirPlay）
  - 无线 CarPlay（蓝牙 RFCOMM iAP2 发现与凭据解析 + Wi-Fi AirPlay 视频/音频/触控全链路 + 多车型档案）
- **三引擎车机系统切换**（`CarSystemActivity`）：
  - **自研 iOS 27 Liquid Glass CarPlay**：原厂侧边透明胶囊 Dock、嵌入式圆角副屏应用视口、高德实时地图卡片（支持卡片内拖动）、日历与 ColorOS 17 计时器实时活动智能叠放、小组件页、AuraPlay/MediaSession 音乐与 60fps 同步歌词、通话紧凑胶囊、微信/短信横幅与中文 TTS 播报、语音助手、12 项原厂风格设置、方向盘/旋钮焦点导航。
  - **OPPO Car+（OCar）**：原生虚拟屏启动、高德卡片跳转与协议页防遮挡。
  - **小米 CarWith**：原生桥接投屏、完整触控与音频通道。
- **车机应用管理**（`CustomAppsActivity`）：自由选择显示在自研 CarPlay 桌面的第三方应用，支持 Android 15/16/17 强制横屏全宽适配。
- **V2.1.30–V2.1.32 新增特性**：
  - **OEM 返回原车图标**：原厂车标风格液态玻璃图标（默认/深色/透明三套风格），一键退出有线/无线 CarPlay 会话返回原车系统。
  - **应用排序与隐藏内置图标**：车机端与手机端双向实时支持内置+第三方应用 `▲ / ▼` 混排排序、隐藏/恢复内置图标（`设置` 常驻防误藏）与「恢复默认」。
  - **OCar+ / CarWith 全生态内置应用**：导航、36+ 音频应用、腾讯会议/飞书/钉钉/Zoom/米家/天气等专属内置图标与消息 TTS 白名单，抖音/快手全系方向盘滑动切视频，`OcarSelfUiApp` 逐分辨率自适应 DPI。
- **Liquid Glass 手机端界面**：极光动态背景、半透明毛玻璃卡片、状态球、带底部渐变防遮罩的悬浮毛玻璃导航栏（连接 / 无线 / 车机系统 / 日志），显示当前版本号 `V2.1.32`。

## 构建

需要本机 Android SDK、JDK 25 及以下运行时输入文件：
- `..\bin\carplay_usb_daemon`
- `..\libcardeck_protocol.so`
- `..\ocarhost\ocarhost.dex`
- `..\scripts\start_carplay_wired.sh`
- `..\scripts\restore_oppo_usb.sh`
- `..\scripts\restore_phone_resolution.sh`

执行：
```powershell
cmd /c "powershell -NoProfile -ExecutionPolicy Bypass -File .\build_app.ps1"
```

输出：`CarPlay-APP.apk`（包名 `com.n.ocarhost`）。
