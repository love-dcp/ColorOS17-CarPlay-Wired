// iphone_stack.hpp
// iPhone-side (device role) protocol stack for the "OPPO as iPhone" CarPlay
// project.  Reconstructed from the real iPhone <-> DiPlay (receiver) capture:
//
//   USB config 6
//     -> USBMUX bulk pair (0x04 OUT / 0x85 IN): USBMUX v2 + TCP proxy
//     -> TCP 62078: Lockdown plist protocol (Pair / StartSession / StartService)
//     -> carkit service TCP stream: iAP2 device-side link + CSM handshake
//          (1d00/1d02/aa00/aa02/aa05/4e0b/4300 -> 4301 StartSession)
//     -> NCM data (IPv6) -> AirPlay controller session to the given port (TBD)
//
// This module is transport independent: the daemon feeds raw bytes from the
// USBMUX bulk OUT endpoint and sends back frames via the provided callback.

#ifndef CARPLAY_IPHONE_STACK_HPP
#define CARPLAY_IPHONE_STACK_HPP

#include <cstdint>
#include <functional>
#include <map>
#include <memory>
#include <string>
#include <vector>

namespace iphone_stack {

using LogFn = std::function<void(const std::string&)>;
using Bytes = std::vector<uint8_t>;

// ---------------------------------------------------------------------------
// Minimal XML plist value (used by the Lockdown protocol on TCP 62078).
// ---------------------------------------------------------------------------
struct Plist {
    enum Type { NUL, BOOL, INT, REAL, STR, DATA, ARRAY, DICT } type = NUL;
    bool b = false;
    int64_t i = 0;
    std::string s;   // STR: text; REAL: raw number text
    Bytes data;      // DATA
    std::vector<Plist> array;
    std::vector<std::pair<std::string, Plist>> dict;

    static Plist parse_xml(const std::string& xml, std::string* err = nullptr);
    std::string to_xml() const;
    const Plist* get(const std::string& key) const;
    const std::string* get_str(const std::string& key) const;
    const Plist* get_dict(const std::string& key) const;
    static Plist make_str(const std::string& v);
    static Plist make_int(int64_t v);
    static Plist make_bool(bool v);
    static Plist make_data(const Bytes& v);
    static Plist make_dict();
    void set(const std::string& key, Plist v);
};

std::string base64_encode(const Bytes& in);
Bytes base64_decode(const std::string& in);

// ---------------------------------------------------------------------------
// iPhoneStack: USBMUX / Lockdown / iAP2 device-side state machine.
// ---------------------------------------------------------------------------
class IphoneStack {
public:
    // Called with one complete USBMUX frame to be written to the bulk IN
    // endpoint (0x85).  Must be thread-safe.
    using SendUsbFn = std::function<void(const Bytes&)>;

    IphoneStack(SendUsbFn send_usb, LogFn log);
    ~IphoneStack();

    // Feed raw bytes read from the USBMUX bulk OUT endpoint (0x04).
    void on_usbmux_bytes(const uint8_t* data, size_t len);

    // For later NCM / AirPlay integration (see NCM section below).
    // Identity for Lockdown GetValue responses and later TLS.
    //  pub_pkcs1_pem: "-----BEGIN RSA PUBLIC KEY-----" PEM bytes
    //  cert_pem / priv_pem: device certificate/key for TLS (TBD)
    void set_identity(const Bytes& pub_pkcs1_pem, const std::string& wifi_addr,
                      const Bytes& cert_pem, const Bytes& priv_pem);

    // Optional callback when the receiver starts CarPlay session (0x4301).
    using StartSessionFn =
        std::function<void(const std::string& ip, uint16_t port,
                           const std::string& accessory_id,
                           const std::string& public_key)>;
    void set_start_session_cb(StartSessionFn cb);

    // Enable/disable SSL on Lockdown StartSession (TLS server via BoringSSL).
    void set_lockdown_tls(bool enable);

    // ---- NCM device side (IPv6 link towards the accessory/receiver) ----
    using NcmTxFn = std::function<void(const Bytes& eth_frame)>;
    using NcmFrameCb = std::function<void(const uint8_t* eth, size_t len)>;
    void set_ncm_tx(NcmTxFn fn);
    // When set, received Ethernet frames are forwarded raw to this callback
    // (for a TAP bridge) instead of the built-in IPv6/TCP parsing.
    void set_ncm_frame_cb(NcmFrameCb cb);
    void send_ncm_frame(const uint8_t* eth, size_t len);
    void on_ncm_raw(const uint8_t* ntb, size_t len);    // NTB16 chunks from host
    void on_ncm_frame(const uint8_t* eth, size_t len);  // single Ethernet frame

    // ---- tiny userspace IPv6/TCP client for the accessory's AirPlay port ----
    using TcpDataFn = std::function<void(const uint8_t*, size_t)>;
    using TcpEventFn = std::function<void(const std::string&)>;
    void start_ipv6_tcp(const std::string& peer_ip, uint16_t port,
                        const std::string& peer_mac);
    void set_tcp_data_cb(TcpDataFn cb);
    void set_tcp_event_cb(TcpEventFn cb);
    bool tcp_send(const uint8_t* data, size_t len);
    bool tcp_connected() const;
    std::string tcp_state() const;

    bool mux_ready() const;
    bool lockdown_seen() const;
    bool carkit_service_opened() const;
    bool iap2_link_up() const;
    bool iap2_identified() const;
    bool iap2_authenticated() const;
    bool session_4301() const;
    std::string status() const;

    struct Impl;  // public so the transport-independent sinks can share it

private:
    std::unique_ptr<Impl> impl_;
};

// Loopback selftest: plays the receiver/host role (USBMUX v2, Lockdown, iAP2)
// against IphoneStack and verifies the whole exchange.
int run_iphone_stack_selftest();

}  // namespace iphone_stack

#endif  // CARPLAY_IPHONE_STACK_HPP
