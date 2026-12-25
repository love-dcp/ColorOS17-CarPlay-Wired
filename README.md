# ColorOS 17 直连 CarPlay（USB Gadget iPhone 仿真）

> 把一台 **ColorOS 17 / OPPO（PKJ110，骁龙 8 Elite SM8750，KernelSU）** 手机伪装成
> **USB iPhone 发送端**，直接插到**原生支持有线 CarPlay 的车机 USB 口**上，与车机
> 完成 iPhone 侧的 USB 枚举切换、usbmux / Lockdown TLS / carkit iAP2 握手以及
> NCM + AirPlay 会话。

> **English** — Turn an Android phone (ColorOS 17 / OPPO PKJ110, rooted with KernelSU)
> into a USB iPhone sender: expose iPhone USB descriptors through configfs +
> FunctionFS, follow the head unit's vendor mode-switch handshake, and implement
> the usbmux / Lockdown(TLS) / carkit-iAP2 / NCM / AirPlay stack in userspace.

---

## 1. 状态（重要）

**实验性项目，尚未在实车上跑通完整 CarPlay 会话。**

已打通 / 已验证：

- FunctionFS v2（FS/HS/SS）从用户态写描述符；configfs 重新拼装 gadget（不需要重启）
- 车机把手机认成 iPhone，并发出 `0x53` / `0x51` 厂商请求（USB 保持 device 模式）
- 根据 `0x51` 重枚举成「类真 iPhone 的 6 个配置」布局（含内核 `ncm` 函数的 CDC 功能描述符）
- 车机重新枚举并选中配置；手机侧的事件线程、EP1/EP2、NCM 线程全部就绪
- 用户态 iPhone 协议栈 `iphone_stack`（usbmux / Lockdown plist / TLS / iAP2 / NCM-TCP）
  通过自带 `--selftest-iphone` 自测
- AirPlay 控制器会话（RTSP / pair-setup / pair-verify / auth-setup / 视频流）在电脑上
  跑过 M3 loopback 自测

当前卡点：

- 车机在 6 配置布局里自动选的是 **config 2**，并且在 `0x53` 回复 `1` 时不断发 `0x51`
  要求重新切换；回复其它值时车机直接静默。正在探测能令车机切换到 **config 6
  （CarPlay 配置）** 或进入 usbmux 的应答值。详见 [`docs/PROTOCOL.md`](docs/PROTOCOL.md)。

---

## 2. 工作原理

```
┌──────────────────────────── Android 手机 (ColorOS 17, root) ───────────────────────────┐
│                                                                                         │
│  carplay_usb_daemon                                                                     │
│   ├─ USB gadget 层: /config/usb_gadget/g1 (configfs) + FunctionFS v2 描述符写入         │
│   │     iphone profile  : 1 配置 = PTP + Apple Mobile Device (0xFF/0xFE/0x02)            │
│   │     carplay profile : 6 配置 (见 docs/PROTOCOL.md)，b.6 = PTP + USBMUX +            │
│   │                       AppleUSBEthernet + 2×NCM (内核 ncm 函数)                     │
│   │     EP0 厂商请求     : 0x53 (查询) / 0x51 (切换并重枚举) / 0x52 等                  │
│   ├─ iphone_stack (用户态 iPhone 协议层)                                                │
│   │     usbmux (version / setup / TCP) → Lockdown (plist, TLS via 系统 BoringSSL)       │
│   │     → carkit iAP2 (LINK + CSM: 0x1D00/0xAA00…/0x4300/0x4301)                        │
│   │     → NCM 设备侧 IPv6/TCP（或 TAP `ncm0` 桥接内核协议栈）                          │
│   └─ AirPlay 控制器会话 (airplay_carplay_session)                                       │
│         RTSP / pair-setup / pair-verify / auth-setup / 音频视频流 / 触控 HID             │
│                                                                                         │
└─────────────────────────────────────────────────────────────────────────────────────────┘
                                   │  USB-C (device 模式)
                                   ▼
                     车机 USB 口（原生有线 CarPlay 主机，host 模式）
```

- **不切 USB Host**：手机始终做 USB device，由车机 host 枚举并最终选中 CarPlay 配置。
- 早期还实现过「手机切 Host 去连车机」的路线（`usb_host_iap2.cpp` / `iap2_protocol.cpp`），
  现在作为遗留代码保留，主流程不使用。

---

## 3. 仓库结构

```
src/
  carplay_usb_daemon.cpp      主守护进程：gadget / FunctionFS / 6 配置重枚举 / 厂商请求 / 线程
  iphone_stack.cpp/.hpp       用户态 iPhone 协议栈：plist、TLS、usbmux、Lockdown、iAP2、NCM
  airplay_carplay_session.cpp/.hpp  AirPlay 控制器会话（RTSP/配对/流/触控），含 FakeJniEnv
  airplay_fallback_h264.inc   测试用 H.264 帧数据
  iap2_protocol.cpp/.hpp      内置 iAP2 链路/CSM 引擎（Host 模式遗留）
  usb_host_iap2.cpp/.hpp      USB Host (usbdevfs) 侧 iAP2 设备发现（遗留）
scripts/
  start_carplay_wired.sh      启动脚本：配置 Apple 身份 gadget、挂 FunctionFS、起 daemon、看门狗自动还原
  restore_oppo_usb.sh         还原原始 OPPO USB 配置（VID 22D9:2769 / mtp,adb）
docs/
  PROTOCOL.md                 车机 USB 切换握手与配置布局的实测记录
  SPEC_M1_USB_DAEMON.md       里程碑 1 设计（USB device 伪装 + 0x53/0x51）
  SPEC_M2_HOST_IAP2.md        里程碑 2 设计（Host 模式 iAP2，遗留）
  SPEC_M3_AIRPLAY_VIDEO.md    里程碑 3 设计（AirPlay 视频/触控）
build.bat / build.sh          构建设备端可执行文件
```

---

## 4. 构建

依赖：Android NDK（r29 实测，`aarch64-linux-android35-clang++`），C++17，只链接 `libdl`。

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

产物：`bin/carplay_usb_daemon`（arm64 静态 libstdc++，约 3.4 MB）。

---

## 5. 部署与使用

手机要求（参考环境：OPPO PKJ110 / ColorOS 17 / KernelSU root）：

- root 可用（KernelSU），`/config/usb_gadget/g1` 可写
- 内核带 `libcomposite`、`usb_f_fs`（FunctionFS）、`usb_f_ncm`（或 `ncm` 函数）
- 系统 BoringSSL：`/apex/com.android.conscrypt/lib64/libssl.so`、`libcrypto.so`

### 5.1 设备端文件

全部放在 `/data/local/tmp/carplay/`：

```
carplay_usb_daemon
start_carplay_wired.sh
restore_oppo_usb.sh
iphone_device_pub_pkcs1.pem    # Lockdown DevicePublicKey (PKCS#1 "RSA PUBLIC KEY")
iphone_device_cert.pem         # 自签证书 (X.509)
iphone_device_key.pem          # 对应私钥 (TLS 用)
```

身份文件自行生成（**不要把它们提交到仓库**）：

```sh
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out iphone_device_key.pem
openssl req -new -x509 -key iphone_device_key.pem -out iphone_device_cert.pem \
    -days 3650 -subj "/CN=iPhone-Device"
openssl rsa -in iphone_device_key.pem -RSAPublicKey_out -out iphone_device_pub_pkcs1.pem
chmod 600 iphone_device_key.pem
```

### 5.2 启动 / 还原

```sh
adb push bin/carplay_usb_daemon /data/local/tmp/carplay/
adb push scripts/start_carplay_wired.sh scripts/restore_oppo_usb.sh /data/local/tmp/carplay/
adb push iphone_device_*.pem /data/local/tmp/carplay/
adb shell su -c 'chmod 755 /data/local/tmp/carplay/*.sh /data/local/tmp/carplay/carplay_usb_daemon'

# 在手机上（MT 管理器终端 / adb shell su）：
/system/bin/sh /data/local/tmp/carplay/start_carplay_wired.sh 120
```

- `120` 是看门狗秒数；到点或收到 INT/TERM 会自动调用 `restore_oppo_usb.sh` 还原 USB，
  恢复 adb（`mtp,adb`）。
- 也可以随时手动还原：

```sh
/system/bin/sh /data/local/tmp/carplay/restore_oppo_usb.sh
```

- 日志：`/data/local/tmp/carplay/daemon.log`、`start.log`。

脚本说明：

- `start_carplay_wired.sh [timeout] [--usb-profile iap2|iphone|carplay] [--timeout N]`：
  `iphone` 为默认（先以 PTP + Apple Mobile Device 枚举，等车机 `0x51` 后重枚举为 6 配置）。
- 环境变量 `CARPLAY_EXTRA_ARGS` 可以附加守护进程参数（例如 `--test-carplay-reenum`）。

### 5.3 守护进程自测

```sh
/data/local/tmp/carplay/carplay_usb_daemon --selftest-iphone   # usbmux/Lockdown/iAP2 单元自测
/data/local/tmp/carplay/carplay_usb_daemon --selftest          # iAP2 + M3 回环自测
/data/local/tmp/carplay/carplay_usb_daemon --selftest-m3       # AirPlay 回环
/data/local/tmp/carplay/carplay_usb_daemon --dump-usb          # 切 Host 枚举 USB 设备（需要车机/对端 host）
```

---

## 6. 已知问题 / 待办

- **车机切不到 config 6**：见 [`docs/PROTOCOL.md`](docs/PROTOCOL.md)，正在探测 `0x53`
  的应答语义；目前能确认车机在 6 配置下自选 config 2。
- 6 配置下第二次重枚举时偶发 `UDC <- none` 阻塞数十秒。
- `airplay_carplay_session` 的 Rust 引擎路径依赖 DiPlay 的 `libcardeck_protocol.so`
  （本仓库不包含该文件，改用内置 C++ 引擎即可）。
- iAP2 认证（0xAA02/0xAA03）目前是占位/单通实现，未接真实 MFi 协处理器。

---

## 7. 参考

- [DiPlay-Legacy-Android](https://gitee.com/JingRuirui/DiPlay-Legacy-Android) —— 反向方向
  （安卓做接收端、iPhone 做发送端）的实现，本项目参考了其 usbmux/Lockdown/iAP2 细节。
- [DiPlay README 中文](https://github.com/shihabal3amri/DiPlay/blob/main/README.zh-CN.md)

本仓库不包含任何第三方二进制或私钥；`libcardeck_protocol.so`、DiPlay APK、日志、
分析用的参考仓库与抓包均未提交。
