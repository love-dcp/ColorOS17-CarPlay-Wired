# 车机 USB 切换握手与配置布局实测记录

本文记录在 **丰田 Allion / Desay SV 车机（原生有线 CarPlay）** 上实测得到的
USB 切换握手、真 iPhone 的配置布局，以及本项目的对应实现与当前卡点。

## 1. 厂商控制请求（EP0）

车机（USB Host）对「iPhone」发出以下 vendor 请求（手机侧通过 FunctionFS
`FUNCTIONFS_ALL_CTRL_RECIP` 在 ep0 收事件）：

| 请求 | bmRequestType | bRequest | wValue | wIndex | wLength | 方向 | 含义（推断） |
|---|---|---|---|---|---|---|---|
| 查询 | `0xC0` | `0x53` | 0 | 0 | 4 | IN | 问设备 CarPlay 状态，返回 4 字节 |
| 切换 | `0x40` | `0x51` | `1` | 0 | 0 | OUT | 要求设备重枚举进入 CarPlay 配置 |
| 探测 | `0xC1`/`0x40` | `0x52` | … | 4 | 1 | IN/OUT | 部分接收端（DiPlay 主机等）用它触发切换 |

实测：对一台真 iPhone（iPhone18,3 / iOS 27 / `bcdDevice=0x1803`）发
`0x52 (wIndex=4, wLength=1)` 后，iPhone 会重新枚举为 **6 个配置**。车机的
`0x51` 同样会触发重枚举。

### `0x53` 应答

设备回 4 字节。当前实现：

- 初始（`iphone` profile，单配置，重枚举前）：回 `01 00 00 00`
- 重枚举后（`carplay` profile）：回 `01 00 00 00` → 车机过几秒发 `0x51`（循环）
- 回 `00 00 00 00` 或 `02 00 00 00` → 车机静默（不再 `0x51`，也不切配置）

结论：`0x53` 的应答语义尚未确定；「回 1 就要求切换、回别的就停」。

## 2. 真 iPhone 的 USB 配置布局（实测 dump）

平时（未切换）：4 个配置（bConfigurationValue 1..4）。
收到 `0x52` 后：6 个配置（1..6），其中 **config 6 才是 CarPlay 配置**（264 字节）。

| 配置 | 真 iPhone 内容 | 大小 |
|---|---|---|
| 1 | PTP（06/01/01）3 端点：0x02 OUT、0x81 IN、0x83 INT(64) | 39 B |
| 2 | 音频（01/01/00 + 01/02/00 alt0/alt1 + HID） | 149 B |
| 3 | PTP + Apple USB Multiplexor（FF/FE/02） | 62 B |
| 4 | PTP + USBMUX + AppleUSBEthernet（FF/FD/01，alt0/alt1/alt2） | 117 B |
| 5 | PTP + USBMUX + NCM×2 | 209 B |
| 6 | PTP + USBMUX + AppleUSBEthernet + NCM×2 | 264 B |

真 iPhone config 6 的接口/端点：

- if0 PTP `06/01/01`：ep 0x02 OUT bulk、0x81 IN bulk、0x83 IN int(64, 10ms)
- if1 USBMUX `FF/FE/02`：ep 0x04 OUT、0x85 IN（均为 bulk 512）
- if2 AppleUSBEthernet `FF/FD/01`：alt0 无端点；alt1/alt2：0x86 IN、0x05 OUT
- if3 NCM ctrl `02/0D/00`：带 CDC 功能描述符（Header/Union/Ethernet/NCM），
  ep 0x87 IN int(16)（另有 NCM#2 的 if5 无中断端点）
- if4 NCM data `0A/00/01`：alt0 无端点；alt1：0x88 IN、0x06 OUT
- if5/if6 NCM#2：同上，数据端点 0x89 IN、0x07 OUT

注意：真 iPhone 的 NCM 接口**没有 IAD**（Interface Association Descriptor），
NCM#2 控制接口**没有中断端点**。

## 3. 本项目的实现（`carplay` profile）

FunctionFS 拒绝 class-specific（0x24）描述符（`ffs_do_single_desc` 返回 EINVAL），
所以 NCM 接口由**内核 `ncm` 函数**（configfs `functions/ncm.*`）提供（带 CDC 描述符、
IAD 和 notify 中断端点）；其余接口由多个 FunctionFS 实例提供：

| configfs 配置 | 链接的函数 | 说明 |
|---|---|---|
| `configs/b.1` | `functions/ffs.ptp` | PTP only（39 B，与真 iPhone config 1 一致） |
| `configs/b.2` | `functions/ffs.d2` | PTP only（诊断用占位，日志里可区分车机选了哪个配置） |
| `configs/b.3` | `functions/ffs.pm` | PTP + USBMUX（62 B，同真 iPhone config 3） |
| `configs/b.4` | `functions/ffs.iap2` | PTP + USBMUX + AppleUSBEthernet |
| `configs/b.5` | `functions/ffs.pm` + `ncm.c5a` + `ncm.c5b` | PTP+MUX+NCM×2（无 ETH） |
| `configs/b.6` | `functions/ffs.iap2` + `ncm.cp0` + `ncm.cp1` | PTP+MUX+ETH+NCM×2 = CarPlay（264 B） |

设备描述符伪装：`idVendor=0x05AC, idProduct=0x12A8, bcdDevice=0x1208,
bcdUSB=0x0200, max_speed=high-speed, iManufacturer="Apple Inc.",
iProduct="iPhone", iSerialNumber="00008110001a2b3c4d5e6f7a"`。

`0x51` 到来时 `perform_carplay_reenum()`：

1. 解绑 UDC（`echo none > /config/usb_gadget/g1/UDC`）
2. 关闭 FFS 端点、重开 ep0 并重写 carkit 描述符
3. configfs：创建 `functions/ffs.ptp|ffs.pm|ffs.d2`、`ncm.cp0/cp1/c5a/c5b`，
   重建 `configs/b.1..b.6` 的符号链接
4. 重新绑定 UDC
5. 重新打开 ffs.iap2 的 7 个端点，启动 EP1-writer / EP2-reader / NCM 线程

### 踩过的坑

- configfs 符号链接目标按**进程 cwd** 解析：必须 `cd configs/b.N` 后写
  `../../functions/<name>`；`ln -sf` 在该内核上会 EPERM，用 `rm -f` + `ln -s`。
- `FUNCTIONFS_VIRTUAL_ADDR` 会让端点文件按虚拟地址命名（`ep02`、`ep81`…），
  且要求 `ep->address` 与描述符地址一致；autoconfig 会改写地址，二者不一致时
  `set_alt` 失败（SET_CONFIGURATION 被内核复位）。目前不使用 VIRTUAL_ADDR。

## 4. 车机实测行为（日志摘要）

**初始**（`configs/b.1` 单配置：PTP + Apple Mobile Device）：

```
车机: 0x53  ->  {01 00 00 00}
车机: 0x51  (7~44 秒后) ->  我们重枚举成 6 配置
```

**重枚举后（6 配置）**：

```
车机 SET_CONFIGURATION(2)          -> [ffs.d2] FUNCTIONFS_ENABLE       (USB_STATE=CONFIGURED)
车机 0x53 -> {01 00 00 00}
车机 0x51 (3~10 秒后) -> 再重枚举 -> 循环
```

- 车机在 6 配置下**选的是 config 2**（不是 config 6），所以它没有直接进入 CarPlay。
- 切换后的 `0x53` 回 `00…` 或 `02…` 时车机静默。

**单配置 CarPlay 布局**（把 PTP+MUX+ETH+NCM×2 放在 config 1）：车机配置成功、
`0x53` 回 1 后 `0x51` 循环；回 `0` 静默。

## 5. 正在验证的方向

1. `0x53` 的应答值（当前 daemon 在切换后自动轮询 2..64：若 6 秒内没有 `0x51`
   就自己重枚举，让车机再问一次 `0x53` 试下一个值）。
2. 或者需要让车机枚举时自选 config 6：真 iPhone 的 config 6 与本项目实现仍有差异
   （真 iPhone 的 NCM 无 IAD、NCM#2 无中断端点、ETH 有 alt2、bmAttributes=0xC0/
   bMaxPower=500mA；本项目由内核 ncm 函数生成，带 IAD 且两个 NCM 都有
   notify 中断端点）。若车机内核按驱动匹配选配置，这些差异可能影响选择结果。
