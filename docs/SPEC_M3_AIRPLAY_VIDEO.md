# 里程碑 3 工程架构与开发规范 (`SPEC_M3_AIRPLAY_VIDEO.md`)

## 1. 里程碑 3 目标
在里程碑 1（USB Device iPhone 伪装 + `0x53/0x51` 角色翻转）和里程碑 2（USB Host `usbdevfs` iAP2 驱动 + 双擎 MFi/CarPlay 握手 + CDC-NCM 虚拟网卡拉起）的基础上，完整打通 **USB-NCM 网络层上的 CarPlay/AirPlay 会话发现、RTSP/HomeKit 控制与配对、ColorOS 17 实时 H.264 屏幕投屏推流（128B AirPlay Screen 帧协议）以及车机触控 HID 回注**：

1. **轻量级无 JVM 的 `FakeJniEnv` 桥接器 (`src/airplay_carplay_session.hpp` / `.cpp`)**：
   - `/data/local/tmp/carplay/libcardeck_protocol.so` 导出了完整的 `Java_io_github_shaonialife_cardeck_protocol_NativeBridge_nativeAirplay*`、`nativePairing*`、`nativeMedia*` 符号。
   - 这些 Rust JNI 包装函数仅使用了 `<jni.h>` `JNINativeInterface` 函数表中的基础内存/数组/字符串槽位：
     - `FindClass` (`0x030`), `ThrowNew` (`0x070`), `ExceptionCheck` (`0x720`), `ExceptionClear` (`0x088`)
     - `NewStringUTF` (`0x538`), `GetStringUTFChars` (`0x548`), `ReleaseStringUTFChars` (`0x550`), `GetStringUTFLength` (`0x540`)
     - `GetArrayLength` (`0x558`), `NewObjectArray` (`0x560`), `GetObjectArrayElement` (`0x568`), `SetObjectArrayElement` (`0x570`)
     - `NewByteArray` (`0x580`), `GetByteArrayElements` (`0x5c0`), `ReleaseByteArrayElements` (`0x600`), `GetByteArrayRegion` (`0x640`), `SetByteArrayRegion` (`0x680`)
   - 在纯 C++ 守护进程中构建线程局部或会话作用域的 `FakeJniEnv`（自定义 `FakeJniObject` 承载 `std::string` 与 `std::vector<uint8_t>`），无需启动 JVM 即可直接通过 `dlsym` 调用 `libcardeck_protocol.so` 中的全部 AirPlay / HomeKit Pairing / H.264 封包 (`nativeMediaAvcC`, `nativeMediaPackNals`, `nativeAirplayScreenBuildConfigHeader`, `nativeAirplayScreenSealFrame`, `nativeAirplayScreenKeepAliveFrame`) 与 HID 解析 (`nativeAirplayHidDispatch`) 原语！

2. **USB-NCM 车机端点发现与 `_carplay-ctrl._tcp` 控制邀请服务**：
   - **mDNS / Bonjour 多播发包与监听（UDP 端口 `5353`，IPv4 `224.0.0.251` / IPv6 `ff02::fb`）**：
     - 在激活的 NCM 网卡（如 `usb0` / `ncm0`）上周期性广播 `_carplay-ctrl._tcp.local.` 服务（实例名 `sender`，TXT 记录 `id=<bluetooth_mac>`、`srcvers=950.7.1`，指向本机监听的 TCP `ctrl_port`），同时发送 PTR 查询 `_airplay._tcp.local.` 探测车机的 AirPlay 端口（通常为 `7000` 或 `5000`）与 IPv6/IPv4 地址。
     - 同时监听 TCP `ctrl_port`，当车机发起 `GET /ctrl-int/1/connect` 请求时，调用 `nativeAirplayCtrlKind` + `nativeAirplayCtrlRespond`（或内置 HTTP 200 响应器）回复 `HTTP/1.1 200 OK`，并记录车机源 IP 地址作为 AirPlay 目标主机。
     - 结合里程碑 2 落盘的 `/data/local/tmp/carplay/session_endpoint.txt`、NCM 网卡邻居表（`ip -6 neigh show dev <ifname>` / `/proc/net/arp`）以及常见车机 AirPlay 端口（`7000`, `5000`）主动探测，确保无论车机走 mDNS 邀请还是直接开放端口都能自动锁定车机 `host:port`。

3. **AirPlay / CarPlay RTSP 会话与 128 字节屏幕视频流引擎**：
   - **Timing UDP 服务**：绑定本机 UDP 端口 `timing_port`，收到车机 NTP 时钟同步包时调用 `nativeAirplayTimingRespond`（或内置 32 字节 NTP 响应）回包。
   - **RTSP 控制与配对状态机**：
     - 连接车机 AirPlay TCP 端口后，支持双模式驱动：
       1. **`libcardeck_protocol.so` 固件引擎路径**：通过 `FakeJniEnv` 调用 `nativePairingIdentityKeyPair`、`nativeAirplayCreate`、`nativeAirplaySetIdentityEx`、`nativeAirplaySetTimingPort`、`nativeAirplayInfo`、`nativeAirplayOnBytes`、`nativeAirplayTakeOutbound`、`nativeAirplayStartPairing`、`nativeAirplaySetupAuto`、`nativeAirplaySetupPlan`、`nativeAirplayKeepAlive`；
       2. **内置 C++ RTSP + 128B 视频封包引擎路径**：支持完整解析 `/info`、RTSP `SETUP`（streamType `110` 屏幕流获取 `dataPort`、`eventPort`、`timingPort`）、`RECORD`、周期性 `POST /feedback` 保活。
   - **ColorOS 17 实时 H.264 屏幕采集与推流 (`VideoStreamSender`)**：
     - 连上车机返回的屏幕流 TCP `dataPort`（设置 `TCP_NODELAY`）后：
     - **H.264 数据源**：
       - 真机实时模式：先执行 `input keyevent 224` (`KEYCODE_WAKEUP`) 唤醒屏幕防止 `UNASSIGNED_LAYER_STACK`，再通过 `popen("screenrecord --output-format=h264 --time-limit 0 --size 1280x720 --bit-rate 6000000 -", "r")` 实时读取骁龙 8 Elite 硬件编码器输出的 Annex-B H.264 NAL 裸流；
       - 内置兜底/自检关键帧：内置一段合法的 1280×720 H.264 Annex-B `SPS (0x67)` + `PPS (0x68)` + `IDR (0x65)` 字节流，确保在流建立瞬间（或屏幕未唤醒/自检模式下）立即在 100ms 内发出首帧 `VideoConfig` 与 `IDR` 关键帧，绝不触发车机 2 秒黑屏看门狗断连！
     - **AirPlay Screen 128 字节帧头协议**：
       - **首包 `VideoConfig` (`opcode = 1`, 明文)**：使用 `nativeMediaAvcC`（或内置 Annex-B SPS/PPS 转 ISO 14496-15 `avcC` 转换器）生成 `avcC` body，拼接 128 字节头（`[0..3]=u32LE(body_len)`, `[4]=0x01`, `[6]=flags`, `[8..15]=u64LE(ntp_ts)`, `[40..43]=f32LE(width)`, `[44..47]=f32LE(height)`）+ `avcC` 发送给车机；
       - **视频帧 `VideoFrame` (`opcode = 0`)**：使用 `nativeMediaPackNals`（或内置 Annex-B 起始终止码转 `4B BE length` 前缀 NAL 打包器）打包 H.264 帧，通过 `nativeAirplayScreenSealFrame`（或内置 128B 帧头封装器）生成 `128B header + payload` 写入 `dataPort`；
       - **每秒保活帧 `ScreenKeepAlive` (`opcode = 2`)**：每 1000ms 调用 `nativeAirplayScreenKeepAliveFrame`（或构造 128 字节 `opcode=2` 空帧）发送，防止车机 10 秒超时重置。

4. **车机触控 HID 事件解析与 Android 触控回注 (`TouchInputInjector`)**：
   - 当收到车机事件通道 / iAP2 `0x6802 (AccessoryHIDReport)` 或 RTSP 事件端口的触控报告时：
     - 调用 `nativeAirplayHidDispatch(descriptor, report)`（或内置 HID Touch 报告解析器）得到 `{"kind":"touch","contacts":[{"slot":0,"x":...,"y":...,"down":true|false}]}`；
     - 将车机画布坐标 `(x, y)` 按比例映射到手机物理分辨率（或默认 `1280x720 -> 1264x2780`），优先通过 `/dev/uinput` 虚拟多点触控屏（或后台常驻 `/system/bin/sh` 管道注入 `input tap` / `input swipe`）回注到 ColorOS 17 系统。

5. **里程碑 3 全链路自检 (`--selftest` / `--selftest-m3`)**：
   - 在手机无车机连接时，运行 `/data/local/tmp/carplay/carplay_usb_daemon --selftest` 同时执行：
     - **M2 自检**：iAP2 Link + MFi 单向认证 + `0x4300/0x4301` 会话闭环；
     - **M3 自检**：
       1. 验证 `FakeJniEnv` 成功无 JVM 调用 `libcardeck_protocol.so` 的 `nativeVersion`、`nativeHello`、`nativeMediaAvcC`、`nativeMediaPackNals`、`nativeAirplayScreenKeepAliveFrame`、`nativeAirplayCtrlKind`、`nativeAirplayCtrlRespond`、`nativeAirplayTimingRespond`、`nativeAirplayHidDispatch`；
       2. 在本地回环 (`127.0.0.1`) 启动模拟车机 AirPlay RTSP Server + Screen DataPort Receiver，跑通一次完整的：`GET /ctrl-int/1/connect` 邀请响应 → UDP Timing 同步 → RTSP `/info` + `SETUP (streamType=110)` + `RECORD` → Screen `dataPort` 接收 `128B VideoConfig (opcode=1, avcC)` + `128B VideoFrame (opcode=0, 4B-BE NALs)` + `128B KeepAlive (opcode=2)` → HID 触控报告解析出 `slot/x/y/down`！
       3. 全部通过后打印 `M3 AIRPLAY/VIDEO SELFTEST PASSED` 与 `SELFTEST PASSED`！

---

## 2. 交付物与代码结构要求
1. 新增 `src/airplay_carplay_session.hpp` & `src/airplay_carplay_session.cpp`：实现 `FakeJniEnv`、mDNS/ctrl-int 发现与邀请服务、Timing UDP 服务、AirPlay RTSP + 128B H.264 视频推流器（含 `screenrecord` 硬件编码管道与内置 SPS/PPS/IDR 关键帧）、HID 触控解析回注器以及 `run_airplay_m3_selftest()`。
2. 更新 `src/carplay_usb_daemon.cpp`：
   - 在 `--selftest` 模式下依次运行 `run_iap2_selftest()` 与 `run_airplay_m3_selftest()`；也支持单独传 `--selftest-m3`；
   - 在 USB Host iAP2 握手到达 `0xAA05` / `0x4300` / `0x4301` 且 NCM 网卡就绪后，自动启动 `AirPlayCarPlaySession` 后台线程，协同推进 CarPlay 投屏。
3. 更新 `build.bat`：将 `src/carplay_usb_daemon.cpp`、`src/usb_host_iap2.cpp`、`src/iap2_protocol.cpp`、`src/airplay_carplay_session.cpp` 一起编译链接为 `bin/carplay_usb_daemon`，确保零错误、零警告。
