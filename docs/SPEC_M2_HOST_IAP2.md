# 里程碑 2 工程架构与开发规范 (`SPEC_M2_HOST_IAP2.md`)

## 1. 里程碑 2 目标
在里程碑 1（Device 态 iPhone 伪装 + `0x53/0x51` 响应 + Role Switch 切换为 USB Host）的基础上，完整打通 **手机切换为 USB Host 后的全链路有线 iAP2 握手、MFi 认证、CarPlay 会话启动及 CDC-NCM 虚拟网卡激活**：

1. **USB Host 态车机 iAP2 Bulk 端点自动发现与 `usbdevfs` 零依赖驱动**：
   - 当手机切换为 USB Host 后，丰田亚洲狮车机（或其它 CarPlay 车机）会作为 USB Device 挂载到 `/sys/bus/usb/devices/` 下。
   - 守护进程自动扫描所有非 Root Hub 的 USB 设备接口，匹配车机的 **iAP2 接口**：
     - 优先匹配：`bInterfaceClass == 0xFF` 且 `bInterfaceSubClass == 0xF0`（Apple MFi/iAP2 接口）；
     - 备选匹配：`bInterfaceClass == 0xFF` 且包含一对 Bulk IN + Bulk OUT 端点的接口（排除 CDC-NCM 接口 `0x02/0x0D` 和 `0x0A`）。
   - 解析该设备在 `/sys/bus/usb/devices/<dev>/busnum` 和 `devnum`，打开对应的 `/dev/bus/usb/%03d/%03d` 字符设备节点。
   - 读取设备与配置描述符，自动遍历找到目标 `interface_number`、`alt_setting`、`ep_in_addr` (`0x80 | n`)、`ep_out_addr` (`0x00 | n`)。
   - 使用 `<linux/usbdevice_fs.h>` 标准 `ioctl`：
     1. `USBDEVFS_DISCONNECT`（通过 `USBDEVFS_IOCTL` 如果有内核驱动占用了该接口则先解绑，绝不能解绑 CDC-NCM 接口！）；
     2. `USBDEVFS_CLAIMINTERFACE` 声明接管 iAP2 接口；
     3. 如果 `alt_setting != 0`，调用 `USBDEVFS_SETINTERFACE`；
     4. 封装 `usb_host_bulk_write(const uint8_t* data, size_t len, int timeout_ms)` 和 `usb_host_bulk_read(uint8_t* buf, size_t max_len, int timeout_ms)`（基于 `ioctl(fd, USBDEVFS_BULK, &bulk_transfer)`）。

2. **双擎 iAP2 + MFi + CarPlay Session 协议栈（`libcardeck_protocol.so` 固件引擎 + C++ 内置状态机双保险）**：
   - 我们已在 `G:/CarPlay/libcardeck_protocol.so`（运行时部署在 `/data/local/tmp/carplay/libcardeck_protocol.so`）准备了完整的 Apple `accessoryd` 固件级 Rust 协议库，导出以下纯 C ABI 函数（可通过 `dlopen` + `dlsym` 动态加载）：
     ```cpp
     typedef void (*cardeck_tx_cb_t)(const uint8_t* data, size_t len, void* user_data);
     typedef void (*cardeck_event_cb_t)(int32_t msg_id, const uint8_t* data, size_t len, void* user_data);

     uint64_t cardeck_session_create(uint64_t device_endpoint);
     void     cardeck_session_destroy(uint64_t handle);
     void     cardeck_transport_set(uint64_t handle, cardeck_tx_cb_t cb, void* user_data);
     void     cardeck_session_set_event_sink(uint64_t handle, cardeck_event_cb_t cb, void* user_data);
     void     cardeck_session_bt_attached(uint64_t handle);
     int32_t  cardeck_session_feed(uint64_t handle, const uint8_t* data, size_t len);
     int32_t  cardeck_session_tick(uint64_t handle);
     int32_t  cardeck_session_link_ready_handle(uint64_t handle);
     int32_t  cardeck_session_start_identification(uint64_t handle);
     void     cardeck_session_flow_start(uint64_t handle, const char* bluetooth_mac, const char* device_name);
     ```
   - **同时编写 C++ 原生内置 iAP2 状态机 (`src/iap2_host_engine.hpp` / `.cpp`)**（可通过 `--engine auto|rust|builtin` 切换，默认 `auto` 优先加载 `libcardeck_protocol.so` 并辅以内置解析日志；若选 `builtin` 或 `.so` 未加载则由 C++ 内置状态机独立驱动）：
     - **Layer 1 (Link 层)**：
       - 连接打开后立即发送 6 字节探测帧 `FF 55 02 00 EE 10`；
       - 收到车机的 `FF 55 02 00 EE 10` 后回复 `FF 55 02 00 EE 10` 并发送 SYN（或若收到车机的 `FF 5A ...` 纯 SYN `control=0x80`，则**原样采纳车机声明的会话表（如 `{1:control, 2:EA}` 或 `{10:control, 11:EA}`）**，回复 `SYN|ACK (control=0xC0)`，`ack = peer_syn_seq`，`seq = own_seq++`）；
       - 对收到的每一帧带载荷的数据帧（`control=0x40`），更新 `last_rx_seq` 并立即发送纯 ACK 帧（9 字节 `FF 5A 00 09 40 <own_seq> <peer_seq> 00 <hdr_chk>`）或捎带 ACK。
     - **Layer 2 (CSM 控制会话层 `0x4040`)**：
       - 链路进入 NORMAL 后，立即在协商出的 Control Session ID 上发送 `0x1D00 (StartIdentification)`（6 字节空体 CSM：`40 40 00 06 1D 00`）；
       - 收到车机的 `0x1D01 (IdentificationInformation)` 后：解析并打印车机 TLV 参数（Param 0 `Name`、Param 1 `Model`、Param 2 `Manufacturer`、Param 3 `SerialNumber`、Param 6/7 支持的消息列表），随后立即发送 `0x1D02 (IdentificationAccepted)`（`40 40 00 06 1D 02`）+ `0xAA00 (RequestAuthenticationCertificate)`（`40 40 00 06 AA 00`）；
       - 若收到车机 `0xAA06 (AuthenticationSerialNumber)`，再次发送 `0xAA00`；
       - 收到车机 `0xAA01 (AuthenticationCertificate)` 后：解析证书 DER 长度（打印日志），根据证书版本发送 `0xAA02 (RequestAuthenticationChallengeResponse)`（TLV param 0 = 20 字节随机挑战码：`00 18 00 00 <20 bytes>`，若 3 秒内无响应或收到 `0xAA04` 则自动回退重发 32 字节挑战码 `00 24 00 00 <32 bytes>`）；
       - 收到车机 `0xAA03 (AuthenticationResponse)` 后：**单向认证直接通过**，立即发送 `0xAA05 (AuthenticationSucceeded)`（`40 40 00 06 AA 05`）！
       - 紧贴 `0xAA05` 突发发送设备状态问候与 CarPlay 可用声明：
         1. `0x4E09` DeviceInformationUpdate（Param 0: `"iPhone\0"`）
         2. `0x4E0A` DeviceLanguageUpdate（Param 0: `"zh-CN\0"`）
         3. `0x4E0C` DeviceUUIDUpdate（Param 0: `"E621E1F8-C36C-495A-93FC-0C247A3E6E5F\0"`）
         4. `0xA100` PowerSourceUpdate（`40 40 00 0A A1 00 00 04 00 06`）
         5. `0x4300` CarPlayAvailability（发送空体或带可用标志，通知车机启动有线 CarPlay NCM 会话）
       - 收到车机 `0x4301 (CarPlayStartSession)` 或其它 CSM 消息时，完整解析 TLV 并写入状态文件 `/data/local/tmp/carplay/session_endpoint.txt`。

3. **CDC-NCM 虚拟网卡自动激活与 IPv6/IPv4 就绪**：
   - 当检测到 `usb0` / `ncm0` / `eth0` 出现时，守护进程自动执行：
     - `ip link set <ifname> up`（拉起网卡，因为 Android 默认不会自动 `up` 新插入的 `usb0` 接口！这是生成 `fe80::` IPv6 链路本地地址的关键一步）；
     - 等待最多 3 秒直到 `/proc/net/if_inet6` 中出现该网卡的 `fe80::` 地址，并打印完整的 `ip addr show <ifname>` 与邻居表 `ip -6 neigh show dev <ifname>`。

4. **本地自检模式 (`--selftest`)**：
   - 支持命令行运行 `/data/local/tmp/carplay/carplay_usb_daemon --selftest`：
     - 在无车机连接时，自动测试动态加载 `/data/local/tmp/carplay/libcardeck_protocol.so`；
     - 用一对内存管道 (`socketpair`) 模拟车机端与手机端，跑通一次完整的 **DETECT → SYN/SYN+ACK → 0x1D00/0x1D01/0x1D02 → 0xAA00/0xAA01/0xAA02/0xAA03/0xAA05 → 0x4300** 闭环自检并输出 `SELFTEST PASSED`！

---

## 2. 交付物与代码结构要求
1. `src/iap2_protocol.hpp` & `src/iap2_protocol.cpp`：封装 `libcardeck_protocol.so` 动态加载器、C++ 内置 iAP2 Link/CSM/MFi 状态机、以及 `--selftest` 双端回环验证器。
2. `src/usb_host_iap2.hpp` & `src/usb_host_iap2.cpp`：封装 `/sys/bus/usb/devices` iAP2 接口匹配器、`/dev/bus/usb/BBB/DDD` 描述符解析器与 `usbdevfs` Bulk 读写驱动。
3. 更新 `src/carplay_usb_daemon.cpp`：在 `perform_role_switch()` 扫描到车机 USB 设备与 NCM 网卡后，自动调用 `ip link set <ifname> up` 拉起网卡，并启动 Host 态 iAP2 握手主循环（直至收到停止信号或拔线断开）。
4. 更新 `build.bat`：将所有 `.cpp` 一起编译并链接 `-ldl -pthread -static-libstdc++`，输出 `bin/carplay_usb_daemon`，零错误、零警告。
