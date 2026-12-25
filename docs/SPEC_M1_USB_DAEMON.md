# 里程碑 1 工程架构与开发规范 (`SPEC_M1_USB_DAEMON.md`)

## 1. 项目目标与硬件上下文
在 **OPPO PKJ110（骁龙 8 Elite SM8750 / ColorOS 17 / Kernel 6.6.118 / KernelSU 临时 Root）** 上实现针对 **一汽丰田亚洲狮（Toyota Allion）** 车机的 **有线 CarPlay 阶段一 & 阶段二（USB iPhone 伪装 + FunctionFS iAP2 握手 + 0x53/0x51 USB Role Switch 主从翻转 + NCM 虚拟网卡接管）** 守护进程与安全启停脚本。

### 真机已核实的内核节点（硬编码基准）
- **USB Gadget 根目录**：`/config/usb_gadget/g1`
- **原厂 UDC 控制器名**：`a600000.dwc3`
- **FunctionFS 挂载目录**：`/dev/usb-ffs/iap2`（对应 `/config/usb_gadget/g1/functions/ffs.iap2`）
- **USB Role Switch 主从翻转控制节点**（同时兼容以下三个节点）：
  1. `/sys/class/usb_role/a600000.ssusb-role-switch/role`（写入 `"host"` 或 `"device"`）
  2. `/sys/devices/platform/soc/a600000.ssusb/mode`（写入 `"host"` 或 `"peripheral"`）
  3. `/sys/class/typec/port0/data_role`（写入 `"host"` 或 `"device"`）
- **Host 端 USB NCM 驱动**：`/system_dlkm/lib/modules/cdc_ncm.ko` 已加载进内核，切换为 Host 后会自动识别丰田车机的 CDC-NCM 接口并生成 `usb0` / `eth0` 网络接口。
- **本机交叉编译器路径**：
  `C:\Users\Mr-DCP\AppData\Local\Android\Sdk\ndk\29.0.14206865\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android35-clang++.cmd`

---

## 2. 交付物清单（全部输出在 `G:/CarPlay` 下）

1. `src/carplay_usb_daemon.cpp`：C++17 编写的核心守护进程源码（零外部第三方库依赖，仅依赖 Linux/Android 标准头文件 `<linux/usb/functionfs.h>`、`<linux/usb/ch9.h>`、POSIX IO、pthread 等，静态链接 `-static-libstdc++`）。
2. `scripts/start_carplay_wired.sh`：手机端 Root 启动脚本（负责保存原厂 USB 配置、配置 `configfs` 为 iPhone `0x05AC:0x12A8`、挂载 `ffs.iap2`、启动守护进程，并内置**安全超时看门狗（Watchdog）**防止 USB ADB 永久失联）。
3. `scripts/restore_oppo_usb.sh`：手机端一键恢复原厂 OPPO USB（`adb`）状态的兜底脚本。
4. `build.bat`：Windows 本机一键交叉编译脚本，调用 NDK r29 编译生成 `bin/carplay_usb_daemon`（ARM64 ELF 可执行文件）。

---

## 3. `src/carplay_usb_daemon.cpp` 详细技术规范

### 3.1 FunctionFS v2 描述符写入 (`ep0`)
守护进程启动后，打开 `/dev/usb-ffs/iap2/ep0`：
1. 构造 `usb_functionfs_descs_head_v2`（Magic = `FUNCTIONFS_DESCRIPTORS_MAGIC_V2` = `3`，Flags = `FUNCTIONFS_HAS_FS_DESC | FUNCTIONFS_HAS_HS_DESC | FUNCTIONFS_HAS_SS_DESC | FUNCTIONFS_ALL_CTRL_RECIP`）。
   - **关键点**：必须开启 `FUNCTIONFS_ALL_CTRL_RECIP`（值为 `8`），这样发往 Device (`USB_RECIP_DEVICE = 0x00`) 的 Vendor Control Request（如丰田车机发的 `0x53` 和 `0x51`）才会被内核转发到 `ep0`！如果内核不支持 `FUNCTIONFS_ALL_CTRL_RECIP` 导致 `write` 返回 `EINVAL`，则自动回退到标准 `FUNCTIONFS_HAS_FS_DESC | FUNCTIONFS_HAS_HS_DESC | FUNCTIONFS_HAS_SS_DESC`。
2. 接口描述符 (`usb_interface_descriptor`)：
   - `bInterfaceNumber = 0`
   - `bAlternateSetting = 0`
   - `bNumEndpoints = 2`
   - `bInterfaceClass = 0xFF` (Vendor Specific)
   - `bInterfaceSubClass = 0xF0` (Apple MFi Accessory)
   - `bInterfaceProtocol = 0x00`
   - `iInterface = 1`（指向字符串 `"iAP Interface"`）
3. 端点描述符：
   - `ep1` (Bulk IN, `bEndpointAddress = USB_DIR_IN | 1`, `wMaxPacketSize = 512` for HS / `1024` for SS)
   - `ep2` (Bulk OUT, `bEndpointAddress = USB_DIR_OUT | 2`, `wMaxPacketSize = 512` for HS / `1024` for SS)
4. 字符串描述符 (`usb_functionfs_strings_head`)：
   - 语言 `0x0409` (en-US)，字符串 1 为 `"iAP Interface"`。

### 3.2 `ep0` 控制事件监听与 `0x53` / `0x51` 丰田车机 Role Switch 处理
循环 `read(ep0_fd, ...)` 读取 `struct usb_functionfs_event`：
- `FUNCTIONFS_BIND` / `FUNCTIONFS_ENABLE` / `FUNCTIONFS_DISABLE` / `FUNCTIONFS_SUSPEND`：记录详细带时间戳日志到 `/data/local/tmp/carplay/daemon.log` 及标准输出。
- 当 `FUNCTIONFS_ENABLE` 触发时，拉起 `ep1`（写线程）和 `ep2`（读线程），并在连接建立后主动向 `ep1` 发送 iAP2 6 字节探测帧：
  `const uint8_t IAP2_DETECT[6] = {0xFF, 0x55, 0x02, 0x00, 0xEE, 0x10};`
- 当收到 `FUNCTIONFS_SETUP` 时，解析 `event.u.setup`：
  1. **`bRequest == 0x53`（查询是否支持 CarPlay）**：
     - `bmRequestType` 通常为 `0xC0` (`USB_DIR_IN | USB_TYPE_VENDOR | USB_RECIP_DEVICE` 或 `RECIP_INTERFACE`)。
     - 立即向 `ep0_fd` 写入 4 字节响应：`{0x01, 0x00, 0x00, 0x00}`（按 `min(wLength, 4)` 截断），表示当前 iPhone 支持 CarPlay。
  2. **`bRequest == 0x51`（请求 Role Switch 切换为 USB Host）**：
     - `bmRequestType` 通常为 `0x40` (`USB_DIR_OUT | USB_TYPE_VENDOR`)。
     - 先向 `ep0_fd` 执行一次 0 字节 `read`（完成 USB Status Stage ACK），随后立即触发 **Role Switch 切换流程**！
  3. 其他未知 SETUP 请求：打印十六进制日志，根据 `bRequestType & USB_DIR_IN` 写入空响应或读取 0 字节完成 ACK，避免挂死总线。

### 3.3 iAP2 Bulk 数据帧抓取与基础握手响应 (`ep1` / `ep2`)
- 在 `ep2` (OUT) 线程中持续读取车机发来的原始字节，并以十六进制 + ASCII 格式完整 dump 到日志中。
- 如果在 Device 阶段收到车机发来的 `FF 55 02 00 EE 10`（iAP2 探测包），立即回发 `FF 55 02 00 EE 10`，并紧接着发送标准 iAP2 LINK SYN 同步帧（`FF 5A ...`），驱动车机走入下一步。
- 支持通过命令行参数 `--trigger-role-switch-after-ms <N>`（可选）或收到 `0x51` 控制指令后自动执行主从角色切换。

### 3.4 执行 USB Role Switch（主从翻转）与 Host 态车机扫描
当触发 Role Switch 时：
1. 关闭 `ep1`/`ep2`/`ep0`，卸载 `/config/usb_gadget/g1/UDC`（写入空字符串 `""`）。
2. 依次向以下节点写入切换指令：
   - 写 `"host"` 到 `/sys/class/usb_role/a600000.ssusb-role-switch/role`
   - 写 `"host"` 到 `/sys/devices/platform/soc/a600000.ssusb/mode`
   - 写 `"host"` 到 `/sys/class/typec/port0/data_role`
3. 轮询等待（最长 10 秒，每 200ms 检查一次）：
   - 扫描 `/sys/bus/usb/devices/` 下新枚举出的 USB 设备（打印其 `idVendor`、`idProduct`、`product`、`bInterfaceClass/SubClass`）；
   - 扫描 `/sys/class/net/` 下是否出现 `usb0`、`ncm0` 或 `eth0` 网络接口，并记录其 MAC 地址与 IPv6 地址（`ip addr show`）。

---

## 4. 安全与防失联规范（强制要求）
- 因为在手机上修改 `/config/usb_gadget/g1` 会断开有线 ADB，`scripts/start_carplay_wired.sh` 必须支持 `--timeout <秒>` 参数（默认 120 秒）。
- 超时到达或收到退出信号时，脚本必须自动调用 `restore_oppo_usb.sh`：
  1. 杀掉 `carplay_usb_daemon`；
  2. 将 USB Role 切回 `device` / `peripheral`；
  3. 卸载 `/dev/usb-ffs/iap2`，删除 `configs/b.1/f*` 软链接；
  4. 恢复原厂 `idVendor` (`0x22d9`)、`idProduct` (`0x2769` 或保存的原始值)，重新软链接 `ffs.adb` 到 `configs/b.1/f1`，并将 `a600000.dwc3` 写回 `UDC`，确保有线 ADB 100% 自动复活！
