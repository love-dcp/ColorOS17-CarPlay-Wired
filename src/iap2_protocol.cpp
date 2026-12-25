// iap2_protocol.cpp
// Milestone 2: iAP2 Link + CSM/MFi/CarPlay protocol engine.
//
// Implements:
//   1. dlopen/dlsym bridge to libcardeck_protocol.so (C ABI from SPEC M2).
//   2. Full built-in C++ iAP2 Link layer (DETECT, SYN/SYN|ACK, sequence/ACK,
//      CSM chunking/reassembly, checksum validation).
//   3. Built-in CSM state machine:
//        0x1D00 -> 0x1D01 -> 0x1D02 + 0xAA00
//        0xAA01 -> 0xAA02 20-byte challenge (fallback 32-byte on AA04/3s)
//        0xAA03 -> 0xAA05 + immediate 4E09/4E0A/4E0C/A100/4300 burst
//        0x4301 -> TLV parse + /data/local/tmp/carplay/session_endpoint.txt
//   4. --selftest loopback over a Unix socketpair.

#include "iap2_protocol.hpp"

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <mutex>
#include <unordered_map>
#include <vector>

namespace {

const uint8_t IAP2_DETECT[6] = {0xFF, 0x55, 0x02, 0x00, 0xEE, 0x10};
const char* const DEFAULT_SESSION_ENDPOINT_FILE =
    "/data/local/tmp/carplay/session_endpoint.txt";
const char* const DEFAULT_LIBRARY_PATH =
    "/data/local/tmp/carplay/libcardeck_protocol.so";
const size_t kMaxLinkPayload = 2038;  // 2048-byte link packet incl. 10 bytes

std::mutex g_log_mutex;
Iap2LogFn g_iap2_logger;

void iap2_log(const char* fmt, ...) {
    char body[2048];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(body, sizeof(body), fmt, ap);
    va_end(ap);

    Iap2LogFn logger;
    {
        std::lock_guard<std::mutex> lk(g_log_mutex);
        logger = g_iap2_logger;
    }
    if (logger) {
        logger(std::string(body));
    } else {
        fprintf(stderr, "[iap2] %s\n", body);
    }
}

std::string hex_string(const uint8_t* data, size_t len, size_t max_bytes) {
    static const char kHex[] = "0123456789ABCDEF";
    size_t n = len;
    if (n > max_bytes) n = max_bytes;
    std::string out;
    out.reserve(n * 3 + 3 + (len > max_bytes ? 3 : 0));
    for (size_t i = 0; i < n; ++i) {
        if (i != 0) out.push_back(' ');
        out.push_back(kHex[(data[i] >> 4) & 0x0F]);
        out.push_back(kHex[data[i] & 0x0F]);
    }
    if (len > max_bytes) {
        out += " ...";
    }
    return out;
}

std::string safe_text(const uint8_t* data, size_t len, size_t max_chars = 96) {
    size_t n = len;
    while (n > 0 && data[n - 1] == 0) --n;
    if (n > max_chars) n = max_chars;
    std::string out;
    out.reserve(n);
    for (size_t i = 0; i < n; ++i) {
        uint8_t c = data[i];
        if (c >= 0x20 && c <= 0x7E) {
            out.push_back(static_cast<char>(c));
        } else if (c == '\t') {
            out.push_back(' ');
        } else {
            out.push_back('.');
        }
    }
    return out;
}

uint16_t get_be16(const uint8_t* p) {
    return static_cast<uint16_t>(
        (static_cast<uint16_t>(p[0]) << 8) | static_cast<uint16_t>(p[1]));
}

void put_be16(std::vector<uint8_t>& out, uint16_t value) {
    out.push_back(static_cast<uint8_t>((value >> 8) & 0xFF));
    out.push_back(static_cast<uint8_t>(value & 0xFF));
}

// ---------------------------------------------------------------------------
// TLV helpers.  On this project's wire format a TLV is:
//   u16 total_length (including 4-byte header), u16 param_id, value bytes.
// Example 20-byte challenge parameter: 00 18 00 00 <20 bytes>.
// The parser also accepts Apple's alternate [param][len][value] ordering for
// inbound diagnostic robustness.
// ---------------------------------------------------------------------------
struct Tlv {
    uint16_t param = 0;
    uint16_t declared_length = 0;
    std::vector<uint8_t> value;
};

bool parse_tlvs_length_major(const uint8_t* data, size_t len,
                             std::vector<Tlv>& out) {
    out.clear();
    size_t off = 0;
    while (off < len) {
        if (len - off < 4) return false;
        uint16_t total = get_be16(data + off);
        uint16_t param = get_be16(data + off + 2);
        if (total < 4 || static_cast<size_t>(total) > len - off) return false;
        Tlv tlv;
        tlv.param = param;
        tlv.declared_length = total;
        tlv.value.assign(data + off + 4, data + off + total);
        out.push_back(std::move(tlv));
        off += total;
    }
    return true;
}

bool parse_tlvs_param_major(const uint8_t* data, size_t len,
                            std::vector<Tlv>& out) {
    out.clear();
    size_t off = 0;
    while (off < len) {
        if (len - off < 4) return false;
        uint16_t param = get_be16(data + off);
        uint16_t vlen = get_be16(data + off + 2);
        if (static_cast<size_t>(vlen) > len - off - 4) return false;
        Tlv tlv;
        tlv.param = param;
        tlv.declared_length = static_cast<uint16_t>(vlen + 4);
        tlv.value.assign(data + off + 4, data + off + 4 + vlen);
        out.push_back(std::move(tlv));
        off += 4 + static_cast<size_t>(vlen);
    }
    return true;
}

bool parse_tlvs(const uint8_t* data, size_t len, std::vector<Tlv>& out,
                bool* used_length_major = nullptr) {
    out.clear();
    if (len == 0) {
        if (used_length_major != nullptr) *used_length_major = true;
        return true;
    }
    std::vector<Tlv> tmp;
    if (parse_tlvs_length_major(data, len, tmp)) {
        out = std::move(tmp);
        if (used_length_major != nullptr) *used_length_major = true;
        return true;
    }
    if (parse_tlvs_param_major(data, len, tmp)) {
        out = std::move(tmp);
        if (used_length_major != nullptr) *used_length_major = false;
        return true;
    }
    return false;
}

// Split a NUL-separated string list (used by 0x4301 wired IPv6 group when it
// is not itself TLV-encoded).  Empty entries are dropped.
std::vector<std::string> split_nul_strings(const std::vector<uint8_t>& v) {
    std::vector<std::string> out;
    std::string cur;
    for (uint8_t c : v) {
        if (c == 0) {
            if (!cur.empty()) out.push_back(cur);
            cur.clear();
        } else {
            cur.push_back(static_cast<char>(c));
        }
    }
    if (!cur.empty()) out.push_back(cur);
    return out;
}

void add_tlv(std::vector<uint8_t>& out, uint16_t param,
             const uint8_t* value, size_t value_len) {
    if (value_len > 0xFFFB) return;
    put_be16(out, static_cast<uint16_t>(4 + value_len));
    put_be16(out, param);
    if (value_len != 0 && value != nullptr) {
        out.insert(out.end(), value, value + value_len);
    }
}

void add_tlv_text(std::vector<uint8_t>& out, uint16_t param,
                  const char* text, bool include_nul = true) {
    if (text == nullptr) return;
    size_t len = strlen(text);
    if (include_nul) ++len;
    add_tlv(out, param, reinterpret_cast<const uint8_t*>(text), len);
}

const char* identification_param_name(uint16_t param) {
    switch (param) {
        case 0: return "Name";
        case 1: return "Model";
        case 2: return "Manufacturer";
        case 3: return "SerialNumber";
        case 4: return "VehicleName";
        case 5: return "VehicleModel";
        case 6: return "SupportedMessages";
        case 7: return "SupportedMessagesExt";
        default: return "Unknown";
    }
}

void log_tlv_list(const char* tag, const uint8_t* body, size_t body_len,
                  const std::vector<Tlv>& tlvs, bool length_major) {
    (void)body;
    (void)body_len;
    iap2_log("%s TLV count=%zu format=%s", tag, tlvs.size(),
             length_major ? "length-major" : "param-major");
    for (size_t i = 0; i < tlvs.size(); ++i) {
        const Tlv& t = tlvs[i];
        iap2_log("%s tlv[%zu] param=0x%04X (%s) total_len=%u value_len=%zu "
                 "text=\"%s\" hex=[%s]",
                 tag, i, t.param, identification_param_name(t.param),
                 t.declared_length, t.value.size(),
                 safe_text(t.value.data(), t.value.size()).c_str(),
                 hex_string(t.value.data(), t.value.size(), 48).c_str());
        if ((t.param == 6 || t.param == 7) && (t.value.size() % 2 == 0) &&
            !t.value.empty()) {
            std::string ids;
            for (size_t j = 0; j + 1 < t.value.size(); j += 2) {
                if (!ids.empty()) ids += ",";
                char buf[16];
                snprintf(buf, sizeof(buf), "0x%04X", get_be16(&t.value[j]));
                ids += buf;
            }
            iap2_log("%s supported messages (param %u): %s", tag, t.param,
                     ids.c_str());
        }
    }
}

bool parse_der_sequence_length(const uint8_t* data, size_t len,
                               size_t& header_len, size_t& content_len) {
    if (len < 2 || data[0] != 0x30) return false;
    uint8_t b = data[1];
    if ((b & 0x80) == 0) {
        header_len = 2;
        content_len = b;
        return true;
    }
    size_t num = static_cast<size_t>(b & 0x7F);
    if (num == 0 || num > 4 || len < 2 + num) return false;
    size_t value = 0;
    for (size_t i = 0; i < num; ++i) {
        value = (value << 8) | data[2 + i];
    }
    header_len = 2 + num;
    content_len = value;
    return true;
}

void fill_random_bytes(uint8_t* out, size_t len) {
    if (len == 0 || out == nullptr) return;
    int fd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        size_t got = 0;
        while (got < len) {
            ssize_t n = read(fd, out + got, len - got);
            if (n > 0) {
                got += static_cast<size_t>(n);
            } else if (n < 0 && errno == EINTR) {
                continue;
            } else {
                break;
            }
        }
        ::close(fd);
        if (got == len) return;
    }
    static uint64_t state =
        static_cast<uint64_t>(time(nullptr)) ^
        (static_cast<uint64_t>(getpid()) << 32) ^ 0x9E3779B97F4A7C15ULL;
    for (size_t i = 0; i < len; ++i) {
        state ^= state << 13;
        state ^= state >> 7;
        state ^= state << 17;
        out[i] = static_cast<uint8_t>(state >> 24);
    }
}

// ---------------------------------------------------------------------------
// iAP2 Link framing
// ---------------------------------------------------------------------------
struct LinkFrame {
    uint8_t control = 0;
    uint8_t seq = 0;
    uint8_t ack = 0;
    uint8_t session = 0;
    std::vector<uint8_t> payload;
};

bool decode_link_frame(const uint8_t* frame, size_t len, LinkFrame& out) {
    if (len < 9 || frame[0] != 0xFF || frame[1] != 0x5A) return false;
    uint16_t flen = get_be16(frame + 2);
    if (flen < 9 || flen != len) return false;
    uint8_t sum = 0;
    for (size_t i = 0; i < 8; ++i) sum = static_cast<uint8_t>(sum + frame[i]);
    if (static_cast<uint8_t>(sum + frame[8]) != 0) return false;

    out.control = frame[4];
    out.seq = frame[5];
    out.ack = frame[6];
    out.session = frame[7];
    out.payload.clear();
    if (len > 9) {
        if (len < 10) return false;
        size_t payload_len = len - 10;
        uint8_t psum = 0;
        for (size_t i = 0; i < payload_len; ++i) {
            psum = static_cast<uint8_t>(psum + frame[9 + i]);
        }
        if (static_cast<uint8_t>(psum + frame[len - 1]) != 0) return false;
        out.payload.assign(frame + 9, frame + 9 + payload_len);
    }
    return true;
}

std::vector<uint8_t> build_link_frame(uint8_t control, uint8_t seq,
                                      uint8_t ack, uint8_t session,
                                      const uint8_t* payload,
                                      size_t payload_len) {
    size_t total = 9 + (payload_len > 0 ? payload_len + 1 : 0);
    if (total > 0xFFFF) total = 9;
    std::vector<uint8_t> frame(total, 0);
    frame[0] = 0xFF;
    frame[1] = 0x5A;
    uint16_t flen = static_cast<uint16_t>(total);
    frame[2] = static_cast<uint8_t>((flen >> 8) & 0xFF);
    frame[3] = static_cast<uint8_t>(flen & 0xFF);
    frame[4] = control;
    frame[5] = seq;
    frame[6] = ack;
    frame[7] = session;
    uint8_t hsum = 0;
    for (size_t i = 0; i < 8; ++i) {
        hsum = static_cast<uint8_t>(hsum + frame[i]);
    }
    frame[8] = static_cast<uint8_t>(0u - hsum);
    if (payload_len > 0 && payload != nullptr && total == 9 + payload_len + 1) {
        memcpy(frame.data() + 9, payload, payload_len);
        uint8_t psum = 0;
        for (size_t i = 0; i < payload_len; ++i) {
            psum = static_cast<uint8_t>(psum + payload[i]);
        }
        frame[9 + payload_len] = static_cast<uint8_t>(0u - psum);
    }
    return frame;
}

std::vector<uint8_t> build_csm(uint16_t msg_id,
                               const std::vector<uint8_t>& body) {
    size_t total = 6 + body.size();
    if (total > 0xFFFF) total = 6;
    std::vector<uint8_t> out;
    out.reserve(total);
    out.push_back(0x40);
    out.push_back(0x40);
    put_be16(out, static_cast<uint16_t>(total));
    put_be16(out, msg_id);
    if (total > 6) out.insert(out.end(), body.begin(), body.end());
    return out;
}

struct SessionDesc {
    uint8_t id = 0;
    uint8_t type = 0;
    uint8_t version = 0;
};

std::vector<uint8_t> build_syn_payload(const std::vector<SessionDesc>& sessions) {
    std::vector<uint8_t> p;
    p.push_back(0x01);        // version
    p.push_back(0x04);        // maxOutstanding
    p.push_back(0x08);        // maxPacketLen hi (2048)
    p.push_back(0x00);        // maxPacketLen lo
    p.push_back(0x07);        // retransmitTimeout hi (2000)
    p.push_back(0xD0);        // retransmitTimeout lo
    p.push_back(0x00);        // cumAckTimeout hi (110)
    p.push_back(0x6E);        // cumAckTimeout lo
    p.push_back(0x03);        // maxRetransmissions
    p.push_back(0x02);        // maxCumAck
    for (const SessionDesc& s : sessions) {
        p.push_back(s.id);
        p.push_back(s.type);
        p.push_back(s.version);
    }
    return p;
}

// DiPlay WIRED_LINK_CONFIG localSynchronization payload:
// maxOutgoing=4, maxLength=65535, zero-ack (timeouts/retrans/maxAck all 0),
// sessions: Control(10, kind=0, ver=2), EA(11, kind=2, ver=1),
// FileTransfer(12, kind=1, ver=2).
std::vector<uint8_t> build_wired_syn_payload() {
    std::vector<uint8_t> p = {
        0x01, 0x04, 0xFF, 0xFF, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x0A, 0x00, 0x02, 0x0B, 0x02, 0x01, 0x0C, 0x01, 0x02};
    return p;
}

// Active-SYN variants for the wired initiator.  The Toyota Allion (Desay
// apple_eap_desay) never answered the DiPlay-derived zero-ack SYN, so the
// initiator cycles through the plausible iPhone/Apple-device SYNs until one
// gets a reply.  Each variant gets 2.5 s (a few 500 ms retransmits) before
// the next one is tried; the cycle repeats while NEGOTIATING.
struct SynVariant {
    const char* name;
    uint8_t control;
    uint8_t seq;
    uint8_t control_session;
    uint8_t ea_session;
    std::vector<uint8_t> payload;
};

const std::vector<SynVariant>& syn_variants() {
    static const std::vector<SynVariant> variants = [] {
        auto mk = [](const char* name, uint8_t control, uint8_t seq,
                     uint8_t cs, uint8_t es,
                     std::vector<uint8_t> payload) {
            SynVariant v;
            v.name = name;
            v.control = control;
            v.seq = seq;
            v.control_session = cs;
            v.ea_session = es;
            v.payload = std::move(payload);
            return v;
        };
        std::vector<SynVariant> out;
        // Apple device (accessoryd) defaults: maxOutgoing=4, maxLength=2048,
        // rto=2000, ackTimeout=110, maxRetrans=3, maxAck=2, sessions {1:0:1,2:2:1}.
        const std::vector<uint8_t> iphone_default = {
            0x01, 0x04, 0x08, 0x00, 0x07, 0xD0, 0x00, 0x6E,
            0x03, 0x02, 0x01, 0x00, 0x01, 0x02, 0x02, 0x01};
        out.push_back(mk("iphone-default", 0x80, 1, 1, 2, iphone_default));
        out.push_back(mk("iphone-default-synack", 0xC0, 1, 1, 2,
                         iphone_default));
        // What the Rust accessoryd port emits as SYN|ACK: maxOutgoing=0x7F,
        // maxLength=0xFFFF, rto=3000, ackTimeout=1500, maxRetrans=1, maxAck=0,
        // sessions {10:0:1}.
        const std::vector<uint8_t> accd_default = {
            0x01, 0x7F, 0xFF, 0xFF, 0x0B, 0xB8, 0x05, 0xDC,
            0x01, 0x00, 0x0A, 0x00, 0x01};
        out.push_back(mk("accd-default", 0x80, 70, 10, 11, accd_default));
        out.push_back(mk("accd-default-synack", 0xC0, 70, 10, 11,
                         accd_default));
        // DiPlay WIRED_LINK_CONFIG: zero-ack, maxLength=0xFFFF, control v2,
        // sessions {10:0:2,11:2:1,12:1:2}.
        const std::vector<uint8_t> diplay_wired = build_wired_syn_payload();
        out.push_back(mk("diplay-wired-zeroack", 0x80, 99, 10, 11,
                         diplay_wired));
        out.push_back(mk("diplay-wired-zeroack-synack", 0xC0, 99, 10, 11,
                         diplay_wired));
        // Apple defaults with maxLength=0xFFFF.
        const std::vector<uint8_t> iphone_maxlen = {
            0x01, 0x04, 0xFF, 0xFF, 0x07, 0xD0, 0x00, 0x6E,
            0x03, 0x02, 0x01, 0x00, 0x01, 0x02, 0x02, 0x01};
        out.push_back(mk("iphone-default-maxlen", 0x80, 1, 1, 2,
                         iphone_maxlen));
        out.push_back(mk("iphone-default-maxlen-synack", 0xC0, 1, 1, 2,
                         iphone_maxlen));
        return out;
    }();
    return variants;
}

bool parse_syn_sessions(const std::vector<uint8_t>& payload,
                        std::vector<SessionDesc>& sessions) {
    sessions.clear();
    if (payload.size() < 10) return false;
    size_t off = 10;
    while (off + 3 <= payload.size()) {
        SessionDesc s;
        s.id = payload[off];
        s.type = payload[off + 1];
        s.version = payload[off + 2];
        sessions.push_back(s);
        off += 3;
    }
    return !sessions.empty();
}

// ---------------------------------------------------------------------------
// Session endpoint state file
// ---------------------------------------------------------------------------
std::string parent_directory(const std::string& path) {
    size_t pos = path.find_last_of('/');
    if (pos == std::string::npos) return std::string();
    if (pos == 0) return "/";
    return path.substr(0, pos);
}

bool ensure_directory_exists(const std::string& dir) {
    if (dir.empty() || dir == "/") return true;
    struct stat st;
    if (stat(dir.c_str(), &st) == 0) return S_ISDIR(st.st_mode);
    size_t pos = 0;
    while (pos < dir.size()) {
        size_t slash = dir.find('/', pos + 1);
        std::string piece = (slash == std::string::npos)
                                ? dir
                                : dir.substr(0, slash);
        if (!piece.empty()) {
            if (mkdir(piece.c_str(), 0775) != 0 && errno != EEXIST) {
                return false;
            }
        }
        if (slash == std::string::npos) break;
        pos = slash;
    }
    return true;
}

bool write_session_endpoint_file(const std::string& path, uint16_t msg_id,
                                 const uint8_t* body, size_t body_len,
                                 std::vector<Tlv>* parsed_out = nullptr,
                                 const std::string& extra_lines = std::string()) {
    std::vector<Tlv> tlvs;
    bool length_major = true;
    bool tlv_ok = parse_tlvs(body, body_len, tlvs, &length_major);
    if (!tlv_ok) {
        tlvs.clear();
    }
    if (parsed_out != nullptr) *parsed_out = tlvs;

    std::string dir = parent_directory(path);
    if (!ensure_directory_exists(dir)) {
        iap2_log("session file: cannot create directory %s: %s",
                 dir.c_str(), strerror(errno));
        return false;
    }

    std::string content;
    content.reserve(512 + body_len * 3);
    char line[512];
    snprintf(line, sizeof(line), "msg_id=0x%04X\n", msg_id);
    content += line;
    snprintf(line, sizeof(line), "raw_len=%zu\n", body_len);
    content += line;
    content += "raw_hex=" + hex_string(body, body_len, 512) + "\n";
    snprintf(line, sizeof(line), "tlv_parse=%s\n",
             tlv_ok ? (length_major ? "length-major" : "param-major")
                    : "failed");
    content += line;
    snprintf(line, sizeof(line), "tlv_count=%zu\n", tlvs.size());
    content += line;
    for (size_t i = 0; i < tlvs.size(); ++i) {
        const Tlv& t = tlvs[i];
        snprintf(line, sizeof(line),
                 "tlv[%zu].param=0x%04X\ntlv[%zu].length=%u\n"
                 "tlv[%zu].value_len=%zu\n",
                 i, t.param, i, t.declared_length, i, t.value.size());
        content += line;
        content += "tlv[" + std::to_string(i) + "].hex=" +
                   hex_string(t.value.data(), t.value.size(), 512) + "\n";
        content += "tlv[" + std::to_string(i) + "].text=" +
                   safe_text(t.value.data(), t.value.size(), 256) + "\n";
    }
    if (!extra_lines.empty()) {
        content += extra_lines;
    }

    std::string tmp = path + ".tmp." + std::to_string(static_cast<long>(getpid()));
    int fd = open(tmp.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) {
        iap2_log("session file: open(%s) failed: %s", tmp.c_str(),
                 strerror(errno));
        return false;
    }
    const char* p = content.data();
    size_t left = content.size();
    bool ok = true;
    while (left > 0) {
        ssize_t n = write(fd, p, left);
        if (n > 0) {
            p += n;
            left -= static_cast<size_t>(n);
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else {
            ok = false;
            break;
        }
    }
    int saved = errno;
    ::close(fd);
    if (!ok) {
        unlink(tmp.c_str());
        iap2_log("session file: write(%s) failed: %s", tmp.c_str(),
                 strerror(saved));
        return false;
    }
    if (rename(tmp.c_str(), path.c_str()) != 0) {
        iap2_log("session file: rename(%s -> %s) failed: %s", tmp.c_str(),
                 path.c_str(), strerror(errno));
        unlink(tmp.c_str());
        return false;
    }
    iap2_log("session file written: %s (%zu bytes, msg=0x%04X, tlvs=%zu)",
             path.c_str(), content.size(), msg_id, tlvs.size());
    return true;
}

// ---------------------------------------------------------------------------
// Built-in iAP2 Link + CSM state machine
// ---------------------------------------------------------------------------
class BuiltinCore {
public:
    using WriteFn = std::function<bool(const uint8_t*, size_t)>;

    BuiltinCore(WriteFn write, bool observer_only, std::string session_path)
        : write_(std::move(write)),
          observer_only_(observer_only),
          session_path_(std::move(session_path)) {
        wired_initiator_ = !observer_only_;
    }

    void set_session_path(const std::string& path) { session_path_ = path; }
    void set_wired_initiator(bool enabled) { wired_initiator_ = enabled; }

    void build_active_syn_variant() {
        const auto& vs = syn_variants();
        const SynVariant& v = vs[syn_variant_ % vs.size()];
        syn_payload_cache_ = v.payload;
        syn_seq_ = v.seq;
        own_seq_ = static_cast<uint8_t>(v.seq + 1);
        last_tx_seq_ = v.seq;
        control_session_id_ = v.control_session;
        ea_session_id_ = v.ea_session;
        syn_frame_cache_ = build_link_frame(
            v.control, v.seq, 0, 0, syn_payload_cache_.data(),
            syn_payload_cache_.size());
        iap2_log("[LINK] active SYN variant %u/%zu '%s' control=0x%02X seq=%u "
                 "sessions={%u:ctrl,%u:EA} len=%zu hex=[%s]",
                 syn_variant_ % vs.size() + 1, vs.size(), v.name, v.control,
                 v.seq, v.control_session, v.ea_session,
                 syn_frame_cache_.size(),
                 hex_string(syn_frame_cache_.data(),
                            syn_frame_cache_.size(), 80).c_str());
    }

    void start() {
        if (started_) return;
        started_ = true;
        iap2_log("[LINK] opening transport: sending iAP2 DETECT "
                 "FF 55 02 00 EE 10");
        send_raw(IAP2_DETECT, sizeof(IAP2_DETECT), "DETECT");
        if (wired_initiator_ && !observer_only_) {
            syn_sent_ = true;
            syn_variant_ = 0;
            build_active_syn_variant();
            iap2_log("[LINK TX] SYN(active) control=0x%02X seq=%u ack=0 "
                     "len=%zu hex=[%s]",
                     syn_frame_cache_[4], syn_seq_, syn_frame_cache_.size(),
                     hex_string(syn_frame_cache_.data(),
                                syn_frame_cache_.size(), 80).c_str());
            send_raw(syn_frame_cache_.data(), syn_frame_cache_.size(),
                     "SYN(active)");
            last_syn_sent_at_ = std::chrono::steady_clock::now();
            syn_variant_started_at_ = last_syn_sent_at_;
            last_detect_sent_at_ = last_syn_sent_at_;
            syn_retransmit_due_at_ =
                last_syn_sent_at_ + std::chrono::milliseconds(500);
        }
    }

    void feed(const uint8_t* data, size_t len) {
        if (data == nullptr || len == 0) return;
        rx_stream_.insert(rx_stream_.end(), data, data + len);
        process_rx_stream();
    }

    void tick() {
        auto now = std::chrono::steady_clock::now();
        if (awaiting_synack_ack_ && !link_normal_ && !observer_only_) {
            if (now - synack_sent_at_ >= std::chrono::milliseconds(250)) {
                awaiting_synack_ack_ = false;
                link_normal_ = true;
                iap2_log("[LINK] no pure ACK after SYN|ACK seq=%u within 250ms "
                         "-> promoting to link NORMAL",
                         synack_seq_);
                maybe_start_identification();
            }
        }
        if (link_normal_ && identification_sent_ && !got_any_csm_rx_ &&
            !aa00_fallback_sent_ && !observer_only_) {
            if (now - ident_sent_at_ >= std::chrono::milliseconds(800)) {
                aa00_fallback_sent_ = true;
                iap2_log("[AUTH] no CSM reply 800ms after 0x1D00 -> sending "
                         "0xAA00 RequestAuthenticationCertificate (auth-first "
                         "iAP2 order)");
                send_csm(0xAA00, {});
            }
        }
        if (wired_initiator_ && started_ && !link_normal_ &&
            !awaiting_synack_ack_ && !observer_only_ &&
            !syn_frame_cache_.empty()) {
            // Real iPhone-side link keepalive: repeat the 6-byte DETECT while
            // still negotiating (harmless for accessories that ignore it).
            if (now - last_detect_sent_at_ >= std::chrono::milliseconds(2000)) {
                last_detect_sent_at_ = now;
                send_raw(IAP2_DETECT, sizeof(IAP2_DETECT), "DETECT-retry");
            }
            if (now >= syn_retransmit_due_at_) {
                if (now - syn_variant_started_at_ >=
                    std::chrono::milliseconds(2500)) {
                    // Try the next SYN variant (different payload / control /
                    // seq / session table).
                    ++syn_variant_;
                    build_active_syn_variant();
                    send_raw(syn_frame_cache_.data(), syn_frame_cache_.size(),
                             "SYN(active)");
                    syn_variant_started_at_ = now;
                    syn_retransmit_due_at_ =
                        now + std::chrono::milliseconds(500);
                } else {
                    ++syn_retry_count_;
                    if (syn_retry_count_ <= 10 ||
                        (syn_retry_count_ % 10) == 0) {
                        iap2_log("[LINK] SYN retransmit attempt=%u (still "
                                 "NEGOTIATING, no peer SYN yet)",
                                 syn_retry_count_);
                    }
                    send_raw(syn_frame_cache_.data(),
                             syn_frame_cache_.size(), "SYN-retry");
                    syn_retransmit_due_at_ =
                        now + std::chrono::milliseconds(500);
                }
            }
        }
        if (!awaiting_aa03_) return;
        if (current_challenge_len_ != 20 || fallback_sent_) return;
        long long elapsed_ms =
            std::chrono::duration_cast<std::chrono::milliseconds>(
                now - challenge_sent_at_)
                .count();
        if (elapsed_ms >= 3000) {
            iap2_log("[AUTH] no 0xAA03 within %lld ms after 20-byte "
                     "challenge: fallback to 32-byte challenge",
                     elapsed_ms);
            send_aa02_challenge(32, "3s timeout fallback");
        }
    }

    bool link_ready() const { return link_normal_; }
    bool identification_started() const { return identification_sent_; }
    bool authenticated() const { return authenticated_; }
    bool reached_aa05() const { return reached_aa05_; }
    bool reached_4300() const { return reached_4300_; }
    bool session_started() const { return session_started_; }
    bool observer_only() const { return observer_only_; }
    int control_session_id() const { return control_session_id_; }
    int ea_session_id() const { return ea_session_id_; }

private:
    bool send_raw(const uint8_t* data, size_t len, const char* what) {
        if (observer_only_ || !write_) return false;
        bool ok = write_(data, len);
        if (!ok) {
            iap2_log("[TX] %s write failed (%zu bytes)", what, len);
        }
        return ok;
    }

    void send_link(uint8_t control, uint8_t session, const uint8_t* payload,
                   size_t payload_len, const char* what) {
        if (observer_only_ || !write_) return;
        uint8_t seq = last_tx_seq_;
        if ((control & 0x80) != 0 || payload_len > 0) {
            seq = own_seq_++;
            last_tx_seq_ = seq;
        }
        std::vector<uint8_t> frame =
            build_link_frame(control, seq, peer_seq_, session, payload,
                             payload_len);
        iap2_log("[LINK TX] %s control=0x%02X seq=%u ack=%u session=%u "
                 "last_rx=%u len=%zu hex=[%s]",
                 what, control, seq, peer_seq_, session, last_rx_seq_,
                 frame.size(),
                 hex_string(frame.data(), frame.size(), 64).c_str());
        send_raw(frame.data(), frame.size(), what);
    }

    void send_pure_ack() {
        // Explicit 9-byte pure ACK: FF 5A 00 09 40 <last_tx_seq> <peer_seq> 00 chk
        send_link(0x40, 0, nullptr, 0, "pure ACK");
    }

    void send_syn() {
        if (syn_sent_) return;
        syn_sent_ = true;
        std::vector<uint8_t> payload = build_wired_syn_payload();
        send_link(0x80, 0, payload.data(), payload.size(), "SYN");
    }

    void send_syn_ack(const std::vector<uint8_t>& adopted_payload) {
        std::vector<uint8_t> payload = adopted_payload;
        if (payload.size() < 10) {
            std::vector<SessionDesc> def_sessions = {
                {1, 0x00, 0x01},
                {2, 0x02, 0x01},
            };
            payload = build_syn_payload(def_sessions);
        }
        // SYN|ACK control = 0x80 | 0x40 = 0xC0, ack = peer SYN seq.
        send_link(0xC0, 0, payload.data(), payload.size(), "SYN|ACK");
    }

    void handle_detect() {
        iap2_log("[LINK RX] iAP2 DETECT FF 55 02 00 EE 10");
        if (observer_only_) return;
        send_raw(IAP2_DETECT, sizeof(IAP2_DETECT), "DETECT echo");
        // Do NOT immediately send an unsolicited SYN here: real CarPlay
        // accessories (e.g. Toyota/Desay 2b37:9e8e) send their own SYN within
        // 2ms after seeing our DETECT echo; sending our own SYN right here
        // causes a dual-SYN collision with mismatched session tables.
    }

    void process_rx_stream() {
        for (;;) {
            if (rx_stream_.empty()) return;

            // Detect marker (6 bytes).
            if (rx_stream_.size() >= 6 &&
                memcmp(rx_stream_.data(), IAP2_DETECT, 6) == 0) {
                rx_stream_.erase(rx_stream_.begin(), rx_stream_.begin() + 6);
                handle_detect();
                continue;
            }
            if (rx_stream_.size() < 6 &&
                memcmp(rx_stream_.data(), IAP2_DETECT, rx_stream_.size()) == 0) {
                return;  // partial DETECT prefix
            }

            // iAP2 Link frame (FF 5A ...).
            if (rx_stream_[0] == 0xFF && rx_stream_[1] == 0x5A) {
                if (rx_stream_.size() < 4) return;
                uint16_t flen = get_be16(rx_stream_.data() + 2);
                if (flen < 9) {
                    iap2_log("[LINK RX] invalid length %u, resyncing", flen);
                    rx_stream_.erase(rx_stream_.begin());
                    continue;
                }
                if (rx_stream_.size() < flen) return;
                std::vector<uint8_t> raw(rx_stream_.begin(),
                                         rx_stream_.begin() + flen);
                rx_stream_.erase(rx_stream_.begin(),
                                 rx_stream_.begin() + flen);
                handle_link_raw(raw.data(), raw.size());
                continue;
            }

            // Tolerate a raw CSM frame without Link wrapper for diagnostics.
            if (rx_stream_[0] == 0x40 && rx_stream_.size() >= 2 &&
                rx_stream_[1] == 0x40) {
                if (rx_stream_.size() < 4) return;
                uint16_t total = get_be16(rx_stream_.data() + 2);
                if (total < 4 || total > 65535) {
                    rx_stream_.erase(rx_stream_.begin());
                    continue;
                }
                if (rx_stream_.size() < total) return;
                csm_rx_.insert(csm_rx_.end(), rx_stream_.begin(),
                               rx_stream_.begin() + total);
                rx_stream_.erase(rx_stream_.begin(),
                                 rx_stream_.begin() + total);
                process_csm_buffer();
                continue;
            }

            // Resync one byte.
            rx_stream_.erase(rx_stream_.begin());
        }
    }

    void handle_link_raw(const uint8_t* raw, size_t len) {
        LinkFrame frame;
        if (!decode_link_frame(raw, len, frame)) {
            iap2_log("[LINK RX] dropping invalid frame len=%zu hex=[%s]", len,
                     hex_string(raw, std::min<size_t>(len, 48), 48).c_str());
            return;
        }
        iap2_log("[LINK RX] control=0x%02X seq=%u ack=%u session=%u "
                 "payload_len=%zu",
                 frame.control, frame.seq, frame.ack, frame.session,
                 frame.payload.size());
        if (!frame.payload.empty()) {
            iap2_log("[LINK RX] payload hex=[%s]",
                     hex_string(frame.payload.data(), frame.payload.size(), 96)
                         .c_str());
        }

        if ((frame.control & 0x80) != 0) {  // SYN or SYN|ACK
            peer_seq_ = frame.seq;
            last_rx_seq_ = frame.seq;
            if (frame.payload.size() >= 4) {
                peer_max_length_ = get_be16(frame.payload.data() + 2);
            }
            std::vector<SessionDesc> sessions;
            if (!frame.payload.empty()) {
                if (parse_syn_sessions(frame.payload, sessions)) {
                    sessions_ = sessions;
                    bool found_control = false;
                    bool found_ea = false;
                    for (const SessionDesc& s : sessions_) {
                        if (!found_control && s.type == 0x00) {
                            control_session_id_ = s.id;
                            found_control = true;
                        }
                        if (!found_ea && s.type == 0x02) {
                            ea_session_id_ = s.id;
                            found_ea = true;
                        }
                    }
                    if (!found_control && !sessions_.empty()) {
                        control_session_id_ = sessions_[0].id;
                    }
                    if (!found_ea && sessions_.size() >= 2) {
                        ea_session_id_ = sessions_[1].id;
                    }
                    std::string table;
                    for (const SessionDesc& s : sessions_) {
                        if (!table.empty()) table += ", ";
                        char buf[64];
                        snprintf(buf, sizeof(buf), "{id=%u,type=0x%02X,ver=%u}",
                                 s.id, s.type, s.version);
                        table += buf;
                    }
                    iap2_log("[LINK] adopted peer SYN session table: [%s], "
                             "control_session=%d ea_session=%d",
                             table.c_str(), control_session_id_, ea_session_id_);
                } else {
                    iap2_log("[LINK] SYN payload shorter than 10-byte link "
                             "params (len=%zu); keeping existing session table",
                             frame.payload.size());
                }
            }

            if ((frame.control & 0x40) == 0) {
                iap2_log("[LINK] peer SYN -> sending SYN|ACK (control=0xC0 "
                         "ack=%u)", frame.seq);
                // Reset link/identification state cleanly in case the peer
                // restarted negotiation with a new SYN.
                link_normal_ = false;
                identification_sent_ = false;
                got_any_csm_rx_ = false;
                aa00_fallback_sent_ = false;
                send_syn_ack(frame.payload);
                if (observer_only_) {
                    link_normal_ = true;
                    maybe_start_identification();
                } else {
                    // Wait for the accessory's pure ACK confirming our SYN|ACK
                    // (real car sends it within ~1ms); tick() also promotes to
                    // NORMAL after 250ms if a peer omits the pure ACK.
                    awaiting_synack_ack_ = true;
                    synack_seq_ = last_tx_seq_;
                    synack_sent_at_ = std::chrono::steady_clock::now();
                }
            } else {
                iap2_log("[LINK] peer SYN|ACK received (ack=%u) -> sending "
                         "pure ACK", frame.ack);
                awaiting_synack_ack_ = false;
                send_pure_ack();
                link_normal_ = true;
                maybe_start_identification();
            }
            return;
        }

        peer_seq_ = frame.seq;
        last_rx_seq_ = frame.seq;

        if (frame.payload.empty()) {
            if ((frame.control & 0x40) != 0) {
                iap2_log("[LINK RX] pure ACK (ack=%u)", frame.ack);
            }
            if (awaiting_synack_ack_ && !link_normal_ &&
                frame.ack == synack_seq_) {
                awaiting_synack_ack_ = false;
                link_normal_ = true;
                iap2_log("[LINK] peer ACKed our SYN|ACK seq=%u -> link "
                         "NORMAL, sending 0x1D00",
                         synack_seq_);
                maybe_start_identification();
                return;
            }
            // Peer acknowledged our active SYN without sending its own SYN.
            // DiPlay-style accessories answer a peer SYN with a pure ACK and
            // wait for an ACK-bit frame of ours; without this transition both
            // ends would wait forever.  A pure ACK that acks our SYN proves the
            // peer synchronized with our session table.
            if (!link_normal_ && syn_sent_ && !syn_acked_ &&
                frame.ack == syn_seq_) {
                syn_acked_ = true;
                link_normal_ = true;
                iap2_log("[LINK] peer ACKed our active SYN seq=%u -> link "
                         "NORMAL, sending 0x1D00",
                         syn_seq_);
                maybe_start_identification();
            }
            return;
        }

        // Data frame carrying CSM bytes: ACK immediately, then reassemble.
        if (awaiting_synack_ack_ && !link_normal_) {
            awaiting_synack_ack_ = false;
            link_normal_ = true;
        }
        send_pure_ack();
        csm_rx_.insert(csm_rx_.end(), frame.payload.begin(),
                       frame.payload.end());
        process_csm_buffer();
    }

    void maybe_start_identification() {
        if (!link_normal_ || identification_sent_) return;
        identification_sent_ = true;
        ident_sent_at_ = std::chrono::steady_clock::now();
        iap2_log("[CSM] link NORMAL (control session %d): sending "
                 "0x1D00 StartIdentification",
                 control_session_id_);
        send_csm(0x1D00, {});
    }

    void process_csm_buffer() {
        for (;;) {
            if (csm_rx_.size() < 4) return;
            if (csm_rx_[0] != 0x40 || csm_rx_[1] != 0x40) {
                csm_rx_.erase(csm_rx_.begin());
                continue;
            }
            uint16_t total = get_be16(csm_rx_.data() + 2);
            if (total < 6) {
                iap2_log("[CSM RX] invalid CSM length %u; resyncing", total);
                csm_rx_.erase(csm_rx_.begin(), csm_rx_.begin() + 4);
                continue;
            }
            if (csm_rx_.size() < total) return;
            std::vector<uint8_t> msg(csm_rx_.begin(),
                                     csm_rx_.begin() + total);
            csm_rx_.erase(csm_rx_.begin(), csm_rx_.begin() + total);
            uint16_t msg_id = get_be16(msg.data() + 4);
            std::vector<uint8_t> body(msg.begin() + 6, msg.end());
            handle_csm(msg_id, body);
        }
    }

    void send_csm(uint16_t msg_id, const std::vector<uint8_t>& body) {
        if (observer_only_ || !write_) {
            if (observer_only_) {
                iap2_log("[OBS CSM TX] id=0x%04X body_len=%zu "
                         "(observer suppresses TX)",
                         msg_id, body.size());
            }
            return;
        }
        std::vector<uint8_t> csm = build_csm(msg_id, body);
        iap2_log("[CSM TX] id=0x%04X total_len=%zu body_len=%zu "
                 "control_session=%d hex=[%s]",
                 msg_id, csm.size(), body.size(), control_session_id_,
                 hex_string(csm.data(), csm.size(), 80).c_str());
        size_t max_chunk = kMaxLinkPayload;
        if (peer_max_length_ > 10) {
            max_chunk = std::min(max_chunk,
                                 static_cast<size_t>(peer_max_length_ - 10));
        }
        if (max_chunk == 0) max_chunk = 1;
        size_t off = 0;
        while (off < csm.size()) {
            size_t chunk = std::min(max_chunk, csm.size() - off);
            send_link(0x40, static_cast<uint8_t>(control_session_id_),
                      csm.data() + off, chunk, "DATA");
            off += chunk;
        }
    }

    void send_aa02_challenge(int challenge_len, const char* reason) {
        if (challenge_len != 20 && challenge_len != 32) challenge_len = 20;
        std::vector<uint8_t> challenge(static_cast<size_t>(challenge_len));
        fill_random_bytes(challenge.data(), challenge.size());
        std::vector<uint8_t> body;
        put_be16(body, static_cast<uint16_t>(4 + challenge.size()));
        put_be16(body, 0x0000);  // Param 0
        body.insert(body.end(), challenge.begin(), challenge.end());

        current_challenge_len_ = challenge_len;
        challenge_sent_at_ = std::chrono::steady_clock::now();
        awaiting_aa03_ = true;
        fallback_sent_ = (challenge_len == 32);
        iap2_log("[AUTH] sending 0xAA02 RequestAuthenticationChallengeResponse "
                 "(%d bytes, %s) challenge=[%s]",
                 challenge_len, reason,
                 hex_string(challenge.data(), challenge.size(), 64).c_str());
        send_csm(0xAA02, body);
    }

    void send_carplay_availability_burst() {
        std::vector<uint8_t> body;
        add_tlv_text(body, 0, "iPhone", true);
        send_csm(0x4E09, body);

        body.clear();
        add_tlv_text(body, 0, "zh-CN", true);
        send_csm(0x4E0A, body);

        body.clear();
        add_tlv_text(body, 0, "E621E1F8-C36C-495A-93FC-0C247A3E6E5F", true);
        send_csm(0x4E0C, body);

        body.clear();
        // Exact PowerSourceUpdate payload: 00 04 00 06.
        put_be16(body, 0x0004);
        put_be16(body, 0x0006);
        send_csm(0xA100, body);

        body.clear();
        // 0x4300 CarPlayAvailability: wired group {WiredAvailable=1,
        // UsbIdentifier="USBHostTransport"}.  Real iPhones always carry the
        // wired group; an empty body risks the accessory never replying 0x4301.
        {
            std::vector<uint8_t> wired_group;
            const uint8_t available = 0x01;
            add_tlv(wired_group, 0, &available, 1);
            add_tlv_text(wired_group, 1, "USBHostTransport", true);
            add_tlv(body, 0, wired_group.data(), wired_group.size());
        }
        send_csm(0x4300, body);
        reached_4300_ = true;
        iap2_log("[CARPLAY] availability burst complete: 4E09/4E0A/4E0C/"
                 "A100/4300 sent");
    }

    void send_auth_success_burst() {
        reached_aa05_ = true;
        authenticated_ = true;
        awaiting_aa03_ = false;
        iap2_log("[AUTH] 0xAA03 AuthenticationResponse accepted "
                 "(single-direction pass) -> sending 0xAA05");
        send_csm(0xAA05, {});

        if (!got_1d01_) {
            // Accessory followed standard iAP2 auth-first order (AA00..AA05
            // before 1D00..1D02): send 0x1D00 now so it replies 0x1D01.
            iap2_log("[ID] auth completed before 0x1D01 -> sending 0x1D00 "
                     "StartIdentification");
            send_csm(0x1D00, {});
        } else {
            // Tight burst immediately after 0xAA05.
            send_carplay_availability_burst();
        }
    }

    void log_cert_info(const uint8_t* data, size_t len) {
        size_t header = 0;
        size_t content = 0;
        if (parse_der_sequence_length(data, len, header, content)) {
            iap2_log("[AUTH] certificate DER: SEQUENCE header=%zu "
                     "content_len=%zu total_declared=%zu actual=%zu "
                     "prefix=[%s]",
                     header, content, header + content, len,
                     hex_string(data, std::min<size_t>(len, 24), 24).c_str());
        } else {
            iap2_log("[AUTH] certificate bytes (%zu) do not start with a DER "
                     "SEQUENCE; prefix=[%s]",
                     len, hex_string(data, std::min<size_t>(len, 24), 24).c_str());
        }
    }

    void handle_csm(uint16_t msg_id, const std::vector<uint8_t>& body) {
        got_any_csm_rx_ = true;
        iap2_log("[CSM RX] id=0x%04X body_len=%zu body_hex=[%s]", msg_id,
                 body.size(), hex_string(body.data(), body.size(), 80).c_str());

        switch (msg_id) {
            case 0x1D01: {  // IdentificationInformation
                got_1d01_ = true;
                std::vector<Tlv> tlvs;
                bool len_major = true;
                if (parse_tlvs(body.data(), body.size(), tlvs, &len_major)) {
                    log_tlv_list("[ID]", body.data(), body.size(), tlvs,
                                 len_major);
                } else {
                    iap2_log("[ID] 0x1D01 TLV parse failed (len=%zu)",
                             body.size());
                }
                if (reached_aa05_) {
                    iap2_log("[ID] identification received (already "
                             "authenticated) -> sending 0x1D02 "
                             "IdentificationAccepted + CarPlay availability");
                    send_csm(0x1D02, {});
                    send_carplay_availability_burst();
                } else {
                    iap2_log("[ID] identification received -> sending 0x1D02 "
                             "IdentificationAccepted + 0xAA00 "
                             "RequestAuthenticationCertificate");
                    send_csm(0x1D02, {});
                    send_csm(0xAA00, {});
                }
                break;
            }
            case 0xAA06: {  // AuthenticationSerialNumber
                if (!body.empty()) {
                    std::vector<Tlv> tlvs;
                    bool len_major = true;
                    if (parse_tlvs(body.data(), body.size(), tlvs,
                                   &len_major)) {
                        log_tlv_list("[AUTH]", body.data(), body.size(), tlvs,
                                     len_major);
                    }
                }
                iap2_log("[AUTH] 0xAA06 AuthenticationSerialNumber received "
                         "-> re-sending 0xAA00");
                send_csm(0xAA00, {});
                break;
            }
            case 0xAA01: {  // AuthenticationCertificate
                std::vector<Tlv> tlvs;
                bool len_major = true;
                bool parsed =
                    parse_tlvs(body.data(), body.size(), tlvs, &len_major);
                const uint8_t* cert_ptr = body.data();
                size_t cert_len = body.size();
                if (parsed) {
                    log_tlv_list("[AUTH]", body.data(), body.size(), tlvs,
                                 len_major);
                    bool logged_cert = false;
                    for (const Tlv& t : tlvs) {
                        if (!t.value.empty()) {
                            cert_ptr = t.value.data();
                            cert_len = t.value.size();
                            log_cert_info(cert_ptr, cert_len);
                            logged_cert = true;
                            break;
                        }
                    }
                    if (!logged_cert && !body.empty()) {
                        iap2_log("[AUTH] 0xAA01 has no cert value in TLV");
                    }
                } else {
                    iap2_log("[AUTH] 0xAA01 TLV parse failed; treating body "
                             "as certificate DER");
                    log_cert_info(body.data(), body.size());
                }
                // Detect MFi 3.0 (PKCS#7 SignedData OID 1.2.840.113549.1.7.2 or
                // ECDSA prime256v1 OID 1.2.840.10045.3.1.7): CP 3.0 requires a
                // 32-byte SHA-256 challenge FIRST; sending 20 bytes aborts auth
                // on real MFi 3.0 head units (e.g. Toyota/Desay).
                auto contains_seq = [](const uint8_t* hay, size_t hlen,
                                       const uint8_t* ndl, size_t nlen) {
                    if (hlen < nlen) return false;
                    for (size_t i = 0; i + nlen <= hlen; ++i) {
                        if (memcmp(hay + i, ndl, nlen) == 0) return true;
                    }
                    return false;
                };
                static const uint8_t kOidPkcs7[] = {
                    0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x07, 0x02};
                static const uint8_t kOidP256[] = {
                    0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07};
                bool is_mfi3 =
                    contains_seq(cert_ptr, cert_len, kOidPkcs7,
                                 sizeof(kOidPkcs7)) ||
                    contains_seq(cert_ptr, cert_len, kOidP256,
                                 sizeof(kOidP256));
                int clen = is_mfi3 ? 32 : 20;
                iap2_log("[AUTH] 0xAA01 AuthenticationCertificate received "
                         "(MFi %s) -> sending 0xAA02 %d-byte challenge",
                         is_mfi3 ? "3.0/ECDSA" : "2.0/legacy", clen);
                send_aa02_challenge(clen, is_mfi3
                                              ? "MFi 3.0 cert -> 32B challenge"
                                              : "after AA01 certificate");
                break;
            }
            case 0xAA03: {  // AuthenticationResponse
                if (!reached_aa05_) {
                    iap2_log("[AUTH] 0xAA03 AuthenticationResponse received");
                    send_auth_success_burst();
                } else {
                    iap2_log("[AUTH] duplicate 0xAA03 ignored after AA05");
                }
                break;
            }
            case 0xAA04: {  // AuthenticationFailure / error
                iap2_log("[AUTH] 0xAA04 error/failure received -> retry with "
                         "32-byte challenge");
                if (!authenticated_) {
                    send_aa02_challenge(32, "AA04 fallback");
                }
                break;
            }
            case 0x4301: {  // CarPlayStartSession
                std::vector<Tlv> tlvs;
                bool len_major = true;
                bool parsed =
                    parse_tlvs(body.data(), body.size(), tlvs, &len_major);
                if (parsed) {
                    log_tlv_list("[CARPLAY 0x4301]", body.data(), body.size(),
                                 tlvs, len_major);
                } else {
                    iap2_log("[CARPLAY 0x4301] TLV parse failed (len=%zu)",
                             body.size());
                }
                // Wired endpoint fields (Apple CarPlayStartSession):
                //   param 0 group { param 0: wiredIPv6 (repeatable string),
                //                   param 1: reserved u32 }
                //   param 2 airPlayPort u32, param 3 deviceIdentifier,
                //   param 4 publicKey, param 5 sourceVersion, param 6 SDKVersion
                auto strip_nul = [](const std::vector<uint8_t>& v) {
                    size_t n = v.size();
                    while (n > 0 && (v[n - 1] == 0 || v[n - 1] == '\n' ||
                                     v[n - 1] == '\r' || v[n - 1] == ' ')) {
                        --n;
                    }
                    return std::string(v.begin(), v.begin() + n);
                };
                std::vector<std::string> wired_ips;
                uint32_t airplay_port = 0;
                std::string devid, source_ver, sdk_ver;
                if (parsed) {
                    for (const Tlv& t : tlvs) {
                        if (t.param == 0 && !t.value.empty()) {
                            std::vector<Tlv> inner;
                            bool inner_lm = true;
                            if (parse_tlvs(t.value.data(), t.value.size(),
                                           inner, &inner_lm)) {
                                for (const Tlv& it : inner) {
                                    if (it.param == 0) {
                                        std::string ip = strip_nul(it.value);
                                        if (!ip.empty()) {
                                            wired_ips.push_back(ip);
                                        }
                                    }
                                }
                            } else {
                                std::vector<std::string> parts =
                                    split_nul_strings(t.value);
                                for (const std::string& ip : parts) {
                                    wired_ips.push_back(ip);
                                }
                            }
                        } else if (t.param == 2 && t.value.size() >= 4) {
                            airplay_port =
                                (static_cast<uint32_t>(t.value[0]) << 24) |
                                (static_cast<uint32_t>(t.value[1]) << 16) |
                                (static_cast<uint32_t>(t.value[2]) << 8) |
                                static_cast<uint32_t>(t.value[3]);
                        } else if (t.param == 3) {
                            devid = strip_nul(t.value);
                        } else if (t.param == 5) {
                            source_ver = strip_nul(t.value);
                        } else if (t.param == 6) {
                            sdk_ver = strip_nul(t.value);
                        }
                    }
                }
                std::string extra;
                if (!wired_ips.empty()) {
                    extra += "host=" + wired_ips[0] + "\n";
                }
                if (airplay_port > 0 && airplay_port <= 0xFFFF) {
                    extra += "port=" + std::to_string(airplay_port) + "\n";
                }
                if (!devid.empty()) {
                    extra += "device_identifier=" + devid + "\n";
                }
                if (!source_ver.empty()) {
                    extra += "source_version=" + source_ver + "\n";
                }
                if (!sdk_ver.empty()) {
                    extra += "sdk_version=" + sdk_ver + "\n";
                }
                iap2_log("[CARPLAY] 0x4301 endpoint: wired_ipv6_count=%zu "
                         "first_host=%s airplay_port=%u device_id=\"%s\" "
                         "source=\"%s\"",
                         wired_ips.size(),
                         wired_ips.empty() ? "(none)" : wired_ips[0].c_str(),
                         airplay_port, devid.c_str(), source_ver.c_str());
                write_session_endpoint_file(session_path_, msg_id, body.data(),
                                            body.size(),
                                            parsed ? &tlvs : nullptr, extra);
                session_started_ = true;
                iap2_log("[CARPLAY] 0x4301 CarPlayStartSession handled; "
                         "session_endpoint file=%s",
                         session_path_.c_str());
                break;
            }
            default: {
                std::vector<Tlv> tlvs;
                bool len_major = true;
                bool parsed =
                    parse_tlvs(body.data(), body.size(), tlvs, &len_major);
                if (parsed) {
                    log_tlv_list("[CSM RX]", body.data(), body.size(), tlvs,
                                 len_major);
                } else if (!body.empty()) {
                    iap2_log("[CSM RX] id=0x%04X TLV parse failed (len=%zu)",
                             msg_id, body.size());
                }
                bool is_known_protocol =
                    (msg_id >= 0x1D00 && msg_id <= 0x1D02) ||
                    (msg_id >= 0xAA00 && msg_id <= 0xAA06) ||
                    msg_id == 0x4300;
                if (!is_known_protocol) {
                    write_session_endpoint_file(session_path_, msg_id,
                                                body.data(), body.size(),
                                                &tlvs);
                }
                break;
            }
        }
    }

    WriteFn write_;
    bool observer_only_ = false;
    std::string session_path_;

    bool started_ = false;
    bool syn_sent_ = false;
    bool syn_acked_ = false;
    uint8_t syn_seq_ = 0;
    bool link_normal_ = false;
    bool awaiting_synack_ack_ = false;
    uint8_t synack_seq_ = 0;
    std::chrono::steady_clock::time_point synack_sent_at_;
    bool identification_sent_ = false;
    std::chrono::steady_clock::time_point ident_sent_at_;
    bool got_any_csm_rx_ = false;
    bool got_1d01_ = false;
    bool aa00_fallback_sent_ = false;
    bool authenticated_ = false;
    bool awaiting_aa03_ = false;
    bool fallback_sent_ = false;
    bool reached_aa05_ = false;
    bool reached_4300_ = false;
    bool session_started_ = false;
    bool wired_initiator_ = false;
    unsigned syn_variant_ = 0;
    std::chrono::steady_clock::time_point syn_variant_started_at_;
    std::chrono::steady_clock::time_point last_detect_sent_at_;
    unsigned syn_retry_count_ = 0;
    uint16_t peer_max_length_ = 2048;
    std::vector<uint8_t> syn_payload_cache_;
    std::vector<uint8_t> syn_frame_cache_;
    std::chrono::steady_clock::time_point last_syn_sent_at_;
    std::chrono::steady_clock::time_point syn_retransmit_due_at_;

    int current_challenge_len_ = 0;
    std::chrono::steady_clock::time_point challenge_sent_at_;

    uint8_t own_seq_ = 99;
    uint8_t last_tx_seq_ = 0;
    uint8_t peer_seq_ = 0;
    uint8_t last_rx_seq_ = 0;
    int control_session_id_ = 10;
    int ea_session_id_ = 11;
    std::vector<SessionDesc> sessions_;

    std::vector<uint8_t> rx_stream_;
    std::vector<uint8_t> csm_rx_;
};

// ---------------------------------------------------------------------------
// libcardeck_protocol.so dynamic bridge
// ---------------------------------------------------------------------------
using cardeck_tx_cb_t = void (*)(void* user_data, const uint8_t* data,
                                 size_t len);
using cardeck_event_cb_t = void (*)(void* user_data, uint32_t msg_id,
                                    const uint8_t* data, uint32_t len);

struct CardeckApi {
    void* lib = nullptr;
    uint64_t (*session_create)(uint64_t) = nullptr;
    void (*session_destroy)(uint64_t) = nullptr;
    void (*transport_set)(uint64_t handle, cardeck_tx_cb_t cb) = nullptr;
    void (*session_set_event_sink)(uint64_t handle, void* user_data,
                                   cardeck_event_cb_t cb) = nullptr;
    void (*session_bt_attached)(uint64_t) = nullptr;
    int32_t (*session_feed)(uint64_t, const uint8_t*, size_t) = nullptr;
    int32_t (*session_tick)(uint64_t) = nullptr;
    int32_t (*session_link_ready_handle)(uint64_t) = nullptr;
    int32_t (*session_start_identification)(uint64_t) = nullptr;
    void (*session_flow_start)(uint64_t, const char*, const char*) = nullptr;

    ~CardeckApi() { unload(); }

    template <typename Fn>
    bool load_symbol(Fn& fn, const char* name, std::string& err) {
        errno = 0;
        void* p = dlsym(lib, name);
        if (p == nullptr) {
            const char* derr = dlerror();
            err = std::string("missing symbol ") + name +
                  (derr != nullptr ? std::string(": ") + derr : "");
            return false;
        }
        memcpy(&fn, &p, sizeof(fn));
        return true;
    }

    bool load(const std::string& path, std::string& err) {
        unload();
        err.clear();
        lib = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
        if (lib == nullptr) {
            const char* derr = dlerror();
            err = std::string("dlopen(") + path + ") failed: " +
                  (derr != nullptr ? derr : "unknown error");
            return false;
        }
        bool ok = true;
        ok = ok && load_symbol(session_create, "cardeck_session_create", err);
        ok = ok && load_symbol(session_destroy, "cardeck_session_destroy", err);
        ok = ok && load_symbol(transport_set, "cardeck_transport_set", err);
        ok = ok && load_symbol(session_set_event_sink,
                               "cardeck_session_set_event_sink", err);
        ok = ok && load_symbol(session_bt_attached,
                               "cardeck_session_bt_attached", err);
        ok = ok && load_symbol(session_feed, "cardeck_session_feed", err);
        ok = ok && load_symbol(session_tick, "cardeck_session_tick", err);
        ok = ok && load_symbol(session_link_ready_handle,
                               "cardeck_session_link_ready_handle", err);
        ok = ok && load_symbol(session_start_identification,
                               "cardeck_session_start_identification", err);
        ok = ok && load_symbol(session_flow_start, "cardeck_session_flow_start",
                               err);
        if (!ok) {
            unload();
            return false;
        }
        return true;
    }

    void unload() {
        if (lib != nullptr) {
            dlclose(lib);
            lib = nullptr;
        }
        session_create = nullptr;
        session_destroy = nullptr;
        transport_set = nullptr;
        session_set_event_sink = nullptr;
        session_bt_attached = nullptr;
        session_feed = nullptr;
        session_tick = nullptr;
        session_link_ready_handle = nullptr;
        session_start_identification = nullptr;
        session_flow_start = nullptr;
    }
};

}  // namespace

// ---------------------------------------------------------------------------
// Top-level dual engine implementation
// ---------------------------------------------------------------------------
struct Iap2ProtocolEngine::Impl {
    explicit Impl(Iap2EngineMode m)
        : requested(m), session_path(DEFAULT_SESSION_ENDPOINT_FILE) {}

    inline static std::mutex rust_reg_mu;
    inline static std::unordered_map<uint64_t, Impl*> rust_reg_map;

    ~Impl() {
        if (rust_handle != 0) {
            {
                std::lock_guard<std::mutex> lk(rust_reg_mu);
                rust_reg_map.erase(rust_handle);
            }
            if (api.transport_set != nullptr) {
                api.transport_set(rust_handle, nullptr);
            }
        }
        if (api.session_set_event_sink != nullptr && rust_handle != 0) {
            api.session_set_event_sink(rust_handle, nullptr, nullptr);
        }
        if (rust_handle != 0 && api.session_destroy != nullptr) {
            api.session_destroy(rust_handle);
            rust_handle = 0;
        }
        api.unload();
    }

    // cardeck_transport_set(handle, cb) looks up session by handle in its
    // internal HashMap; the callback is invoked as cb(handle_as_ptr, data, len).
    static void rust_tx_trampoline(void* user_data, const uint8_t* data,
                                   size_t len) {
        if (user_data == nullptr || data == nullptr || len == 0) return;
        uint64_t handle = static_cast<uint64_t>(
            reinterpret_cast<uintptr_t>(user_data));
        Impl* self = nullptr;
        {
            std::lock_guard<std::mutex> lk(rust_reg_mu);
            auto it = rust_reg_map.find(handle);
            if (it != rust_reg_map.end()) self = it->second;
        }
        if (self != nullptr) self->on_rust_tx(data, len);
    }

    static void rust_event_trampoline(void* user_data, uint32_t msg_id,
                                      const uint8_t* data, uint32_t len) {
        if (user_data == nullptr) return;
        static_cast<Impl*>(user_data)->on_rust_event(
            static_cast<int32_t>(msg_id), data, static_cast<size_t>(len));
    }

    void on_rust_tx(const uint8_t* data, size_t len) {
        rust_tx_seen = true;
        iap2_log("[RUST TX] %zu bytes hex=[%s]", len,
                 hex_string(data, len, 64).c_str());
        if (tx) {
            bool ok = tx(data, len);
            if (!ok) iap2_log("[RUST TX] transport write failed");
        }
    }

    void on_rust_event(int32_t msg_id, const uint8_t* data, size_t len) {
        iap2_log("[RUST EVENT] msg_id=0x%04X len=%zu hex=[%s]",
                 static_cast<unsigned>(msg_id), len,
                 hex_string(data, len, 64).c_str());
        if (msg_id == 0xAA05) rust_aa05 = true;
        if (msg_id == 0x4300) rust_4300 = true;
        if (msg_id == 0x4301) {
            rust_session_started = true;
            std::vector<Tlv> tlvs;
            bool len_major = true;
            if (data != nullptr && len != 0 &&
                parse_tlvs(data, len, tlvs, &len_major)) {
                log_tlv_list("[RUST EVENT 0x4301]", data, len, tlvs,
                             len_major);
            }
            write_session_endpoint_file(session_path,
                                        static_cast<uint16_t>(msg_id), data,
                                        len);
        }
    }

    void check_rust_link_ready() {
        if (!rust_active || rust_handle == 0) return;
        int32_t ready = api.session_link_ready_handle(rust_handle);
        if (ready > 0) {
            rust_link_ready = true;
            if (!rust_ident_started) {
                rust_ident_started = true;
                int32_t rc = api.session_start_identification(rust_handle);
                iap2_log("[RUST] link ready -> "
                         "cardeck_session_start_identification rc=%d",
                         rc);
            }
        }
    }

    bool init(TransportWriteFn transport, uint64_t device_endpoint) {
        tx = std::move(transport);
        if (!tx) {
            iap2_log("init failed: empty transport write callback");
            return false;
        }

        // "auto" must drive the link on this car: the car's accessory waits for
        // the Apple device to initiate synchronization (active SYN) and never
        // starts one itself.  The Rust libcardeck_protocol.so engine is strictly
        // passive, so auto now selects the built-in active-SYN engine; ask for
        // --engine rust explicitly to get the legacy passive engine.
        if (requested == Iap2EngineMode::Rust) {
            std::string libpath = default_cardeck_library_path();
            std::string err;
            iap2_log("engine=%s: attempting dlopen %s",
                     "rust", libpath.c_str());
            if (api.load(libpath, err)) {
                rust_loaded = true;
                rust_handle = api.session_create(device_endpoint);
                if (rust_handle != 0) {
                    {
                        std::lock_guard<std::mutex> lk(rust_reg_mu);
                        rust_reg_map[rust_handle] = this;
                    }
                    api.transport_set(rust_handle,
                                      &Impl::rust_tx_trampoline);
                    api.session_set_event_sink(
                        rust_handle, this, &Impl::rust_event_trampoline);
                    rust_active = true;
                    active = Iap2EngineMode::Rust;
                    iap2_log("libcardeck_protocol.so loaded: handle=0x%llX; "
                             "Rust firmware engine active",
                             static_cast<unsigned long long>(rust_handle));
                    observer = std::unique_ptr<BuiltinCore>(new BuiltinCore(
                        nullptr, true, session_path));
                    iap2_log("built-in parser observer attached for "
                             "diagnostic logs");
                } else {
                    iap2_log("cardeck_session_create returned 0; falling back "
                             "to built-in C++ engine");
                    api.unload();
                }
            } else {
                iap2_log("dynamic library unavailable (%s); using built-in "
                         "C++ engine fallback",
                         err.c_str());
            }
        }

        if (!rust_active) {
            active = Iap2EngineMode::Builtin;
            builtin = std::unique_ptr<BuiltinCore>(
                new BuiltinCore(tx, false, session_path));
            if (requested == Iap2EngineMode::Auto) {
                iap2_log("built-in C++ iAP2 Link/CSM engine active "
                         "(auto -> wired initiator: DETECT + active SYN; "
                         "use --engine rust for the passive libcardeck engine)");
            } else {
                iap2_log("built-in C++ iAP2 Link/CSM engine active");
            }
        }
        return true;
    }

    void start() {
        if (rust_active) {
            rust_tx_seen = false;
            api.session_bt_attached(rust_handle);
            if (!rust_tx_seen) {
                bool ok = tx(IAP2_DETECT, sizeof(IAP2_DETECT));
                iap2_log("[RUST] initial DETECT sent by host wrapper: %s",
                         ok ? "OK" : "write failed");
            } else {
                iap2_log("[RUST] cardeck_session_bt_attached emitted initial "
                         "bytes");
            }
            api.session_tick(rust_handle);
            check_rust_link_ready();
            return;
        }
        if (builtin) builtin->start();
    }

    void feed(const uint8_t* data, size_t len) {
        if (data == nullptr || len == 0) return;
        if (rust_active) {
            int32_t rc = api.session_feed(rust_handle, data, len);
            if (rc < 0) {
                iap2_log("[RUST] cardeck_session_feed rc=%d len=%zu", rc, len);
            }
            int32_t tick_rc = api.session_tick(rust_handle);
            if (tick_rc < 0) {
                iap2_log("[RUST] cardeck_session_tick rc=%d", tick_rc);
            }
            check_rust_link_ready();
            if (observer) observer->feed(data, len);
            return;
        }
        if (builtin) builtin->feed(data, len);
    }

    void tick() {
        if (rust_active) {
            int32_t rc = api.session_tick(rust_handle);
            if (rc < 0) {
                iap2_log("[RUST] cardeck_session_tick rc=%d", rc);
            }
            check_rust_link_ready();
            if (observer) observer->tick();
            return;
        }
        if (builtin) builtin->tick();
    }

    Iap2EngineMode requested = Iap2EngineMode::Auto;
    Iap2EngineMode active = Iap2EngineMode::Builtin;
    TransportWriteFn tx;
    std::unique_ptr<BuiltinCore> builtin;
    std::unique_ptr<BuiltinCore> observer;
    CardeckApi api;
    std::string session_path;

    bool rust_loaded = false;
    bool rust_active = false;
    bool rust_tx_seen = false;
    bool rust_ident_started = false;
    bool rust_link_ready = false;
    bool rust_aa05 = false;
    bool rust_4300 = false;
    bool rust_session_started = false;
    uint64_t rust_handle = 0;
};

// ---------------------------------------------------------------------------
// Selftest helpers
// ---------------------------------------------------------------------------
namespace {

bool set_nonblocking(int fd) {
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags < 0) return false;
    return fcntl(fd, F_SETFL, flags | O_NONBLOCK) == 0;
}

bool write_all_fd(int fd, const uint8_t* data, size_t len) {
    size_t done = 0;
    while (done < len) {
        ssize_t n = write(fd, data + done, len - done);
        if (n > 0) {
            done += static_cast<size_t>(n);
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            struct pollfd pfd;
            pfd.fd = fd;
            pfd.events = POLLOUT;
            pfd.revents = 0;
            if (poll(&pfd, 1, 1000) <= 0) return false;
        } else {
            return false;
        }
    }
    return true;
}

bool read_available(int fd, std::vector<uint8_t>& out) {
    bool got_any = false;
    uint8_t buf[4096];
    for (;;) {
        ssize_t n = read(fd, buf, sizeof(buf));
        if (n > 0) {
            out.insert(out.end(), buf, buf + n);
            got_any = true;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            break;
        } else {
            break;
        }
    }
    return got_any;
}

enum class SimEventType { None, Detect, Link };

struct SimEvent {
    SimEventType type = SimEventType::None;
    LinkFrame frame;
};

bool extract_sim_event(std::vector<uint8_t>& buf, SimEvent& ev) {
    ev = SimEvent();
    for (;;) {
        if (buf.empty()) return false;
        if (buf.size() >= 6 &&
            memcmp(buf.data(), IAP2_DETECT, 6) == 0) {
            buf.erase(buf.begin(), buf.begin() + 6);
            ev.type = SimEventType::Detect;
            return true;
        }
        if (buf.size() < 6 &&
            memcmp(buf.data(), IAP2_DETECT, buf.size()) == 0) {
            return false;
        }
        if (buf.size() >= 2 && buf[0] == 0xFF && buf[1] == 0x5A) {
            if (buf.size() < 4) return false;
            uint16_t flen = get_be16(buf.data() + 2);
            if (flen < 9) {
                buf.erase(buf.begin());
                continue;
            }
            if (buf.size() < flen) return false;
            std::vector<uint8_t> raw(buf.begin(), buf.begin() + flen);
            buf.erase(buf.begin(), buf.begin() + flen);
            LinkFrame frame;
            if (decode_link_frame(raw.data(), raw.size(), frame)) {
                ev.type = SimEventType::Link;
                ev.frame = std::move(frame);
                return true;
            }
            continue;
        }
        if (buf.size() == 1 && buf[0] == 0xFF) return false;
        buf.erase(buf.begin());
    }
}

}  // namespace

// ---------------------------------------------------------------------------
// Public API: logging / engine mode / library path
// ---------------------------------------------------------------------------
void set_iap2_logger(Iap2LogFn logger) {
    std::lock_guard<std::mutex> lk(g_log_mutex);
    g_iap2_logger = std::move(logger);
}

bool parse_iap2_engine_mode(const std::string& text, Iap2EngineMode& out) {
    if (text == "auto") {
        out = Iap2EngineMode::Auto;
        return true;
    }
    if (text == "rust") {
        out = Iap2EngineMode::Rust;
        return true;
    }
    if (text == "builtin") {
        out = Iap2EngineMode::Builtin;
        return true;
    }
    return false;
}

const char* iap2_engine_mode_name(Iap2EngineMode mode) {
    switch (mode) {
        case Iap2EngineMode::Auto: return "auto";
        case Iap2EngineMode::Rust: return "rust";
        case Iap2EngineMode::Builtin: return "builtin";
    }
    return "unknown";
}

std::string default_cardeck_library_path() {
    const char* env = getenv("CARPLAY_PROTOCOL_LIB");
    if (env != nullptr && *env != '\0') return std::string(env);
    return std::string(DEFAULT_LIBRARY_PATH);
}

// ---------------------------------------------------------------------------
// Public API: Iap2ProtocolEngine
// ---------------------------------------------------------------------------
Iap2ProtocolEngine::Iap2ProtocolEngine(Iap2EngineMode mode)
    : impl_(new Impl(mode)) {}

Iap2ProtocolEngine::~Iap2ProtocolEngine() = default;

bool Iap2ProtocolEngine::init(TransportWriteFn transport,
                              uint64_t device_endpoint) {
    return impl_->init(std::move(transport), device_endpoint);
}

void Iap2ProtocolEngine::start() { impl_->start(); }

void Iap2ProtocolEngine::feed(const uint8_t* data, size_t len) {
    impl_->feed(data, len);
}

void Iap2ProtocolEngine::tick() { impl_->tick(); }

bool Iap2ProtocolEngine::link_ready() const {
    if (impl_->rust_link_ready) return true;
    if (impl_->builtin && impl_->builtin->link_ready()) return true;
    if (impl_->observer && impl_->observer->link_ready()) return true;
    return false;
}

bool Iap2ProtocolEngine::identification_started() const {
    if (impl_->rust_ident_started) return true;
    if (impl_->builtin && impl_->builtin->identification_started()) return true;
    if (impl_->observer && impl_->observer->identification_started()) {
        return true;
    }
    return false;
}

bool Iap2ProtocolEngine::authenticated() const {
    if (impl_->rust_aa05) return true;
    if (impl_->builtin && impl_->builtin->authenticated()) return true;
    if (impl_->observer && impl_->observer->authenticated()) return true;
    return false;
}

bool Iap2ProtocolEngine::reached_aa05() const {
    if (impl_->rust_aa05) return true;
    if (impl_->builtin && impl_->builtin->reached_aa05()) return true;
    if (impl_->observer && impl_->observer->reached_aa05()) return true;
    return false;
}

bool Iap2ProtocolEngine::reached_4300() const {
    if (impl_->rust_4300) return true;
    if (impl_->builtin && impl_->builtin->reached_4300()) return true;
    if (impl_->observer && impl_->observer->reached_4300()) return true;
    return false;
}

bool Iap2ProtocolEngine::session_started() const {
    if (impl_->rust_session_started) return true;
    if (impl_->builtin && impl_->builtin->session_started()) return true;
    if (impl_->observer && impl_->observer->session_started()) return true;
    return false;
}

bool Iap2ProtocolEngine::rust_library_loaded() const {
    return impl_->rust_loaded;
}

bool Iap2ProtocolEngine::using_rust_engine() const {
    return impl_->rust_active;
}

Iap2EngineMode Iap2ProtocolEngine::active_engine() const {
    return impl_->active;
}

std::string Iap2ProtocolEngine::status_summary() const {
    std::string s = "requested=";
    s += iap2_engine_mode_name(impl_->requested);
    s += " active=";
    s += iap2_engine_mode_name(impl_->active);
    s += impl_->rust_loaded ? " rust_loaded=yes" : " rust_loaded=no";
    s += link_ready() ? " link_ready=yes" : " link_ready=no";
    s += identification_started() ? " ident_started=yes"
                                  : " ident_started=no";
    s += reached_aa05() ? " aa05=yes" : " aa05=no";
    s += reached_4300() ? " 4300=yes" : " 4300=no";
    s += session_started() ? " session_started=yes" : " session_started=no";
    return s;
}

void Iap2ProtocolEngine::set_session_endpoint_path(const std::string& path) {
    if (!path.empty()) impl_->session_path = path;
    if (impl_->builtin) impl_->builtin->set_session_path(impl_->session_path);
    if (impl_->observer) impl_->observer->set_session_path(impl_->session_path);
}

// ---------------------------------------------------------------------------
// --selftest: socketpair loopback with simulated head unit
// ---------------------------------------------------------------------------
int run_iap2_selftest(Iap2EngineMode mode) {
    iap2_log("========== iAP2 SELFTEST BEGIN (engine=%s) ==========",
             iap2_engine_mode_name(mode));

    // 1) Dynamic loading test (non-fatal: built-in engine is the fallback).
    bool dlopen_ok = false;
    {
        CardeckApi api;
        std::string err;
        std::string libpath = default_cardeck_library_path();
        if (api.load(libpath, err)) {
            dlopen_ok = true;
            iap2_log("[SELFTEST] dynamic load OK: %s (all cardeck_* symbols "
                     "resolved)",
                     libpath.c_str());
        } else {
            iap2_log("[SELFTEST] dynamic load unavailable: %s -> built-in "
                     "engine will be tested",
                     err.c_str());
        }
    }

    // 2) Full in-memory socketpair loopback using the built-in state machine.
    int fds[2] = {-1, -1};
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, fds) != 0) {
        iap2_log("[SELFTEST] socketpair failed: %s", strerror(errno));
        printf("SELFTEST FAILED\n");
        return 1;
    }
    int car_fd = fds[0];
    int phone_fd = fds[1];
    if (!set_nonblocking(car_fd) || !set_nonblocking(phone_fd)) {
        iap2_log("[SELFTEST] failed to set nonblocking fds: %s",
                 strerror(errno));
        ::close(car_fd);
        ::close(phone_fd);
        printf("SELFTEST FAILED\n");
        return 1;
    }

    Iap2ProtocolEngine engine(Iap2EngineMode::Builtin);
    const std::string session_file = DEFAULT_SESSION_ENDPOINT_FILE;
    engine.set_session_endpoint_path(session_file);

    auto transport_write = [phone_fd](const uint8_t* data, size_t len) -> bool {
        return write_all_fd(phone_fd, data, len);
    };
    if (!engine.init(transport_write, 0)) {
        iap2_log("[SELFTEST] engine init failed");
        ::close(car_fd);
        ::close(phone_fd);
        printf("SELFTEST FAILED\n");
        return 1;
    }

    // Start phone side (immediately emits 6-byte DETECT).
    engine.start();

    // Simulated head unit sends DETECT, then SYN {1:control, 2:EA}.
    const uint8_t car_syn_seq = 7;
    std::vector<uint8_t> car_syn_payload = build_syn_payload({
        {1, 0x00, 0x01},
        {2, 0x02, 0x01},
    });
    std::vector<uint8_t> car_syn_frame =
        build_link_frame(0x80, car_syn_seq, 0, 0, car_syn_payload.data(),
                         car_syn_payload.size());
    if (!write_all_fd(car_fd, IAP2_DETECT, sizeof(IAP2_DETECT)) ||
        !write_all_fd(car_fd, car_syn_frame.data(), car_syn_frame.size())) {
        iap2_log("[SELFTEST] failed writing initial DETECT/SYN to phone");
        ::close(car_fd);
        ::close(phone_fd);
        printf("SELFTEST FAILED\n");
        return 1;
    }

    uint8_t car_seq = 8;
    uint8_t car_ack = 0;
    bool saw_phone_detect = false;
    bool saw_phone_syn = false;
    bool saw_phone_synack = false;
    bool saw_phone_synack_ack_ok = false;
    bool saw_phone_synack_sessions_ok = false;
    bool saw_1d00 = false;
    bool saw_1d02 = false;
    bool saw_aa00 = false;
    bool saw_aa02_20 = false;
    bool saw_aa05 = false;
    bool saw_4300 = false;
    bool sent_1d01 = false;
    bool sent_aa01 = false;
    bool sent_aa03 = false;
    bool sent_4301 = false;
    bool phone_csm_session_ok = true;
    bool session_file_checked = false;
    std::vector<uint16_t> burst_order;

    std::vector<uint8_t> sim_rx;
    std::vector<uint8_t> sim_csm;

    auto send_car_csm = [&](uint16_t msg_id, const std::vector<uint8_t>& body) {
        std::vector<uint8_t> csm = build_csm(msg_id, body);
        std::vector<uint8_t> frame =
            build_link_frame(0x40, car_seq, car_ack, 1, csm.data(), csm.size());
        ++car_seq;
        if (!write_all_fd(car_fd, frame.data(), frame.size())) {
            iap2_log("[SELFTEST] failed to write car CSM 0x%04X", msg_id);
        } else {
            iap2_log("[SELFTEST] car TX CSM 0x%04X (%zu bytes)", msg_id,
                     body.size());
        }
    };

    auto handle_phone_csm = [&](uint16_t msg_id,
                                const std::vector<uint8_t>& body) {
        iap2_log("[SELFTEST] phone TX CSM observed 0x%04X body_len=%zu",
                 msg_id, body.size());
        switch (msg_id) {
            case 0x1D00:
                saw_1d00 = true;
                if (!sent_1d01) {
                    sent_1d01 = true;
                    std::vector<uint8_t> b;
                    add_tlv_text(b, 0, "Toyota Allion Selftest Head Unit", true);
                    add_tlv_text(b, 1, "Allion", true);
                    add_tlv_text(b, 2, "FAW Toyota", true);
                    add_tlv_text(b, 3, "SELFTEST-0001", true);
                    const uint8_t supported[] = {0xAA, 0x03, 0x43, 0x00};
                    add_tlv(b, 6, supported, sizeof(supported));
                    send_car_csm(0x1D01, b);
                }
                break;
            case 0x1D02:
                saw_1d02 = true;
                break;
            case 0xAA00:
                saw_aa00 = true;
                if (!sent_aa01) {
                    sent_aa01 = true;
                    std::vector<uint8_t> cert;
                    cert.push_back(0x30);
                    cert.push_back(0x1A);
                    for (size_t i = 0; i < 26; ++i) {
                        cert.push_back(static_cast<uint8_t>(0xA0 + i));
                    }
                    std::vector<uint8_t> b;
                    add_tlv(b, 0, cert.data(), cert.size());
                    send_car_csm(0xAA01, b);
                }
                break;
            case 0xAA02: {
                bool ok = body.size() == 24 && body[0] == 0x00 &&
                          body[1] == 0x18 && body[2] == 0x00 &&
                          body[3] == 0x00;
                bool nonzero = false;
                for (size_t i = 4; i < body.size(); ++i) {
                    if (body[i] != 0) nonzero = true;
                }
                if (ok && nonzero) {
                    saw_aa02_20 = true;
                    iap2_log("[SELFTEST] AA02 20-byte challenge TLV verified");
                    if (!sent_aa03) {
                        sent_aa03 = true;
                        std::vector<uint8_t> resp(20, 0x5A);
                        std::vector<uint8_t> b;
                        add_tlv(b, 0, resp.data(), resp.size());
                        send_car_csm(0xAA03, b);
                    }
                } else {
                    iap2_log("[SELFTEST] AA02 challenge TLV invalid: len=%zu "
                             "hex=[%s]",
                             body.size(),
                             hex_string(body.data(), body.size(), 32).c_str());
                }
                break;
            }
            case 0xAA05:
                saw_aa05 = true;
                break;
            case 0x4E09:
            case 0x4E0A:
            case 0x4E0C:
            case 0xA100:
            case 0x4300:
                burst_order.push_back(msg_id);
                if (msg_id == 0x4300) saw_4300 = true;
                if (msg_id == 0xA100) {
                    bool ok = body.size() == 4 && body[0] == 0x00 &&
                              body[1] == 0x04 && body[2] == 0x00 &&
                              body[3] == 0x06;
                    if (!ok) {
                        iap2_log("[SELFTEST] A100 payload mismatch: [%s]",
                                 hex_string(body.data(), body.size(), 16)
                                     .c_str());
                    }
                }
                if (msg_id == 0x4E09 || msg_id == 0x4E0A ||
                    msg_id == 0x4E0C) {
                    std::vector<Tlv> tlvs;
                    bool lm = false;
                    if (parse_tlvs(body.data(), body.size(), tlvs, &lm) &&
                        !tlvs.empty()) {
                        iap2_log("[SELFTEST] burst 0x%04X TLV0 text=\"%s\"",
                                 msg_id,
                                 safe_text(tlvs[0].value.data(),
                                           tlvs[0].value.size())
                                     .c_str());
                    }
                }
                break;
            default:
                break;
        }
    };

    auto process_sim_event = [&](const SimEvent& ev) {
        if (ev.type == SimEventType::Detect) {
            saw_phone_detect = true;
            iap2_log("[SELFTEST] phone DETECT echo observed");
            return;
        }
        if (ev.type != SimEventType::Link) return;
        const LinkFrame& lf = ev.frame;
        car_ack = lf.seq;
        if ((lf.control & 0x80) != 0) {
            if ((lf.control & 0x40) != 0) {
                saw_phone_synack = true;
                saw_phone_synack_ack_ok = (lf.ack == car_syn_seq);
                std::vector<SessionDesc> sessions;
                if (parse_syn_sessions(lf.payload, sessions)) {
                    bool has_ctrl_1 = false;
                    bool has_ea_2 = false;
                    for (const SessionDesc& s : sessions) {
                        if (s.id == 1 && s.type == 0x00) has_ctrl_1 = true;
                        if (s.id == 2 && s.type == 0x02) has_ea_2 = true;
                    }
                    saw_phone_synack_sessions_ok = has_ctrl_1 && has_ea_2;
                }
                iap2_log("[SELFTEST] phone SYN|ACK observed: control=0x%02X "
                         "seq=%u ack=%u payload_len=%zu ack_ok=%s sessions=%s",
                         lf.control, lf.seq, lf.ack, lf.payload.size(),
                         saw_phone_synack_ack_ok ? "yes" : "no",
                         saw_phone_synack_sessions_ok ? "yes" : "no");
            } else {
                saw_phone_syn = true;
                iap2_log("[SELFTEST] phone SYN observed seq=%u", lf.seq);
            }
            return;
        }
        if (lf.payload.empty()) {
            if ((lf.control & 0x40) != 0) {
                iap2_log("[SELFTEST] phone pure ACK observed ack=%u", lf.ack);
            }
            return;
        }
        if (lf.session != 1) {
            phone_csm_session_ok = false;
            iap2_log("[SELFTEST] phone CSM DATA frame invalid session=%u "
                     "(expected 1)",
                     lf.session);
        }
        sim_csm.insert(sim_csm.end(), lf.payload.begin(), lf.payload.end());
        for (;;) {
            if (sim_csm.size() < 4) break;
            if (sim_csm[0] != 0x40 || sim_csm[1] != 0x40) {
                sim_csm.erase(sim_csm.begin());
                continue;
            }
            uint16_t total = get_be16(sim_csm.data() + 2);
            if (total < 6) {
                sim_csm.erase(sim_csm.begin());
                continue;
            }
            if (sim_csm.size() < total) break;
            uint16_t msg_id = get_be16(sim_csm.data() + 4);
            std::vector<uint8_t> body(sim_csm.begin() + 6,
                                      sim_csm.begin() + total);
            sim_csm.erase(sim_csm.begin(), sim_csm.begin() + total);
            handle_phone_csm(msg_id, body);
        }
    };

    const auto deadline =
        std::chrono::steady_clock::now() + std::chrono::seconds(10);
    bool passed = false;
    while (std::chrono::steady_clock::now() < deadline) {
        struct pollfd pfd;
        pfd.fd = phone_fd;
        pfd.events = POLLIN;
        pfd.revents = 0;
        int pr = poll(&pfd, 1, 10);
        if (pr > 0 && (pfd.revents & POLLIN) != 0) {
            std::vector<uint8_t> phone_rx;
            if (read_available(phone_fd, phone_rx) && !phone_rx.empty()) {
                engine.feed(phone_rx.data(), phone_rx.size());
            }
        }
        engine.tick();

        std::vector<uint8_t> car_rx;
        if (read_available(car_fd, car_rx) && !car_rx.empty()) {
            sim_rx.insert(sim_rx.end(), car_rx.begin(), car_rx.end());
            for (;;) {
                SimEvent ev;
                if (!extract_sim_event(sim_rx, ev)) break;
                process_sim_event(ev);
            }
        }

        // Once burst reached 0x4300, simulate head unit CarPlayStartSession.
        if (saw_aa05 && saw_4300 && !sent_4301) {
            sent_4301 = true;
            std::vector<uint8_t> b;
            add_tlv_text(b, 0, "usb-ncm-session", true);
            add_tlv_text(b, 1, "selftest-endpoint:4000", true);
            send_car_csm(0x4301, b);
        }

        if (engine.session_started() && !session_file_checked) {
            session_file_checked = true;
            // Verify the 0x4301 state file on a best-effort basis.
            int fd = open(session_file.c_str(), O_RDONLY | O_CLOEXEC);
            if (fd >= 0) {
                char buf[512];
                ssize_t n = read(fd, buf, sizeof(buf) - 1);
                ::close(fd);
                if (n > 0) {
                    buf[n] = '\0';
                    bool has_msg = strstr(buf, "0x4301") != nullptr;
                    iap2_log("[SELFTEST] session endpoint file readable: "
                             "0x4301=%s",
                             has_msg ? "yes" : "no");
                }
            } else {
                iap2_log("[SELFTEST] session endpoint file not readable at %s "
                         "(errno=%d)",
                         session_file.c_str(), errno);
            }
        }

        if (engine.session_started() && saw_phone_detect && saw_phone_syn &&
            saw_phone_synack && saw_phone_synack_ack_ok &&
            saw_phone_synack_sessions_ok && phone_csm_session_ok &&
            saw_1d00 && saw_1d02 &&
            saw_aa00 && saw_aa02_20 && saw_aa05 && saw_4300 && sent_4301 &&
            burst_order.size() == 5) {
            passed = true;
            break;
        }
    }

    if (passed) {
        std::string order;
        for (uint16_t id : burst_order) {
            char b[16];
            snprintf(b, sizeof(b), "%s0x%04X", order.empty() ? "" : ",",
                     id);
            order += b;
        }
        iap2_log("[SELFTEST] verified: DETECT echo + SYN/SYN|ACK(control=0xC0 "
                 "ack=%u) + sessions{1:control,2:EA} + 1D00/1D01/1D02/AA00/"
                 "AA02(20B)/AA03/AA05 + burst[%s] + 4300 + 4301 session=%s",
                 static_cast<unsigned>(car_syn_seq), order.c_str(),
                 engine.session_started() ? "yes" : "no");
        if (!dlopen_ok) {
            iap2_log("[SELFTEST] note: libcardeck_protocol.so was not loadable "
                     "in this environment; built-in engine path passed");
        }
        iap2_log("========== iAP2 SELFTEST END ==========");
        ::close(car_fd);
        ::close(phone_fd);
        printf("SELFTEST PASSED\n");
        fflush(stdout);
        return 0;
    }

    iap2_log("[SELFTEST] FAILED: detect=%d syn=%d synack=%d ack_ok=%d "
             "sessions=%d csm_session=%d 1d00=%d 1d02=%d aa00=%d aa02=%d "
             "aa05=%d 4300=%d burst=%zu session_started=%d",
             saw_phone_detect ? 1 : 0, saw_phone_syn ? 1 : 0,
             saw_phone_synack ? 1 : 0, saw_phone_synack_ack_ok ? 1 : 0,
             saw_phone_synack_sessions_ok ? 1 : 0,
             phone_csm_session_ok ? 1 : 0, saw_1d00 ? 1 : 0,
             saw_1d02 ? 1 : 0, saw_aa00 ? 1 : 0, saw_aa02_20 ? 1 : 0,
             saw_aa05 ? 1 : 0, saw_4300 ? 1 : 0, burst_order.size(),
             engine.session_started() ? 1 : 0);
    ::close(car_fd);
    ::close(phone_fd);
    printf("SELFTEST FAILED\n");
    fflush(stdout);
    return 1;
}

// ---------------------------------------------------------------------------
// Passive-car selftest: the simulated head unit stays silent after receiving
// DETECT and reacts only to the phone's active SYN (the behaviour observed on
// the Toyota Allion head unit: no car-initiated SYN on the iAP interface).
//
// Phase A: phone sends DETECT + SYN(0x80, seq=99, wired table) and retransmits
//          it every 500 ms; car answers SYN|ACK (0xC0) with its own session
//          table {1:control,2:EA}; identification / MFi / the CarPlay burst +
//          0x4301 endpoint parse all run to completion.
// Phase B: car answers the phone's active SYN with a bare ACK (0x40, ack=99)
//          and never sends its own SYN; the phone must enter link NORMAL from
//          that ACK and emit 0x1D00 on its own session table.
// ---------------------------------------------------------------------------
int run_iap2_passive_car_selftest() {
    iap2_log("========== iAP2 PASSIVE-CAR SELFTEST BEGIN ==========");
    const std::string session_file = DEFAULT_SESSION_ENDPOINT_FILE;

    auto read_file_text = [](const std::string& path, std::string& out) -> bool {
        int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
        if (fd < 0) return false;
        char buf[4096];
        ssize_t n = read(fd, buf, sizeof(buf) - 1);
        ::close(fd);
        if (n <= 0) return false;
        buf[n] = '\0';
        out.assign(buf, static_cast<size_t>(n));
        return true;
    };

    // ---------------------------------------------------------------------
    // Phase A: passive car answers active SYN with SYN|ACK
    // ---------------------------------------------------------------------
    {
        int fds[2] = {-1, -1};
        if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, fds) != 0) {
            iap2_log("[PASSIVE SELFTEST] socketpair failed: %s",
                     strerror(errno));
            printf("PASSIVE CAR SELFTEST FAILED\n");
            return 1;
        }
        int car_fd = fds[0];
        int phone_fd = fds[1];
        set_nonblocking(car_fd);
        set_nonblocking(phone_fd);

        Iap2ProtocolEngine engine(Iap2EngineMode::Builtin);
        engine.set_session_endpoint_path(session_file);
        if (!engine.init([phone_fd](const uint8_t* data, size_t len) -> bool {
                return write_all_fd(phone_fd, data, len);
            }, 0)) {
            iap2_log("[PASSIVE SELFTEST] engine.init failed");
            ::close(car_fd);
            ::close(phone_fd);
            printf("PASSIVE CAR SELFTEST FAILED\n");
            return 1;
        }
        engine.start();

        std::vector<uint8_t> wire_rx;  // bytes read from the phone
        std::vector<uint8_t> parse_buf;
        std::vector<uint8_t> sim_csm;
        bool saw_detect = false;
        int syn_count = 0;
        bool syn_seq_ok = false;
        bool syn_ack_zero = false;
        bool syn_sessions_ok = false;
        bool syn_identical = true;
        std::vector<uint8_t> first_syn_wire;
        bool sent_syn_ack = false;
        bool saw_1d00 = false, saw_1d02 = false, saw_aa00 = false;
        bool saw_aa02_20 = false, saw_aa05 = false, saw_4300 = false;
        bool saw_4e09 = false, saw_4e0a = false, saw_4e0c = false;
        bool saw_a100 = false;
        bool csm_session_ok = true;
        bool availability_body_ok = false;
        bool sent_1d01 = false, sent_aa01 = false, sent_aa03 = false;
        bool sent_4301 = false;
        std::vector<uint16_t> burst_order;
        uint8_t car_seq = 8;
        uint8_t car_ack = 0;

        auto car_csm = [&](uint16_t id, const std::vector<uint8_t>& body) {
            std::vector<uint8_t> csm = build_csm(id, body);
            std::vector<uint8_t> frame =
                build_link_frame(0x40, car_seq, car_ack, 1, csm.data(),
                                 csm.size());
            ++car_seq;
            if (!write_all_fd(car_fd, frame.data(), frame.size())) {
                iap2_log("[PASSIVE SELFTEST] failed writing car CSM 0x%04X",
                         id);
            }
        };

        auto handle_phone_csm = [&](uint16_t msg_id,
                                    const std::vector<uint8_t>& body) {
            iap2_log("[PASSIVE SELFTEST] phone TX CSM 0x%04X body_len=%zu",
                     msg_id, body.size());
            switch (msg_id) {
                case 0x1D00:
                    saw_1d00 = true;
                    if (!sent_1d01) {
                        sent_1d01 = true;
                        std::vector<uint8_t> b;
                        add_tlv_text(b, 0, "Allion Passive Head Unit", true);
                        add_tlv_text(b, 1, "Allion", true);
                        add_tlv_text(b, 2, "FAW Toyota", true);
                        add_tlv_text(b, 3, "PASSIVE-0001", true);
                        const uint8_t supported[] = {0xAA, 0x03, 0x43, 0x00};
                        add_tlv(b, 6, supported, sizeof(supported));
                        car_csm(0x1D01, b);
                    }
                    break;
                case 0x1D02:
                    saw_1d02 = true;
                    break;
                case 0xAA00:
                    saw_aa00 = true;
                    if (!sent_aa01) {
                        sent_aa01 = true;
                        std::vector<uint8_t> cert;
                        cert.push_back(0x30);
                        cert.push_back(0x1A);
                        for (size_t i = 0; i < 26; ++i) {
                            cert.push_back(static_cast<uint8_t>(0xA0 + i));
                        }
                        std::vector<uint8_t> b;
                        add_tlv(b, 0, cert.data(), cert.size());
                        car_csm(0xAA01, b);
                    }
                    break;
                case 0xAA02: {
                    bool ok = body.size() == 24 && body[0] == 0x00 &&
                              body[1] == 0x18 && body[2] == 0x00 &&
                              body[3] == 0x00;
                    bool nonzero = false;
                    for (size_t i = 4; i < body.size(); ++i) {
                        if (body[i] != 0) nonzero = true;
                    }
                    if (ok && nonzero) {
                        saw_aa02_20 = true;
                        if (!sent_aa03) {
                            sent_aa03 = true;
                            std::vector<uint8_t> resp(20, 0x5A);
                            std::vector<uint8_t> b;
                            add_tlv(b, 0, resp.data(), resp.size());
                            car_csm(0xAA03, b);
                        }
                    } else {
                        iap2_log("[PASSIVE SELFTEST] AA02 invalid: len=%zu "
                                 "hex=[%s]",
                                 body.size(),
                                 hex_string(body.data(), body.size(), 24)
                                     .c_str());
                    }
                    break;
                }
                case 0xAA05:
                    saw_aa05 = true;
                    break;
                case 0x4E09:
                case 0x4E0A:
                case 0x4E0C:
                case 0xA100:
                case 0x4300:
                    burst_order.push_back(msg_id);
                    if (msg_id == 0x4E09) saw_4e09 = true;
                    if (msg_id == 0x4E0A) saw_4e0a = true;
                    if (msg_id == 0x4E0C) saw_4e0c = true;
                    if (msg_id == 0xA100) saw_a100 = true;
                    if (msg_id == 0x4300) {
                        saw_4300 = true;
                        std::vector<Tlv> bt;
                        bool blm = true;
                        if (parse_tlvs(body.data(), body.size(), bt, &blm) &&
                            !bt.empty() && bt[0].param == 0) {
                            std::vector<Tlv> inner;
                            bool ilm = true;
                            if (parse_tlvs(bt[0].value.data(),
                                           bt[0].value.size(), inner, &ilm) &&
                                inner.size() >= 2 && inner[0].param == 0 &&
                                inner[0].value.size() == 1 &&
                                inner[0].value[0] == 0x01 &&
                                inner[1].param == 1) {
                                availability_body_ok = true;
                            }
                        }
                        iap2_log("[PASSIVE SELFTEST] 0x4300 wired group "
                                 "body_ok=%s",
                                 availability_body_ok ? "yes" : "no");
                        if (!sent_4301) {
                            sent_4301 = true;
                            std::vector<uint8_t> group;
                            add_tlv_text(group, 0,
                                         "fe80::1234:5678:9abc:def0", true);
                            add_tlv_text(group, 0, "fe80::2", true);
                            std::vector<uint8_t> b;
                            add_tlv(b, 0, group.data(), group.size());
                            std::vector<uint8_t> portv;
                            portv.push_back(0x00);
                            portv.push_back(0x00);
                            portv.push_back(0x1B);
                            portv.push_back(0x58);  // 7000
                            add_tlv(b, 2, portv.data(), portv.size());
                            add_tlv_text(b, 3, "desay-test-device", true);
                            add_tlv_text(b, 5, "1.0", true);
                            car_csm(0x4301, b);
                        }
                    }
                    break;
                default:
                    break;
            }
        };

        auto handle_event = [&](const SimEvent& ev) {
            if (ev.type == SimEventType::Detect) {
                saw_detect = true;
                return;
            }
            if (ev.type != SimEventType::Link) return;
            const LinkFrame& lf = ev.frame;
            car_ack = lf.seq;
            if ((lf.control & 0x80) != 0) {
                if ((lf.control & 0x40) != 0) {
                    iap2_log("[PASSIVE SELFTEST] phone SYN|ACK %u unexpected",
                             lf.control);
                    return;
                }
                ++syn_count;
                std::vector<uint8_t> encoded = build_link_frame(
                    lf.control, lf.seq, lf.ack, lf.session,
                    lf.payload.empty() ? nullptr : lf.payload.data(),
                    lf.payload.size());
                if (syn_count == 1) {
                    first_syn_wire = encoded;
                    // Variant 0 is the iPhone-default SYN: seq=1, sessions
                    // {1:control v1, 2:EA v1}, maxLength=2048, rto=2000.
                    syn_seq_ok = (lf.seq == 1);
                    syn_ack_zero = (lf.ack == 0);
                    std::vector<SessionDesc> sessions;
                    if (parse_syn_sessions(lf.payload, sessions)) {
                        bool has_ctrl = false, has_ea = false;
                        for (const SessionDesc& s : sessions) {
                            if (s.id == 1 && s.type == 0x00 && s.version == 1) {
                                has_ctrl = true;
                            }
                            if (s.id == 2 && s.type == 0x02 && s.version == 1) {
                                has_ea = true;
                            }
                        }
                        syn_sessions_ok = has_ctrl && has_ea;
                    }
                    iap2_log("[PASSIVE SELFTEST] active SYN observed seq=%u "
                             "ack=%u seq_ok=%s ack_zero=%s sessions_ok=%s "
                             "len=%zu",
                             lf.seq, lf.ack, syn_seq_ok ? "yes" : "no",
                             syn_ack_zero ? "yes" : "no",
                             syn_sessions_ok ? "yes" : "no", lf.payload.size());
                } else if (encoded != first_syn_wire) {
                    syn_identical = false;
                }
                return;
            }
            if (lf.payload.empty()) return;
            if (lf.session != 1) csm_session_ok = false;
            sim_csm.insert(sim_csm.end(), lf.payload.begin(),
                           lf.payload.end());
            for (;;) {
                if (sim_csm.size() < 4) break;
                if (sim_csm[0] != 0x40 || sim_csm[1] != 0x40) {
                    sim_csm.erase(sim_csm.begin());
                    continue;
                }
                uint16_t total = get_be16(sim_csm.data() + 2);
                if (total < 6) {
                    sim_csm.erase(sim_csm.begin());
                    continue;
                }
                if (sim_csm.size() < total) break;
                uint16_t msg_id = get_be16(sim_csm.data() + 4);
                std::vector<uint8_t> body(sim_csm.begin() + 6,
                                          sim_csm.begin() + total);
                sim_csm.erase(sim_csm.begin(), sim_csm.begin() + total);
                handle_phone_csm(msg_id, body);
            }
        };

        auto pump = [&](int duration_ms) {
            auto end = std::chrono::steady_clock::now() +
                       std::chrono::milliseconds(duration_ms);
            uint8_t buf[4096];
            while (std::chrono::steady_clock::now() < end) {
                for (;;) {
                    ssize_t n = read(phone_fd, buf, sizeof(buf));
                    if (n > 0) {
                        engine.feed(buf, static_cast<size_t>(n));
                    } else {
                        break;
                    }
                }
                engine.tick();
                for (;;) {
                    ssize_t n = read(car_fd, buf, sizeof(buf));
                    if (n > 0) {
                        wire_rx.insert(wire_rx.end(), buf, buf + n);
                    } else {
                        break;
                    }
                }
                if (!wire_rx.empty()) {
                    parse_buf.insert(parse_buf.end(), wire_rx.begin(),
                                     wire_rx.end());
                    wire_rx.clear();
                    for (;;) {
                        SimEvent ev;
                        if (!extract_sim_event(parse_buf, ev)) break;
                        handle_event(ev);
                    }
                }
                usleep(3000);
            }
        };

        auto pump_until = [&](int max_ms, const std::function<bool()>& pred) {
            auto end = std::chrono::steady_clock::now() +
                       std::chrono::milliseconds(max_ms);
            while (std::chrono::steady_clock::now() < end) {
                pump(20);
                if (pred()) break;
            }
        };

        // 900 ms without any car response: expect DETECT + at least two
        // byte-identical active SYN retransmissions.
        pump(900);

        // Passive car now answers the phone's active SYN with SYN|ACK.
        std::vector<uint8_t> car_syn_payload = build_syn_payload({
            {1, 0x00, 0x01},
            {2, 0x02, 0x01},
        });
        std::vector<uint8_t> synack =
            build_link_frame(0xC0, 7, 1, 0, car_syn_payload.data(),
                             car_syn_payload.size());
        sent_syn_ack = write_all_fd(car_fd, synack.data(), synack.size());
        pump_until(4000, [&] { return engine.session_started(); });
        pump(100);

        std::string endpoint;
        bool endpoint_read = read_file_text(session_file, endpoint);
        bool host_ok = endpoint_read &&
                       endpoint.find(
                           "host=fe80::1234:5678:9abc:def0") !=
                           std::string::npos;
        bool port_ok = endpoint_read && endpoint.find("port=7000") !=
                                            std::string::npos;

        bool ok = saw_detect && syn_count >= 2 && syn_seq_ok &&
                  syn_ack_zero && syn_sessions_ok && syn_identical &&
                  sent_syn_ack && csm_session_ok && saw_1d00 && saw_1d02 &&
                  saw_aa00 && saw_aa02_20 && saw_aa05 && saw_4e09 &&
                  saw_4e0a && saw_4e0c && saw_a100 && saw_4300 &&
                  availability_body_ok && burst_order.size() == 5 &&
                  engine.session_started() && host_ok && port_ok;
        iap2_log("[PASSIVE SELFTEST] phase A: detect=%d syn_count=%d "
                 "seq_ok=%d ack_zero=%d sessions_ok=%d identical=%d "
                 "csm_session_ok=%d 1d00=%d 1d02=%d aa00=%d aa02=%d aa05=%d "
                 "burst=%zu 4300_body_ok=%d session_started=%d host=%d port=%d",
                 saw_detect ? 1 : 0, syn_count, syn_seq_ok ? 1 : 0,
                 syn_ack_zero ? 1 : 0, syn_sessions_ok ? 1 : 0,
                 syn_identical ? 1 : 0, csm_session_ok ? 1 : 0,
                 saw_1d00 ? 1 : 0, saw_1d02 ? 1 : 0, saw_aa00 ? 1 : 0,
                 saw_aa02_20 ? 1 : 0, saw_aa05 ? 1 : 0,
                 burst_order.size(), availability_body_ok ? 1 : 0,
                 engine.session_started() ? 1 : 0, host_ok ? 1 : 0,
                 port_ok ? 1 : 0);
        ::close(car_fd);
        ::close(phone_fd);
        if (!ok) {
            printf("PASSIVE CAR SELFTEST FAILED (phase A)\n");
            fflush(stdout);
            return 1;
        }
    }

    // ---------------------------------------------------------------------
    // Phase B: car answers active SYN with pure ACK only (no own SYN)
    // ---------------------------------------------------------------------
    {
        int fds[2] = {-1, -1};
        if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, fds) != 0) {
            iap2_log("[PASSIVE SELFTEST] socketpair failed: %s",
                     strerror(errno));
            printf("PASSIVE CAR SELFTEST FAILED\n");
            return 1;
        }
        int car_fd = fds[0];
        int phone_fd = fds[1];
        set_nonblocking(car_fd);
        set_nonblocking(phone_fd);

        Iap2ProtocolEngine engine(Iap2EngineMode::Builtin);
        engine.set_session_endpoint_path(session_file);
        if (!engine.init([phone_fd](const uint8_t* data, size_t len) -> bool {
                return write_all_fd(phone_fd, data, len);
            }, 0)) {
            iap2_log("[PASSIVE SELFTEST] engine.init failed");
            ::close(car_fd);
            ::close(phone_fd);
            printf("PASSIVE CAR SELFTEST FAILED\n");
            return 1;
        }
        engine.start();

        bool saw_detect = false;
        bool saw_syn = false;
        bool pure_ack_sent = false;
        bool saw_1d00 = false;
        bool csm_session_ok_b = false;
        std::vector<uint8_t> wire_rx;
        std::vector<uint8_t> parse_buf;
        std::vector<uint8_t> csm_bytes;

        auto handle_event = [&](const SimEvent& ev) {
            if (ev.type == SimEventType::Detect) {
                saw_detect = true;
                return;
            }
            if (ev.type != SimEventType::Link) return;
            const LinkFrame& lf = ev.frame;
            if ((lf.control & 0x80) != 0) {
                saw_syn = true;
                return;
            }
            if (lf.payload.empty()) return;
            if (lf.session == 1) csm_session_ok_b = true;
            csm_bytes.insert(csm_bytes.end(), lf.payload.begin(),
                             lf.payload.end());
            if (csm_bytes.size() >= 6 && csm_bytes[0] == 0x40 &&
                csm_bytes[1] == 0x40 &&
                get_be16(csm_bytes.data() + 4) == 0x1D00) {
                saw_1d00 = true;
            }
        };

        auto pump = [&](int duration_ms) {
            auto end = std::chrono::steady_clock::now() +
                       std::chrono::milliseconds(duration_ms);
            uint8_t buf[4096];
            while (std::chrono::steady_clock::now() < end) {
                for (;;) {
                    ssize_t n = read(phone_fd, buf, sizeof(buf));
                    if (n > 0) {
                        engine.feed(buf, static_cast<size_t>(n));
                    } else {
                        break;
                    }
                }
                engine.tick();
                for (;;) {
                    ssize_t n = read(car_fd, buf, sizeof(buf));
                    if (n > 0) {
                        wire_rx.insert(wire_rx.end(), buf, buf + n);
                    } else {
                        break;
                    }
                }
                if (!wire_rx.empty()) {
                    parse_buf.insert(parse_buf.end(), wire_rx.begin(),
                                     wire_rx.end());
                    wire_rx.clear();
                    for (;;) {
                        SimEvent ev;
                        if (!extract_sim_event(parse_buf, ev)) break;
                        handle_event(ev);
                    }
                }
                usleep(3000);
            }
        };

        pump(600);
        // Bare ACK: control=0x40, seq=50, ack=1 (variant-0 SYN seq), no payload.
        std::vector<uint8_t> ack_frame =
            build_link_frame(0x40, 50, 1, 0, nullptr, 0);
        pure_ack_sent =
            write_all_fd(car_fd, ack_frame.data(), ack_frame.size());
        for (int i = 0; i < 60 && !saw_1d00; ++i) pump(25);
        pump(50);

        bool ok = saw_detect && saw_syn && pure_ack_sent && saw_1d00 &&
                  csm_session_ok_b && engine.identification_started();
        iap2_log("[PASSIVE SELFTEST] phase B: detect=%d syn=%d ack_sent=%d "
                 "1d00=%d session_1=%d ident_started=%d",
                 saw_detect ? 1 : 0, saw_syn ? 1 : 0, pure_ack_sent ? 1 : 0,
                 saw_1d00 ? 1 : 0, csm_session_ok_b ? 1 : 0,
                 engine.identification_started() ? 1 : 0);
        ::close(car_fd);
        ::close(phone_fd);
        if (!ok) {
            printf("PASSIVE CAR SELFTEST FAILED (phase B)\n");
            fflush(stdout);
            return 1;
        }
    }

    iap2_log("========== iAP2 PASSIVE-CAR SELFTEST END ==========");
    printf("PASSIVE CAR SELFTEST PASSED\n");
    fflush(stdout);
    return 0;
}
