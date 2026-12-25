// usb_host_iap2.hpp
// Milestone 2: USB Host side auto-discovery and usbdevfs bulk transport for
// an in-car iAP2 interface.  No external dependencies beyond Linux UAPI.

#ifndef CARPLAY_USB_HOST_IAP2_HPP
#define CARPLAY_USB_HOST_IAP2_HPP

#include <cstddef>
#include <cstdint>
#include <functional>
#include <string>
#include <vector>

struct UsbHostIap2Target {
    std::string sysfs_path;
    std::string parent_sysfs;
    std::string device_path;
    std::string product;
    std::string manufacturer;
    std::string serial;
    std::string driver_name;
    std::string interface_string;

    unsigned busnum = 0;
    unsigned devnum = 0;
    unsigned interface_number = 0;
    unsigned alt_setting = 0;

    uint8_t interface_class = 0;
    uint8_t interface_subclass = 0;
    uint8_t interface_protocol = 0;

    uint8_t ep_in_addr = 0;
    uint8_t ep_out_addr = 0;
    uint16_t ep_in_max_packet = 0;
    uint16_t ep_out_max_packet = 0;
    uint8_t ep_in_interval = 0;
    uint8_t ep_out_interval = 0;

    uint16_t vendor_id = 0;
    uint16_t product_id = 0;

    bool preferred_match = false;  // 0xFF/0xF0 Apple MFi / iAP2 interface
    int priority = 0;  // 50 = 0xF0/0x00 iAP2 link, 20 = 0xF0/xx EA, 10 = other 0xFF
};

using UsbHostLogFn = std::function<void(const std::string&)>;

void set_usb_host_logger(UsbHostLogFn logger);

// Scan /sys/bus/usb/devices for candidate non-root-hub interfaces.  Preferred
// 0xFF/0xF0 interfaces sort before fallback 0xFF bulk IN+OUT interfaces.
// CDC-NCM (0x02/0x0D, 0x0A) and cdc_ncm/cdc_ether driven interfaces are
// always excluded.
std::vector<UsbHostIap2Target> scan_usb_host_iap2_targets();

// Dump the device descriptor and every configuration descriptor of one USB
// device (e.g. a real iPhone) to the USB host log.
bool dump_usb_device_descriptors(const std::string& dev_path);
// Send vendor IN 0x52 (wIndex 4, wLength 1): Apple CarPlay configuration request.
bool send_carplay_config_request(const std::string& dev_path);
// Generic vendor control transfer (survey helper).  For IN, data receives the
// reply bytes; for OUT, the first wLength bytes of data are sent.
bool send_vendor_control(const std::string& dev_path, uint8_t bm, uint8_t req,
                         uint16_t value, uint16_t index, uint16_t length,
                         std::vector<uint8_t>& data, const char* label);

class UsbHostIap2Device {
public:
    UsbHostIap2Device() = default;
    ~UsbHostIap2Device();

    UsbHostIap2Device(const UsbHostIap2Device&) = delete;
    UsbHostIap2Device& operator=(const UsbHostIap2Device&) = delete;

    // Discover and open the best iAP2 interface.  max_retries retries both
    // scanning and opening; retry_delay_ms is slept between attempts.
    bool open_auto(std::string* error_out = nullptr,
                   unsigned max_retries = 1,
                   unsigned retry_delay_ms = 200);

    // Open one specific candidate and parse its active configuration
    // descriptor before disconnecting/claiming only that interface.
    bool open_target(const UsbHostIap2Target& target,
                     std::string* error_out = nullptr);

    void close();
    bool is_open() const { return fd_ >= 0; }
    int fd() const { return fd_; }
    const UsbHostIap2Target& target() const { return target_; }

    // USBDEVFS_BULK wrappers.  Return transferred byte count, or -1 with
    // errno set (ETIMEDOUT/EAGAIN/EINTR/ENODEV/ESHUTDOWN/EIO/...).
    ssize_t bulk_write(const uint8_t* data, size_t len, int timeout_ms);
    ssize_t bulk_read(uint8_t* buf, size_t max_len, int timeout_ms);
    bool clear_halt_both();

private:
    int fd_ = -1;
    bool claimed_ = false;
    UsbHostIap2Target target_;
};

#endif  // CARPLAY_USB_HOST_IAP2_HPP
