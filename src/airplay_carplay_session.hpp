// airplay_carplay_session.hpp
// Milestone 3: USB-NCM CarPlay / AirPlay discovery, RTSP control, 128-byte
// AirPlay screen H.264 video push engine, HID touch parser/injector and
// JVM-less FakeJniEnv bridge into libcardeck_protocol.so.

#ifndef CARPLAY_AIRPLAY_CARPLAY_SESSION_HPP
#define CARPLAY_AIRPLAY_CARPLAY_SESSION_HPP

#include <jni.h>

#include <atomic>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

struct FakeJniObject;

// Lightweight JVM-less JNI environment implementing the JNINativeInterface
// slots used by libcardeck_protocol.so's Rust JNI wrappers.
//
// Layout requirement: `functions` MUST be the first data member so that
// reinterpret_cast<JNIEnv*>(this) matches the C++ JNIEnv_ ABI used by the
// NDK headers and the prebuilt library.
class FakeJniEnv {
public:
    const JNINativeInterface* functions;

    FakeJniEnv();
    ~FakeJniEnv();

    FakeJniEnv(const FakeJniEnv&) = delete;
    FakeJniEnv& operator=(const FakeJniEnv&) = delete;

    JNIEnv* jni_env() { return reinterpret_cast<JNIEnv*>(this); }

    jclass new_class(const std::string& name);
    jstring new_string_utf(const std::string& text);
    jbyteArray new_byte_array(const std::vector<uint8_t>& data);
    jobjectArray new_object_array(jsize len, jclass element_class,
                                  jobject initial);
    jobject new_transport_sender(
        std::function<void(const std::vector<uint8_t>&)> cb);
    jobject new_event_sink(
        std::function<void(int, const std::vector<uint8_t>&)> cb);

    std::vector<uint8_t> byte_array_data(jbyteArray array) const;
    std::string string_data(jstring str) const;

    bool has_exception() const { return pending_exception_; }
    std::string exception_message() const { return exception_message_; }
    void clear_exception();

    // Direct C++ access for native wrapper implementations.
    void* allocate_object(int kind);
    FakeJniObject* object_of(void* handle) const;

private:
    JNINativeInterface table_;
    std::vector<FakeJniObject*> owned_;
    bool pending_exception_ = false;
    std::string exception_message_;

    FakeJniObject* alloc(int kind);
    static FakeJniEnv* from_env(JNIEnv* env);
    static const FakeJniObject* object_of(const void* handle);
    static jstring make_string(FakeJniEnv* self, const char* utf);

    static jint JNICALL fn_GetVersion(JNIEnv* env);
    static jclass JNICALL fn_FindClass(JNIEnv* env, const char* name);
    static jint JNICALL fn_ThrowNew(JNIEnv* env, jclass clazz,
                                    const char* message);
    static jboolean JNICALL fn_ExceptionCheck(JNIEnv* env);
    static void JNICALL fn_ExceptionClear(JNIEnv* env);
    static jthrowable JNICALL fn_ExceptionOccurred(JNIEnv* env);
    static void JNICALL fn_ExceptionDescribe(JNIEnv* env);
    static jstring JNICALL fn_NewStringUTF(JNIEnv* env, const char* bytes);
    static jsize JNICALL fn_GetStringLength(JNIEnv* env, jstring str);
    static jsize JNICALL fn_GetStringUTFLength(JNIEnv* env, jstring str);
    static const char* JNICALL fn_GetStringUTFChars(JNIEnv* env, jstring str,
                                                    jboolean* is_copy);
    static void JNICALL fn_ReleaseStringUTFChars(JNIEnv* env, jstring str,
                                                 const char* utf);
    static void JNICALL fn_GetStringUTFRegion(JNIEnv* env, jstring str,
                                              jsize start, jsize len,
                                              char* buf);
    static jsize JNICALL fn_GetArrayLength(JNIEnv* env, jarray array);
    static jobjectArray JNICALL fn_NewObjectArray(JNIEnv* env, jsize length,
                                                  jclass element_class,
                                                  jobject initial);
    static jobject JNICALL fn_GetObjectArrayElement(JNIEnv* env,
                                                    jobjectArray array,
                                                    jsize index);
    static void JNICALL fn_SetObjectArrayElement(JNIEnv* env,
                                                 jobjectArray array,
                                                 jsize index, jobject value);
    static jbyteArray JNICALL fn_NewByteArray(JNIEnv* env, jsize length);
    static jbyte* JNICALL fn_GetByteArrayElements(JNIEnv* env,
                                                  jbyteArray array,
                                                  jboolean* is_copy);
    static void JNICALL fn_ReleaseByteArrayElements(JNIEnv* env,
                                                    jbyteArray array,
                                                    jbyte* elems,
                                                    jint mode);
    static void JNICALL fn_GetByteArrayRegion(JNIEnv* env, jbyteArray array,
                                              jsize start, jsize len,
                                              jbyte* buf);
    static void JNICALL fn_SetByteArrayRegion(JNIEnv* env, jbyteArray array,
                                              jsize start, jsize len,
                                              const jbyte* buf);
    static void* JNICALL fn_GetPrimitiveArrayCritical(JNIEnv* env,
                                                      jarray array,
                                                      jboolean* is_copy);
    static void JNICALL fn_ReleasePrimitiveArrayCritical(JNIEnv* env,
                                                         jarray array,
                                                         void* carray,
                                                         jint mode);
    static jobject JNICALL fn_NewLocalRef(JNIEnv* env, jobject ref);
    static void JNICALL fn_DeleteLocalRef(JNIEnv* env, jobject ref);
    static jint JNICALL fn_PushLocalFrame(JNIEnv* env, jint capacity);
    static jobject JNICALL fn_PopLocalFrame(JNIEnv* env, jobject result);
    static jboolean JNICALL fn_IsSameObject(JNIEnv* env, jobject ref1,
                                            jobject ref2);
    static jint JNICALL fn_Throw(JNIEnv* env, jthrowable obj);
    static jclass JNICALL fn_GetObjectClass(JNIEnv* env, jobject obj);
    static jint JNICALL fn_GetJavaVM(JNIEnv* env, JavaVM** vm);
    static jobject JNICALL fn_NewGlobalRef(JNIEnv* env, jobject obj);
    static void JNICALL fn_DeleteGlobalRef(JNIEnv* env, jobject obj);
    static jmethodID JNICALL fn_GetMethodID(JNIEnv* env, jclass clazz,
                                             const char* name,
                                             const char* sig);
    static void JNICALL fn_CallVoidMethod(JNIEnv* env, jobject obj,
                                          jmethodID mid, ...);
    static void JNICALL fn_CallVoidMethodV(JNIEnv* env, jobject obj,
                                           jmethodID mid, va_list args);
};

#if defined(__clang__)
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Winvalid-offsetof"
#endif
static_assert(offsetof(FakeJniEnv, functions) == 0,
              "FakeJniEnv::functions must be first for JNIEnv ABI");
#if defined(__clang__)
#pragma clang diagnostic pop
#endif

// Dynamic bridge to /data/local/tmp/carplay/libcardeck_protocol.so.
class CardeckAirplayNative {
public:
    CardeckAirplayNative();
    ~CardeckAirplayNative();

    CardeckAirplayNative(const CardeckAirplayNative&) = delete;
    CardeckAirplayNative& operator=(const CardeckAirplayNative&) = delete;

    bool load(const std::string& path);
    void unload();
    bool loaded() const;
    const std::string& path() const;
    const std::string& last_error() const;

    bool native_version(std::string& out);
    bool native_hello(std::string& out);
    bool native_media_avcc(const std::vector<uint8_t>& annexb,
                           std::vector<uint8_t>& out);
    bool native_media_pack_nals(const std::vector<uint8_t>& annexb,
                                std::vector<uint8_t>& out);
    bool native_screen_build_config_header(int64_t handle, int width,
                                           int height, int fps,
                                           int64_t timestamp, int flags,
                                           std::vector<uint8_t>& out);
    bool native_screen_seal_frame(int64_t handle,
                                  const std::vector<uint8_t>& payload,
                                  int64_t timestamp, int flags,
                                  std::vector<uint8_t>& out);
    bool native_screen_keep_alive_frame(std::vector<uint8_t>& out);
    bool native_ctrl_kind(const std::vector<uint8_t>& request, std::string& out);
    bool native_ctrl_respond(const std::vector<uint8_t>& request,
                             std::vector<uint8_t>& out);
    bool native_timing_respond(const std::vector<uint8_t>& request,
                               int64_t t1, int64_t t2, int64_t t3,
                               std::vector<uint8_t>& out);
    bool native_hid_dispatch(const std::vector<uint8_t>& descriptor,
                             const std::vector<uint8_t>& report,
                             std::string& out);
    bool native_pairing_identity_key_pair(const std::vector<uint8_t>& seed,
                                          std::vector<uint8_t>& out);
    bool native_airplay_create(int device_kind,
                               const std::vector<uint8_t>& key_a,
                               const std::vector<uint8_t>& key_b,
                               const std::vector<uint8_t>& identity,
                               int flag, const std::vector<uint8_t>& extra,
                               int64_t& handle_out);
    bool native_airplay_destroy(int64_t handle);

    // AirPlay controller session pump (identity + pair-setup + pair-verify +
    // control/stream setup).  Mirrors io.github.shaonialife.cardeck NativeBridge.
    bool native_airplay_info(int64_t handle, std::string& event_out);
    bool native_airplay_start_pairing(int64_t handle, std::string& event_out);
    bool native_airplay_provide_pin(int64_t handle,
                                    const std::vector<uint8_t>& pin,
                                    std::string& event_out);
    bool native_airplay_on_bytes(int64_t handle, const uint8_t* data,
                                 size_t len, std::string& event_out);
    bool native_airplay_take_outbound(int64_t handle,
                                      std::vector<uint8_t>& out);
    void native_airplay_set_identity_ex(
        int64_t handle, const std::vector<uint8_t>& device_id,
        const std::vector<uint8_t>& mac_address,
        const std::vector<uint8_t>& model, const std::vector<uint8_t>& name,
        const std::vector<uint8_t>& os_build_version,
        const std::vector<uint8_t>& correlation_uuid,
        const std::vector<uint8_t>& os_name,
        const std::vector<uint8_t>& os_version);
    void native_airplay_set_peer_public_key(int64_t handle,
                                            const std::vector<uint8_t>& pubkey);
    void native_airplay_set_stream_url_base(int64_t handle,
                                            const std::string& base);
    void native_airplay_set_timing_port(int64_t handle, int port);
    void native_airplay_set_auth_type(int64_t handle, int auth_type);
    bool native_airplay_setup_auto(int64_t handle,
                                   const std::vector<uint8_t>& announce_json,
                                   std::string& event_out);
    bool native_airplay_setup_plan(int64_t handle,
                                   const std::vector<uint8_t>& plan_json,
                                   int after_control, std::string& event_out);
    bool native_airplay_mark_plan_modes(int64_t handle, std::string& event_out);
    bool native_airplay_keep_alive(int64_t handle, std::string& event_out);
    bool native_airplay_teardown(int64_t handle, std::string& event_out);
    bool native_airplay_event_create(int64_t handle,
                                     const std::vector<uint8_t>& write_key,
                                     const std::vector<uint8_t>& read_key);
    int64_t native_session_create(int64_t endpoint);
    void native_session_tick(int64_t handle);
    void native_session_flow_start(int64_t handle, const std::string& name,
                                   const std::string& mac,
                                   const std::string& lang, int tz, int dst,
                                   int wireless, int paired);
    bool native_session_set_transport(
        int64_t handle,
        std::function<void(const std::vector<uint8_t>&)> cb);
    bool native_session_set_event_sink(
        int64_t handle,
        std::function<void(int, const std::vector<uint8_t>&)> cb);
    void native_airplay_event_iap_bind(int64_t air_handle, int64_t iap2_handle);
    void native_airplay_send_iap_control(int64_t air_handle,
                                         const std::vector<uint8_t>& data);
    bool native_airplay_event_on_bytes(int64_t handle, const uint8_t* data,
                                       size_t len, std::string& events_json);
    bool native_airplay_event_take_outbound(int64_t handle,
                                            std::vector<uint8_t>& out);
    void native_airplay_assert_modes_control(int64_t handle);
    std::string native_airplay_audio_candidates(int64_t handle,
                                                int prefer_compat);
    std::string native_airplay_audio_plan_from_info(int64_t handle,
                                                    int prefer_compat,
                                                    int control_port);
    bool native_airplay_audio_seal_packet(
        const std::vector<uint8_t>& key, int seq, int timestamp,
        int payload_type, int marker, int64_t nonce_counter,
        const std::vector<uint8_t>& payload, int pcm_swap_be,
        std::vector<uint8_t>& out);
    bool native_airplay_audio_sync_packet(int seq, int current_ts, int next_ts,
                                          int64_t uptime_nanos, int first,
                                          int epoch_ntp_secs,
                                          std::vector<uint8_t>& out);
    bool native_set_log_file(const std::string& path);
    bool native_take_logs(std::vector<uint8_t>& out);

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

CardeckAirplayNative& cardeck_airplay_native();
const char* default_airplay_library_path();

// Built-in protocol primitives (fallbacks when the Rust library is absent).
std::vector<uint8_t> airplay_fallback_sps_pps_annexb();
std::vector<uint8_t> airplay_fallback_idr_annexb();
std::vector<uint8_t> airplay_builtin_avcc(const std::vector<uint8_t>& annexb);
std::vector<uint8_t> airplay_builtin_pack_nals(
    const std::vector<uint8_t>& annexb);
std::vector<uint8_t> airplay_build_screen_frame_header(
    uint8_t opcode, uint32_t body_len, uint64_t ntp_timestamp, float width,
    float height, uint8_t flags = 0);
std::vector<uint8_t> airplay_build_keepalive_frame();
std::vector<uint8_t> airplay_build_ntp_response(
    const std::vector<uint8_t>& request);
std::string airplay_builtin_hid_touch_json(
    const std::vector<uint8_t>& descriptor,
    const std::vector<uint8_t>& report);

struct TouchContact {
    int slot = 0;
    float x = 0.0f;
    float y = 0.0f;
    bool down = false;
};

struct AirPlaySessionConfig {
    std::string state_dir = "/data/local/tmp/carplay";
    std::string library_path;
    std::string ncm_ifname;  // empty -> auto-detect usb0/ncm0/eth0
    std::string bluetooth_mac = "02:00:00:00:00:01";
    std::string target_host;  // optional manual target host
    uint16_t target_port = 0;  // optional manual target AirPlay port
    uint16_t ctrl_port = 0;    // 0 -> bind an ephemeral local port
    uint16_t timing_port = 0;  // 0 -> bind an ephemeral local port
    bool wait_for_ctrl_invite = false;
    bool enable_mdns = true;
    bool enable_discovery_probe = true;
    // Second native iAP2 endpoint bound to the AirPlay event channel. Needed
    // by the wireless (Bluetooth iAP2 -> Wi-Fi AirPlay) receiver path; wired
    // car head units provide their own USB iAP2 transport and do not want a
    // second endpoint started on the event channel.
    bool enable_iap2_event_link = false;
    bool enable_screenrecord = true;
    bool enable_touch_injection = true;
    bool selftest_mode = false;
    uint16_t screen_width = 1280;
    uint16_t screen_height = 720;
    float canvas_width = 1280.0f;
    float canvas_height = 720.0f;
    int phone_width = 1264;
    int phone_height = 2780;
    int keepalive_interval_ms = 1000;
    int feedback_interval_ms = 2000;
    std::string session_endpoint_file;
    std::function<void(const std::string&)> logger;
    std::function<void(const TouchContact&, int, int)> touch_observer;
};

class AirPlayCarPlaySession {
public:
    explicit AirPlayCarPlaySession(AirPlaySessionConfig config = {});
    ~AirPlayCarPlaySession();

    AirPlayCarPlaySession(const AirPlayCarPlaySession&) = delete;
    AirPlayCarPlaySession& operator=(const AirPlayCarPlaySession&) = delete;

    bool start();
    void stop();
    bool running() const;

    uint16_t local_ctrl_port() const;
    uint16_t local_timing_port() const;
    bool ctrl_invite_received() const;
    bool timing_exchanged() const;
    bool rtsp_ready() const;
    bool screen_stream_connected() const;
    int frames_sent() const;
    int keepalives_sent() const;
    int feedbacks_sent() const;
    std::string last_ctrl_kind() const;
    std::string last_hid_json() const;

    bool handle_hid_report(const std::vector<uint8_t>& descriptor,
                           const std::vector<uint8_t>& report,
                           std::string* json_out = nullptr);
    void handle_hid_report_raw(const uint8_t* descriptor,
                               size_t descriptor_len, const uint8_t* report,
                               size_t report_len);

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

// Milestone 3 full loopback selftest.
int run_airplay_m3_selftest();

// Bind AirPlay TCP/UDP sockets to this Linux network device (Wi-Fi: wlan0).
void set_airplay_bind_iface(const std::string& iface);

#endif  // CARPLAY_AIRPLAY_CARPLAY_SESSION_HPP
