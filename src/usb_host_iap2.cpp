// usb_host_iap2.cpp
// Milestone 2: USB Host iAP2 endpoint discovery + usbdevfs driver.
//
// Scanning rules (per SPEC_M2_HOST_IAP2.md):
//   1. Preferred: vendor-specific interface class 0xFF / subclass 0xF0.
//   2. Fallback:  class 0xFF non-CDC interface with a Bulk IN + Bulk OUT pair.
//   3. CDC-NCM (0x02/0x0D and 0x0A) and cdc_ncm/cdc_ether bound interfaces are
//      never selected, disconnected or claimed.
//
// The descriptor parser reads the active configuration through
// USBDEVFS_CONTROL (GET_DESCRIPTOR) and then unbinds/claims only the selected
// interface using USBDEVFS_IOCTL(USBDEVFS_DISCONNECT) + USBDEVFS_CLAIMINTERFACE.

#include "usb_host_iap2.hpp"

#include <dirent.h>
#include <endian.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/usb/ch9.h>
#include <linux/usbdevice_fs.h>
#include <stdarg.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#include <algorithm>
#include <cctype>
#include <mutex>
#include <utility>

namespace {

std::mutex g_log_mutex;
UsbHostLogFn g_logger;

void host_log(const char* fmt, ...) {
    char body[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(body, sizeof(body), fmt, ap);
    va_end(ap);

    UsbHostLogFn logger;
    {
        std::lock_guard<std::mutex> lk(g_log_mutex);
        logger = g_logger;
    }
    if (logger) {
        logger(std::string(body));
    } else {
        fprintf(stderr, "[usb_host_iap2] %s\n", body);
    }
}

bool read_text_file(const std::string& path, std::string& out,
                    bool trim_whitespace = true) {
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    char buf[4096];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    int saved = errno;
    ::close(fd);
    if (n < 0) {
        errno = saved;
        return false;
    }
    buf[n] = '\0';
    out.assign(buf, static_cast<size_t>(n));
    if (trim_whitespace) {
        while (!out.empty()) {
            char c = out.back();
            if (c == '\n' || c == '\r' || c == ' ' || c == '\t' || c == '\0') {
                out.pop_back();
            } else {
                break;
            }
        }
        size_t first = 0;
        while (first < out.size()) {
            char c = out[first];
            if (c == ' ' || c == '\t') {
                ++first;
            } else {
                break;
            }
        }
        if (first > 0) out.erase(0, first);
    }
    return true;
}

bool parse_uint(const std::string& text, unsigned base, unsigned& out) {
    if (text.empty()) return false;
    char* end = nullptr;
    errno = 0;
    unsigned long v = strtoul(text.c_str(), &end, static_cast<int>(base));
    if (errno != 0 || end == text.c_str() || *end != '\0') return false;
    if (v > 0xFFFFFFFFUL) return false;
    out = static_cast<unsigned>(v);
    return true;
}

bool read_u32(const std::string& path, unsigned& out, unsigned base = 10) {
    std::string text;
    if (!read_text_file(path, text)) return false;
    return parse_uint(text, base, out);
}

std::string basename_of(const std::string& path) {
    size_t pos = path.find_last_of('/');
    if (pos == std::string::npos) return path;
    return path.substr(pos + 1);
}

bool contains_ci(const std::string& haystack, const char* needle) {
    if (needle == nullptr || *needle == '\0') return false;
    std::string h = haystack;
    std::string n = needle;
    std::transform(h.begin(), h.end(), h.begin(),
                   [](unsigned char c) { return static_cast<char>(tolower(c)); });
    std::transform(n.begin(), n.end(), n.begin(),
                   [](unsigned char c) { return static_cast<char>(tolower(c)); });
    return h.find(n) != std::string::npos;
}

bool is_cdc_ncm_interface(unsigned cls, unsigned sub, unsigned proto) {
    (void)proto;
    // CDC-NCM: Communication Class 0x02 / NCM subclass 0x0D, plus CDC Data
    // class 0x0A which pairs with it.  Never touch either interface.
    if (cls == USB_CLASS_COMM && sub == 0x0D) return true;
    if (cls == USB_CLASS_CDC_DATA) return true;
    return false;
}

bool is_forbidden_net_driver(const std::string& driver) {
    if (driver.empty()) return false;
    if (contains_ci(driver, "cdc_ncm")) return true;
    if (contains_ci(driver, "cdc_ether")) return true;
    if (contains_ci(driver, "cdc_ecm")) return true;
    return false;
}

std::string read_driver_name(const std::string& intf_sysfs_path) {
    std::string driver;
    char linkbuf[512];
    ssize_t n = readlink((intf_sysfs_path + "/driver").c_str(), linkbuf,
                         sizeof(linkbuf) - 1);
    if (n > 0) {
        linkbuf[n] = '\0';
        driver = basename_of(std::string(linkbuf));
    }
    if (driver.empty()) {
        std::string mod;
        if (read_text_file(intf_sysfs_path + "/driver/module", mod, true)) {
            // The file may contain the module name or a path.
            driver = basename_of(mod);
        }
    }
    return driver;
}

struct SysfsEndpoints {
    bool known = false;
    bool has_bulk_in = false;
    bool has_bulk_out = false;
    uint8_t in_addr = 0;
    uint8_t out_addr = 0;
};

SysfsEndpoints read_sysfs_endpoints(const std::string& intf_path) {
    SysfsEndpoints ep;
    DIR* d = opendir(intf_path.c_str());
    if (d == nullptr) return ep;
    struct dirent* ent;
    while ((ent = readdir(d)) != nullptr) {
        const char* name = ent->d_name;
        if (strncmp(name, "ep_", 3) != 0) continue;
        std::string ep_path = intf_path + "/" + name;
        unsigned addr = 0;
        unsigned attrs = 0;
        if (!read_u32(ep_path + "/bEndpointAddress", addr, 16)) continue;
        if (!read_u32(ep_path + "/bmAttributes", attrs, 16)) continue;
        ep.known = true;
        if ((attrs & USB_ENDPOINT_XFERTYPE_MASK) != USB_ENDPOINT_XFER_BULK) {
            continue;
        }
        uint8_t a = static_cast<uint8_t>(addr);
        if ((a & USB_DIR_IN) != 0) {
            if (!ep.has_bulk_in) {
                ep.has_bulk_in = true;
                ep.in_addr = a;
            }
        } else {
            if (!ep.has_bulk_out) {
                ep.has_bulk_out = true;
                ep.out_addr = a;
            }
        }
    }
    closedir(d);
    return ep;
}

struct Candidate {
    UsbHostIap2Target target;
    int priority = 0;
    SysfsEndpoints endpoints;
};

std::vector<UsbHostIap2Target> scan_targets_impl() {
    std::vector<Candidate> candidates;
    const char* base = "/sys/bus/usb/devices";
    DIR* d = opendir(base);
    if (d == nullptr) {
        host_log("opendir(%s) failed: %s", base, strerror(errno));
        return {};
    }

    struct dirent* ent;
    while ((ent = readdir(d)) != nullptr) {
        const char* entry = ent->d_name;
        if (entry[0] == '.') continue;
        std::string name(entry);
        // Interface entries are named <device>:<config>.<interface>.
        size_t colon = name.find(':');
        if (colon == std::string::npos) continue;

        std::string intf_path = std::string(base) + "/" + name;
        std::string parent_name = name.substr(0, colon);
        std::string parent_path = std::string(base) + "/" + parent_name;

        unsigned iclass = 0;
        unsigned isub = 0;
        unsigned iproto = 0;
        if (!read_u32(intf_path + "/bInterfaceClass", iclass, 16)) continue;
        if (!read_u32(intf_path + "/bInterfaceSubClass", isub, 16)) isub = 0;
        if (!read_u32(intf_path + "/bInterfaceProtocol", iproto, 16)) {
            iproto = 0;
        }

        // Hard CDC-NCM exclusion before any candidate ranking.
        if (is_cdc_ncm_interface(iclass, isub, iproto)) continue;

        std::string driver = read_driver_name(intf_path);
        if (is_forbidden_net_driver(driver)) continue;

        // Exclude root hubs / hub devices.
        unsigned dev_class = 0;
        bool has_dev_class =
            read_u32(parent_path + "/bDeviceClass", dev_class, 16);
        if (has_dev_class && dev_class == USB_CLASS_HUB) continue;
        unsigned parent_vid = 0;
        unsigned parent_pid = 0;
        if (!read_u32(parent_path + "/idVendor", parent_vid, 16)) continue;
        read_u32(parent_path + "/idProduct", parent_pid, 16);

        bool preferred = (iclass == 0xFF && isub == 0xF0);
        if (!preferred && iclass != 0xFF) continue;

        SysfsEndpoints sep = read_sysfs_endpoints(intf_path);
        if (!preferred && sep.known &&
            !(sep.has_bulk_in && sep.has_bulk_out)) {
            // Fallback candidate must expose a Bulk IN + Bulk OUT pair.
            continue;
        }

        // Apple iAP2 topology (verified against Apple ATS USB captures):
        //   0xFF/0xF0/0x00 ("iAP Interface") = iAP2 link control interface
        //     carrying DETECT (FF 55 02 00 EE 10) and link SYN (FF 5A...).
        //   0xFF/0xF0/0x01 (usually named after an app/EA bundle string)
        //     = EA application protocol interface, NAKs Bulk OUT until
        //     identification/auth/EA session setup completes.
        int prio = 10;
        if (iclass == 0xFF && isub == 0xF0 && iproto == 0x00) {
            prio = 50;
        } else if (iclass == 0xFF && isub == 0xF0) {
            prio = 20;
        }

        Candidate cand;
        cand.priority = prio;
        cand.endpoints = sep;
        UsbHostIap2Target& t = cand.target;
        t.sysfs_path = intf_path;
        t.parent_sysfs = parent_path;
        t.interface_class = static_cast<uint8_t>(iclass);
        t.interface_subclass = static_cast<uint8_t>(isub);
        t.interface_protocol = static_cast<uint8_t>(iproto);
        t.preferred_match = preferred;
        t.driver_name = driver;
        t.priority = prio;
        read_text_file(intf_path + "/interface", t.interface_string);
        t.vendor_id = static_cast<uint16_t>(parent_vid);
        t.product_id = static_cast<uint16_t>(parent_pid);

        unsigned val = 0;
        if (read_u32(parent_path + "/busnum", val, 10)) {
            t.busnum = val;
        } else if (read_u32(parent_path + "/busnum", val, 16)) {
            t.busnum = val;
        }
        if (read_u32(parent_path + "/devnum", val, 10)) {
            t.devnum = val;
        } else if (read_u32(parent_path + "/devnum", val, 16)) {
            t.devnum = val;
        }
        if (t.busnum == 0 || t.devnum == 0) continue;

        val = 0;
        if (!read_u32(intf_path + "/bInterfaceNumber", val, 16)) continue;
        t.interface_number = val;
        val = 0;
        if (read_u32(intf_path + "/bAlternateSetting", val, 16)) {
            t.alt_setting = val;
        } else {
            t.alt_setting = 0;
        }

        char devpath[96];
        snprintf(devpath, sizeof(devpath), "/dev/bus/usb/%03u/%03u",
                 t.busnum, t.devnum);
        t.device_path = devpath;

        read_text_file(parent_path + "/product", t.product);
        read_text_file(parent_path + "/manufacturer", t.manufacturer);
        read_text_file(parent_path + "/serial", t.serial);

        if (sep.has_bulk_in) {
            t.ep_in_addr = sep.in_addr;
            t.ep_in_max_packet = 0;
        }
        if (sep.has_bulk_out) {
            t.ep_out_addr = sep.out_addr;
            t.ep_out_max_packet = 0;
        }

        candidates.push_back(std::move(cand));
    }
    closedir(d);

    std::stable_sort(candidates.begin(), candidates.end(),
                     [](const Candidate& a, const Candidate& b) {
                         if (a.priority != b.priority) {
                             return a.priority > b.priority;
                         }
                         if (a.target.parent_sysfs != b.target.parent_sysfs) {
                             return a.target.parent_sysfs <
                                    b.target.parent_sysfs;
                         }
                         return a.target.interface_number <
                                b.target.interface_number;
                     });

    std::vector<UsbHostIap2Target> result;
    result.reserve(candidates.size());
    for (const Candidate& c : candidates) {
        result.push_back(c.target);
    }
    return result;
}

uint16_t get_le16(const uint8_t* p) {
    return static_cast<uint16_t>(p[0]) |
           static_cast<uint16_t>(static_cast<uint16_t>(p[1]) << 8);
}

struct EndpointInfo {
    bool present = false;
    uint8_t addr = 0;
    uint8_t attributes = 0;
    uint16_t max_packet = 0;
    uint8_t interval = 0;
};

struct InterfaceAlt {
    uint8_t number = 0;
    uint8_t alt = 0;
    uint8_t cls = 0;
    uint8_t sub = 0;
    uint8_t proto = 0;
    uint8_t i_interface = 0;
    EndpointInfo ep_in;
    EndpointInfo ep_out;
};

int usb_control_get_descriptor(int fd, uint8_t desc_type, uint8_t desc_index,
                               uint8_t* out, uint16_t length) {
    struct usbdevfs_ctrltransfer ctrl;
    memset(&ctrl, 0, sizeof(ctrl));
    ctrl.bRequestType = static_cast<__u8>(
        USB_DIR_IN | USB_TYPE_STANDARD | USB_RECIP_DEVICE);
    ctrl.bRequest = static_cast<__u8>(USB_REQ_GET_DESCRIPTOR);
    ctrl.wValue = static_cast<__u16>(
        (static_cast<uint16_t>(desc_type) << 8) |
        static_cast<uint16_t>(desc_index));
    ctrl.wIndex = 0;
    ctrl.wLength = static_cast<__u16>(length);
    ctrl.timeout = 2000;
    ctrl.data = out;
    errno = 0;
    int rc = ioctl(fd, USBDEVFS_CONTROL, &ctrl);
    if (rc < 0) return -1;
    return rc;
}

bool fetch_config_descriptor(int fd, uint8_t config_index,
                             std::vector<uint8_t>& out,
                             std::string& err) {
    uint8_t head[USB_DT_CONFIG_SIZE];
    memset(head, 0, sizeof(head));
    int rc = usb_control_get_descriptor(fd, USB_DT_CONFIG, config_index,
                                        head, sizeof(head));
    if (rc < 0) {
        char buf[128];
        snprintf(buf, sizeof(buf),
                 "GET_DESCRIPTOR(config %u, header) failed: %s (errno=%d)",
                 config_index, strerror(errno), errno);
        err = buf;
        return false;
    }
    if (rc < USB_DT_CONFIG_SIZE || head[0] < USB_DT_CONFIG_SIZE ||
        head[1] != USB_DT_CONFIG) {
        char buf[128];
        snprintf(buf, sizeof(buf),
                 "invalid config header (rc=%d bLength=%u type=0x%02X)", rc,
                 head[0], head[1]);
        err = buf;
        return false;
    }
    uint16_t total = get_le16(head + 2);
    if (total < USB_DT_CONFIG_SIZE || total > 16384) {
        char buf[128];
        snprintf(buf, sizeof(buf), "invalid config wTotalLength=%u", total);
        err = buf;
        return false;
    }
    out.assign(total, 0);
    rc = usb_control_get_descriptor(fd, USB_DT_CONFIG, config_index,
                                    out.data(), total);
    if (rc < 0) {
        char buf[128];
        snprintf(buf, sizeof(buf),
                 "GET_DESCRIPTOR(config %u, full %u) failed: %s (errno=%d)",
                 config_index, total, strerror(errno), errno);
        err = buf;
        return false;
    }
    if (rc < static_cast<int>(total)) {
        char buf[128];
        snprintf(buf, sizeof(buf),
                 "short config descriptor: got %d of %u bytes", rc, total);
        err = buf;
        return false;
    }
    return true;
}

bool parse_interface_alts(const std::vector<uint8_t>& blob,
                          std::vector<InterfaceAlt>& alts,
                          std::string& err) {
    size_t off = 0;
    int current = -1;
    while (off + 2 <= blob.size()) {
        uint8_t len = blob[off];
        uint8_t type = blob[off + 1];
        if (len < 2) {
            err = "descriptor with bLength < 2";
            return false;
        }
        if (off + len > blob.size()) {
            err = "descriptor extends past configuration";
            return false;
        }
        if (type == USB_DT_INTERFACE) {
            if (len < USB_DT_INTERFACE_SIZE) {
                err = "short interface descriptor";
                return false;
            }
            InterfaceAlt ia;
            ia.number = blob[off + 2];
            ia.alt = blob[off + 3];
            ia.cls = blob[off + 5];
            ia.sub = blob[off + 6];
            ia.proto = blob[off + 7];
            ia.i_interface = len >= 9 ? blob[off + 8] : 0;
            alts.push_back(ia);
            current = static_cast<int>(alts.size() - 1);
        } else if (type == USB_DT_ENDPOINT) {
            if (len < USB_DT_ENDPOINT_SIZE) {
                err = "short endpoint descriptor";
                return false;
            }
            if (current >= 0) {
                uint8_t attrs = blob[off + 3];
                uint8_t xfer = static_cast<uint8_t>(
                    attrs & USB_ENDPOINT_XFERTYPE_MASK);
                if (xfer == USB_ENDPOINT_XFER_BULK) {
                    EndpointInfo ei;
                    ei.present = true;
                    ei.addr = blob[off + 2];
                    ei.attributes = attrs;
                    ei.max_packet =
                        static_cast<uint16_t>(get_le16(blob.data() + off + 4) &
                                              USB_ENDPOINT_MAXP_MASK);
                    ei.interval = blob[off + 6];
                    if ((ei.addr & USB_DIR_IN) != 0) {
                        if (!alts[static_cast<size_t>(current)].ep_in.present) {
                            alts[static_cast<size_t>(current)].ep_in = ei;
                        }
                    } else {
                        if (!alts[static_cast<size_t>(current)].ep_out.present) {
                            alts[static_cast<size_t>(current)].ep_out = ei;
                        }
                    }
                }
            }
        }
        off += len;
    }
    if (alts.empty()) {
        err = "no interface descriptors found";
        return false;
    }
    return true;
}

bool populate_from_config(int fd, UsbHostIap2Target& target,
                          std::string& err) {
    std::vector<InterfaceAlt> all_alts;
    std::string last_err;
    bool found_any_config = false;

    for (uint8_t cfg_idx = 0; cfg_idx < 4; ++cfg_idx) {
        std::vector<uint8_t> blob;
        std::string cfg_err;
        if (!fetch_config_descriptor(fd, cfg_idx, blob, cfg_err)) {
            last_err = cfg_err;
            if (cfg_idx == 0) continue;
            break;
        }
        found_any_config = true;
        std::vector<InterfaceAlt> alts;
        std::string parse_err;
        if (!parse_interface_alts(blob, alts, parse_err)) {
            last_err = parse_err;
            continue;
        }
        bool had_target_number = false;
        for (const InterfaceAlt& ia : alts) {
            if (ia.number == target.interface_number) {
                had_target_number = true;
                break;
            }
        }
        if (had_target_number) {
            all_alts = std::move(alts);
            break;
        }
    }

    if (all_alts.empty()) {
        if (!found_any_config && last_err.empty()) {
            last_err = "no configuration descriptor available";
        }
        err = "interface " + std::to_string(target.interface_number) +
              " not found in parsed configuration descriptors: " +
              (last_err.empty() ? "no matching interface" : last_err);
        return false;
    }

    const InterfaceAlt* chosen = nullptr;
    for (const InterfaceAlt& ia : all_alts) {
        if (ia.number != target.interface_number) continue;
        if (ia.cls != 0xFF) continue;
        if (is_cdc_ncm_interface(ia.cls, ia.sub, ia.proto)) continue;
        if (!ia.ep_in.present || !ia.ep_out.present) continue;
        if (chosen == nullptr) chosen = &ia;
        if (ia.alt == target.alt_setting) {
            chosen = &ia;
            break;
        }
    }
    if (chosen == nullptr) {
        err = "interface " + std::to_string(target.interface_number) +
              " has no vendor-specific (0xFF) alternate setting with both "
              "Bulk IN and Bulk OUT endpoints";
        return false;
    }

    target.interface_class = chosen->cls;
    target.interface_subclass = chosen->sub;
    target.interface_protocol = chosen->proto;
    target.alt_setting = chosen->alt;
    target.ep_in_addr = chosen->ep_in.addr;
    target.ep_out_addr = chosen->ep_out.addr;
    target.ep_in_max_packet = chosen->ep_in.max_packet;
    target.ep_out_max_packet = chosen->ep_out.max_packet;
    target.ep_in_interval = chosen->ep_in.interval;
    target.ep_out_interval = chosen->ep_out.interval;
    return true;
}

std::string fetch_string_descriptor(int fd, uint8_t index) {
    if (index == 0) return std::string();
    uint8_t buf[256];
    memset(buf, 0, sizeof(buf));
    struct usbdevfs_ctrltransfer ctrl;
    memset(&ctrl, 0, sizeof(ctrl));
    ctrl.bRequestType = static_cast<__u8>(
        USB_DIR_IN | USB_TYPE_STANDARD | USB_RECIP_DEVICE);
    ctrl.bRequest = static_cast<__u8>(USB_REQ_GET_DESCRIPTOR);
    ctrl.wValue = static_cast<__u16>((USB_DT_STRING << 8) | index);
    ctrl.wIndex = 0x0409;  // LANGID en-US
    ctrl.wLength = sizeof(buf);
    ctrl.timeout = 500;
    ctrl.data = buf;
    int rc = ioctl(fd, USBDEVFS_CONTROL, &ctrl);
    if (rc < 2 || buf[1] != USB_DT_STRING || buf[0] < 2 || buf[0] > rc) {
        return std::string();
    }
    std::string out;
    for (int i = 2; i + 1 < buf[0]; i += 2) {
        uint16_t ch = static_cast<uint16_t>(buf[i]) |
                      static_cast<uint16_t>(buf[i + 1] << 8);
        if (ch == 0) break;
        if (ch < 0x80) {
            out.push_back(static_cast<char>(ch));
        } else {
            out.push_back('?');
        }
    }
    return out;
}

// Diagnostic probe of the accessory's vendor control requests.
//
//  * While the phone was the USB device the Toyota head unit sent vendor IN
//    0x53 (4 bytes) and then vendor OUT 0x51 wValue=1 (role switch).
//  * DiPlay (Android CarPlay receiver, reference clone) sends the Apple
//    "CarPlay configuration request" when it is the USB host:
//    bmRequestType 0xC0, bRequest 0x52, wValue 0, wIndex 4, wLength 1
//    (IphoneUsbHost.CARPLAY_CONFIGURATION_REQUEST / _INDEX /
//    VENDOR_RESPONSE_LENGTH) and expects the device to (re)enumerate into
//    its CarPlay configuration.
// After the role switch we are the host facing the car's EAP device, so ask
// it the same questions (52 with idx=4 len=1 first) and log what it answers.
void probe_vendor_requests(int fd) {
    struct Probe {
        uint8_t req;
        uint16_t val;
        uint16_t idx;
        uint16_t len;
        const char* name;
    };
    static const Probe probes[] = {
        {0x52, 0, 4, 1, "CarPlay-config 0x52 idx=4 len=1 (DiPlay/LIVI)"},
        {0x52, 0, 0, 1, "CarPlay-config 0x52 idx=0 len=1"},
        {0x53, 0, 0, 4, "0x53 idx=0 len=4 (as car sent to phone)"},
        {0x52, 0, 0, 4, "0x52 idx=0 len=4"},
        {0x51, 0, 0, 4, "0x51 idx=0 len=4"},
    };
    for (const Probe& pr : probes) {
        uint8_t buf[16];
        memset(buf, 0, sizeof(buf));
        if (pr.len > sizeof(buf)) continue;
        struct usbdevfs_ctrltransfer ctrl;
        memset(&ctrl, 0, sizeof(ctrl));
        ctrl.bRequestType = 0xC0;  // IN | VENDOR | DEVICE
        ctrl.bRequest = pr.req;
        ctrl.wValue = pr.val;
        ctrl.wIndex = pr.idx;
        ctrl.wLength = pr.len;
        ctrl.timeout = 600;
        ctrl.data = buf;
        errno = 0;
        const int rc = ioctl(fd, USBDEVFS_CONTROL, &ctrl);
        const int e = errno;
        if (rc >= 0) {
            char hex[3 * sizeof(buf) + 1] = {0};
            int off = 0;
            for (int i = 0; i < rc && i < static_cast<int>(sizeof(buf)); ++i) {
                off += snprintf(hex + off, sizeof(hex) - off, "%02X ", buf[i]);
            }
            host_log("[PROBE] %s -> rc=%d data=[%s]", pr.name, rc, hex);
        } else {
            host_log("[PROBE] %s -> errno=%d (%s)", pr.name, e, strerror(e));
        }
    }
}

void dump_config_topology(int fd, uint8_t parent_cfg_value,
                          bool all_configs = false) {
    (void)parent_cfg_value;
    for (uint8_t cfg_idx = 0; cfg_idx < 8; ++cfg_idx) {
        std::vector<uint8_t> blob;
        std::string err;
        if (!fetch_config_descriptor(fd, cfg_idx, blob, err)) {
            if (cfg_idx == 0) {
                host_log("topology: fetch config %u failed: %s", cfg_idx,
                         err.c_str());
            }
            continue;
        }
        uint8_t cfg_val = blob.size() > 5 ? blob[5] : 0;
        host_log("topology: config[%u] bConfigurationValue=%u bytes=%zu",
                 cfg_idx, cfg_val, blob.size());
        size_t off = 0;
        int cur_if = -1;
        int cur_alt = -1;
        while (off + 2 <= blob.size()) {
            uint8_t len = blob[off];
            uint8_t type = blob[off + 1];
            if (len < 2 || off + len > blob.size()) break;
            if (type == USB_DT_INTERFACE && len >= 9) {
                cur_if = blob[off + 2];
                cur_alt = blob[off + 3];
                uint8_t iif = blob[off + 8];
                std::string istr = fetch_string_descriptor(fd, iif);
                host_log("topology: if=%d alt=%d cls=0x%02X sub=0x%02X "
                         "proto=0x%02X eps=%u iIf=%u str=\"%s\"",
                         cur_if, cur_alt, blob[off + 5], blob[off + 6],
                         blob[off + 7], blob[off + 4], iif, istr.c_str());
            } else if (type == USB_DT_ENDPOINT && len >= 7) {
                uint8_t addr = blob[off + 2];
                uint8_t attrs = blob[off + 3];
                uint16_t mps = static_cast<uint16_t>(
                    blob[off + 4] | (blob[off + 5] << 8));
                host_log("topology:   ep=0x%02X (%s) attr=0x%02X mps=%u "
                         "if=%d alt=%d",
                         addr, (addr & USB_DIR_IN) ? "IN" : "OUT", attrs,
                         mps & USB_ENDPOINT_MAXP_MASK, cur_if, cur_alt);
            }
            off += len;
        }
        std::string hex;
        size_t limit = blob.size() < 1024 ? blob.size() : 1024;
        for (size_t i = 0; i < limit; ++i) {
            char b[4];
            snprintf(b, sizeof(b), "%02X", blob[i]);
            hex += b;
        }
        host_log("topology: raw hex (%zu/%zu bytes) = %s", limit,
                 blob.size(), hex.c_str());
        // Dump every configuration when explicitly requested (real-iPhone
        // descriptor survey); otherwise stop after the first valid one.
        if (!all_configs) return;
    }
}

bool clear_halt_ep(int fd, uint8_t ep) {
    if (fd < 0 || ep == 0) return false;
    unsigned int ep_arg = static_cast<unsigned int>(ep);
    errno = 0;
    int rc = ioctl(fd, USBDEVFS_CLEAR_HALT, &ep_arg);
    int e = errno;
    host_log("USBDEVFS_CLEAR_HALT ep=0x%02X rc=%d errno=%d (%s)", ep, rc, e,
             strerror(e));
    return rc == 0;
}

}  // namespace

void set_usb_host_logger(UsbHostLogFn logger) {
    std::lock_guard<std::mutex> lk(g_log_mutex);
    g_logger = std::move(logger);
}

std::vector<UsbHostIap2Target> scan_usb_host_iap2_targets() {
    return scan_targets_impl();
}

// Generic vendor control transfer helper for iPhone protocol surveys.
// bm: 0xC0 (IN) or 0x40 (OUT); data is in/out buffer of wLength bytes.
bool send_vendor_control(const std::string& dev_path, uint8_t bm, uint8_t req,
                         uint16_t value, uint16_t index, uint16_t length,
                         std::vector<uint8_t>& data, const char* label) {
    int fd = open(dev_path.c_str(), O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        host_log("vendor: open %s failed: %s", dev_path.c_str(), strerror(errno));
        return false;
    }
    std::vector<uint8_t> buf(length > 0 ? length : 1, 0);
    if ((bm & 0x80) == 0 && data.size() >= length) {
        std::copy(data.begin(), data.begin() + length, buf.begin());
    }
    struct usbdevfs_ctrltransfer ctrl;
    memset(&ctrl, 0, sizeof(ctrl));
    ctrl.bRequestType = bm;
    ctrl.bRequest = req;
    ctrl.wValue = value;
    ctrl.wIndex = index;
    ctrl.wLength = length;
    ctrl.timeout = 1200;
    ctrl.data = buf.data();
    errno = 0;
    int rc = ioctl(fd, USBDEVFS_CONTROL, &ctrl);
    int e = errno;
    if (rc >= 0) {
        std::string hex;
        for (int i = 0; i < rc; ++i) {
            char b[4];
            snprintf(b, sizeof(b), "%02X ", buf[i]);
            hex += b;
        }
        host_log("vendor: %s bm=0x%02X req=0x%02X val=0x%04X idx=0x%04X "
                 "len=%u -> rc=%d data=[%s]",
                 label, bm, req, value, index, length, rc, hex.c_str());
        if ((bm & 0x80) != 0) data.assign(buf.begin(), buf.begin() + rc);
    } else {
        host_log("vendor: %s bm=0x%02X req=0x%02X val=0x%04X idx=0x%04X "
                 "len=%u -> errno=%d (%s)",
                 label, bm, req, value, index, length, e, strerror(e));
    }
    ::close(fd);
    return rc >= 0;
}

// Send Apple's "CarPlay configuration request" (vendor IN 0x52, wValue 0,
// wIndex 4, wLength 1) to a USB device, exactly like DiPlay's host side
// (IphoneUsbHost.CARPLAY_CONFIGURATION_REQUEST).  A real iPhone acknowledges
// with 1 byte and re-enumerates into its CarPlay USB configuration.
bool send_carplay_config_request(const std::string& dev_path) {
    int fd = open(dev_path.c_str(), O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        host_log("carplay-req: open %s failed: %s", dev_path.c_str(),
                 strerror(errno));
        return false;
    }
    uint8_t buf[1] = {0};
    struct usbdevfs_ctrltransfer ctrl;
    memset(&ctrl, 0, sizeof(ctrl));
    ctrl.bRequestType = 0xC0;
    ctrl.bRequest = 0x52;
    ctrl.wValue = 0;
    ctrl.wIndex = 4;
    ctrl.wLength = 1;
    ctrl.timeout = 1000;
    ctrl.data = buf;
    errno = 0;
    int rc = ioctl(fd, USBDEVFS_CONTROL, &ctrl);
    int e = errno;
    host_log("carplay-req: %s vendor 0x52 idx=4 len=1 -> rc=%d%s data=0x%02X",
             dev_path.c_str(), rc, rc < 0 ? strerror(e) : "", buf[0]);
    ::close(fd);
    return rc >= 0;
}

// Survey helper: dump the device descriptor and EVERY configuration of a USB
// device (e.g. a real iPhone) to the host log.  Used to learn the exact
// CarPlay USB configuration layout a genuine iPhone exposes.
bool dump_usb_device_descriptors(const std::string& dev_path) {
    int fd = open(dev_path.c_str(), O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        host_log("dump: open %s failed: %s", dev_path.c_str(), strerror(errno));
        return false;
    }
    uint8_t dd[18];
    memset(dd, 0, sizeof(dd));
    struct usbdevfs_ctrltransfer ctrl;
    memset(&ctrl, 0, sizeof(ctrl));
    ctrl.bRequestType = 0x80;
    ctrl.bRequest = USB_REQ_GET_DESCRIPTOR;
    ctrl.wValue = static_cast<__u16>(USB_DT_DEVICE << 8);
    ctrl.wIndex = 0;
    ctrl.wLength = sizeof(dd);
    ctrl.timeout = 1000;
    ctrl.data = dd;
    int rc = ioctl(fd, USBDEVFS_CONTROL, &ctrl);
    if (rc >= 8) {
        host_log("dump: %s device desc vid=0x%04X pid=0x%04X bcd=0x%04X "
                 "class=0x%02X/%02X/%02X bNumConfigurations=%u",
                 dev_path.c_str(),
                 static_cast<uint16_t>(dd[8] | (dd[9] << 8)),
                 static_cast<uint16_t>(dd[10] | (dd[11] << 8)),
                 static_cast<uint16_t>(dd[12] | (dd[13] << 8)), dd[4], dd[5],
                 dd[6], dd[17]);
    } else {
        host_log("dump: device desc read rc=%d errno=%d (%s)", rc, errno,
                 strerror(errno));
    }
    dump_config_topology(fd, 0, true);
    ::close(fd);
    return true;
}

UsbHostIap2Device::~UsbHostIap2Device() {
    close();
}

bool UsbHostIap2Device::open_auto(std::string* error_out,
                                  unsigned max_retries,
                                  unsigned retry_delay_ms) {
    close();
    if (max_retries == 0) max_retries = 1;
    std::string last_error = "no USB iAP2 interface candidate found";

    for (unsigned attempt = 0; attempt < max_retries; ++attempt) {
        std::vector<UsbHostIap2Target> targets = scan_usb_host_iap2_targets();
        if (targets.empty()) {
            last_error = "no non-hub 0xFF/0xF0 or 0xFF Bulk IN+OUT USB "
                         "interface found under /sys/bus/usb/devices";
        } else {
            host_log("discovered %zu USB Host interface candidate(s)",
                     targets.size());
            for (const UsbHostIap2Target& t : targets) {
                host_log("candidate bus=%03u dev=%03u if=%u alt=%u "
                         "class=0x%02X/0x%02X/0x%02X prio=%d str=\"%s\" "
                         "preferred=%s driver=\"%s\" dev=%s",
                         t.busnum, t.devnum, t.interface_number, t.alt_setting,
                         t.interface_class, t.interface_subclass,
                         t.interface_protocol, t.priority,
                         t.interface_string.c_str(),
                         t.preferred_match ? "yes" : "no",
                         t.driver_name.c_str(), t.device_path.c_str());
                std::string open_err;
                if (open_target(t, &open_err)) return true;
                last_error = open_err;
                host_log("candidate failed: %s", open_err.c_str());
            }
        }
        if (attempt + 1 < max_retries) {
            usleep(static_cast<useconds_t>(retry_delay_ms) * 1000U);
            close();
        }
    }

    if (error_out != nullptr) *error_out = last_error;
    return false;
}

bool UsbHostIap2Device::open_target(const UsbHostIap2Target& target,
                                    std::string* error_out) {
    close();
    auto fail = [&](const std::string& msg) -> bool {
        if (error_out != nullptr) *error_out = msg;
        close();
        return false;
    };

    if (is_cdc_ncm_interface(target.interface_class,
                             target.interface_subclass,
                             target.interface_protocol)) {
        return fail("refusing CDC-NCM / CDC-Data interface (0x02/0x0D or "
                    "0x0A)");
    }
    if (target.interface_class != 0xFF) {
        return fail("refusing non-vendor-specific interface class");
    }
    if (is_forbidden_net_driver(target.driver_name)) {
        return fail("refusing interface bound to CDC network driver " +
                    target.driver_name);
    }
    if (target.device_path.empty()) {
        return fail("target device path is empty");
    }

    int fd = open(target.device_path.c_str(), O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        char buf[256];
        snprintf(buf, sizeof(buf), "open(%s) failed: %s (errno=%d)",
                 target.device_path.c_str(), strerror(errno), errno);
        return fail(buf);
    }

    UsbHostIap2Target parsed = target;
    std::string parse_err;
    if (!populate_from_config(fd, parsed, parse_err)) {
        ::close(fd);
        return fail("parse configuration failed for " + target.device_path +
                    ": " + parse_err);
    }

    if (parsed.interface_class != 0xFF ||
        is_cdc_ncm_interface(parsed.interface_class,
                             parsed.interface_subclass,
                             parsed.interface_protocol)) {
        ::close(fd);
        return fail("parsed interface is not a safe 0xFF iAP2 candidate");
    }
    if (parsed.ep_in_addr == 0 || parsed.ep_out_addr == 0 ||
        (parsed.ep_in_addr & USB_DIR_IN) == 0 ||
        (parsed.ep_out_addr & USB_DIR_IN) != 0) {
        ::close(fd);
        return fail("parsed endpoint pair is invalid");
    }

    // 1) Disconnect the kernel driver from ONLY this iAP2 interface through
    //    USBDEVFS_IOCTL(USBDEVFS_DISCONNECT).  CDC-NCM interfaces are never
    //    passed here.
    struct usbdevfs_ioctl uio;
    memset(&uio, 0, sizeof(uio));
    uio.ifno = static_cast<int>(parsed.interface_number);
    uio.ioctl_code = USBDEVFS_DISCONNECT;
    uio.data = nullptr;
    errno = 0;
    int rc = ioctl(fd, USBDEVFS_IOCTL, &uio);
    int disc_errno = errno;
    if (rc < 0) {
        host_log("USBDEVFS_IOCTL(DISCONNECT) if=%u rc=%d errno=%d (%s) "
                 "(continuing; interface may have had no kernel driver)",
                 parsed.interface_number, rc, disc_errno,
                 strerror(disc_errno));
    } else {
        host_log("USBDEVFS_IOCTL(DISCONNECT) if=%u OK",
                 parsed.interface_number);
    }

    // 2) Claim the selected interface.
    unsigned int ifnum = parsed.interface_number;
    errno = 0;
    rc = ioctl(fd, USBDEVFS_CLAIMINTERFACE, &ifnum);
    int claim_errno = errno;
    if (rc < 0) {
        char buf[256];
        snprintf(buf, sizeof(buf),
                 "USBDEVFS_CLAIMINTERFACE if=%u failed: %s (errno=%d)",
                 parsed.interface_number, strerror(claim_errno), claim_errno);
        ::close(fd);
        return fail(buf);
    }
    bool claimed = true;

    // 3) Only send SET_INTERFACE when a non-zero alternate setting is needed
    //    (e.g. EA interfaces alt=1). For alt=0 ("iAP Interface"), the kernel
    //    already activated alt=0 during SET_CONFIGURATION; issuing an extra
    //    SET_INTERFACE(1,0) or CLEAR_HALT resets/flushes the car gadget's
    //    f_iap2 endpoint queue and can drop its initial DETECT packet.
    if (parsed.alt_setting != 0) {
        struct usbdevfs_setinterface si;
        memset(&si, 0, sizeof(si));
        si.interface = parsed.interface_number;
        si.altsetting = parsed.alt_setting;
        errno = 0;
        rc = ioctl(fd, USBDEVFS_SETINTERFACE, &si);
        int set_errno = errno;
        if (rc < 0) {
            char buf[256];
            snprintf(buf, sizeof(buf),
                     "USBDEVFS_SETINTERFACE if=%u alt=%u failed: %s "
                     "(errno=%d)",
                     parsed.interface_number, parsed.alt_setting,
                     strerror(set_errno), set_errno);
            ioctl(fd, USBDEVFS_RELEASEINTERFACE, &ifnum);
            ::close(fd);
            return fail(buf);
        }
        host_log("USBDEVFS_SETINTERFACE if=%u alt=%u OK",
                 parsed.interface_number, parsed.alt_setting);
    } else {
        host_log("keeping active alt=0 on if=%u without extra SET_INTERFACE/CLEAR_HALT",
                 parsed.interface_number);
    }

    dump_config_topology(fd, 0);

    fd_ = fd;
    claimed_ = claimed;
    target_ = parsed;
    if (target_.interface_string.empty()) {
        for (uint8_t cfg_idx = 0; cfg_idx < 2; ++cfg_idx) {
            std::vector<uint8_t> blob;
            std::string berr;
            if (!fetch_config_descriptor(fd, cfg_idx, blob, berr)) continue;
            size_t off = 0;
            while (off + 9 <= blob.size()) {
                uint8_t len = blob[off];
                if (len < 2 || off + len > blob.size()) break;
                if (blob[off + 1] == USB_DT_INTERFACE &&
                    blob[off + 2] == parsed.interface_number &&
                    blob[off + 3] == parsed.alt_setting) {
                    target_.interface_string =
                        fetch_string_descriptor(fd, blob[off + 8]);
                    break;
                }
                off += len;
            }
            if (!target_.interface_string.empty()) break;
        }
    }

    host_log("opened %s bus=%03u dev=%03u if=%u alt=%u ep_in=0x%02X "
             "ep_out=0x%02X mps_in=%u mps_out=%u prio=%d str=\"%s\" "
             "preferred=%s",
             target_.device_path.c_str(), target_.busnum, target_.devnum,
             target_.interface_number, target_.alt_setting, target_.ep_in_addr,
             target_.ep_out_addr, target_.ep_in_max_packet,
             target_.ep_out_max_packet, target_.priority,
             target_.interface_string.c_str(),
             target_.preferred_match ? "yes" : "no");
    if (error_out != nullptr) error_out->clear();
    return true;
}

void UsbHostIap2Device::close() {
    if (fd_ >= 0) {
        if (claimed_) {
            unsigned int ifnum = target_.interface_number;
            ioctl(fd_, USBDEVFS_RELEASEINTERFACE, &ifnum);
            claimed_ = false;
        }
        ::close(fd_);
        fd_ = -1;
    }
    claimed_ = false;
    target_ = UsbHostIap2Target();
}

ssize_t UsbHostIap2Device::bulk_write(const uint8_t* data, size_t len,
                                      int timeout_ms) {
    if (fd_ < 0) {
        errno = EBADF;
        return -1;
    }
    if (len == 0) return 0;
    if (data == nullptr) {
        errno = EINVAL;
        return -1;
    }
    if (timeout_ms < 0) timeout_ms = 0;

    size_t total = 0;
    const size_t kMaxChunk = 16384;
    while (total < len) {
        size_t chunk = len - total;
        if (chunk > kMaxChunk) chunk = kMaxChunk;
        struct usbdevfs_bulktransfer bt;
        memset(&bt, 0, sizeof(bt));
        bt.ep = target_.ep_out_addr;
        bt.len = static_cast<unsigned int>(chunk);
        bt.timeout = static_cast<unsigned int>(timeout_ms);
        bt.data = const_cast<uint8_t*>(data + total);
        errno = 0;
        int rc = ioctl(fd_, USBDEVFS_BULK, &bt);
        if (rc < 0) {
            int e = errno;
            if (e == EPIPE) clear_halt_ep(fd_, target_.ep_out_addr);
            errno = e;
            return -1;
        }
        total += static_cast<size_t>(rc);
        if (rc == 0 || static_cast<size_t>(rc) < chunk) break;
    }
    return static_cast<ssize_t>(total);
}

ssize_t UsbHostIap2Device::bulk_read(uint8_t* buf, size_t max_len,
                                     int timeout_ms) {
    if (fd_ < 0) {
        errno = EBADF;
        return -1;
    }
    if (max_len == 0) return 0;
    if (buf == nullptr) {
        errno = EINVAL;
        return -1;
    }
    if (timeout_ms < 0) timeout_ms = 0;
    size_t chunk = max_len;
    if (chunk > 16384) chunk = 16384;

    struct usbdevfs_bulktransfer bt;
    memset(&bt, 0, sizeof(bt));
    bt.ep = target_.ep_in_addr;
    bt.len = static_cast<unsigned int>(chunk);
    bt.timeout = static_cast<unsigned int>(timeout_ms);
    bt.data = buf;
    errno = 0;
    int rc = ioctl(fd_, USBDEVFS_BULK, &bt);
    if (rc < 0) {
        int e = errno;
        if (e == EPIPE) clear_halt_ep(fd_, target_.ep_in_addr);
        errno = e;
        return -1;
    }
    return static_cast<ssize_t>(rc);
}

bool UsbHostIap2Device::clear_halt_both() {
    if (fd_ < 0) return false;
    bool ok_out = clear_halt_ep(fd_, target_.ep_out_addr);
    bool ok_in = clear_halt_ep(fd_, target_.ep_in_addr);
    return ok_out && ok_in;
}
