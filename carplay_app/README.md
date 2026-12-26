# CarPlay 直连 APK（com.n.ocarhost）

一个 APK 集成：控制界面、Root 会话服务、USB gadget 启动/恢复、AirPlay daemon、OCar 虚拟车机屏 helper、悬浮返回按钮、音频采集、分辨率保护和日志。

<p align="center">
  <img src="../docs/showcase.jpg" width="300" alt="CarPlay 直连展示 1">
  &nbsp;&nbsp;
  <img src="../docs/showcase2.jpg" width="300" alt="CarPlay 直连展示 2">
</p>

## 使用

1. 安装 `CarPlay-APP.apk`。
2. 首次打开如果显示 `Root：未授权`，点 **打开 KernelSU 授权**，在 KernelSU 的
   “超级用户”里给 **CarPlay 直连（com.n.ocarhost）** 打开权限；也可以直接点
   “开始连接车机”触发授权后允许。
3. 打开 App 并完成 Root 授权后会自动开始连接；也可以手动点 **开始连接车机** 或状态球。
   手动断开后会记住暂停自动连接：重新打开 App 不会自动连接，点 **开始连接车机** 可手动重连并恢复自动连接。
4. 连接过程中：
   - 车机显示 Car+（OCar）桌面；
   - 声音走 AirPlay 到车机；
   - 手机分辨率在后台保持 1080×2376 / 480dpi；
   - 第三方应用左上角有半透明“←”悬浮返回按钮；
   - 高德打开时会暂时关闭 Car+ 桌面栏，协议页按钮可点；退出高德后自动回 Car+。
5. 停止：在 App 点 **断开连接**，或点通知栏里的 **停止**，或直接点车机上的
   “返回车机”卡片。

## 当前版本功能

- 有线 USB 直连（iPhone USB profile + MFi/iAP2 + CarPlay AirPlay）
- Car+ 虚拟车机屏（VirtualDisplay + MediaCodec H.264）
- 触摸/拖动注入
- REMOTE_SUBMIX 音频采集，PCM 48k / AAC 自动选档
- 手机分辨率自动保护（运行中持续检查 + helper 退出后的独立守护进程）
- 高德导航跳转到虚拟车机屏
- 高德首次协议页不被 Car+ 底栏遮挡（高德在前台时暂时停掉 OCar，退出后恢复）
- “返回车机”卡片结束 AirPlay 会话并恢复手机 USB
- 左上角悬浮返回按钮（第三方应用返回 / 高德退出 / OCar 页面 BACK）
- 日志查看器
- **无线连接第一阶段**：蓝牙 RFCOMM iAP2 发现（iPhone 角色监听 / 已配对车机连接）、0x5703 热点凭据与 0x4301 AirPlay 端点解析；AirPlay over Wi‑Fi 下一阶段接入
- **Liquid Glass 风格界面**：极光渐变背景、半透明玻璃卡片与高光边、可交互的胶囊按钮、圆形状态球、悬浮玻璃底部栏（连接/日志/无线）
- **交互反馈**：按钮按压回弹缩放、触点高光、玻璃底栏按压反馈、状态球旋转渐变环、日志实时刷新
- **应用图标**：极光玻璃圆球 + 白色车头 + 玻璃高光，支持自适应图标与单色主题图标

## 视觉设计

界面参考 Kyant 的 Backdrop / AndroidLiquidGlass 风格：以柔和、可流动的背景作底，半透明表面叠加高光边和顶部反光，
交互控件采用胶囊/圆角体系，按压时缩放并让触点产生高光。实现为原生 Android View 自绘（不引入 Compose 依赖），
因此构建仍然只需要 Android SDK + JDK。

## 图标

`res/mipmap-*` 下为各密度的自适应图标层（背景、前景、单色）与传统圆角/圆形图标；
`icon-preview.png` 为 512px 预览，`make_icon.py` 可重新生成图标。

## 构建

需要本机 Android SDK、JDK 25（当前脚本路径）以及以下运行时输入文件：

- `..\bin\carplay_usb_daemon`
- `..\libcardeck_protocol.so`
- `..\ocarhost\ocarhost.dex`
- `..\scripts\start_carplay_wired.sh`
- `..\scripts\restore_oppo_usb.sh`
- `..\scripts\restore_phone_resolution.sh`

执行：

```powershell
powershell -ExecutionPolicy Bypass -File .\build_app.ps1
```

输出：`CarPlay-APP.apk`（包名 `com.n.ocarhost`，debug 签名）。

## 代码结构

- `src/com/n/ocarhost/MainActivity.java`：主界面
- `CarPlayService.java`：前台服务、Root 命令、资产释放、状态通知
- `AssetInstaller.java`：把 APK assets 拷贝到 `/data/local/tmp/carplay`
- `WirelessActivity.java` / `WirelessController.java` / `WirelessIap2Session.java`：蓝牙 RFCOMM iAP2 无线链路与端点解析
- `LogActivity.java` / `LogReader.java`：日志查看
- `Shell.java`：`/system/bin/su -c` 执行器
- `scripts/apk_session.sh`：root 会话守护脚本，管理
  `start_carplay_wired.sh`、daemon 生命周期和恢复
- 复用 `ocarhost/src/com/n/ocarhost` 现有 helper/Overlay 代码

## 说明

- 不依赖 LSPosed，不需要单独的 KernelSU 模块；只使用手机已有的 KernelSU Root 授权。
- `ocarhost.dex` 作为 asset 保留，是为了 daemon 仍通过
  `CLASSPATH=/data/local/tmp/carplay/ocarhost.dex app_process ...` 启动 helper；
  主 APK 自身也包含同一套 helper 类和 OverlayService。
- 无线连接目前完成蓝牙 RFCOMM iAP2 发现与参数解析；AirPlay over Wi‑Fi 视频/音频/触控仍在接入。
