// iphone_stack.cpp
// iPhone-side (device role) stack.  See iphone_stack.hpp for the layering.
//
// Wire formats were reconstructed from a real iPhone <-> DiPlay (receiver)
// capture (see logs/diplay_logcat5.log):
//   USBMUX frame:  [proto u32 BE][total_len u32 BE][word8 u32][seq u16][ack u16][payload]
//   TCP payload  :  standard 20-byte TCP header (ports/seq/ack/flags BE)
//   Lockdown     :  u32 BE length + UTF-8 XML plist
//   iAP2 link    :  FF 5A len16 ctrl seq ack session cksum [payload cksum]
//   iAP2 message :  40 40 len16 msg_id16 TLV...
//
#include "iphone_stack.hpp"

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <random>
#include <unistd.h>
#include <dlfcn.h>
#include <arpa/inet.h>

namespace iphone_stack {

// ===========================================================================
// small helpers
// ===========================================================================
namespace {

inline void put_be16(Bytes& b, uint16_t v) {
    b.push_back((uint8_t)(v >> 8));
    b.push_back((uint8_t)v);
}
inline void put_be32(Bytes& b, uint32_t v) {
    b.push_back((uint8_t)(v >> 24));
    b.push_back((uint8_t)(v >> 16));
    b.push_back((uint8_t)(v >> 8));
    b.push_back((uint8_t)v);
}
inline uint16_t rd_be16(const uint8_t* p) {
    return (uint16_t)((p[0] << 8) | p[1]);
}
inline uint32_t rd_be32(const uint8_t* p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8) | (uint32_t)p[3];
}
inline uint16_t rd_le16(const uint8_t* p) {
    return (uint16_t)(p[0] | (p[1] << 8));
}
inline uint32_t rd_le32(const uint8_t* p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) |
           ((uint32_t)p[3] << 24);
}

std::string xml_escape(const std::string& in) {
    std::string o;
    o.reserve(in.size() + 8);
    for (char c : in) {
        switch (c) {
            case '&': o += "&amp;"; break;
            case '<': o += "&lt;"; break;
            case '>': o += "&gt;"; break;
            default: o.push_back(c); break;
        }
    }
    return o;
}

std::string xml_unescape(const std::string& in) {
    std::string o;
    o.reserve(in.size());
    for (size_t i = 0; i < in.size(); ++i) {
        if (in[i] == '&') {
            if (in.compare(i, 5, "&amp;") == 0) { o.push_back('&'); i += 4; continue; }
            if (in.compare(i, 4, "&lt;") == 0) { o.push_back('<'); i += 3; continue; }
            if (in.compare(i, 4, "&gt;") == 0) { o.push_back('>'); i += 3; continue; }
            if (in.compare(i, 6, "&quot;") == 0) { o.push_back('"'); i += 5; continue; }
            if (in.compare(i, 6, "&apos;") == 0) { o.push_back('\''); i += 5; continue; }
        }
        o.push_back(in[i]);
    }
    return o;
}

// ---------------------------------------------------------------------------
// XML plist parser (token stream based, enough for Lockdown messages)
// ---------------------------------------------------------------------------
struct XmlTok {
    enum Kind { TAG_OPEN, TAG_CLOSE, TAG_EMPTY, TEXT, EOF_ } kind = EOF_;
    std::string name;   // tag name
    std::string text;   // for TEXT
};

struct XmlLexer {
    const std::string& s;
    size_t p = 0;
    explicit XmlLexer(const std::string& src) : s(src) {}

    XmlTok next() {
        XmlTok t;
        // skip whitespace / comments / prolog
        for (;;) {
            while (p < s.size() && (s[p] == ' ' || s[p] == '\t' || s[p] == '\r' || s[p] == '\n')) ++p;
            if (p + 4 <= s.size() && s.compare(p, 4, "<!--") == 0) {
                size_t e = s.find("-->", p + 4);
                p = (e == std::string::npos) ? s.size() : e + 3;
                continue;
            }
            if (p + 2 <= s.size() && s.compare(p, 2, "<?") == 0) {
                size_t e = s.find("?>", p + 2);
                p = (e == std::string::npos) ? s.size() : e + 2;
                continue;
            }
            if (p + 2 <= s.size() && s.compare(p, 2, "<!") == 0) {
                size_t e = s.find('>', p + 2);
                p = (e == std::string::npos) ? s.size() : e + 1;
                continue;
            }
            break;
        }
        if (p >= s.size()) { t.kind = XmlTok::EOF_; return t; }
        if (s[p] == '<') {
            ++p;
            bool close = false;
            if (p < s.size() && s[p] == '/') { close = true; ++p; }
            size_t st = p;
            while (p < s.size() && s[p] != ' ' && s[p] != '\t' && s[p] != '\r' &&
                   s[p] != '\n' && s[p] != '>' && s[p] != '/') ++p;
            t.name = s.substr(st, p - st);
            bool empty = false;
            while (p < s.size() && s[p] != '>') {
                if (s[p] == '/' && p + 1 < s.size() && s[p + 1] == '>') empty = true;
                ++p;
            }
            if (p < s.size()) ++p;  // '>'
            t.kind = close ? XmlTok::TAG_CLOSE
                           : (empty ? XmlTok::TAG_EMPTY : XmlTok::TAG_OPEN);
            return t;
        }
        // text: read until '<'
        size_t st = p;
        while (p < s.size() && s[p] != '<') ++p;
        t.kind = XmlTok::TEXT;
        t.text = s.substr(st, p - st);
        return t;
    }
};

struct XmlParser {
    XmlLexer lx;
    explicit XmlParser(const std::string& src) : lx(src) {}

    void skip_text() {
        // caller-driven; handled in loops
    }

    bool parse_until_close(const std::string& tag, Plist& out, std::string* err);

    bool parse_value_head(const XmlTok& t, Plist& out, bool& self_closed) {
        self_closed = (t.kind == XmlTok::TAG_EMPTY);
        const std::string& n = t.name;
        if (n == "dict") {
            out.type = Plist::DICT;
            if (self_closed) return true;
            for (;;) {
                XmlTok k = next_non_text();
                if (k.kind == XmlTok::EOF_) { if (err_) *err_ = "unterminated dict"; return false; }
                if (k.kind == XmlTok::TAG_CLOSE && k.name == "dict") return true;
                if (k.kind != XmlTok::TAG_OPEN && k.kind != XmlTok::TAG_EMPTY) { if (err_) *err_ = "dict expects key"; return false; }
                if (k.name != "key") { if (err_) *err_ = "dict expects <key> got <" + k.name + ">"; return false; }
                std::string key;
                if (k.kind == XmlTok::TAG_OPEN) {
                    XmlTok kt = next_non_text();
                    if (kt.kind != XmlTok::TEXT) { if (err_) *err_ = "empty key"; return false; }
                    key = xml_unescape(kt.text);
                    XmlTok kc = lx.next();  // </key>
                    (void)kc;
                }
                XmlTok v = next_non_text();
                if (v.kind != XmlTok::TAG_OPEN && v.kind != XmlTok::TAG_EMPTY) {
                    if (err_) *err_ = "key without value";
                    return false;
                }
                Plist val;
                bool vsc = false;
                if (!parse_value_head(v, val, vsc)) return false;
                out.dict.emplace_back(key, std::move(val));
            }
        }
        if (n == "array") {
            out.type = Plist::ARRAY;
            if (self_closed) return true;
            for (;;) {
                XmlTok v = next_non_text();
                if (v.kind == XmlTok::EOF_) { if (err_) *err_ = "unterminated array"; return false; }
                if (v.kind == XmlTok::TAG_CLOSE && v.name == "array") return true;
                if (v.kind != XmlTok::TAG_OPEN && v.kind != XmlTok::TAG_EMPTY) { if (err_) *err_ = "array bad token"; return false; }
                Plist val;
                bool vsc = false;
                if (!parse_value_head(v, val, vsc)) return false;
                out.array.emplace_back(std::move(val));
            }
        }
        if (n == "true" || n == "false") {
            out.type = Plist::BOOL;
            out.b = (n == "true");
            if (!self_closed) { XmlTok c = lx.next(); (void)c; }
            return true;
        }
        if (n == "string" || n == "integer" || n == "real" || n == "date" || n == "data") {
            if (n == "string") out.type = Plist::STR;
            else if (n == "integer") out.type = Plist::INT;
            else if (n == "real") out.type = Plist::REAL;
            else if (n == "date") out.type = Plist::STR;
            else out.type = Plist::DATA;
            if (self_closed) return true;
            std::string txt;
            for (;;) {
                XmlTok tk = lx.next();
                if (tk.kind == XmlTok::TEXT) { txt += tk.text; continue; }
                if (tk.kind == XmlTok::TAG_CLOSE && tk.name == n) break;
                if (tk.kind == XmlTok::EOF_) { if (err_) *err_ = "unterminated <" + n + ">"; return false; }
                // nested (shouldn't happen) – ignore
            }
            if (n == "string" || n == "date") {
                out.s = xml_unescape(txt);
            } else if (n == "integer") {
                out.type = Plist::INT;
                long long v = 0; sscanf(txt.c_str(), "%lld", &v);
                out.i = (int64_t)v;
            } else if (n == "real") {
                out.s = txt;
            } else {
                // data: strip whitespace
                std::string b64;
                for (char c : txt) {
                    if (c == ' ' || c == '\t' || c == '\r' || c == '\n') continue;
                    b64.push_back(c);
                }
                out.data = base64_decode(b64);
            }
            return true;
        }
        if (n == "plist") {
            // root <plist> wrapping one value
            Plist inner;
            XmlTok v = next_non_text();
            bool vsc = false;
            if (v.kind != XmlTok::TAG_OPEN && v.kind != XmlTok::TAG_EMPTY) { if (err_) *err_ = "plist empty"; return false; }
            if (!parse_value_head(v, inner, vsc)) return false;
            // consume </plist>
            for (;;) {
                XmlTok c = lx.next();
                if (c.kind == XmlTok::EOF_) break;
                if (c.kind == XmlTok::TAG_CLOSE && c.name == "plist") break;
            }
            out = std::move(inner);
            return true;
        }
        if (err_) *err_ = "unknown plist tag <" + n + ">";
        return false;
    }

    XmlTok next_non_text() {
        for (;;) {
            XmlTok t = lx.next();
            if (t.kind == XmlTok::TEXT) {
                bool ws = true;
                for (char c : t.text) if (!(c == ' ' || c == '\t' || c == '\r' || c == '\n')) { ws = false; break; }
                if (ws) continue;
            }
            return t;
        }
    }

    std::string* err_ = nullptr;
};

void emit_xml(const Plist& v, std::string& o) {
    switch (v.type) {
        case Plist::NUL: o += "<string></string>"; break;
        case Plist::BOOL: o += v.b ? "<true/>" : "<false/>"; break;
        case Plist::INT: o += "<integer>"; o += std::to_string(v.i); o += "</integer>"; break;
        case Plist::REAL: o += "<real>"; o += v.s; o += "</real>"; break;
        case Plist::STR: o += "<string>"; o += xml_escape(v.s); o += "</string>"; break;
        case Plist::DATA: o += "<data>"; o += base64_encode(v.data); o += "</data>"; break;
        case Plist::ARRAY:
            o += "<array>";
            for (const auto& e : v.array) emit_xml(e, o);
            o += "</array>";
            break;
        case Plist::DICT:
            o += "<dict>";
            for (const auto& kv : v.dict) {
                o += "<key>";
                o += xml_escape(kv.first);
                o += "</key>";
                emit_xml(kv.second, o);
            }
            o += "</dict>";
            break;
    }
}

}  // namespace

// ===========================================================================
// base64
// ===========================================================================
std::string base64_encode(const Bytes& in) {
    static const char* tbl =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    out.reserve(((in.size() + 2) / 3) * 4);
    size_t i = 0;
    while (i + 2 < in.size()) {
        uint32_t v = ((uint32_t)in[i] << 16) | ((uint32_t)in[i + 1] << 8) | in[i + 2];
        out.push_back(tbl[(v >> 18) & 63]);
        out.push_back(tbl[(v >> 12) & 63]);
        out.push_back(tbl[(v >> 6) & 63]);
        out.push_back(tbl[v & 63]);
        i += 3;
    }
    if (i < in.size()) {
        uint32_t v = (uint32_t)in[i] << 16;
        if (i + 1 < in.size()) v |= (uint32_t)in[i + 1] << 8;
        out.push_back(tbl[(v >> 18) & 63]);
        out.push_back(tbl[(v >> 12) & 63]);
        out.push_back(i + 1 < in.size() ? tbl[(v >> 6) & 63] : '=');
        out.push_back('=');
    }
    return out;
}

Bytes base64_decode(const std::string& in) {
    auto val = [](char c) -> int {
        if (c >= 'A' && c <= 'Z') return c - 'A';
        if (c >= 'a' && c <= 'z') return c - 'a' + 26;
        if (c >= '0' && c <= '9') return c - '0' + 52;
        if (c == '+') return 62;
        if (c == '/') return 63;
        return -1;
    };
    Bytes out;
    int buf = 0, bits = 0;
    for (char c : in) {
        int v = val(c);
        if (v < 0) continue;
        buf = (buf << 6) | v;
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            out.push_back((uint8_t)((buf >> bits) & 0xFF));
        }
    }
    return out;
}

// ===========================================================================
// Plist
// ===========================================================================
Plist Plist::parse_xml(const std::string& xml, std::string* err) {
    XmlParser p(xml);
    p.err_ = err;
    Plist out;
    XmlTok t = p.next_non_text();
    if (t.kind != XmlTok::TAG_OPEN && t.kind != XmlTok::TAG_EMPTY) {
        if (err) *err = "no root tag";
        return out;
    }
    bool sc = false;
    bool ok = p.parse_value_head(t, out, sc);
    if (!ok) {
        if (err) *err = "parse failed";
        return Plist();
    }
    return out;
}

std::string Plist::to_xml() const {
    std::string x =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
        "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" "
        "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
        "<plist version=\"1.0\">";
    emit_xml(*this, x);
    x += "</plist>\n";
    return x;
}

const Plist* Plist::get(const std::string& key) const {
    for (const auto& kv : dict) {
        if (kv.first == key) return &kv.second;
    }
    return nullptr;
}
const std::string* Plist::get_str(const std::string& key) const {
    const Plist* p = get(key);
    if (p && p->type == STR) return &p->s;
    return nullptr;
}
const Plist* Plist::get_dict(const std::string& key) const {
    const Plist* p = get(key);
    if (p && p->type == DICT) return p;
    return nullptr;
}
Plist Plist::make_str(const std::string& v) { Plist p; p.type = STR; p.s = v; return p; }
Plist Plist::make_int(int64_t v) { Plist p; p.type = INT; p.i = v; return p; }
Plist Plist::make_bool(bool v) { Plist p; p.type = BOOL; p.b = v; return p; }
Plist Plist::make_data(const Bytes& v) { Plist p; p.type = DATA; p.data = v; return p; }
Plist Plist::make_dict() { Plist p; p.type = DICT; return p; }
void Plist::set(const std::string& key, Plist v) {
    for (auto& kv : dict) {
        if (kv.first == key) { kv.second = std::move(v); return; }
    }
    dict.emplace_back(key, std::move(v));
}

// ===========================================================================
// TLS server via BoringSSL (libssl.so / libcrypto.so from the Conscrypt APEX)
// ===========================================================================
namespace {

typedef struct bio_st BIO;

struct TlsApi {
    bool ok = false;
    void* libcrypto = nullptr;
    void* libssl = nullptr;
    void* (*TLS_server_method)() = nullptr;
    void* (*SSL_CTX_new)(const void*) = nullptr;
    void (*SSL_CTX_free)(void*) = nullptr;
    int (*SSL_CTX_use_certificate)(void*, void*) = nullptr;
    int (*SSL_CTX_use_PrivateKey)(void*, void*) = nullptr;
    int (*SSL_CTX_check_private_key)(const void*) = nullptr;
    void (*SSL_CTX_set_verify)(void*, int, void*) = nullptr;
    void* (*SSL_new)(void*) = nullptr;
    void (*SSL_free)(void*) = nullptr;
    void (*SSL_set_bio)(void*, void*, void*) = nullptr;
    void (*SSL_set_accept_state)(void*) = nullptr;
    int (*SSL_do_handshake)(void*) = nullptr;
    int (*SSL_get_error)(const void*, int) = nullptr;
    int (*SSL_read)(void*, void*, int) = nullptr;
    int (*SSL_write)(void*, const void*, int) = nullptr;
    void* (*BIO_new)(const void*) = nullptr;
    const void* (*BIO_s_mem)() = nullptr;
    int (*BIO_read)(void*, void*, int) = nullptr;
    int (*BIO_write)(void*, const void*, int) = nullptr;
    long (*BIO_ctrl)(void*, int, long, void*) = nullptr;
    void (*BIO_free)(void*) = nullptr;
    void* (*BIO_new_mem_buf)(const void*, int) = nullptr;
    void* (*PEM_read_bio_X509)(void*, void*, void*, void*) = nullptr;
    void* (*PEM_read_bio_PrivateKey)(void*, void*, void*, void*) = nullptr;
    void (*X509_free)(void*) = nullptr;
    void (*EVP_PKEY_free)(void*) = nullptr;
    unsigned long (*ERR_get_error)() = nullptr;
    void (*ERR_error_string_n)(unsigned long, char*, size_t) = nullptr;
    void (*ERR_clear_error)() = nullptr;
};

TlsApi& tls_api() {
    static TlsApi api;
    static bool tried = false;
    if (tried) return api;
    tried = true;
    const char* dirs[] = {"/apex/com.android.conscrypt/lib64",
                          "/system/lib64"};
    for (const char* dir : dirs) {
        std::string cp = std::string(dir) + "/libcrypto.so";
        void* c = dlopen(cp.c_str(), RTLD_NOW | RTLD_GLOBAL);
        if (!c) continue;
        std::string sp = std::string(dir) + "/libssl.so";
        void* s = dlopen(sp.c_str(), RTLD_NOW | RTLD_GLOBAL);
        if (!s) {
            dlclose(c);
            continue;
        }
        api.libcrypto = c;
        api.libssl = s;
        break;
    }
    if (!api.libssl) return api;
    auto L = [&](void* h, const char* n) { return dlsym(h, n); };
    api.TLS_server_method = (decltype(api.TLS_server_method))L(api.libssl, "TLS_server_method");
    api.SSL_CTX_new = (decltype(api.SSL_CTX_new))L(api.libssl, "SSL_CTX_new");
    api.SSL_CTX_free = (decltype(api.SSL_CTX_free))L(api.libssl, "SSL_CTX_free");
    api.SSL_CTX_use_certificate = (decltype(api.SSL_CTX_use_certificate))L(api.libssl, "SSL_CTX_use_certificate");
    api.SSL_CTX_use_PrivateKey = (decltype(api.SSL_CTX_use_PrivateKey))L(api.libssl, "SSL_CTX_use_PrivateKey");
    api.SSL_CTX_check_private_key = (decltype(api.SSL_CTX_check_private_key))L(api.libssl, "SSL_CTX_check_private_key");
    api.SSL_CTX_set_verify = (decltype(api.SSL_CTX_set_verify))L(api.libssl, "SSL_CTX_set_verify");
    api.SSL_new = (decltype(api.SSL_new))L(api.libssl, "SSL_new");
    api.SSL_free = (decltype(api.SSL_free))L(api.libssl, "SSL_free");
    api.SSL_set_bio = (decltype(api.SSL_set_bio))L(api.libssl, "SSL_set_bio");
    api.SSL_set_accept_state = (decltype(api.SSL_set_accept_state))L(api.libssl, "SSL_set_accept_state");
    api.SSL_do_handshake = (decltype(api.SSL_do_handshake))L(api.libssl, "SSL_do_handshake");
    api.SSL_get_error = (decltype(api.SSL_get_error))L(api.libssl, "SSL_get_error");
    api.SSL_read = (decltype(api.SSL_read))L(api.libssl, "SSL_read");
    api.SSL_write = (decltype(api.SSL_write))L(api.libssl, "SSL_write");
    api.BIO_new = (decltype(api.BIO_new))L(api.libcrypto, "BIO_new");
    api.BIO_s_mem = (decltype(api.BIO_s_mem))L(api.libcrypto, "BIO_s_mem");
    api.BIO_read = (decltype(api.BIO_read))L(api.libcrypto, "BIO_read");
    api.BIO_write = (decltype(api.BIO_write))L(api.libcrypto, "BIO_write");
    api.BIO_ctrl = (decltype(api.BIO_ctrl))L(api.libcrypto, "BIO_ctrl");
    api.BIO_free = (decltype(api.BIO_free))L(api.libcrypto, "BIO_free");
    api.BIO_new_mem_buf = (decltype(api.BIO_new_mem_buf))L(api.libcrypto, "BIO_new_mem_buf");
    api.PEM_read_bio_X509 = (decltype(api.PEM_read_bio_X509))L(api.libcrypto, "PEM_read_bio_X509");
    api.PEM_read_bio_PrivateKey = (decltype(api.PEM_read_bio_PrivateKey))L(api.libcrypto, "PEM_read_bio_PrivateKey");
    api.X509_free = (decltype(api.X509_free))L(api.libcrypto, "X509_free");
    api.EVP_PKEY_free = (decltype(api.EVP_PKEY_free))L(api.libcrypto, "EVP_PKEY_free");
    api.ERR_get_error = (decltype(api.ERR_get_error))L(api.libcrypto, "ERR_get_error");
    api.ERR_error_string_n = (decltype(api.ERR_error_string_n))L(api.libcrypto, "ERR_error_string_n");
    api.ERR_clear_error = (decltype(api.ERR_clear_error))L(api.libcrypto, "ERR_clear_error");
    api.ok = api.TLS_server_method && api.SSL_CTX_new && api.SSL_CTX_use_certificate &&
             api.SSL_CTX_use_PrivateKey && api.SSL_new && api.SSL_set_bio &&
             api.SSL_set_accept_state && api.SSL_do_handshake && api.SSL_read &&
             api.SSL_write && api.BIO_new && api.BIO_s_mem && api.BIO_read &&
             api.BIO_write && api.BIO_ctrl && api.PEM_read_bio_X509 &&
             api.PEM_read_bio_PrivateKey;
    return api;
}

class TlsServer {
public:
    using OutFn = std::function<void(const uint8_t*, size_t)>;
    using PlainFn = std::function<void(const uint8_t*, size_t)>;
    TlsServer() = default;
    ~TlsServer() { close(); }
    TlsServer(const TlsServer&) = delete;
    TlsServer& operator=(const TlsServer&) = delete;

    bool ok() const { return ssl_ != nullptr; }

    bool init(const Bytes& cert_pem, const Bytes& key_pem, const LogFn& log) {
        log_ = log;
        TlsApi& a = tls_api();
        if (!a.ok) {
            if (log_) log_("tls: BoringSSL not available");
            return false;
        }
        ctx_ = a.SSL_CTX_new(a.TLS_server_method());
        if (!ctx_) return false;
        BIO* cb = (BIO*)a.BIO_new_mem_buf(cert_pem.data(), (int)cert_pem.size());
        BIO* kb = (BIO*)a.BIO_new_mem_buf(key_pem.data(), (int)key_pem.size());
        void* cert = cb ? a.PEM_read_bio_X509(cb, nullptr, nullptr, nullptr) : nullptr;
        void* pkey = kb ? a.PEM_read_bio_PrivateKey(kb, nullptr, nullptr, nullptr) : nullptr;
        if (cb) a.BIO_free(cb);
        if (kb) a.BIO_free(kb);
        if (!cert) {
            if (log_) log_("tls: PEM_read_bio_X509 failed");
            a.SSL_CTX_free(ctx_); ctx_ = nullptr;
            return false;
        }
        if (!pkey) {
            if (log_) log_("tls: PEM_read_bio_PrivateKey failed");
            a.X509_free(cert);
            a.SSL_CTX_free(ctx_); ctx_ = nullptr;
            return false;
        }
        int rc1 = a.SSL_CTX_use_certificate(ctx_, cert);
        int rc2 = a.SSL_CTX_use_PrivateKey(ctx_, pkey);
        a.X509_free(cert);
        a.EVP_PKEY_free(pkey);
        if (rc1 != 1 || rc2 != 1) {
            if (log_) log_("tls: use_certificate/use_PrivateKey failed");
            a.SSL_CTX_free(ctx_); ctx_ = nullptr;
            return false;
        }
        if (a.SSL_CTX_set_verify) a.SSL_CTX_set_verify(ctx_, 0 /*SSL_VERIFY_NONE*/, nullptr);
        ssl_ = a.SSL_new(ctx_);
        if (!ssl_) { a.SSL_CTX_free(ctx_); ctx_ = nullptr; return false; }
        rbio_ = a.BIO_new(a.BIO_s_mem());
        wbio_ = a.BIO_new(a.BIO_s_mem());
        if (!rbio_ || !wbio_) { close(); return false; }
        a.SSL_set_bio(ssl_, (BIO*)rbio_, (BIO*)wbio_);
        a.SSL_set_accept_state(ssl_);
        return true;
    }

    // Feed incoming TLS ciphertext; emits plaintext via on_plain and any TLS
    // output bytes via out.
    void feed(const uint8_t* enc, size_t n, const PlainFn& on_plain, const OutFn& out) {
        TlsApi& a = tls_api();
        if (!ssl_) return;
        a.BIO_write((BIO*)rbio_, enc, (int)n);
        pump(on_plain, out);
    }

    bool write_plain(const uint8_t* p, size_t n, const OutFn& out) {
        TlsApi& a = tls_api();
        if (!ssl_) return false;
        int w = a.SSL_write(ssl_, p, (int)n);
        if (w <= 0) {
            int err = a.SSL_get_error(ssl_, w);
            if (err != 2 /*SSL_ERROR_WANT_READ*/ && err != 3 /*WANT_WRITE*/) {
                if (log_) log_("tls: SSL_write error " + std::to_string(err));
                return false;
            }
        }
        flush_out(out);
        return w == (int)n;
    }

    bool handshake_done() const { return handshake_done_; }
    void close() {
        TlsApi& a = tls_api();
        if (ssl_) {
            if (a.SSL_free) a.SSL_free(ssl_);
            ssl_ = nullptr;
        }
        // SSL_set_bio took ownership of rbio_/wbio_ in BoringSSL
        rbio_ = wbio_ = nullptr;
        if (ctx_ && a.SSL_CTX_free) { a.SSL_CTX_free(ctx_); ctx_ = nullptr; }
    }

private:
    void flush_out(const OutFn& out) {
        if (!wbio_) return;
        TlsApi& a = tls_api();
        char buf[4096];
        for (;;) {
            int pend = (int)a.BIO_ctrl((BIO*)wbio_, 10 /*BIO_CTRL_PENDING*/, 0, nullptr);
            if (pend <= 0) break;
            int n = a.BIO_read((BIO*)wbio_, buf, (int)sizeof(buf));
            if (n <= 0) break;
            out((const uint8_t*)buf, (size_t)n);
        }
    }

    void pump(const PlainFn& on_plain, const OutFn& out) {
        TlsApi& a = tls_api();
        if (!ssl_) return;
        if (!handshake_done_) {
            int r = a.SSL_do_handshake(ssl_);
            flush_out(out);
            if (r == 1) {
                handshake_done_ = true;
                if (log_) log_("tls: handshake complete");
            } else {
                int err = a.SSL_get_error(ssl_, r);
                if (err != 2 /*WANT_READ*/ && err != 3 /*WANT_WRITE*/) {
                    if (log_) log_("tls: handshake failed errssl=" + std::to_string(err));
                    failed_ = true;
                }
                if (!handshake_done_) return;
            }
        }
        if (failed_) return;
        char buf[4096];
        for (;;) {
            int n = a.SSL_read(ssl_, buf, (int)sizeof(buf));
            if (n > 0) {
                on_plain((const uint8_t*)buf, (size_t)n);
                continue;
            }
            int err = a.SSL_get_error(ssl_, n);
            if (err == 2 || err == 3) break;  // WANT_READ / WANT_WRITE
            if (log_) log_("tls: SSL_read ended errssl=" + std::to_string(err));
            failed_ = true;
            break;
        }
        flush_out(out);
    }

    void* ctx_ = nullptr;
    void* ssl_ = nullptr;
    void* rbio_ = nullptr;
    void* wbio_ = nullptr;
    bool handshake_done_ = false;
    bool failed_ = false;
    LogFn log_;
};

}  // namespace

// ===========================================================================
// IphoneStack implementation
// ===========================================================================
struct StreamSink {
    virtual ~StreamSink() = default;
    virtual void on_data(const uint8_t* d, size_t n) = 0;
};

using SinkPtr = std::shared_ptr<StreamSink>;

class IphoneStack::Impl {
public:
    SendUsbFn send_usb;
    LogFn log;
    // identity
    Bytes pub_pkcs1_pem;
    Bytes cert_pem, priv_pem;
    Bytes pair_cert_pem;  // DeviceCertificate received in Lockdown Pair
    std::string wifi_addr = "88:70:15:aa:bb:cc";
    bool lockdown_tls = false;
    StartSessionFn start_cb;

    // state flags
    bool mux_ready = false;
    bool lockdown_seen = false;
    bool carkit_opened = false;
    bool iap2_up = false;
    bool iap2_ident = false;
    bool iap2_auth = false;
    bool sess_4301 = false;

    // usbmux incoming buffer
    Bytes mux_rx;
    uint16_t mux_tx_seq = 0;
    uint16_t mux_tx_ack = 0;
    bool version_replied = false;

    // TCP connections
    struct Conn {
        uint16_t host_port = 0;  // host's source port
        uint16_t svc_port = 0;   // our service port (host dest port)
        uint32_t our_seq = 1;    // next TCP seq we will use for data
        uint32_t our_ack = 0;    // next ack value (host seq + len)
        bool syn_sent = false;
        SinkPtr sink;
    };
    std::map<uint16_t, Conn> conns;
    uint16_t carkit_port = 54200;

    // ---- NCM / IPv6 / TCP state ----
    std::function<void(const Bytes&)> ncm_tx;
    std::function<void(const uint8_t*, size_t)> ncm_frame_cb;
    bool tap_mode = false;
    Bytes ncm_rxbuf;
    uint8_t our_mac[6] = {0x02, 0x00, 0x00, 0x00, 0x00, 0x01};
    uint8_t our_ip[16] = {0xfe, 0x80, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x01};
    uint8_t peer_mac[6] = {0, 0, 0, 0, 0, 0};
    bool peer_mac_known = false;
    uint8_t peer_ip[16] = {0};
    bool peer_ip_known = false;
    enum TcpState { TCP_IDLE, TCP_SYN_SENT, TCP_ESTABLISHED, TCP_CLOSED };
    TcpState tcp_state = TCP_IDLE;
    uint16_t tcp_sport = 54202;
    uint16_t tcp_dport = 7000;
    uint32_t tcp_snd_nxt = 0;
    uint32_t tcp_rcv_nxt = 0;
    uint32_t tcp_last_activity = 0;
    Bytes tcp_txbuf;  // unacked / pending retransmission (kept small)
    std::function<void(const uint8_t*, size_t)> tcp_data_cb;
    std::function<void(const std::string&)> tcp_event_cb;
    bool lockdown_tls_ready = false;

    void tcp_event(const std::string& s) { L("tcp: " + s); if (tcp_event_cb) tcp_event_cb(s); }

    Impl(SendUsbFn s, LogFn l) : send_usb(std::move(s)), log(std::move(l)) {}

    void L(const std::string& s) { if (log) log(s); }

    // ------------------------------------------------------------------ mux
    void send_mux_frame(uint32_t proto, uint32_t word8, const Bytes& payload) {
        Bytes f;
        f.reserve(16 + payload.size());
        put_be32(f, proto);
        put_be32(f, (uint32_t)(16 + payload.size()));
        put_be32(f, word8);
        put_be16(f, mux_tx_seq);
        put_be16(f, mux_tx_ack);
        f.insert(f.end(), payload.begin(), payload.end());
        ++mux_tx_seq;
        if (send_usb) send_usb(f);
    }

    // TCP helpers -------------------------------------------------------
    void send_tcp_frame(const Conn& c, uint8_t flags, uint32_t seq, uint32_t ack,
                        const Bytes& payload) {
        Bytes t;
        t.reserve(20 + payload.size());
        put_be16(t, c.svc_port);
        put_be16(t, c.host_port);
        put_be32(t, seq);
        put_be32(t, ack);
        t.push_back(0x50);  // data offset 5
        t.push_back(flags);
        put_be16(t, 512);
        put_be16(t, 0);
        put_be16(t, 0);
        t.insert(t.end(), payload.begin(), payload.end());
        send_mux_frame(6, 0xfaceface, t);
    }

    bool stream_send(uint16_t host_port, const Bytes& data) {
        auto it = conns.find(host_port);
        if (it == conns.end()) return false;
        Conn& c = it->second;
        size_t off = 0;
        while (off < data.size()) {
            size_t chunk = std::min<size_t>(data.size() - off, 16384);
            Bytes part(data.begin() + off, data.begin() + off + chunk);
            send_tcp_frame(c, 0x10, c.our_seq, c.our_ack, part);
            c.our_seq += (uint32_t)chunk;
            off += chunk;
        }
        if (data.empty()) {
            send_tcp_frame(c, 0x10, c.our_seq, c.our_ack, Bytes());
        }
        return true;
    }

    SinkPtr make_sink(uint16_t svc_port, uint16_t host_port);

    // ------------------------------------------------------------------ feed
    void on_usbmux_bytes(const uint8_t* data, size_t len) {
        mux_rx.insert(mux_rx.end(), data, data + len);
        for (;;) {
            if (mux_rx.size() < 16) break;
            uint32_t proto = rd_be32(&mux_rx[0]);
            uint32_t flen = rd_be32(&mux_rx[4]);
            if (flen < 16 || flen > 65536) {
                L("usbmux: bad frame length " + std::to_string(flen) +
                  " (discarding buffer)");
                mux_rx.clear();
                break;
            }
            if (mux_rx.size() < flen) break;
            Bytes payload(mux_rx.begin() + 16, mux_rx.begin() + flen);
            uint32_t word8 = rd_be32(&mux_rx[8]);
            uint16_t seq = rd_be16(&mux_rx[12]);
            uint16_t ack = rd_be16(&mux_rx[14]);
            mux_rx.erase(mux_rx.begin(), mux_rx.begin() + flen);
            on_mux_frame(proto, word8, seq, ack, payload);
        }
    }

    void on_mux_frame(uint32_t proto, uint32_t word8, uint16_t seq, uint16_t ack,
                      const Bytes& payload) {
        mux_tx_ack = seq;
        if (proto == 0) {
            if (!version_replied || true) {
                Bytes v;
                put_be32(v, 0);          // protocol 0
                put_be32(v, 20);         // total length
                put_be32(v, 2);          // USBMUX version 2
                put_be32(v, 0);          // seq/ack
                mux_ready = true;
                version_replied = true;
                L("usbmux: version request -> reply proto=0 len=20 version=2");
                send_mux_frame(0, 2, Bytes(4, 0));
            }
            return;
        }
        if (proto == 2) {
            L("usbmux: setup word8=0x" + hex32(word8) + " payload=" +
              hex(payload));
            return;
        }
        if (proto == 6 || proto == 1) {
            dispatch_tcp(proto, payload);
            return;
        }
        L("usbmux: unhandled proto=" + std::to_string(proto) + " len=" +
          std::to_string(payload.size()));
    }

    static std::string hex(const Bytes& b) {
        std::string s;
        char t[4];
        for (uint8_t c : b) { snprintf(t, sizeof(t), "%02x ", c); s += t; }
        return s;
    }
    static std::string hex32(uint32_t v) {
        char t[16];
        snprintf(t, sizeof(t), "%08x", v);
        return t;
    }

    void dispatch_tcp(uint32_t proto, const Bytes& payload) {
        (void)proto;
        if (payload.size() < 20) {
            L("usbmux tcp: short payload " + std::to_string(payload.size()));
            return;
        }
        uint16_t src = rd_be16(&payload[0]);
        uint16_t dst = rd_be16(&payload[2]);
        uint32_t seq = rd_be32(&payload[4]);
        uint32_t ack = rd_be32(&payload[8]);
        uint8_t doff = (uint8_t)((payload[12] >> 4) & 0x0F) * 4;
        uint8_t flags = payload[13];
        if (doff < 20 || doff > payload.size()) {
            L("usbmux tcp: bad data offset");
            return;
        }
        Bytes data(payload.begin() + doff, payload.end());
        L("usbmux tcp: src=" + std::to_string(src) + " dst=" + std::to_string(dst) +
          " seq=" + std::to_string(seq) + " ack=" + std::to_string(ack) +
          " flags=0x" + hex32(flags) + " len=" + std::to_string(data.size()));

        if (flags & 0x02) {  // SYN
            Conn c;
            c.host_port = src;
            c.svc_port = dst;
            c.our_ack = seq + 1;
            c.our_seq = 1;
            c.sink = make_sink(dst, src);
            if (dst == 62078) lockdown_seen = true;
            if (dst == carkit_port) carkit_opened = true;
            conns[src] = c;
            send_tcp_frame(conns[src], 0x12, 0, seq + 1, Bytes());
            L("usbmux tcp: accepted " + std::to_string(src) + " -> " +
              std::to_string(dst) + (c.sink ? " (service)" : " (no handler)"));
            return;
        }

        auto it = conns.find(src);
        if (it == conns.end()) {
            L("usbmux tcp: data for unknown conn, sending RST");
            Conn tmp;
            tmp.host_port = src;
            tmp.svc_port = dst;
            send_tcp_frame(tmp, 0x14, seq + (uint32_t)data.size(), 0, Bytes());
            return;
        }
        Conn& c = it->second;
        if (flags & 0x04) {  // RST
            conns.erase(it);
            return;
        }
        if (!data.empty()) {
            c.our_ack = seq + (uint32_t)data.size();
            if (c.sink) c.sink->on_data(data.data(), data.size());
            else L("usbmux tcp: " + std::to_string(data.size()) +
                   " bytes to unhandled port " + std::to_string(c.svc_port));
            // ACK back
            if (conns.count(src)) send_tcp_frame(conns[src], 0x10, c.our_seq, c.our_ack, Bytes());
        }
        if (flags & 0x01) {  // FIN
            Bytes empty;
            send_tcp_frame(c, 0x11, c.our_seq, c.our_ack, empty);
            conns.erase(it);
            L("usbmux tcp: conn " + std::to_string(src) + " closed (FIN)");
        }
    }

    // ------------------------------------------------------------ lockdown
    Plist handle_lockdown(const Plist& req, bool& close_after) {
        (void)close_after;
        std::string rq = req.get_str("Request") ? *req.get_str("Request") : "";
        L("lockdown: request=" + rq +
          (req.get_str("Key") ? (" key=" + *req.get_str("Key")) : "") +
          (req.get_str("Service") ? (" service=" + *req.get_str("Service")) : ""));
        Plist resp = Plist::make_dict();
        if (rq == "QueryType") {
            resp.set("Request", Plist::make_str("QueryType"));
            resp.set("Type", Plist::make_str("com.apple.mobile.lockdown"));
        } else if (rq == "SetValue") {
            resp.set("Request", Plist::make_str("SetValue"));
        } else if (rq == "GetValue") {
            std::string key = req.get_str("Key") ? *req.get_str("Key") : "";
            resp.set("Request", Plist::make_str("GetValue"));
            if (key == "DevicePublicKey") {
                resp.set("Key", Plist::make_str(key));
                resp.set("Value", Plist::make_data(pub_pkcs1_pem));
            } else if (key == "WiFiAddress") {
                resp.set("Key", Plist::make_str(key));
                resp.set("Value", Plist::make_str(wifi_addr));
            } else if (key == "DeviceCertificate") {
                resp.set("Key", Plist::make_str(key));
                resp.set("Value", Plist::make_data(cert_pem));
            } else {
                resp.set("Error", Plist::make_str("MissingValue"));
            }
        } else if (rq == "Pair") {
            resp.set("Request", Plist::make_str("Pair"));
            // Accept immediately (no "Trust This Computer" prompt on a daemon).
            const Plist* rec = req.get_dict("PairRecord");
            if (rec) {
                for (const char* k : {"HostCertificate", "DeviceCertificate",
                                      "RootCertificate"}) {
                    const Plist* f = rec->get(k);
                    if (f && f->type == Plist::DATA) {
                        L(std::string("lockdown: pair ") + k + " " +
                          std::to_string(f->data.size()) + " bytes");
                        if (std::string(k) == "DeviceCertificate") {
                            pair_cert_pem = f->data;
                        }
                    }
                }
            }
            L("lockdown: pair accepted");
        } else if (rq == "StartSession") {
            resp.set("Request", Plist::make_str("StartSession"));
            resp.set("EnableSessionSSL", Plist::make_bool(lockdown_tls));
            L("lockdown: StartSession -> EnableSessionSSL=" +
              std::string(lockdown_tls ? "true" : "false"));
        } else if (rq == "StopSession") {
            resp.set("Request", Plist::make_str("StopSession"));
        } else if (rq == "StartService") {
            std::string svc = req.get_str("Service") ? *req.get_str("Service") : "";
            resp.set("Request", Plist::make_str("StartService"));
            if (svc == "com.apple.carkit.service") {
                resp.set("Port", Plist::make_int(carkit_port));
                resp.set("EnableServiceSSL", Plist::make_bool(false));
                L("lockdown: StartService " + svc + " -> Port " +
                  std::to_string(carkit_port));
            } else {
                resp.set("Error", Plist::make_str("InvalidService"));
                L("lockdown: StartService unknown service " + svc);
            }
        } else {
            resp.set("Request", Plist::make_str(rq));
            resp.set("Error", Plist::make_str("UnknownRequest"));
        }
        return resp;
    }

    // ------------------------------------------------------------------ NCM
    static uint32_t csum_add(uint32_t sum, const uint8_t* p, size_t n) {
        while (n >= 2) {
            sum += ((uint32_t)p[0] << 8) | p[1];
            p += 2;
            n -= 2;
        }
        if (n) sum += ((uint32_t)p[0] << 8);
        return sum;
    }
    static uint16_t csum_finish(uint32_t sum) {
        while (sum >> 16) sum = (sum & 0xFFFF) + (sum >> 16);
        return (uint16_t)~sum;
    }

    void ncm_on_eth(const uint8_t* eth, size_t len) {
        if (ncm_frame_cb) {
            ncm_frame_cb(eth, len);
            return;
        }
        if (len < 14) return;
        uint16_t et = (uint16_t)((eth[12] << 8) | eth[13]);
        if (et != 0x86DD) return;
        if (len < 14 + 40) return;
        const uint8_t* ip6 = eth + 14;
        if ((ip6[0] >> 4) != 6) return;
        uint8_t next = ip6[6];
        uint16_t plen = rd_be16(ip6 + 4);
        if ((size_t)plen > len - 54) plen = (uint16_t)(len - 54);
        const uint8_t* pl = ip6 + 40;
        const uint8_t* src = ip6 + 8;
        // learn peer MAC for the peer IP
        if (memcmp(src, peer_ip, 16) == 0) {
            memcpy(peer_mac, eth + 6, 6);
            peer_mac_known = true;
        }
        if (next == 58 && plen >= 8) {
            uint8_t itype = pl[0];
            if (itype == 135 && plen >= 24) {  // Neighbor Solicitation
                const uint8_t* target = pl + 8;
                if (memcmp(target, our_ip, 16) == 0) {
                    send_na(eth + 6);
                }
            }
            return;
        }
        if (next == 6 && plen >= 20) {
            const uint8_t* t = pl;
            uint16_t sport = rd_be16(t + 0);
            uint16_t dport = rd_be16(t + 2);
            uint32_t seq = rd_be32(t + 4);
            uint32_t ack = rd_be32(t + 8);
            uint8_t doff = (uint8_t)((t[12] >> 4) & 0x0F) * 4;
            uint8_t flags = t[13];
            if (doff < 20 || doff > plen) return;
            if (sport != tcp_dport || dport != tcp_sport) return;
            tcp_handle(seq, ack, flags, t + doff, (size_t)plen - doff);
        }
    }

    void send_na(const uint8_t* dst_mac) {
        Bytes icmp(32, 0);
        icmp[0] = 136;  // Neighbor Advertisement
        icmp[1] = 0;
        icmp[4] = 0x60;  // Solicited + Override flags
        memcpy(&icmp[8], our_ip, 16);
        icmp[24] = 2;  // option: target link-layer address
        icmp[25] = 1;
        memcpy(&icmp[26], our_mac, 6);
        // checksum with pseudo header
        uint32_t sum = 0;
        sum = csum_add(sum, our_ip, 16);
        sum = csum_add(sum, peer_ip, 16);
        uint8_t ph[8] = {0, 0, 0, (uint8_t)icmp.size(), 0, 0, 0, 58};
        sum = csum_add(sum, ph, 8);
        sum = csum_add(sum, icmp.data(), icmp.size());
        uint16_t c = csum_finish(sum);
        icmp[2] = (uint8_t)(c >> 8);
        icmp[3] = (uint8_t)c;
        Bytes f;
        f.insert(f.end(), dst_mac, dst_mac + 6);
        f.insert(f.end(), our_mac, our_mac + 6);
        f.push_back(0x86);
        f.push_back(0xDD);
        uint8_t ip6[40] = {0};
        ip6[0] = 0x60;
        ip6[4] = 0;
        ip6[5] = (uint8_t)icmp.size();
        ip6[6] = 58;
        ip6[7] = 255;
        memcpy(ip6 + 8, our_ip, 16);
        memcpy(ip6 + 24, peer_ip, 16);
        f.insert(f.end(), ip6, ip6 + 40);
        f.insert(f.end(), icmp.begin(), icmp.end());
        if (ncm_tx) ncm_tx(f);
        L("ncm: sent Neighbor Advertisement to " + mac_str(dst_mac));
    }

    static std::string mac_str(const uint8_t* m) {
        char b[32];
        snprintf(b, sizeof(b), "%02x:%02x:%02x:%02x:%02x:%02x", m[0], m[1],
                 m[2], m[3], m[4], m[5]);
        return b;
    }

    void ncm_send_ipv6(const uint8_t* dst, uint8_t next, const Bytes& payload) {
        if (!ncm_tx) return;
        if (!peer_mac_known) {
            L("ncm: peer MAC unknown, cannot send");
            return;
        }
        Bytes f;
        f.insert(f.end(), peer_mac, peer_mac + 6);
        f.insert(f.end(), our_mac, our_mac + 6);
        f.push_back(0x86);
        f.push_back(0xDD);
        uint8_t ip6[40] = {0};
        ip6[0] = 0x60;
        ip6[4] = (uint8_t)(payload.size() >> 8);
        ip6[5] = (uint8_t)payload.size();
        ip6[6] = next;
        ip6[7] = 64;
        memcpy(ip6 + 8, our_ip, 16);
        memcpy(ip6 + 24, dst, 16);
        f.insert(f.end(), ip6, ip6 + 40);
        f.insert(f.end(), payload.begin(), payload.end());
        ncm_tx(f);
    }

    void send_tcp_packet(uint8_t flags, uint32_t seq, uint32_t ack,
                         const Bytes& data) {
        Bytes t;
        put_be16(t, tcp_sport);
        put_be16(t, tcp_dport);
        put_be32(t, seq);
        put_be32(t, ack);
        t.push_back(0x50);
        t.push_back(flags);
        put_be16(t, 65535);
        put_be16(t, 0);
        put_be16(t, 0);
        t.insert(t.end(), data.begin(), data.end());
        uint32_t sum = 0;
        sum = csum_add(sum, our_ip, 16);
        sum = csum_add(sum, peer_ip, 16);
        uint8_t ph[8] = {0, 0, 0, (uint8_t)t.size(), 0, 0, 0, 6};
        sum = csum_add(sum, ph, 8);
        sum = csum_add(sum, t.data(), t.size());
        uint16_t c = csum_finish(sum);
        t[16] = (uint8_t)(c >> 8);
        t[17] = (uint8_t)c;
        ncm_send_ipv6(peer_ip, 6, t);
        L("tcp tx: flags=0x" + hex32(flags) + " seq=" + std::to_string(seq) +
          " ack=" + std::to_string(ack) + " len=" + std::to_string(data.size()));
    }

    void tcp_handle(uint32_t seq, uint32_t ack, uint8_t flags, const uint8_t* data,
                    size_t len) {
        L("tcp rx: flags=0x" + hex32(flags) + " seq=" + std::to_string(seq) +
          " ack=" + std::to_string(ack) + " len=" + std::to_string(len) +
          " state=" + std::to_string((int)tcp_state));
        if (flags & 0x04) {
            tcp_state = TCP_CLOSED;
            tcp_event("reset by peer");
            return;
        }
        if (tcp_state == TCP_SYN_SENT && (flags & 0x12) == 0x12) {
            tcp_rcv_nxt = seq + 1;
            tcp_state = TCP_ESTABLISHED;
            send_tcp_packet(0x10, tcp_snd_nxt, tcp_rcv_nxt, Bytes());
            tcp_event("established");
        }
        if (tcp_state == TCP_ESTABLISHED && len > 0) {
            if (seq == tcp_rcv_nxt) {
                tcp_rcv_nxt += (uint32_t)len;
                send_tcp_packet(0x10, tcp_snd_nxt, tcp_rcv_nxt, Bytes());
                if (tcp_data_cb) tcp_data_cb(data, len);
            } else {
                send_tcp_packet(0x10, tcp_snd_nxt, tcp_rcv_nxt, Bytes());
            }
        }
        if (flags & 0x01) {
            tcp_rcv_nxt += 1;
            send_tcp_packet(0x10, tcp_snd_nxt, tcp_rcv_nxt, Bytes());
            tcp_state = TCP_CLOSED;
            tcp_event("fin from peer");
        }
    }

    bool tcp_send_data(const uint8_t* data, size_t len) {
        if (tcp_state != TCP_ESTABLISHED) return false;
        size_t off = 0;
        while (off < len) {
            size_t chunk = std::min<size_t>(len - off, 1400);
            Bytes part(data + off, data + off + chunk);
            send_tcp_packet(0x18 /*PSH|ACK*/, tcp_snd_nxt, tcp_rcv_nxt, part);
            tcp_snd_nxt += (uint32_t)chunk;
            off += chunk;
        }
        return true;
    }

    void begin_tcp_session(const std::string& ip, uint16_t port,
                           const std::string& accessory_id) {
        if (tcp_state == TCP_ESTABLISHED || tcp_state == TCP_SYN_SENT) {
            L("tcp: already active");
            return;
        }
        if (inet_pton(AF_INET6, ip.c_str(), peer_ip) != 1) {
            L("tcp: bad IPv6 target '" + ip + "'");
            return;
        }
        peer_ip_known = true;
        // accessory_id is the accessory's NCM MAC ("8a:70:15:2a:a9:59")
        unsigned m[6];
        if (sscanf(accessory_id.c_str(), "%x:%x:%x:%x:%x:%x", &m[0], &m[1], &m[2],
                   &m[3], &m[4], &m[5]) == 6) {
            for (int i = 0; i < 6; ++i) peer_mac[i] = (uint8_t)m[i];
            peer_mac_known = true;
        }
        tcp_dport = port;
        std::random_device rd;
        tcp_sport = (uint16_t)(40000 + (rd() % 20000));
        uint32_t isn = rd();
        tcp_snd_nxt = isn + 1;
        tcp_rcv_nxt = 0;
        tcp_state = TCP_SYN_SENT;
        send_tcp_packet(0x02, isn, 0, Bytes());
        tcp_event("SYN sent to [" + ip + "]:" + std::to_string(port) +
                  " from port " + std::to_string(tcp_sport) + " peerMac=" +
                  mac_str(peer_mac));
    }

    void ncm_on_raw(const uint8_t* d, size_t n) {
        ncm_rxbuf.insert(ncm_rxbuf.end(), d, d + n);
        for (;;) {
            if (ncm_rxbuf.size() < 12) break;
            // NTB16 NTH16 signature little-endian "NCMH" = 0x484d434e
            if (!(ncm_rxbuf[0] == 0x4E && ncm_rxbuf[1] == 0x43 &&
                  ncm_rxbuf[2] == 0x4D && ncm_rxbuf[3] == 0x48)) {
                ncm_rxbuf.erase(ncm_rxbuf.begin());
                continue;
            }
            uint16_t blocklen = rd_le16(&ncm_rxbuf[8]);
            uint16_t ndp = rd_le16(&ncm_rxbuf[10]);
            if (blocklen < 12 || blocklen > 32764) {
                ncm_rxbuf.erase(ncm_rxbuf.begin());
                continue;
            }
            if (ncm_rxbuf.size() < blocklen) break;
            // walk NDP16 chain
            uint16_t off = ndp;
            int hops = 0;
            while (off != 0 && off + 12 <= blocklen && hops++ < 16) {
                if (!(ncm_rxbuf[off] == 0x4E && ncm_rxbuf[off + 1] == 0x43 &&
                      ncm_rxbuf[off + 2] == 0x4D && ncm_rxbuf[off + 3] == 0x30))
                    break;
                uint16_t ndplen = rd_le16(&ncm_rxbuf[off + 4]);
                uint16_t next = rd_le16(&ncm_rxbuf[off + 6]);
                uint16_t e = (uint16_t)(off + 8);
                uint16_t eend = (uint16_t)std::min<int>(off + ndplen, blocklen);
                while (e + 4 <= eend) {
                    uint16_t idx = rd_le16(&ncm_rxbuf[e]);
                    uint16_t dlen = rd_le16(&ncm_rxbuf[e + 2]);
                    if (idx == 0 && dlen == 0) break;
                    if ((size_t)idx + dlen <= blocklen && dlen > 0) {
                        ncm_on_eth(&ncm_rxbuf[idx], dlen);
                    }
                    e = (uint16_t)(e + 4);
                }
                off = next;
            }
            ncm_rxbuf.erase(ncm_rxbuf.begin(), ncm_rxbuf.begin() + blocklen);
        }
        if (ncm_rxbuf.size() > 65536) ncm_rxbuf.clear();
    }

    // ------------------------------------------------------------------ iAP2
};

// ===========================================================================
// Lockdown stream sink (one per TCP 62078 connection)
// ===========================================================================
namespace {

class LockdownSink : public StreamSink {
public:
    IphoneStack::Impl* impl;
    uint16_t host_port;
    Bytes rx;
    std::unique_ptr<TlsServer> tls;
    bool tls_mode = false;

    LockdownSink(IphoneStack::Impl* im, uint16_t hp) : impl(im), host_port(hp) {}

    void send_wire(const Bytes& b) {
        if (tls_mode && tls) {
            tls->write_plain(b.data(), b.size(),
                             [this](const uint8_t* c, size_t l) {
                                 impl->stream_send(host_port, Bytes(c, c + l));
                             });
        } else {
            impl->stream_send(host_port, b);
        }
    }

    void on_data(const uint8_t* d, size_t n) override {
        if (tls_mode && tls) {
            tls->feed(
                d, n,
                [this](const uint8_t* p, size_t l) { process_plain(p, l); },
                [this](const uint8_t* c, size_t l) {
                    impl->stream_send(host_port, Bytes(c, c + l));
                });
            return;
        }
        process_plain(d, n);
    }

    void process_plain(const uint8_t* d, size_t n) {
        rx.insert(rx.end(), d, d + n);
        for (;;) {
            if (rx.size() < 4) break;
            uint32_t len = rd_be32(&rx[0]);
            if (len == 0 || len > 4 * 1024 * 1024) {
                impl->L("lockdown: invalid length " + std::to_string(len));
                rx.clear();
                break;
            }
            if (rx.size() < 4 + len) break;
            std::string xml(rx.begin() + 4, rx.begin() + 4 + len);
            rx.erase(rx.begin(), rx.begin() + 4 + len);
            std::string err;
            Plist req = Plist::parse_xml(xml, &err);
            if (req.type != Plist::DICT) {
                impl->L("lockdown: plist parse error: " + err);
                continue;
            }
            bool close_after = false;
            Plist resp = impl->handle_lockdown(req, close_after);
            std::string out = resp.to_xml();
            Bytes framed;
            put_be32(framed, (uint32_t)out.size());
            framed.insert(framed.end(), out.begin(), out.end());
            bool enable_tls_after =
                impl->lockdown_tls &&
                req.get_str("Request") &&
                *req.get_str("Request") == "StartSession";
            send_wire(framed);
            if (enable_tls_after && !tls_mode) {
                Bytes cert = impl->pair_cert_pem.empty() ? impl->cert_pem
                                                         : impl->pair_cert_pem;
                tls.reset(new TlsServer());
                iphone_stack::LogFn lg = [this](const std::string& s) {
                    impl->L(s);
                };
                if (tls->init(cert, impl->priv_pem, lg)) {
                    tls_mode = true;
                    impl->L("lockdown: switched to TLS (cert " +
                            std::to_string(cert.size()) + "B)");
                } else {
                    impl->L("lockdown: TLS init failed");
                    tls.reset();
                }
            }
        }
    }
};

// ===========================================================================
// iAP2 device-side sink (one per carkit TCP connection)
// ===========================================================================
class Iap2DeviceSink : public StreamSink {
public:
    IphoneStack::Impl* impl;
    uint16_t host_port;

    Bytes rx;
    // link state
    bool syn_acked = false;
    bool started_1d00 = false;
    uint8_t our_seq = 207;      // last sequence we sent (207 = SYN|ACK)
    uint8_t last_rx = 99;       // last in-order host sequence we got
    // csm state
    bool sent_1d00 = false, sent_1d02 = false, sent_aa00 = false;
    bool sent_aa05 = false, sent_4e0b = false, sent_4300 = false;
    Bytes accessory_cert;
    Bytes challenge;

    Iap2DeviceSink(IphoneStack::Impl* im, uint16_t hp) : impl(im), host_port(hp) {}

    void on_data(const uint8_t* d, size_t n) override {
        rx.insert(rx.end(), d, d + n);
        for (;;) {
            // resync to FF 5A
            size_t i = 0;
            while (i + 1 < rx.size() && !(rx[i] == 0xFF && rx[i + 1] == 0x5A)) ++i;
            if (i > 0) rx.erase(rx.begin(), rx.begin() + i);
            if (rx.size() < 9) break;
            uint16_t flen = rd_be16(&rx[2]);
            if (flen < 9) {
                rx.erase(rx.begin());
                continue;
            }
            if (rx.size() < flen) break;
            // header checksum
            uint8_t sum = 0;
            for (int k = 0; k < 9; ++k) sum = (uint8_t)(sum + rx[k]);
            if (sum != 0) {
                impl->L("iap2: bad header checksum, resync");
                rx.erase(rx.begin());
                continue;
            }
            uint8_t ctrl = rx[4];
            uint8_t seq = rx[5];
            uint8_t ackb = rx[6];
            uint8_t sess = rx[7];
            Bytes payload;
            if (flen > 9) {
                uint8_t psum = 0;
                for (size_t k = 9; k < flen; ++k) psum = (uint8_t)(psum + rx[k]);
                if (psum != 0) {
                    impl->L("iap2: bad payload checksum, dropping frame");
                    rx.erase(rx.begin(), rx.begin() + flen);
                    continue;
                }
                payload.assign(rx.begin() + 9, rx.begin() + flen - 1);
            }
            rx.erase(rx.begin(), rx.begin() + flen);
            handle_frame(ctrl, seq, ackb, sess, payload);
        }
    }

    // ---- link send helpers ----
    void send_link(uint8_t ctrl, uint8_t seq, uint8_t ack, uint8_t sess,
                   const Bytes* payload) {
        Bytes f;
        uint16_t total = (uint16_t)(9 + (payload ? payload->size() + 1 : 0));
        f.push_back(0xFF);
        f.push_back(0x5A);
        put_be16(f, total);
        f.push_back(ctrl);
        f.push_back(seq);
        f.push_back(ack);
        f.push_back(sess);
        uint8_t hs = 0;
        for (int k = 0; k < 8; ++k) hs = (uint8_t)(hs + f[k]);
        f.push_back((uint8_t)(0 - hs));
        if (payload) {
            f.insert(f.end(), payload->begin(), payload->end());
            uint8_t ps = 0;
            for (uint8_t c : *payload) ps = (uint8_t)(ps + c);
            f.push_back((uint8_t)(0 - ps));
        }
        impl->stream_send(host_port, f);
    }

    void send_ack() { send_link(0x40, our_seq, last_rx, 0, nullptr); }

    void send_csm(uint16_t msg_id, const Bytes& body) {
        Bytes msg;
        msg.push_back(0x40);
        msg.push_back(0x40);
        put_be16(msg, (uint16_t)(6 + body.size()));
        put_be16(msg, msg_id);
        msg.insert(msg.end(), body.begin(), body.end());
        ++our_seq;
        send_link(0x40, our_seq, last_rx, 10, &msg);
        impl->L("iap2 tx: csm 0x" + hex16(msg_id) + " frame=" +
                std::to_string(msg.size()) + "B");
    }

    static std::string hex16(uint16_t v) {
        char t[8];
        snprintf(t, sizeof(t), "%04x", v);
        return t;
    }

    static void tlv(Bytes& out, uint16_t param, const Bytes& value) {
        put_be16(out, (uint16_t)(4 + value.size()));
        put_be16(out, param);
        out.insert(out.end(), value.begin(), value.end());
    }
    static Bytes strval(const std::string& s) {
        Bytes v(s.begin(), s.end());
        v.push_back(0);
        return v;
    }

    // Sync payload advertised by the device (19 bytes: 10 fixed + 3 sessions)
    Bytes sync_payload() const {
        Bytes p;
        p.push_back(0x01);          // version
        p.push_back(0x1E);          // maxOutgoing 30
        put_be16(p, 0x1000);        // maxLength 4096
        put_be16(p, 4000);          // retransmission timeout
        put_be16(p, 500);           // acknowledgement timeout
        p.push_back(4);             // max retransmissions
        p.push_back(3);             // max acknowledgements
        p.push_back(10); p.push_back(0); p.push_back(1);  // control session
        p.push_back(11); p.push_back(0); p.push_back(1);  // EA session
        p.push_back(12); p.push_back(0); p.push_back(1);  // file transfer
        return p;
    }

    void handle_frame(uint8_t ctrl, uint8_t seq, uint8_t ack, uint8_t sess,
                      const Bytes& payload) {
        (void)ack;
        if (ctrl & 0x10) {  // reset
            impl->L("iap2: reset from host");
            return;
        }
        if ((ctrl & 0x80) && payload.size() >= 10) {
            // SYN: reply SYN|ACK
            last_rx = seq;
            Bytes sp = sync_payload();
            send_link(0xC0, our_seq, last_rx, 0, &sp);
            syn_acked = true;
            impl->iap2_up = true;
            impl->L("iap2: host SYN seq=" + std::to_string(seq) +
                    " -> SYN|ACK seq=" + std::to_string(our_seq));
            return;
        }
        if (!payload.empty()) {
            last_rx = seq;
            if (sess == 10) {
                handle_csm(payload);
            } else {
                // other sessions (EA / file transfer): acknowledge only
                send_link(0x40, our_seq, last_rx, 0, nullptr);
            }
        }
        if ((ctrl & 0x40) && payload.empty() && syn_acked && !started_1d00) {
            started_1d00 = true;
            start_identification();
        }
    }

    void start_identification() {
        // 0x1d00 StartIdentification (device -> accessory)
        send_csm(0x1d00, Bytes());
        sent_1d00 = true;
    }

    void handle_csm(const Bytes& payload) {
        size_t off = 0;
        while (off + 6 <= payload.size()) {
            if (payload[off] != 0x40 || payload[off + 1] != 0x40) {
                impl->L("iap2: csm missing 4040 sync at " + std::to_string(off));
                return;
            }
            uint16_t mlen = rd_be16(&payload[off + 2]);
            if (mlen < 6 || off + mlen > payload.size()) {
                impl->L("iap2: csm bad message length " + std::to_string(mlen));
                return;
            }
            uint16_t mid = rd_be16(&payload[off + 4]);
            Bytes body(payload.begin() + off + 6, payload.begin() + off + mlen);
            handle_msg(mid, body);
            off += mlen;
        }
    }

    void handle_msg(uint16_t mid, const Bytes& body) {
        impl->L("iap2 rx: csm 0x" + hex16(mid) + " body=" +
                std::to_string(body.size()) + "B");
        if (mid == 0x1d01) {
            // IdentificationInformation from accessory
            impl->iap2_ident = true;
            if (!sent_1d02) {
                sent_1d02 = true;
                send_csm(0x1d02, Bytes());
            }
            if (!sent_aa00) {
                sent_aa00 = true;
                send_csm(0xaa00, Bytes());
            }
        } else if (mid == 0xaa01) {
            // AuthenticationCertificate: TLV param 0 = certificate data
            accessory_cert.clear();
            if (body.size() >= 4) {
                uint16_t tlen = rd_be16(&body[0]);
                if (tlen >= 4 && tlen <= body.size()) {
                    accessory_cert.assign(body.begin() + 4, body.begin() + tlen);
                }
            }
            impl->L("iap2: accessory cert " +
                    std::to_string(accessory_cert.size()) + "B");
            // RequestAuthenticationChallengeResponse: 32-byte challenge
            challenge.resize(32);
            std::random_device rd;
            for (auto& b : challenge) b = (uint8_t)(rd() & 0xFF);
            Bytes tl;
            tlv(tl, 0x0000, challenge);
            send_csm(0xaa02, tl);
        } else if (mid == 0xaa03) {
            // AuthenticationResponse (signature) -- accept without verification
            Bytes tl;
            Bytes sig;
            if (body.size() >= 4) {
                uint16_t tlen = rd_be16(&body[0]);
                if (tlen >= 4 && tlen <= body.size()) {
                    sig.assign(body.begin() + 4, body.begin() + tlen);
                }
            }
            impl->L("iap2: auth response " + std::to_string(sig.size()) + "B");
            impl->iap2_auth = true;
            if (!sent_aa05) {
                sent_aa05 = true;
                send_csm(0xaa05, Bytes());
            }
            if (!sent_4e0b) {
                sent_4e0b = true;
                // DeviceTimeUpdate: three params (approx)
                Bytes tl;
                Bytes t;
                auto now = (uint64_t)std::chrono::duration_cast<std::chrono::seconds>(
                               std::chrono::system_clock::now().time_since_epoch())
                               .count();
                for (int i = 0; i < 8; ++i) t.push_back((uint8_t)(now >> (8 * i)));
                tlv(tl, 0x0000, t);
                Bytes tz;
                tz.push_back(0); tz.push_back(0);
                tlv(tl, 0x0001, tz);
                Bytes dst;
                dst.push_back(0);
                tlv(tl, 0x0002, dst);
                send_csm(0x4e0b, tl);
            }
            if (!sent_4300) {
                sent_4300 = true;
                send_carplay_availability();
            }
        } else if (mid == 0x4301) {
            parse_start_session(body);
        } else if (mid == 0xaa05) {
            impl->L("iap2: host AuthenticationSucceeded");
        } else {
            // ignore everything else
        }
    }

    void send_carplay_availability() {
        Bytes inner;
        Bytes avail;
        avail.push_back(0x01);
        tlv(inner, 0x0000, avail);  // wiredAvailable
        std::string udid = "00008150001E63643603C01C";
        tlv(inner, 0x0001, strval(udid));  // usbIdentifier
        Bytes tl;
        tlv(tl, 0x0000, inner);  // param 0 group
        send_csm(0x4300, tl);
    }

    void parse_start_session(const Bytes& body) {
        std::string ip, devid, pubkey, srcver;
        uint32_t port = 0;
        size_t off = 0;
        while (off + 4 <= body.size()) {
            uint16_t tlen = rd_be16(&body[off]);
            uint16_t param = rd_be16(&body[off + 2]);
            if (tlen < 4 || off + tlen > body.size()) break;
            Bytes val(body.begin() + off + 4, body.begin() + off + tlen);
            off += tlen;
            auto cut0 = [](const Bytes& b) {
                size_t n = 0;
                while (n < b.size() && b[n] != 0) ++n;
                return std::string((const char*)b.data(), n);
            };
            if (param == 0x0000) {
                // group of sub-TLVs; param 0 = wiredIP string
                size_t so = 0;
                while (so + 4 <= val.size()) {
                    uint16_t sl = rd_be16(&val[so]);
                    uint16_t sp = rd_be16(&val[so + 2]);
                    if (sl < 4 || so + sl > val.size()) break;
                    Bytes sv(val.begin() + so + 4, val.begin() + so + sl);
                    if (sp == 0x0000) ip = cut0(sv);
                    so += sl;
                }
            } else if (param == 0x0002 && val.size() >= 4) {
                port = rd_be32(&val[0]);
            } else if (param == 0x0003) {
                devid = cut0(val);
            } else if (param == 0x0004) {
                pubkey = cut0(val);
            } else if (param == 0x0005) {
                srcver = cut0(val);
            }
        }
        impl->sess_4301 = true;
        impl->L("iap2: 0x4301 CarPlayStartSession wiredIP=" + ip + " port=" +
                std::to_string(port) + " accessoryId=" + devid +
                " publicKey=" + pubkey + " sourceVersion=" + srcver);
        if (impl->start_cb) impl->start_cb(ip, (uint16_t)port, devid, pubkey);
        if (!impl->tap_mode && !ip.empty() && port != 0) {
            impl->begin_tcp_session(ip, (uint16_t)port, devid);
        }
    }
};

}  // namespace

SinkPtr IphoneStack::Impl::make_sink(uint16_t svc_port, uint16_t host_port) {
    if (svc_port == 62078) {
        return std::make_shared<LockdownSink>(this, host_port);
    }
    if (svc_port == carkit_port) {
        return std::make_shared<Iap2DeviceSink>(this, host_port);
    }
    return nullptr;
}

// ===========================================================================
// IphoneStack public API
// ===========================================================================
IphoneStack::IphoneStack(SendUsbFn send_usb, LogFn log)
    : impl_(new Impl(std::move(send_usb), std::move(log))) {}
IphoneStack::~IphoneStack() = default;

void IphoneStack::on_usbmux_bytes(const uint8_t* data, size_t len) {
    impl_->on_usbmux_bytes(data, len);
}

void IphoneStack::on_ncm_frame(const uint8_t* eth, size_t len) {
    impl_->ncm_on_eth(eth, len);
}

void IphoneStack::set_ncm_tx(NcmTxFn fn) { impl_->ncm_tx = std::move(fn); }

void IphoneStack::set_ncm_frame_cb(NcmFrameCb cb) {
    impl_->tap_mode = (cb != nullptr);
    impl_->ncm_frame_cb = std::move(cb);
}

void IphoneStack::send_ncm_frame(const uint8_t* eth, size_t len) {
    if (impl_->ncm_tx) {
        Bytes f(eth, eth + len);
        impl_->ncm_tx(f);
    }
}

void IphoneStack::on_ncm_raw(const uint8_t* ntb, size_t len) {
    impl_->ncm_on_raw(ntb, len);
}

void IphoneStack::start_ipv6_tcp(const std::string& peer_ip, uint16_t port,
                                const std::string& peer_mac) {
    impl_->begin_tcp_session(peer_ip, port, peer_mac);
}

void IphoneStack::set_tcp_data_cb(TcpDataFn cb) {
    impl_->tcp_data_cb = std::move(cb);
}
void IphoneStack::set_tcp_event_cb(TcpEventFn cb) {
    impl_->tcp_event_cb = std::move(cb);
}
bool IphoneStack::tcp_send(const uint8_t* data, size_t len) {
    return impl_->tcp_send_data(data, len);
}
bool IphoneStack::tcp_connected() const {
    return impl_->tcp_state == Impl::TCP_ESTABLISHED;
}
std::string IphoneStack::tcp_state() const {
    switch (impl_->tcp_state) {
        case Impl::TCP_IDLE: return "idle";
        case Impl::TCP_SYN_SENT: return "syn_sent";
        case Impl::TCP_ESTABLISHED: return "established";
        case Impl::TCP_CLOSED: return "closed";
    }
    return "?";
}

void IphoneStack::set_identity(const Bytes& pub_pkcs1_pem,
                               const std::string& wifi_addr,
                               const Bytes& cert_pem, const Bytes& priv_pem) {
    impl_->pub_pkcs1_pem = pub_pkcs1_pem;
    if (!wifi_addr.empty()) impl_->wifi_addr = wifi_addr;
    impl_->cert_pem = cert_pem;
    impl_->priv_pem = priv_pem;
}

void IphoneStack::set_start_session_cb(StartSessionFn cb) {
    impl_->start_cb = std::move(cb);
}

void IphoneStack::set_lockdown_tls(bool enable) { impl_->lockdown_tls = enable; }

bool IphoneStack::mux_ready() const { return impl_->mux_ready; }
bool IphoneStack::lockdown_seen() const { return impl_->lockdown_seen; }
bool IphoneStack::carkit_service_opened() const { return impl_->carkit_opened; }
bool IphoneStack::iap2_link_up() const { return impl_->iap2_up; }
bool IphoneStack::iap2_identified() const { return impl_->iap2_ident; }
bool IphoneStack::iap2_authenticated() const { return impl_->iap2_auth; }
bool IphoneStack::session_4301() const { return impl_->sess_4301; }

std::string IphoneStack::status() const {
    std::string s;
    s += "mux=" + std::string(impl_->mux_ready ? "up" : "down");
    s += " lockd=" + std::string(impl_->lockdown_seen ? "seen" : "no");
    s += " carkit=" + std::string(impl_->carkit_opened ? "open" : "no");
    s += " iap2=" + std::string(impl_->iap2_up ? "up" : "no");
    s += " ident=" + std::string(impl_->iap2_ident ? "yes" : "no");
    s += " auth=" + std::string(impl_->iap2_auth ? "yes" : "no");
    s += " 4301=" + std::string(impl_->sess_4301 ? "yes" : "no");
    return s;
}

// ===========================================================================
// Loopback selftest: acts as the receiver/host talking to IphoneStack
// ===========================================================================
namespace {

struct TestHost {
    std::vector<Bytes> rx_frames;
    IphoneStack* stack = nullptr;
    uint16_t mux_seq = 0;
    uint16_t mux_ack = 0;
    int fails = 0;

    void send_mux(uint32_t proto, uint32_t word8, const Bytes& payload) {
        Bytes f;
        put_be32(f, proto);
        put_be32(f, (uint32_t)(16 + payload.size()));
        put_be32(f, word8);
        put_be16(f, mux_seq);
        put_be16(f, mux_ack);
        f.insert(f.end(), payload.begin(), payload.end());
        ++mux_seq;
        stack->on_usbmux_bytes(f.data(), f.size());
    }

    // extracts and consumes all queued frames
    std::vector<Bytes> drain() {
        std::vector<Bytes> out;
        out.swap(rx_frames);
        return out;
    }

    void check(bool cond, const std::string& what) {
        printf("  [%s] %s\n", cond ? "PASS" : "FAIL", what.c_str());
        if (!cond) ++fails;
    }

    // host tcp connection emulation for one service
    struct HostTcp {
        TestHost* h = nullptr;
        uint16_t src = 0, dst = 0;
        uint32_t seq = 0, ack = 0;
        Bytes rx_stream;
        std::vector<uint8_t> flags_seen;
    };
};

}  // namespace

int run_iphone_stack_selftest() {
    setvbuf(stdout, nullptr, _IONBF, 0);
    printf("=== iphone_stack selftest ===\n");
    std::vector<Bytes> to_host;
    IphoneStack stack(
        [&](const Bytes& f) { to_host.push_back(f); },
        [](const std::string& s) { printf("  [stack] %s\n", s.c_str()); });
    stack.set_identity(Bytes{'-', '-', '-', 'B', 'E', 'G'}, "88:70:15:aa:bb:cc",
                       Bytes{}, Bytes{});
    std::string got_ip;
    uint16_t got_port = 0;
    stack.set_start_session_cb(
        [&](const std::string& ip, uint16_t port, const std::string&,
            const std::string&) { got_ip = ip; got_port = port; });

    int fails = 0;
    auto check = [&](bool c, const std::string& w) {
        printf("  [%s] %s\n", c ? "PASS" : "FAIL", w.c_str());
        if (!c) ++fails;
    };

    uint16_t mseq = 0;
    auto send_mux = [&](uint32_t proto, uint32_t word8, const Bytes& payload) {
        Bytes f;
        put_be32(f, proto);
        put_be32(f, (uint32_t)(16 + payload.size()));
        put_be32(f, word8);
        put_be16(f, mseq++);
        put_be16(f, 0);
        f.insert(f.end(), payload.begin(), payload.end());
        stack.on_usbmux_bytes(f.data(), f.size());
    };
    auto take_frames = [&]() {
        std::vector<Bytes> v;
        v.swap(to_host);
        return v;
    };

    // --- 1. USBMUX version ---
    {
        Bytes v;
        put_be32(v, 0);
        put_be32(v, 20);
        put_be32(v, 2);
        put_be32(v, 0);
        send_mux(0, 0, v);
        auto fr = take_frames();
        bool ok = !fr.empty() && fr[0].size() == 20 && rd_be32(&fr[0][0]) == 0 &&
                  rd_be32(&fr[0][4]) == 20 && rd_be32(&fr[0][8]) == 2;
        check(ok, "usbmux version reply proto=0 len=20 version=2");
    }

    // --- 2. host TCP connection helper ---
    struct TcpConn {
        uint16_t src, dst;
        uint32_t seq = 0, ack = 0;
        Bytes stream;
    };
    std::vector<TcpConn> conns;
    auto find_conn = [&](uint16_t sp) -> TcpConn* {
        for (auto& c : conns)
            if (c.src == sp) return &c;
        return nullptr;
    };
    auto send_tcp = [&](TcpConn& c, uint8_t flags, const Bytes& payload) {
        Bytes t;
        put_be16(t, c.src);
        put_be16(t, c.dst);
        put_be32(t, c.seq);
        put_be32(t, c.ack);
        t.push_back(0x50);
        t.push_back(flags);
        put_be16(t, 512);
        put_be16(t, 0);
        put_be16(t, 0);
        t.insert(t.end(), payload.begin(), payload.end());
        send_mux(6, 0xfaceface, t);
        c.seq += (uint32_t)payload.size();
        if (flags & 0x02) c.seq += 1;
    };
    // parse phone->host frames, update conn ack and stream, return list of tcp replies
    auto pump = [&]() {
        auto fr = take_frames();
        for (const auto& f : fr) {
            uint32_t proto = rd_be32(&f[0]);
            if (proto != 6) continue;
            const uint8_t* t = &f[16];
            uint16_t srcp = rd_be16(t + 0);  // service port (phone side)
            uint16_t dstp = rd_be16(t + 2);  // host source port
            uint32_t seq = rd_be32(t + 4);
            uint32_t ack = rd_be32(t + 8);
            uint8_t doff = (uint8_t)((t[12] >> 4) & 0xF) * 4;
            uint8_t flags = t[13];
            Bytes data(t + doff, t + (f.size() - 16));
            TcpConn* c = find_conn(dstp);
            printf("  [host] tcp from=%u to=%u ack=%u flags=0x%02x len=%zu\n",
                   srcp, dstp, ack, flags, data.size());
            if (c) {
                c->ack = ack;
                if (!data.empty()) c->stream.insert(c->stream.end(), data.begin(), data.end());
            }
            (void)seq;
        }
    };
    auto tcp_connect = [&](uint16_t src, uint16_t dst) -> TcpConn& {
        conns.push_back(TcpConn{src, dst, 0, 0, {}});
        TcpConn& c = conns.back();
        send_tcp(c, 0x02, {});
        pump();
        // expect SYN|ACK: ack should be 1
        bool ok = c.ack == 1;
        check(ok, "tcp SYN|ACK for port " + std::to_string(dst));
        c.seq = 1;
        send_tcp(c, 0x10, {});
        return c;
    };

    // --- 3. Lockdown over TCP 62078 ---
    TcpConn& lock = tcp_connect(1, 62078);
    auto lock_req = [&](const Plist& req) -> Plist {
        std::string xml = req.to_xml();
        Bytes framed;
        put_be32(framed, (uint32_t)xml.size());
        framed.insert(framed.end(), xml.begin(), xml.end());
        send_tcp(lock, 0x10, framed);
        pump();
        // read framed plist from stream
        if (lock.stream.size() < 4) return Plist();
        uint32_t len = rd_be32(&lock.stream[0]);
        if (lock.stream.size() < 4 + len) return Plist();
        std::string rx(lock.stream.begin() + 4, lock.stream.begin() + 4 + len);
        lock.stream.erase(lock.stream.begin(), lock.stream.begin() + 4 + len);
        Plist p = Plist::parse_xml(rx);
        return p;
    };
    {
        Plist r1 = Plist::make_dict();
        r1.set("Label", Plist::make_str("test"));
        r1.set("Request", Plist::make_str("SetValue"));
        r1.set("Key", Plist::make_str("UntrustedHostBUID"));
        r1.set("Value", Plist::make_str("BUID-TEST"));
        Plist p = lock_req(r1);
        check(p.get("Error") == nullptr, "lockdown SetValue accepted");

        Plist r2 = Plist::make_dict();
        r2.set("Request", Plist::make_str("GetValue"));
        r2.set("Key", Plist::make_str("DevicePublicKey"));
        p = lock_req(r2);
        check(p.get("Value") && p.get("Value")->type == Plist::DATA &&
                  !p.get("Value")->data.empty(),
              "lockdown GetValue DevicePublicKey -> data");

        Plist r3 = Plist::make_dict();
        r3.set("Request", Plist::make_str("GetValue"));
        r3.set("Key", Plist::make_str("WiFiAddress"));
        p = lock_req(r3);
        check(p.get("Value") && p.get("Value")->type == Plist::STR,
              "lockdown GetValue WiFiAddress -> text");

        Plist r4 = Plist::make_dict();
        r4.set("Request", Plist::make_str("Pair"));
        r4.set("Label", Plist::make_str("test"));
        p = lock_req(r4);
        check(p.get("Error") == nullptr, "lockdown Pair accepted");

        Plist r5 = Plist::make_dict();
        r5.set("Request", Plist::make_str("StartSession"));
        r5.set("HostID", Plist::make_str("host-uuid"));
        r5.set("SystemBUID", Plist::make_str("BUID-TEST"));
        p = lock_req(r5);
        check(p.get("EnableSessionSSL") && p.get("EnableSessionSSL")->type == Plist::BOOL,
              "lockdown StartSession -> EnableSessionSSL bool");

        Plist r6 = Plist::make_dict();
        r6.set("Request", Plist::make_str("StartService"));
        r6.set("Service", Plist::make_str("com.apple.carkit.service"));
        p = lock_req(r6);
        uint16_t port = (p.get("Port") && p.get("Port")->type == Plist::INT)
                            ? (uint16_t)p.get("Port")->i : 0;
        check(port != 0, "lockdown StartService carkit -> Port " + std::to_string(port));

        // --- 4. carkit iAP2 exchange ---
        TcpConn& ck = tcp_connect(2, port);
        auto ck_read_link = [&]() -> Bytes {
            // wait for one link frame in ck.stream (bounded)
            for (int tries = 0; tries < 50; ++tries) {
                for (size_t i = 0; i + 1 < ck.stream.size(); ++i) {
                    if (ck.stream[i] == 0xFF && ck.stream[i + 1] == 0x5A) {
                        if (ck.stream.size() < i + 9) break;
                        uint16_t flen = rd_be16(&ck.stream[i + 2]);
                        if (ck.stream.size() < i + flen) break;
                        Bytes fr(ck.stream.begin() + i, ck.stream.begin() + i + flen);
                        ck.stream.erase(ck.stream.begin(), ck.stream.begin() + i + flen);
                        return fr;
                    }
                }
                pump();
                if (to_host.empty() && ck.stream.empty()) {
                    usleep(10000);
                }
            }
            return Bytes();
        };
        auto make_link = [&](uint8_t ctrl, uint8_t seq, uint8_t ack, uint8_t sess,
                             const Bytes& payload) -> Bytes {
            Bytes f;
            f.push_back(0xFF); f.push_back(0x5A);
            put_be16(f, (uint16_t)(9 + (payload.empty() ? 0 : payload.size() + 1)));
            f.push_back(ctrl); f.push_back(seq); f.push_back(ack); f.push_back(sess);
            uint8_t hs = 0;
            for (int k = 0; k < 8; ++k) hs = (uint8_t)(hs + f[k]);
            f.push_back((uint8_t)(0 - hs));
            if (!payload.empty()) {
                f.insert(f.end(), payload.begin(), payload.end());
                uint8_t ps = 0;
                for (uint8_t b : payload) ps = (uint8_t)(ps + b);
                f.push_back((uint8_t)(0 - ps));
            }
            return f;
        };
        auto sync_pl = [&]() -> Bytes {
            Bytes p;
            p.push_back(1);
            p.push_back(30);
            put_be16(p, 4096);
            put_be16(p, 4000);
            put_be16(p, 500);
            p.push_back(4); p.push_back(3);
            p.push_back(10); p.push_back(0); p.push_back(1);
            p.push_back(11); p.push_back(0); p.push_back(1);
            p.push_back(12); p.push_back(0); p.push_back(1);
            return p;
        };
        uint8_t hseq = 99;
        Bytes syn = make_link(0x80, hseq, 0, 0, sync_pl());
        send_tcp(ck, 0x10, syn);
        pump();
        Bytes r = ck_read_link();
        bool synack_ok = r.size() == 29 && r[4] == 0xC0 && rd_be16(&r[2]) == 29;
        check(synack_ok, "iap2 SYN -> SYN|ACK (len 29, ctrl 0xC0)");
        uint8_t dev_seq = r.size() > 5 ? r[5] : 0;
        // host ACK
        hseq = 100;
        send_tcp(ck, 0x10, make_link(0x40, hseq, dev_seq, 0, {}));
        pump();
        // expect 0x1d00
        Bytes m = ck_read_link();
        auto csm_id = [](const Bytes& lf) -> uint16_t {
            if (lf.size() < 9 + 6) return 0;
            return rd_be16(&lf[9 + 4]);
        };
        check(m.size() > 14 && csm_id(m) == 0x1d00, "device 0x1d00 StartIdentification");
        dev_seq = m.size() > 5 ? m[5] : dev_seq;
        // host sends 0x1d01 IdentificationInformation (fake)
        Bytes csm1;
        csm1.push_back(0x40); csm1.push_back(0x40); put_be16(csm1, 6 + 8);
        put_be16(csm1, 0x1d01);
        put_be16(csm1, 8); put_be16(csm1, 0); csm1.push_back('a'); csm1.push_back('b'); csm1.push_back(0); csm1.push_back(0);
        hseq = (uint8_t)(hseq + 1);
        send_tcp(ck, 0x10, make_link(0x40, hseq, dev_seq, 10, csm1));
        pump();
        Bytes m2 = ck_read_link();
        check(m2.size() > 14 && csm_id(m2) == 0x1d02, "device 0x1d02 IdentificationAccepted");
        dev_seq = m2[5];
        Bytes m3 = ck_read_link();
        check(m3.size() > 14 && csm_id(m3) == 0xaa00, "device 0xaa00 RequestAuthCertificate");
        dev_seq = m3[5];
        // host sends 0xaa01 cert
        Bytes csm2;
        csm2.push_back(0x40); csm2.push_back(0x40); put_be16(csm2, 6 + 4 + 100);
        put_be16(csm2, 0xaa01);
        put_be16(csm2, 104); put_be16(csm2, 0);
        csm2.insert(csm2.end(), 100, 0xAB);
        hseq++;
        send_tcp(ck, 0x10, make_link(0x40, hseq, dev_seq, 10, csm2));
        pump();
        Bytes m4 = ck_read_link();
        check(m4.size() > 14 && csm_id(m4) == 0xaa02, "device 0xaa02 RequestAuthChallengeResponse");
        dev_seq = m4[5];
        // host sends 0xaa03 signature
        Bytes csm3;
        csm3.push_back(0x40); csm3.push_back(0x40); put_be16(csm3, 6 + 68);
        put_be16(csm3, 0xaa03);
        put_be16(csm3, 68); put_be16(csm3, 0);
        csm3.insert(csm3.end(), 64, 0xCD);
        hseq++;
        send_tcp(ck, 0x10, make_link(0x40, hseq, dev_seq, 10, csm3));
        pump();
        // expect 0xaa05, 0x4e0b, 0x4300
        Bytes m5 = ck_read_link();
        check(m5.size() > 14 && csm_id(m5) == 0xaa05, "device 0xaa05 AuthenticationSucceeded");
        Bytes m6 = ck_read_link();
        check(m6.size() > 14 && csm_id(m6) == 0x4e0b, "device 0x4e0b DeviceTimeUpdate");
        Bytes m7 = ck_read_link();
        check(m7.size() > 14 && csm_id(m7) == 0x4300, "device 0x4300 CarPlayAvailability");
        dev_seq = m7[5];
        // host sends 0x4301 CarPlayStartSession
        Bytes body;
        Bytes inner;
        // inner TLV param0: "fe80::2\0"
        std::string ip = "fe80::2";
        Bytes ipb(ip.begin(), ip.end()); ipb.push_back(0);
        put_be16(inner, (uint16_t)(4 + ipb.size())); put_be16(inner, 0x0000);
        inner.insert(inner.end(), ipb.begin(), ipb.end());
        put_be16(body, (uint16_t)(4 + inner.size())); put_be16(body, 0x0000);
        body.insert(body.end(), inner.begin(), inner.end());
        Bytes portbytes;
        put_be32(portbytes, 7000);
        put_be16(body, (uint16_t)(4 + portbytes.size())); put_be16(body, 0x0002);
        body.insert(body.end(), portbytes.begin(), portbytes.end());
        std::string did = "8a:70:15:2a:a9:59";
        Bytes db(did.begin(), did.end()); db.push_back(0);
        put_be16(body, (uint16_t)(4 + db.size())); put_be16(body, 0x0003);
        body.insert(body.end(), db.begin(), db.end());
        Bytes csm4;
        csm4.push_back(0x40); csm4.push_back(0x40);
        put_be16(csm4, (uint16_t)(6 + body.size()));
        put_be16(csm4, 0x4301);
        csm4.insert(csm4.end(), body.begin(), body.end());
        hseq++;
        send_tcp(ck, 0x10, make_link(0x40, hseq, dev_seq, 10, csm4));
        pump();
        check(got_ip == "fe80::2" && got_port == 7000,
              "0x4301 parsed: wiredIP=fe80::2 port=7000");

        printf("  status: %s\n", stack.status().c_str());
    }

    printf("=== iphone_stack selftest %s (fails=%d) ===\n",
           fails == 0 ? "PASS" : "FAIL", fails);
    return fails == 0 ? 0 : 1;
}

}  // namespace iphone_stack
