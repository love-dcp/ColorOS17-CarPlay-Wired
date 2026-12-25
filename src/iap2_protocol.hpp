// iap2_protocol.hpp
// Milestone 2: dual-engine iAP2 Link + CSM/MFi/CarPlay protocol stack.
//
// - Dynamic bridge to /data/local/tmp/carplay/libcardeck_protocol.so
// - Complete C++ built-in iAP2 Link / CSM state machine
// - In-memory socketpair --selftest verifier

#ifndef CARPLAY_IAP2_PROTOCOL_HPP
#define CARPLAY_IAP2_PROTOCOL_HPP

#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <string>

enum class Iap2EngineMode {
    Auto = 0,
    Rust = 1,
    Builtin = 2,
};

bool parse_iap2_engine_mode(const std::string& text, Iap2EngineMode& out);
const char* iap2_engine_mode_name(Iap2EngineMode mode);

using Iap2LogFn = std::function<void(const std::string&)>;
void set_iap2_logger(Iap2LogFn logger);

std::string default_cardeck_library_path();

class Iap2ProtocolEngine {
public:
    using TransportWriteFn = std::function<bool(const uint8_t*, size_t)>;

    explicit Iap2ProtocolEngine(Iap2EngineMode mode = Iap2EngineMode::Auto);
    ~Iap2ProtocolEngine();

    Iap2ProtocolEngine(const Iap2ProtocolEngine&) = delete;
    Iap2ProtocolEngine& operator=(const Iap2ProtocolEngine&) = delete;

    bool init(TransportWriteFn transport, uint64_t device_endpoint = 0);
    void start();
    void feed(const uint8_t* data, size_t len);
    void tick();

    bool link_ready() const;
    bool identification_started() const;
    bool authenticated() const;
    bool reached_aa05() const;
    bool reached_4300() const;
    bool session_started() const;
    bool rust_library_loaded() const;
    bool using_rust_engine() const;
    Iap2EngineMode active_engine() const;
    std::string status_summary() const;

    void set_session_endpoint_path(const std::string& path);

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

int run_iap2_selftest(Iap2EngineMode mode);

// Passive-car loopback selftest: simulated head unit only reacts to the
// phone's active SYN (SYN|ACK reply, then bare-ACK-only variant).
int run_iap2_passive_car_selftest();

#endif  // CARPLAY_IAP2_PROTOCOL_HPP
