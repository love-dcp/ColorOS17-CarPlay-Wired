// carplay_usb_daemon.cpp
// Milestone 1 wired CarPlay USB daemon for OPPO PKJ110 (SM8750 / ColorOS 17)
// Role: iPhone iAP2 USB gadget (FunctionFS v2) + Toyota Allion 0x53/0x51 control
//       handling + USB Role Switch (host mode) + CDC-NCM USB device scanning.
//
// Build with NDK r29 clang++ (aarch64-linux-android35), C++17, -static-libstdc++.
// No third-party dependencies; Linux/Android UAPI + POSIX only.

#include <linux/usb/functionfs.h>
#include <linux/usb/ch9.h>

#include <arpa/inet.h>
#include <dirent.h>
#include <endian.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <net/ethernet.h>
#include <net/if.h>
#include <linux/if_packet.h>
#include <linux/if_tun.h>
#include <string.h>
#include <strings.h>
#include <time.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <deque>
#include <mutex>
#include <set>
#include <string>
#include <vector>

#include "airplay_carplay_session.hpp"
#include "iap2_protocol.hpp"
#include "usb_host_iap2.hpp"
#include "iphone_stack.hpp"

// iPhone-side stack (device role) used in CarPlay USB configuration mode.
static std::unique_ptr<iphone_stack::IphoneStack> g_iphone_stack;

// ---------------------------------------------------------------------------
// Fixed hardware / filesystem constants (verified on OPPO PKJ110)
// ---------------------------------------------------------------------------
static const char* const EP0_PATH = "/dev/usb-ffs/iap2/ep0";

static const char* const UDC_PATH = "/config/usb_gadget/g1/UDC";

static const char* const ROLE_NODE_1 =
    "/sys/class/usb_role/a600000.ssusb-role-switch/role";
static const char* const ROLE_NODE_2 =
    "/sys/devices/platform/soc/a600000.ssusb/mode";
static const char* const ROLE_NODE_3 =
    "/sys/class/typec/port0/data_role";

static const char* const STATE_DIR = "/data/local/tmp/carplay";
static const char* const LOG_PATH = "/data/local/tmp/carplay/daemon.log";
static const char* const READY_MARKER = "/data/local/tmp/carplay/daemon_ready";
static const char* const ROLE_MARKER = "/data/local/tmp/carplay/role_switched";

// Apple iAP2 USB initialization / detect frame.
static const uint8_t IAP2_DETECT[6] = {0xFF, 0x55, 0x02, 0x00, 0xEE, 0x10};

// Apple iAP2 LINK layer sync prefix.
static const uint8_t IAP2_LINK_SYNC0 = 0xFF;
static const uint8_t IAP2_LINK_SYNC1 = 0x5A;
static const uint8_t IAP2_LINK_TYPE_SYN = 0x00;

// ---------------------------------------------------------------------------
// Logging
// ---------------------------------------------------------------------------
static std::mutex g_log_mutex;
static FILE* g_log_file = nullptr;

static void log_init(void) {
    mkdir(STATE_DIR, 0775);
    g_log_file = fopen(LOG_PATH, "a");
    if (g_log_file != nullptr) {
        setvbuf(g_log_file, nullptr, _IOLBF, 0);
    }
}

static void log_close(void) {
    std::lock_guard<std::mutex> lk(g_log_mutex);
    if (g_log_file != nullptr) {
        fflush(g_log_file);
        fclose(g_log_file);
        g_log_file = nullptr;
    }
}

static void log_msg(const char* fmt, ...) {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    struct tm tmv;
    localtime_r(&ts.tv_sec, &tmv);
    char tbuf[64];
    strftime(tbuf, sizeof(tbuf), "%Y-%m-%d %H:%M:%S", &tmv);

    char body[2048];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(body, sizeof(body), fmt, ap);
    va_end(ap);

    std::lock_guard<std::mutex> lk(g_log_mutex);
    printf("[%s.%03ld] %s\n", tbuf, ts.tv_nsec / 1000000L, body);
    fflush(stdout);
    if (g_log_file != nullptr) {
        fprintf(g_log_file, "[%s.%03ld] %s\n", tbuf, ts.tv_nsec / 1000000L, body);
        fflush(g_log_file);
    }
}

static void log_hexdump(const char* tag, const uint8_t* data, size_t len) {
    char line[256];
    size_t off = 0;
    while (off < len) {
        size_t chunk = len - off;
        if (chunk > 16) chunk = 16;
        int pos = snprintf(line, sizeof(line), "[%s] %04zx: ", tag, off);
        for (size_t i = 0; i < 16; ++i) {
            if (i < chunk) {
                pos += snprintf(line + pos, sizeof(line) - (size_t)pos, "%02X ",
                                data[off + i]);
            } else {
                pos += snprintf(line + pos, sizeof(line) - (size_t)pos, "   ");
            }
        }
        pos += snprintf(line + pos, sizeof(line) - (size_t)pos, " |");
        for (size_t i = 0; i < chunk; ++i) {
            uint8_t c = data[off + i];
            char ch = (c >= 0x20 && c <= 0x7E) ? (char)c : '.';
            if (pos + 1 < (int)sizeof(line)) {
                line[pos++] = ch;
            }
        }
        if (pos + 2 < (int)sizeof(line)) {
            line[pos++] = '|';
            line[pos] = '\0';
        }
        log_msg("%s", line);
        off += chunk;
    }
}

// ---------------------------------------------------------------------------
// Runtime state
// ---------------------------------------------------------------------------
static std::atomic<bool> g_stop{false};
static std::atomic<bool> g_terminate{false};
static std::atomic<bool> g_role_requested{false};
static std::atomic<bool> g_switching{false};
enum class UsbProfile {
    Iap2,    // Single vendor-specific iAP2 interface (0xFF/0xF0/0x00)
    Iphone,  // Apple iPhone Config 3: PTP + Apple Mobile Device (2 interfaces)
    Carplay, // iPhone CarPlay USB configuration: USBMUX + CDC NCM + Apple
             // Ethernet (what DiPlay / an iPhone CarPlay receiver expects
             // after the 0x51/0x52 vendor "re-enumerate" request)
};

static UsbProfile g_usb_profile = UsbProfile::Iap2;

static const char* usb_profile_name(UsbProfile profile) {
    switch (profile) {
        case UsbProfile::Iphone:
            return "iphone";
        case UsbProfile::Carplay:
            return "carplay";
        case UsbProfile::Iap2:
        default:
            return "iap2";
    }
}

static bool parse_usb_profile(const char* value, UsbProfile& out) {
    if (strcmp(value, "iap2") == 0) {
        out = UsbProfile::Iap2;
        return true;
    }
    if (strcmp(value, "iphone") == 0) {
        out = UsbProfile::Iphone;
        return true;
    }
    if (strcmp(value, "carplay") == 0) {
        out = UsbProfile::Carplay;
        return true;
    }
    return false;
}

static std::atomic<bool> g_carplay_reenum{false};
static std::atomic<bool> g_auto_multi_config{false};
// True after the CarPlay re-enumeration has completed: the head unit's
// 0x53 query is then answered with the "CarPlay active" value (2) instead
// of the initial "CarPlay supported, not active" value (1).
static std::atomic<bool> g_carplay_post_switch{false};
// Post-switch 0x53 reply probe sequence: 2, 3, 4, ... (auto-cycles: if the
// car does not follow up with 0x51 within 6 s, the daemon re-enumerates
// itself so the car enumerates again and asks 0x53 again -> next value).
static std::atomic<int> g_post_switch_53_count{0};
static std::atomic<long long> g_post_switch_53_ms{0};
static inline long long mono_ms_now() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000LL + (long long)ts.tv_nsec / 1000000LL;
}
static inline uint8_t carplay_53_reply_value() {
    if (!g_carplay_post_switch.load()) return 0x01;
    g_post_switch_53_ms.store(mono_ms_now());
    int n = g_post_switch_53_count.fetch_add(1);
    return (uint8_t)(2 + (n % 63));
}
// iPhone profile watchdog: time of the last 0x53 reply. If the head unit
// still has not sent 0x51 (Role Switch) 75 s later, bounce the UDC (max 2)
// (simulated re-plug) so a late-booting head-unit CarPlay stack sees a
// fresh attach event.
static std::atomic<long long> g_iphone_last_53_ms{0};
static std::atomic<int> g_iphone_bounces{0};
// FunctionFS descriptor variant for the Carplay profile:
//   0 = carkit (PTP + USBMUX + AppleUSBEthernet)
//   1 = PTP only            (iPhone config 1)
//   2 = PTP + USBMUX        (iPhone config 3 / 5)
static int g_ffs_variant = 0;
static bool g_extra_ffs_ready = false;
static std::atomic<bool> g_worker_stop{false};
static std::atomic<bool> g_carplay_mode{false};

static unsigned long long g_trigger_after_ms = 0;
static Iap2EngineMode g_engine_mode = Iap2EngineMode::Auto;
static pthread_t g_main_tid;

static int g_ep0_fd = -1;
static int g_ep1_fd = -1;
static int g_ep2_fd = -1;
// NCM data endpoints (CarPlay / iPhone device role):
//   g_ncm_out_fd = host -> phone bulk OUT (0x06, ep10)  [read]
//   g_ncm_in_fd  = phone -> host bulk IN  (0x88, ep9)   [write]
static int g_ncm_in_fd = -1;
static int g_ncm_out_fd = -1;
// Additional endpoint fds opened for multi-interface profiles (iPhone).
static std::vector<int> g_extra_ep_fds;

static std::atomic<bool> g_reader_started{false};
static std::atomic<bool> g_writer_started{false};
static std::atomic<bool> g_ncm_reader_started{false};
static std::atomic<bool> g_ncm_writer_started{false};

// EP1 TX queue (writer thread).
static std::mutex g_tx_mutex;
static std::condition_variable g_tx_cv;
static std::deque<std::vector<uint8_t>> g_tx_queue;

// NCM NTB16 TX queue (writer thread -> g_ncm_in_fd).
static std::mutex g_ncm_tx_mutex;
static std::condition_variable g_ncm_tx_cv;
static std::deque<std::vector<uint8_t>> g_ncm_tx_queue;
static uint16_t g_ncm_ntb_seq = 0;

// Timer cancel condition.
static std::mutex g_timer_mutex;
static std::condition_variable g_timer_cv;

// ---------------------------------------------------------------------------
// Small filesystem helpers
// ---------------------------------------------------------------------------
static bool read_file_trim(const std::string& path, std::string& out) {
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    char buf[1024];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    int saved = errno;
    close(fd);
    if (n < 0) {
        errno = saved;
        return false;
    }
    buf[n] = '\0';
    out.assign(buf, (size_t)n);
    while (!out.empty()) {
        char c = out.back();
        if (c == '\n' || c == '\r' || c == ' ' || c == '\t' || c == '\0') {
            out.pop_back();
        } else {
            break;
        }
    }
    return true;
}

static int write_sysfs_value(const char* path, const std::string& value,
                             bool log_result) {
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    if (fd < 0) {
        int e = errno;
        if (log_result) {
            log_msg("SYSFS open failed: %s (%s)", path, strerror(e));
        }
        return -1;
    }
    ssize_t wr = write(fd, value.data(), value.size());
    int e = errno;
    close(fd);
    if (wr != (ssize_t)value.size()) {
        if (log_result) {
            log_msg("SYSFS write failed: %s value=\"%s\" ret=%zd errno=%d (%s)",
                    path, value.c_str(), wr, e, strerror(e));
        }
        return -1;
    }
    if (log_result) {
        log_msg("SYSFS write OK: %s <- \"%s\"", path, value.c_str());
    }
    return 0;
}

static void touch_marker(const char* path) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd >= 0) {
        const char* msg = "ok\n";
        ssize_t ignored = write(fd, msg, strlen(msg));
        (void)ignored;
        close(fd);
    }
}

// ---------------------------------------------------------------------------
// FunctionFS v2 descriptors (FS / HS / SS)
// ---------------------------------------------------------------------------
static void append_raw(std::vector<uint8_t>& out, const void* src, size_t len) {
    const uint8_t* p = static_cast<const uint8_t*>(src);
    out.insert(out.end(), p, p + len);
}

template <typename T>
static void append_struct(std::vector<uint8_t>& out, const T& value) {
    append_raw(out, &value, sizeof(T));
}

static void append_le32(std::vector<uint8_t>& out, uint32_t value) {
    uint32_t le = htole32(value);
    append_raw(out, &le, sizeof(le));
}

static usb_interface_descriptor make_interface_desc(void) {
    usb_interface_descriptor d;
    memset(&d, 0, sizeof(d));
    d.bLength = USB_DT_INTERFACE_SIZE; // 9
    d.bDescriptorType = USB_DT_INTERFACE;
    d.bInterfaceNumber = 0;
    d.bAlternateSetting = 0;
    d.bNumEndpoints = 2;
    d.bInterfaceClass = 0xFF;    // Vendor Specific
    d.bInterfaceSubClass = 0xF0; // Apple MFi Accessory
    d.bInterfaceProtocol = 0x00;
    d.iInterface = 1; // "iAP Interface"
    return d;
}

static usb_interface_descriptor make_iphone_interface_desc(
    uint8_t number, uint8_t num_endpoints, uint8_t iface_class,
    uint8_t iface_subclass, uint8_t iface_protocol, uint8_t i_interface) {
    usb_interface_descriptor d;
    memset(&d, 0, sizeof(d));
    d.bLength = USB_DT_INTERFACE_SIZE; // 9
    d.bDescriptorType = USB_DT_INTERFACE;
    d.bInterfaceNumber = number;
    d.bAlternateSetting = 0;
    d.bNumEndpoints = num_endpoints;
    d.bInterfaceClass = iface_class;
    d.bInterfaceSubClass = iface_subclass;
    d.bInterfaceProtocol = iface_protocol;
    d.iInterface = i_interface;
    return d;
}

static_assert(sizeof(usb_interface_descriptor) == USB_DT_INTERFACE_SIZE,
              "usb_interface_descriptor must be 9 bytes");
static_assert(sizeof(usb_endpoint_descriptor_no_audio) == USB_DT_ENDPOINT_SIZE,
              "usb_endpoint_descriptor_no_audio must be 7 bytes");
static_assert(sizeof(usb_ss_ep_comp_descriptor) == USB_DT_SS_EP_COMP_SIZE,
              "usb_ss_ep_comp_descriptor must be 6 bytes");

static usb_endpoint_descriptor_no_audio make_endpoint_desc(
    uint8_t address, uint8_t attributes, uint16_t max_packet,
    uint8_t interval) {
    usb_endpoint_descriptor_no_audio d;
    memset(&d, 0, sizeof(d));
    d.bLength = USB_DT_ENDPOINT_SIZE; // 7 (no bRefresh / bSynchAddress)
    d.bDescriptorType = USB_DT_ENDPOINT;
    d.bEndpointAddress = address;
    d.bmAttributes = attributes;
    d.wMaxPacketSize = htole16(max_packet);
    d.bInterval = interval;
    return d;
}

static usb_endpoint_descriptor_no_audio make_bulk_ep_desc(uint8_t address,
                                                          uint16_t max_packet) {
    return make_endpoint_desc(address, USB_ENDPOINT_XFER_BULK, max_packet, 0);
}

static usb_endpoint_descriptor_no_audio make_int_ep_desc(uint8_t address,
                                                         uint16_t max_packet,
                                                         uint8_t interval) {
    return make_endpoint_desc(address, USB_ENDPOINT_XFER_INT, max_packet,
                              interval);
}

static usb_ss_ep_comp_descriptor make_ss_ep_comp_desc(void) {
    usb_ss_ep_comp_descriptor c;
    memset(&c, 0, sizeof(c));
    c.bLength = USB_DT_SS_EP_COMP_SIZE; // 6
    c.bDescriptorType = USB_DT_SS_ENDPOINT_COMP;
    c.bMaxBurst = 0;
    c.bmAttributes = 0;
    c.wBytesPerInterval = 0;
    return c;
}

struct DescBundle {
    std::vector<uint8_t> fs;
    std::vector<uint8_t> hs;
    std::vector<uint8_t> ss;
    uint32_t fs_count;
    uint32_t hs_count;
    uint32_t ss_count;
};

static DescBundle build_descriptors(void) {
    DescBundle b;

    if (g_usb_profile == UsbProfile::Iphone) {
        // Apple iPhone Config 3 descriptor set:
        //   Interface 0: Still Image / PTP (0x06/0x01/0x01), string 1 "PTP"
        //     EP 0x81 Bulk IN, EP 0x02 Bulk OUT, EP 0x83 Interrupt IN
        //   Interface 1: Vendor 0xFF/0xFE/0x02 (Apple Mobile Device),
        //     string 2 "Apple Mobile Device"
        //     EP 0x84 Bulk IN, EP 0x05 Bulk OUT
        const usb_interface_descriptor intf0 = make_iphone_interface_desc(
            0, 3, 0x06, 0x01, 0x01, 1);
        const usb_interface_descriptor intf1 = make_iphone_interface_desc(
            1, 2, 0xFF, 0xFE, 0x02, 2);
        const uint8_t ep_ptp_in = (uint8_t)(USB_DIR_IN | 1);   // 0x81
        const uint8_t ep_ptp_out = (uint8_t)(USB_DIR_OUT | 2); // 0x02
        const uint8_t ep_ptp_int = (uint8_t)(USB_DIR_IN | 3);  // 0x83
        const uint8_t ep_amd_in = (uint8_t)(USB_DIR_IN | 4);   // 0x84
        const uint8_t ep_amd_out = (uint8_t)(USB_DIR_OUT | 5); // 0x05
        const usb_ss_ep_comp_descriptor comp = make_ss_ep_comp_desc();

        // Full speed.
        append_struct(b.fs, intf0);
        append_struct(b.fs, make_bulk_ep_desc(ep_ptp_in, 64));
        append_struct(b.fs, make_bulk_ep_desc(ep_ptp_out, 64));
        append_struct(b.fs, make_int_ep_desc(ep_ptp_int, 64, 10));
        append_struct(b.fs, intf1);
        append_struct(b.fs, make_bulk_ep_desc(ep_amd_in, 64));
        append_struct(b.fs, make_bulk_ep_desc(ep_amd_out, 64));
        b.fs_count = 7;

        // High speed.
        append_struct(b.hs, intf0);
        append_struct(b.hs, make_bulk_ep_desc(ep_ptp_in, 512));
        append_struct(b.hs, make_bulk_ep_desc(ep_ptp_out, 512));
        append_struct(b.hs, make_int_ep_desc(ep_ptp_int, 64, 6));
        append_struct(b.hs, intf1);
        append_struct(b.hs, make_bulk_ep_desc(ep_amd_in, 512));
        append_struct(b.hs, make_bulk_ep_desc(ep_amd_out, 512));
        b.hs_count = 7;

        // Super speed with endpoint companion descriptors.
        append_struct(b.ss, intf0);
        append_struct(b.ss, make_bulk_ep_desc(ep_ptp_in, 1024));
        append_struct(b.ss, comp);
        append_struct(b.ss, make_bulk_ep_desc(ep_ptp_out, 1024));
        append_struct(b.ss, comp);
        append_struct(b.ss, make_int_ep_desc(ep_ptp_int, 64, 6));
        append_struct(b.ss, comp);
        append_struct(b.ss, intf1);
        append_struct(b.ss, make_bulk_ep_desc(ep_amd_in, 1024));
        append_struct(b.ss, comp);
        append_struct(b.ss, make_bulk_ep_desc(ep_amd_out, 1024));
        append_struct(b.ss, comp);
        b.ss_count = 12;

        if (b.fs.size() != 53 || b.hs.size() != 53 || b.ss.size() != 83 ||
            b.fs_count != 7 || b.hs_count != 7 || b.ss_count != 12) {
            log_msg("internal error: unexpected iPhone descriptor sizes "
                    "(FS=%zu/%u HS=%zu/%u SS=%zu/%u, expected 53/7 53/7 "
                    "83/12)",
                    b.fs.size(), b.fs_count, b.hs.size(), b.hs_count,
                    b.ss.size(), b.ss_count);
            exit(1);
        }
        return b;
    }

    if (g_usb_profile == UsbProfile::Carplay) {
        // CarPlay "carkit" FunctionFS function: PTP + USBMUX + AppleUSBEthernet.
        // The NCM interfaces (if3..if6 of the real iPhone config 6) are supplied
        // separately by kernel ncm functions linked into configuration b.6 (see
        // perform_carplay_reenum), because FunctionFS rejects the CDC
        // class-specific (0x24) functional descriptors:
        //   if0 PTP 06/01/01        eps 0x02 OUT, 0x81 IN, 0x83 INT(64)
        //   if1 USBMUX FF/FE/02     eps 0x04 OUT, 0x85 IN
        //   if2 AppleUSBEthernet FF/FD/01 alt0 (no eps) / alt1 0x86 IN 0x05 OUT
        auto ifd = [](uint8_t num, uint8_t alt, uint8_t nep, uint8_t cls,
                      uint8_t sub, uint8_t proto, uint8_t iif) {
            usb_interface_descriptor d =
                make_iphone_interface_desc(num, nep, cls, sub, proto, iif);
            d.bAlternateSetting = alt;
            return d;
        };
        auto emit = [&](std::vector<uint8_t>& d, uint16_t bulk, uint8_t iptp,
                        bool ss) {
            auto ep = [&](uint8_t addr, uint8_t attr, uint16_t mps,
                          uint8_t iv) {
                if (attr == USB_ENDPOINT_XFER_BULK) {
                    append_struct(d, make_bulk_ep_desc(addr, mps));
                } else {
                    append_struct(d, make_int_ep_desc(addr, mps, iv));
                }
                if (ss) append_struct(d, make_ss_ep_comp_desc());
            };
            // if0 PTP
            append_struct(d, ifd(0, 0, 3, 0x06, 0x01, 0x01, 1));
            ep(0x02, USB_ENDPOINT_XFER_BULK, bulk, 0);
            ep(0x81, USB_ENDPOINT_XFER_BULK, bulk, 0);
            ep(0x83, USB_ENDPOINT_XFER_INT, 64, iptp);
            if (g_ffs_variant == 1) return;  // PTP only
            // if1 USBMUX
            append_struct(d, ifd(1, 0, 2, 0xFF, 0xFE, 0x02, 2));
            ep(0x04, USB_ENDPOINT_XFER_BULK, bulk, 0);
            ep(0x85, USB_ENDPOINT_XFER_BULK, bulk, 0);
            if (g_ffs_variant == 2) return;  // PTP + USBMUX
            // if2 AppleUSBEthernet alt0 / alt1
            append_struct(d, ifd(2, 0, 0, 0xFF, 0xFD, 0x01, 3));
            append_struct(d, ifd(2, 1, 2, 0xFF, 0xFD, 0x01, 3));
            ep(0x86, USB_ENDPOINT_XFER_BULK, bulk, 0);
            ep(0x05, USB_ENDPOINT_XFER_BULK, bulk, 0);
        };
        emit(b.fs, 64, 10, false);
        emit(b.hs, 512, 10, false);
        emit(b.ss, 1024, 10, true);
        auto count_desc = [](const std::vector<uint8_t>& d) -> uint32_t {
            size_t off = 0;
            uint32_t n = 0;
            while (off + 2 <= d.size()) {
                uint8_t l = d[off];
                if (l < 2 || off + l > d.size()) break;
                ++n;
                off += l;
            }
            return n;
        };
        b.fs_count = count_desc(b.fs);
        b.hs_count = count_desc(b.hs);
        b.ss_count = count_desc(b.ss);
        log_msg("Carplay carkit FFS bundle: FS=%zu/%u HS=%zu/%u SS=%zu/%u",
                b.fs.size(), b.fs_count, b.hs.size(), b.hs_count, b.ss.size(),
                b.ss_count);
        return b;
    }

    const usb_interface_descriptor intf = make_interface_desc();
    const uint8_t ep1_addr = (uint8_t)(USB_DIR_IN | 1);
    const uint8_t ep2_addr = (uint8_t)(USB_DIR_OUT | 2);

    // Full speed: 64-byte bulk packets (9 + 7 + 7 = 23 bytes).
    const usb_endpoint_descriptor_no_audio fs_ep1 =
        make_bulk_ep_desc(ep1_addr, 64);
    const usb_endpoint_descriptor_no_audio fs_ep2 =
        make_bulk_ep_desc(ep2_addr, 64);
    append_struct(b.fs, intf);
    append_struct(b.fs, fs_ep1);
    append_struct(b.fs, fs_ep2);
    b.fs_count = 3;

    // High speed: 512-byte bulk packets (9 + 7 + 7 = 23 bytes).
    const usb_endpoint_descriptor_no_audio hs_ep1 =
        make_bulk_ep_desc(ep1_addr, 512);
    const usb_endpoint_descriptor_no_audio hs_ep2 =
        make_bulk_ep_desc(ep2_addr, 512);
    append_struct(b.hs, intf);
    append_struct(b.hs, hs_ep1);
    append_struct(b.hs, hs_ep2);
    b.hs_count = 3;

    // Super speed: 1024-byte bulk packets + endpoint companion descriptors
    // (9 + 7 + 6 + 7 + 6 = 35 bytes).
    const usb_endpoint_descriptor_no_audio ss_ep1 =
        make_bulk_ep_desc(ep1_addr, 1024);
    const usb_endpoint_descriptor_no_audio ss_ep2 =
        make_bulk_ep_desc(ep2_addr, 1024);
    const usb_ss_ep_comp_descriptor comp = make_ss_ep_comp_desc();
    append_struct(b.ss, intf);
    append_struct(b.ss, ss_ep1);
    append_struct(b.ss, comp);
    append_struct(b.ss, ss_ep2);
    append_struct(b.ss, comp);
    b.ss_count = 5;

    if (b.fs.size() != 23 || b.hs.size() != 23 || b.ss.size() != 35) {
        log_msg("internal error: unexpected descriptor sizes (FS=%zu HS=%zu "
                "SS=%zu, expected 23/23/35)",
                b.fs.size(), b.hs.size(), b.ss.size());
        exit(1);
    }

    return b;
}

static ssize_t write_full(int fd, const uint8_t* data, size_t len) {
    size_t done = 0;
    while (done < len) {
        ssize_t n = write(fd, data + done, len - done);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) {
            errno = EIO;
            return -1;
        }
        done += (size_t)n;
    }
    return (ssize_t)done;
}

// FunctionFS v2 layout required by f_fs.c (__ffs_data_got_descs):
//   usb_functionfs_descs_head_v2 { magic, length, flags }  (12 bytes)
//   u32 fs_count, u32 hs_count, u32 ss_count               (all counts first)
//   fs descriptors, hs descriptors, ss descriptors         (all descriptor bytes)
static bool write_ffs_descriptors(int ep0_fd, uint32_t flags) {
    DescBundle b = build_descriptors();

    size_t total = sizeof(usb_functionfs_descs_head_v2);
    total += 3 * sizeof(uint32_t);
    total += b.fs.size() + b.hs.size() + b.ss.size();

    std::vector<uint8_t> buf;
    buf.reserve(total);

    usb_functionfs_descs_head_v2 head;
    memset(&head, 0, sizeof(head));
    head.magic = htole32((uint32_t)FUNCTIONFS_DESCRIPTORS_MAGIC_V2);
    head.length = htole32((uint32_t)total);
    head.flags = htole32(flags);
    append_struct(buf, head);

    append_le32(buf, b.fs_count);
    append_le32(buf, b.hs_count);
    append_le32(buf, b.ss_count);
    append_raw(buf, b.fs.data(), b.fs.size());
    append_raw(buf, b.hs.data(), b.hs.size());
    append_raw(buf, b.ss.data(), b.ss.size());

    if (buf.size() != total) {
        log_msg("internal error: descriptor buffer size mismatch (%zu != %zu)",
                buf.size(), total);
        return false;
    }

    errno = 0;
    ssize_t wr = write_full(ep0_fd, buf.data(), buf.size());
    int e = errno;
    if (wr < 0) {
        log_msg("FunctionFS descriptors write failed (flags=0x%x): %s (errno=%d)",
                flags, strerror(e), e);
        return false;
    }
    log_msg("FunctionFS v2 descriptors written: %zd bytes, flags=0x%x "
            "(FS=%u HS=%u SS=%u)",
            wr, flags, b.fs_count, b.hs_count, b.ss_count);
    return true;
}

static bool write_ffs_strings(int ep0_fd) {
    // __ffs_data_got_strings expects NUL-terminated single-byte (UTF-8/ASCII)
    // strings right after the language ID; the kernel converts them to UTF-16LE.
    static const char kIface[] = "iAP Interface";
    static const char kPtp[] = "PTP";
    static const char kAppleMobile[] = "Apple Mobile Device";
    static const char kMux[] = "Apple USB Multiplexor";
    static const char kNcm[] = "CDC NCM";
    static const char kNcmData[] = "CDC NCM Data";
    static const char kAppleEth[] = "Apple Ethernet";

    // __ffs_data_got_strings expects NUL-terminated single-byte (UTF-8/ASCII)
    // strings right after the language ID; the kernel converts them to UTF-16LE.
    const char* strings[5] = {nullptr, nullptr, nullptr, nullptr, nullptr};
    uint32_t str_count = 1;
    if (g_usb_profile == UsbProfile::Iphone) {
        strings[0] = kPtp;
        strings[1] = kAppleMobile;
        str_count = 2;
    } else if (g_usb_profile == UsbProfile::Carplay) {
        strings[0] = kPtp;        // iInterface 1: PTP
        strings[1] = kMux;        // 2: Apple USB Multiplexor
        strings[2] = kAppleEth;   // 3: AppleUSBEthernet
        (void)kNcm;
        (void)kNcmData;
        if (g_ffs_variant == 1) str_count = 1;
        else if (g_ffs_variant == 2) str_count = 2;
        else str_count = 3;
    } else {
        strings[0] = kIface;
    }

    uint32_t str_bytes = 0;
    for (uint32_t i = 0; i < str_count; ++i) {
        str_bytes += (uint32_t)strlen(strings[i]) + 1;
    }
    const uint32_t total = (uint32_t)sizeof(usb_functionfs_strings_head) +
                           (uint32_t)sizeof(uint16_t) + str_bytes;

    std::vector<uint8_t> buf;
    buf.reserve(total);

    usb_functionfs_strings_head head;
    memset(&head, 0, sizeof(head));
    head.magic = htole32((uint32_t)FUNCTIONFS_STRINGS_MAGIC);
    head.length = htole32(total);
    head.str_count = htole32(str_count);
    head.lang_count = htole32(1);
    append_struct(buf, head);

    uint16_t lang = htole16(0x0409);
    append_raw(buf, &lang, sizeof(lang));
    for (uint32_t i = 0; i < str_count; ++i) {
        append_raw(buf, strings[i], strlen(strings[i]) + 1);
    }

    if (buf.size() != total) {
        log_msg("internal error: strings buffer size mismatch");
        return false;
    }

    errno = 0;
    ssize_t wr = write_full(ep0_fd, buf.data(), buf.size());
    int e = errno;
    if (wr < 0) {
        log_msg("FunctionFS strings write failed: %s (errno=%d)", strerror(e), e);
        return false;
    }
    log_msg("FunctionFS strings written: %zd bytes, lang=0x0409, count=%u "
            "str1=\"%s\"%s%s%s",
            wr, str_count, strings[0],
            str_count > 1 ? " str2=\"" : "", str_count > 1 ? strings[1] : "",
            str_count > 2 ? "\" (…)" : "");
    return true;
}

// ---------------------------------------------------------------------------
// iAP2 LINK SYN frame
// ---------------------------------------------------------------------------
// Standard 23-byte iAP2 LINK SYN frame:
//   [0..7]   header: FF 5A 00 17 80 63 00 00
//            (sync FF 5A, length=0x0017 big-endian, CONTROL=SYN, seq=99,
//             ack=0, session=0)
//   [8]      header checksum: (uint8_t)(0 - sum(header[0..7]))
//   [9..21]  13-byte SYN payload (version, limits, 1 Control session desc)
//   [22]     payload checksum: (uint8_t)(0 - sum(payload[0..12]))
static std::vector<uint8_t> build_iap2_link_syn(void) {
    const uint8_t header[8] = {
        IAP2_LINK_SYNC0,  // 0xFF
        IAP2_LINK_SYNC1,  // 0x5A
        IAP2_LINK_TYPE_SYN, // 0x00 (length high byte)
        0x17,             // length low byte -> total 23 bytes big-endian
        0x80,             // CONTROL = SYN
        0x63,             // sequence = 99
        0x00,             // ack = 0
        0x00,             // session = 0
    };
    const uint8_t payload[13] = {
        0x01,             // version = 1
        0x04,             // max_outstanding = 4
        0x08, 0x00,       // max_packet_len = 2048
        0x07, 0xD0,       // retransmit_timeout = 2000 ms
        0x00, 0x6E,       // cum_ack_timeout = 110 ms
        0x03,             // max_retransmissions = 3
        0x02,             // max_cum_ack = 2
        0x0A, 0x00, 0x01, // Control session desc: id=10, type=Control, ver=1
    };

    uint32_t header_sum = 0;
    for (size_t i = 0; i < sizeof(header); ++i) {
        header_sum += header[i];
    }
    const uint8_t header_chk = (uint8_t)(0u - header_sum);

    uint32_t payload_sum = 0;
    for (size_t i = 0; i < sizeof(payload); ++i) {
        payload_sum += payload[i];
    }
    const uint8_t payload_chk = (uint8_t)(0u - payload_sum);

    std::vector<uint8_t> frame;
    frame.reserve(sizeof(header) + 1 + sizeof(payload) + 1);
    frame.insert(frame.end(), header, header + sizeof(header));
    frame.push_back(header_chk);
    frame.insert(frame.end(), payload, payload + sizeof(payload));
    frame.push_back(payload_chk);
    return frame;
}

// ---------------------------------------------------------------------------
// EP1 writer thread and EP2 reader thread
// ---------------------------------------------------------------------------
static void enqueue_tx(const std::vector<uint8_t>& frame) {
    {
        std::lock_guard<std::mutex> lk(g_tx_mutex);
        if (g_stop.load()) return;
        g_tx_queue.push_back(frame);
    }
    g_tx_cv.notify_one();
}

static void block_managed_signals(void) {
    sigset_t set;
    sigemptyset(&set);
    sigaddset(&set, SIGINT);
    sigaddset(&set, SIGTERM);
    sigaddset(&set, SIGUSR1);
    pthread_sigmask(SIG_BLOCK, &set, nullptr);
}

static void* ep_writer_thread(void* arg) {
    (void)arg;
    block_managed_signals();
    for (;;) {
        std::vector<uint8_t> frame;
        {
            std::unique_lock<std::mutex> lk(g_tx_mutex);
            g_tx_cv.wait(lk, [] {
                return g_stop.load() || g_worker_stop.load() || !g_tx_queue.empty();
            });
            if (g_stop.load() || g_worker_stop.load()) break;
            frame = std::move(g_tx_queue.front());
            g_tx_queue.pop_front();
        }
        if (g_ep1_fd < 0) {
            log_msg("EP1 writer: endpoint not open, dropping %zu bytes",
                    frame.size());
            continue;
        }
        errno = 0;
        ssize_t wr = write(g_ep1_fd, frame.data(), frame.size());
        int e = errno;
        if (wr < 0) {
            if (e == EINTR) continue;
            log_msg("EP1 write failed: %s (errno=%d), frame_len=%zu", strerror(e),
                    e, frame.size());
            log_hexdump("EP1 TX FAIL", frame.data(), frame.size());
            usleep(20000);
            continue;
        }
        log_msg("EP1 TX %zd bytes", wr);
        log_hexdump("EP1 TX", frame.data(), frame.size());
    }
    return nullptr;
}

static void respond_to_iap2_probe(void) {
    log_msg("iAP2 detect probe FF 55 02 00 EE 10 received on EP2");
    // 1) Echo the 6-byte iAP2 detect frame.
    std::vector<uint8_t> echo(IAP2_DETECT, IAP2_DETECT + sizeof(IAP2_DETECT));
    enqueue_tx(echo);
    // 2) Follow with the iAP2 LINK SYN frame to advance the head unit.
    std::vector<uint8_t> syn = build_iap2_link_syn();
    log_msg("Sending iAP2 LINK SYN frame (%zu bytes)", syn.size());
    enqueue_tx(syn);
}

static void* ep_reader_thread(void* arg) {
    (void)arg;
    block_managed_signals();
    std::vector<uint8_t> carry;
    std::chrono::steady_clock::time_point last_probe =
        std::chrono::steady_clock::time_point();

    for (;;) {
        if (g_stop.load() || g_worker_stop.load()) break;
        if (g_ep2_fd < 0) {
            usleep(50000);
            continue;
        }
        uint8_t buf[4096];
        errno = 0;
        ssize_t n = read(g_ep2_fd, buf, sizeof(buf));
        int e = errno;
        if (n > 0 && g_carplay_mode.load()) {
            // CarPlay configuration: this endpoint is the USBMUX bulk OUT pipe
            // (host -> phone). Feed it into the iPhone-side stack.
            if (g_iphone_stack) {
                log_msg("[USBMUX RX] %zd bytes", n);
                g_iphone_stack->on_usbmux_bytes(buf, (size_t)n);
            } else {
                log_msg("[USBMUX RX] %zd bytes (stack not ready, raw)", n);
                log_hexdump("USBMUX RX", buf, (size_t)n);
            }
            continue;
        }
        if (n > 0) {
            log_msg("EP2 RX %zd bytes", n);
            log_hexdump("EP2 RX", buf, (size_t)n);

            std::vector<uint8_t> scan;
            scan.reserve(carry.size() + (size_t)n);
            scan.insert(scan.end(), carry.begin(), carry.end());
            scan.insert(scan.end(), buf, buf + (size_t)n);

            const size_t plen = sizeof(IAP2_DETECT);
            bool found = false;
            for (size_t i = 0; i + plen <= scan.size(); ++i) {
                if (memcmp(&scan[i], IAP2_DETECT, plen) == 0) {
                    found = true;
                    break;
                }
            }
            if (found) {
                auto now = std::chrono::steady_clock::now();
                auto since = std::chrono::duration_cast<std::chrono::milliseconds>(
                                 now - last_probe)
                                 .count();
                if (last_probe == std::chrono::steady_clock::time_point() ||
                    since >= 200) {
                    last_probe = now;
                    respond_to_iap2_probe();
                } else {
                    log_msg("iAP2 probe repeated within %lld ms, throttled",
                            (long long)since);
                }
            }

            if (scan.size() > plen - 1) {
                carry.assign(scan.end() - (ptrdiff_t)(plen - 1), scan.end());
            } else {
                carry = scan;
            }
        } else if (n == 0) {
            usleep(10000);
        } else {
            if (g_stop.load() || g_worker_stop.load()) break;
            if (e == EINTR) continue;
            if (e == EBADF || e == ENODEV || e == ESHUTDOWN) {
                if (g_stop.load() || g_worker_stop.load()) break;
            }
            usleep(50000);
        }
    }
    return nullptr;
}

// Create worker threads with managed signals blocked in the child (inherited).
static void spawn_worker(const char* name, void* (*fn)(void*),
                         std::atomic<bool>& started_flag) {
    if (started_flag.exchange(true)) return;
    sigset_t block_set, old_set;
    sigemptyset(&block_set);
    sigaddset(&block_set, SIGINT);
    sigaddset(&block_set, SIGTERM);
    sigaddset(&block_set, SIGUSR1);
    pthread_sigmask(SIG_BLOCK, &block_set, &old_set);

    pthread_t th;
    int rc = pthread_create(&th, nullptr, fn, nullptr);
    pthread_sigmask(SIG_SETMASK, &old_set, nullptr);
    if (rc != 0) {
        started_flag.store(false);
        log_msg("failed to create %s thread: %s", name, strerror(rc));
        return;
    }
    pthread_detach(th);
    log_msg("%s thread started", name);
}

// ---------------------------------------------------------------------------
// NCM (device role) TX: wrap one Ethernet frame into an NTB16 block
// ---------------------------------------------------------------------------
static void put_le16_at(std::vector<uint8_t>& b, size_t off, uint16_t v) {
    b[off] = (uint8_t)v;
    b[off + 1] = (uint8_t)(v >> 8);
}

static void ncm_enqueue_eth(const std::vector<uint8_t>& eth) {
    if (eth.empty() || eth.size() > 16000) return;
    std::vector<uint8_t> block(28 + eth.size());
    block[0] = 0x4E; block[1] = 0x43; block[2] = 0x4D; block[3] = 0x48;  // NCMH
    put_le16_at(block, 4, 12);  // wHeaderLength
    put_le16_at(block, 6, g_ncm_ntb_seq++);
    put_le16_at(block, 8, (uint16_t)block.size());  // wBlockLength
    put_le16_at(block, 10, 12);                     // wNdpIndex
    block[12] = 0x4E; block[13] = 0x43; block[14] = 0x4D; block[15] = 0x30;  // NCM0
    put_le16_at(block, 16, 16);        // wLength (NDP16)
    put_le16_at(block, 18, 0);         // wNextNdpIndex
    put_le16_at(block, 20, 28);        // datagram index
    put_le16_at(block, 22, (uint16_t)eth.size());  // datagram length
    put_le16_at(block, 24, 0);         // terminator
    put_le16_at(block, 26, 0);
    memcpy(&block[28], eth.data(), eth.size());
    if (block.size() % 512 == 0) block.push_back(0);
    {
        std::lock_guard<std::mutex> lk(g_ncm_tx_mutex);
        g_ncm_tx_queue.push_back(std::move(block));
    }
    g_ncm_tx_cv.notify_all();
}

static void* ncm_writer_thread(void* arg) {
    (void)arg;
    block_managed_signals();
    for (;;) {
        std::vector<uint8_t> block;
        {
            std::unique_lock<std::mutex> lk(g_ncm_tx_mutex);
            g_ncm_tx_cv.wait(lk, [] {
                return g_stop.load() || g_worker_stop.load() ||
                       !g_ncm_tx_queue.empty();
            });
            if (g_stop.load() || g_worker_stop.load()) break;
            block = std::move(g_ncm_tx_queue.front());
            g_ncm_tx_queue.pop_front();
        }
        if (g_ncm_in_fd < 0) continue;
        size_t off = 0;
        while (off < block.size()) {
            ssize_t w = write(g_ncm_in_fd, block.data() + off, block.size() - off);
            if (w <= 0) {
                if (errno == EINTR) continue;
                break;
            }
            off += (size_t)w;
        }
    }
    return nullptr;
}

static void* ncm_reader_thread(void* arg) {
    (void)arg;
    block_managed_signals();
    std::vector<uint8_t> buf(16384);
    for (;;) {
        if (g_stop.load() || g_worker_stop.load()) break;
        if (g_ncm_out_fd < 0) {
            usleep(50000);
            continue;
        }
        ssize_t n = read(g_ncm_out_fd, buf.data(), buf.size());
        if (n > 0) {
            if (g_iphone_stack) g_iphone_stack->on_ncm_raw(buf.data(), (size_t)n);
        } else {
            if (g_stop.load() || g_worker_stop.load()) break;
            usleep(20000);
        }
    }
    return nullptr;
}

static void ensure_worker_threads(void) {
    spawn_worker("EP1-writer", ep_writer_thread, g_writer_started);
    spawn_worker("EP2-reader", ep_reader_thread, g_reader_started);
    spawn_worker("NCM-writer", ncm_writer_thread, g_ncm_writer_started);
    spawn_worker("NCM-reader", ncm_reader_thread, g_ncm_reader_started);
}

// ---------------------------------------------------------------------------
// EP0 setup handling
// ---------------------------------------------------------------------------
static void handle_setup(const usb_ctrlrequest& setup) {
    const uint8_t bm = setup.bRequestType;
    const uint8_t req = setup.bRequest;
    const uint16_t wValue = le16toh(setup.wValue);
    const uint16_t wIndex = le16toh(setup.wIndex);
    const uint16_t wLength = le16toh(setup.wLength);
    const bool dir_in = (bm & USB_DIR_IN) != 0;

    log_msg("EP0 SETUP bmRequestType=0x%02X bRequest=0x%02X wValue=0x%04X "
            "wIndex=0x%04X wLength=%u (%s)",
            bm, req, wValue, wIndex, wLength, dir_in ? "IN" : "OUT");

    if (req == 0x53) {
        // Toyota head unit query: does this iPhone support CarPlay?
        // bmRequestType is typically 0xC0 (IN | VENDOR | DEVICE/INTERFACE).
        uint8_t resp[4] = {carplay_53_reply_value(), 0x00, 0x00, 0x00};
        size_t n = wLength;
        if (n > sizeof(resp)) n = sizeof(resp);
        if (dir_in) {
            errno = 0;
            ssize_t wr = write(g_ep0_fd, resp, n);
            int e = errno;
            log_msg("0x53 CarPlay query -> response {%02x %02x %02x %02x} "
                    "truncated to %zu byte(s), write=%zd%s%s",
                    resp[0], resp[1], resp[2], resp[3], n, wr,
                    wr < 0 ? " errno=" : "", wr < 0 ? strerror(e) : "");
            if (g_usb_profile == UsbProfile::Iphone) {
                g_iphone_last_53_ms.store(mono_ms_now());
            }
        } else {
            // Unexpected OUT direction: consume wLength (or ack with zero bytes).
            uint8_t dummy = 0;
            ssize_t rd = (wLength == 0) ? read(g_ep0_fd, &dummy, 0)
                                        : read(g_ep0_fd, &dummy, 0);
            log_msg("0x53 with OUT direction, ack read=%zd", rd);
        }
        return;
    }

    if (req == 0x52) {
        // Apple "CarPlay configuration request" (bmRequestType 0xC0, wValue 0,
        // wIndex 4, wLength 1): the receiver (DiPlay on the car head unit)
        // sends this to an iPhone that is still in its normal USB
        // configuration; the iPhone acknowledges with 1 byte and then
        // re-enumerates into its CarPlay USB configuration while STAYING a
        // USB device. (See DiPlay IphoneUsbHost.CARPLAY_CONFIGURATION_REQUEST.)
        static const uint8_t resp1[1] = {0x00};
        if (dir_in) {
            size_t n = wLength;
            if (n > sizeof(resp1)) n = sizeof(resp1);
            errno = 0;
            ssize_t wr = write(g_ep0_fd, resp1, n);
            log_msg("0x52 CarPlay configuration request -> %zu byte(s) "
                    "(write=%zd%s)",
                    n, wr, wr < 0 ? strerror(errno) : "");
        } else {
            uint8_t dummy = 0;
            ssize_t rd = read(g_ep0_fd, &dummy, 0);
            log_msg("0x52 (OUT direction) ack read=%zd", rd);
        }
        if (g_usb_profile == UsbProfile::Iphone) {
            log_msg("CarPlay configuration request -> schedule re-enumeration "
                    "into CarPlay USB config (stay device)");
            g_carplay_reenum.store(true);
        }
        return;
    }

    if (req == 0x51) {
        // Toyota / OEM MFi CarPlay USB Role Switch request:
        // head unit asks iPhone (device) to switch to USB Host mode while
        // the head unit flips into USB Device (2b37:9e8e, apple_eap_desay).
        uint8_t dummy = 0;
        errno = 0;
        ssize_t rd = read(g_ep0_fd, &dummy, 0);
        int e = errno;
        log_msg("0x51 Role Switch request ACK (0-byte ep0 read=%zd%s%s)",
                rd, rd < 0 ? " errno=" : "", rd < 0 ? strerror(e) : "");
        g_post_switch_53_ms.store(0);
        g_iphone_last_53_ms.store(0);
        if (g_usb_profile == UsbProfile::Iphone ||
            g_usb_profile == UsbProfile::Iap2) {
            if (!g_role_requested.exchange(true)) {
                log_msg("Role Switch scheduled by bRequest 0x51 (profile=%s)",
                        usb_profile_name(g_usb_profile));
            }
        } else {
            log_msg("0x51 ignored (already in %s profile)",
                    usb_profile_name(g_usb_profile));
        }
        return;
    }

    if (g_usb_profile == UsbProfile::Carplay && (bm & USB_TYPE_MASK) == USB_TYPE_CLASS) {
        // CDC NCM class requests on the control interface (if 1). Answer the
        // minimal set a host (DiPlay NcmUsbBridge / Linux cdc_ncm) needs.
        const uint8_t recipient = bm & 0x1F;
        const uint8_t type = bm & 0x60;
        (void)recipient;
        (void)type;
        if (req == 0x80) {
            // GET_NTB_PARAMETERS: 28-byte CDC NCM parameter block.
            uint8_t p[28];
            memset(p, 0, sizeof(p));
            // wLength(2), bmNtbFormatsSupported(2) = NTB16(bit0) | NTB32(bit1)
            p[0] = 28; p[1] = 0;
            p[2] = 0x03; p[3] = 0x00;
            // dwNtbInMaxSize = 4096
            p[4] = 0x00; p[5] = 0x10; p[6] = 0x00; p[7] = 0x00;
            // wNdbInDivisor = 4, wNdbInPayloadRemainder = 0 (defaults)
            p[8] = 4; p[9] = 0; p[10] = 0; p[11] = 0;
            // wNdbInAlignment = 4
            p[12] = 4; p[13] = 0;
            // wNtbOutMaxSize = 4096
            p[14] = 0x00; p[15] = 0x10; p[16] = 0; p[17] = 0;
            p[18] = 4; p[19] = 0; p[20] = 0; p[21] = 0; p[22] = 4; p[23] = 0;
            // wNtbOutMaxDatagrams = 0xFFFF?
            p[24] = 0xFF; p[25] = 0xFF; p[26] = 0; p[27] = 0;
            size_t n = wLength;
            if (n > sizeof(p) && (dir_in || wLength == 0)) n = sizeof(p);
            if (n > sizeof(p)) n = sizeof(p);
            ssize_t wr = write(g_ep0_fd, p, n);
            log_msg("NCM GET_NTB_PARAMETERS -> %zu bytes (write=%zd)", n, wr);
            return;
        }
        if (req == 0x82 || req == 0x84 || req == 0x86 || req == 0x88) {
            // GET_NTB_FORMAT(0x82), GET_NTB_INPUT_SIZE(0x84),
            // GET_CRC_MODE(0x86), GET_MAX_DATAGRAM_SIZE(0x88).
            uint8_t r[8];
            memset(r, 0, sizeof(r));
            size_t rlen = 8;
            if (req == 0x82) { r[0] = 0x00; rlen = 1; }       // NTB16
            else if (req == 0x84) { r[0] = 0x00; r[1] = 0x10; r[2] = 0; r[3] = 0; rlen = 8; } // 4096
            else if (req == 0x86) { r[0] = 0; r[1] = 0; rlen = 2; }  // no CRC
            else { r[0] = 0xDC; r[1] = 0x05; rlen = 2; }       // 1500
            size_t n = wLength;
            if (n > rlen) n = rlen;
            ssize_t wr = write(g_ep0_fd, r, n);
            log_msg("NCM GET 0x%02X -> %zu bytes (write=%zd)", req, n, wr);
            return;
        }
        if (!dir_in) {
            // SET requests (SET_NTB_FORMAT 0x81, SET_NTB_INPUT_SIZE 0x83,
            // SET_CRC_MODE 0x85, SET_MAX_DATAGRAM_SIZE 0x87, SET_ALTSETTING?):
            // accept by ACKing the status stage (0-byte read).
            uint8_t dummy = 0;
            errno = 0;
            ssize_t rd = read(g_ep0_fd, &dummy, 0);
            log_msg("NCM SET 0x%02X (wValue=0x%04X wIndex=0x%04X wLength=%u) "
                    "-> ACK read=%zd", req, wValue, wIndex, wLength, rd);
            return;
        }
        {
            uint8_t dummy = 0;
            ssize_t wr = write(g_ep0_fd, &dummy, 0);
            log_msg("NCM class IN 0x%02X (wLength=%u) -> zero-length reply=%zd",
                    req, wLength, wr);
            return;
        }
    }

    // Unknown control request: always complete the bus transaction.
    uint8_t dummy = 0;
    errno = 0;
    ssize_t ret;
    if (dir_in) {
        ret = write(g_ep0_fd, &dummy, 0);
        log_msg("Unknown SETUP IN 0x%02X: empty status response write=%zd",
                req, ret);
    } else {
        ret = read(g_ep0_fd, &dummy, 0);
        log_msg("Unknown SETUP OUT 0x%02X: 0-byte ack read=%zd", req, ret);
    }
    if (ret < 0) {
        log_msg("Unknown SETUP response failed: %s (errno=%d)", strerror(errno),
                errno);
    }
}

// ---------------------------------------------------------------------------
// USB / network scanning after role switch
// ---------------------------------------------------------------------------
static std::set<std::string> snapshot_dir_entries(const char* dir_path) {
    std::set<std::string> names;
    DIR* d = opendir(dir_path);
    if (d == nullptr) return names;
    struct dirent* ent;
    while ((ent = readdir(d)) != nullptr) {
        std::string name(ent->d_name);
        if (name == "." || name == "..") continue;
        names.insert(name);
    }
    closedir(d);
    return names;
}

struct ScanCounters {
    int new_devices = 0;
    int new_interfaces = 0;
    int new_nets = 0;
};

static std::string parent_usb_name(const std::string& entry) {
    size_t pos = entry.find(':');
    if (pos == std::string::npos) return std::string();
    return entry.substr(0, pos);
}

static void scan_usb_devices_once(std::set<std::string>& seen,
                                  ScanCounters& counters) {
    const char* base = "/sys/bus/usb/devices";
    DIR* d = opendir(base);
    if (d == nullptr) return;
    struct dirent* ent;
    while ((ent = readdir(d)) != nullptr) {
        std::string name(ent->d_name);
        if (name == "." || name == "..") continue;
        if (seen.count(name)) continue;
        std::string path = std::string(base) + "/" + name;

        std::string vid;
        if (read_file_trim(path + "/idVendor", vid)) {
            seen.insert(name);
            ++counters.new_devices;
            std::string pid, product, manufacturer, serial, bcd, devclass,
                num_intf;
            read_file_trim(path + "/idProduct", pid);
            read_file_trim(path + "/product", product);
            read_file_trim(path + "/manufacturer", manufacturer);
            read_file_trim(path + "/serial", serial);
            read_file_trim(path + "/bcdDevice", bcd);
            read_file_trim(path + "/bDeviceClass", devclass);
            read_file_trim(path + "/bNumInterfaces", num_intf);
            log_msg("[USB][DEV] %s idVendor=%s idProduct=%s product=\"%s\" "
                    "manufacturer=\"%s\" serial=\"%s\" bcdDevice=%s "
                    "bDeviceClass=%s bNumInterfaces=%s",
                    name.c_str(), vid.c_str(), pid.c_str(), product.c_str(),
                    manufacturer.c_str(), serial.c_str(), bcd.c_str(),
                    devclass.c_str(), num_intf.c_str());
            continue;
        }

        std::string iclass;
        if (read_file_trim(path + "/bInterfaceClass", iclass)) {
            seen.insert(name);
            ++counters.new_interfaces;
            std::string isub, iproto, idrv;
            read_file_trim(path + "/bInterfaceSubClass", isub);
            read_file_trim(path + "/bInterfaceProtocol", iproto);
            read_file_trim(path + "/driver/module", idrv);

            std::string pname = parent_usb_name(name);
            std::string pvid, ppid, pproduct;
            if (!pname.empty()) {
                std::string ppath = std::string(base) + "/" + pname;
                read_file_trim(ppath + "/idVendor", pvid);
                read_file_trim(ppath + "/idProduct", ppid);
                read_file_trim(ppath + "/product", pproduct);
            }
            log_msg("[USB][INTF] %s bInterfaceClass=0x%s "
                    "bInterfaceSubClass=0x%s bInterfaceProtocol=0x%s "
                    "parent=%s idVendor=%s idProduct=%s product=\"%s\"",
                    name.c_str(), iclass.c_str(), isub.c_str(), iproto.c_str(),
                    pname.c_str(), pvid.c_str(), ppid.c_str(), pproduct.c_str());
        }
    }
    closedir(d);
}

static void log_ipv6_for_interface(const char* ifname) {
    FILE* f = fopen("/proc/net/if_inet6", "r");
    if (f == nullptr) {
        log_msg("[NET] %s: /proc/net/if_inet6 unavailable", ifname);
        return;
    }
    char line[256];
    bool any = false;
    while (fgets(line, sizeof(line), f) != nullptr) {
        char addr[40];
        char dev[64];
        if (sscanf(line, "%39s %*s %*s %*s %*s %63s", addr, dev) == 2) {
            if (strcmp(dev, ifname) == 0) {
                any = true;
                log_msg("[NET] %s IPv6=%s", ifname, addr);
            }
        }
    }
    fclose(f);
    if (!any) {
        log_msg("[NET] %s IPv6: none assigned yet", ifname);
    }
}

static void log_ip_addr_show(const char* ifname) {
    std::string cmd = std::string("ip addr show ") + ifname + " 2>&1";
    FILE* p = popen(cmd.c_str(), "r");
    if (p == nullptr) {
        log_msg("[NET] %s: popen(ip addr show) failed: %s", ifname,
                strerror(errno));
        return;
    }
    char line[512];
    while (fgets(line, sizeof(line), p) != nullptr) {
        size_t len = strlen(line);
        while (len > 0 && (line[len - 1] == '\n' || line[len - 1] == '\r')) {
            line[--len] = '\0';
        }
        log_msg("[ip addr show %s] %s", ifname, line);
    }
    int rc = pclose(p);
    log_msg("[NET] %s: ip addr show exited rc=%d", ifname, rc);
}

static bool find_link_local_ipv6(const char* ifname, std::string& addr_out) {
    FILE* f = fopen("/proc/net/if_inet6", "r");
    if (f == nullptr) return false;
    char line[256];
    bool found = false;
    while (fgets(line, sizeof(line), f) != nullptr) {
        char addr[40];
        char dev[64];
        if (sscanf(line, "%39s %*s %*s %*s %*s %63s", addr, dev) == 2) {
            if (strcmp(dev, ifname) == 0 && strncasecmp(addr, "fe80", 4) == 0) {
                addr_out = addr;
                found = true;
                break;
            }
        }
    }
    fclose(f);
    return found;
}

static void log_command_output(const char* tag, const std::string& cmd) {
    log_msg("[CMD][%s] %s", tag, cmd.c_str());
    FILE* p = popen(cmd.c_str(), "r");
    if (p == nullptr) {
        log_msg("[CMD][%s] popen failed: %s (errno=%d)", tag, strerror(errno),
                errno);
        return;
    }
    char line[1024];
    int lines = 0;
    while (fgets(line, sizeof(line), p) != nullptr) {
        size_t len = strlen(line);
        while (len > 0 && (line[len - 1] == '\n' || line[len - 1] == '\r')) {
            line[--len] = '\0';
        }
        log_msg("[%s] %s", tag, line);
        ++lines;
    }
    int rc = pclose(p);
    log_msg("[CMD][%s] exited rc=%d lines=%d", tag, rc, lines);
}

static void activate_network_interface(const char* ifname) {
    log_msg("[NET] === activating interface %s (ip link set up + IPv6/IPv4 "
            "readiness) ===",
            ifname);

    // Android does not bring a freshly enumerated usb0/ncm0 interface up by
    // itself, so explicitly set it UP first.
    std::string up_cmd =
        std::string("ip link set ") + ifname + " up 2>&1";
    log_command_output("ip link set", up_cmd);

    // Poll up to 3 seconds for a fe80:: link-local IPv6 address.
    std::string link_local;
    bool ipv6_ready = false;
    const auto deadline =
        std::chrono::steady_clock::now() + std::chrono::milliseconds(3000);
    int poll = 0;
    for (;;) {
        ++poll;
        if (find_link_local_ipv6(ifname, link_local)) {
            ipv6_ready = true;
            break;
        }
        if (std::chrono::steady_clock::now() >= deadline) break;
        usleep(100000);
    }
    if (ipv6_ready) {
        log_msg("[NET] %s fe80 IPv6 ready after %d poll(s): %s", ifname, poll,
                link_local.c_str());
    } else {
        log_msg("[NET] %s fe80 IPv6 not observed within 3 seconds (%d polls)",
                ifname, poll);
    }

    log_ipv6_for_interface(ifname);
    log_command_output("ip addr show",
                       std::string("ip addr show ") + ifname + " 2>&1");
    log_command_output("ip -6 neigh show",
                       std::string("ip -6 neigh show dev ") + ifname + " 2>&1");

    // Android policy routing (netd) has no "lookup main" fallback rule, so
    // an unmanaged interface (usb0 created by the car's CDC-NCM gadget) has
    // no reachable route for our sockets: connect() -> ENETUNREACH (101)
    // without a single packet leaving.  Add an oif rule into table main
    // (sockets are bound with SO_BINDTODEVICE, making the oif rule match)
    // plus the fe80::/64 main-table route if the kernel did not add it.
    {
        std::string i6_route = std::string("ip -6 route replace fe80::/64 dev ") +
                               ifname + " table main 2>&1";
        log_command_output("ip -6 route replace", i6_route);
        (void)system((std::string("ip -6 rule del pref 30000 oif ") + ifname +
                      " lookup main 2>/dev/null").c_str());
        std::string i6_rule = std::string("ip -6 rule add pref 30000 oif ") +
                              ifname + " lookup main 2>&1";
        log_command_output("ip -6 rule add", i6_rule);
        (void)system((std::string("ip -4 rule del pref 30000 oif ") + ifname +
                      " lookup main 2>/dev/null").c_str());
        std::string i4_rule = std::string("ip -4 rule add pref 30000 oif ") +
                              ifname + " lookup main 2>&1";
        log_command_output("ip -4 rule add", i4_rule);
        log_command_output("ip -6 rule show",
                           std::string("ip -6 rule show 2>&1"));
        log_command_output("ip -6 route show table main",
                           std::string("ip -6 route show table main 2>&1"));
    }
}

static void scan_net_interfaces_once(
    std::set<std::string>& seen, const std::set<std::string>& preexisting,
    ScanCounters& counters, bool& found_net,
    std::vector<std::string>& detected_names) {
    static const char* const kCandidates[] = {"usb0", "ncm0", "eth0"};
    for (size_t i = 0; i < sizeof(kCandidates) / sizeof(kCandidates[0]); ++i) {
        const char* name = kCandidates[i];
        std::string sys = std::string("/sys/class/net/") + name;
        if (access(sys.c_str(), F_OK) != 0) continue;
        if (preexisting.count(name) != 0) continue;
        found_net = true;
        if (!seen.insert(name).second) continue;
        ++counters.new_nets;
        detected_names.push_back(name);

        std::string mac, operstate, mtu, flags;
        read_file_trim(sys + "/address", mac);
        read_file_trim(sys + "/operstate", operstate);
        read_file_trim(sys + "/mtu", mtu);
        read_file_trim(sys + "/flags", flags);
        log_msg("[NET] interface %s detected: MAC=%s operstate=%s mtu=%s "
                "flags=%s",
                name, mac.c_str(), operstate.c_str(), mtu.c_str(), flags.c_str());
        log_ipv6_for_interface(name);
        log_ip_addr_show(name);
    }
}

// ---------------------------------------------------------------------------
// USB Role Switch + Host-mode scan
// ---------------------------------------------------------------------------
static int profile_endpoint_count() {
    if (g_usb_profile == UsbProfile::Carplay) return 7;
    if (g_usb_profile == UsbProfile::Iphone) return 5;
    return 2;
}

// Opens ep1..epN of the current profile and selects the endpoints used by the
// writer (g_ep1_fd, device -> host) and reader (g_ep2_fd, host -> device).
// CarPlay config order (real iPhone config 6): ep1=0x02 PTP OUT,
// ep2=0x81 PTP IN, ep3=0x83 PTP INT, ep4=0x04 USBMUX OUT, ep5=0x85 USBMUX IN,
// ep6=0x86 ETH IN, ep7=0x05 ETH OUT, ep8=0x87 NCM INT, ep9=0x88 NCM DATA IN,
// ep10=0x06 NCM DATA OUT, ep11=0x89 NCM2 DATA IN, ep12=0x07 NCM2 DATA OUT.
static bool open_profile_endpoints(bool log_each) {
    const int n = profile_endpoint_count();
    // NOTE: no FUNCTIONFS_VIRTUAL_ADDR -> endpoint files are ep1..epN, and
    // the host-visible endpoint addresses are the dwc3 autoconfig values.
    std::vector<int> fds;
    for (int i = 1; i <= n; ++i) {
        char path[64];
        snprintf(path, sizeof(path), "/dev/usb-ffs/iap2/ep%d", i);
        int fd = open(path, O_RDWR | O_CLOEXEC);
        if (fd < 0) {
            log_msg("FATAL: open %s failed: %s (errno=%d)", path,
                    strerror(errno), errno);
            for (int f : fds) close(f);
            return false;
        }
        fds.push_back(fd);
        if (log_each) {
            log_msg("Opened %s (fd=%d, endpoint %d/%d)", path, fd, i, n);
        }
    }
    g_extra_ep_fds = fds;
    if (g_usb_profile == UsbProfile::Carplay) {
        g_ep1_fd = fds[4];  // USBMUX IN 0x85 (TX to host)
        g_ep2_fd = fds[3];  // USBMUX OUT 0x04 (RX from host)
        g_ncm_in_fd = -1;   // NCM now provided by kernel ncm function (netdev)
        g_ncm_out_fd = -1;
    } else {
        g_ep1_fd = fds[0];
        g_ep2_fd = fds[1];
        g_ncm_in_fd = -1;
        g_ncm_out_fd = -1;
    }
    return true;
}

static void close_endpoint_fds(void) {
    g_ep1_fd = -1;
    g_ep2_fd = -1;
    g_ncm_in_fd = -1;
    g_ncm_out_fd = -1;
    for (int fd : g_extra_ep_fds) {
        if (fd >= 0) close(fd);
    }
    g_extra_ep_fds.clear();
    if (g_ep0_fd >= 0) {
        close(g_ep0_fd);
        g_ep0_fd = -1;
    }
}

static std::string read_text_file_or_empty(const char* path) {
    FILE* f = fopen(path, "rb");
    if (!f) return std::string();
    std::string out;
    char buf[4096];
    size_t n;
    while ((n = fread(buf, 1, sizeof(buf), f)) > 0) out.append(buf, n);
    fclose(f);
    return out;
}

// ---------------------------------------------------------------------------
// Device-mode TAP bridge (NCM <-> kernel IPv6 stack) + AirPlay session start
// ---------------------------------------------------------------------------
static int g_tap_fd = -1;
static std::atomic<bool> g_tap_reader_started{false};
static std::unique_ptr<AirPlayCarPlaySession> g_dev_airplay;
static std::mutex g_dev_airplay_mutex;

static void* tap_reader_thread(void* arg) {
    (void)arg;
    block_managed_signals();
    std::vector<uint8_t> buf(4096);
    for (;;) {
        if (g_stop.load()) break;
        int fd = g_tap_fd;
        if (fd < 0) {
            usleep(50000);
            continue;
        }
        ssize_t n = read(fd, buf.data(), buf.size());
        if (n > 0) {
            if (g_iphone_stack) g_iphone_stack->send_ncm_frame(buf.data(), (size_t)n);
        } else {
            if (g_stop.load()) break;
            usleep(2000);
        }
    }
    return nullptr;
}

static bool ensure_tap_link() {
    if (g_tap_fd >= 0) return true;
    int fd = open("/dev/net/tun", O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        log_msg("[TAP] open /dev/net/tun failed: %s", strerror(errno));
        return false;
    }
    struct ifreq ifr;
    memset(&ifr, 0, sizeof(ifr));
    ifr.ifr_flags = (short)(IFF_TAP | IFF_NO_PI);
    strncpy(ifr.ifr_name, "ncm0", IFNAMSIZ - 1);
    if (ioctl(fd, TUNSETIFF, &ifr) < 0) {
        log_msg("[TAP] TUNSETIFF failed: %s", strerror(errno));
        close(fd);
        return false;
    }
    g_tap_fd = fd;
    int rc1 = system("ip link set ncm0 address 02:00:00:00:00:01 2>/dev/null");
    int rc2 = system("ip link set ncm0 up 2>/dev/null");
    int rc3 = system("ip -6 addr replace fe80::1/64 dev ncm0 nodad 2>/dev/null");
    log_msg("[TAP] ncm0 created fd=%d (addr=%d up=%d ip6=%d)", g_tap_fd, rc1, rc2,
            rc3);
    if (!g_tap_reader_started.exchange(true)) {
        pthread_t th;
        if (pthread_create(&th, nullptr, tap_reader_thread, nullptr) == 0) {
            pthread_detach(th);
        } else {
            g_tap_reader_started.store(false);
        }
    }
    return true;
}

static std::string find_ncm_netdev() {
    for (int i = 0; i < 8; ++i) {
        char p[64];
        snprintf(p, sizeof(p), "/sys/class/net/usb%d", i);
        if (access(p, F_OK) == 0) {
            return std::string("usb") + std::to_string(i);
        }
    }
    if (access("/sys/class/net/ncm0", F_OK) == 0) return "ncm0";
    return std::string();
}

static void start_device_airplay(const std::string& ip, uint16_t port) {
    std::lock_guard<std::mutex> lk(g_dev_airplay_mutex);
    if (g_dev_airplay) {
        log_msg("[AIRPLAY-DEV] session already exists (target [%s]:%u)",
                ip.c_str(), (unsigned)port);
        return;
    }
    std::string ifname = find_ncm_netdev();
    if (ifname.empty()) {
        log_msg("[AIRPLAY-DEV] no kernel ncm netdev (usbN) found yet; cannot "
                "start AirPlay");
        return;
    }
    {
        char cmd[160];
        snprintf(cmd, sizeof(cmd), "ip link set %s up 2>/dev/null",
                 ifname.c_str());
        int rc = system(cmd);
        log_msg("[AIRPLAY-DEV] using netdev %s (up rc=%d)", ifname.c_str(), rc);
    }
    std::string host = ip;
    if (host.find(':') != std::string::npos && host.find('%') == std::string::npos) {
        host += "%" + ifname;
    }
    AirPlaySessionConfig cfg;
    cfg.state_dir = STATE_DIR;
    cfg.ncm_ifname = ifname;
    cfg.target_host = host;
    cfg.target_port = port;
    cfg.enable_mdns = false;
    cfg.enable_discovery_probe = false;
    cfg.session_endpoint_file = std::string(STATE_DIR) + "/session_endpoint.txt";
    cfg.logger = [](const std::string& line) {
        log_msg("[AIRPLAY-DEV] %s", line.c_str());
    };
    cfg.touch_observer = [](const TouchContact& c, int pw, int ph) {
        log_msg("[TOUCH] slot=%d x=%.1f y=%.1f down=%d phone=%dx%d", c.slot, c.x,
                c.y, c.down ? 1 : 0, pw, ph);
    };
    g_dev_airplay.reset(new AirPlayCarPlaySession(std::move(cfg)));
    if (g_dev_airplay->start()) {
        log_msg("[AIRPLAY-DEV] started target=%s:%u ctrl_port=%u timing_port=%u",
                host.c_str(), (unsigned)port,
                (unsigned)g_dev_airplay->local_ctrl_port(),
                (unsigned)g_dev_airplay->local_timing_port());
    } else {
        log_msg("[AIRPLAY-DEV] AirPlayCarPlaySession start failed");
        g_dev_airplay.reset();
    }
}

static void ensure_iphone_stack() {
    if (g_iphone_stack) return;
    g_iphone_stack.reset(new iphone_stack::IphoneStack(
        [](const std::vector<uint8_t>& frame) { enqueue_tx(frame); },
        [](const std::string& s) { log_msg("[IPHONE] %s", s.c_str()); }));
    const std::string kdir = "/data/local/tmp/carplay/";
    std::string pub = read_text_file_or_empty((kdir + "iphone_device_pub_pkcs1.pem").c_str());
    std::string cert = read_text_file_or_empty((kdir + "iphone_device_cert.pem").c_str());
    std::string key = read_text_file_or_empty((kdir + "iphone_device_key.pem").c_str());
    if (pub.empty()) {
        log_msg("[IPHONE] WARNING: iphone_device_pub_pkcs1.pem missing; "
                "lockdown DevicePublicKey will be empty");
    }
    std::vector<uint8_t> pubv(pub.begin(), pub.end());
    std::vector<uint8_t> certv(cert.begin(), cert.end());
    std::vector<uint8_t> keyv(key.begin(), key.end());
    g_iphone_stack->set_identity(pubv, "88:70:15:aa:bb:cc", certv, keyv);
    g_iphone_stack->set_lockdown_tls(!key.empty() && !cert.empty());
    g_iphone_stack->set_ncm_tx([](const std::vector<uint8_t>& eth) {
        ncm_enqueue_eth(eth);
    });
    g_iphone_stack->set_tcp_event_cb([](const std::string& s) {
        log_msg("[IPHONE-TCP] %s", s.c_str());
    });
    g_iphone_stack->set_tcp_data_cb([](const uint8_t* d, size_t n) {
        log_msg("[IPHONE-TCP-RX] %zu bytes", n);
        log_hexdump("IPHONE-TCP-RX", d, n < 256 ? n : 256);
    });
    // Device-mode NCM frames are bridged into a kernel TAP interface (ncm0) so
    // the existing socket-based AirPlay controller session can be reused.
    g_iphone_stack->set_ncm_frame_cb([](const uint8_t* eth, size_t len) {
        (void)eth;
        (void)len;
    });
    g_iphone_stack->set_start_session_cb(
        [](const std::string& ip, uint16_t port, const std::string& aid,
           const std::string& pk) {
            log_msg("[IPHONE] 0x4301 CarPlayStartSession target=[%s]:%u "
                    "accessoryId=%s publicKey=%s",
                    ip.c_str(), (unsigned)port, aid.c_str(), pk.c_str());
            if (!ip.empty() && port != 0) start_device_airplay(ip, port);
        });
    log_msg("[IPHONE] stack ready (identity pub=%zu cert=%zu key=%zu)",
            pub.size(), cert.size(), key.size());
}

// Prepare configfs multi-configuration iPhone layout: configs b.1..b.6 exist,
// configuration b.6 carries the carkit FFS function + two kernel ncm functions
// (NCM with real CDC functional descriptors).  b.1..b.5 stay as dummy configs
// so the device advertises bNumConfigurations=6 and CarPlay is config #6.
// ---------------------------------------------------------------------------
// Extra FunctionFS instances for the iPhone-like multi-configuration layout
// ---------------------------------------------------------------------------
struct ExtraFfsCtx {
    int fd;
    const char* label;
};

static void* extra_ffs_event_thread(void* arg) {
    ExtraFfsCtx* ctx = static_cast<ExtraFfsCtx*>(arg);
    for (;;) {
        if (g_stop.load()) break;
        usb_functionfs_event ev;
        errno = 0;
        ssize_t n = read(ctx->fd, &ev, sizeof(ev));
        if (n < 0) {
            if (errno == EINTR) continue;
            if (g_stop.load()) break;
            usleep(20000);
            continue;
        }
        if (n < (ssize_t)sizeof(ev)) {
            usleep(10000);
            continue;
        }
        if (ev.type == FUNCTIONFS_SETUP) {
            const usb_ctrlrequest& r = ev.u.setup;
            const uint16_t wLen = (uint16_t)le16toh(r.wLength);
            log_msg("[%s] SETUP bm=0x%02x req=0x%02x wValue=0x%04x "
                    "wIndex=0x%04x len=%u",
                    ctx->label, (unsigned)r.bRequestType,
                    (unsigned)r.bRequest, (unsigned)le16toh(r.wValue),
                    (unsigned)le16toh(r.wIndex), (unsigned)wLen);
            if (r.bRequest == 0x53) {
                uint8_t resp[4] = {carplay_53_reply_value(), 0x00, 0x00, 0x00};
                size_t n2 = wLen < 4 ? wLen : 4;
                ssize_t wr = write(ctx->fd, resp, n2);
                log_msg("[%s] 0x53 -> {%02x 00 00 00} write=%zd", ctx->label,
                        resp[0], wr);
            } else if (r.bRequest == 0x51) {
                uint8_t dummy = 0;
                (void)read(ctx->fd, &dummy, 0);
                log_msg("[%s] 0x51 -> schedule carplay re-enumeration",
                        ctx->label);
                g_post_switch_53_ms.store(0);
                g_carplay_reenum.store(true);
            } else if (wLen == 0) {
                uint8_t dummy = 0;
                (void)read(ctx->fd, &dummy, 0);
            } else if (r.bRequestType & 0x80) {
                std::vector<uint8_t> z(wLen, 0);
                (void)write(ctx->fd, z.data(), z.size());
            } else {
                std::vector<uint8_t> z(wLen, 0);
                (void)read(ctx->fd, z.data(), z.size());
            }
        } else if (ev.type == FUNCTIONFS_ENABLE) {
            log_msg("[%s] EVENT: FUNCTIONFS_ENABLE (this function is active)",
                    ctx->label);
        } else if (ev.type == FUNCTIONFS_DISABLE) {
            log_msg("[%s] EVENT: FUNCTIONFS_DISABLE", ctx->label);
        } else if (ev.type == FUNCTIONFS_SUSPEND) {
            log_msg("[%s] EVENT: FUNCTIONFS_SUSPEND", ctx->label);
        }
    }
    return nullptr;
}

static int prepare_extra_ffs(const char* inst, const char* mnt, int variant,
                             const char* label) {
    char cmd[640];
    snprintf(cmd, sizeof(cmd),
             "mkdir -p /config/usb_gadget/g1/functions/ffs.%s 2>/dev/null; "
             "mkdir -p %s 2>/dev/null; umount %s 2>/dev/null; "
             "mount -t functionfs %s %s 2>/dev/null",
             inst, mnt, mnt, inst, mnt);
    if (system(cmd) != 0) {
        log_msg("extra ffs %s: mkdir/mount failed", label);
        return -1;
    }
    char path[256];
    snprintf(path, sizeof(path), "%s/ep0", mnt);
    int fd = open(path, O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        log_msg("extra ffs %s: open %s failed: %s", label, path,
                strerror(errno));
        return -1;
    }
    int saved_variant = g_ffs_variant;
    g_ffs_variant = variant;
    const uint32_t flags = (uint32_t)(FUNCTIONFS_HAS_FS_DESC |
                                      FUNCTIONFS_HAS_HS_DESC |
                                      FUNCTIONFS_HAS_SS_DESC |
                                      FUNCTIONFS_ALL_CTRL_RECIP);
    bool ok = write_ffs_descriptors(fd, flags);
    if (ok) write_ffs_strings(fd);
    g_ffs_variant = saved_variant;
    if (!ok) {
        log_msg("extra ffs %s: descriptor write failed", label);
        close(fd);
        return -1;
    }
    ExtraFfsCtx* ctx = new ExtraFfsCtx{fd, label};
    pthread_t th;
    if (pthread_create(&th, nullptr, extra_ffs_event_thread, ctx) == 0) {
        pthread_detach(th);
    }
    log_msg("extra ffs %s ready (fd=%d, variant=%d)", label, fd, variant);
    return fd;
}

static void carplay_composite_prepare_configs() {
    // iPhone-like six-configuration layout (like a real iPhone after the
    // CarPlay mode switch):
    //   b.1 = ffs.ptp   (PTP only, 06/01/01)            -- default config
    //   b.2 = ffs.d2    (PTP only; diagnostic so the active config is logged)
    //   b.3 = ffs.pm    (PTP + USBMUX)
    //   b.4 = ffs.iap2  (PTP + USBMUX + AppleUSBEthernet)
    //   b.5 = ffs.pm    + ncm.c5a + ncm.c5b   (PTP+MUX+NCM x2)
    //   b.6 = ffs.iap2  + ncm.cp0 + ncm.cp1   (PTP+MUX+ETH+NCM x2 = CarPlay)
    (void)system("umount /data/local/tmp/carplay/ffs_d0 2>/dev/null; "
                 "rmdir /config/usb_gadget/g1/functions/ffs.d0 2>/dev/null");
    (void)system("rmdir /config/usb_gadget/g1/functions/qdss.d0 2>/dev/null");
    (void)system("mkdir -p /config/usb_gadget/g1/functions/ncm.cp0 "
                 "/config/usb_gadget/g1/functions/ncm.cp1 "
                 "/config/usb_gadget/g1/functions/ncm.c5a "
                 "/config/usb_gadget/g1/functions/ncm.c5b 2>/dev/null");
    for (int i = 2; i <= 6; ++i) {
        char cmd[160];
        snprintf(cmd, sizeof(cmd),
                 "mkdir -p /config/usb_gadget/g1/configs/b.%d 2>/dev/null", i);
        (void)system(cmd);
    }
    for (int i = 1; i <= 6; ++i) {
        char cmd[160];
        snprintf(cmd, sizeof(cmd),
                 "rm -f /config/usb_gadget/g1/configs/b.%d/f* 2>/dev/null", i);
        (void)system(cmd);
    }
    int r1 = system("cd /config/usb_gadget/g1/configs/b.1 && "
                    "ln -s ../../functions/ffs.ptp f1");
    int r2 = system("cd /config/usb_gadget/g1/configs/b.2 && "
                    "ln -s ../../functions/ffs.d2 f1");
    int r3 = system("cd /config/usb_gadget/g1/configs/b.3 && "
                    "ln -s ../../functions/ffs.pm f1");
    int r4 = system("cd /config/usb_gadget/g1/configs/b.4 && "
                    "ln -s ../../functions/ffs.iap2 f1");
    int r5 = system("cd /config/usb_gadget/g1/configs/b.5 && "
                    "ln -s ../../functions/ffs.pm f1 && "
                    "ln -s ../../functions/ncm.c5a f2 && "
                    "ln -s ../../functions/ncm.c5b f3");
    int r6 = system("cd /config/usb_gadget/g1/configs/b.6 && "
                    "ln -s ../../functions/ffs.iap2 f1 && "
                    "ln -s ../../functions/ncm.cp0 f2 && "
                    "ln -s ../../functions/ncm.cp1 f3");
    log_msg("configfs: b.1(ffs.ptp)=%d b.2(ffs.d2)=%d b.3(ffs.pm)=%d "
            "b.4(ffs.iap2)=%d b.5(ffs.pm+ncm.c5a/b)=%d "
            "b.6(ffs.iap2+ncm.cp0/cp1)=%d",
            r1, r2, r3, r4, r5, r6);
}

static void perform_carplay_reenum(void) {
    ensure_iphone_stack();
    log_msg("=== CARPLAY RE-ENUMERATION: iPhone-like 6-config layout "
            "(b.1=PTP, b.2=mass, b.3=PTP+MUX, b.4=PTP+MUX+ETH, "
            "b.5=PTP+MUX+NCMx2, b.6=PTP+MUX+ETH+NCMx2) ===");
    g_worker_stop.store(true);
    g_tx_cv.notify_all();
    // 1) Unbind UDC so the host sees a disconnect; pending FFS ep reads wake.
    if (write_sysfs_value(UDC_PATH, "none", true) == 0) {
        log_msg("CarPlay re-enum: UDC unloaded (\"none\")");
    } else {
        log_msg("CarPlay re-enum: UDC \"none\" write failed: %s",
                strerror(errno));
    }
    usleep(250000);
    // 2) Close endpoint fds and ep0 (FunctionFS resets on close/reopen ep0).
    close_endpoint_fds();
    usleep(120000);
    // 3) configfs: six-configuration iPhone layout
    g_usb_profile = UsbProfile::Carplay;
    g_carplay_mode.store(true);
    g_ffs_variant = 0;
    if (!g_extra_ffs_ready) {
        if (prepare_extra_ffs("ptp", "/data/local/tmp/carplay/ffs_ptp", 1,
                              "ffs.ptp") < 0) {
            log_msg("CarPlay re-enum: ffs.ptp prepare failed");
            return;
        }
        if (prepare_extra_ffs("pm", "/data/local/tmp/carplay/ffs_pm", 2,
                              "ffs.pm") < 0) {
            log_msg("CarPlay re-enum: ffs.pm prepare failed");
            return;
        }
        if (prepare_extra_ffs("d2", "/data/local/tmp/carplay/ffs_d2", 1,
                              "ffs.d2") < 0) {
            log_msg("CarPlay re-enum: ffs.d2 prepare failed");
            return;
        }
        g_extra_ffs_ready = true;
    }
    carplay_composite_prepare_configs();
    usleep(100000);
    g_ep0_fd = open(EP0_PATH, O_RDWR | O_CLOEXEC);
    if (g_ep0_fd < 0) {
        log_msg("CarPlay re-enum: reopen %s failed: %s", EP0_PATH,
                strerror(errno));
        return;
    }
    const uint32_t flags_all =
        (uint32_t)(FUNCTIONFS_HAS_FS_DESC | FUNCTIONFS_HAS_HS_DESC |
                   FUNCTIONFS_HAS_SS_DESC | FUNCTIONFS_ALL_CTRL_RECIP);
    const uint32_t flags_std = (uint32_t)(FUNCTIONFS_HAS_FS_DESC |
                                          FUNCTIONFS_HAS_HS_DESC |
                                          FUNCTIONFS_HAS_SS_DESC);
    bool ok = write_ffs_descriptors(g_ep0_fd, flags_all);
    if (!ok) ok = write_ffs_descriptors(g_ep0_fd, flags_std);
    if (!ok) {
        log_msg("CarPlay re-enum: write carkit FFS descriptors failed");
        return;
    }
    write_ffs_strings(g_ep0_fd);
    // 4) Rebind the UDC.
    if (write_sysfs_value(UDC_PATH, "a600000.dwc3", true) != 0) {
        log_msg("CarPlay re-enum: UDC bind failed: %s", strerror(errno));
        return;
    }
    log_msg("CarPlay re-enum: UDC rebound to a600000.dwc3");
    usleep(400000);
    // 5) Reopen the 7 carkit FFS endpoints:
    //    ep1=0x02, ep2=0x81, ep3=0x83, ep4=0x04 (USBMUX OUT),
    //    ep5=0x85 (USBMUX IN), ep6=0x86 (ETH IN), ep7=0x05 (ETH OUT).
    if (!open_profile_endpoints(false)) {
        log_msg("CarPlay re-enum: endpoint reopen failed");
        return;
    }
    log_msg("CarPlay re-enum: endpoints reopened ep1(tx)=%d ep2(rx)=%d count=%zu",
            g_ep1_fd, g_ep2_fd, g_extra_ep_fds.size());
    // 6) Restart worker threads (NCM now handled by kernel ncm netdev).
    g_worker_stop.store(false);
    g_writer_started.store(false);
    g_reader_started.store(false);
    g_ncm_writer_started.store(false);
    g_ncm_reader_started.store(false);
    ensure_worker_threads();
    log_msg("CarPlay composite re-enum done; config 6 exposes ffs carkit "
            "(3 interfaces) + ncm0 + ncm1 (kernel ncm, CDC descriptors)");
    g_carplay_post_switch.store(true);
}

struct NcmSnifferCtx {
    std::string ifname;
    std::atomic<bool>* stop;
};

static void* ncm_sniffer_thread(void* arg) {
    std::unique_ptr<NcmSnifferCtx> ctx(static_cast<NcmSnifferCtx*>(arg));
    int fd = socket(AF_PACKET, SOCK_RAW, htons(ETH_P_ALL));
    if (fd < 0) {
        log_msg("[SNIFF] socket(AF_PACKET) failed on %s: %s",
                ctx->ifname.c_str(), strerror(errno));
        return nullptr;
    }
    unsigned int ifidx = if_nametoindex(ctx->ifname.c_str());
    if (ifidx == 0) {
        log_msg("[SNIFF] if_nametoindex(%s) failed", ctx->ifname.c_str());
        close(fd);
        return nullptr;
    }
    struct sockaddr_ll sll;
    memset(&sll, 0, sizeof(sll));
    sll.sll_family = AF_PACKET;
    sll.sll_protocol = htons(ETH_P_ALL);
    sll.sll_ifindex = static_cast<int>(ifidx);
    if (bind(fd, reinterpret_cast<struct sockaddr*>(&sll), sizeof(sll)) < 0) {
        log_msg("[SNIFF] bind(%s) failed: %s", ctx->ifname.c_str(),
                strerror(errno));
        close(fd);
        return nullptr;
    }
    log_msg("[SNIFF] listening on %s (ifindex=%u)", ctx->ifname.c_str(), ifidx);
    uint8_t buf[2048];
    int rx_logged = 0;
    int tx_logged = 0;
    while (!ctx->stop->load() && !g_terminate.load()) {
        struct pollfd pfd;
        pfd.fd = fd;
        pfd.events = POLLIN;
        pfd.revents = 0;
        int prc = poll(&pfd, 1, 250);
        if (prc <= 0) continue;
        struct sockaddr_ll from;
        socklen_t fromlen = sizeof(from);
        ssize_t n = recvfrom(fd, buf, sizeof(buf), 0,
                             reinterpret_cast<struct sockaddr*>(&from),
                             &fromlen);
        if (n < 14) continue;
        const bool is_tx = (from.sll_pkttype == PACKET_OUTGOING);
        if (is_tx) {
            if (tx_logged >= 8) continue;
            ++tx_logged;
        } else {
            if (rx_logged >= 40) continue;
            ++rx_logged;
        }
        uint16_t ethertype = static_cast<uint16_t>((buf[12] << 8) | buf[13]);
        char info[256] = {0};
        if (ethertype == 0x86DD && n >= 54) {
            char src6[INET6_ADDRSTRLEN] = {0};
            char dst6[INET6_ADDRSTRLEN] = {0};
            inet_ntop(AF_INET6, buf + 22, src6, sizeof(src6));
            inet_ntop(AF_INET6, buf + 38, dst6, sizeof(dst6));
            uint8_t nh = buf[20];
            if ((nh == 6 || nh == 17) && n >= 58) {
                uint16_t sp = static_cast<uint16_t>((buf[54] << 8) | buf[55]);
                uint16_t dp = static_cast<uint16_t>((buf[56] << 8) | buf[57]);
                snprintf(info, sizeof(info), "IPv6 nh=%u %s:%u -> %s:%u",
                         nh, src6, sp, dst6, dp);
            } else if (nh == 58 && n >= 56) {
                snprintf(info, sizeof(info), "ICMPv6 type=%u code=%u %s -> %s",
                         buf[54], buf[55], src6, dst6);
            } else {
                snprintf(info, sizeof(info), "IPv6 nh=%u %s -> %s",
                         nh, src6, dst6);
            }
        } else if (ethertype == 0x0800 && n >= 34) {
            char src4[INET_ADDRSTRLEN] = {0};
            char dst4[INET_ADDRSTRLEN] = {0};
            inet_ntop(AF_INET, buf + 26, src4, sizeof(src4));
            inet_ntop(AF_INET, buf + 30, dst4, sizeof(dst4));
            uint8_t proto = buf[23];
            snprintf(info, sizeof(info), "IPv4 proto=%u %s -> %s",
                     proto, src4, dst4);
        } else {
            snprintf(info, sizeof(info), "ethertype=0x%04X", ethertype);
        }
        log_msg("[SNIFF %s] len=%zd src=%02x:%02x:%02x:%02x:%02x:%02x "
                "dst=%02x:%02x:%02x:%02x:%02x:%02x %s",
                is_tx ? "TX" : "RX", n,
                buf[6], buf[7], buf[8], buf[9], buf[10], buf[11],
                buf[0], buf[1], buf[2], buf[3], buf[4], buf[5], info);
        if (!is_tx) {
            size_t dump_len = static_cast<size_t>(n) < 96
                                  ? static_cast<size_t>(n)
                                  : 96;
            log_hexdump("SNIFF RX", buf, dump_len);
        }
    }
    close(fd);
    log_msg("[SNIFF] stopped on %s (rx_logged=%d tx_logged=%d)",
            ctx->ifname.c_str(), rx_logged, tx_logged);
    return nullptr;
}

static void perform_role_switch(void) {
    if (g_switching.exchange(true)) return;
    log_msg("=== USB ROLE SWITCH BEGIN (phone peripheral -> USB Host) ===");
    touch_marker(ROLE_MARKER);

    // Snapshot pre-switch USB / network entries so only newly enumerated
    // devices and interfaces are reported after the switch.
    std::set<std::string> seen_usb = snapshot_dir_entries("/sys/bus/usb/devices");
    std::set<std::string> preexisting_net =
        snapshot_dir_entries("/sys/class/net");
    std::set<std::string> seen_net;

    // Stop worker threads.
    g_stop.store(true);
    g_tx_cv.notify_all();
    g_timer_cv.notify_all();

    // 1) Close ep1 / ep2 / ep0 and detach the gadget from the UDC.
    close_endpoint_fds();
    log_msg("Endpoint fds closed (ep1/ep2/ep0%s)",
            g_usb_profile == UsbProfile::Iphone ? "/ep3-ep5" : "");
    if (write_sysfs_value(UDC_PATH, "none", true) == 0) {
        log_msg("UDC unloaded (\"none\" written to %s)", UDC_PATH);
    } else {
        log_msg("UDC \"none\" write failed; falling back to empty string");
        write_sysfs_value(UDC_PATH, "\n", true);
        log_msg("UDC unloaded (empty string written to %s)", UDC_PATH);
    }

    // 2) Flip role-switch nodes to host. Skip ROLE_NODE_3 (typec data_role)
    //    when ROLE_NODE_1/2 already succeeded, because typec data_role blocks
    //    for 2.5 seconds and fails with errno=70 on OPPO PKJ110, delaying
    //    claiming the car's iAP Interface right after enumeration.
    log_msg("Writing host mode to role-switch nodes");
    int rc_r1 = write_sysfs_value(ROLE_NODE_1, "host", true);
    int rc_r2 = write_sysfs_value(ROLE_NODE_2, "host", true);
    if (rc_r1 != 0 && rc_r2 != 0) {
        write_sysfs_value(ROLE_NODE_3, "host", true);
    } else {
        log_msg("Role switch nodes 1/2 succeeded (rc=%d/%d); skipping slow "
                "typec data_role node",
                rc_r1, rc_r2);
    }

    // 3) Poll up to 10 seconds (200 ms interval) for car head unit USB
    //    devices and CDC-NCM network interfaces.
    ScanCounters counters;
    bool found_net = false;
    std::vector<std::string> detected_net_names;
    const auto start = std::chrono::steady_clock::now();
    const auto deadline = start + std::chrono::seconds(10);
    int poll_count = 0;

    for (;;) {
        if (g_terminate.load()) break;
        ++poll_count;
        scan_usb_devices_once(seen_usb, counters);
        scan_net_interfaces_once(seen_net, preexisting_net, counters, found_net,
                                 detected_net_names);

        if (counters.new_devices > 0 && found_net) {
            log_msg("[SCAN] USB device and NCM network interface both present "
                    "after poll %d",
                    poll_count);
            break;
        }
        if (std::chrono::steady_clock::now() >= deadline) break;
        usleep(200000);
    }

    long long elapsed_ms =
        std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - start)
            .count();
    if (found_net) {
        log_msg("[SCAN] completed in %lld ms (%d polls): new_usb_devices=%d "
                "new_usb_interfaces=%d new_net_interfaces=%d net_found=yes",
                elapsed_ms, poll_count, counters.new_devices,
                counters.new_interfaces, counters.new_nets);
    } else {
        log_msg("[SCAN] completed in %lld ms (%d polls): new_usb_devices=%d "
                "new_usb_interfaces=%d new_net_interfaces=%d net_found=no "
                "(usb0/ncm0/eth0 not detected)",
                elapsed_ms, poll_count, counters.new_devices,
                counters.new_interfaces, counters.new_nets);
    }

    // 4) Bring up any newly detected usb0/ncm0/eth0, wait for fe80:: IPv6 and
    //    print ip addr show + ip -6 neigh show. Also start a raw Ethernet
    //    sniffer on the NCM interface to capture every packet from the car.
    std::set<std::string> activated_nets;
    std::atomic<bool> sniff_stop{false};
    pthread_t sniff_tid{};
    bool sniff_started = false;
    for (const std::string& name : detected_net_names) {
        if (g_terminate.load()) break;
        if (!activated_nets.insert(name).second) continue;
        activate_network_interface(name.c_str());
        if (!sniff_started) {
            NcmSnifferCtx* sctx = new NcmSnifferCtx{name, &sniff_stop};
            if (pthread_create(&sniff_tid, nullptr, ncm_sniffer_thread, sctx) ==
                0) {
                sniff_started = true;
            } else {
                delete sctx;
            }
        }
    }

    // 5) Open the car head unit iAP2 USB Host interface and run the iAP2
    //    handshake / CSM main loop until terminated or unplugged.
    if (!g_terminate.load()) {
        set_usb_host_logger([](const std::string& line) {
            log_msg("[USBH] %s", line.c_str());
        });
        set_iap2_logger([](const std::string& line) {
            log_msg("[IAP2] %s", line.c_str());
        });

        log_msg("[HOST] scanning for car iAP2 USB Host interface");

        // Candidate priority (set by scan_usb_host_iap2_targets):
        //   50 = 0xFF/0xF0/0x00 ("iAP Interface" iAP2 link interface)
        //   20 = 0xFF/0xF0/0x01 (EA protocol interface, fallback only)
        //   10 = other vendor-specific 0xFF interfaces
        // Rotate across candidates until one returns iAP2 RX bytes, then lock
        // onto it for the rest of the session.
        bool fatal_usb = false;
        for (int round = 0; !g_terminate.load() && !fatal_usb; ++round) {
            if (round > 0) usleep(1000000);
            std::vector<UsbHostIap2Target> candidates =
                scan_usb_host_iap2_targets();
            log_msg("=== HOST candidate round %d (%zu candidates) ===",
                    round + 1, candidates.size());
            for (size_t ci = 0; ci < candidates.size(); ++ci) {
                const UsbHostIap2Target& t = candidates[ci];
                log_msg("[HOST] candidate[%zu] if=%u prio=%d "
                        "class=0x%02X/0x%02X/0x%02X alt=%u str=\"%s\" dev=%s",
                        ci, t.interface_number, t.priority, t.interface_class,
                        t.interface_subclass, t.interface_protocol,
                        t.alt_setting, t.interface_string.c_str(),
                        t.device_path.c_str());
            }
            if (candidates.empty()) continue;

            // When a dedicated iAP2 link interface (prio>=50, proto=0x00) is
            // present, do NOT rotate onto CarLife/WeLink EA ports (they NAK
            // bulk OUT and closing/reopening if=1 resets its link state).
            bool has_iap_link = false;
            for (const auto& t : candidates) {
                if (t.priority >= 50) has_iap_link = true;
            }
            if (has_iap_link) {
                std::vector<UsbHostIap2Target> filtered;
                for (const auto& t : candidates) {
                    if (t.priority >= 50) filtered.push_back(t);
                }
                candidates.swap(filtered);
                log_msg("[HOST] dedicated iAP link interface present; "
                        "staying on prio>=50 candidate(s) only (%zu)",
                        candidates.size());
            }

            for (size_t ci = 0;
                 ci < candidates.size() && !g_terminate.load() && !fatal_usb;
                 ++ci) {
                const UsbHostIap2Target cand = candidates[ci];
                UsbHostIap2Device host_dev;
                std::string open_err;
                if (!host_dev.open_target(cand, &open_err)) {
                    log_msg("[HOST] open_target(if=%u) failed: %s",
                            cand.interface_number, open_err.c_str());
                    continue;
                }
                const unsigned alt_num = host_dev.target().alt_setting;
                log_msg("=== HOST trying candidate if=%u alt=%u proto=0x%02X "
                        "ep_in=0x%02X ep_out=0x%02X str='%s' ===",
                        cand.interface_number, alt_num,
                        host_dev.target().interface_protocol,
                        host_dev.target().ep_in_addr,
                        host_dev.target().ep_out_addr,
                        host_dev.target().interface_string.c_str());

                {
                    std::atomic<int> tx_ok{0};
                    std::atomic<int> tx_fail{0};
                    std::mutex host_tx_mutex;
                    auto transport =
                        [&host_dev, &host_tx_mutex, &tx_ok,
                         &tx_fail](const uint8_t* data, size_t len) -> bool {
                        std::lock_guard<std::mutex> lk(host_tx_mutex);
                        errno = 0;
                        ssize_t wr = host_dev.bulk_write(data, len, 400);
                        int e = errno;
                        if (wr != static_cast<ssize_t>(len)) {
                            tx_fail.fetch_add(1);
                            log_msg("[HOST TX] bulk_write failed len=%zu "
                                    "ret=%zd errno=%d (%s)",
                                    len, wr, e, strerror(e));
                            return false;
                        }
                        tx_ok.fetch_add(1);
                        log_msg("[HOST TX] %zu bytes", len);
                        log_hexdump("HOST TX", data, len);
                        return true;
                    };

                    Iap2ProtocolEngine engine(g_engine_mode);
                    std::mutex engine_mutex;
                    std::unique_ptr<AirPlayCarPlaySession> airplay_session;
                    bool airplay_attempted = false;
                    std::atomic<bool> got_rx{false};
                    std::atomic<bool> rx_stop{false};
                    std::atomic<bool> rx_fatal{false};
                    std::atomic<bool> rx_break{false};
                    std::atomic<bool> session_logged{false};

                    // Drop stale selftest endpoint lines so discovery does not
                    // latch onto the fake 0x4301 host; the real 0x4301 rewrites
                    // this file.
                    ::unlink((std::string(STATE_DIR) + "/session_endpoint.txt")
                                 .c_str());
                    if (!engine.init(transport, 0)) {
                        log_msg("[HOST] Iap2ProtocolEngine init failed");
                    } else {
                        // Start a dedicated continuous Bulk IN reader thread
                        // BEFORE engine.start() so an IN URB is always pending
                        // on ep_in (0x82) and never blocked by TX/tick.
                        struct HostRxCtx {
                            UsbHostIap2Device* dev;
                            Iap2ProtocolEngine* eng;
                            std::mutex* eng_mu;
                            std::atomic<bool>* stop;
                            std::atomic<bool>* got_rx;
                            std::atomic<bool>* fatal;
                            std::atomic<bool>* brk;
                            std::atomic<bool>* sess_logged;
                        };
                        HostRxCtx rx_ctx{&host_dev, &engine, &engine_mutex,
                                         &rx_stop,  &got_rx, &rx_fatal,
                                         &rx_break, &session_logged};
                        pthread_t rx_tid{};
                        bool rx_thread_ok =
                            (pthread_create(
                                 &rx_tid, nullptr,
                                 [](void* arg) -> void* {
                                     auto* c = static_cast<HostRxCtx*>(arg);
                                     uint8_t buf[4096];
                                     log_msg("[HOST RX] continuous reader "
                                             "thread started on ep=0x%02X",
                                             c->dev->target().ep_in_addr);
                                     while (!c->stop->load() &&
                                            !g_terminate.load()) {
                                         errno = 0;
                                         ssize_t n = c->dev->bulk_read(
                                             buf, sizeof(buf), 500);
                                         if (n > 0) {
                                             log_msg("[HOST RX] %zd bytes", n);
                                             log_hexdump(
                                                 "HOST RX", buf,
                                                 static_cast<size_t>(n));
                                             c->got_rx->store(true);
                                             std::lock_guard<std::mutex> lk(
                                                 *c->eng_mu);
                                             c->eng->feed(
                                                 buf, static_cast<size_t>(n));
                                             if (c->eng->session_started() &&
                                                 !c->sess_logged->exchange(
                                                     true)) {
                                                 log_msg(
                                                     "[HOST] CarPlay session "
                                                     "endpoint ready: %s",
                                                     c->eng->status_summary()
                                                         .c_str());
                                             }
                                             continue;
                                         }
                                         if (n < 0) {
                                             int e = errno;
                                             if (e == EINTR ||
                                                 e == ETIMEDOUT ||
                                                 e == EAGAIN ||
                                                 e == EWOULDBLOCK) {
                                                 continue;
                                             }
                                             log_msg("[HOST RX] bulk_read "
                                                     "ended errno=%d (%s)",
                                                     e, strerror(e));
                                             if (e == ENODEV ||
                                                 e == ESHUTDOWN) {
                                                 c->fatal->store(true);
                                             }
                                             c->brk->store(true);
                                             break;
                                         }
                                     }
                                     return nullptr;
                                 },
                                 &rx_ctx) == 0);

                        // Wait up to 400ms with Bulk IN already armed so any
                        // unsolicited DETECT/SYN from the car arrives first.
                        for (int w = 0; w < 8 && !got_rx.load() &&
                                        !g_terminate.load() && !rx_break.load();
                             ++w) {
                            usleep(50000);
                        }
                        {
                            std::lock_guard<std::mutex> lk(engine_mutex);
                            if (!got_rx.load()) {
                                engine.start();
                                log_msg("[HOST] engine initialized/started on "
                                        "if=%u (pre_rx=no): %s",
                                        cand.interface_number,
                                        engine.status_summary().c_str());
                            } else {
                                log_msg("[HOST] peer already sent iAP2 RX on "
                                        "if=%u (pre_rx=yes), skipping active "
                                        "start(): %s",
                                        cand.interface_number,
                                        engine.status_summary().c_str());
                            }
                        }

                        const auto trial_start =
                            std::chrono::steady_clock::now();
                        const long long trial_window_ms =
                            (host_dev.target().interface_subclass == 0xF0 &&
                             host_dev.target().interface_protocol == 0x00)
                                ? 120000LL
                                : 10000LL;
                        long long last_net_stats_log_ms = 0;

                        while (!g_terminate.load() && !fatal_usb &&
                               !rx_break.load()) {
                            bool auth_now = false;
                            bool airplay_trigger = false;
                            {
                                std::lock_guard<std::mutex> lk(engine_mutex);
                                engine.tick();
                                auth_now = engine.authenticated();
                                airplay_trigger =
                                    auth_now || engine.reached_aa05() ||
                                    engine.reached_4300() ||
                                    engine.session_started();
                            }
                            const bool network_ready =
                                found_net || !detected_net_names.empty();
                            if (!airplay_attempted && network_ready &&
                                airplay_trigger) {
                                airplay_attempted = true;
                                log_msg("[AIRPLAY] starting session "
                                        "(NCM ready: %s, iAP2 auth=%d)",
                                        detected_net_names.empty()
                                            ? "(none)"
                                            : detected_net_names.front().c_str(),
                                        auth_now ? 1 : 0);
                                AirPlaySessionConfig acfg;
                                acfg.state_dir = STATE_DIR;
                                if (!detected_net_names.empty()) {
                                    acfg.ncm_ifname = detected_net_names.front();
                                }
                                acfg.session_endpoint_file =
                                    std::string(STATE_DIR) +
                                    "/session_endpoint.txt";
                                acfg.logger = [](const std::string& line) {
                                    log_msg("[AIRPLAY] %s", line.c_str());
                                };
                                acfg.touch_observer = [](const TouchContact& c,
                                                         int pw, int ph) {
                                    log_msg("[TOUCH] slot=%d x=%.1f y=%.1f "
                                            "down=%d phone=%dx%d",
                                            c.slot, c.x, c.y, c.down ? 1 : 0,
                                            pw, ph);
                                };
                                airplay_session.reset(
                                    new AirPlayCarPlaySession(std::move(acfg)));
                                if (airplay_session->start()) {
                                    log_msg("[AIRPLAY] AirPlayCarPlaySession "
                                            "started (ctrl_port=%u "
                                            "timing_port=%u)",
                                            (unsigned)airplay_session
                                                ->local_ctrl_port(),
                                            (unsigned)airplay_session
                                                ->local_timing_port());
                                } else {
                                    log_msg("[AIRPLAY] AirPlayCarPlaySession "
                                            "start failed");
                                    airplay_session.reset();
                                }
                            }

                            usleep(100000);
                            if (rx_fatal.load()) {
                                fatal_usb = true;
                                break;
                            }
                            if (!got_rx.load()) {
                                long long elapsed =
                                    std::chrono::duration_cast<
                                        std::chrono::milliseconds>(
                                        std::chrono::steady_clock::now() -
                                        trial_start)
                                        .count();
                                if (elapsed - last_net_stats_log_ms >=
                                        10000LL &&
                                    !detected_net_names.empty()) {
                                    last_net_stats_log_ms = elapsed;
                                    const std::string& nn =
                                        detected_net_names.front();
                                    auto read_num =
                                        [](const std::string& p) -> long long {
                                        int fd = ::open(p.c_str(), O_RDONLY);
                                        if (fd < 0) return -1;
                                        char b[32] = {0};
                                        ssize_t r = ::read(fd, b, sizeof(b) - 1);
                                        ::close(fd);
                                        if (r <= 0) return -1;
                                        return atoll(b);
                                    };
                                    std::string base =
                                        "/sys/class/net/" + nn + "/statistics/";
                                    log_msg("[NET] %s stats while waiting: "
                                            "rx_pkts=%lld rx_bytes=%lld "
                                            "tx_pkts=%lld tx_bytes=%lld",
                                            nn.c_str(),
                                            read_num(base + "rx_packets"),
                                            read_num(base + "rx_bytes"),
                                            read_num(base + "tx_packets"),
                                            read_num(base + "tx_bytes"));
                                    log_command_output(
                                        "ip -6 neigh show",
                                        std::string("ip -6 neigh show dev ") +
                                            nn + " 2>&1");
                                }
                                if (elapsed >= trial_window_ms) {
                                    log_msg("[HOST] no iAP2 RX on if=%u after "
                                            "%lld ms (tx_ok=%d, tx_fail=%d), "
                                            "rotating to next candidate",
                                            cand.interface_number, elapsed,
                                            tx_ok.load(), tx_fail.load());
                                    break;
                                }
                            }
                        }
                        rx_stop.store(true);
                        if (rx_thread_ok) {
                            pthread_join(rx_tid, nullptr);
                        }
                        {
                            std::lock_guard<std::mutex> lk(engine_mutex);
                            log_msg("[HOST] candidate if=%u loop exit "
                                    "(got_rx=%s fatal_usb=%s): %s",
                                    cand.interface_number,
                                    got_rx.load() ? "yes" : "no",
                                    fatal_usb ? "yes" : "no",
                                    engine.status_summary().c_str());
                        }
                    }
                    if (airplay_session) {
                        airplay_session->stop();
                        airplay_session.reset();
                        log_msg("[AIRPLAY] AirPlayCarPlaySession stopped");
                    }
                    // engine destructor runs here and unregisters Rust callbacks
                    // before host_dev.close() executes below.
                }
                host_dev.close();
            }
        }
    }

    sniff_stop.store(true);
    if (sniff_started) {
        pthread_join(sniff_tid, nullptr);
    }

    log_msg("=== USB ROLE SWITCH DONE (phone is now USB Host) ===");
}

// ---------------------------------------------------------------------------
// Signals, timer, descriptors preparation
// ---------------------------------------------------------------------------
static void signal_handler(int sig) {
    if (sig == SIGINT || sig == SIGTERM) {
        g_terminate.store(true);
        g_stop.store(true);
    }
    // SIGUSR1 is only used to interrupt the ep0 read; flags are already set.
}

static void install_signal_handlers(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = signal_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0; // no SA_RESTART: interrupt blocking ep0 read
    sigaction(SIGINT, &sa, nullptr);
    sigaction(SIGTERM, &sa, nullptr);
    sigaction(SIGUSR1, &sa, nullptr);

    struct sigaction ign;
    memset(&ign, 0, sizeof(ign));
    ign.sa_handler = SIG_IGN;
    sigemptyset(&ign.sa_mask);
    sigaction(SIGPIPE, &ign, nullptr);
}

static void* timer_thread(void* arg) {
    (void)arg;
    block_managed_signals();
    if (g_trigger_after_ms == 0) return nullptr;

    std::unique_lock<std::mutex> lk(g_timer_mutex);
    bool stopped = g_timer_cv.wait_for(
        lk, std::chrono::milliseconds(g_trigger_after_ms),
        [] { return g_stop.load(); });
    lk.unlock();
    if (stopped || g_stop.load()) return nullptr;

    if (!g_role_requested.exchange(true)) {
        log_msg("--trigger-role-switch-after-ms %llu elapsed: scheduling Role "
                "Switch",
                g_trigger_after_ms);
    }
    pthread_kill(g_main_tid, SIGUSR1);
    return nullptr;
}

static void start_timer_thread(void) {
    if (g_trigger_after_ms == 0) return;
    sigset_t block_set, old_set;
    sigemptyset(&block_set);
    sigaddset(&block_set, SIGINT);
    sigaddset(&block_set, SIGTERM);
    sigaddset(&block_set, SIGUSR1);
    pthread_sigmask(SIG_BLOCK, &block_set, &old_set);

    pthread_t th;
    int rc = pthread_create(&th, nullptr, timer_thread, nullptr);
    pthread_sigmask(SIG_SETMASK, &old_set, nullptr);
    if (rc != 0) {
        log_msg("failed to create timer thread: %s", strerror(rc));
        return;
    }
    pthread_detach(th);
    log_msg("Role Switch timer armed for %llu ms", g_trigger_after_ms);
}

static int run_rust_ffi_selftest(void) {
    log_msg("========== RUST FFI SELFTEST BEGIN ==========");
    std::mutex tx_mutex;
    std::vector<uint8_t> tx_bytes;
    int tx_callbacks = 0;
    bool rust_active = false;

    {
        Iap2ProtocolEngine engine(Iap2EngineMode::Rust);
        auto transport = [&tx_mutex, &tx_bytes,
                          &tx_callbacks](const uint8_t* data,
                                         size_t len) -> bool {
            std::lock_guard<std::mutex> lk(tx_mutex);
            ++tx_callbacks;
            if (data != nullptr && len != 0) {
                tx_bytes.insert(tx_bytes.end(), data, data + len);
            }
            return true;
        };

        if (!engine.init(transport, 0)) {
            log_msg("[RUST SELFTEST] engine.init failed");
            printf("RUST FFI SELFTEST FAILED\n");
            fflush(stdout);
            return 1;
        }
        rust_active = engine.using_rust_engine();
        log_msg("[RUST SELFTEST] engine: %s",
                engine.status_summary().c_str());

        engine.start();
        for (int i = 0; i < 4; ++i) {
            usleep(20000);
            engine.tick();
        }
        log_msg("[RUST SELFTEST] after ticks: %s",
                engine.status_summary().c_str());

        const uint8_t kSynFrame[] = {
            0xFF, 0x5A, 0x00, 0x17, 0xC0, 0x97, 0x00, 0x00,
            0x39, 0x01, 0x7F, 0xFF, 0xFF, 0x0B, 0xB8, 0x05,
            0xDC, 0x01, 0x00, 0x0A, 0x00, 0x01, 0xD2
        };
        engine.feed(kSynFrame, sizeof(kSynFrame));
        for (int i = 0; i < 15; ++i) {
            usleep(20000);
            engine.tick();
        }
        log_msg("[RUST SELFTEST] after SYN feed: status=%s",
                engine.status_summary().c_str());
    }

    size_t total = 0;
    int callbacks = 0;
    std::vector<uint8_t> first_bytes;
    {
        std::lock_guard<std::mutex> lk(tx_mutex);
        total = tx_bytes.size();
        callbacks = tx_callbacks;
        if (!tx_bytes.empty()) first_bytes = tx_bytes;
    }

    bool detect_ok = false;
    if (total >= sizeof(IAP2_DETECT)) {
        detect_ok = memcmp(first_bytes.data(), IAP2_DETECT,
                           sizeof(IAP2_DETECT)) == 0;
    }
    bool iap2_bytes_ok =
        total != 0 && (detect_ok || first_bytes[0] == IAP2_LINK_SYNC0);

    log_msg("[RUST SELFTEST] rust_active=%s callbacks=%d bytes=%zu "
            "detect_prefix=%s",
            rust_active ? "yes" : "no", callbacks, total,
            detect_ok ? "yes" : "no");

    if (!rust_active) {
        log_msg("[RUST SELFTEST] FAIL: Rust engine not active "
                "(libcardeck_protocol.so unavailable?)");
        printf("RUST FFI SELFTEST FAILED\n");
        fflush(stdout);
        return 1;
    }
    if (callbacks < 1 || total == 0 || !iap2_bytes_ok) {
        log_msg("[RUST SELFTEST] FAIL: transport callback emitted no valid "
                "iAP2 bytes");
        printf("RUST FFI SELFTEST FAILED\n");
        fflush(stdout);
        return 1;
    }

    printf("RUST FFI SELFTEST PASSED\n");
    fflush(stdout);
    log_msg("========== RUST FFI SELFTEST END ==========");
    return 0;
}

static std::string g_airplay_selftest_target;

static int run_airplay_pair_selftest(const std::string& target) {
    std::string host = target;
    uint16_t port = 7000;
    size_t colon = target.rfind(':');
    if (colon != std::string::npos && colon + 1 < target.size()) {
        host = target.substr(0, colon);
        int p = atoi(target.c_str() + colon + 1);
        if (p > 0 && p <= 65535) port = static_cast<uint16_t>(p);
    }
    if (host.size() >= 2 && host.front() == '[' && host.back() == ']') {
        host = host.substr(1, host.size() - 2);
    }
    log_msg("running AirPlay controller pairing selftest against %s:%u",
            host.c_str(), static_cast<unsigned>(port));
    AirPlaySessionConfig acfg;
    acfg.state_dir = STATE_DIR;
    acfg.target_host = host;
    acfg.target_port = port;
    acfg.enable_screenrecord = false;
    acfg.enable_mdns = false;
    acfg.enable_discovery_probe = false;
    acfg.wait_for_ctrl_invite = false;
    acfg.selftest_mode = false;
    acfg.enable_touch_injection = false;
    acfg.logger = [](const std::string& line) {
        log_msg("[AIRPLAY] %s", line.c_str());
    };
    AirPlayCarPlaySession session(acfg);
    if (!session.start()) {
        log_msg("airplay pair selftest: session.start() failed");
        printf("AIRPLAY PAIR SELFTEST FAILED\n");
        fflush(stdout);
        return 1;
    }
    bool ready = false;
    for (int i = 0; i < 400; ++i) {
        usleep(100000);
        if (session.rtsp_ready() && session.screen_stream_connected()) {
            ready = true;
            break;
        }
    }
    if (ready) usleep(1500000);  // let a few frames + keepalives go out
    log_msg("airplay pair selftest: rtsp_ready=%d screen_connected=%d "
            "frames=%d keepalives=%d",
            session.rtsp_ready() ? 1 : 0,
            session.screen_stream_connected() ? 1 : 0, session.frames_sent(),
            session.keepalives_sent());
    session.stop();
    printf(ready ? "AIRPLAY PAIR SELFTEST PASSED\n"
                 : "AIRPLAY PAIR SELFTEST FAILED\n");
    fflush(stdout);
    return ready ? 0 : 1;
}

static bool g_dump_usb = false;
static bool g_test_carplay_reenum = false;

struct TestReenumArg { int unused; };
static void* test_reenum_thread(void* arg) {
    (void)arg;
    usleep(3000000);
    log_msg("test-carplay-reenum: scheduling perform_carplay_reenum");
    g_carplay_reenum.store(true);
    return nullptr;
}

static int run_usb_descriptor_dump() {
    log_msg("=== USB DESCRIPTOR SURVEY (switch role to host) ===");
    write_sysfs_value(ROLE_NODE_1, "host", true);
    write_sysfs_value(ROLE_NODE_2, "host", true);
    write_sysfs_value(ROLE_NODE_3, "host", true);
    usleep(3000000);
    auto survey = [](const char* tag) {
        for (int bus = 1; bus <= 4; ++bus) {
            for (int dev = 2; dev <= 32; ++dev) {
                char path[64];
                snprintf(path, sizeof(path), "/dev/bus/usb/%03d/%03d", bus,
                         dev);
                if (access(path, F_OK) != 0) continue;
                log_msg("[SURVEY %s] found %s", tag, path);
                dump_usb_device_descriptors(path);
            }
        }
    };
    survey("before");
    auto for_each_device = [](auto&& fn) {
        for (int bus = 1; bus <= 4; ++bus) {
            for (int dev = 2; dev <= 32; ++dev) {
                char path[64];
                snprintf(path, sizeof(path), "/dev/bus/usb/%03d/%03d", bus,
                         dev);
                if (access(path, F_OK) != 0) continue;
                fn(path);
            }
        }
    };
    auto probe = [&](const char* tag) {
        std::vector<uint8_t> d;
        for_each_device([&](const char* path) {
            log_msg("[SURVEY %s] device %s", tag, path);
            // 0x53 query (what the Toyota head unit sends first), 4 bytes IN.
            d.assign(4, 0);
            send_vendor_control(path, 0xC0, 0x53, 0, 0, 4, d,
                                "0x53 query IN4");
            // 0x53 with wLength 1 (some hosts ask 1 byte).
            d.assign(1, 0);
            send_vendor_control(path, 0xC0, 0x53, 0, 0, 1, d,
                                "0x53 query IN1");
            // 0x51 OUT wValue=1 (what the head unit sends after 0x53).
            d.clear();
            send_vendor_control(path, 0x40, 0x51, 1, 0, 0, d,
                                "0x51 OUT wValue=1");
        });
    };
    probe("probe1");
    usleep(2000000);
    survey("after51");
    probe("probe2");
    usleep(2000000);
    survey("after51b");
    // Now the DiPlay-style CarPlay configuration request (0x52 idx=4 len=1).
    for_each_device([](const char* path) {
        send_carplay_config_request(path);
    });
    usleep(3000000);
    survey("after52");
    probe("probe3");
    usleep(2000000);
    survey("after52b");
    log_msg("=== USB DESCRIPTOR SURVEY DONE ===");
    return 0;
}

static void usage(const char* argv0) {
    fprintf(stderr,
            "Usage: %s [--trigger-role-switch-after-ms <N>] "
            "[--engine <auto|rust|builtin>] [--usb-profile <iap2|iphone>] "
            "[--selftest] [--selftest-rust] [--selftest-m3]\n"
            "  --trigger-role-switch-after-ms <N>  trigger USB Role Switch "
            "after N ms\n"
            "  --engine <auto|rust|builtin>        iAP2 protocol engine: auto "
            "and builtin both use the built-in active-SYN link initiator "
            "(default: auto); rust loads the passive libcardeck_protocol.so\n"
            "  --usb-profile <iap2|iphone>         select USB FunctionFS "
            "descriptor profile (default: iap2)\n"
            "  --selftest                          run iAP2 + Rust FFI + "
            "AirPlay M3 loopback selftests\n"
            "  --selftest-rust                     run only the Rust FFI "
            "callback ABI selftest\n"
            "  --selftest-m3                       run only the AirPlay M3 "
            "loopback selftest\n"
            "  --selftest-airplay <host:port>      drive the controller-side "
            "AirPlay pairing session against a target receiver\n",
            argv0);
}

static int run_wireless_airplay_mode(const std::string& host, uint16_t port,
                                     const std::string& iface,
                                     const std::string& btmac) {
    install_signal_handlers();
    log_msg("wireless AirPlay mode: target=%s:%u iface=%s btmac=%s "
            "socket_bind=iface qos=priority6 power_save=off",
            host.c_str(), (unsigned)port, iface.c_str(), btmac.c_str());
    set_airplay_bind_iface(iface);
    int policy_tick = 0;
    int attempt = 0;
    while (!g_terminate.load()) {
        AirPlaySessionConfig acfg;
        acfg.state_dir = STATE_DIR;
        acfg.ncm_ifname = iface;
        acfg.bluetooth_mac = btmac;
        acfg.target_host = host;
        acfg.target_port = port;
        acfg.enable_mdns = host.empty();
        acfg.enable_discovery_probe = host.empty();
        acfg.enable_screenrecord = true;
        acfg.enable_touch_injection = true;
        acfg.enable_iap2_event_link = true;
        acfg.wait_for_ctrl_invite = false;
        acfg.session_endpoint_file =
            std::string(STATE_DIR) + "/session_endpoint.txt";
        acfg.logger = [](const std::string& line) {
            log_msg("[AIRPLAY-WIFI] %s", line.c_str());
        };
        acfg.touch_observer = [](const TouchContact& c, int pw, int ph) {
            log_msg("[TOUCH] slot=%d x=%.1f y=%.1f down=%d phone=%dx%d",
                    c.slot, c.x, c.y, c.down ? 1 : 0, pw, ph);
        };
        log_msg("wireless state: stage=STARTING attempt=%d target=%s:%u",
                attempt, host.c_str(), (unsigned)port);
        AirPlayCarPlaySession session(std::move(acfg));
        if (!session.start()) {
            ++attempt;
            int delay = 1 << (attempt > 3 ? 3 : (attempt - 1));
            log_msg("wireless state: stage=CONNECT_FAILED attempt=%d "
                    "backoff=%ds", attempt, delay);
            for (int i = 0; i < delay * 5 && !g_terminate.load(); ++i) {
                if (i % 10 == 0 && policy_tick++ % 1 == 0) {
                    (void)system("iw dev wlan0 set power_save off "
                                 ">/dev/null 2>&1");
                }
                usleep(200000);
            }
            continue;
        }
        attempt = 0;
        log_msg("wireless state: stage=STREAMING ctrl_port=%u timing_port=%u",
                (unsigned)session.local_ctrl_port(),
                (unsigned)session.local_timing_port());
        policy_tick = 0;
        while (!g_terminate.load() && session.running()) {
            // ColorOS re-enables Wi-Fi power save after association/doze;
            // keep it off for the whole AirPlay session.
            if (policy_tick++ % 10 == 0) {
                (void)system("iw dev wlan0 set power_save off "
                             ">/dev/null 2>&1");
            }
            usleep(200000);
        }
        session.stop();
        if (g_terminate.load()) break;
        ++attempt;
        int delay = 1 << (attempt > 3 ? 3 : (attempt - 1));
        log_msg("wireless state: stage=SESSION_END attempt=%d "
                "next=RETRY backoff=%ds", attempt, delay);
        for (int i = 0; i < delay * 5 && !g_terminate.load(); ++i) {
            if (i % 10 == 0) {
                (void)system("iw dev wlan0 set power_save off "
                             ">/dev/null 2>&1");
            }
            usleep(200000);
        }
    }
    set_airplay_bind_iface("");
    log_msg("wireless AirPlay daemon stopped");
    log_close();
    return 0;
}

int main(int argc, char** argv) {
    bool selftest = false;
    bool selftest_rust = false;
    bool selftest_m3 = false;
    bool selftest_iphone = false;
    std::string wireless_target;
    std::string wireless_iface = "wlan0";
    std::string wireless_btmac = "02:00:00:00:00:01";
    bool wireless_mdns = false;
    for (int i = 1; i < argc; ++i) {
        if (strcmp(argv[i], "--trigger-role-switch-after-ms") == 0) {
            if (i + 1 >= argc) {
                fprintf(stderr,
                        "missing value for --trigger-role-switch-after-ms\n");
                usage(argv[0]);
                return 2;
            }
            char* end = nullptr;
            errno = 0;
            unsigned long long val = strtoull(argv[i + 1], &end, 10);
            if (errno != 0 || end == argv[i + 1] || *end != '\0' || val == 0) {
                fprintf(stderr, "invalid ms value: %s\n", argv[i + 1]);
                return 2;
            }
            g_trigger_after_ms = val;
            ++i;
        } else if (strcmp(argv[i], "--engine") == 0) {
            if (i + 1 >= argc) {
                fprintf(stderr, "missing value for --engine\n");
                usage(argv[0]);
                return 2;
            }
            Iap2EngineMode mode = Iap2EngineMode::Auto;
            if (!parse_iap2_engine_mode(argv[i + 1], mode)) {
                fprintf(stderr,
                        "invalid --engine value: %s (expected auto|rust|builtin)\n",
                        argv[i + 1]);
                usage(argv[0]);
                return 2;
            }
            g_engine_mode = mode;
            ++i;
        } else if (strncmp(argv[i], "--engine=", 9) == 0) {
            Iap2EngineMode mode = Iap2EngineMode::Auto;
            if (!parse_iap2_engine_mode(argv[i] + 9, mode)) {
                fprintf(stderr,
                        "invalid --engine value: %s (expected auto|rust|builtin)\n",
                        argv[i] + 9);
                usage(argv[0]);
                return 2;
            }
            g_engine_mode = mode;
        } else if (strcmp(argv[i], "--usb-profile") == 0) {
            if (i + 1 >= argc) {
                fprintf(stderr, "missing value for --usb-profile\n");
                usage(argv[0]);
                return 2;
            }
            UsbProfile profile = UsbProfile::Iap2;
            if (!parse_usb_profile(argv[i + 1], profile)) {
                fprintf(stderr,
                        "invalid --usb-profile value: %s (expected iap2|iphone)\n",
                        argv[i + 1]);
                usage(argv[0]);
                return 2;
            }
            g_usb_profile = profile;
            ++i;
        } else if (strncmp(argv[i], "--usb-profile=", 14) == 0) {
            UsbProfile profile = UsbProfile::Iap2;
            if (!parse_usb_profile(argv[i] + 14, profile)) {
                fprintf(stderr,
                        "invalid --usb-profile value: %s (expected iap2|iphone)\n",
                        argv[i] + 14);
                usage(argv[0]);
                return 2;
            }
            g_usb_profile = profile;
        } else if (strcmp(argv[i], "--selftest") == 0) {
            selftest = true;
        } else if (strcmp(argv[i], "--selftest-rust") == 0) {
            selftest_rust = true;
        } else if (strcmp(argv[i], "--selftest-m3") == 0) {
            selftest_m3 = true;
        } else if (strcmp(argv[i], "--selftest-iphone") == 0) {
            selftest_iphone = true;
        } else if (strcmp(argv[i], "--dump-usb") == 0) {
            g_dump_usb = true;
        } else if (strcmp(argv[i], "--test-carplay-reenum") == 0) {
            g_test_carplay_reenum = true;
        } else if (strcmp(argv[i], "--selftest-airplay") == 0) {
            if (i + 1 >= argc) {
                fprintf(stderr, "missing value for --selftest-airplay\n");
                usage(argv[0]);
                return 2;
            }
            g_airplay_selftest_target = argv[i + 1];
            ++i;
        } else if (strncmp(argv[i], "--selftest-airplay=", 19) == 0) {
            g_airplay_selftest_target = argv[i] + 19;
        } else if (strcmp(argv[i], "--wireless-airplay") == 0) {
            if (i + 1 >= argc) {
                fprintf(stderr, "missing value for --wireless-airplay\n");
                return 2;
            }
            wireless_target = argv[i + 1];
            ++i;
        } else if (strncmp(argv[i], "--wireless-airplay=", 19) == 0) {
            wireless_target = argv[i] + 19;
        } else if (strcmp(argv[i], "--wireless-mdns") == 0) {
            wireless_mdns = true;
        } else if (strcmp(argv[i], "--wireless-iface") == 0) {
            if (i + 1 >= argc) return 2;
            wireless_iface = argv[i + 1];
            ++i;
        } else if (strcmp(argv[i], "--wireless-bt-mac") == 0) {
            if (i + 1 >= argc) return 2;
            wireless_btmac = argv[i + 1];
            ++i;
        } else if (strcmp(argv[i], "--help") == 0 ||
                   strcmp(argv[i], "-h") == 0) {
            usage(argv[0]);
            return 0;
        } else {
            fprintf(stderr, "unknown argument: %s\n", argv[i]);
            usage(argv[0]);
            return 2;
        }
    }

    log_init();
    log_msg("carplay_usb_daemon starting (pid=%d, trigger_after_ms=%llu, "
            "engine=%s, usb_profile=%s, selftest=%s, selftest_m3=%s)",
            (int)getpid(), g_trigger_after_ms,
            iap2_engine_mode_name(g_engine_mode),
            usb_profile_name(g_usb_profile),
            selftest ? "yes" : "no", selftest_m3 ? "yes" : "no");

    set_usb_host_logger([](const std::string& line) {
        log_msg("[USBH] %s", line.c_str());
    });
    set_iap2_logger([](const std::string& line) {
        log_msg("[IAP2] %s", line.c_str());
    });

    if (wireless_mdns || !wireless_target.empty()) {
        if (wireless_mdns) {
            return run_wireless_airplay_mode("", 0, wireless_iface, wireless_btmac);
        }
        size_t colon = wireless_target.rfind(':');
        if (colon == std::string::npos || colon == 0 ||
            colon + 1 >= wireless_target.size()) {
            log_msg("invalid --wireless-airplay target: %s", wireless_target.c_str());
            log_close();
            return 2;
        }
        std::string whost = wireless_target.substr(0, colon);
        int wport = atoi(wireless_target.substr(colon + 1).c_str());
        if (wport <= 0 || wport > 65535) {
            log_msg("invalid wireless port: %s", wireless_target.c_str());
            log_close();
            return 2;
        }
        int rc = run_wireless_airplay_mode(whost, (uint16_t)wport,
                                           wireless_iface, wireless_btmac);
        return rc;
    }

    if (g_dump_usb) {
        int rc = run_usb_descriptor_dump();
        log_close();
        return rc;
    }

    if (selftest_iphone) {
        int rc = iphone_stack::run_iphone_stack_selftest();
        log_msg("iphone stack selftest finished rc=%d", rc);
        log_close();
        return rc;
    }

    if (!g_airplay_selftest_target.empty()) {
        int rc = run_airplay_pair_selftest(g_airplay_selftest_target);
        log_msg("airplay pair selftest finished rc=%d", rc);
        log_close();
        return rc;
    }

    if (selftest || selftest_rust || selftest_m3) {
        int rc = 0;
        if (selftest) {
            log_msg("running iAP2 in-memory socketpair selftest (engine=%s)",
                    iap2_engine_mode_name(g_engine_mode));
            rc = run_iap2_selftest(g_engine_mode);
            log_msg("iAP2 selftest finished rc=%d", rc);
            if (rc == 0) {
                log_msg("running iAP2 passive-car selftest (active SYN)");
                int passive_rc = run_iap2_passive_car_selftest();
                log_msg("iAP2 passive-car selftest finished rc=%d", passive_rc);
                if (passive_rc != 0) rc = passive_rc;
            }
        }
        if (rc == 0 && (selftest || selftest_rust)) {
            log_msg("running Rust C-FFI callback ABI selftest");
            int rust_rc = run_rust_ffi_selftest();
            log_msg("Rust FFI selftest finished rc=%d", rust_rc);
            if (rust_rc != 0) rc = rust_rc;
        }
        if (rc == 0 && (selftest || selftest_m3)) {
            log_msg("running AirPlay/Video M3 loopback selftest");
            int m3 = run_airplay_m3_selftest();
            log_msg("AirPlay M3 selftest finished rc=%d", m3);
            if (m3 != 0) rc = m3;
        }
        log_close();
        return rc;
    }

    // Remove stale markers from previous runs.
    unlink(READY_MARKER);
    unlink(ROLE_MARKER);

    if (g_usb_profile == UsbProfile::Carplay) {
        g_carplay_mode.store(true);
        ensure_iphone_stack();
    }

    install_signal_handlers();
    g_main_tid = pthread_self();

    // Open ep0 and write FunctionFS v2 descriptors + strings.
    g_ep0_fd = open(EP0_PATH, O_RDWR | O_CLOEXEC);
    if (g_ep0_fd < 0) {
        log_msg("FATAL: open %s failed: %s (errno=%d)", EP0_PATH,
                strerror(errno), errno);
        log_close();
        return 1;
    }
    log_msg("Opened %s (fd=%d)", EP0_PATH, g_ep0_fd);

    const uint32_t flags_with_all_recip =
        (uint32_t)(FUNCTIONFS_HAS_FS_DESC | FUNCTIONFS_HAS_HS_DESC |
                   FUNCTIONFS_HAS_SS_DESC | FUNCTIONFS_ALL_CTRL_RECIP);
    const uint32_t flags_standard =
        (uint32_t)(FUNCTIONFS_HAS_FS_DESC | FUNCTIONFS_HAS_HS_DESC |
                   FUNCTIONFS_HAS_SS_DESC);

    bool desc_ok = write_ffs_descriptors(g_ep0_fd, flags_with_all_recip);
    if (!desc_ok) {
        log_msg("FUNCTIONFS_ALL_CTRL_RECIP rejected by kernel; reopening ep0 "
                "and falling back to standard FS/HS/SS flags (0x%x)",
                flags_standard);
        // ffs_ep0_write() sets ffs->state = FFS_CLOSING on EINVAL, so the old
        // ep0 fd cannot be reused for another descriptor write.
        close(g_ep0_fd);
        g_ep0_fd = -1;
        g_ep0_fd = open(EP0_PATH, O_RDWR | O_CLOEXEC);
        if (g_ep0_fd < 0) {
            log_msg("FATAL: reopen %s after failed descriptor write failed: %s "
                    "(errno=%d)",
                    EP0_PATH, strerror(errno), errno);
            log_close();
            return 1;
        }
        log_msg("Reopened %s (fd=%d) for standard flags fallback",
                EP0_PATH, g_ep0_fd);
        desc_ok = write_ffs_descriptors(g_ep0_fd, flags_standard);
    }
    if (!desc_ok) {
        log_msg("FATAL: FunctionFS descriptor write failed in both modes");
        close(g_ep0_fd);
        g_ep0_fd = -1;
        log_close();
        return 1;
    }

    if (!write_ffs_strings(g_ep0_fd)) {
        log_msg("FATAL: FunctionFS strings write failed");
        close(g_ep0_fd);
        g_ep0_fd = -1;
        log_close();
        return 1;
    }

    // Open every endpoint of the active profile (2 / 5 / 12 depending on
    // profile); the writer/reader pick the right ones per profile.
    if (!open_profile_endpoints(true)) {
        close_endpoint_fds();
        log_close();
        return 1;
    }

    touch_marker(READY_MARKER);
    log_msg("FunctionFS ready (descriptors+strings written, endpoints open), "
            "waiting for UDC bind / USB events");

    start_timer_thread();

    // Real iPhones advertise the six-configuration Apple layout before the
    // host's Apple USB service can list them.  Without this, Windows sees the
    // initial two-interface config as RESTORE_MODE and WinPlay never receives
    // a usbmux device record.  Re-enumerate shortly after the initial bind;
    // the same layout is also used by the CarPlay 0x51 path.
    if (g_usb_profile == UsbProfile::Iphone) {
        g_auto_multi_config.store(true);
        pthread_t auto_th;
        if (pthread_create(&auto_th, nullptr,
                           [](void*) -> void* {
                               usleep(1500000);
                               if (!g_stop.load()) {
                                   log_msg("auto multi-config: scheduling "
                                           "six-configuration Apple re-enum");
                                   g_carplay_reenum.store(true);
                               }
                               return nullptr;
                           }, nullptr) == 0) {
            pthread_detach(auto_th);
        }
    }

    if (g_test_carplay_reenum) {
        pthread_t th;
        if (pthread_create(&th, nullptr, test_reenum_thread, nullptr) == 0) {
            pthread_detach(th);
        }
    }

    // EP0 event loop.
    while (!g_stop.load() && !g_role_requested.load()) {
        if (g_carplay_reenum.exchange(false) &&
            (g_usb_profile == UsbProfile::Iphone ||
             g_usb_profile == UsbProfile::Carplay)) {
            perform_carplay_reenum();
        }
        // Probe watchdog: a post-switch 0x53 was answered but the car did
        // not follow up with 0x51 within 6 s -> re-enumerate ourselves so
        // the car asks 0x53 again and the next probe value is tried.
        {
            long long t53 = g_post_switch_53_ms.load();
            if (g_carplay_post_switch.load() && t53 != 0 &&
                mono_ms_now() - t53 > 6000) {
                g_post_switch_53_ms.store(0);
                log_msg("0x53 probe: no 0x51 within 6s -> auto re-enumerate "
                        "for next probe value");
                g_carplay_reenum.store(true);
            }
        }
        // iPhone profile watchdog: 0x53 was answered but the head unit has
        // not sent 0x51 (Role Switch) 75 s later -> bounce the UDC once
        // (simulated re-plug) so a late-booting head-unit CarPlay stack
        // sees a fresh attach event and gets the chance to send 0x51.
        // At most 2 bounces; after that keep waiting (a 60 s cadence was
        // observed to cut off the head unit's own 60-75 s response window).
        if (g_usb_profile == UsbProfile::Iphone && !g_role_requested.load()) {
            long long t53 = g_iphone_last_53_ms.load();
            if (t53 != 0 && mono_ms_now() - t53 > 75000) {
                int nb_prev = g_iphone_bounces.load();
                if (nb_prev >= 2) {
                    g_iphone_last_53_ms.store(0);
                    log_msg("iPhone profile: no 0x51 after %d bounce(s) -> "
                            "stop bouncing, keep waiting", nb_prev);
                } else {
                    g_iphone_last_53_ms.store(mono_ms_now());
                    int nb = g_iphone_bounces.fetch_add(1) + 1;
                    log_msg("iPhone profile: no 0x51 within 75s after 0x53 -> "
                            "bounce UDC (simulated re-plug #%d)", nb);
                    if (write_sysfs_value(UDC_PATH, "none", true) == 0) {
                        usleep(300000);
                        if (write_sysfs_value(UDC_PATH, "a600000.dwc3", true) ==
                            0) {
                            log_msg("iPhone profile: UDC re-bound after bounce");
                        } else {
                            log_msg("iPhone profile: UDC re-bind failed");
                        }
                    } else {
                        log_msg("iPhone profile: UDC unbind failed for bounce");
                    }
                }
            }
        }
        usb_functionfs_event events[8];
        if (g_ep0_fd < 0) {
            usleep(50000);
            continue;
        }
        // Poll with a short timeout so re-enumeration requests raised from
        // other threads (extra FFS event threads, test hooks) are handled
        // even while no EP0 events are pending on this FunctionFS instance.
        struct pollfd ep0pfd;
        ep0pfd.fd = g_ep0_fd;
        ep0pfd.events = POLLIN;
        ep0pfd.revents = 0;
        int prc = poll(&ep0pfd, 1, 150);
        if (prc <= 0) {
            continue;
        }
        errno = 0;
        ssize_t n = read(g_ep0_fd, events, sizeof(events));
        int e = errno;
        if (n < 0) {
            if (e == EINTR) {
                continue;
            }
            if (g_stop.load() || g_role_requested.load()) break;
            log_msg("ep0 read error: %s (errno=%d)", strerror(e), e);
            usleep(50000);
            continue;
        }
        if (n == 0) {
            usleep(10000);
            continue;
        }
        size_t count = (size_t)n / sizeof(usb_functionfs_event);
        for (size_t i = 0; i < count; ++i) {
            const usb_functionfs_event& ev = events[i];
            switch (ev.type) {
                case FUNCTIONFS_BIND:
                    log_msg("EP0 EVENT: FUNCTIONFS_BIND");
                    break;
                case FUNCTIONFS_UNBIND:
                    log_msg("EP0 EVENT: FUNCTIONFS_UNBIND");
                    break;
                case FUNCTIONFS_ENABLE: {
                    log_msg("EP0 EVENT: FUNCTIONFS_ENABLE (cable connected / "
                            "gadget enabled)");
                    ensure_worker_threads();
                    if (g_usb_profile == UsbProfile::Iap2) {
                        // Actively send the 6-byte iAP2 detect frame on EP1.
                        std::vector<uint8_t> detect(
                            IAP2_DETECT, IAP2_DETECT + sizeof(IAP2_DETECT));
                        log_msg("ENABLE: sending iAP2 detect frame to EP1");
                        enqueue_tx(detect);
                    } else if (g_usb_profile == UsbProfile::Carplay) {
                        log_msg("ENABLE: CarPlay USB config active "
                                "(USBMUX ep1=IN/0x85 ep2=OUT/0x04, NCM ep3-ep5)");
                        g_carplay_mode.store(true);
                    } else {
                        log_msg("ENABLE: iPhone profile active, waiting for EP0 0x53/0x51");
                    }
                    break;
                }
                case FUNCTIONFS_DISABLE:
                    log_msg("EP0 EVENT: FUNCTIONFS_DISABLE (gadget disabled)");
                    break;
                case FUNCTIONFS_SUSPEND:
                    log_msg("EP0 EVENT: FUNCTIONFS_SUSPEND");
                    break;
                case FUNCTIONFS_RESUME:
                    log_msg("EP0 EVENT: FUNCTIONFS_RESUME");
                    break;
                case FUNCTIONFS_SETUP:
                    handle_setup(ev.u.setup);
                    break;
                default:
                    log_msg("EP0 EVENT: unknown type %d", (int)ev.type);
                    break;
            }
            if (g_role_requested.load() || g_stop.load()) break;
        }
    }

    if (g_role_requested.load() && !g_stop.load()) {
        perform_role_switch();
        log_msg("carplay_usb_daemon exiting after Role Switch");
        log_close();
        return 0;
    }

    log_msg("carplay_usb_daemon shutting down (stop requested)");
    g_stop.store(true);
    g_tx_cv.notify_all();
    g_timer_cv.notify_all();
    close_endpoint_fds();
    log_close();
    return 0;
}
