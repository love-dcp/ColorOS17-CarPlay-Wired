// airplay_carplay_session.cpp
// Milestone 3: JVM-less FakeJniEnv bridge to libcardeck_protocol.so,
// USB-NCM CarPlay / AirPlay discovery + RTSP control + 128-byte screen
// H.264 video push + HID touch parser / injector + M3 loopback selftest.

#include "airplay_carplay_session.hpp"

#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <signal.h>
#include <sched.h>
#include <pthread.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <deque>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <map>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

namespace {

#include "airplay_fallback_h264.inc"

// ---------------------------------------------------------------------------
// Small utilities
// ---------------------------------------------------------------------------
int64_t now_realtime_ns() {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL +
           static_cast<int64_t>(ts.tv_nsec);
}

int64_t now_mono_ms() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000LL + ts.tv_nsec / 1000000LL;
}

int read_int_file(const char* path) {
    FILE* f = fopen(path, "r");
    if (f == nullptr) return 0;
    int v = 0;
    const int n = fscanf(f, "%d", &v);
    fclose(f);
    return n == 1 ? v : 0;
}

std::string read_text_file_limited(const char* path, size_t max_bytes = 262144) {
    FILE* f = fopen(path, "rb");
    if (f == nullptr) return std::string();
    std::string out;
    char buf[4096];
    while (out.size() < max_bytes) {
        size_t n = fread(buf, 1, sizeof(buf), f);
        if (n == 0) break;
        out.append(buf, n);
        if (n < sizeof(buf)) break;
    }
    fclose(f);
    if (out.size() > max_bytes) out.resize(max_bytes);
    return out;
}

uint64_t ntp_now_u64() {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    uint64_t secs = static_cast<uint64_t>(ts.tv_sec) + 2208988800ULL;
    uint64_t frac = (static_cast<uint64_t>(ts.tv_nsec) << 32) / 1000000000ULL;
    return (secs << 32) | (frac & 0xFFFFFFFFULL);
}

int64_t now_mono_ns() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL +
           static_cast<int64_t>(ts.tv_nsec);
}

// Session-fixed NTP epoch anchor (fw: NTPClockSetEpoch): NTP_1900 seconds =
// wall_secs + 2208988800 - monotonic_secs.  Video PTS are CLOCK_MONOTONIC ns;
// the Rust session adds this anchor so frame timestamps land in the same
// NTP domain as the UDP timing replies.
int32_t ntp_epoch_anchor_now() {
    struct timespec rt;
    struct timespec mo;
    clock_gettime(CLOCK_REALTIME, &rt);
    clock_gettime(CLOCK_MONOTONIC, &mo);
    return static_cast<int32_t>(static_cast<int64_t>(rt.tv_sec) +
                                2208988800LL - static_cast<int64_t>(mo.tv_sec));
}

int32_t epoch_ntp_secs_now() {
    time_t now = time(nullptr);
    uint32_t v = static_cast<uint32_t>(now) + 2208988800u;
    return static_cast<int32_t>(v);
}

std::string to_lower_copy(const std::string& s) {
    std::string out(s);
    for (char& c : out) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return out;
}

void sleep_ms(int ms) {
    struct timespec ts;
    ts.tv_sec = ms / 1000;
    ts.tv_nsec = static_cast<long>(ms % 1000) * 1000000L;
    nanosleep(&ts, nullptr);
}

void jni_delete_local(FakeJniEnv& env, jobject ref) {
    if (ref == nullptr) return;
    if (env.functions != nullptr && env.functions->DeleteLocalRef != nullptr) {
        env.functions->DeleteLocalRef(env.jni_env(), ref);
    }
}

// ---------------------------------------------------------------------------
// Annex-B / avcC / AirPlay 128-byte frame header primitives
// ---------------------------------------------------------------------------
std::vector<std::vector<uint8_t>> split_annexb_nals(
    const std::vector<uint8_t>& data) {
    std::vector<std::vector<uint8_t>> nals;
    size_t i = 0;
    const size_t n = data.size();
    bool have_start = false;
    size_t nal_begin = 0;

    while (i < n) {
        size_t start_len = 0;
        if (i + 3 < n && data[i] == 0 && data[i + 1] == 0 &&
            data[i + 2] == 0 && data[i + 3] == 1) {
            start_len = 4;
        } else if (i + 2 < n && data[i] == 0 && data[i + 1] == 0 &&
                   data[i + 2] == 1) {
            start_len = 3;
        }
        if (start_len == 0) {
            ++i;
            continue;
        }
        if (have_start && i > nal_begin) {
            nals.emplace_back(data.begin() + static_cast<ptrdiff_t>(nal_begin),
                              data.begin() + static_cast<ptrdiff_t>(i));
        }
        have_start = true;
        i += start_len;
        nal_begin = i;
    }
    if (have_start && nal_begin < n) {
        nals.emplace_back(data.begin() + static_cast<ptrdiff_t>(nal_begin),
                          data.end());
    }
    return nals;
}

void append_u32be(std::vector<uint8_t>& out, uint32_t v) {
    out.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
    out.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
    out.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    out.push_back(static_cast<uint8_t>(v & 0xFF));
}

void put_le32(std::vector<uint8_t>& out, size_t off, uint32_t v) {
    if (off + 4 > out.size()) return;
    out[off + 0] = static_cast<uint8_t>(v & 0xFF);
    out[off + 1] = static_cast<uint8_t>((v >> 8) & 0xFF);
    out[off + 2] = static_cast<uint8_t>((v >> 16) & 0xFF);
    out[off + 3] = static_cast<uint8_t>((v >> 24) & 0xFF);
}

void put_le64(std::vector<uint8_t>& out, size_t off, uint64_t v) {
    if (off + 8 > out.size()) return;
    for (size_t i = 0; i < 8; ++i) {
        out[off + i] = static_cast<uint8_t>((v >> (8 * i)) & 0xFF);
    }
}

uint32_t float_to_bits(float f) {
    uint32_t bits = 0;
    std::memcpy(&bits, &f, sizeof(bits));
    return bits;
}

std::vector<uint8_t> fallback_sps_pps_annexb() {
    static const uint8_t sc[4] = {0x00, 0x00, 0x00, 0x01};
    std::vector<uint8_t> out;
    out.insert(out.end(), sc, sc + sizeof(sc));
    out.insert(out.end(), std::begin(kFallbackSps), std::end(kFallbackSps));
    out.insert(out.end(), sc, sc + sizeof(sc));
    out.insert(out.end(), std::begin(kFallbackPps), std::end(kFallbackPps));
    return out;
}

std::vector<uint8_t> fallback_idr_annexb() {
    static const uint8_t sc[4] = {0x00, 0x00, 0x00, 0x01};
    std::vector<uint8_t> out;
    out.insert(out.end(), sc, sc + sizeof(sc));
    out.insert(out.end(), std::begin(kFallbackIdr), std::end(kFallbackIdr));
    return out;
}

// ---------------------------------------------------------------------------
// Socket helpers
// ---------------------------------------------------------------------------
bool set_nonblocking(int fd, bool enable) {
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags < 0) return false;
    if (enable) {
        flags |= O_NONBLOCK;
    } else {
        flags &= ~O_NONBLOCK;
    }
    return fcntl(fd, F_SETFL, flags) == 0;
}

bool set_tcp_nodelay(int fd) {
    int one = 1;
    return setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one)) == 0;
}

void tune_video_data_socket(int fd) {
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    // 256 KB cap prevents multi-second kernel buffer bloat.
    int sndbuf = 262144;
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));
    // CS5/WMM Video priority on Wi-Fi; ignore errors on IPv6-only sockets.
    int tos = 0xA0;
    setsockopt(fd, IPPROTO_IP, IP_TOS, &tos, sizeof(tos));
    // Best-effort for IPv6.
    int tclass = 0xA0;
    setsockopt(fd, IPPROTO_IPV6, IPV6_TCLASS, &tclass, sizeof(tclass));
}

bool send_all_timeout(int fd, const uint8_t* data, size_t len,
                      int timeout_ms = 2500) {
    size_t done = 0;
    int64_t deadline = now_mono_ms() + timeout_ms;
    while (done < len) {
        int64_t left = deadline - now_mono_ms();
        if (left <= 0) return false;
        struct pollfd pfd;
        pfd.fd = fd;
        pfd.events = POLLOUT;
        pfd.revents = 0;
        int pr = poll(&pfd, 1, static_cast<int>(left));
        if (pr < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (pr == 0) return false;
        ssize_t n = send(fd, data + done, len - done, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) continue;
            return false;
        }
        if (n == 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

// Progress-aware TCP write for the video stream, modelled on HyperCar's
// screen_write::with_progress: a slow receiver that still acknowledges bytes
// must not lose the session.  Only two conditions end the write:
//   - no TCP ACK progress for idle_ms (default 2 s), or
//   - hard_ms total (default 8 s).
// The old send_all_timeout(..., 1000) treated any 1 s receiver pause (Windows
// decoder backpressure on WinPlay) as stream loss and tore the whole AirPlay
// session down.
static long tcp_acked_bytes(int fd) {
    struct tcp_info ti;
    socklen_t len = sizeof(ti);
    memset(&ti, 0, sizeof(ti));
    if (getsockopt(fd, IPPROTO_TCP, TCP_INFO, &ti, &len) == 0) {
        return static_cast<long>(ti.tcpi_bytes_acked);
    }
    return -1;
}

bool send_all_progress(int fd, const uint8_t* data, size_t len,
                       int idle_ms = 2000, int hard_ms = 8000) {
    size_t done = 0;
    const int64_t start = now_mono_ms();
    int64_t last_progress = start;
    long last_acked = tcp_acked_bytes(fd);
    while (done < len) {
        const int64_t now = now_mono_ms();
        if (now - start >= hard_ms) {
            errno = ETIMEDOUT;
            return false;
        }
        const int64_t idle_left = idle_ms - (now - last_progress);
        if (idle_left <= 0) {
            errno = ETIMEDOUT;
            return false;
        }
        struct pollfd pfd;
        pfd.fd = fd;
        pfd.events = POLLOUT;
        pfd.revents = 0;
        const int wait_ms = static_cast<int>(
            idle_left < 500 ? idle_left : 500);
        const int pr = poll(&pfd, 1, wait_ms);
        // Sample ACK progress independently of POLLOUT: a zero-window peer
        // still ACKs the bytes the kernel already delivered.
        const long acked = tcp_acked_bytes(fd);
        if (acked >= 0 && last_acked >= 0 && acked > last_acked) {
            last_acked = acked;
            last_progress = now_mono_ms();
        }
        if (pr < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (pr == 0) continue;
        const ssize_t n = send(fd, data + done, len - done,
                               MSG_NOSIGNAL | MSG_DONTWAIT);
        if (n > 0) {
            done += static_cast<size_t>(n);
            last_progress = now_mono_ms();
        } else if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) continue;
            return false;
        } else {
            errno = EPIPE;
            return false;
        }
    }
    return true;
}

bool send_all_str(int fd, const std::string& s, int timeout_ms = 2500) {
    return send_all_timeout(fd, reinterpret_cast<const uint8_t*>(s.data()),
                            s.size(), timeout_ms);
}

ssize_t recv_some_timeout(int fd, uint8_t* buf, size_t len, int timeout_ms) {
    struct pollfd pfd;
    pfd.fd = fd;
    pfd.events = POLLIN;
    pfd.revents = 0;
    int pr = poll(&pfd, 1, timeout_ms);
    if (pr <= 0) return -1;
    if ((pfd.revents & POLLIN) == 0) return -1;
    for (;;) {
        ssize_t n = recv(fd, buf, len, 0);
        if (n < 0 && errno == EINTR) continue;
        return n;
    }
}

bool read_until_headers(int fd, std::string& buf, int timeout_ms) {
    int64_t deadline = now_mono_ms() + timeout_ms;
    buf.clear();
    while (buf.size() < 32768) {
        int64_t left = deadline - now_mono_ms();
        if (left <= 0) return false;
        uint8_t tmp[2048];
        ssize_t n = recv_some_timeout(fd, tmp, sizeof(tmp),
                                      static_cast<int>(std::min<int64_t>(
                                          left, 250)));
        if (n > 0) {
            buf.append(reinterpret_cast<const char*>(tmp),
                       static_cast<size_t>(n));
            if (buf.find("\r\n\r\n") != std::string::npos) return true;
        } else if (n == 0) {
            return !buf.empty();
        }
    }
    return false;
}

static std::string g_airplay_bind_iface;

void apply_airplay_socket_policy(int fd, const std::string& iface) {
    const std::string& dev = iface.empty() ? g_airplay_bind_iface : iface;
    if (!dev.empty()) {
        (void)setsockopt(fd, SOL_SOCKET, SO_BINDTODEVICE, dev.c_str(),
                         static_cast<socklen_t>(dev.size() + 1));
    }
#ifdef SO_PRIORITY
    // Apple AirPlay marks its transport sockets for WMM/QoS; on Android the
    // equivalent root capability is setting a high socket priority so Wi-Fi
    // firmware puts RTSP/audio/video ahead of background traffic.
    int prio = 6;
    (void)setsockopt(fd, SOL_SOCKET, SO_PRIORITY, &prio, sizeof(prio));
#endif
}

void impl_set_airplay_bind_iface(const std::string& iface) {
    g_airplay_bind_iface = iface;
}

// Raise the daemon's critical threads above OCar/Amap and pin them to the
// highest-frequency (big) CPU cluster when the kernel exposes cpufreq.
void tune_current_thread(const char* tag) {
    (void)setpriority(PRIO_PROCESS, 0, -10);
    struct sched_param sp;
    std::memset(&sp, 0, sizeof(sp));
    sp.sched_priority = 10;
    const int rt = pthread_setschedparam(pthread_self(), SCHED_FIFO, &sp);
    unsigned long long freq[64];
    int cpus[64];
    int n = 0;
    for (int cpu = 0; cpu < 64; ++cpu) {
        char path[128];
        std::snprintf(path, sizeof(path),
                      "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq",
                      cpu);
        FILE* f = fopen(path, "r");
        if (!f) continue;
        unsigned long long v = 0;
        if (fscanf(f, "%llu", &v) == 1 && v > 0) {
            freq[n] = v;
            cpus[n] = cpu;
            ++n;
        }
        fclose(f);
    }
    int bound = 0;
    if (n > 0) {
        // Pick up to four highest-frequency CPUs (the big cluster).
        for (int i = 0; i < n; ++i) {
            for (int j = i + 1; j < n; ++j) {
                if (freq[j] > freq[i]) {
                    unsigned long long tf = freq[i];
                    freq[i] = freq[j];
                    freq[j] = tf;
                    int tc = cpus[i];
                    cpus[i] = cpus[j];
                    cpus[j] = tc;
                }
            }
        }
        cpu_set_t set;
        CPU_ZERO(&set);
        int take = n < 4 ? n : 4;
        for (int i = 0; i < take; ++i) CPU_SET(cpus[i], &set);
        if (sched_setaffinity(0, sizeof(set), &set) == 0) bound = take;
    }
    static std::mutex tune_mu;
    static bool logged = false;
    std::lock_guard<std::mutex> lk(tune_mu);
    if (!logged) {
        logged = true;
        fprintf(stderr, "[TUNE] %s nice=-10 sched_fifo_rc=%d big_cores=%d\n",
                tag, rt, bound);
    }
}

int connect_tcp_timeout(const std::string& host, uint16_t port,
                        int timeout_ms) {
    // Link-local IPv6 with explicit interface scope ("fe80::...%usb0"):
    // parse it ourselves, bind the socket to the device (SO_BINDTODEVICE)
    // and connect directly.  On Android an unbound/unmarked socket falls to
    // the "from all unreachable" policy rule (ENETUNREACH, no packet sent)
    // even when a main-table route exists; binding to the device lets the
    // per-oif rule ("oif <dev> lookup main", added by the daemon in
    // activate_network_interface) match.
    const size_t pct = host.find('%');
    if (pct != std::string::npos) {
        std::string addr = host.substr(0, pct);
        std::string scope = host.substr(pct + 1);
        struct in6_addr a6;
        if (inet_pton(AF_INET6, addr.c_str(), &a6) == 1) {
            unsigned ifindex = if_nametoindex(scope.c_str());
            if (ifindex == 0) {
                errno = ENODEV;
                return -1;
            }
            struct sockaddr_in6 sa;
            std::memset(&sa, 0, sizeof(sa));
            sa.sin6_family = AF_INET6;
            sa.sin6_port = htons(port);
            sa.sin6_addr = a6;
            sa.sin6_scope_id = ifindex;
            int fd = socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, 0);
            if (fd < 0) return -1;
            if (setsockopt(fd, SOL_SOCKET, SO_BINDTODEVICE, scope.c_str(),
                           static_cast<socklen_t>(scope.size() + 1)) < 0) {
                // best effort: the oif ip rule also matches via sin6_scope_id
            }
            apply_airplay_socket_policy(fd, scope);
            set_nonblocking(fd, true);
            int rc = connect(fd, reinterpret_cast<struct sockaddr*>(&sa),
                             sizeof(sa));
            if (rc == 0) {
                set_nonblocking(fd, false);
                set_tcp_nodelay(fd);
                return fd;
            }
            if (errno == EINPROGRESS) {
                struct pollfd pfd;
                pfd.fd = fd;
                pfd.events = POLLOUT;
                pfd.revents = 0;
                int pr = poll(&pfd, 1, timeout_ms);
                if (pr > 0) {
                    int err = 0;
                    socklen_t elen = sizeof(err);
                    if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &err, &elen) == 0 &&
                        err == 0) {
                        set_nonblocking(fd, false);
                        set_tcp_nodelay(fd);
                        return fd;
                    }
                    if (err == 0) err = ECONNREFUSED;
                    errno = err;
                } else if (pr == 0) {
                    errno = ETIMEDOUT;
                }
            }
            int e = errno;
            close(fd);
            errno = e;
            return -1;
        }
    }

    struct addrinfo hints;
    std::memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;
    char portbuf[16];
    std::snprintf(portbuf, sizeof(portbuf), "%u",
                  static_cast<unsigned>(port));
    struct addrinfo* res = nullptr;
    if (getaddrinfo(host.c_str(), portbuf, &hints, &res) != 0) {
        errno = ENOENT;
        return -1;
    }
    int out_fd = -1;
    for (struct addrinfo* ai = res; ai != nullptr; ai = ai->ai_next) {
        int fd = socket(ai->ai_family, ai->ai_socktype | SOCK_CLOEXEC,
                        ai->ai_protocol);
        if (fd < 0) continue;
        apply_airplay_socket_policy(fd, "");
        set_nonblocking(fd, true);
        int rc = connect(fd, ai->ai_addr, ai->ai_addrlen);
        if (rc == 0) {
            set_nonblocking(fd, false);
            out_fd = fd;
            break;
        }
        if (errno == EINPROGRESS) {
            struct pollfd pfd;
            pfd.fd = fd;
            pfd.events = POLLOUT;
            pfd.revents = 0;
            int pr = poll(&pfd, 1, timeout_ms);
            if (pr > 0) {
                int err = 0;
                socklen_t elen = sizeof(err);
                if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &err, &elen) == 0 &&
                    err == 0) {
                    set_nonblocking(fd, false);
                    out_fd = fd;
                    break;
                }
                if (err != 0) errno = err;
            } else if (pr == 0) {
                errno = ETIMEDOUT;
            }
        }
        close(fd);
    }
    freeaddrinfo(res);
    if (out_fd >= 0) set_tcp_nodelay(out_fd);
    return out_fd;
}

// UDP variant for AirPlay audio RTP/sync (link-local IPv6 needs SO_BINDTODEVICE).
int connect_udp_timeout(const std::string& host, uint16_t port) {
    const size_t pct = host.find('%');
    if (pct != std::string::npos) {
        std::string addr = host.substr(0, pct);
        std::string scope = host.substr(pct + 1);
        struct in6_addr a6;
        if (inet_pton(AF_INET6, addr.c_str(), &a6) == 1) {
            unsigned ifindex = if_nametoindex(scope.c_str());
            if (ifindex == 0) {
                errno = ENODEV;
                return -1;
            }
            struct sockaddr_in6 sa;
            std::memset(&sa, 0, sizeof(sa));
            sa.sin6_family = AF_INET6;
            sa.sin6_port = htons(port);
            sa.sin6_addr = a6;
            sa.sin6_scope_id = ifindex;
            int fd = socket(AF_INET6, SOCK_DGRAM | SOCK_CLOEXEC, 0);
            if (fd < 0) return -1;
            if (setsockopt(fd, SOL_SOCKET, SO_BINDTODEVICE, scope.c_str(),
                           static_cast<socklen_t>(scope.size() + 1)) < 0) {
                // best effort; scope_id also set
            }
            apply_airplay_socket_policy(fd, scope);
            if (connect(fd, reinterpret_cast<struct sockaddr*>(&sa),
                        sizeof(sa)) == 0) {
                return fd;
            }
            int e = errno;
            close(fd);
            errno = e;
            return -1;
        }
    }
    struct addrinfo hints;
    std::memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_DGRAM;
    char portbuf[16];
    std::snprintf(portbuf, sizeof(portbuf), "%u",
                  static_cast<unsigned>(port));
    struct addrinfo* res = nullptr;
    if (getaddrinfo(host.c_str(), portbuf, &hints, &res) != 0) {
        errno = ENOENT;
        return -1;
    }
    int out_fd = -1;
    for (struct addrinfo* ai = res; ai != nullptr; ai = ai->ai_next) {
        int fd = socket(ai->ai_family, ai->ai_socktype | SOCK_CLOEXEC,
                        ai->ai_protocol);
        if (fd < 0) continue;
        apply_airplay_socket_policy(fd, "");
        if (connect(fd, ai->ai_addr, ai->ai_addrlen) == 0) {
            out_fd = fd;
            break;
        }
        close(fd);
    }
    freeaddrinfo(res);
    return out_fd;
}

int bind_udp_ephemeral(uint16_t& port_out) {
    port_out = 0;
    int fd = socket(AF_INET6, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    apply_airplay_socket_policy(fd, "");
    struct sockaddr_in6 sa;
    std::memset(&sa, 0, sizeof(sa));
    sa.sin6_family = AF_INET6;
    sa.sin6_addr = in6addr_any;
    sa.sin6_port = 0;
    if (bind(fd, reinterpret_cast<struct sockaddr*>(&sa), sizeof(sa)) != 0) {
        close(fd);
        return -1;
    }
    socklen_t slen = sizeof(sa);
    if (getsockname(fd, reinterpret_cast<struct sockaddr*>(&sa), &slen) != 0) {
        close(fd);
        return -1;
    }
    port_out = ntohs(sa.sin6_port);
    return fd;
}

// ---------------------------------------------------------------------------
// Peer address helper
// ---------------------------------------------------------------------------
std::string peer_numeric_host(const struct sockaddr_storage& ss) {
    char host[INET6_ADDRSTRLEN + 16];
    host[0] = '\0';
    if (ss.ss_family == AF_INET) {
        const struct sockaddr_in* s4 =
            reinterpret_cast<const struct sockaddr_in*>(&ss);
        inet_ntop(AF_INET, &s4->sin_addr, host, sizeof(host));
    } else if (ss.ss_family == AF_INET6) {
        const struct sockaddr_in6* s6 =
            reinterpret_cast<const struct sockaddr_in6*>(&ss);
        inet_ntop(AF_INET6, &s6->sin6_addr, host, sizeof(host));
    }
    std::string h(host);
    if (h.rfind("::ffff:", 0) == 0) h = h.substr(7);
    return h;
}

// ---------------------------------------------------------------------------
// HID touch report parser (built-in fallback)
// ---------------------------------------------------------------------------
std::string extract_int_field(const std::string& text,
                              const std::string& key) {
    std::string lower = to_lower_copy(text);
    std::string k = to_lower_copy(key);
    size_t pos = lower.find(k);
    if (pos == std::string::npos) return std::string();
    pos += k.size();
    while (pos < text.size()) {
        char c = text[pos];
        if (c >= '0' && c <= '9') break;
        if (c == '\r' || c == '\n') return std::string();
        ++pos;
    }
    size_t start = pos;
    while (pos < text.size() && text[pos] >= '0' && text[pos] <= '9') ++pos;
    return text.substr(start, pos - start);
}

std::string extract_header_session(const std::string& text) {
    std::string lower = to_lower_copy(text);
    size_t pos = lower.find("\r\nsession:");
    if (pos == std::string::npos) {
        if (lower.rfind("session:", 0) == 0) {
            pos = 0;
        } else {
            return std::string();
        }
    }
    if (pos != 0) pos += 2;
    pos += 8;
    while (pos < text.size() && (text[pos] == ' ' || text[pos] == '\t')) ++pos;
    size_t end = text.find("\r\n", pos);
    if (end == std::string::npos) end = text.size();
    return text.substr(pos, end - pos);
}

bool http_response_200(const std::string& response) {
    return response.find("200") != std::string::npos;
}

// ---------------------------------------------------------------------------
// HID touch report parser (built-in fallback)
// ---------------------------------------------------------------------------
struct HidField {
    uint32_t page = 0;
    uint32_t usage = 0;
    int bit_offset = 0;
    int size = 0;
    bool is_signed = false;
    int report_id = 0;
};
uint32_t extract_hid_bits(const std::vector<uint8_t>& report, int bit_offset,
                          int size) {
    uint32_t v = 0;
    if (size <= 0) return 0;
    int max_bits = size > 32 ? 32 : size;
    for (int i = 0; i < max_bits; ++i) {
        int bit = bit_offset + i;
        size_t byte_index = static_cast<size_t>(bit / 8);
        if (byte_index >= report.size()) break;
        int bit_in_byte = bit % 8;
        if ((report[byte_index] >> bit_in_byte) & 1) {
            v |= (1u << i);
        }
    }
    if (size < 32 && size > 0) {
        uint32_t sign_bit = 1u << (size - 1);
        if (v & sign_bit) {
            // sign-extend (not expected for X/Y absolute fields)
            v |= ~((1u << size) - 1u);
        }
    }
    return v;
}

std::vector<HidField> parse_hid_input_fields(
    const std::vector<uint8_t>& desc) {
    std::vector<HidField> fields;
    uint32_t usage_page = 0;
    int logical_min = 0;
    int report_size = 0;
    int report_count = 0;
    int report_id = 0;
    std::vector<uint32_t> usages;
    int usage_min = -1;
    int usage_max = -1;
    std::map<int, int> bit_offsets;

    auto clear_local = [&]() {
        usages.clear();
        usage_min = -1;
        usage_max = -1;
    };

    size_t i = 0;
    while (i < desc.size()) {
        uint8_t b0 = desc[i];
        if (b0 == 0xFE) {
            if (i + 2 >= desc.size()) break;
            size_t dlen = desc[i + 1];
            i += 2 + dlen;
            continue;
        }
        int size_code = b0 & 0x03;
        int data_size = (size_code == 3) ? 4 : size_code;
        int type = (b0 >> 2) & 0x03;
        int tag = (b0 >> 4) & 0x0F;
        if (i + 1 + static_cast<size_t>(data_size) > desc.size()) break;
        uint32_t data = 0;
        for (int k = 0; k < data_size; ++k) {
            data |= static_cast<uint32_t>(desc[i + 1 + k]) << (8 * k);
        }
        i += 1 + static_cast<size_t>(data_size);

        if (type == 1) {  // Global
            switch (tag) {
                case 0:
                    usage_page = data & 0xFFFFu;
                    break;
                case 1:
                    logical_min = static_cast<int32_t>(data);
                    break;
                case 2:
                    break;
                case 7:
                    report_size = static_cast<int>(data & 0xFFFFu);
                    break;
                case 8:
                    report_id = static_cast<int>(data & 0xFFu);
                    break;
                case 9:
                    report_count = static_cast<int>(data & 0xFFFFu);
                    break;
                default:
                    break;
            }
        } else if (type == 2) {  // Local
            if (tag == 0) {
                usages.push_back(data);
            } else if (tag == 1) {
                usage_min = static_cast<int>(data & 0xFFFFu);
            } else if (tag == 2) {
                usage_max = static_cast<int>(data & 0xFFFFu);
            }
        } else if (type == 0) {  // Main
            if (tag == 8) {      // Input
                int& off = bit_offsets[report_id];
                bool constant = (data & 0x01u) != 0;
                if (!constant) {
                    int count = report_count > 0 ? report_count : 1;
                    int rsize = report_size > 0 ? report_size : 1;
                    for (int n = 0; n < count; ++n) {
                        uint32_t usage = 0;
                        bool have_usage = false;
                        if (static_cast<size_t>(n) < usages.size()) {
                            usage = usages[static_cast<size_t>(n)];
                            have_usage = true;
                        } else if (usage_min >= 0) {
                            usage = static_cast<uint32_t>(
                                usage_min + (usage_max >= usage_min ? n : 0));
                            have_usage = true;
                        } else if (!usages.empty()) {
                            usage = usages.back();
                            have_usage = true;
                        }
                        if (have_usage) {
                            HidField f;
                            f.page = usage_page;
                            f.usage = usage & 0xFFFFu;
                            if (usage > 0xFFFFu) {
                                f.page = usage >> 16;
                            }
                            f.bit_offset = off + n * rsize;
                            f.size = rsize;
                            f.is_signed = logical_min < 0;
                            f.report_id = report_id;
                            fields.push_back(f);
                        }
                    }
                }
                off += report_size * (report_count > 0 ? report_count : 1);
                clear_local();
            } else if (tag == 9 || tag == 11) {  // Output / Feature
                clear_local();
            } else if (tag == 10 || tag == 12) {  // Collection / End
                clear_local();
            } else {
                clear_local();
            }
        }
    }
    return fields;
}

std::string format_touch_json(const std::vector<TouchContact>& contacts) {
    std::string out = "{\"kind\":\"touch\",\"contacts\":[";
    for (size_t i = 0; i < contacts.size(); ++i) {
        if (i != 0) out += ",";
        char buf[160];
        std::snprintf(buf, sizeof(buf),
                      "{\"slot\":%d,\"x\":%.0f,\"y\":%.0f,\"down\":%s}",
                      contacts[i].slot, contacts[i].x, contacts[i].y,
                      contacts[i].down ? "true" : "false");
        out += buf;
    }
    out += "]}";
    return out;
}

bool parse_contacts_json(const std::string& json,
                         std::vector<TouchContact>& out) {
    out.clear();
    size_t pos = json.find("\"contacts\"");
    if (pos == std::string::npos) return false;
    size_t arr = json.find('[', pos);
    if (arr == std::string::npos) return false;
    size_t cur = arr + 1;
    while (cur < json.size()) {
        size_t lb = json.find('{', cur);
        if (lb == std::string::npos) break;
        size_t rb = json.find('}', lb);
        if (rb == std::string::npos) break;
        std::string obj = json.substr(lb, rb - lb + 1);
        TouchContact c;
        auto parse_num = [&obj](const char* key, double& value) -> bool {
            size_t p = obj.find(key);
            if (p == std::string::npos) return false;
            size_t colon = obj.find(':', p + std::strlen(key));
            if (colon == std::string::npos) return false;
            char* endp = nullptr;
            value = std::strtod(obj.c_str() + colon + 1, &endp);
            return endp != obj.c_str() + colon + 1;
        };
        double slot_v = 0.0, x_v = 0.0, y_v = 0.0;
        parse_num("\"slot\"", slot_v);
        parse_num("\"x\"", x_v);
        parse_num("\"y\"", y_v);
        c.slot = static_cast<int>(slot_v);
        c.x = static_cast<float>(x_v);
        c.y = static_cast<float>(y_v);
        size_t dp = obj.find("\"down\"");
        if (dp != std::string::npos) {
            size_t colon = obj.find(':', dp);
            if (colon != std::string::npos) {
                size_t t = obj.find("true", colon);
                c.down = (t != std::string::npos);
            }
        }
        out.push_back(c);
        cur = rb + 1;
    }
    return !out.empty();
}

// ---------------------------------------------------------------------------
// HTTP / mDNS helpers
// ---------------------------------------------------------------------------
std::string builtin_ctrl_response(const std::string& request) {
    std::string lower = to_lower_copy(request);
    if (lower.find("connect") != std::string::npos) {
        return "HTTP/1.1 200 OK\r\n"
               "Content-Type: text/plain\r\n"
               "Content-Length: 2\r\n"
               "Connection: close\r\n"
               "\r\nOK";
    }
    return "HTTP/1.1 200 OK\r\n"
           "Content-Type: text/plain\r\n"
           "Content-Length: 2\r\n"
           "Connection: close\r\n"
           "\r\nOK";
}

std::string builtin_ctrl_kind(const std::string& request) {
    std::string lower = to_lower_copy(request);
    if (lower.find("/ctrl-int/1/connect") != std::string::npos) {
        return "connect";
    }
    if (lower.find("/feedback") != std::string::npos) return "feedback";
    if (lower.find("get /") == 0) return "get";
    if (lower.find("post /") == 0) return "post";
    return "unknown";
}

void dns_append_name(std::vector<uint8_t>& out, const std::string& name) {
    size_t pos = 0;
    while (pos < name.size()) {
        size_t dot = name.find('.', pos);
        if (dot == std::string::npos) dot = name.size();
        size_t lab = dot - pos;
        if (lab > 63) lab = 63;
        out.push_back(static_cast<uint8_t>(lab));
        out.insert(out.end(), name.begin() + static_cast<ptrdiff_t>(pos),
                   name.begin() + static_cast<ptrdiff_t>(pos + lab));
        pos = dot + 1;
    }
    out.push_back(0);
}

void dns_append_u16(std::vector<uint8_t>& out, uint16_t v) {
    out.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    out.push_back(static_cast<uint8_t>(v & 0xFF));
}

void dns_append_u32(std::vector<uint8_t>& out, uint32_t v) {
    out.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
    out.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
    out.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    out.push_back(static_cast<uint8_t>(v & 0xFF));
}

std::vector<uint8_t> build_mdns_advert(uint16_t ctrl_port,
                                       const std::string& bluetooth_mac,
                                       const std::string& ipv4) {
    const std::string svc = "_carplay-ctrl._tcp.local";
    const std::string inst = "sender." + svc;
    const std::string host = "sender.local";
    std::vector<uint8_t> pkt;
    dns_append_u16(pkt, 0);      // ID
    dns_append_u16(pkt, 0x8400); // response, authoritative
    dns_append_u16(pkt, 0);      // QDCOUNT
    dns_append_u16(pkt, 4);      // ANCOUNT
    dns_append_u16(pkt, 0);
    dns_append_u16(pkt, 0);

    // PTR
    dns_append_name(pkt, svc);
    dns_append_u16(pkt, 12);
    dns_append_u16(pkt, 1);
    dns_append_u32(pkt, 120);
    {
        size_t len_pos = pkt.size();
        dns_append_u16(pkt, 0);
        size_t rd_start = pkt.size();
        dns_append_name(pkt, inst);
        uint16_t rdlen = static_cast<uint16_t>(pkt.size() - rd_start);
        pkt[len_pos] = static_cast<uint8_t>(rdlen >> 8);
        pkt[len_pos + 1] = static_cast<uint8_t>(rdlen & 0xFF);
    }
    // SRV
    dns_append_name(pkt, inst);
    dns_append_u16(pkt, 33);
    dns_append_u16(pkt, 0x8001);
    dns_append_u32(pkt, 120);
    {
        dns_append_u16(pkt, 6 + 4 + 2);
        dns_append_u16(pkt, 0);
        dns_append_u16(pkt, 0);
        dns_append_u16(pkt, ctrl_port);
        dns_append_name(pkt, host);
    }
    // TXT
    std::string txt1 = "id=" + bluetooth_mac;
    std::string txt2 = "srcvers=950.7.1";
    std::vector<uint8_t> txt;
    txt.push_back(static_cast<uint8_t>(txt1.size() & 0xFF));
    txt.insert(txt.end(), txt1.begin(), txt1.end());
    txt.push_back(static_cast<uint8_t>(txt2.size() & 0xFF));
    txt.insert(txt.end(), txt2.begin(), txt2.end());
    dns_append_name(pkt, inst);
    dns_append_u16(pkt, 16);
    dns_append_u16(pkt, 0x8001);
    dns_append_u32(pkt, 120);
    dns_append_u16(pkt, static_cast<uint16_t>(txt.size()));
    pkt.insert(pkt.end(), txt.begin(), txt.end());
    // A
    struct in_addr a;
    a.s_addr = 0;
    if (!ipv4.empty()) inet_pton(AF_INET, ipv4.c_str(), &a);
    dns_append_name(pkt, host);
    dns_append_u16(pkt, 1);
    dns_append_u16(pkt, 0x8001);
    dns_append_u32(pkt, 120);
    dns_append_u16(pkt, 4);
    uint32_t addr = a.s_addr;
    const uint8_t* ap = reinterpret_cast<const uint8_t*>(&addr);
    pkt.insert(pkt.end(), ap, ap + 4);
    return pkt;
}

std::vector<uint8_t> build_mdns_airplay_query() {
    std::vector<uint8_t> pkt;
    dns_append_u16(pkt, 0);
    dns_append_u16(pkt, 0x0000);
    dns_append_u16(pkt, 1);
    dns_append_u16(pkt, 0);
    dns_append_u16(pkt, 0);
    dns_append_u16(pkt, 0);
    dns_append_name(pkt, "_airplay._tcp.local");
    dns_append_u16(pkt, 12);
    dns_append_u16(pkt, 1);
    return pkt;
}

std::string interface_ipv4(const std::string& ifname) {
    if (ifname.empty()) return std::string();
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return std::string();
    struct ifreq ifr;
    std::memset(&ifr, 0, sizeof(ifr));
    std::strncpy(ifr.ifr_name, ifname.c_str(), IFNAMSIZ - 1);
    std::string out;
    if (ioctl(fd, SIOCGIFADDR, &ifr) == 0) {
        struct sockaddr_in* sin =
            reinterpret_cast<struct sockaddr_in*>(&ifr.ifr_addr);
        char buf[INET_ADDRSTRLEN];
        if (inet_ntop(AF_INET, &sin->sin_addr, buf, sizeof(buf)) != nullptr) {
            out = buf;
        }
    }
    close(fd);
    return out;
}

bool set_multicast_interface(int fd, const std::string& ifname) {
    if (ifname.empty()) return false;
    struct in_addr addr;
    addr.s_addr = 0;
    std::string ip = interface_ipv4(ifname);
    if (ip.empty() || inet_pton(AF_INET, ip.c_str(), &addr) != 1) return false;
    return setsockopt(fd, IPPROTO_IP, IP_MULTICAST_IF, &addr, sizeof(addr)) ==
           0;
}

void send_multicast_packet(int fd, const std::string& ifname,
                           const std::vector<uint8_t>& pkt) {
    if (fd < 0 || pkt.empty()) return;
    set_multicast_interface(fd, ifname);
    struct sockaddr_in dst;
    std::memset(&dst, 0, sizeof(dst));
    dst.sin_family = AF_INET;
    dst.sin_port = htons(5353);
    inet_pton(AF_INET, "224.0.0.251", &dst.sin_addr);
    ssize_t ignored = sendto(fd, pkt.data(), pkt.size(), 0,
                             reinterpret_cast<struct sockaddr*>(&dst),
                             sizeof(dst));
    (void)ignored;
}

bool read_small_file(const std::string& path, std::string& out) {
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    out.clear();
    // The 0x4301 TLV dump can be several KiB (hex lines + publicKey), and the
    // host=/port= sidecar lines are appended at the end, so read the whole
    // file up to 1 MiB instead of stopping at the first 4 KiB.
    char buf[8192];
    bool any = false;
    while (out.size() < (1u << 20)) {
        ssize_t n = read(fd, buf, sizeof(buf));
        if (n > 0) {
            out.append(buf, static_cast<size_t>(n));
            any = true;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else {
            break;
        }
    }
    close(fd);
    return any;
}

}  // namespace
void set_airplay_bind_iface(const std::string& iface) {
    impl_set_airplay_bind_iface(iface);
}


// ---------------------------------------------------------------------------
// FakeJniObject + FakeJniEnv
// ---------------------------------------------------------------------------
struct FakeJniObject {
    int kind = 0;  // 0 class, 1 string, 2 byte array, 3 object array, 10 sender, 11 sink
    std::string name;
    std::string text;
    std::vector<uint8_t> bytes;
    std::vector<FakeJniObject*> elements;
    std::function<void(const std::vector<uint8_t>&)> send_cb;
    std::function<void(int, const std::vector<uint8_t>&)> event_cb;
};

namespace {
FakeJniObject* lookup_fake_object(const FakeJniEnv* env, const void* handle) {
    if (env == nullptr || handle == nullptr) return nullptr;
    FakeJniObject* (FakeJniEnv::*pm)(void*) const = &FakeJniEnv::object_of;
    return (env->*pm)(const_cast<void*>(handle));
}
}  // namespace

FakeJniEnv::FakeJniEnv() {
    std::memset(&table_, 0, sizeof(table_));
    functions = &table_;
    table_.GetVersion = fn_GetVersion;
    table_.FindClass = fn_FindClass;
    table_.ThrowNew = fn_ThrowNew;
    table_.ExceptionOccurred = fn_ExceptionOccurred;
    table_.ExceptionDescribe = fn_ExceptionDescribe;
    table_.ExceptionClear = fn_ExceptionClear;
    table_.ExceptionCheck = fn_ExceptionCheck;
    table_.NewStringUTF = fn_NewStringUTF;
    table_.GetStringLength = fn_GetStringLength;
    table_.GetStringUTFLength = fn_GetStringUTFLength;
    table_.GetStringUTFChars = fn_GetStringUTFChars;
    table_.ReleaseStringUTFChars = fn_ReleaseStringUTFChars;
    table_.GetStringUTFRegion = fn_GetStringUTFRegion;
    table_.GetArrayLength = fn_GetArrayLength;
    table_.NewObjectArray = fn_NewObjectArray;
    table_.GetObjectArrayElement = fn_GetObjectArrayElement;
    table_.SetObjectArrayElement = fn_SetObjectArrayElement;
    table_.NewByteArray = fn_NewByteArray;
    table_.GetByteArrayElements = fn_GetByteArrayElements;
    table_.ReleaseByteArrayElements = fn_ReleaseByteArrayElements;
    table_.GetByteArrayRegion = fn_GetByteArrayRegion;
    table_.SetByteArrayRegion = fn_SetByteArrayRegion;
    table_.GetPrimitiveArrayCritical = fn_GetPrimitiveArrayCritical;
    table_.ReleasePrimitiveArrayCritical = fn_ReleasePrimitiveArrayCritical;
    table_.NewLocalRef = fn_NewLocalRef;
    table_.DeleteLocalRef = fn_DeleteLocalRef;
    table_.PushLocalFrame = fn_PushLocalFrame;
    table_.PopLocalFrame = fn_PopLocalFrame;
    table_.IsSameObject = fn_IsSameObject;
    table_.Throw = fn_Throw;
    table_.GetObjectClass = fn_GetObjectClass;
    table_.GetJavaVM = fn_GetJavaVM;
    table_.NewGlobalRef = fn_NewGlobalRef;
    table_.DeleteGlobalRef = fn_DeleteGlobalRef;
    table_.GetMethodID = fn_GetMethodID;
    table_.CallVoidMethod = fn_CallVoidMethod;
    table_.CallVoidMethodV = fn_CallVoidMethodV;
}

FakeJniEnv::~FakeJniEnv() {
    for (FakeJniObject* o : owned_) delete o;
    owned_.clear();
}

FakeJniObject* FakeJniEnv::alloc(int kind) {
    FakeJniObject* o = new FakeJniObject();
    o->kind = kind;
    owned_.push_back(o);
    return o;
}

void* FakeJniEnv::allocate_object(int kind) {
    return static_cast<void*>(alloc(kind));
}

FakeJniObject* FakeJniEnv::object_of(void* handle) const {
    if (handle == nullptr) return nullptr;
    for (FakeJniObject* o : owned_) {
        if (static_cast<void*>(o) == handle) return o;
    }
    return nullptr;
}

const FakeJniObject* FakeJniEnv::object_of(const void*) {
    return nullptr;
}

FakeJniEnv* FakeJniEnv::from_env(JNIEnv* env) {
    return reinterpret_cast<FakeJniEnv*>(env);
}

jstring FakeJniEnv::make_string(FakeJniEnv* self, const char* utf) {
    if (self == nullptr || utf == nullptr) return nullptr;
    FakeJniObject* o = self->alloc(1);
    o->text = utf;
    return reinterpret_cast<jstring>(o);
}

jclass FakeJniEnv::new_class(const std::string& name) {
    FakeJniObject* o = alloc(0);
    o->name = name;
    return reinterpret_cast<jclass>(o);
}

jstring FakeJniEnv::new_string_utf(const std::string& text) {
    FakeJniObject* o = alloc(1);
    o->text = text;
    return reinterpret_cast<jstring>(o);
}

jbyteArray FakeJniEnv::new_byte_array(const std::vector<uint8_t>& data) {
    FakeJniObject* o = alloc(2);
    o->bytes = data;
    return reinterpret_cast<jbyteArray>(o);
}

jobjectArray FakeJniEnv::new_object_array(jsize len, jclass element_class,
                                          jobject initial) {
    (void)element_class;
    if (len < 0) return nullptr;
    FakeJniObject* o = alloc(3);
    FakeJniObject* init = nullptr;
    if (initial != nullptr) init = lookup_fake_object(this, initial);
    o->elements.assign(static_cast<size_t>(len), init);
    return reinterpret_cast<jobjectArray>(o);
}

jobject FakeJniEnv::new_transport_sender(
    std::function<void(const std::vector<uint8_t>&)> cb) {
    FakeJniObject* o = alloc(10);
    o->send_cb = std::move(cb);
    return reinterpret_cast<jobject>(o);
}

jobject FakeJniEnv::new_event_sink(
    std::function<void(int, const std::vector<uint8_t>&)> cb) {
    FakeJniObject* o = alloc(11);
    o->event_cb = std::move(cb);
    return reinterpret_cast<jobject>(o);
}

jmethodID JNICALL FakeJniEnv::fn_GetMethodID(JNIEnv* env, jclass clazz,
                                             const char* name,
                                             const char* sig) {
    (void)env;
    (void)clazz;
    (void)sig;
    if (name == nullptr) return nullptr;
    return reinterpret_cast<jmethodID>(new std::string(name));
}

void JNICALL FakeJniEnv::fn_CallVoidMethod(JNIEnv* env, jobject obj,
                                           jmethodID mid, ...) {
    va_list ap;
    va_start(ap, mid);
    fn_CallVoidMethodV(env, obj, mid, ap);
    va_end(ap);
}

void JNICALL FakeJniEnv::fn_CallVoidMethodV(JNIEnv* env, jobject obj,
                                            jmethodID mid, va_list args) {
    FakeJniEnv* self = from_env(env);
    if (self == nullptr || mid == nullptr) return;
    FakeJniObject* target = lookup_fake_object(self, obj);
    if (target == nullptr) return;
    const std::string* name = reinterpret_cast<const std::string*>(mid);
    if (name == nullptr) return;
    if (*name == "send") {
        jbyteArray arr = va_arg(args, jbyteArray);
        if (target->send_cb) target->send_cb(self->byte_array_data(arr));
    } else if (*name == "onEvent") {
        jint msg_id = va_arg(args, jint);
        jbyteArray arr = va_arg(args, jbyteArray);
        if (target->event_cb) {
            target->event_cb(static_cast<int>(msg_id),
                             self->byte_array_data(arr));
        }
    }
}

std::vector<uint8_t> FakeJniEnv::byte_array_data(jbyteArray array) const {
    const FakeJniObject* o = lookup_fake_object(this, array);
    if (o == nullptr || o->kind != 2) return {};
    return o->bytes;
}

std::string FakeJniEnv::string_data(jstring str) const {
    const FakeJniObject* o = lookup_fake_object(this, str);
    if (o == nullptr || o->kind != 1) return std::string();
    return o->text;
}

void FakeJniEnv::clear_exception() {
    pending_exception_ = false;
    exception_message_.clear();
}

jint JNICALL FakeJniEnv::fn_GetVersion(JNIEnv* env) {
    (void)env;
    return JNI_VERSION_1_6;
}

jclass JNICALL FakeJniEnv::fn_FindClass(JNIEnv* env, const char* name) {
    FakeJniEnv* self = from_env(env);
    if (self == nullptr || name == nullptr) return nullptr;
    return self->new_class(name);
}

jint JNICALL FakeJniEnv::fn_ThrowNew(JNIEnv* env, jclass clazz,
                                     const char* message) {
    (void)clazz;
    FakeJniEnv* self = from_env(env);
    if (self == nullptr) return -1;
    self->pending_exception_ = true;
    self->exception_message_ = message != nullptr ? message : "java exception";
    return 0;
}

jboolean JNICALL FakeJniEnv::fn_ExceptionCheck(JNIEnv* env) {
    FakeJniEnv* self = from_env(env);
    if (self == nullptr) return JNI_FALSE;
    return self->pending_exception_ ? JNI_TRUE : JNI_FALSE;
}

void JNICALL FakeJniEnv::fn_ExceptionClear(JNIEnv* env) {
    FakeJniEnv* self = from_env(env);
    if (self != nullptr) self->clear_exception();
}

jthrowable JNICALL FakeJniEnv::fn_ExceptionOccurred(JNIEnv* env) {
    (void)env;
    return nullptr;
}

void JNICALL FakeJniEnv::fn_ExceptionDescribe(JNIEnv* env) { (void)env; }

jstring JNICALL FakeJniEnv::fn_NewStringUTF(JNIEnv* env, const char* bytes) {
    return make_string(from_env(env), bytes);
}

jsize JNICALL FakeJniEnv::fn_GetStringLength(JNIEnv* env, jstring str) {
    FakeJniEnv* self = from_env(env);
    if (self == nullptr) return 0;
    const FakeJniObject* o = lookup_fake_object(self, str);
    if (o == nullptr || o->kind != 1) return 0;
    return static_cast<jsize>(o->text.size());
}

jsize JNICALL FakeJniEnv::fn_GetStringUTFLength(JNIEnv* env, jstring str) {
    return fn_GetStringLength(env, str);
}

const char* JNICALL FakeJniEnv::fn_GetStringUTFChars(JNIEnv* env, jstring str,
                                                     jboolean* is_copy) {
    if (is_copy != nullptr) *is_copy = JNI_FALSE;
    FakeJniEnv* self = from_env(env);
    if (self == nullptr) return nullptr;
    const FakeJniObject* o = lookup_fake_object(self, str);
    if (o == nullptr || o->kind != 1) return nullptr;
    return o->text.c_str();
}

void JNICALL FakeJniEnv::fn_ReleaseStringUTFChars(JNIEnv* env, jstring str,
                                                  const char* utf) {
    (void)env;
    (void)str;
    (void)utf;
}

void JNICALL FakeJniEnv::fn_GetStringUTFRegion(JNIEnv* env, jstring str,
                                               jsize start, jsize len,
                                               char* buf) {
    if (buf == nullptr) return;
    FakeJniEnv* self = from_env(env);
    if (self == nullptr) return;
    const FakeJniObject* o = lookup_fake_object(self, str);
    if (o == nullptr || o->kind != 1 || start < 0 || len < 0) return;
    size_t s = static_cast<size_t>(start);
    size_t l = static_cast<size_t>(len);
    if (s >= o->text.size()) return;
    if (s + l > o->text.size()) l = o->text.size() - s;
    std::memcpy(buf, o->text.data() + s, l);
    buf[l] = '\0';
}

jsize JNICALL FakeJniEnv::fn_GetArrayLength(JNIEnv* env, jarray array) {
    FakeJniEnv* self = from_env(env);
    if (self == nullptr) return 0;
    const FakeJniObject* o = lookup_fake_object(self, array);
    if (o == nullptr) return 0;
    if (o->kind == 2) return static_cast<jsize>(o->bytes.size());
    if (o->kind == 3) return static_cast<jsize>(o->elements.size());
    if (o->kind == 1) return static_cast<jsize>(o->text.size());
    return 0;
}

jobjectArray JNICALL FakeJniEnv::fn_NewObjectArray(JNIEnv* env, jsize length,
                                                   jclass element_class,
                                                   jobject initial) {
    FakeJniEnv* self = from_env(env);
    if (self == nullptr) return nullptr;
    return self->new_object_array(length, element_class, initial);
}

jobject JNICALL FakeJniEnv::fn_GetObjectArrayElement(JNIEnv* env,
                                                     jobjectArray array,
                                                     jsize index) {
    FakeJniEnv* self = from_env(env);
    if (self == nullptr || index < 0) return nullptr;
    FakeJniObject* o = lookup_fake_object(
        self, reinterpret_cast<const void*>(array));
    if (o == nullptr || o->kind != 3 ||
        static_cast<size_t>(index) >= o->elements.size()) {
        return nullptr;
    }
    return reinterpret_cast<jobject>(o->elements[static_cast<size_t>(index)]);
}

void JNICALL FakeJniEnv::fn_SetObjectArrayElement(JNIEnv* env,
                                                  jobjectArray array,
                                                  jsize index, jobject value) {
    FakeJniEnv* self = from_env(env);
    if (self == nullptr || index < 0) return;
    FakeJniObject* o = lookup_fake_object(
        self, reinterpret_cast<const void*>(array));
    if (o == nullptr || o->kind != 3 ||
        static_cast<size_t>(index) >= o->elements.size()) {
        return;
    }
    FakeJniObject* v = nullptr;
    if (value != nullptr) {
        v = lookup_fake_object(self, value);
    }
    o->elements[static_cast<size_t>(index)] = v;
}

jbyteArray JNICALL FakeJniEnv::fn_NewByteArray(JNIEnv* env, jsize length) {
    FakeJniEnv* self = from_env(env);
    if (self == nullptr || length < 0) return nullptr;
    FakeJniObject* o = self->alloc(2);
    o->bytes.assign(static_cast<size_t>(length), 0);
    return reinterpret_cast<jbyteArray>(o);
}

jbyte* JNICALL FakeJniEnv::fn_GetByteArrayElements(JNIEnv* env,
                                                   jbyteArray array,
                                                   jboolean* is_copy) {
    if (is_copy != nullptr) *is_copy = JNI_FALSE;
    FakeJniEnv* self = from_env(env);
    if (self == nullptr) return nullptr;
    FakeJniObject* o = lookup_fake_object(
        self, reinterpret_cast<const void*>(array));
    if (o == nullptr || o->kind != 2) return nullptr;
    if (o->bytes.empty()) return nullptr;
    return reinterpret_cast<jbyte*>(o->bytes.data());
}

void JNICALL FakeJniEnv::fn_ReleaseByteArrayElements(JNIEnv* env,
                                                     jbyteArray array,
                                                     jbyte* elems,
                                                     jint mode) {
    (void)env;
    (void)array;
    (void)elems;
    (void)mode;
}

void JNICALL FakeJniEnv::fn_GetByteArrayRegion(JNIEnv* env, jbyteArray array,
                                               jsize start, jsize len,
                                               jbyte* buf) {
    FakeJniEnv* self = from_env(env);
    if (self == nullptr || buf == nullptr || start < 0 || len < 0) return;
    FakeJniObject* o = lookup_fake_object(
        self, reinterpret_cast<const void*>(array));
    if (o == nullptr || o->kind != 2) return;
    size_t s = static_cast<size_t>(start);
    size_t l = static_cast<size_t>(len);
    if (s > o->bytes.size() || l > o->bytes.size() - s) {
        self->pending_exception_ = true;
        self->exception_message_ = "ArrayIndexOutOfBoundsException";
        return;
    }
    if (l > 0) std::memcpy(buf, o->bytes.data() + s, l);
}

void JNICALL FakeJniEnv::fn_SetByteArrayRegion(JNIEnv* env, jbyteArray array,
                                               jsize start, jsize len,
                                               const jbyte* buf) {
    FakeJniEnv* self = from_env(env);
    if (self == nullptr || buf == nullptr || start < 0 || len < 0) return;
    FakeJniObject* o = lookup_fake_object(
        self, reinterpret_cast<const void*>(array));
    if (o == nullptr || o->kind != 2) return;
    size_t s = static_cast<size_t>(start);
    size_t l = static_cast<size_t>(len);
    if (s > o->bytes.size() || l > o->bytes.size() - s) {
        self->pending_exception_ = true;
        self->exception_message_ = "ArrayIndexOutOfBoundsException";
        return;
    }
    if (l > 0) std::memcpy(o->bytes.data() + s, buf, l);
}

void* JNICALL FakeJniEnv::fn_GetPrimitiveArrayCritical(JNIEnv* env,
                                                       jarray array,
                                                       jboolean* is_copy) {
    if (is_copy != nullptr) *is_copy = JNI_FALSE;
    FakeJniEnv* self = from_env(env);
    if (self == nullptr) return nullptr;
    FakeJniObject* o = lookup_fake_object(
        self, reinterpret_cast<const void*>(array));
    if (o == nullptr) return nullptr;
    if (o->kind == 2) return o->bytes.empty() ? nullptr : o->bytes.data();
    if (o->kind == 1) return const_cast<char*>(o->text.c_str());
    return nullptr;
}

void JNICALL FakeJniEnv::fn_ReleasePrimitiveArrayCritical(JNIEnv* env,
                                                          jarray array,
                                                          void* carray,
                                                          jint mode) {
    (void)env;
    (void)array;
    (void)carray;
    (void)mode;
}

jobject JNICALL FakeJniEnv::fn_NewLocalRef(JNIEnv* env, jobject ref) {
    (void)env;
    return ref;
}

void JNICALL FakeJniEnv::fn_DeleteLocalRef(JNIEnv* env, jobject ref) {
    FakeJniEnv* self = from_env(env);
    if (self == nullptr || ref == nullptr) return;
    FakeJniObject* o = lookup_fake_object(self, ref);
    if (o == nullptr) return;
    auto& v = self->owned_;
    v.erase(std::remove(v.begin(), v.end(), o), v.end());
    delete o;
}

jint JNICALL FakeJniEnv::fn_PushLocalFrame(JNIEnv* env, jint capacity) {
    (void)env;
    (void)capacity;
    return 0;
}

jobject JNICALL FakeJniEnv::fn_PopLocalFrame(JNIEnv* env, jobject result) {
    (void)env;
    return result;
}

jboolean JNICALL FakeJniEnv::fn_IsSameObject(JNIEnv* env, jobject ref1,
                                             jobject ref2) {
    (void)env;
    return ref1 == ref2 ? JNI_TRUE : JNI_FALSE;
}

jint JNICALL FakeJniEnv::fn_Throw(JNIEnv* env, jthrowable obj) {
    (void)obj;
    FakeJniEnv* self = from_env(env);
    if (self == nullptr) return -1;
    self->pending_exception_ = true;
    self->exception_message_ = "java exception";
    return 0;
}

static JNIInvokeInterface g_fake_invoke;
static _JavaVM g_fake_java_vm;
static FakeJniEnv* g_fake_vm_env = nullptr;

static jint JNICALL fake_vm_destroy(JavaVM*) { return 0; }
static jint JNICALL fake_vm_attach(JavaVM*, JNIEnv** penv, void*) {
    if (penv) *penv = g_fake_vm_env ? g_fake_vm_env->jni_env() : nullptr;
    return 0;
}
static jint JNICALL fake_vm_detach(JavaVM*) { return 0; }
static jint JNICALL fake_vm_getenv(JavaVM*, void** penv, jint) {
    if (penv) *penv = g_fake_vm_env ? g_fake_vm_env->jni_env() : nullptr;
    return 0;
}

jint JNICALL FakeJniEnv::fn_GetJavaVM(JNIEnv* env, JavaVM** vm) {
    FakeJniEnv* self = from_env(env);
    g_fake_vm_env = self;
    g_fake_invoke.reserved0 = nullptr;
    g_fake_invoke.reserved1 = nullptr;
    g_fake_invoke.reserved2 = nullptr;
    g_fake_invoke.DestroyJavaVM = fake_vm_destroy;
    g_fake_invoke.AttachCurrentThread = fake_vm_attach;
    g_fake_invoke.DetachCurrentThread = fake_vm_detach;
    g_fake_invoke.GetEnv = fake_vm_getenv;
    g_fake_invoke.AttachCurrentThreadAsDaemon = fake_vm_attach;
    g_fake_java_vm.functions = &g_fake_invoke;
    if (vm) *vm = &g_fake_java_vm;
    return 0;
}

jobject JNICALL FakeJniEnv::fn_NewGlobalRef(JNIEnv* env, jobject obj) {
    (void)env;
    return obj;
}

void JNICALL FakeJniEnv::fn_DeleteGlobalRef(JNIEnv* env, jobject obj) {
    (void)env;
    (void)obj;
}

jclass JNICALL FakeJniEnv::fn_GetObjectClass(JNIEnv* env, jobject obj) {
    (void)obj;
    FakeJniEnv* self = from_env(env);
    if (self == nullptr) return nullptr;
    return self->new_class("java/lang/Object");
}

// ---------------------------------------------------------------------------
// CardeckAirplayNative
// ---------------------------------------------------------------------------
struct CardeckAirplayNative::Impl {
    std::mutex mu;
    void* lib = nullptr;
    std::string path;
    std::string last_error;
    FakeJniEnv env;

    jstring (*fn_version)(JNIEnv*, jobject) = nullptr;
    jstring (*fn_hello)(JNIEnv*, jobject) = nullptr;
    jbyteArray (*fn_media_avcc)(JNIEnv*, jobject, jbyteArray) = nullptr;
    jbyteArray (*fn_media_pack_nals)(JNIEnv*, jobject, jbyteArray) = nullptr;
    jbyteArray (*fn_screen_build_config)(JNIEnv*, jobject, jlong, jint, jint,
                                         jint, jlong, jint) = nullptr;
    jbyteArray (*fn_screen_seal)(JNIEnv*, jobject, jlong, jbyteArray, jlong,
                                 jint) = nullptr;
    jbyteArray (*fn_screen_keepalive)(JNIEnv*, jobject, jint, jint, jdouble,
                                      jint) = nullptr;
    jstring (*fn_ctrl_kind)(JNIEnv*, jobject, jbyteArray) = nullptr;
    jbyteArray (*fn_ctrl_respond)(JNIEnv*, jobject, jbyteArray) = nullptr;
    jbyteArray (*fn_timing_respond)(JNIEnv*, jobject, jbyteArray, jlong, jlong,
                                    jlong) = nullptr;
    jstring (*fn_hid_dispatch)(JNIEnv*, jobject, jbyteArray, jbyteArray) =
        nullptr;
    jbyteArray (*fn_pairing_identity)(JNIEnv*, jobject, jbyteArray) = nullptr;
    jlong (*fn_airplay_create)(JNIEnv*, jobject, jint, jbyteArray, jbyteArray,
                               jbyteArray, jint, jbyteArray) = nullptr;
    void (*fn_airplay_destroy)(JNIEnv*, jobject, jlong) = nullptr;

    // Session pump + pairing (optional; loaded best-effort so older libraries
    // without these exports still work for the legacy selftest path).
    jstring (*fn_airplay_info)(JNIEnv*, jobject, jlong) = nullptr;
    jstring (*fn_airplay_start_pairing)(JNIEnv*, jobject, jlong) = nullptr;
    jstring (*fn_airplay_provide_pin)(JNIEnv*, jobject, jlong, jbyteArray) =
        nullptr;
    jstring (*fn_airplay_on_bytes)(JNIEnv*, jobject, jlong, jbyteArray) =
        nullptr;
    jbyteArray (*fn_airplay_take_outbound)(JNIEnv*, jobject, jlong) = nullptr;
    void (*fn_airplay_set_identity_ex)(JNIEnv*, jobject, jlong, jbyteArray,
                                       jbyteArray, jbyteArray, jbyteArray,
                                       jbyteArray, jbyteArray, jbyteArray,
                                       jbyteArray) = nullptr;
    void (*fn_airplay_set_peer_public_key)(JNIEnv*, jobject, jlong,
                                           jbyteArray) = nullptr;
    void (*fn_airplay_set_stream_url_base)(JNIEnv*, jobject, jlong,
                                           jbyteArray) = nullptr;
    void (*fn_airplay_set_timing_port)(JNIEnv*, jobject, jlong, jint) = nullptr;
    void (*fn_airplay_set_auth_type)(JNIEnv*, jobject, jlong, jint) = nullptr;
    jstring (*fn_airplay_setup_auto)(JNIEnv*, jobject, jlong, jbyteArray) =
        nullptr;
    jstring (*fn_airplay_setup_plan)(JNIEnv*, jobject, jlong, jbyteArray,
                                     jint) = nullptr;
    jstring (*fn_airplay_mark_plan_modes)(JNIEnv*, jobject, jlong) = nullptr;
    jstring (*fn_airplay_keep_alive)(JNIEnv*, jobject, jlong) = nullptr;
    jstring (*fn_airplay_teardown)(JNIEnv*, jobject, jlong) = nullptr;
    jint (*fn_airplay_event_create)(JNIEnv*, jobject, jlong, jbyteArray,
                                    jbyteArray) = nullptr;
    jstring (*fn_airplay_event_on_bytes)(JNIEnv*, jobject, jlong,
                                         jbyteArray) = nullptr;
    jbyteArray (*fn_airplay_event_take_outbound)(JNIEnv*, jobject, jlong) =
        nullptr;
    jlong (*fn_session_create)(JNIEnv*, jobject, jlong) = nullptr;
    jint (*fn_session_tick)(JNIEnv*, jobject, jlong) = nullptr;
    void (*fn_session_flow_start)(JNIEnv*, jobject, jlong, jbyteArray,
                                  jbyteArray, jbyteArray, jint, jint, jint,
                                  jint) = nullptr;
    void (*fn_set_transport)(JNIEnv*, jobject, jlong, jobject) = nullptr;
    void (*fn_session_set_event_sink)(JNIEnv*, jobject, jlong, jobject) =
        nullptr;
    void (*fn_airplay_event_iap_bind)(JNIEnv*, jobject, jlong, jlong) = nullptr;
    void (*fn_airplay_send_iap_control)(JNIEnv*, jobject, jlong, jbyteArray) =
        nullptr;
    void (*fn_airplay_assert_modes_control)(JNIEnv*, jobject, jlong) = nullptr;
    jstring (*fn_airplay_audio_candidates)(JNIEnv*, jobject, jlong, jint) =
        nullptr;
    jstring (*fn_airplay_audio_plan_from_info)(JNIEnv*, jobject, jlong, jint,
                                               jint) = nullptr;
    jbyteArray (*fn_airplay_audio_seal_packet)(
        JNIEnv*, jobject, jbyteArray, jint, jint, jint, jint, jlong, jbyteArray,
        jint) = nullptr;
    jbyteArray (*fn_airplay_audio_sync_packet)(JNIEnv*, jobject, jint, jint,
                                               jint, jlong, jint, jint) = nullptr;
    void (*fn_set_log_file)(JNIEnv*, jobject, jstring) = nullptr;
    jbyteArray (*fn_take_logs)(JNIEnv*, jobject) = nullptr;
};

CardeckAirplayNative::CardeckAirplayNative()
    : impl_(new Impl()) {}

CardeckAirplayNative::~CardeckAirplayNative() {
    unload();
}

bool CardeckAirplayNative::load(const std::string& path) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib != nullptr) return true;
    impl_->last_error.clear();
    void* h = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (h == nullptr) {
        const char* err = dlerror();
        impl_->last_error = err != nullptr ? err : "dlopen failed";
        return false;
    }
    bool ok = true;
    auto load_sym = [&](const char* name, void*& out) {
        void* p = dlsym(h, name);
        if (p == nullptr) {
            if (ok) {
                impl_->last_error = std::string("missing symbol: ") + name;
            }
            ok = false;
        }
        out = p;
    };
    void* p = nullptr;
#define CARPLAY_LOAD_JNI(field, symbol)                                   \
    do {                                                                  \
        p = nullptr;                                                      \
        load_sym(symbol, p);                                              \
        field = reinterpret_cast<decltype(field)>(p);                     \
    } while (0)
    CARPLAY_LOAD_JNI(
        impl_->fn_version,
        "Java_io_github_shaonialife_cardeck_protocol_NativeBridge_"
        "nativeVersion");
    CARPLAY_LOAD_JNI(
        impl_->fn_hello,
        "Java_io_github_shaonialife_cardeck_protocol_NativeBridge_"
        "nativeHello");
    CARPLAY_LOAD_JNI(
        impl_->fn_media_avcc,
        "Java_io_github_shaonialife_cardeck_protocol_NativeBridge_"
        "nativeMediaAvcC");
    CARPLAY_LOAD_JNI(
        impl_->fn_media_pack_nals,
        "Java_io_github_shaonialife_cardeck_protocol_NativeBridge_"
        "nativeMediaPackNals");
    CARPLAY_LOAD_JNI(
        impl_->fn_screen_build_config,
        "Java_io_github_shaonialife_cardeck_protocol_NativeBridge_"
        "nativeAirplayScreenBuildConfigHeader");
    CARPLAY_LOAD_JNI(
        impl_->fn_screen_seal,
        "Java_io_github_shaonialife_cardeck_protocol_NativeBridge_"
        "nativeAirplayScreenSealFrame");
    CARPLAY_LOAD_JNI(
        impl_->fn_screen_keepalive,
        "Java_io_github_shaonialife_cardeck_protocol_NativeBridge_"
        "nativeAirplayScreenKeepAliveFrame");
    CARPLAY_LOAD_JNI(
        impl_->fn_ctrl_kind,
        "Java_io_github_shaonialife_cardeck_protocol_NativeBridge_"
        "nativeAirplayCtrlKind");
    CARPLAY_LOAD_JNI(
        impl_->fn_ctrl_respond,
        "Java_io_github_shaonialife_cardeck_protocol_NativeBridge_"
        "nativeAirplayCtrlRespond");
    CARPLAY_LOAD_JNI(
        impl_->fn_timing_respond,
        "Java_io_github_shaonialife_cardeck_protocol_NativeBridge_"
        "nativeAirplayTimingRespond");
    CARPLAY_LOAD_JNI(
        impl_->fn_hid_dispatch,
        "Java_io_github_shaonialife_cardeck_protocol_NativeBridge_"
        "nativeAirplayHidDispatch");
    CARPLAY_LOAD_JNI(
        impl_->fn_pairing_identity,
        "Java_io_github_shaonialife_cardeck_protocol_NativeBridge_"
        "nativePairingIdentityKeyPair");
    CARPLAY_LOAD_JNI(
        impl_->fn_airplay_create,
        "Java_io_github_shaonialife_cardeck_protocol_NativeBridge_"
        "nativeAirplayCreate");
    CARPLAY_LOAD_JNI(
        impl_->fn_airplay_destroy,
        "Java_io_github_shaonialife_cardeck_protocol_NativeBridge_"
        "nativeAirplayDestroy");
#undef CARPLAY_LOAD_JNI

    // Optional session-pump / pairing exports.  They exist in the CarDeck
    // protocol library; missing ones leave the pointer null and the related
    // feature reports last_error instead of failing the whole dlopen.
#define CARPLAY_LOAD_OPT(field, symbol)                                   \
    do {                                                                  \
        void* p_opt = dlsym(h, symbol);                                   \
        field = reinterpret_cast<decltype(field)>(p_opt);                 \
    } while (0)
#define CARPLAY_JNI_PREFIX                                              \
    "Java_io_github_shaonialife_cardeck_protocol_NativeBridge_"
    CARPLAY_LOAD_OPT(impl_->fn_airplay_info,
                     CARPLAY_JNI_PREFIX "nativeAirplayInfo");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_start_pairing,
                     CARPLAY_JNI_PREFIX "nativeAirplayStartPairing");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_provide_pin,
                     CARPLAY_JNI_PREFIX "nativeAirplayProvidePin");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_on_bytes,
                     CARPLAY_JNI_PREFIX "nativeAirplayOnBytes");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_take_outbound,
                     CARPLAY_JNI_PREFIX "nativeAirplayTakeOutbound");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_set_identity_ex,
                     CARPLAY_JNI_PREFIX "nativeAirplaySetIdentityEx");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_set_peer_public_key,
                     CARPLAY_JNI_PREFIX "nativeAirplaySetPeerPublicKey");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_set_stream_url_base,
                     CARPLAY_JNI_PREFIX "nativeAirplaySetStreamUrlBase");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_set_timing_port,
                     CARPLAY_JNI_PREFIX "nativeAirplaySetTimingPort");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_set_auth_type,
                     CARPLAY_JNI_PREFIX "nativeAirplaySetAuthType");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_setup_auto,
                     CARPLAY_JNI_PREFIX "nativeAirplaySetupAuto");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_setup_plan,
                     CARPLAY_JNI_PREFIX "nativeAirplaySetupPlan");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_mark_plan_modes,
                     CARPLAY_JNI_PREFIX "nativeAirplayMarkPlanModes");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_keep_alive,
                     CARPLAY_JNI_PREFIX "nativeAirplayKeepAlive");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_teardown,
                     CARPLAY_JNI_PREFIX "nativeAirplayTeardown");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_event_create,
                     CARPLAY_JNI_PREFIX "nativeAirplayEventCreate");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_event_on_bytes,
                     CARPLAY_JNI_PREFIX "nativeAirplayEventOnBytes");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_event_take_outbound,
                     CARPLAY_JNI_PREFIX "nativeAirplayEventTakeOutbound");
    CARPLAY_LOAD_OPT(impl_->fn_session_create,
                     CARPLAY_JNI_PREFIX "nativeSessionCreate");
    CARPLAY_LOAD_OPT(impl_->fn_session_tick,
                     CARPLAY_JNI_PREFIX "nativeSessionTick");
    CARPLAY_LOAD_OPT(impl_->fn_session_flow_start,
                     CARPLAY_JNI_PREFIX "nativeSessionFlowStart");
    CARPLAY_LOAD_OPT(impl_->fn_set_transport,
                     CARPLAY_JNI_PREFIX "nativeSetTransport");
    CARPLAY_LOAD_OPT(impl_->fn_session_set_event_sink,
                     CARPLAY_JNI_PREFIX "nativeSessionSetEventSink");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_event_iap_bind,
                     CARPLAY_JNI_PREFIX "nativeAirplayEventIapBind");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_send_iap_control,
                     CARPLAY_JNI_PREFIX "nativeAirplaySendIapControl");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_assert_modes_control,
                     CARPLAY_JNI_PREFIX "nativeAirplayAssertModesControl");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_audio_candidates,
                     CARPLAY_JNI_PREFIX "nativeAirplayAudioCandidates");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_audio_plan_from_info,
                     CARPLAY_JNI_PREFIX "nativeAirplayAudioPlanFromInfo");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_audio_seal_packet,
                     CARPLAY_JNI_PREFIX "nativeAirplayAudioSealPacket");
    CARPLAY_LOAD_OPT(impl_->fn_airplay_audio_sync_packet,
                     CARPLAY_JNI_PREFIX "nativeAirplayAudioSyncPacket");
    CARPLAY_LOAD_OPT(impl_->fn_set_log_file,
                     CARPLAY_JNI_PREFIX "nativeSetLogFile");
    CARPLAY_LOAD_OPT(impl_->fn_take_logs,
                     CARPLAY_JNI_PREFIX "nativeTakeLogs");
#undef CARPLAY_LOAD_OPT
#undef CARPLAY_JNI_PREFIX
    if (!ok) {
        dlclose(h);
        impl_->fn_version = nullptr;
        impl_->fn_hello = nullptr;
        impl_->fn_media_avcc = nullptr;
        impl_->fn_media_pack_nals = nullptr;
        impl_->fn_screen_build_config = nullptr;
        impl_->fn_screen_seal = nullptr;
        impl_->fn_screen_keepalive = nullptr;
        impl_->fn_ctrl_kind = nullptr;
        impl_->fn_ctrl_respond = nullptr;
        impl_->fn_timing_respond = nullptr;
        impl_->fn_hid_dispatch = nullptr;
        impl_->fn_pairing_identity = nullptr;
        impl_->fn_airplay_create = nullptr;
        impl_->fn_airplay_destroy = nullptr;
        return false;
    }
    impl_->lib = h;
    impl_->path = path;
    return true;
}

void CardeckAirplayNative::unload() {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib != nullptr) {
        dlclose(impl_->lib);
        impl_->lib = nullptr;
    }
    impl_->path.clear();
    impl_->fn_version = nullptr;
    impl_->fn_hello = nullptr;
    impl_->fn_media_avcc = nullptr;
    impl_->fn_media_pack_nals = nullptr;
    impl_->fn_screen_build_config = nullptr;
    impl_->fn_screen_seal = nullptr;
    impl_->fn_screen_keepalive = nullptr;
    impl_->fn_ctrl_kind = nullptr;
    impl_->fn_ctrl_respond = nullptr;
    impl_->fn_timing_respond = nullptr;
    impl_->fn_hid_dispatch = nullptr;
    impl_->fn_pairing_identity = nullptr;
    impl_->fn_airplay_create = nullptr;
    impl_->fn_airplay_destroy = nullptr;
    impl_->fn_airplay_info = nullptr;
    impl_->fn_airplay_start_pairing = nullptr;
    impl_->fn_airplay_provide_pin = nullptr;
    impl_->fn_airplay_on_bytes = nullptr;
    impl_->fn_airplay_take_outbound = nullptr;
    impl_->fn_airplay_set_identity_ex = nullptr;
    impl_->fn_airplay_set_peer_public_key = nullptr;
    impl_->fn_airplay_set_stream_url_base = nullptr;
    impl_->fn_airplay_set_timing_port = nullptr;
    impl_->fn_airplay_set_auth_type = nullptr;
    impl_->fn_airplay_setup_auto = nullptr;
    impl_->fn_airplay_setup_plan = nullptr;
    impl_->fn_airplay_mark_plan_modes = nullptr;
    impl_->fn_airplay_keep_alive = nullptr;
    impl_->fn_airplay_teardown = nullptr;
    impl_->fn_airplay_event_create = nullptr;
    impl_->fn_airplay_event_on_bytes = nullptr;
    impl_->fn_airplay_event_take_outbound = nullptr;
    impl_->fn_airplay_assert_modes_control = nullptr;
    impl_->fn_set_log_file = nullptr;
    impl_->fn_take_logs = nullptr;
}

bool CardeckAirplayNative::loaded() const {
    std::lock_guard<std::mutex> lk(impl_->mu);
    return impl_->lib != nullptr;
}

const std::string& CardeckAirplayNative::path() const { return impl_->path; }

const std::string& CardeckAirplayNative::last_error() const {
    return impl_->last_error;
}

bool CardeckAirplayNative::native_version(std::string& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_version == nullptr) return false;
    impl_->env.clear_exception();
    jstring r = impl_->fn_version(impl_->env.jni_env(), nullptr);
    if (impl_->env.has_exception() || r == nullptr) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
        return false;
    }
    out = impl_->env.string_data(r);
    jni_delete_local(impl_->env, r);
    return true;
}

bool CardeckAirplayNative::native_hello(std::string& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_hello == nullptr) return false;
    impl_->env.clear_exception();
    jstring r = impl_->fn_hello(impl_->env.jni_env(), nullptr);
    if (impl_->env.has_exception() || r == nullptr) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
        return false;
    }
    out = impl_->env.string_data(r);
    jni_delete_local(impl_->env, r);
    return true;
}

bool CardeckAirplayNative::native_media_avcc(
    const std::vector<uint8_t>& annexb, std::vector<uint8_t>& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_media_avcc == nullptr) return false;
    impl_->env.clear_exception();
    jbyteArray in = impl_->env.new_byte_array(annexb);
    jbyteArray r =
        impl_->fn_media_avcc(impl_->env.jni_env(), nullptr, in);
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.byte_array_data(r);
        ok = !out.empty();
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, in);
    return ok;
}

bool CardeckAirplayNative::native_media_pack_nals(
    const std::vector<uint8_t>& annexb, std::vector<uint8_t>& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_media_pack_nals == nullptr)
        return false;
    impl_->env.clear_exception();
    jbyteArray in = impl_->env.new_byte_array(annexb);
    jbyteArray r =
        impl_->fn_media_pack_nals(impl_->env.jni_env(), nullptr, in);
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.byte_array_data(r);
        ok = !out.empty();
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, in);
    return ok;
}

bool CardeckAirplayNative::native_screen_build_config_header(
    int64_t handle, int width, int height, int fps, int64_t timestamp,
    int flags, std::vector<uint8_t>& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_screen_build_config == nullptr)
        return false;
    impl_->env.clear_exception();
    // JNI signature: (handle, bodyLen, width, height, nowNanos, epochNtpSecs).
    // The hpp parameter named "fps" carries bodyLen; "flags" carries
    // epochNtpSecs for this wrapper.
    jbyteArray r = impl_->fn_screen_build_config(
        impl_->env.jni_env(), nullptr, static_cast<jlong>(handle),
        static_cast<jint>(fps), static_cast<jint>(width),
        static_cast<jint>(height), static_cast<jlong>(timestamp),
        static_cast<jint>(flags));
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.byte_array_data(r);
        ok = out.size() == 128;
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    return ok;
}

bool CardeckAirplayNative::native_screen_seal_frame(
    int64_t handle, const std::vector<uint8_t>& payload, int64_t timestamp,
    int flags, std::vector<uint8_t>& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_screen_seal == nullptr) return false;
    impl_->env.clear_exception();
    jbyteArray in = impl_->env.new_byte_array(payload);
    jbyteArray r = impl_->fn_screen_seal(
        impl_->env.jni_env(), nullptr, static_cast<jlong>(handle), in,
        static_cast<jlong>(timestamp), static_cast<jint>(flags));
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.byte_array_data(r);
        ok = out.size() >= 128;
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, in);
    return ok;
}

bool CardeckAirplayNative::native_screen_keep_alive_frame(
    std::vector<uint8_t>& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_screen_keepalive == nullptr)
        return false;
    impl_->env.clear_exception();
    jbyteArray r = impl_->fn_screen_keepalive(impl_->env.jni_env(), nullptr, 0,
                                              0, 0.0, 30);
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.byte_array_data(r);
        ok = out.size() == 128;
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    return ok;
}

bool CardeckAirplayNative::native_ctrl_kind(
    const std::vector<uint8_t>& request, std::string& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_ctrl_kind == nullptr) return false;
    impl_->env.clear_exception();
    jbyteArray in = impl_->env.new_byte_array(request);
    jstring r = impl_->fn_ctrl_kind(impl_->env.jni_env(), nullptr, in);
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.string_data(r);
        ok = !out.empty();
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, in);
    return ok;
}

bool CardeckAirplayNative::native_ctrl_respond(
    const std::vector<uint8_t>& request, std::vector<uint8_t>& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_ctrl_respond == nullptr)
        return false;
    impl_->env.clear_exception();
    jbyteArray in = impl_->env.new_byte_array(request);
    jbyteArray r = impl_->fn_ctrl_respond(impl_->env.jni_env(), nullptr, in);
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.byte_array_data(r);
        ok = !out.empty();
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, in);
    return ok;
}

bool CardeckAirplayNative::native_timing_respond(
    const std::vector<uint8_t>& request, int64_t t1, int64_t t2, int64_t t3,
    std::vector<uint8_t>& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_timing_respond == nullptr)
        return false;
    impl_->env.clear_exception();
    jbyteArray in = impl_->env.new_byte_array(request);
    jbyteArray r = impl_->fn_timing_respond(
        impl_->env.jni_env(), nullptr, in, static_cast<jlong>(t1),
        static_cast<jlong>(t2), static_cast<jlong>(t3));
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.byte_array_data(r);
        ok = !out.empty();
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, in);
    return ok;
}

bool CardeckAirplayNative::native_hid_dispatch(
    const std::vector<uint8_t>& descriptor, const std::vector<uint8_t>& report,
    std::string& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_hid_dispatch == nullptr)
        return false;
    impl_->env.clear_exception();
    jbyteArray d = impl_->env.new_byte_array(descriptor);
    jbyteArray rpt = impl_->env.new_byte_array(report);
    jstring r =
        impl_->fn_hid_dispatch(impl_->env.jni_env(), nullptr, d, rpt);
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.string_data(r);
        ok = !out.empty();
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, d);
    jni_delete_local(impl_->env, rpt);
    return ok;
}

bool CardeckAirplayNative::native_pairing_identity_key_pair(
    const std::vector<uint8_t>& seed, std::vector<uint8_t>& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_pairing_identity == nullptr)
        return false;
    impl_->env.clear_exception();
    // Empty seed means "generate a fresh random 64B [seed32][pub32]" (the JNI
    // method accepts a nullable ByteArray: null => random).
    jbyteArray in =
        seed.empty() ? nullptr : impl_->env.new_byte_array(seed);
    jbyteArray r =
        impl_->fn_pairing_identity(impl_->env.jni_env(), nullptr, in);
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.byte_array_data(r);
        ok = !out.empty();
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, in);
    return ok;
}

bool CardeckAirplayNative::native_airplay_create(
    int device_kind, const std::vector<uint8_t>& key_a,
    const std::vector<uint8_t>& key_b, const std::vector<uint8_t>& identity,
    int flag, const std::vector<uint8_t>& extra, int64_t& handle_out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_create == nullptr)
        return false;
    impl_->env.clear_exception();
    jbyteArray a = impl_->env.new_byte_array(key_a);
    jbyteArray b = impl_->env.new_byte_array(key_b);
    jbyteArray id = impl_->env.new_byte_array(identity);
    jbyteArray ex = impl_->env.new_byte_array(extra);
    jlong rc = impl_->fn_airplay_create(
        impl_->env.jni_env(), nullptr, static_cast<jint>(device_kind), a, b, id,
        static_cast<jint>(flag), ex);
    bool ok = false;
    if (!impl_->env.has_exception()) {
        handle_out = static_cast<int64_t>(rc);
        ok = rc != 0;
    } else {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, a);
    jni_delete_local(impl_->env, b);
    jni_delete_local(impl_->env, id);
    jni_delete_local(impl_->env, ex);
    return ok;
}

bool CardeckAirplayNative::native_airplay_destroy(int64_t handle) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_destroy == nullptr)
        return false;
    impl_->env.clear_exception();
    impl_->fn_airplay_destroy(impl_->env.jni_env(), nullptr,
                              static_cast<jlong>(handle));
    bool ok = !impl_->env.has_exception();
    if (!ok) impl_->env.clear_exception();
    return ok;
}

bool CardeckAirplayNative::native_airplay_info(int64_t handle,
                                               std::string& event_out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_info == nullptr) return false;
    impl_->env.clear_exception();
    jstring r = impl_->fn_airplay_info(impl_->env.jni_env(), nullptr,
                                       static_cast<jlong>(handle));
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        event_out = impl_->env.string_data(r);
        ok = true;
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    return ok;
}

bool CardeckAirplayNative::native_airplay_start_pairing(
    int64_t handle, std::string& event_out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_start_pairing == nullptr)
        return false;
    impl_->env.clear_exception();
    jstring r = impl_->fn_airplay_start_pairing(impl_->env.jni_env(), nullptr,
                                                static_cast<jlong>(handle));
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        event_out = impl_->env.string_data(r);
        ok = true;
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    return ok;
}

bool CardeckAirplayNative::native_airplay_provide_pin(
    int64_t handle, const std::vector<uint8_t>& pin, std::string& event_out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_provide_pin == nullptr)
        return false;
    impl_->env.clear_exception();
    jbyteArray in = impl_->env.new_byte_array(pin);
    jstring r = impl_->fn_airplay_provide_pin(
        impl_->env.jni_env(), nullptr, static_cast<jlong>(handle), in);
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        event_out = impl_->env.string_data(r);
        ok = true;
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, in);
    return ok;
}

bool CardeckAirplayNative::native_airplay_on_bytes(int64_t handle,
                                                   const uint8_t* data,
                                                   size_t len,
                                                   std::string& event_out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_on_bytes == nullptr)
        return false;
    impl_->env.clear_exception();
    std::vector<uint8_t> bytes;
    if (data != nullptr && len > 0) bytes.assign(data, data + len);
    jbyteArray in = impl_->env.new_byte_array(bytes);
    jstring r = impl_->fn_airplay_on_bytes(
        impl_->env.jni_env(), nullptr, static_cast<jlong>(handle), in);
    bool ok = false;
    if (!impl_->env.has_exception()) {
        ok = true;
        if (r != nullptr) {
            event_out = impl_->env.string_data(r);
            jni_delete_local(impl_->env, r);
        }
    } else {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, in);
    return ok;
}

bool CardeckAirplayNative::native_airplay_take_outbound(
    int64_t handle, std::vector<uint8_t>& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_take_outbound == nullptr)
        return false;
    impl_->env.clear_exception();
    jbyteArray r = impl_->fn_airplay_take_outbound(
        impl_->env.jni_env(), nullptr, static_cast<jlong>(handle));
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.byte_array_data(r);
        ok = !out.empty();
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    return ok;
}

bool CardeckAirplayNative::native_airplay_event_create(
    int64_t handle, const std::vector<uint8_t>& write_key,
    const std::vector<uint8_t>& read_key) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_event_create == nullptr)
        return false;
    impl_->env.clear_exception();
    jbyteArray wk = impl_->env.new_byte_array(write_key);
    jbyteArray rk = impl_->env.new_byte_array(read_key);
    jint r = impl_->fn_airplay_event_create(impl_->env.jni_env(), nullptr,
                                            static_cast<jlong>(handle), wk,
                                            rk);
    bool ok = false;
    if (!impl_->env.has_exception()) {
        ok = (r == 1);
    } else {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, wk);
    jni_delete_local(impl_->env, rk);
    return ok;
}

int64_t CardeckAirplayNative::native_session_create(int64_t endpoint) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_session_create == nullptr)
        return 0;
    impl_->env.clear_exception();
    jlong r = impl_->fn_session_create(impl_->env.jni_env(), nullptr,
                                       static_cast<jlong>(endpoint));
    if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
        return 0;
    }
    return static_cast<int64_t>(r);
}

void CardeckAirplayNative::native_session_tick(int64_t handle) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_session_tick == nullptr) return;
    impl_->env.clear_exception();
    impl_->fn_session_tick(impl_->env.jni_env(), nullptr,
                           static_cast<jlong>(handle));
    if (impl_->env.has_exception()) impl_->env.clear_exception();
}

void CardeckAirplayNative::native_session_flow_start(
    int64_t handle, const std::string& name, const std::string& mac,
    const std::string& lang, int tz, int dst, int wireless, int paired) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_session_flow_start == nullptr)
        return;
    impl_->env.clear_exception();
    jbyteArray n = impl_->env.new_byte_array(
        std::vector<uint8_t>(name.begin(), name.end()));
    jbyteArray m = impl_->env.new_byte_array(
        std::vector<uint8_t>(mac.begin(), mac.end()));
    jbyteArray l = impl_->env.new_byte_array(
        std::vector<uint8_t>(lang.begin(), lang.end()));
    impl_->fn_session_flow_start(impl_->env.jni_env(), nullptr,
                                 static_cast<jlong>(handle), n, m, l,
                                 static_cast<jint>(tz), static_cast<jint>(dst),
                                 static_cast<jint>(wireless),
                                 static_cast<jint>(paired));
    if (impl_->env.has_exception()) impl_->env.clear_exception();
    jni_delete_local(impl_->env, n);
    jni_delete_local(impl_->env, m);
    jni_delete_local(impl_->env, l);
}

bool CardeckAirplayNative::native_session_set_transport(
    int64_t handle,
    std::function<void(const std::vector<uint8_t>&)> cb) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_set_transport == nullptr)
        return false;
    impl_->env.clear_exception();
    jobject sender = impl_->env.new_transport_sender(std::move(cb));
    impl_->fn_set_transport(impl_->env.jni_env(), nullptr,
                            static_cast<jlong>(handle), sender);
    if (impl_->env.has_exception()) impl_->env.clear_exception();
    return true;
}

bool CardeckAirplayNative::native_session_set_event_sink(
    int64_t handle,
    std::function<void(int, const std::vector<uint8_t>&)> cb) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_session_set_event_sink == nullptr)
        return false;
    impl_->env.clear_exception();
    jobject sink = impl_->env.new_event_sink(std::move(cb));
    impl_->fn_session_set_event_sink(impl_->env.jni_env(), nullptr,
                                     static_cast<jlong>(handle), sink);
    if (impl_->env.has_exception()) impl_->env.clear_exception();
    return true;
}

void CardeckAirplayNative::native_airplay_event_iap_bind(int64_t air_handle,
                                                         int64_t iap2_handle) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_event_iap_bind == nullptr)
        return;
    impl_->env.clear_exception();
    impl_->fn_airplay_event_iap_bind(impl_->env.jni_env(), nullptr,
                                     static_cast<jlong>(air_handle),
                                     static_cast<jlong>(iap2_handle));
    if (impl_->env.has_exception()) impl_->env.clear_exception();
}

void CardeckAirplayNative::native_airplay_send_iap_control(
    int64_t air_handle, const std::vector<uint8_t>& data) {
    // May be called from native_session_tick/event callback while the wrapper
    // mutex is held; use the shared fake env without taking the mutex.
    if (impl_->lib == nullptr || impl_->fn_airplay_send_iap_control == nullptr)
        return;
    impl_->env.clear_exception();
    jbyteArray d = impl_->env.new_byte_array(data);
    impl_->fn_airplay_send_iap_control(impl_->env.jni_env(), nullptr,
                                       static_cast<jlong>(air_handle), d);
    if (impl_->env.has_exception()) impl_->env.clear_exception();
    jni_delete_local(impl_->env, d);
}

bool CardeckAirplayNative::native_airplay_event_on_bytes(
    int64_t handle, const uint8_t* data, size_t len, std::string& events_json) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_event_on_bytes == nullptr)
        return false;
    impl_->env.clear_exception();
    std::vector<uint8_t> bytes;
    if (data != nullptr && len > 0) bytes.assign(data, data + len);
    jbyteArray in = impl_->env.new_byte_array(bytes);
    jstring r = impl_->fn_airplay_event_on_bytes(
        impl_->env.jni_env(), nullptr, static_cast<jlong>(handle), in);
    bool ok = false;
    if (!impl_->env.has_exception()) {
        ok = true;
        if (r != nullptr) {
            events_json = impl_->env.string_data(r);
            jni_delete_local(impl_->env, r);
        }
    } else {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, in);
    return ok;
}

bool CardeckAirplayNative::native_airplay_event_take_outbound(
    int64_t handle, std::vector<uint8_t>& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr ||
        impl_->fn_airplay_event_take_outbound == nullptr)
        return false;
    impl_->env.clear_exception();
    jbyteArray r = impl_->fn_airplay_event_take_outbound(
        impl_->env.jni_env(), nullptr, static_cast<jlong>(handle));
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.byte_array_data(r);
        ok = !out.empty();
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    return ok;
}

void CardeckAirplayNative::native_airplay_assert_modes_control(int64_t handle) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr ||
        impl_->fn_airplay_assert_modes_control == nullptr)
        return;
    impl_->env.clear_exception();
    impl_->fn_airplay_assert_modes_control(impl_->env.jni_env(), nullptr,
                                           static_cast<jlong>(handle));
    if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
}

std::string CardeckAirplayNative::native_airplay_audio_candidates(
    int64_t handle, int prefer_compat) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr ||
        impl_->fn_airplay_audio_candidates == nullptr) {
        return std::string();
    }
    impl_->env.clear_exception();
    jstring r = impl_->fn_airplay_audio_candidates(
        impl_->env.jni_env(), nullptr, static_cast<jlong>(handle),
        static_cast<jint>(prefer_compat));
    std::string out;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.string_data(r);
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    return out;
}

std::string CardeckAirplayNative::native_airplay_audio_plan_from_info(
    int64_t handle, int prefer_compat, int control_port) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr ||
        impl_->fn_airplay_audio_plan_from_info == nullptr) {
        return std::string();
    }
    impl_->env.clear_exception();
    jstring r = impl_->fn_airplay_audio_plan_from_info(
        impl_->env.jni_env(), nullptr, static_cast<jlong>(handle),
        static_cast<jint>(prefer_compat), static_cast<jint>(control_port));
    std::string out;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.string_data(r);
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    return out;
}

bool CardeckAirplayNative::native_airplay_audio_seal_packet(
    const std::vector<uint8_t>& key, int seq, int timestamp, int payload_type,
    int marker, int64_t nonce_counter, const std::vector<uint8_t>& payload,
    int pcm_swap_be, std::vector<uint8_t>& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_audio_seal_packet == nullptr)
        return false;
    impl_->env.clear_exception();
    jbyteArray kin = impl_->env.new_byte_array(key);
    jbyteArray pin = impl_->env.new_byte_array(payload);
    jbyteArray r = impl_->fn_airplay_audio_seal_packet(
        impl_->env.jni_env(), nullptr, kin, static_cast<jint>(seq),
        static_cast<jint>(timestamp), static_cast<jint>(payload_type),
        static_cast<jint>(marker), static_cast<jlong>(nonce_counter), pin,
        static_cast<jint>(pcm_swap_be));
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.byte_array_data(r);
        ok = !out.empty();
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, kin);
    jni_delete_local(impl_->env, pin);
    return ok;
}

bool CardeckAirplayNative::native_airplay_audio_sync_packet(
    int seq, int current_ts, int next_ts, int64_t uptime_nanos, int first,
    int epoch_ntp_secs, std::vector<uint8_t>& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_audio_sync_packet == nullptr)
        return false;
    impl_->env.clear_exception();
    jbyteArray r = impl_->fn_airplay_audio_sync_packet(
        impl_->env.jni_env(), nullptr, static_cast<jint>(seq),
        static_cast<jint>(current_ts), static_cast<jint>(next_ts),
        static_cast<jlong>(uptime_nanos), static_cast<jint>(first),
        static_cast<jint>(epoch_ntp_secs));
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.byte_array_data(r);
        ok = !out.empty();
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    return ok;
}

void CardeckAirplayNative::native_airplay_set_identity_ex(
    int64_t handle, const std::vector<uint8_t>& device_id,
    const std::vector<uint8_t>& mac_address, const std::vector<uint8_t>& model,
    const std::vector<uint8_t>& name, const std::vector<uint8_t>& os_build,
    const std::vector<uint8_t>& correlation_uuid,
    const std::vector<uint8_t>& os_name,
    const std::vector<uint8_t>& os_version) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_set_identity_ex == nullptr)
        return;
    impl_->env.clear_exception();
    jbyteArray a =
        impl_->env.new_byte_array(device_id);
    jbyteArray b = impl_->env.new_byte_array(mac_address);
    jbyteArray c = impl_->env.new_byte_array(model);
    jbyteArray d = impl_->env.new_byte_array(name);
    jbyteArray e = impl_->env.new_byte_array(os_build);
    jbyteArray f = impl_->env.new_byte_array(correlation_uuid);
    jbyteArray g = impl_->env.new_byte_array(os_name);
    jbyteArray h = impl_->env.new_byte_array(os_version);
    impl_->fn_airplay_set_identity_ex(impl_->env.jni_env(), nullptr,
                                      static_cast<jlong>(handle), a, b, c, d,
                                      e, f, g, h);
    if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, a);
    jni_delete_local(impl_->env, b);
    jni_delete_local(impl_->env, c);
    jni_delete_local(impl_->env, d);
    jni_delete_local(impl_->env, e);
    jni_delete_local(impl_->env, f);
    jni_delete_local(impl_->env, g);
    jni_delete_local(impl_->env, h);
}

void CardeckAirplayNative::native_airplay_set_peer_public_key(
    int64_t handle, const std::vector<uint8_t>& pubkey) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr ||
        impl_->fn_airplay_set_peer_public_key == nullptr)
        return;
    impl_->env.clear_exception();
    jbyteArray in = impl_->env.new_byte_array(pubkey);
    impl_->fn_airplay_set_peer_public_key(impl_->env.jni_env(), nullptr,
                                          static_cast<jlong>(handle), in);
    if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, in);
}

void CardeckAirplayNative::native_airplay_set_stream_url_base(
    int64_t handle, const std::string& base) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_set_stream_url_base == nullptr)
        return;
    impl_->env.clear_exception();
    std::vector<uint8_t> bytes(base.begin(), base.end());
    jbyteArray in = impl_->env.new_byte_array(bytes);
    impl_->fn_airplay_set_stream_url_base(impl_->env.jni_env(), nullptr,
                                          static_cast<jlong>(handle), in);
    if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, in);
}

void CardeckAirplayNative::native_airplay_set_timing_port(int64_t handle,
                                                          int port) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_set_timing_port == nullptr)
        return;
    impl_->env.clear_exception();
    impl_->fn_airplay_set_timing_port(impl_->env.jni_env(), nullptr,
                                      static_cast<jlong>(handle),
                                      static_cast<jint>(port));
    if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
}

void CardeckAirplayNative::native_airplay_set_auth_type(int64_t handle,
                                                        int auth_type) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_set_auth_type == nullptr)
        return;
    impl_->env.clear_exception();
    impl_->fn_airplay_set_auth_type(impl_->env.jni_env(), nullptr,
                                    static_cast<jlong>(handle),
                                    static_cast<jint>(auth_type));
    if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
}

bool CardeckAirplayNative::native_airplay_setup_auto(
    int64_t handle, const std::vector<uint8_t>& announce_json,
    std::string& event_out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_setup_auto == nullptr)
        return false;
    impl_->env.clear_exception();
    jbyteArray in = impl_->env.new_byte_array(announce_json);
    jstring r = impl_->fn_airplay_setup_auto(
        impl_->env.jni_env(), nullptr, static_cast<jlong>(handle), in);
    bool ok = false;
    if (!impl_->env.has_exception()) {
        ok = true;
        if (r != nullptr) {
            event_out = impl_->env.string_data(r);
            jni_delete_local(impl_->env, r);
        }
    } else {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, in);
    return ok;
}

bool CardeckAirplayNative::native_airplay_setup_plan(
    int64_t handle, const std::vector<uint8_t>& plan_json, int after_control,
    std::string& event_out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_setup_plan == nullptr)
        return false;
    impl_->env.clear_exception();
    jbyteArray in = impl_->env.new_byte_array(plan_json);
    jstring r = impl_->fn_airplay_setup_plan(
        impl_->env.jni_env(), nullptr, static_cast<jlong>(handle), in,
        static_cast<jint>(after_control));
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        event_out = impl_->env.string_data(r);
        ok = true;
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, in);
    return ok;
}

bool CardeckAirplayNative::native_airplay_mark_plan_modes(
    int64_t handle, std::string& event_out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_mark_plan_modes == nullptr)
        return false;
    impl_->env.clear_exception();
    jstring r = impl_->fn_airplay_mark_plan_modes(
        impl_->env.jni_env(), nullptr, static_cast<jlong>(handle));
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        event_out = impl_->env.string_data(r);
        ok = true;
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    return ok;
}

bool CardeckAirplayNative::native_airplay_keep_alive(
    int64_t handle, std::string& event_out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_keep_alive == nullptr)
        return false;
    impl_->env.clear_exception();
    jstring r = impl_->fn_airplay_keep_alive(
        impl_->env.jni_env(), nullptr, static_cast<jlong>(handle));
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        event_out = impl_->env.string_data(r);
        ok = true;
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    return ok;
}

bool CardeckAirplayNative::native_airplay_teardown(int64_t handle,
                                                   std::string& event_out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_airplay_teardown == nullptr)
        return false;
    impl_->env.clear_exception();
    jstring r = impl_->fn_airplay_teardown(
        impl_->env.jni_env(), nullptr, static_cast<jlong>(handle));
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        event_out = impl_->env.string_data(r);
        ok = true;
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    return ok;
}

bool CardeckAirplayNative::native_set_log_file(const std::string& path) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_set_log_file == nullptr) return false;
    impl_->env.clear_exception();
    jstring s = impl_->env.new_string_utf(path);
    impl_->fn_set_log_file(impl_->env.jni_env(), nullptr, s);
    bool ok = !impl_->env.has_exception();
    if (!ok) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    jni_delete_local(impl_->env, s);
    return ok;
}

bool CardeckAirplayNative::native_take_logs(std::vector<uint8_t>& out) {
    std::lock_guard<std::mutex> lk(impl_->mu);
    if (impl_->lib == nullptr || impl_->fn_take_logs == nullptr) return false;
    impl_->env.clear_exception();
    jbyteArray r = impl_->fn_take_logs(impl_->env.jni_env(), nullptr);
    bool ok = false;
    if (!impl_->env.has_exception() && r != nullptr) {
        out = impl_->env.byte_array_data(r);
        ok = !out.empty();
        jni_delete_local(impl_->env, r);
    } else if (impl_->env.has_exception()) {
        impl_->last_error = impl_->env.exception_message();
        impl_->env.clear_exception();
    }
    return ok;
}

CardeckAirplayNative& cardeck_airplay_native() {
    static CardeckAirplayNative instance;
    return instance;
}

const char* default_airplay_library_path() {
    return "/data/local/tmp/carplay/libcardeck_protocol.so";
}

// ---------------------------------------------------------------------------
// Built-in protocol primitives
// ---------------------------------------------------------------------------
std::vector<uint8_t> airplay_fallback_sps_pps_annexb() {
    return fallback_sps_pps_annexb();
}

std::vector<uint8_t> airplay_fallback_idr_annexb() {
    return fallback_idr_annexb();
}

std::vector<uint8_t> airplay_builtin_avcc(const std::vector<uint8_t>& annexb) {
    std::vector<uint8_t> sps;
    std::vector<uint8_t> pps;
    auto nals = split_annexb_nals(annexb);
    for (const auto& nal : nals) {
        if (nal.empty()) continue;
        uint8_t t = nal[0] & 0x1F;
        if (t == 7 && sps.empty()) sps = nal;
        if (t == 8 && pps.empty()) pps = nal;
        if (!sps.empty() && !pps.empty()) break;
    }
    if (sps.empty()) {
        sps.assign(std::begin(kFallbackSps), std::end(kFallbackSps));
    }
    if (pps.empty()) {
        pps.assign(std::begin(kFallbackPps), std::end(kFallbackPps));
    }
    std::vector<uint8_t> out;
    out.reserve(16 + sps.size() + pps.size());
    out.push_back(0x01);
    out.push_back(sps.size() > 1 ? sps[1] : 0x42);
    out.push_back(sps.size() > 2 ? sps[2] : 0xC0);
    out.push_back(sps.size() > 3 ? sps[3] : 0x1F);
    out.push_back(0xFF);
    out.push_back(0xE1);
    out.push_back(static_cast<uint8_t>((sps.size() >> 8) & 0xFF));
    out.push_back(static_cast<uint8_t>(sps.size() & 0xFF));
    out.insert(out.end(), sps.begin(), sps.end());
    out.push_back(0x01);
    out.push_back(static_cast<uint8_t>((pps.size() >> 8) & 0xFF));
    out.push_back(static_cast<uint8_t>(pps.size() & 0xFF));
    out.insert(out.end(), pps.begin(), pps.end());
    return out;
}

std::vector<uint8_t> airplay_builtin_pack_nals(
    const std::vector<uint8_t>& annexb) {
    std::vector<uint8_t> out;
    auto nals = split_annexb_nals(annexb);
    if (nals.empty() && !annexb.empty()) {
        append_u32be(out, static_cast<uint32_t>(annexb.size()));
        out.insert(out.end(), annexb.begin(), annexb.end());
        return out;
    }
    for (const auto& nal : nals) {
        if (nal.empty()) continue;
        append_u32be(out, static_cast<uint32_t>(nal.size()));
        out.insert(out.end(), nal.begin(), nal.end());
    }
    return out;
}

std::vector<uint8_t> airplay_build_screen_frame_header(
    uint8_t opcode, uint32_t body_len, uint64_t ntp_timestamp, float width,
    float height, uint8_t flags) {
    std::vector<uint8_t> h(128, 0);
    put_le32(h, 0, body_len);
    h[4] = opcode;
    h[6] = flags;
    put_le64(h, 8, ntp_timestamp);
    put_le32(h, 40, float_to_bits(width));
    put_le32(h, 44, float_to_bits(height));
    return h;
}

std::vector<uint8_t> airplay_build_keepalive_frame() {
    return airplay_build_screen_frame_header(2, 0, 0, 0.0f, 0.0f, 0);
}

std::vector<uint8_t> airplay_build_ntp_response(
    const std::vector<uint8_t>& request) {
    size_t n = request.size() >= 48 ? 48 : 32;
    std::vector<uint8_t> resp(n, 0);
    size_t copy_n = std::min(request.size(), n);
    if (copy_n > 0) {
        std::memcpy(resp.data(), request.data(), copy_n);
    }
    uint8_t vn_mode = (n > 0) ? static_cast<uint8_t>((resp[0] & 0x38) | 0x04)
                              : 0x24;
    if (n > 0) resp[0] = vn_mode;
    if (n >= 48) {
        if (request.size() >= 48) {
            std::memcpy(&resp[24], &request[40], 8);
        }
        uint64_t now = ntp_now_u64();
        for (size_t i = 0; i < 8; ++i) {
            resp[32 + i] = static_cast<uint8_t>((now >> (8 * i)) & 0xFF);
            resp[40 + i] = static_cast<uint8_t>((now >> (8 * i)) & 0xFF);
        }
    } else {
        uint64_t now = ntp_now_u64();
        for (size_t i = 0; i < 8 && 24 + i < n; ++i) {
            resp[24 + i] = static_cast<uint8_t>((now >> (8 * i)) & 0xFF);
        }
    }
    return resp;
}

std::string airplay_builtin_hid_touch_json(
    const std::vector<uint8_t>& descriptor,
    const std::vector<uint8_t>& report) {
    std::vector<TouchContact> contacts;
    if (!report.empty() && !descriptor.empty()) {
        auto fields = parse_hid_input_fields(descriptor);
        bool has_ids = false;
        for (const auto& f : fields) {
            if (f.report_id != 0) {
                has_ids = true;
                break;
            }
        }
        int rid = 0;
        size_t body_off = 0;
        if (has_ids && report.size() > 0) {
            int candidate = report[0];
            bool match = false;
            for (const auto& f : fields) {
                if (f.report_id == candidate) {
                    match = true;
                    break;
                }
            }
            if (match) {
                rid = candidate;
                body_off = 1;
            }
        }
        std::vector<uint8_t> body(report.begin() +
                                      static_cast<ptrdiff_t>(body_off),
                                  report.end());
        std::vector<long long> tips;
        std::vector<long long> xs;
        std::vector<long long> ys;
        std::vector<long long> ids;
        long long contact_count = -1;
        for (const auto& f : fields) {
            if (f.report_id != rid) continue;
            long long val = static_cast<long long>(
                extract_hid_bits(body, f.bit_offset, f.size));
            if ((f.page == 0x0D || f.page == 0x01 || f.page == 0x00)) {
                if (f.usage == 0x42) {
                    tips.push_back(val);
                } else if (f.usage == 0x30) {
                    xs.push_back(val);
                } else if (f.usage == 0x31) {
                    ys.push_back(val);
                } else if (f.usage == 0x51) {
                    ids.push_back(val);
                } else if (f.usage == 0x54) {
                    contact_count = val;
                }
            }
        }
        if (xs.empty() && ys.empty() && body.size() >= 5) {
            long long x = static_cast<long long>(body[1]) |
                          (static_cast<long long>(body[2]) << 8);
            long long y = static_cast<long long>(body[3]) |
                          (static_cast<long long>(body[4]) << 8);
            xs.push_back(x);
            ys.push_back(y);
            long long tip = body[0] != 0 ? 1 : 0;
            tips.push_back(tip);
            ids.push_back(0);
        } else if (xs.empty() && body.size() >= 2) {
            xs.push_back(body[0]);
            ys.push_back(body[1]);
            tips.push_back(1);
            ids.push_back(0);
        }
        size_t n = std::max(std::max(tips.size(), xs.size()),
                            std::max(ys.size(), ids.size()));
        if (contact_count > 0 &&
            static_cast<size_t>(contact_count) < n) {
            n = static_cast<size_t>(contact_count);
        }
        for (size_t i = 0; i < n; ++i) {
            TouchContact c;
            c.slot = static_cast<int>(i < ids.size() ? ids[i]
                                                     : static_cast<long long>(i));
            c.x = static_cast<float>(i < xs.size() ? xs[i]
                                                   : (xs.empty() ? 0 : xs.back()));
            c.y = static_cast<float>(i < ys.size() ? ys[i]
                                                   : (ys.empty() ? 0 : ys.back()));
            if (i < tips.size()) {
                c.down = tips[i] != 0;
            } else {
                c.down = !body.empty();
            }
            contacts.push_back(c);
        }
    }
    if (contacts.empty()) {
        TouchContact c;
        c.slot = 0;
        c.x = 0.0f;
        c.y = 0.0f;
        c.down = false;
        contacts.push_back(c);
    }
    return format_touch_json(contacts);
}

// ---------------------------------------------------------------------------
// Controller pairing identity helpers (Ed25519, persisted on disk)
// ---------------------------------------------------------------------------
namespace {

std::string bytes_to_hex_str(const uint8_t* data, size_t len) {
    static const char kHex[] = "0123456789abcdef";
    std::string out;
    out.reserve(len * 2);
    for (size_t i = 0; i < len; ++i) {
        out.push_back(kHex[(data[i] >> 4) & 0xF]);
        out.push_back(kHex[data[i] & 0xF]);
    }
    return out;
}

std::string bytes_to_hex_str(const std::vector<uint8_t>& v) {
    return bytes_to_hex_str(v.empty() ? nullptr : v.data(), v.size());
}

int hex_nibble(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

bool hex_str_to_bytes(const std::string& hex, std::vector<uint8_t>& out) {
    out.clear();
    if (hex.empty() || (hex.size() % 2) != 0) return false;
    out.reserve(hex.size() / 2);
    for (size_t i = 0; i < hex.size(); i += 2) {
        int hi = hex_nibble(hex[i]);
        int lo = hex_nibble(hex[i + 1]);
        if (hi < 0 || lo < 0) {
            out.clear();
            return false;
        }
        out.push_back(static_cast<uint8_t>((hi << 4) | lo));
    }
    return true;
}

std::string base64_encode_std(const uint8_t* data, size_t len) {
    static const char kTab[] =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    out.reserve(((len + 2) / 3) * 4);
    for (size_t i = 0; i < len; i += 3) {
        uint32_t trip = (static_cast<uint32_t>(data[i]) << 16);
        if (i + 1 < len) trip |= static_cast<uint32_t>(data[i + 1]) << 8;
        if (i + 2 < len) trip |= static_cast<uint32_t>(data[i + 2]);
        out.push_back(kTab[(trip >> 18) & 0x3F]);
        out.push_back(kTab[(trip >> 12) & 0x3F]);
        out.push_back(i + 1 < len ? kTab[(trip >> 6) & 0x3F] : '=');
        out.push_back(i + 2 < len ? kTab[trip & 0x3F] : '=');
    }
    return out;
}

bool random_bytes_fill(uint8_t* out, size_t len) {
    if (out == nullptr || len == 0) return false;
    int fd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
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
    close(fd);
    return got == len;
}

std::string make_uuid_v4() {
    uint8_t b[16];
    if (!random_bytes_fill(b, sizeof(b))) {
        uint64_t s = static_cast<uint64_t>(time(nullptr)) ^
                     (static_cast<uint64_t>(getpid()) << 32);
        for (size_t i = 0; i < sizeof(b); ++i) {
            s = s * 6364136223846793005ULL + 1442695040888963407ULL;
            b[i] = static_cast<uint8_t>(s >> 33);
        }
    }
    b[6] = static_cast<uint8_t>((b[6] & 0x0F) | 0x40);
    b[8] = static_cast<uint8_t>((b[8] & 0x3F) | 0x80);
    char out[40];
    std::snprintf(out, sizeof(out),
                  "%02x%02x%02x%02x-%02x%02x-%02x%02x-%02x%02x-%02x%02x%02x%02x%02x%02x",
                  b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7], b[8], b[9],
                  b[10], b[11], b[12], b[13], b[14], b[15]);
    return std::string(out);
}

// Minimal JSON value extractors for the event JSON produced by the Rust
// session pump (flat keys, no nesting needed).
std::string json_opt_string(const std::string& json, const char* key) {
    std::string needle = std::string("\"") + key + "\"";
    size_t p = json.find(needle);
    if (p == std::string::npos) return std::string();
    p = json.find(':', p + needle.size());
    if (p == std::string::npos) return std::string();
    ++p;
    while (p < json.size() && (json[p] == ' ' || json[p] == '\t')) ++p;
    if (p >= json.size() || json[p] != '"') return std::string();
    ++p;
    std::string out;
    while (p < json.size() && json[p] != '"') {
        if (json[p] == '\\' && p + 1 < json.size()) {
            ++p;
        }
        out.push_back(json[p]);
        ++p;
    }
    return out;
}

int json_opt_int(const std::string& json, const char* key, int defval = 0) {
    std::string needle = std::string("\"") + key + "\"";
    size_t p = json.find(needle);
    if (p == std::string::npos) return defval;
    p = json.find(':', p + needle.size());
    if (p == std::string::npos) return defval;
    ++p;
    while (p < json.size() && (json[p] == ' ' || json[p] == '\t')) ++p;
    if (p < json.size() && (json[p] == '"' || json[p] == '\'')) ++p;
    bool neg = false;
    if (p < json.size() && json[p] == '-') {
        neg = true;
        ++p;
    }
    long v = 0;
    bool any = false;
    while (p < json.size() && json[p] >= '0' && json[p] <= '9') {
        v = v * 10 + (json[p] - '0');
        if (v > 4294967295L) break;
        any = true;
        ++p;
    }
    if (!any) return defval;
    return static_cast<int>(neg ? -v : v);
}

// Extract displays[0].widthPixels/heightPixels from an AirPlay /info event.
// The first /info exchange can carry an empty displays array; the post-setup
// info event is the one that advertises the head unit's real framebuffer
// (e.g. 1024x600 on the Desay SV unit).
bool parse_info_display_size(const std::string& ev, int& w, int& h) {
    w = 0;
    h = 0;
    size_t d = ev.find("\"displays\"");
    if (d == std::string::npos) return false;
    size_t arr = ev.find('[', d);
    if (arr == std::string::npos) return false;
    size_t obj = ev.find('{', arr);
    if (obj == std::string::npos) return false;
    size_t arr_end = ev.find(']', arr);
    if (arr_end != std::string::npos && obj > arr_end) return false;
    size_t obj_end = ev.find('}', obj);
    if (obj_end == std::string::npos) return false;
    std::string first = ev.substr(obj, obj_end - obj + 1);
    w = json_opt_int(first, "widthPixels", 0);
    h = json_opt_int(first, "heightPixels", 0);
    return w >= 64 && h >= 64 && w <= 4096 && h <= 4096;
}


struct AirPlayLayout {
    int display_w = 0;
    int display_h = 0;
    int view_x = 0;
    int view_y = 0;
    int view_w = 0;
    int view_h = 0;
    int safe_x = 0;
    int safe_y = 0;
    int safe_w = 0;
    int safe_h = 0;
    float zoom_factor = 1.0f;
    bool right_hand_flip = false;
    bool rounded_corners = false;
    bool has_view_area = false;
};

float json_opt_float_local(const std::string& j, const char* key, float def) {
    const std::string k = std::string("\"") + key + "\"";
    size_t p = j.find(k);
    if (p == std::string::npos) return def;
    p = j.find(':', p + k.size());
    if (p == std::string::npos) return def;
    char* end = nullptr;
    const float v = strtof(j.c_str() + p + 1, &end);
    return end == j.c_str() + p + 1 ? def : v;
}

bool json_opt_bool_local(const std::string& j, const char* key) {
    const std::string k = std::string("\"") + key + "\"";
    size_t p = j.find(k);
    if (p == std::string::npos) return false;
    p = j.find(':', p + k.size());
    if (p == std::string::npos) return false;
    while (++p < j.size() && (j[p] == ' ' || j[p] == '\t')) {}
    if (p + 4 <= j.size() && j.compare(p, 4, "true") == 0) return true;
    return p < j.size() && j[p] == '1';
}

AirPlayLayout parse_info_layout(const std::string& ev, int dw, int dh) {
    AirPlayLayout L;
    L.display_w = dw;
    L.display_h = dh;
    L.view_x = 0;
    L.view_y = 0;
    L.view_w = dw;
    L.view_h = dh;
    size_t va = ev.find("\"viewAreas\"");
    if (va != std::string::npos) {
        size_t ob = ev.find('{', va);
        if (ob != std::string::npos) {
            std::string area = ev.substr(ob, 1024);
            int ox = json_opt_int(area, "originXPixels", 0);
            int oy = json_opt_int(area, "originYPixels", 0);
            int vw = json_opt_int(area, "widthPixels", 0);
            int vh = json_opt_int(area, "heightPixels", 0);
            if (vw >= 64 && vh >= 64) {
                L.view_x = ox;
                L.view_y = oy;
                L.view_w = vw;
                L.view_h = vh;
                L.has_view_area = true;
            }
        }
    }
    size_t sa = ev.find("\"safeArea\"");
    if (sa != std::string::npos) {
        size_t ob = ev.find('{', sa);
        if (ob != std::string::npos) {
            std::string area = ev.substr(ob, 512);
            int sx = json_opt_int(area, "originXPixels", 0);
            int sy = json_opt_int(area, "originYPixels", 0);
            int sw = json_opt_int(area, "widthPixels", 0);
            int sh = json_opt_int(area, "heightPixels", 0);
            if (sw >= 64 && sh >= 64) {
                L.safe_x = sx;
                L.safe_y = sy;
                L.safe_w = sw;
                L.safe_h = sh;
            }
        }
    }
    L.zoom_factor = json_opt_float_local(ev, "zoomFactor", 1.0f);
    if (L.zoom_factor > 10.0f) L.zoom_factor /= 1000.0f;
    if (L.zoom_factor < 0.5f || L.zoom_factor > 2.0f) L.zoom_factor = 1.0f;
    L.right_hand_flip = json_opt_bool_local(ev, "rightHandDriveFlip");
    L.rounded_corners = json_opt_bool_local(ev, "dashboardRoundedCorners");
    if (L.rounded_corners && L.safe_w == 0) {
        int inset = std::min(dw, dh) / 24;
        L.safe_x = L.view_x + inset;
        L.safe_y = L.view_y + inset;
        L.safe_w = L.view_w - inset * 2;
        L.safe_h = L.view_h - inset * 2;
    }
    return L;
}

// Replicates OCar ScreenUtils density fallback for a car display when the car
// protocol did not provide an explicit screenDpi.  The known exact-resolution
// table is in OCar ScreenUtils.<clinit>; other resolutions use the aspect /
// diagonal heuristic (1024x600 -> 128 dpi).
int car_ui_dpi_for(int w, int h) {
    if ((w == 1280 && h == 720) || (w == 1920 && h == 720) ||
        (w == 1920 && h == 1080)) {
        return 160;
    }
    if (w == 1440 && h == 1920) return 182;
    if (w == 1280 && h == 480) return 116;
    if (w <= 0 || h <= 0) return 160;
    const double max_side = static_cast<double>(w > h ? w : h);
    const double min_side = static_cast<double>(w > h ? h : w);
    const double ratio = max_side / min_side;
    const double diag = std::sqrt(static_cast<double>(w) * w +
                                  static_cast<double>(h) * h);
    if (ratio >= 2.0) {
        if (diag >= 2800.0) return static_cast<int>(diag / 15.2);
        if (diag >= 10.0) return static_cast<int>(diag / 12.8);
    } else if (ratio >= 1.0) {
        if (diag >= 2800.0) return static_cast<int>(diag / 15.2);
        if (diag >= 1800.0) return static_cast<int>(diag / 11.8);
        if (diag >= 10.0) return static_cast<int>(diag / 9.2);
    }
    return 160;
}

bool file_write_private(const std::string& path, const std::string& data) {
    std::string tmp = path + ".tmp." + std::to_string(static_cast<long>(getpid()));
    int fd = open(tmp.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0) return false;
    const char* p = data.data();
    size_t left = data.size();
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
    fsync(fd);
    close(fd);
    if (!ok) {
        unlink(tmp.c_str());
        return false;
    }
    chmod(tmp.c_str(), 0600);
    return rename(tmp.c_str(), path.c_str()) == 0;
}

}  // namespace

// ---------------------------------------------------------------------------
// AirPlayCarPlaySession::Impl
// ---------------------------------------------------------------------------
struct AirPlayCarPlaySession::Impl {
    AirPlaySessionConfig cfg;
    std::atomic<bool> running{false};
    std::atomic<bool> ctrl_invite{false};
    std::atomic<bool> timing_exchanged{false};
    std::atomic<bool> rtsp_ready{false};
    std::atomic<bool> screen_connected{false};
    std::atomic<int> frames_sent{0};
    std::atomic<int> keepalives_sent{0};
    std::atomic<int> feedbacks_sent{0};
    std::atomic<uint64_t> video_bytes_sent{0};
    std::atomic<uint64_t> video_send_failures{0};
    std::atomic<uint64_t> video_dropped_oldest{0};
    std::atomic<int> video_queue_depth{0};
    std::atomic<int> active_cast_fps{30};
    std::atomic<int> touch_inject_ms{0};
    std::atomic<int> frame_queue_ms{0};
    std::atomic<int> ntp_proc_ms{0};
    std::atomic<bool> data_stream_lost{false};
    std::atomic<bool> data_sender_stop{false};
    struct QueuedVideoFrame {
        std::vector<uint8_t> annexb;
        int64_t pts_ns = 0;
        int64_t enqueue_ms = 0;
        bool keyframe = false;
    };
    std::mutex data_q_mu;
    std::condition_variable data_q_cv;
    std::deque<QueuedVideoFrame> data_queue;
    bool video_skip_until_keyframe = false;
    // A few frames only: under Wi-Fi / head-unit backpressure keep latency
    // bounded by dropping the oldest queued frame (drop-oldest), never by
    // blocking the encoder/read thread.
    static constexpr size_t kMaxVideoQueue = 10;
    std::thread data_sender_thread;
    std::atomic<uint16_t> local_ctrl_port{0};
    std::atomic<uint16_t> local_timing_port{0};
    std::atomic<bool> hardware_active{false};
    std::atomic<int32_t> ntp_epoch_anchor{0};
    std::mutex data_tx_mu;
    // Real hardware-video pipeline state: VideoConfig must be built from the
    // SPS/PPS of the actual screenrecord stream (not the fallback stream),
    // and every AirPlay video message must carry one complete access unit.
    std::atomic<bool> hw_config_sent{false};
    std::atomic<bool> hw_failed{false};
    std::atomic<bool> fallback_config_sent{false};

    std::mutex state_mu;
    std::string last_ctrl_kind;
    std::string last_hid_json;
    std::mutex hid_desc_mu;
    std::map<std::string, std::vector<uint8_t>> hid_descriptors;

    int ctrl_listen_fd = -1;
    int timing_fd = -1;
    std::mutex data_mu;
    int data_fd = -1;
    int rtsp_fd = -1;
    std::string rtsp_session = "1";
    int rtsp_cseq = 0;

    std::mutex target_mu;
    std::string target_host;
    uint16_t target_port = 0;

    // Native AirPlay session handle (set once pair-setup/verify created the
    // session; used by the control loop and by screen-frame sealing).
    std::atomic<int64_t> native_handle{0};

    // Controller pairing identity (Ed25519) + paired receiver identity,
    // persisted in <state_dir>/airplay_identity.txt.
    bool identity_loaded = false;
    std::string pairing_id;
    std::vector<uint8_t> controller_private_key;  // 32B Ed25519 seed
    std::vector<uint8_t> controller_public_key;   // 32B Ed25519 public key
    std::string receiver_id;                      // accessory pairing id
    std::vector<uint8_t> receiver_public_key;     // 32B accessory LTPK
    // A 403 on pair-setup means the car already trusts the iAP2 link; retry
    // the same connection as an already-paired controller (pair-verify path).
    bool pairing_forbidden = false;

    std::thread ctrl_thread;
    std::thread stats_thread;
    std::thread timing_thread;
    std::thread session_thread;
    std::thread hardware_thread;
    std::thread mdns_thread;

    // Structured one-line telemetry, comparable across wired/wireless runs.
    void stats_loop() {
        int last_frames = 0;
        uint64_t last_bytes = 0;
        int64_t last_ms = now_mono_ms();
        while (running.load()) {
            sleep_ms(1000);
            if (!running.load()) break;
            const int64_t now = now_mono_ms();
            const int frames = frames_sent.load();
            const uint64_t bytes = video_bytes_sent.load();
            const double secs = (now - last_ms) / 1000.0;
            const double fps = secs > 0 ? (frames - last_frames) / secs : 0.0;
            const double mbps = secs > 0
                ? ((bytes - last_bytes) * 8.0 / 1e6) / secs : 0.0;
            logf("stats: fps=%.1f mbps=%.2f frames_total=%d bytes_total=%llu "
                 "send_failures=%llu keepalives=%d feedbacks=%d queue=%d "
                 "drops=%llu touchMs=%d queueMs=%d ntpMs=%d",
                 fps, mbps, frames,
                 static_cast<unsigned long long>(bytes),
                 static_cast<unsigned long long>(video_send_failures.load()),
                 keepalives_sent.load(), feedbacks_sent.load(),
                 video_queue_depth.load(),
                 static_cast<unsigned long long>(video_dropped_oldest.load()),
                 touch_inject_ms.load(), frame_queue_ms.load(),
                 ntp_proc_ms.load());
            last_frames = frames;
            last_bytes = bytes;
            last_ms = now;
        }
    }

    // mDNS browse state (guarded by mdns_mu) for the receiver's
    // _airplay._tcp advertisement on the NCM link.
    struct MdnsSrvEntry {
        std::string instance;
        std::string target;
        uint16_t port = 0;
    };
    std::mutex mdns_mu;
    std::map<std::string, MdnsSrvEntry> mdns_srv;
    std::map<std::string, std::string> mdns_addrs;
    std::string mdns_last_host;
    uint16_t mdns_last_port = 0;

    FILE* inject_pipe = nullptr;
    int touch_socket_fd = -1;
    int touch_sock_fd = -1;
    int touch_sock_port = 0;
    std::mutex touch_socket_mu;
    static constexpr const char* kTouchPortFile =
        "/data/local/tmp/carplay/touch.port";

    // Per-vehicle profile: the full /info JSON is the authoritative source
    // for display/viewArea/insets/zoom/hidDevices and is persisted under a
    // deviceID-specific name plus last_vehicle.json for the next reconnect.
    void load_last_vehicle_profile() {
        std::string path = cfg.state_dir + "/last_vehicle.json";
        std::string txt = read_text_file_limited(path.c_str());
        if (txt.empty()) return;
        int w = 0, h = 0;
        if (parse_info_display_size(txt, w, h)) {
            cfg.screen_width = static_cast<uint16_t>(w);
            cfg.screen_height = static_cast<uint16_t>(h);
            cfg.canvas_width = static_cast<float>(w);
            cfg.canvas_height = static_cast<float>(h);
            cfg.phone_width = w;
            cfg.phone_height = h;
            layout = parse_info_layout(txt, w, h);
            logf("vehicle profile: loaded last %s display=%dx%d bytes=%zu "
                 "layout=%d,%d %dx%d zoom=%.3f flip=%d rounded=%d",
                 path.c_str(), w, h, txt.size(), layout.view_x,
                 layout.view_y, layout.view_w, layout.view_h,
                 layout.zoom_factor, layout.right_hand_flip ? 1 : 0,
                 layout.rounded_corners ? 1 : 0);
        }
    }

    void save_vehicle_profile(const std::string& ev, int dw, int dh) {
        std::string did = json_opt_string(ev, "deviceID");
        std::string features = json_opt_string(ev, "features");
        int ox = json_opt_int(ev, "originXPixels", 0);
        int oy = json_opt_int(ev, "originYPixels", 0);
        int vw = json_opt_int(ev, "widthPixels", 0);
        int vh = json_opt_int(ev, "heightPixels", 0);
        int hidCount = json_opt_int(ev, "hidDevicesCount", 0);
        std::string style = json_opt_string(ev, "userInterfaceStyle");
        logf("vehicle profile: id=%s features=%s display=%dx%d viewArea=%d,%d "
             "%dx%d zoom=%d style=%s rtlFlip=%d rounded=%d hidDevices=%d "
             "bytes=%zu",
             did.c_str(), features.c_str(), dw, dh, ox, oy, vw, vh,
             json_opt_int(ev, "zoomFactor", 0), style.c_str(),
             json_opt_int(ev, "rightHandDriveFlip", 0),
             json_opt_int(ev, "dashboardRoundedCorners", 0), hidCount,
             ev.size());
        std::string safe;
        for (char c : did) {
            safe.push_back((c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') ||
                           (c >= 'A' && c <= 'Z') || c == '-' || c == '_'
                               ? c : '_');
        }
        if (safe.empty()) safe = "unknown";
        std::string p1 = cfg.state_dir + "/vehicle_" + safe + ".json";
        if (!file_write_private(p1, ev)) {
            logf("vehicle profile: write %s failed: %s", p1.c_str(),
                 strerror(errno));
        }
        if (!file_write_private(cfg.state_dir + "/last_vehicle.json", ev)) {
            logf("vehicle profile: write last_vehicle.json failed: %s",
                 strerror(errno));
        }
    }
    struct TouchInjectSlot {
        bool down = false;
        int last_x = -1;
        int last_y = -1;
        int down_x = 0;
        int down_y = 0;
        bool moved = false;
        int64_t last_move_ms = 0;
    };
    std::vector<TouchInjectSlot> inject_slots;
    AirPlayLayout layout;
    bool last_hid_touch_down = false;
    int inject_display_id = 0;
    static constexpr const char* kCastDisplayFile =
        "/data/local/tmp/carplay/ocar_cast_display_id";
    static constexpr const char* kCastPidFile =
        "/data/local/tmp/carplay/ocar_cast.pid";

    // AirPlay audio stream (PCM over RTP); capture helper outputs raw PCM16LE.
    std::thread audio_thread;
    std::atomic<bool> audio_stop{false};
    int audio_local_ctrl_fd = -1;
    uint16_t audio_local_ctrl_port = 0;
    int audio_sample_rate = 48000;
    int audio_candidate_stream_type = 100;
    bool audio_candidate_aac = false;
    bool audio_started_once = false;
    int audio_latency_ms = 250;

    void stop_audio_sender() {
        audio_stop.store(true);
        (void)system("pkill -f com.n.ocarhost.AudioCaptureHost "
                     ">/dev/null 2>&1");
        if (audio_thread.joinable()) audio_thread.join();
    }

    void audio_loop(std::string host, int data_port, int control_port,
                    std::vector<uint8_t> key, int stream_type,
                    int sample_rate, bool aac) {
        tune_current_thread("audio");
        auto& native = cardeck_airplay_native();
        int ufd = connect_udp_timeout(host, static_cast<uint16_t>(data_port));
        int cfd = control_port > 0
                      ? connect_udp_timeout(host,
                                            static_cast<uint16_t>(control_port))
                      : -1;
        if (ufd < 0) {
            logf("audio: UDP data socket connect %s:%d failed (%s)",
                 host.c_str(), data_port, strerror(errno));
            if (cfd >= 0) close(cfd);
            return;
        }
        char cmd[512];
        std::snprintf(cmd, sizeof(cmd),
                      "CLASSPATH=/data/local/tmp/carplay/ocarhost.dex "
                      "/system/bin/app_process /system/bin "
                      "com.n.ocarhost.AudioCaptureHost %d %d "
                      "2>>/data/local/tmp/carplay/audiocapture.log",
                      sample_rate, aac ? 1 : 0);
        FILE* p = popen(cmd, "r");
        if (p == nullptr) {
            logf("audio: capture helper popen failed");
            close(ufd);
            if (cfd >= 0) close(cfd);
            return;
        }
        const int pfd = fileno(p);
        const int wireless_redundancy =
            cfg.ncm_ifname.rfind("wlan", 0) == 0 ? 2 : 0;
        std::deque<std::vector<uint8_t>> redundancy_history;
        uint64_t redundancy_sends = 0;
        const int32_t ntp_epoch = ntp_epoch_anchor.load();
        logf("audio: sender started type=%d %s %dHz dataPort=%d controlPort=%d "
             "key=%zuB latencyMs=%d ntpAnchor=%d redundancy=%d",
             stream_type, aac ? "AAC-LC" : "PCM", sample_rate, data_port,
             control_port, key.size(), audio_latency_ms, ntp_epoch,
             wireless_redundancy);
        int seq = 0;
        int timestamp = 0;
        int64_t nonce = 0;
        int marker = 1;
        int sync_seq = 0;
        int64_t last_sync_ns = 0;
        const int samples_per_packet = aac ? 1024 : 352;
        const int64_t frame_ns =
            static_cast<int64_t>(samples_per_packet) * 1000000000LL /
            sample_rate;
        int64_t next_send_ns = 0;
        int packets = 0;
        int64_t last_log_ms = now_mono_ms();
        std::vector<uint8_t> payload;
        std::vector<uint8_t> wire;
        std::vector<uint8_t> sync_packet;
        while (!audio_stop.load() && running.load()) {
            payload.clear();
            if (!aac) {
                payload.resize(1408);
                size_t got = 0;
                while (got < payload.size()) {
                    ssize_t n = read(pfd, payload.data() + got,
                                     payload.size() - got);
                    if (n <= 0) break;
                    got += static_cast<size_t>(n);
                }
                if (got < payload.size()) break;
            } else {
                uint8_t lb[4];
                size_t got = 0;
                while (got < 4) {
                    ssize_t n = read(pfd, lb + got, 4 - got);
                    if (n <= 0) break;
                    got += static_cast<size_t>(n);
                }
                if (got < 4) break;
                const uint32_t len = (static_cast<uint32_t>(lb[0]) << 24) |
                                     (static_cast<uint32_t>(lb[1]) << 16) |
                                     (static_cast<uint32_t>(lb[2]) << 8) |
                                     static_cast<uint32_t>(lb[3]);
                if (len == 0 || len > 65536) break;
                payload.resize(len);
                got = 0;
                while (got < len) {
                    ssize_t n = read(pfd, payload.data() + got, len - got);
                    if (n <= 0) break;
                    got += static_cast<size_t>(n);
                }
                if (got < len) break;
            }
            struct timespec ts;
            clock_gettime(CLOCK_MONOTONIC, &ts);
            int64_t now_ns = static_cast<int64_t>(ts.tv_sec) * 1000000000LL +
                             ts.tv_nsec;
            if (next_send_ns == 0) next_send_ns = now_ns;
            if (now_ns < next_send_ns) {
                const int64_t wait_ns = next_send_ns - now_ns;
                struct timespec req;
                req.tv_sec = static_cast<time_t>(wait_ns / 1000000000LL);
                req.tv_nsec = static_cast<long>(wait_ns % 1000000000LL);
                nanosleep(&req, nullptr);
                now_ns = next_send_ns;
            } else if (now_ns - next_send_ns > 200000000LL) {
                next_send_ns = now_ns;
            }
            wire.clear();
            if (!native.native_airplay_audio_seal_packet(
                    key, seq, timestamp, stream_type, marker, nonce, payload,
                    aac ? 0 : 1, wire)) {
                if (packets < 3) {
                    logf("audio: seal failed seq=%d ts=%d", seq, timestamp);
                }
            } else if (!wire.empty()) {
                ssize_t sn = send(ufd, wire.data(), wire.size(), 0);
                if (sn < 0 && packets < 3) {
                    logf("audio: UDP send failed (%s)", strerror(errno));
                }
                if (packets < 3) {
                    logf("audio: sent pkt#%d seq=%d ts=%d len=%zu", packets,
                         seq, timestamp, wire.size());
                }
                // RFC2198-style audio redundancy: resend the previous 1-2
                // sealed packets on Wi-Fi.  A receiver jitter buffer drops the
                // duplicate RTP sequence numbers, while a lost original is
                // recovered within one packet interval (7-21 ms).
                redundancy_history.push_back(wire);
                while (redundancy_history.size() >
                       static_cast<size_t>(wireless_redundancy + 1)) {
                    redundancy_history.pop_front();
                }
                for (int r = 1; r <= wireless_redundancy &&
                                r < static_cast<int>(redundancy_history.size());
                     ++r) {
                    const std::vector<uint8_t>& old =
                        redundancy_history[redundancy_history.size() - 1 - r];
                    if (!old.empty()) {
                        (void)send(ufd, old.data(), old.size(), 0);
                        ++redundancy_sends;
                    }
                }
            }
            ++packets;
            seq = (seq + 1) & 0xFFFF;
            timestamp += samples_per_packet;
            ++nonce;
            marker = 0;
            next_send_ns += frame_ns;
            now_ns = 0;
            clock_gettime(CLOCK_MONOTONIC, &ts);
            now_ns = static_cast<int64_t>(ts.tv_sec) * 1000000000LL +
                     ts.tv_nsec;
            if (cfd >= 0 && (last_sync_ns == 0 ||
                             now_ns - last_sync_ns >= 1000000000LL)) {
                sync_packet.clear();
                if (native.native_airplay_audio_sync_packet(
                        sync_seq, timestamp - samples_per_packet, timestamp,
                        now_ns, last_sync_ns == 0 ? 1 : 0, ntp_epoch,
                        sync_packet) &&
                    !sync_packet.empty()) {
                    (void)send(cfd, sync_packet.data(), sync_packet.size(), 0);
                    if (last_sync_ns == 0) {
                        logf("audio: first sync seq=%d ts=%d ntpAnchor=%d "
                             "uptimeNs=%lld", sync_seq, timestamp, ntp_epoch,
                             static_cast<long long>(now_ns));
                    }
                }
                sync_seq = (sync_seq + 1) & 0xFFFF;
                last_sync_ns = now_ns;
            }
            const int64_t now_ms = now_mono_ms();
            if (now_ms - last_log_ms >= 5000) {
                last_log_ms = now_ms;
                logf("audio: packets=%d seq=%d ts=%d latencyMs=%d "
                     "redundancySends=%llu ntpAnchor=%d",
                     packets, seq, timestamp, audio_latency_ms,
                     static_cast<unsigned long long>(redundancy_sends),
                     ntp_epoch);
            }
        }
        (void)system("pkill -f com.n.ocarhost.AudioCaptureHost "
                     ">/dev/null 2>&1");
        pclose(p);
        close(ufd);
        if (cfd >= 0) close(cfd);
        logf("audio: sender loop ended packets=%d", packets);
    }

    void start_audio_sender(const std::string& host, int data_port,
                            int control_port, const std::vector<uint8_t>& key,
                            int stream_type, int sample_rate, bool aac) {
        stop_audio_sender();
        audio_started_once = true;
        audio_stop.store(false);
        audio_thread = std::thread([this, host, data_port, control_port, key,
                                    stream_type, sample_rate, aac]() {
            audio_loop(host, data_port, control_port, key, stream_type,
                       sample_rate, aac);
        });
    }

    bool start();
    void stop();

    void logf(const char* fmt, ...) {
        char body[1024];
        va_list ap;
        va_start(ap, fmt);
        vsnprintf(body, sizeof(body), fmt, ap);
        va_end(ap);
        if (cfg.logger) {
            cfg.logger(body);
        } else {
            fprintf(stderr, "[airplay] %s\n", body);
            fflush(stderr);
        }
    }

    void get_target(std::string& host, uint16_t& port) {
        std::lock_guard<std::mutex> lk(target_mu);
        host = target_host;
        port = target_port;
    }

    void set_target_if_empty(const std::string& host, uint16_t port) {
        std::lock_guard<std::mutex> lk(target_mu);
        if (target_host.empty() && !host.empty()) {
            target_host = host;
            if (target_port == 0) target_port = port;
        }
    }

    std::string identity_file_path() const {
        return cfg.state_dir + "/airplay_identity.txt";
    }

    // Persists the controller pairing identity (pairing id + Ed25519 seed +
    // derived public key) and, once pair-setup completed, the receiver's
    // pairing id + long-term public key (used for pair-verify on reconnect).
    void save_identity() {
        std::string content;
        content += "pairing_id=" + pairing_id + "\n";
        content += "private_key=" +
                   bytes_to_hex_str(controller_private_key) + "\n";
        content += "public_key=" +
                   bytes_to_hex_str(controller_public_key) + "\n";
        if (!receiver_id.empty() && receiver_public_key.size() == 32) {
            content += "receiver_id=" + receiver_id + "\n";
            content += "receiver_pub=" +
                       bytes_to_hex_str(receiver_public_key) + "\n";
        }
        const std::string path = identity_file_path();
        if (!file_write_private(path, content)) {
            logf("pairing identity: save %s failed: %s", path.c_str(),
                 strerror(errno));
        } else {
            logf("pairing identity: saved %s", path.c_str());
        }
    }

    // Loads <state_dir>/airplay_identity.txt or generates a fresh Ed25519
    // controller identity via nativePairingIdentityKeyPair.
    bool load_or_create_identity() {
        if (identity_loaded) return !pairing_id.empty();
        identity_loaded = true;
        auto& native = cardeck_airplay_native();
        if (!native.loaded()) return false;

        std::string content;
        std::string stored_id, stored_priv_hex, stored_pub_hex;
        std::string stored_rid, stored_rpub_hex;
        if (read_small_file(identity_file_path(), content)) {
            size_t pos = 0;
            while (pos < content.size()) {
                size_t nl = content.find('\n', pos);
                std::string line = content.substr(
                    pos,
                    nl == std::string::npos ? std::string::npos : nl - pos);
                pos = nl == std::string::npos ? content.size() : nl + 1;
                while (!line.empty() &&
                       (line.back() == '\r' || line.back() == ' ' ||
                        line.back() == '\t')) {
                    line.pop_back();
                }
                size_t eq = line.find('=');
                if (eq == std::string::npos) continue;
                const std::string k = line.substr(0, eq);
                const std::string v = line.substr(eq + 1);
                if (k == "pairing_id") stored_id = v;
                else if (k == "private_key") stored_priv_hex = v;
                else if (k == "public_key") stored_pub_hex = v;
                else if (k == "receiver_id") stored_rid = v;
                else if (k == "receiver_pub") stored_rpub_hex = v;
            }
        }

        std::vector<uint8_t> seed;
        const bool has_stored =
            !stored_id.empty() && hex_str_to_bytes(stored_priv_hex, seed) &&
            seed.size() == 32;
        std::vector<uint8_t> kp;
        if (has_stored &&
            native.native_pairing_identity_key_pair(seed, kp) &&
            kp.size() == 64) {
            pairing_id = stored_id;
            controller_private_key.assign(kp.begin(), kp.begin() + 32);
            controller_public_key.assign(kp.begin() + 32, kp.begin() + 64);
            logf("pairing identity: loaded controller id=%s", pairing_id.c_str());
        } else {
            kp.clear();
            // Empty seed => native side generates a random 64B [seed][pub].
            if (!native.native_pairing_identity_key_pair(
                    std::vector<uint8_t>(), kp) ||
                kp.size() != 64) {
                logf("pairing identity: nativePairingIdentityKeyPair failed (%s)",
                     native.last_error().c_str());
                return false;
            }
            pairing_id = make_uuid_v4();
            controller_private_key.assign(kp.begin(), kp.begin() + 32);
            controller_public_key.assign(kp.begin() + 32, kp.begin() + 64);
            logf("pairing identity: generated controller id=%s pub=%s",
                 pairing_id.c_str(),
                 bytes_to_hex_str(controller_public_key).c_str());
            save_identity();
        }
        if (!stored_pub_hex.empty()) {
            std::vector<uint8_t> pub;
            if (hex_str_to_bytes(stored_pub_hex, pub) &&
                pub != controller_public_key) {
                logf("pairing identity: stored public key differs from derived "
                     "key; using derived key");
            }
        }

        std::vector<uint8_t> rpub;
        if (!stored_rid.empty() && hex_str_to_bytes(stored_rpub_hex, rpub) &&
            rpub.size() == 32) {
            receiver_id = stored_rid;
            receiver_public_key = rpub;
            logf("pairing identity: receiver already paired id=%s",
                 receiver_id.c_str());
        }
        return true;
    }

    // ANNOUNCE / 'annc' platform parameters (host data only; protocol
    // constants are filled in by the Rust session engine).
    std::string build_announce_json(int fd) {
        std::string local_ip = "0.0.0.0";
        bool ip6 = false;
        struct sockaddr_storage ss;
        socklen_t sl = sizeof(ss);
        if (getsockname(fd, reinterpret_cast<struct sockaddr*>(&ss), &sl) == 0) {
            char ip[INET6_ADDRSTRLEN] = {0};
            if (ss.ss_family == AF_INET6) {
                auto* s6 = reinterpret_cast<struct sockaddr_in6*>(&ss);
                if (inet_ntop(AF_INET6, &s6->sin6_addr, ip, sizeof(ip))) {
                    local_ip = ip;
                    ip6 = true;
                }
            } else if (ss.ss_family == AF_INET) {
                auto* s4 = reinterpret_cast<struct sockaddr_in*>(&ss);
                if (inet_ntop(AF_INET, &s4->sin_addr, ip, sizeof(ip))) {
                    local_ip = ip;
                }
            }
        }
        uint8_t rnd[48];
        if (!random_bytes_fill(rnd, sizeof(rnd))) {
            for (size_t i = 0; i < sizeof(rnd); ++i) {
                rnd[i] = static_cast<uint8_t>(0x5A ^ (i * 13));
            }
        }
        uint64_t uuid = 0;
        for (int i = 0; i < 8; ++i) uuid = (uuid << 8) | rnd[i];
        uuid &= 0x7FFFFFFFFFFFFFFFULL;
        if (uuid == 0) uuid = 1;
        const std::string key_b64 = base64_encode_std(rnd + 8, 16);
        const std::string iv_b64 = base64_encode_std(rnd + 24, 16);
        char out[640];
        std::snprintf(out, sizeof(out),
                      "{\"uuidU64\":%llu,\"localIp\":\"%s\",\"ip6\":%s,"
                      "\"deviceName\":\"iPhone\",\"authType\":8,"
                      "\"aesKeyB64\":\"%s\",\"aesIvB64\":\"%s\"}",
                      static_cast<unsigned long long>(uuid),
                      local_ip.c_str(), ip6 ? "true" : "false",
                      key_b64.c_str(), iv_b64.c_str());
        return std::string(out);
    }

    void close_control_streams() {
        rtsp_ready.store(false);
        screen_connected.store(false);
        std::lock_guard<std::mutex> lk(data_mu);
        if (data_fd >= 0) {
            close(data_fd);
            data_fd = -1;
        }
        if (rtsp_fd >= 0) {
            close(rtsp_fd);
            rtsp_fd = -1;
        }
    }

    // Controller-side AirPlay session driven by the Rust session pump:
    //   identity (Ed25519) -> GET /info -> pair-setup (SRP PIN 3939) or
    //   pair-verify (stored receiver LTPK) -> encrypted control channel ->
    //   'stup' / ANNOUNCE / screen stream SETUP (streamType 110) / RECORD.
    // The 128-byte screen frames are sealed by nativeAirplayScreenSealFrame
    // on the same session handle (ChaCha20-Poly1305 once paired).
    bool run_native_rtsp_session(const std::string& host, uint16_t port) {
        auto& native = cardeck_airplay_native();
        if (!native.loaded()) return run_rtsp_session(host, port);
        if (!load_or_create_identity()) return false;
        // Session-fixed NTP anchor for video PTS (see ntp_epoch_anchor_now).
        ntp_epoch_anchor.store(ntp_epoch_anchor_now());
        hw_config_sent.store(false);
        hw_failed.store(false);
        fallback_config_sent.store(false);
        logf("airplay: ntp epoch anchor=%d", (int)ntp_epoch_anchor.load());
        {
            static bool rust_log_configured = false;
            if (!rust_log_configured) {
                rust_log_configured = true;
                if (native.native_set_log_file(cfg.state_dir +
                                               "/rust_native.log")) {
                    logf("airplay: rust native log file=%s/rust_native.log",
                         cfg.state_dir.c_str());
                }
            }
        }

        std::string pin = "3939";
        {
            std::string t;
            if (read_small_file(cfg.state_dir + "/pair_pin.txt", t)) {
                while (!t.empty() &&
                       (t.back() == '\n' || t.back() == '\r' ||
                        t.back() == ' ' || t.back() == '\t')) {
                    t.pop_back();
                }
                if (!t.empty()) pin = t;
            }
        }
        bool peer_known =
            !receiver_id.empty() && receiver_public_key.size() == 32;
        if (pairing_forbidden) peer_known = true;

        int fd = connect_tcp_timeout(host, port, 1500);
        if (fd < 0) {
            int e = errno;
            logf("airplay: connect %s:%u failed (errno=%d %s)", host.c_str(),
                 static_cast<unsigned>(port), e, strerror(e));
            return false;
        }
        set_tcp_nodelay(fd);
        {
            std::lock_guard<std::mutex> lk(data_mu);
            rtsp_fd = fd;
            rtsp_session = "1";
            rtsp_cseq = 0;
        }
        logf("airplay: connected %s:%u (controller session, peerKnown=%d, pin=%s)",
             host.c_str(), static_cast<unsigned>(port), peer_known ? 1 : 0,
             pin.c_str());

        std::vector<uint8_t> pid(pairing_id.begin(), pairing_id.end());
        std::vector<uint8_t> client_name = {'i', 'P', 'h', 'o', 'n', 'e'};
        std::vector<uint8_t> pin_bytes(pin.begin(), pin.end());
        int64_t h = 0;
        if (!native.native_airplay_create(0xC, pid, controller_private_key,
                                          client_name, peer_known ? 1 : 0,
                                          pin_bytes, h) ||
            h == 0) {
            logf("airplay: nativeAirplayCreate failed (%s)",
                 native.last_error().c_str());
            close_control_streams();
            return false;
        }
        logf("airplay: native session handle=%lld pairingId=%s",
             static_cast<long long>(h), pairing_id.c_str());

        auto bytes = [](const std::string& s) {
            return std::vector<uint8_t>(s.begin(), s.end());
        };
        const std::string mac =
            cfg.bluetooth_mac.empty() ? "02:00:00:00:00:01" : cfg.bluetooth_mac;
        std::vector<uint8_t> v_mac = bytes(mac);
        std::vector<uint8_t> v_model = bytes("iPhone");
        std::vector<uint8_t> v_name = bytes("iPhone");
        std::vector<uint8_t> v_os_build = bytes("23A000");
        std::vector<uint8_t> v_corr = bytes(make_uuid_v4());
        std::vector<uint8_t> v_os_name = bytes("iOS");
        std::vector<uint8_t> v_os_ver = bytes("17.0");
        native.native_airplay_set_identity_ex(h, v_mac, v_mac, v_model, v_name,
                                              v_os_build, v_corr, v_os_name,
                                              v_os_ver);
        native.native_airplay_set_stream_url_base(
            h, "rtsp://" + host + ":" +
                   std::to_string(static_cast<unsigned>(port)));
        // NOTE: do not force authType=MFiSAP (8) here.  MFiSAP makes the Rust
        // session send /auth-setup and validate an attached accessory MFi
        // certificate proof, which this stack cannot produce (no Apple MFi
        // chip); receivers that do not demand MFiSAP proceed without it.
        native.native_airplay_set_timing_port(h, local_timing_port.load());
        if (receiver_public_key.size() == 32) {
            native.native_airplay_set_peer_public_key(h, receiver_public_key);
        }
        native_handle.store(h);

        bool pairing_started = false;
        bool setup_sent = false;
        bool screen_requested = false;
        bool recorded = false;
        bool restart_requested = false;
        uint16_t data_port = 0;
        int dfd = -1;

        // Second iAP2 endpoint for the AirPlay event channel.  The BT link
        // remains owned by the APK process; this endpoint only consumes the
        // iAPSendMessage frames the receiver sends on the event channel
        // (HID descriptor 0x6800 + HID reports 0x6802) and answers them.
        int64_t iap2_event_link = 0;
        std::mutex iap2_hid_mu;
        std::vector<uint8_t> iap2_hid_descriptor;
        std::atomic<bool> iap2_pacer_stop{false};
        std::thread iap2_pacer_thread;
        auto parse_iap2_params = [](const std::vector<uint8_t>& frame) {
            std::vector<std::vector<uint8_t>> out;
            size_t off = 6;  // 40 40 + total + msg id
            while (off + 4 <= frame.size()) {
                uint16_t len = static_cast<uint16_t>(
                    (static_cast<uint16_t>(frame[off]) << 8) | frame[off + 1]);
                if (len < 4 || off + len > frame.size()) break;
                out.emplace_back(frame.begin() + off + 4,
                                 frame.begin() + off + len);
                off += len;
            }
            return out;
        };
        auto start_iap2_event_link = [&]() -> bool {
            if (iap2_event_link != 0) return true;
            iap2_event_link = native.native_session_create(0x2000L);
            if (iap2_event_link == 0) {
                logf("iap2-event: nativeSessionCreate failed");
                return false;
            }
            native.native_session_set_transport(
                iap2_event_link,
                [&native, h](const std::vector<uint8_t>& b) {
                    native.native_airplay_send_iap_control(h, b);
                });
            native.native_session_set_event_sink(
                iap2_event_link,
                [&, this](int msg_id, const std::vector<uint8_t>& frame) {
                    auto params = parse_iap2_params(frame);
                    if (msg_id == 0x6800) {
                        for (const auto& p : params) {
                            if (p.size() > 8) {
                                std::lock_guard<std::mutex> lk(iap2_hid_mu);
                                iap2_hid_descriptor = p;
                                logf("iap2-event: HID descriptor %zuB",
                                     p.size());
                                break;
                            }
                        }
                    } else if (msg_id == 0x6802) {
                        if (params.size() < 2 || params[1].empty()) return;
                        std::vector<uint8_t> desc;
                        {
                            std::lock_guard<std::mutex> lk(iap2_hid_mu);
                            desc = iap2_hid_descriptor;
                        }
                        if (desc.empty()) return;
                        handle_hid(desc, params[1], nullptr);
                        logf("iap2-event: HID report %zuB dispatched",
                             params[1].size());
                    }
                });
            native.native_airplay_event_iap_bind(h, iap2_event_link);
            native.native_session_flow_start(
                iap2_event_link, "iPhone",
                cfg.bluetooth_mac.empty() ? "02:00:00:00:00:01"
                                          : cfg.bluetooth_mac,
                "zh-CN", 480, 0, 1, 1);
            iap2_pacer_thread = std::thread([&, this]() {
                while (!iap2_pacer_stop.load() && running.load()) {
                    native.native_session_tick(iap2_event_link);
                    usleep(200000);
                }
            });
            logf("iap2-event: second endpoint %lld bound to event channel",
                 static_cast<long long>(iap2_event_link));
            return true;
        };

        // Event channel (SETUP controlSetup eventPort) + modesChanged state.
        uint16_t event_port = 0;
        int event_fd = -1;
        std::atomic<bool> event_stop{false};
        std::thread event_thread;
        std::mutex event_tx_mu;
        std::vector<uint8_t> events_write_key;
        std::vector<uint8_t> events_read_key;
        bool event_channel_connected = false;
        bool control_setup_received = false;
        int64_t control_setup_at_ms = 0;
        bool stream_modes_asserted = false;
        bool carplay_ui_started = false;

        auto drain = [&]() -> bool {
            for (;;) {
                std::vector<uint8_t> out;
                if (!native.native_airplay_take_outbound(h, out)) break;
                if (!send_all_timeout(fd, out.data(), out.size(), 2000)) {
                    logf("airplay: control write failed: %s", strerror(errno));
                    return false;
                }
                logf("airplay: tx %zu bytes", out.size());
            }
            return true;
        };

        auto open_screen_stream = [&](int dport) -> bool {
            int d = connect_tcp_timeout(host, static_cast<uint16_t>(dport), 1500);
            if (d < 0) {
                logf("airplay: screen dataPort %d connect failed", dport);
                return false;
            }
            set_tcp_nodelay(d);
            tune_video_data_socket(d);
            data_stream_lost.store(false);
            clear_video_queue();
            {
                std::lock_guard<std::mutex> lk(data_mu);
                if (data_fd >= 0) close(data_fd);
                data_fd = d;
            }
            dfd = d;
            screen_connected.store(true);
            logf("airplay: screen data stream connected %s:%d", host.c_str(),
                 dport);
            if (!cfg.enable_screenrecord) {
                auto sps_pps = airplay_fallback_sps_pps_annexb();
                auto config = build_config_packet(sps_pps);
                bool sent_cfg = false;
                if (d >= 0) {
                    std::lock_guard<std::mutex> tx_lk(data_tx_mu);
                    sent_cfg = send_all_timeout(d, config.data(), config.size(),
                                                2000);
                }
                if (!sent_cfg) {
                    logf("airplay: VideoConfig frame send failed");
                    return false;
                }
                logf("airplay: VideoConfig frame sent (%zu bytes)",
                     config.size());
                auto idr = airplay_fallback_idr_annexb();
                send_video_annexb(idr, now_mono_ns());
            } else {
                logf("airplay: data stream ready, waiting for screenrecord "
                     "SPS/PPS before sending VideoConfig (real H.264 stream)");
            }
            return true;
        };

        auto start_setup_auto = [&]() {
            if (setup_sent) return;
            setup_sent = true;
            const std::string announce = build_announce_json(fd);
            std::string sev;
            native.native_airplay_setup_auto(h, bytes(announce), sev);
            drain();
            logf("airplay: setupAuto sent (announce=%s)", announce.c_str());
        };

        auto request_screen_stream = [&]() {
            if (screen_requested) return;
            screen_requested = true;
            std::string pev;
            native.native_airplay_setup_plan(
                h, bytes("[{\"streamType\":110}]"), 1, pev);
            std::string mev;
            native.native_airplay_mark_plan_modes(h, mev);
            drain();
            logf("airplay: SetupPlan streamType=110 sent");
        };

        auto pump_event_outbound = [&]() {
            if (event_fd < 0) return;
            std::lock_guard<std::mutex> lk(event_tx_mu);
            for (;;) {
                std::vector<uint8_t> out;
                if (!native.native_airplay_event_take_outbound(h, out)) break;
                if (!send_all_timeout(event_fd, out.data(), out.size(), 1500)) {
                    logf("airplay: event channel write failed (%s)",
                         strerror(errno));
                    break;
                }
                logf("airplay: event channel tx %zu bytes", out.size());
            }
        };

        auto connect_event_channel = [&]() -> bool {
            if (event_channel_connected) return true;
            if (event_port == 0) {
                logf("airplay: controlSetup has no eventPort; skip event "
                     "channel");
                return false;
            }
            int efd = connect_tcp_timeout(host, event_port, 1500);
            if (efd < 0) {
                logf("airplay: event channel connect %s:%u failed (errno=%d %s)",
                     host.c_str(), static_cast<unsigned>(event_port), errno,
                     strerror(errno));
                return false;
            }
            set_tcp_nodelay(efd);
            bool created = native.native_airplay_event_create(
                h, events_write_key, events_read_key);
            logf("airplay: event channel connected %s:%u (created=%d "
                 "eventsWrite=%zu eventsRead=%zu)",
                 host.c_str(), static_cast<unsigned>(event_port),
                 created ? 1 : 0, events_write_key.size(),
                 events_read_key.size());
            if (!created) {
                close(efd);
                return false;
            }
            if (cfg.enable_iap2_event_link) start_iap2_event_link();
            event_fd = efd;
            event_channel_connected = true;
            event_thread = std::thread([&, efd]() {
                uint8_t ebuf[8192];
                while (!event_stop.load() && running.load()) {
                    struct pollfd epfd;
                    epfd.fd = efd;
                    epfd.events = POLLIN;
                    epfd.revents = 0;
                    int epr = poll(&epfd, 1, 200);
                    if (epr <= 0) {
                        pump_event_outbound();
                        continue;
                    }
                    ssize_t en = recv(efd, ebuf, sizeof(ebuf), 0);
                    if (en <= 0) {
                        if (en == 0)
                            logf("airplay: event channel closed by peer");
                        else
                            logf("airplay: event channel recv error (%s)",
                                 strerror(errno));
                        break;
                    }
                    std::string ej;
                    if (native.native_airplay_event_on_bytes(
                            h, ebuf, static_cast<size_t>(en), ej)) {
                        if (!ej.empty()) {
                            logf("airplay: event-channel %zu bytes: %.420s",
                                 ej.size(), ej.c_str());
                            process_event_channel_json(ej);
                        }
                        pump_event_outbound();
                    } else {
                        logf("airplay: event onBytes failed (%s)",
                             native.last_error().c_str());
                    }
                }
            });
            return true;
        };

        // Post-/setup sequence: the Rust pump auto-sends GET /info after the
        // SETUP /setup response.  Wait for that info event, then open the
        // event channel, assert modesChanged (screen ownership), and finally
        // run SetupPlan so the wire order is GET /info 200 -> SETUP stream
        // 200 -> RECORD 200.
        auto begin_post_info_setup = [&]() {
            if (screen_requested) return;
            connect_event_channel();
            if (event_channel_connected) {
                native.native_airplay_assert_modes_control(h);
                pump_event_outbound();
                logf("airplay: modesChanged sent (control channel, screen "
                     "ownership declared)");
            }
            // Car+ is rendered on its own virtual cast display by
            // OcarCastHost (started from hardware_loop): same resolution as
            // the car's /info display, same OCar density fallback, and a real
            // nonzero displayId so CarCastAppStarterImpl can launch apps.
            // The phone's main display is never resized or re-densified.
            {
                carplay_ui_started = true;
                logf("airplay: OCar Car+ virtual cast display %dx%d dpi=%d "
                     "(car metrics from /info)", cfg.screen_width,
                     cfg.screen_height,
                     car_ui_dpi_for(cfg.screen_width, cfg.screen_height));
            }
            request_screen_stream();
        };

        // Handles one event JSON from the session pump.  Returns true when the
        // current connection must be closed (403 retry or session error).
        auto handle_event = [&](const std::string& ev) -> bool {
            const std::string type = json_opt_string(ev, "type");
            logf("airplay: event type=%s (%zu bytes)", type.c_str(), ev.size());
            {
                std::string short_ev = ev.substr(0, 480);
                for (char& ch : short_ev) {
                    if (ch == '\n' || ch == '\r') ch = ' ';
                }
                logf("airplay: event json: %s", short_ev.c_str());
            }
            if (type == "info") {
                // Store every hidDevices[].{uuid,descriptorHex} from /info so
                // event-channel hidSendReport frames (WinPlay/CarPlay receivers
                // that use a 12-byte multi-touch report) can be dispatched by
                // nativeAirplayHidDispatch instead of the old Toyota-only 5B
                // hardcoded parser.
                size_t hd = ev.find("\"hidDevices\"");
                if (hd != std::string::npos) {
                    size_t end = ev.find(']', hd);
                    if (end == std::string::npos) end = ev.size();
                    size_t p = hd;
                    while (p < end) {
                        size_t up = ev.find("\"uuid\"", p);
                        if (up == std::string::npos || up >= end) break;
                        size_t uq1 = ev.find('"', ev.find(':', up) + 1);
                        size_t uq2 = uq1 == std::string::npos
                                         ? std::string::npos
                                         : ev.find('"', uq1 + 1);
                        if (uq1 == std::string::npos || uq2 == std::string::npos) break;
                        std::string uuid = ev.substr(uq1 + 1, uq2 - uq1 - 1);
                        size_t dp = ev.find("\"descriptorHex\"", uq2);
                        if (dp == std::string::npos || dp >= end) break;
                        size_t dq1 = ev.find('"', ev.find(':', dp) + 1);
                        size_t dq2 = dq1 == std::string::npos
                                         ? std::string::npos
                                         : ev.find('"', dq1 + 1);
                        if (dq1 == std::string::npos || dq2 == std::string::npos) break;
                        std::string hex = ev.substr(dq1 + 1, dq2 - dq1 - 1);
                        std::vector<uint8_t> desc;
                        if (hex_str_to_bytes(hex, desc) && !desc.empty()) {
                            std::lock_guard<std::mutex> lk(hid_desc_mu);
                            hid_descriptors[uuid] = desc;
                            logf("airplay: stored HID descriptor uuid=%s %zuB",
                                 uuid.c_str(), desc.size());
                        }
                        p = dq2 + 1;
                    }
                }
                int dw = 0;
                int dh = 0;
                if (parse_info_display_size(ev, dw, dh)) {
                    if (cfg.screen_width != static_cast<uint16_t>(dw) ||
                        cfg.screen_height != static_cast<uint16_t>(dh)) {
                        cfg.screen_width = static_cast<uint16_t>(dw);
                        cfg.screen_height = static_cast<uint16_t>(dh);
                        cfg.canvas_width = static_cast<float>(dw);
                        cfg.canvas_height = static_cast<float>(dh);
                        cfg.phone_width = dw;
                        cfg.phone_height = dh;
                        logf("airplay: car display from /info = %dx%d", dw, dh);
                    }
                    AirPlayLayout nl = parse_info_layout(ev, dw, dh);
                    const bool changed =
                        nl.view_x != layout.view_x ||
                        nl.view_y != layout.view_y ||
                        nl.view_w != layout.view_w ||
                        nl.view_h != layout.view_h ||
                        nl.safe_x != layout.safe_x ||
                        nl.safe_y != layout.safe_y ||
                        nl.safe_w != layout.safe_w ||
                        nl.safe_h != layout.safe_h ||
                        nl.zoom_factor != layout.zoom_factor ||
                        nl.right_hand_flip != layout.right_hand_flip ||
                        nl.rounded_corners != layout.rounded_corners ||
                        nl.display_w != layout.display_w ||
                        nl.display_h != layout.display_h;
                    layout = nl;
                    if (changed) {
                        logf("airplay: layout hot-update display=%dx%d "
                             "viewArea=%d,%d %dx%d safe=%d,%d %dx%d "
                             "zoom=%.3f flip=%d rounded=%d "
                             "(no session restart)",
                             layout.display_w, layout.display_h,
                             layout.view_x, layout.view_y,
                             layout.view_w, layout.view_h,
                             layout.safe_x, layout.safe_y,
                             layout.safe_w, layout.safe_h,
                             layout.zoom_factor,
                             layout.right_hand_flip ? 1 : 0,
                             layout.rounded_corners ? 1 : 0);
                    }
                }
                save_vehicle_profile(ev, dw, dh);
                if (!pairing_started) {
                    pairing_started = true;
                    std::string sev;
                    const bool ok = native.native_airplay_start_pairing(h, sev);
                    if (!ok) {
                        logf("airplay: startPairing failed (%s)",
                             native.last_error().c_str());
                        return true;
                    }
                    if (!sev.empty()) {
                        logf("airplay: startPairing -> %s", sev.c_str());
                    }
                    if (sev.find("pinRequired") != std::string::npos) {
                        std::string pev;
                        native.native_airplay_provide_pin(h, pin_bytes, pev);
                        logf("airplay: providePin(%s) -> %s", pin.c_str(),
                             pev.c_str());
                    }
                    drain();
                } else if (setup_sent && control_setup_received &&
                           !screen_requested) {
                    // Post-/setup GET /info 200 event: now safe to open the
                    // event channel, assert modes and send SetupPlan.
                    logf("airplay: post-setup info event received -> event "
                         "channel + modesChanged + SetupPlan");
                    begin_post_info_setup();
                }
            } else if (type == "done") {
                const std::string rid = json_opt_string(ev, "identifier");
                const std::string rpub_hex = json_opt_string(ev, "pubkey");
                std::vector<uint8_t> rpub;
                if (!rid.empty() && hex_str_to_bytes(rpub_hex, rpub) &&
                    rpub.size() == 32) {
                    receiver_id = rid;
                    receiver_public_key = rpub;
                    save_identity();
                    logf("airplay: pair done, stored receiver id=%s pub=%s...",
                         rid.c_str(), rpub_hex.substr(0, 16).c_str());
                } else {
                    logf("airplay: pair done (no receiver identity in event)");
                }
                logf("airplay: pair done keys writeKey=%s eventsWrite=%s",
                     json_opt_string(ev, "writeKey").substr(0, 16).c_str(),
                     json_opt_string(ev, "eventsWriteKey").substr(0, 16).c_str());
                {
                    const std::string ew =
                        json_opt_string(ev, "eventsWriteKey");
                    const std::string er =
                        json_opt_string(ev, "eventsReadKey");
                    if (!ew.empty() && !er.empty() &&
                        hex_str_to_bytes(ew, events_write_key) &&
                        hex_str_to_bytes(er, events_read_key)) {
                        logf("airplay: events keys parsed write=%zu read=%zu",
                             events_write_key.size(),
                             events_read_key.size());
                    } else {
                        logf("airplay: events keys absent/empty (plaintext "
                             "event channel)");
                    }
                }
                start_setup_auto();
            } else if (type == "reconnectRequired") {
                logf("airplay: pair-setup 403 -> car already trusts iAP2; "
                     "reconnect with pair-verify");
                pairing_forbidden = true;
                restart_requested = true;
                return true;
            } else if (type == "controlSetup") {
                const int ep = json_opt_int(ev, "eventPort", 0);
                if (ep > 0 && ep <= 65535)
                    event_port = static_cast<uint16_t>(ep);
                control_setup_received = true;
                control_setup_at_ms = now_mono_ms();
                logf("airplay: controlSetup event; eventPort=%u timingPort=%d "
                     "keepAlivePort=%d -> waiting for post-setup /info event",
                     static_cast<unsigned>(event_port),
                     json_opt_int(ev, "timingPort", 0),
                     json_opt_int(ev, "keepAlivePort", 0));
            } else if (type == "streamSetup") {
                const int st = json_opt_int(ev, "streamType", 0);
                const int dp = json_opt_int(ev, "dataPort", 0);
                logf("airplay: streamSetup streamType=%d dataPort=%d", st, dp);
                if (st == 110 && dp > 0) {
                    data_port = static_cast<uint16_t>(dp);
                    if (!open_screen_stream(dp)) {
                        logf("airplay: screen stream setup failed");
                        return true;
                    }
                } else if (st != 110 && dp > 0) {
                    const std::string keyhex =
                        json_opt_string(ev, "streamKey");
                    std::vector<uint8_t> akey;
                    if (!hex_str_to_bytes(keyhex, akey) ||
                        akey.size() < 16) {
                        logf("airplay: audio streamSetup missing/invalid "
                             "streamKey (%s)",
                             keyhex.substr(0, 32).c_str());
                    } else {
                        const int cp = json_opt_int(ev, "controlPort", 0);
                        logf("airplay: audio streamSetup type=%d dataPort=%d "
                             "controlPort=%d codec=%s rate=%d key=%zuB",
                             st, dp, cp,
                             audio_candidate_aac ? "AAC-LC" : "PCM",
                             audio_sample_rate, akey.size());
                        start_audio_sender(host, dp, cp, akey, st,
                                           audio_sample_rate,
                                           audio_candidate_aac);
                    }
                }
            } else if (type == "recorded") {
                recorded = true;
                rtsp_ready.store(true);
                logf("airplay: RECORD complete (control channel ready)");
                if (setup_sent && !screen_requested) {
                    request_screen_stream();
                }
            } else if (type == "error") {
                logf("airplay: session error: %s", ev.c_str());
                if (peer_known && !receiver_id.empty()) {
                    logf("airplay: stored receiver identity rejected during "
                         "pair-verify; clearing it and retrying pair-setup");
                    receiver_id.clear();
                    receiver_public_key.clear();
                    save_identity();
                }
                return true;
            }
            return false;
        };

        bool alive = drain();
        if (alive) {
            std::string iev;
            if (native.native_airplay_info(h, iev) && !iev.empty()) {
                if (handle_event(iev)) alive = false;
            }
            if (alive) alive = drain();
        }
        if (alive) {
            logf("airplay: info requested; waiting for controller pairing flow");
        }

        uint8_t buf[8192];
        int64_t last_keepalive = now_mono_ms();
        int64_t last_data_keepalive = 0;
        int data_keepalive_logged = 0;
        int64_t last_frame = now_mono_ms();
        int64_t last_log_drain = 0;
        bool audio_plan_ready = false;
        bool audio_plan_sent = false;
        int64_t audio_trigger_ms = 0;
        std::string audio_plan_json;
        const int keep_ms =
            cfg.keepalive_interval_ms > 0 ? cfg.keepalive_interval_ms : 1000;

        while (alive && running.load()) {
            struct pollfd pfd;
            pfd.fd = fd;
            pfd.events = POLLIN;
            pfd.revents = 0;
            const int pr = poll(&pfd, 1, 20);
            if (pr > 0 && (pfd.revents & (POLLIN | POLLHUP | POLLERR))) {
                const ssize_t n = recv(fd, buf, sizeof(buf), 0);
                if (n == 0) {
                    logf("airplay: control connection closed by peer");
                    break;
                }
                if (n > 0) {
                    std::string ev;
                    if (!native.native_airplay_on_bytes(
                            h, buf, static_cast<size_t>(n), ev)) {
                        logf("airplay: onBytes failed (%s)",
                             native.last_error().c_str());
                        alive = false;
                        break;
                    }
                    if (!ev.empty() && handle_event(ev)) alive = false;
                    if (alive && !drain()) alive = false;
                }
            } else if (pr == 0) {
                std::string ev;
                if (native.native_airplay_on_bytes(h, nullptr, 0, ev) &&
                    !ev.empty()) {
                    if (handle_event(ev)) alive = false;
                    if (alive && !drain()) alive = false;
                }
            }
            if (!alive) break;
            const int64_t now = now_mono_ms();
            // Watchdog: if the Rust post-/setup GET /info response produced
            // no info event within 2.5 s, proceed anyway (SetupPlan is after
            // /setup + pairing; waiting forever would stall the session).
            if (setup_sent && control_setup_received && !screen_requested &&
                now - control_setup_at_ms > 2500) {
                logf("airplay: post-setup /info event missing after 2.5s -> "
                     "proceeding with event channel + SetupPlan");
                begin_post_info_setup();
            }
            // Reference flow re-asserts modesChanged when the first video
            // frame is sent (CarPlay start x2), after the initial declaration.
            if (event_channel_connected && !stream_modes_asserted &&
                frames_sent.load() > 0) {
                stream_modes_asserted = true;
                native.native_airplay_assert_modes_control(h);
                pump_event_outbound();
                logf("airplay: modesChanged re-asserted on first video frame");
            }
            // Dynamic audio channel: after video is actually flowing, negotiate
            // the receiver's best audio profile from /info, send an audio-only
            // SetupPlan, then start PCM capture + RTP on its streamSetup event.
            if (frames_sent.load() > 0) {
                if (audio_trigger_ms == 0) audio_trigger_ms = now;
                if (!audio_plan_ready && now - audio_trigger_ms >= 350) {
                    if (audio_local_ctrl_fd < 0) {
                        audio_local_ctrl_fd =
                            bind_udp_ephemeral(audio_local_ctrl_port);
                        logf("audio: local RTCP port=%u fd=%d",
                             static_cast<unsigned>(audio_local_ctrl_port),
                             audio_local_ctrl_fd);
                    }
                    std::string cand =
                        native.native_airplay_audio_candidates(h, 0);
                    logf("audio: candidates=%.360s", cand.c_str());
                    if (!cand.empty() && cand != "[]") {
                        const int sr =
                            json_opt_int(cand, "sampleRate", 48000);
                        if (sr >= 8000 && sr <= 192000) {
                            audio_sample_rate = sr;
                        }
                        const int st =
                            json_opt_int(cand, "streamType", 100);
                        if (st > 0) audio_candidate_stream_type = st;
                        const std::string codec =
                            json_opt_string(cand, "codec");
                        audio_candidate_aac =
                            (codec.find("AAC") != std::string::npos);
                    }
                    std::string plan =
                        native.native_airplay_audio_plan_from_info(
                            h, 0, static_cast<int>(audio_local_ctrl_port));
                    logf("audio: planFromInfo=%.400s", plan.c_str());
                    if (plan.empty() || plan == "[]") {
                        char fallback[256];
                        std::snprintf(
                            fallback, sizeof(fallback),
                            "[{\"streamType\":%d,\"audioType\":\"media\","
                            "\"audioFormat\":%lld,\"audioLatencyMs\":250}]",
                            audio_candidate_stream_type, 1LL << 15);
                        plan = fallback;
                    }
                    audio_plan_json = plan;
                    const int lat = json_opt_int(plan, "audioLatencyMs", 250);
                    audio_latency_ms = (lat >= 0 && lat <= 2000) ? lat : 250;
                    logf("audio: latency report audioLatencyMs=%d "
                         "(same NTP anchor as video)",
                         audio_latency_ms);
                    audio_plan_ready = true;
                }
                if (audio_plan_ready && !audio_plan_sent &&
                    now - audio_trigger_ms >= 1000) {
                    audio_plan_sent = true;
                    std::vector<uint8_t> plan_bytes(
                        audio_plan_json.begin(), audio_plan_json.end());
                    std::string pev;
                    std::string mev;
                    const bool ok = native.native_airplay_setup_plan(
                        h, plan_bytes, 1, pev);
                    native.native_airplay_mark_plan_modes(h, mev);
                    drain();
                    logf("audio: dynamic audio SetupPlan sent ok=%d plan=%.300s",
                         ok ? 1 : 0, audio_plan_json.c_str());
                }
            }
            if ((!cfg.enable_screenrecord ||
                 (hw_failed.load() && !hw_config_sent.load())) &&
                !data_stream_lost.load() && dfd >= 0) {
                // Hardware screenrecord failed before sending any config:
                // switch to the fallback stream once, with its own VideoConfig.
                if (cfg.enable_screenrecord && hw_failed.load() &&
                    !hw_config_sent.load() &&
                    !fallback_config_sent.exchange(true)) {
                    auto sps_pps = airplay_fallback_sps_pps_annexb();
                    auto config = build_config_packet(sps_pps);
                    bool cfgsent = false;
                    {
                        std::lock_guard<std::mutex> tx_lk(data_tx_mu);
                        cfgsent = send_all_timeout(dfd, config.data(),
                                                   config.size(), 2000);
                    }
                    if (cfgsent) {
                        logf("airplay: fallback VideoConfig frame sent "
                             "(%zu bytes)", config.size());
                    } else {
                        logf("airplay: fallback VideoConfig send failed "
                             "(errno=%d %s)", errno, strerror(errno));
                    }
                }
                if (now - last_frame >= 33) {
                    last_frame = now;
                    auto idr = airplay_fallback_idr_annexb();
                    if (!send_video_annexb(idr, now_mono_ns())) {
                        logf("airplay: screen frame send failed");
                        break;
                    }
                }
            }
            if (now - last_keepalive >= keep_ms) {
                last_keepalive = now;
                std::string kev;
                native.native_airplay_keep_alive(h, kev);
                drain();
                keepalives_sent.fetch_add(1);
            }
            // Screen data-stream keepalive: 128B header opcode=2, once per
            // second while the data connection is open (independent of the
            // control-channel keep-alive above; receivers reset a session
            // that lacks it even when video/feedback flow).
            if (dfd >= 0 && now - last_data_keepalive >= 1000) {
                last_data_keepalive = now;
                const bool kok = send_keepalive();
                ++data_keepalive_logged;
                if (data_keepalive_logged <= 3 ||
                    data_keepalive_logged % 30 == 0) {
                    logf("airplay: screen data keepalive #%d %s (128B opcode=2)",
                         data_keepalive_logged, kok ? "sent" : "failed");
                }
            }
            if (now - last_log_drain >= 250) {
                last_log_drain = now;
                std::vector<uint8_t> lg;
                if (native.native_take_logs(lg) && !lg.empty()) {
                    std::string text(lg.begin(), lg.end());
                    size_t p = 0;
                    while (p < text.size()) {
                        size_t nl = text.find('\n', p);
                        std::string line = text.substr(
                            p, nl == std::string::npos ? std::string::npos
                                                       : nl - p);
                        p = nl == std::string::npos ? text.size() : nl + 1;
                        if (!line.empty()) {
                            logf("rust: %s",
                                 line.size() > 380 ? line.substr(0, 380).c_str()
                                                   : line.c_str());
                        }
                    }
                }
            }
        }

        event_stop.store(true);
        iap2_pacer_stop.store(true);
        if (iap2_pacer_thread.joinable()) iap2_pacer_thread.join();
        if (iap2_event_link != 0) {
            native.native_airplay_event_iap_bind(h, 0);
        }
        if (event_thread.joinable()) event_thread.join();
        if (event_fd >= 0) {
            close(event_fd);
            event_fd = -1;
        }
        stop_audio_sender();
        if (audio_local_ctrl_fd >= 0) {
            close(audio_local_ctrl_fd);
            audio_local_ctrl_fd = -1;
            audio_local_ctrl_port = 0;
        }
        if (carplay_ui_started) {
            (void)system(
                "am force-stop com.oplus.ocar >/dev/null 2>&1; "
                "am force-stop com.oplus.linker >/dev/null 2>&1; "
                "am force-stop com.n.carplayui >/dev/null 2>&1; "
                "pkill -f com.n.ocarhost.AudioCaptureHost >/dev/null 2>&1; "
                "sh /data/local/tmp/carplay/restore_phone_resolution.sh "
                ">/dev/null 2>&1; "
                "rm -f /data/local/tmp/carplay/ocar_cast_display_id "
                "/data/local/tmp/carplay/ocar_cast.pid "
                ">/dev/null 2>&1; "
                "input -d 0 keyevent KEYCODE_HOME >/dev/null 2>&1");
            inject_display_id = 0;
            logf("airplay: OCar Car+ cast display stopped (phone display "
                 "untouched, HOME)");
        }
        if (running.load()) {
            std::string tev;
            native.native_airplay_teardown(h, tev);
            drain();
        }
        logf("airplay: native session end (recorded=%d screen=%d "
             "dataPort=%u reconnect=%d)",
             recorded ? 1 : 0, screen_requested ? 1 : 0,
             static_cast<unsigned>(data_port), restart_requested ? 1 : 0);
        native_handle.store(0);
        native.native_airplay_destroy(h);
        close_control_streams();
        return true;
    }

    std::vector<uint8_t> build_config_packet(
        const std::vector<uint8_t>& annexb) {
        auto& native = cardeck_airplay_native();
        std::vector<uint8_t> avcc;
        if (!(native.loaded() && native.native_media_avcc(annexb, avcc))) {
            avcc = airplay_builtin_avcc(annexb);
        }
        std::vector<uint8_t> hdr;
        // Native header: nowNanos must be CLOCK_MONOTONIC ns and epochNtpSecs
        // the fixed session anchor (wall+NTP_OFFSET-mono).  The builtin
        // fallback header uses absolute NTP now.
        const int64_t mono_now_ns = now_mono_ns();
        const int32_t anchor = ntp_epoch_anchor.load();
        const uint64_t ntp_fallback = ntp_now_u64();
        bool native_hdr = false;
        const int64_t nh = native_handle.load();
        if (nh != 0 && native.loaded()) {
            native_hdr = native.native_screen_build_config_header(
                nh, cfg.screen_width, cfg.screen_height,
                static_cast<int>(avcc.size()), mono_now_ns, anchor, hdr);
        }
        if (!native_hdr || hdr.size() != 128) {
            hdr = airplay_build_screen_frame_header(
                1, static_cast<uint32_t>(avcc.size()), ntp_fallback,
                static_cast<float>(cfg.screen_width),
                static_cast<float>(cfg.screen_height), 0);
        }
        hdr.insert(hdr.end(), avcc.begin(), avcc.end());
        return hdr;
    }

    static bool annexb_has_keyframe(const std::vector<uint8_t>& a) {
        for (size_t i = 0; i + 3 < a.size(); ++i) {
            if (a[i] == 0 && a[i + 1] == 0 && a[i + 2] == 1) {
                size_t h = i + 3;
                if (h < a.size() && (a[h] & 0x1f) == 5) return true;
            } else if (i + 4 < a.size() && a[i] == 0 && a[i + 1] == 0 &&
                       a[i + 2] == 0 && a[i + 3] == 1) {
                size_t h = i + 4;
                if (h < a.size() && (a[h] & 0x1f) == 5) return true;
            }
        }
        return false;
    }

    void clear_video_queue(bool reset_skip = true) {
        std::lock_guard<std::mutex> lk(data_q_mu);
        data_queue.clear();
        video_queue_depth.store(0);
        video_skip_until_keyframe = !reset_skip;
        data_q_cv.notify_all();
    }

    void data_sender_loop() {
        tune_current_thread("video-send");
        int64_t last_sent_pts_ns = 0;
        while (!data_sender_stop.load()) {
            QueuedVideoFrame msg;
            {
                std::unique_lock<std::mutex> lk(data_q_mu);
                data_q_cv.wait_for(lk, std::chrono::milliseconds(200),
                                   [this] {
                                       return data_sender_stop.load() ||
                                              !data_queue.empty();
                                   });
                if (data_sender_stop.load() && data_queue.empty()) break;
                if (data_queue.empty()) continue;
                msg = std::move(data_queue.front());
                data_queue.pop_front();
                video_queue_depth.store(static_cast<int>(data_queue.size()));
            }
            int fd = -1;
            {
                std::lock_guard<std::mutex> lk(data_mu);
                fd = data_fd;
            }
            if (fd < 0) continue;
            // Live frames from OcarCastHost are already VSync-paced by
            // SurfaceFlinger/MediaCodec, so send each dequeued frame immediately to
            // keep queue=0 and avoid clock-mismatch lag or slow-motion tails.
            // Pack and seal only when this frame is actually about to be
            // written.  The native screen sealer advances the ChaCha nonce
            // stream for every call; sealing before queue drop would consume
            // nonces for frames the receiver never sees and desynchronise all
            // subsequent decryption (black screen).
            auto& native = cardeck_airplay_native();
            std::vector<uint8_t> packed;
            if (native.loaded()) {
                native.native_media_pack_nals(msg.annexb, packed);
            }
            if (packed.empty()) packed = airplay_builtin_pack_nals(msg.annexb);
            if (packed.empty()) {
                video_send_failures.fetch_add(1);
                continue;
            }
            std::vector<uint8_t> sealed;
            bool native_ok = false;
            const int64_t nh = native_handle.load();
            if (nh != 0 && native.loaded()) {
                native_ok = native.native_screen_seal_frame(
                    nh, packed, msg.pts_ns, ntp_epoch_anchor.load(), sealed);
            }
            if (!native_ok || sealed.size() < 128) {
                auto hdr = airplay_build_screen_frame_header(
                    0, static_cast<uint32_t>(packed.size()), ntp_now_u64(),
                    static_cast<float>(cfg.screen_width),
                    static_cast<float>(cfg.screen_height), 0);
                sealed = hdr;
                sealed.insert(sealed.end(), packed.begin(), packed.end());
            }
            bool sent = false;
            int send_errno = 0;
            {
                std::lock_guard<std::mutex> tx_lk(data_tx_mu);
                sent = send_all_progress(fd, sealed.data(), sealed.size(),
                                         2000, 8000);
                send_errno = sent ? 0 : errno;
            }
            if (sent) {
                const int64_t qms = now_mono_ms() - msg.enqueue_ms;
                frame_queue_ms.store(static_cast<int>(qms < 0 ? 0 : qms));
                last_sent_pts_ns = msg.pts_ns;
                video_bytes_sent.fetch_add(sealed.size());
                const int n = frames_sent.fetch_add(1) + 1;
                if (n <= 3) {
                    logf("airplay: video frame #%d sent (%zu bytes, opcode=%u, "
                         "native=%d, key=%d, queued=%d)",
                         n, sealed.size(),
                         sealed.size() > 4 ? sealed[4] : 0,
                         native_ok ? 1 : 0, msg.keyframe ? 1 : 0,
                         video_queue_depth.load());
                }
            } else {
                video_send_failures.fetch_add(1);
                static int fail_logged = 0;
                if (fail_logged < 8) {
                    ++fail_logged;
                    logf("airplay: video frame send timeout/failed "
                         "(errno=%d %s, size=%zu, queued=%d) -> stream lost",
                         send_errno, strerror(send_errno), sealed.size(),
                         video_queue_depth.load());
                }
                data_stream_lost.store(true);
                {
                    std::lock_guard<std::mutex> lk(data_mu);
                    if (data_fd == fd) {
                        close(data_fd);
                        data_fd = -1;
                    }
                }
                screen_connected.store(false);
                clear_video_queue();
            }
        }
    }

    // pts_ns is CLOCK_MONOTONIC nanoseconds (encoder presentation timestamp);
    // the Rust session adds the fixed NTP epoch anchor internally.
    bool send_video_annexb(const std::vector<uint8_t>& annexb, int64_t pts_ns) {
        {
            std::lock_guard<std::mutex> lk(data_mu);
            if (data_fd < 0) return false;
        }
        if (data_stream_lost.load()) return false;
        QueuedVideoFrame msg;
        msg.annexb = annexb;
        msg.pts_ns = pts_ns;
        msg.enqueue_ms = now_mono_ms();
        msg.keyframe = annexb_has_keyframe(annexb);
        bool dropped = false;
        size_t depth_after = 0;
        uint64_t dropped_count = 0;
        {
            std::unique_lock<std::mutex> lk(data_q_mu);
            if (msg.keyframe) {
                // Routine periodic IDRs stay ordered behind already queued
                // P-frames so UI animations do not jump.  Only flush the old
                // queue when backlogged or recovering from an error/config
                // reset whose reference chain is no longer valid.
                const bool flush_old =
                    data_queue.size() >= 6 ||
                    video_skip_until_keyframe;
                if (flush_old && !data_queue.empty()) {
                    dropped_count = data_queue.size();
                    video_dropped_oldest.fetch_add(dropped_count);
                    dropped = true;
                    data_queue.clear();
                }
                video_skip_until_keyframe = false;
                data_queue.push_back(std::move(msg));
                depth_after = data_queue.size();
                video_queue_depth.store(static_cast<int>(depth_after));
            } else {
                // Do NOT drop P-frames on queue pressure: any missing P frame
                // corrupts every later P frame until the next IDR (WinPlay
                // mosaic / half-old-half-new page).  Backpressure the helper
                // pipe instead; the queue stays bounded at kMaxVideoQueue.
                while (!data_stream_lost.load() &&
                       !data_sender_stop.load() &&
                       data_queue.size() >= kMaxVideoQueue) {
                    data_q_cv.wait_for(lk, std::chrono::milliseconds(100));
                }
                if (data_stream_lost.load() || data_sender_stop.load()) {
                    return false;
                }
                data_queue.push_back(std::move(msg));
                depth_after = data_queue.size();
                video_queue_depth.store(static_cast<int>(depth_after));
            }
        }
        data_q_cv.notify_one();
        if (dropped) {
            if (dropped_count <= 3 || dropped_count % 30 == 0) {
                logf("airplay: video queue full -> dropped (drops=%llu, "
                     "depth=%zu, wait_key=%d)",
                     static_cast<unsigned long long>(dropped_count),
                     depth_after, video_skip_until_keyframe ? 1 : 0);
            }
        }
        return true;
    }

    bool send_keepalive() {
        if (data_stream_lost.load()) return false;
        auto& native = cardeck_airplay_native();
        std::vector<uint8_t> frame;
        if (!(native.loaded() && native.native_screen_keep_alive_frame(frame))) {
            frame = airplay_build_keepalive_frame();
        }
        if (frame.size() != 128) frame = airplay_build_keepalive_frame();
        int fd = -1;
        {
            std::lock_guard<std::mutex> lk(data_mu);
            fd = data_fd;
        }
        if (fd < 0) return false;
        bool sent = false;
        {
            std::lock_guard<std::mutex> tx_lk(data_tx_mu);
            sent = send_all_timeout(fd, frame.data(), frame.size(), 1500);
        }
        if (sent) keepalives_sent.fetch_add(1);
        return sent;
    }

    bool send_feedback() {
        std::string sid;
        int cseq = 0;
        int fd = -1;
        {
            std::lock_guard<std::mutex> lk(data_mu);
            fd = rtsp_fd;
            sid = rtsp_session;
            cseq = ++rtsp_cseq;
        }
        if (fd < 0) return false;
        char buf[512];
        std::snprintf(buf, sizeof(buf),
                      "POST /feedback RTSP/1.0\r\n"
                      "CSeq: %d\r\n"
                      "Session: %s\r\n"
                      "User-Agent: AirPlay/950.7.1\r\n"
                      "Content-Length: 0\r\n\r\n",
                      cseq, sid.c_str());
        bool sent = send_all_str(fd, buf, 1500);
        if (sent) feedbacks_sent.fetch_add(1);
        return sent;
    }

    void inject_shell_cmd(const char* cmd) {
        if (!cfg.enable_touch_injection || cfg.selftest_mode) return;
        if (inject_pipe == nullptr) {
            inject_pipe = popen("/system/bin/sh", "w");
        }
        if (inject_pipe != nullptr) {
            fprintf(inject_pipe, "%s\n", cmd);
            fflush(inject_pipe);
        }
    }

    // Persistent loopback TCP touch client to OcarCastHost's in-process
    // injector.  The helper writes its listening port to touch.port.
    void close_touch_client() {
        std::lock_guard<std::mutex> lk(touch_socket_mu);
        if (touch_sock_fd >= 0) {
            close(touch_sock_fd);
            touch_sock_fd = -1;
        }
        touch_sock_port = 0;
        if (touch_socket_fd >= 0) {
            close(touch_socket_fd);
            touch_socket_fd = -1;
        }
    }

    bool send_touch_tcp(const char* action, int px, int py) {
        if (!cfg.enable_touch_injection || cfg.selftest_mode) return false;
        if (inject_display_id <= 0) return false;
        int port = 0;
        {
            FILE* pf = fopen(kTouchPortFile, "r");
            if (pf != nullptr) {
                int v = 0;
                if (fscanf(pf, "%d", &v) == 1) port = v;
                fclose(pf);
            }
        }
        if (port <= 0 || port > 65535) return false;
        std::lock_guard<std::mutex> lk(touch_socket_mu);
        if (touch_sock_fd >= 0 && touch_sock_port != port) {
            close(touch_sock_fd);
            touch_sock_fd = -1;
            touch_sock_port = 0;
        }
        if (touch_sock_fd < 0) {
            int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
            if (fd < 0) return false;
            int one = 1;
            setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
            struct timeval tv;
            tv.tv_sec = 0;
            tv.tv_usec = 200000;
            setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
            setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
            struct sockaddr_in sa;
            std::memset(&sa, 0, sizeof(sa));
            sa.sin_family = AF_INET;
            sa.sin_port = htons(static_cast<uint16_t>(port));
            sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
            set_nonblocking(fd, true);
            int rc = connect(fd, reinterpret_cast<struct sockaddr*>(&sa),
                             sizeof(sa));
            if (rc != 0 && errno == EINPROGRESS) {
                struct pollfd pfd;
                pfd.fd = fd;
                pfd.events = POLLOUT;
                pfd.revents = 0;
                int pr = poll(&pfd, 1, 200);
                if (pr > 0) {
                    int soerr = 0;
                    socklen_t sl = sizeof(soerr);
                    if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &soerr, &sl) == 0 &&
                        soerr == 0) {
                        rc = 0;
                    }
                }
            }
            set_nonblocking(fd, false);
            if (rc != 0) {
                close(fd);
                return false;
            }
            touch_sock_fd = fd;
            touch_sock_port = port;
        }
        char buf[64];
        int n = std::snprintf(buf, sizeof(buf), "%s %d %d\n", action, px, py);
        if (n <= 0 || n >= static_cast<int>(sizeof(buf))) return false;
        size_t off = 0;
        while (off < static_cast<size_t>(n)) {
            ssize_t w = send(touch_sock_fd, buf + off,
                             static_cast<size_t>(n) - off, MSG_NOSIGNAL);
            if (w < 0) {
                if (errno == EINTR) continue;
                close(touch_sock_fd);
                touch_sock_fd = -1;
                touch_sock_port = 0;
                return false;
            }
            if (w == 0) {
                close(touch_sock_fd);
                touch_sock_fd = -1;
                touch_sock_port = 0;
                return false;
            }
            off += static_cast<size_t>(w);
        }
        return true;
    }

    // OcarCastHost runs in-process InputManager.injectInputEvent over a
    // loopback TCP helper socket; this avoids spawning /system/bin/input per
    // touch event (50-100 ms -> ~1-5 ms).  Falls back to the old shell pipe
    // when the helper has not opened its touch port yet.
    void trigger_back_to_car(const char* why) {
        const int did = inject_display_id;
        if (did <= 0) return;
        logf("airplay: back-to-car gesture (%s) display=%d", why, did);
        std::thread([did]() {
            char cmd[1536];
            std::snprintf(
                cmd, sizeof(cmd),
                "input -d %d keyevent KEYCODE_BACK; sleep 0.3; "
                "TOP=$(dumpsys activity activities | grep -A10 'Display #%d ' "
                "| grep -m1 topResumedActivity); "
                "echo \"$TOP\" | grep -q "
                "'com.oplus.ocar/.launcher.OCarLauncherImprovedActivity' "
                "&& exit 0; "
                "echo \"$TOP\" | grep -q 'com.autonavi.minimap' && "
                "am force-stop com.autonavi.minimap; "
                "sleep 0.2; am start --display %d -n "
                "com.oplus.ocar/.launcher.OCarLauncherImprovedActivity "
                ">/dev/null 2>&1",
                did, did, did);
            (void)system(cmd);
        }).detach();
    }

    void inject_touch_event(const char* action, int px, int py) {
        if (!cfg.enable_touch_injection || cfg.selftest_mode) return;
        if (inject_display_id <= 0) return;
        const int64_t t0 = now_mono_ms();
        if (!send_touch_tcp(action, px, py)) {
            char cmd[96];
            std::snprintf(cmd, sizeof(cmd),
                          "input -d %d motionevent %s %d %d",
                          inject_display_id, action, px, py);
            inject_shell_cmd(cmd);
        }
        const int64_t dt = now_mono_ms() - t0;
        touch_inject_ms.store(static_cast<int>(dt < 0 ? 0 : dt));
    }

    void map_touch_to_display(float x, float y, int& px, int& py) const {
        const int dw = layout.display_w > 0 ? layout.display_w :
                       (cfg.phone_width > 0 ? cfg.phone_width : 1280);
        const int dh = layout.display_h > 0 ? layout.display_h :
                       (cfg.phone_height > 0 ? cfg.phone_height : 720);
        const int vx0 = layout.view_w > 0 ? layout.view_x : 0;
        const int vy0 = layout.view_h > 0 ? layout.view_y : 0;
        const int vw = layout.view_w > 0 ? layout.view_w : dw;
        const int vh = layout.view_h > 0 ? layout.view_h : dh;
        float nx = x / static_cast<float>(dw);
        float ny = y / static_cast<float>(dh);
        if (nx < 0.0f) nx = 0.0f;
        if (nx > 1.0f) nx = 1.0f;
        if (ny < 0.0f) ny = 0.0f;
        if (ny > 1.0f) ny = 1.0f;
        float tx = vx0 + nx * vw;
        float ty = vy0 + ny * vh;
        // zoomFactor scales the rendered UI around the view-area centre.
        const float z = layout.zoom_factor > 0.0f ? layout.zoom_factor : 1.0f;
        if (std::fabs(z - 1.0f) > 0.001f) {
            tx = vx0 + vw * 0.5f + (tx - (vx0 + vw * 0.5f)) * z;
            ty = vy0 + vh * 0.5f + (ty - (vy0 + vh * 0.5f)) * z;
        }
        if (layout.right_hand_flip) {
            tx = vx0 + vw - 1.0f - (tx - vx0);
        }
        // Avoid dashboard rounded corners / safeArea notches by clamping into
        // the reported safe rectangle.
        if (layout.safe_w > 0 && layout.safe_h > 0) {
            const float minx = static_cast<float>(layout.safe_x);
            const float miny = static_cast<float>(layout.safe_y);
            const float maxx = static_cast<float>(layout.safe_x + layout.safe_w - 1);
            const float maxy = static_cast<float>(layout.safe_y + layout.safe_h - 1);
            if (tx < minx) tx = minx;
            if (tx > maxx) tx = maxx;
            if (ty < miny) ty = miny;
            if (ty > maxy) ty = maxy;
        }
        px = static_cast<int>(std::lround(tx));
        py = static_cast<int>(std::lround(ty));
        const int maxx = layout.display_w > 0 ? layout.display_w - 1 : dw - 1;
        const int maxy = layout.display_h > 0 ? layout.display_h - 1 : dh - 1;
        if (px < 0) px = 0;
        if (px > maxx) px = maxx;
        if (py < 0) py = 0;
        if (py > maxy) py = maxy;
    }

    void maybe_inject_touch(const TouchContact& c) {
        if (!cfg.enable_touch_injection || cfg.selftest_mode) return;
        if (inject_display_id <= 0) return;
        int px = 0, py = 0;
        map_touch_to_display(c.x, c.y, px, py);
        size_t slot = static_cast<size_t>(c.slot >= 0 ? c.slot : 0);
        if (slot >= inject_slots.size()) inject_slots.resize(slot + 1);
        auto& st = inject_slots[slot];
        const int64_t now = now_mono_ms();
        const int64_t move_interval_ms = (touch_sock_fd >= 0) ? 16 : 100;
        if (c.down) {
            if (!st.down) {
                st.down = true;
                st.last_x = px;
                st.last_y = py;
                st.down_x = px;
                st.down_y = py;
                st.moved = false;
                st.last_move_ms = now;
                inject_touch_event("DOWN", px, py);
            } else {
                if (std::abs(px - st.down_x) > 24 ||
                    std::abs(py - st.down_y) > 24) {
                    st.moved = true;
                }
                if (now - st.last_move_ms >= move_interval_ms &&
                    (px != st.last_x || py != st.last_y)) {
                    // In-process TCP injection handles ~60Hz coalescing;
                    // the shell `input` fallback spawns an ART process
                    // (~100ms), so keep it at ~10Hz to avoid backlog.
                    st.last_x = px;
                    st.last_y = py;
                    st.last_move_ms = now;
                    inject_touch_event("MOVE", px, py);
                }
            }
        } else if (st.down) {
            st.down = false;
            const bool is_tap =
                !st.moved && std::abs(px - st.down_x) <= 24 &&
                std::abs(py - st.down_y) <= 24;
            const int tap_x = st.down_x;
            const int tap_y = st.down_y;
            st.last_x = px;
            st.last_y = py;
            st.last_move_ms = now;
            inject_touch_event("UP", px, py);
            if (is_tap) {
                // OCar routes the 高德地图 card to its hidden car-map display
                // (the map never appears on our cast display).  After a tap
                // on that card, if the cast display is still showing the
                // launcher, start the car map activity explicitly on the cast
                // display; Android delivers it to the existing map instance.
                // OCar routes the 高德地图 card / desktop icon to its hidden
                // car-map display. After any tap, if the cast display is still
                // on the OCar launcher and the map card was hit OR Amap became
                // a resumed activity on another display, bring UcarMapActivity
                // onto the cast display. Covers card + desktop app-grid icon.
                const float amap_sx =
                    cfg.canvas_width > 1.0f ? cfg.canvas_width / 1024.0f : 1.0f;
                const float amap_sy =
                    cfg.canvas_height > 1.0f ? cfg.canvas_height / 600.0f : 1.0f;
                const bool car_1024_layout =
                    cfg.screen_width == 1024 && cfg.screen_height == 600;
                // Touch-friendly escape hatch for receivers (WinPlay) whose
                // overlay back button is obscured.  On the 1024x600 car the
                // phone-side overlay button at the same top-left corner is
                // already the authoritative Back action; firing this too
                // would double-send BACK / restart OCar.
                if (!car_1024_layout &&
                    ((tap_x <= 72 * amap_sx && tap_y <= 72 * amap_sy) ||
                     (st.moved && st.down_x <= 48 * amap_sx &&
                      px - st.down_x >= 90 * amap_sx))) {
                    trigger_back_to_car("corner/edge");
                }
                const bool winplay_1920_layout =
                    cfg.screen_width == 1920 && cfg.screen_height == 1080;
                // WinPlay's OCar Car+ home renders the Amap card around
                // (817,455) in the 1920x1080 UI; only an explicit tap on this
                // card (or the 1024x600 car card) may pull Amap to the cast
                // display.  Background Amap on another display must never
                // hijack four-dot / Back taps again.
                const bool winplay_amap_card_hit = winplay_1920_layout &&
                    tap_x >= 680 && tap_x <= 990 &&
                    tap_y >= 340 && tap_y <= 580;
                const bool amap_card_hit = (car_1024_layout &&
                    tap_x >= 604 * amap_sx && tap_x <= 788 * amap_sx &&
                    tap_y >= 265 * amap_sy && tap_y <= 446 * amap_sy) ||
                    winplay_amap_card_hit;
                if (inject_display_id > 0) {
                    const int did = inject_display_id;
                    const int card = amap_card_hit ? 1 : 0;
                    std::thread([did, card]() {
                        char mcmd[1536];
                        std::snprintf(
                            mcmd, sizeof(mcmd),
                            "sleep 0.65; CAST=$(dumpsys activity activities | "
                            "grep -A10 'Display #%d ' | grep -m1 "
                            "topResumedActivity); echo \"$CAST\" | grep -q "
                            "'com.oplus.ocar/.launcher."
                            "OCarLauncherImprovedActivity' || exit 0; "
                            "if [ \"%d\" = \"1\" ]; then "
                            "am start --display %d -n "
                            "com.autonavi.minimap/com.autonavi.map.activity."
                            "UcarMapActivity >/dev/null 2>&1; sleep 0.4; "
                            "am force-stop com.oplus.ocar >/dev/null 2>&1; "
                            "echo 1 > /data/local/tmp/carplay/"
                            "ocar_stopped_for_amap; fi",
                            did, card, did);
                        (void)system(mcmd);
                    }).detach();
                }
                // "返回车机" card in the Car+ app grid. OCar's own handler
                // expects a real CarCast client and does nothing on the
                // virtual cast display.  End this AirPlay session instead,
                // which makes the head unit fall back to its own UI.
                if (car_1024_layout &&
                    tap_x >= 52 * (cfg.canvas_width > 1.0f ? cfg.canvas_width / 1024.0f : 1.0f) &&
                    tap_x <= 236 * (cfg.canvas_width > 1.0f ? cfg.canvas_width / 1024.0f : 1.0f) &&
                    tap_y >= 72 * (cfg.canvas_height > 1.0f ? cfg.canvas_height / 600.0f : 1.0f) &&
                    tap_y <= 253 * (cfg.canvas_height > 1.0f ? cfg.canvas_height / 600.0f : 1.0f) &&
                    inject_display_id > 0) {
                    const int did = inject_display_id;
                    const int pid = static_cast<int>(getpid());
                    std::thread([did, pid]() {
                        char rcmd[768];
                        std::snprintf(
                            rcmd, sizeof(rcmd),
                            "sleep 0.65; dumpsys activity activities | "
                            "grep -A10 'Display #%d ' | grep -m1 "
                            "topResumedActivity | grep -q "
                            "'com.oplus.ocar/.launcher."
                            "OCarLauncherImprovedActivity' && kill -TERM %d",
                            did, pid);
                        (void)system(rcmd);
                    }).detach();
                    logf("airplay: tap return-to-car card; ending session");
                }
            }
        }
    }

    // OCar/AirPlay event-channel command:
    //   {"type":"command","body":{"hidReport":[1,xLo,xHi,yLo,yHi],
    //    "uuid":"2","type":"hidSendReport"}}
    // uuid 2 on the Desay SV unit is its 5-byte touch device (TipSwitch +
    // u16le X + u16le Y, same layout as the HID self-test descriptor).
    void inject_hid_key(const char* keycode) {
        if (inject_display_id <= 0) {
            inject_display_id = read_int_file(kCastDisplayFile);
        }
        if (inject_display_id <= 0) return;
        char cmd[96];
        std::snprintf(cmd, sizeof(cmd),
                      "input -d %d keyevent %s",
                      inject_display_id, keycode);
        inject_shell_cmd(cmd);
        logf("airplay: HID key %s display=%d", keycode, inject_display_id);
    }

    bool handle_hid_key_report(const std::vector<uint8_t>& report,
                               const std::string& uuid) {
        // 2a2a2a2b: CarPlay steering/mouse composite report:
        // byte0 bit0=AC Home, bit1=AC Back, byte3=signed rotary wheel.
        if (report.size() == 4 &&
            (uuid == "2a2a2a2b" || uuid == "2")) {
            const uint8_t buttons = report[0];
            if (buttons & 0x01) inject_hid_key("KEYCODE_HOME");
            if (buttons & 0x02) inject_hid_key("KEYCODE_BACK");
            const int8_t wheel = static_cast<int8_t>(report[3]);
            if (wheel > 0) {
                inject_hid_key("KEYCODE_DPAD_RIGHT");
            } else if (wheel < 0) {
                inject_hid_key("KEYCODE_DPAD_LEFT");
            }
            return true;
        }
        // 2a2a2a2c / 2a2a2a2d: consumer / media-key device, 1-byte report.
        if (report.size() == 1 &&
            (uuid == "2a2a2a2c" || uuid == "2a2a2a2d")) {
            const uint8_t v = report[0];
            if (v == 0) return true;
            switch (v) {
                case 0xB0: inject_hid_key("KEYCODE_MEDIA_PLAY"); break;
                case 0xB1: inject_hid_key("KEYCODE_MEDIA_PAUSE"); break;
                case 0xCD: inject_hid_key("KEYCODE_MEDIA_PLAY_PAUSE"); break;
                case 0xB5: inject_hid_key("KEYCODE_MEDIA_NEXT"); break;
                case 0xB6: inject_hid_key("KEYCODE_MEDIA_PREVIOUS"); break;
                case 0xB3: inject_hid_key("KEYCODE_VOICE_ASSIST"); break;
                default:
                    // Some car HID descriptors send a bitfield rather than
                    // a usage code; decode the common consumer bits.
                    if (v & 0x04) inject_hid_key("KEYCODE_MEDIA_PLAY_PAUSE");
                    if (v & 0x08) inject_hid_key("KEYCODE_MEDIA_NEXT");
                    if (v & 0x10) inject_hid_key("KEYCODE_MEDIA_PREVIOUS");
                    break;
            }
            return true;
        }
        return false;
    }

    void handle_hid_send_report(const std::vector<uint8_t>& report,
                                const std::string& uuid) {
        if (handle_hid_key_report(report, uuid)) return;
        if (report.size() == 5) {
            const bool down = (report[0] & 0x01) != 0;
            const int x = static_cast<int>(report[1]) |
                          (static_cast<int>(report[2]) << 8);
            const int y = static_cast<int>(report[3]) |
                          (static_cast<int>(report[4]) << 8);
            if (inject_display_id <= 0) {
                inject_display_id = read_int_file(kCastDisplayFile);
                if (inject_display_id > 0) {
                    logf("airplay: touch target virtual cast display %d",
                         inject_display_id);
                }
            }
            if (inject_display_id <= 0) return;
            if (down != last_hid_touch_down) {
                last_hid_touch_down = down;
                logf("airplay: HID touch %s uuid=%s x=%d y=%d display=%dx%d",
                     down ? "DOWN" : "UP", uuid.c_str(), x, y,
                     cfg.phone_width, cfg.phone_height);
            }
            TouchContact c;
            c.slot = 0;
            c.x = static_cast<float>(x);
            c.y = static_cast<float>(y);
            c.down = down;
            maybe_inject_touch(c);
            return;
        }
        // Non-Toyota receivers send reports described by /info
        // hidDevices[].descriptorHex (WinPlay: 12-byte multitouch report).
        std::vector<uint8_t> desc;
        {
            std::lock_guard<std::mutex> lk(hid_desc_mu);
            auto it = hid_descriptors.find(uuid);
            if (it != hid_descriptors.end()) desc = it->second;
        }
        if (report.size() > 5 && report.size() != 12) return;
        if (desc.empty()) return;
        if (inject_display_id <= 0) {
            inject_display_id = read_int_file(kCastDisplayFile);
        }
        if (inject_display_id <= 0) return;
        if (handle_hid(desc, report, nullptr)) {
            logf("airplay: HID report uuid=%s %zuB dispatched",
                 uuid.c_str(), report.size());
        }
    }

    void process_event_channel_json(const std::string& ej) {
        size_t pos = 0;
        while ((pos = ej.find("\"hidReport\"", pos)) != std::string::npos) {
            size_t lb = ej.find('[', pos);
            if (lb == std::string::npos) break;
            size_t rb = ej.find(']', lb);
            if (rb == std::string::npos) break;
            size_t ob = ej.rfind('{', pos);
            size_t oe = ej.find('}', rb);
            if (ob == std::string::npos || oe == std::string::npos || oe < ob) {
                pos = rb + 1;
                continue;
            }
            std::string obj = ej.substr(ob, oe - ob + 1);
            if (obj.find("\"hidSendReport\"") != std::string::npos) {
                std::vector<uint8_t> report;
                size_t i = lb + 1;
                while (i < rb) {
                    while (i < rb && (ej[i] == ' ' || ej[i] == ',' ||
                                      ej[i] == '\t')) {
                        ++i;
                    }
                    if (i >= rb) break;
                    int val = 0;
                    bool any = false;
                    while (i < rb && ej[i] >= '0' && ej[i] <= '9') {
                        val = val * 10 + (ej[i] - '0');
                        any = true;
                        ++i;
                    }
                    if (any) {
                        report.push_back(static_cast<uint8_t>(val & 0xFF));
                    } else {
                        ++i;
                    }
                }
                std::string uuid = json_opt_string(obj, "uuid");
                handle_hid_send_report(report, uuid);
            }
            pos = rb + 1;
        }
    }

    bool parse_and_dispatch_contacts(const std::string& json) {
        std::vector<TouchContact> contacts;
        if (!parse_contacts_json(json, contacts)) return false;
        for (const auto& c : contacts) {
            if (cfg.touch_observer) {
                cfg.touch_observer(c, cfg.phone_width, cfg.phone_height);
            }
            maybe_inject_touch(c);
        }
        return true;
    }

    bool handle_hid(const std::vector<uint8_t>& descriptor,
                    const std::vector<uint8_t>& report,
                    std::string* json_out) {
        auto& native = cardeck_airplay_native();
        std::string json;
        bool native_ok = false;
        if (native.loaded()) {
            native_ok = native.native_hid_dispatch(descriptor, report, json);
            if (native_ok) {
                std::vector<TouchContact> tmp;
                if (!parse_contacts_json(json, tmp) || tmp.empty()) {
                    native_ok = false;
                }
            }
        }
        if (!native_ok || json.empty() || json == "null") {
            json = airplay_builtin_hid_touch_json(descriptor, report);
        }
        if (json.empty()) return false;
        {
            std::lock_guard<std::mutex> lk(state_mu);
            last_hid_json = json;
        }
        if (json_out != nullptr) *json_out = json;
        parse_and_dispatch_contacts(json);
        return true;
    }

    // -----------------------------------------------------------------------
    // Timing UDP service
    // -----------------------------------------------------------------------
    void timing_loop() {
        while (running.load()) {
            struct pollfd pfd;
            pfd.fd = timing_fd;
            pfd.events = POLLIN;
            pfd.revents = 0;
            int pr = poll(&pfd, 1, 150);
            if (pr <= 0) continue;
            if ((pfd.revents & POLLIN) == 0) continue;
            uint8_t buf[512];
            struct sockaddr_storage from;
            socklen_t flen = sizeof(from);
            ssize_t n = recvfrom(timing_fd, buf, sizeof(buf), 0,
                                 reinterpret_cast<struct sockaddr*>(&from),
                                 &flen);
            if (n <= 0) continue;
            std::vector<uint8_t> req(buf, buf + n);
            std::vector<uint8_t> resp;
            int64_t arrival = now_mono_ns();
        int64_t transmit = now_mono_ns();
        int32_t epoch = static_cast<int32_t>(time(nullptr));
            auto& native = cardeck_airplay_native();
            bool ok = native.loaded() &&
                      native.native_timing_respond(req, arrival, transmit,
                                                   epoch, resp);
            if (!ok || resp.empty()) {
                resp = airplay_build_ntp_response(req);
            }
            sendto(timing_fd, resp.data(), resp.size(), 0,
                   reinterpret_cast<struct sockaddr*>(&from), flen);
            const int64_t ntp_dt_ms =
                (now_mono_ns() - arrival) / 1000000LL;
            ntp_proc_ms.store(static_cast<int>(ntp_dt_ms < 0 ? 0 : ntp_dt_ms));
            if (!timing_exchanged.exchange(true)) {
                logf("timing exchange completed (%zu -> %zu bytes)", req.size(),
                     resp.size());
            }
        }
    }

    // -----------------------------------------------------------------------
    // ctrl-int HTTP invitation service + mDNS advertisement
    // -----------------------------------------------------------------------
    void handle_ctrl_connection(int conn) {
        std::string req;
        read_until_headers(conn, req, 600);
        struct sockaddr_storage peer;
        socklen_t plen = sizeof(peer);
        std::string peer_host;
        if (getpeername(conn, reinterpret_cast<struct sockaddr*>(&peer),
                        &plen) == 0) {
            peer_host = peer_numeric_host(peer);
        }
        if (!req.empty()) {
            std::vector<uint8_t> req_bytes(req.begin(), req.end());
            std::string kind;
            std::vector<uint8_t> resp;
            auto& native = cardeck_airplay_native();
            if (native.loaded()) {
                native.native_ctrl_kind(req_bytes, kind);
                std::vector<uint8_t> native_resp;
                if (native.native_ctrl_respond(req_bytes, native_resp) &&
                    !native_resp.empty()) {
                    resp = native_resp;
                }
            }
            if (kind.empty()) kind = builtin_ctrl_kind(req);
            bool looks_http =
                resp.size() >= 5 &&
                std::memcmp(resp.data(), "HTTP/", 5) == 0;
            if (!looks_http) {
                std::string body =
                    resp.empty()
                        ? builtin_ctrl_response(req)
                        : std::string(resp.begin(), resp.end());
                if (body.find("HTTP/") != 0) {
                    char hdr[256];
                    std::snprintf(hdr, sizeof(hdr),
                                  "HTTP/1.1 200 OK\r\nContent-Type: "
                                  "text/plain\r\nContent-Length: %zu\r\n"
                                  "Connection: close\r\n\r\n",
                                  body.size());
                    body = std::string(hdr) + body;
                }
                resp.assign(body.begin(), body.end());
            }
            send_all_timeout(conn, resp.data(), resp.size(), 1500);
            {
                std::lock_guard<std::mutex> lk(state_mu);
                last_ctrl_kind = kind;
            }
            if (!peer_host.empty()) {
                set_target_if_empty(peer_host, 0);
            }
            if (!ctrl_invite.exchange(true)) {
                logf("ctrl-int invite received from %s kind=%s",
                     peer_host.c_str(), kind.c_str());
            }
        }
        close(conn);
    }

    void ctrl_loop() {
        int mdns_fd = -1;
        if (cfg.enable_mdns && !cfg.selftest_mode) {
            mdns_fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
            if (mdns_fd >= 0) {
                int ttl = 255;
                setsockopt(mdns_fd, IPPROTO_IP, IP_MULTICAST_TTL, &ttl,
                           sizeof(ttl));
                int loop = 1;
                setsockopt(mdns_fd, IPPROTO_IP, IP_MULTICAST_LOOP, &loop,
                           sizeof(loop));
            }
        }
        int64_t last_mdns = 0;
        while (running.load()) {
            struct pollfd pfd;
            pfd.fd = ctrl_listen_fd;
            pfd.events = POLLIN;
            pfd.revents = 0;
            int pr = poll(&pfd, 1, 120);
            if (pr > 0 && (pfd.revents & POLLIN) != 0) {
                struct sockaddr_storage ss;
                socklen_t sl = sizeof(ss);
                int conn = accept(ctrl_listen_fd,
                                  reinterpret_cast<struct sockaddr*>(&ss), &sl);
                if (conn >= 0) {
                    handle_ctrl_connection(conn);
                }
            }
            if (mdns_fd >= 0) {
                int64_t now = now_mono_ms();
                if (now - last_mdns >= 1000 || last_mdns == 0) {
                    last_mdns = now;
                    std::string ifname = cfg.ncm_ifname;
                    if (ifname.empty()) {
                        const char* candidates[] = {"usb0", "ncm0", "eth0"};
                        for (const char* c : candidates) {
                            std::string sys =
                                std::string("/sys/class/net/") + c;
                            if (access(sys.c_str(), F_OK) == 0) {
                                ifname = c;
                                break;
                            }
                        }
                    }
                    std::string ipv4 = interface_ipv4(ifname);
                    auto advert = build_mdns_advert(
                        local_ctrl_port.load(), cfg.bluetooth_mac, ipv4);
                    send_multicast_packet(mdns_fd, ifname, advert);
                    auto query = build_mdns_airplay_query();
                    send_multicast_packet(mdns_fd, ifname, query);
                }
            }
        }
        if (mdns_fd >= 0) close(mdns_fd);
    }

    // -----------------------------------------------------------------------
    // mDNS response parsing: _airplay._tcp on the NCM link (early discovery
    // before/without the iAP2 0x4301 endpoint).
    // -----------------------------------------------------------------------
    static std::string mdns_lower(std::string s) {
        for (char& c : s) {
            if (c >= 'A' && c <= 'Z') c = static_cast<char>(c + 32);
        }
        return s;
    }

    static bool mdns_read_name(const uint8_t* pkt, size_t len, size_t off,
                               std::string& out, size_t& next_off) {
        out.clear();
        size_t pos = off;
        bool jumped = false;
        int hops = 0;
        next_off = off;
        for (;;) {
            if (pos >= len) return false;
            const uint8_t l = pkt[pos];
            if (l == 0) {
                ++pos;
                if (!jumped) next_off = pos;
                return true;
            }
            if ((l & 0xC0) == 0xC0) {
                if (pos + 1 >= len) return false;
                if (!jumped) next_off = pos + 2;
                const size_t ptr =
                    (static_cast<size_t>(l & 0x3F) << 8) | pkt[pos + 1];
                if (ptr >= len || ++hops > 16) return false;
                pos = ptr;
                jumped = true;
                continue;
            }
            if (pos + 1 + l > len) return false;
            if (!out.empty()) out.push_back('.');
            out.append(reinterpret_cast<const char*>(pkt + pos + 1), l);
            pos += 1 + l;
            if (!jumped) next_off = pos;
        }
    }

    void handle_mdns_packet(const uint8_t* pkt, size_t len) {
        if (len < 12) return;
        auto u16 = [pkt](size_t o) -> uint16_t {
            return static_cast<uint16_t>((pkt[o] << 8) | pkt[o + 1]);
        };
        const uint16_t qd = u16(4), an = u16(6), ns = u16(8), ar = u16(10);
        size_t off = 12;
        std::string name;
        size_t next = 0;
        for (uint16_t i = 0; i < qd; ++i) {
            if (!mdns_read_name(pkt, len, off, name, next)) return;
            off = next + 4;
            if (off > len) return;
        }
        const size_t total = static_cast<size_t>(an) + ns + ar;
        std::string ifname = cfg.ncm_ifname;
        if (ifname.empty()) {
            const char* cand[] = {"usb0", "ncm0", "eth0"};
            for (const char* c : cand) {
                if (access((std::string("/sys/class/net/") + c).c_str(),
                           F_OK) == 0) {
                    ifname = c;
                    break;
                }
            }
        }
        for (size_t i = 0; i < total; ++i) {
            if (!mdns_read_name(pkt, len, off, name, next)) return;
            if (next + 10 > len) return;
            const uint16_t type = u16(next);
            const uint16_t rdlen = u16(next + 8);
            const size_t rdata = next + 10;
            if (rdata + rdlen > len) return;
            off = rdata + rdlen;
            const std::string lname = mdns_lower(name);
            if (type == 12) {  // PTR
                std::string tgt;
                size_t no = 0;
                if (mdns_read_name(pkt, len, rdata, tgt, no)) {
                    logf("mdns: PTR %s -> %s", name.c_str(), tgt.c_str());
                }
            } else if (type == 33 && rdlen >= 7) {  // SRV
                const uint16_t port = u16(rdata + 4);
                std::string tgt;
                size_t no = 0;
                if (mdns_read_name(pkt, len, rdata + 6, tgt, no)) {
                    const std::string lt = mdns_lower(tgt);
                    logf("mdns: SRV %s port=%u target=%s", name.c_str(), port,
                         tgt.c_str());
                    std::lock_guard<std::mutex> lk(mdns_mu);
                    MdnsSrvEntry e;
                    e.instance = name;
                    e.target = lt;
                    e.port = port;
                    mdns_srv[lname] = e;
                }
            } else if (type == 28 && rdlen == 16) {  // AAAA
                char ip[INET6_ADDRSTRLEN] = {0};
                if (inet_ntop(AF_INET6, pkt + rdata, ip, sizeof(ip))) {
                    logf("mdns: AAAA %s = %s", name.c_str(), ip);
                    std::lock_guard<std::mutex> lk(mdns_mu);
                    mdns_addrs[lname] = ip;
                }
            } else if (type == 16) {  // TXT
                std::string txt;
                size_t o = rdata;
                const size_t end = rdata + rdlen;
                while (o < end) {
                    const uint8_t sl = pkt[o];
                    ++o;
                    if (o + sl > end) break;
                    if (!txt.empty()) txt.push_back(',');
                    txt.append(reinterpret_cast<const char*>(pkt + o), sl);
                    o += sl;
                }
                if (txt.size() > 240) txt.resize(240);
                logf("mdns: TXT %s = %s", name.c_str(), txt.c_str());
            }
        }
        // Resolve completed _airplay._tcp endpoints (SRV port + AAAA target).
        std::string found_host;
        uint16_t found_port = 0;
        {
            std::lock_guard<std::mutex> lk(mdns_mu);
            for (const auto& kv : mdns_srv) {
                if (kv.first.find("_airplay._tcp") == std::string::npos) continue;
                const MdnsSrvEntry& e = kv.second;
                if (e.port == 0 || e.target.empty()) continue;
                auto it = mdns_addrs.find(e.target);
                if (it == mdns_addrs.end() || it->second.empty()) continue;
                std::string host = it->second;
                if (host.rfind("fe80", 0) == 0 &&
                    host.find('%') == std::string::npos && !ifname.empty()) {
                    host += "%" + ifname;
                }
                if (host != mdns_last_host || e.port != mdns_last_port) {
                    mdns_last_host = host;
                    mdns_last_port = e.port;
                    found_host = host;
                    found_port = e.port;
                }
                break;
            }
        }
        if (!found_host.empty()) {
            logf("mdns: AirPlay receiver discovered %s:%u (used for direct "
                 "RTSP)",
                 found_host.c_str(), static_cast<unsigned>(found_port));
            set_target_if_empty(found_host, found_port);
        }
    }

    void mdns_loop() {
        std::string ifname = cfg.ncm_ifname;
        if (ifname.empty()) {
            const char* cand[] = {"usb0", "ncm0", "eth0"};
            for (const char* c : cand) {
                if (access((std::string("/sys/class/net/") + c).c_str(),
                           F_OK) == 0) {
                    ifname = c;
                    break;
                }
            }
        }
        const unsigned ifidx = if_nametoindex(ifname.c_str());
        if (ifidx == 0) {
            logf("mdns: browsing disabled (interface %s not found)",
                 ifname.c_str());
            return;
        }
        int fd = socket(AF_INET6, SOCK_DGRAM | SOCK_CLOEXEC, 0);
        if (fd < 0) {
            logf("mdns: socket failed: %s", strerror(errno));
            return;
        }
        int yes = 1;
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof(yes));
#ifdef SO_REUSEPORT
        setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &yes, sizeof(yes));
#endif
        struct sockaddr_in6 sa;
        std::memset(&sa, 0, sizeof(sa));
        sa.sin6_family = AF_INET6;
        sa.sin6_addr = in6addr_any;
        sa.sin6_port = htons(5353);
        if (bind(fd, reinterpret_cast<struct sockaddr*>(&sa), sizeof(sa)) < 0) {
            logf("mdns: bind [::]:5353 failed (%s) - response parsing disabled",
                 strerror(errno));
            close(fd);
            return;
        }
        struct ipv6_mreq mreq;
        std::memset(&mreq, 0, sizeof(mreq));
        inet_pton(AF_INET6, "ff02::fb", &mreq.ipv6mr_multiaddr);
        mreq.ipv6mr_interface = ifidx;
        if (setsockopt(fd, IPPROTO_IPV6, IPV6_JOIN_GROUP, &mreq,
                       sizeof(mreq)) < 0) {
            logf("mdns: join ff02::fb on %s failed: %s", ifname.c_str(),
                 strerror(errno));
        }
        logf("mdns: browsing _airplay._tcp on %s (ff02::fb:5353)", ifname.c_str());
        uint8_t buf[4096];
        while (running.load()) {
            struct pollfd pfd;
            pfd.fd = fd;
            pfd.events = POLLIN;
            pfd.revents = 0;
            const int pr = poll(&pfd, 1, 250);
            if (pr <= 0) continue;
            struct sockaddr_in6 from;
            socklen_t fl = sizeof(from);
            const ssize_t n = recvfrom(fd, buf, sizeof(buf), 0,
                                       reinterpret_cast<struct sockaddr*>(&from),
                                       &fl);
            if (n > 0) handle_mdns_packet(buf, static_cast<size_t>(n));
        }
        close(fd);
    }

    // -----------------------------------------------------------------------
    // Target discovery / probing
    // -----------------------------------------------------------------------
    // Reads the `host=` / `port=` sidecar lines the iAP2 engine appends to
    // session_endpoint.txt when CarPlayStartSession (0x4301) arrives.  The
    // accessory publishes its wired IPv6 address and AirPlay port there, so
    // the iPhone side must connect to exactly that endpoint instead of
    // guessing from neighbor tables.
    void read_session_file_target(std::string& host, uint16_t& port) {
        host.clear();
        port = 0;
        if (cfg.session_endpoint_file.empty()) return;
        std::string content;
        if (!read_small_file(cfg.session_endpoint_file, content)) return;
        auto find_value = [&content](const char* key, std::string& out) {
            std::string needle = std::string(key) + "=";
            size_t pos = content.find(needle);
            if (pos == std::string::npos) return false;
            pos += needle.size();
            size_t end = content.find_first_of("\r\n", pos);
            out = content.substr(pos, end == std::string::npos
                                          ? std::string::npos
                                          : end - pos);
            return !out.empty();
        };
        find_value("host", host);
        std::string port_text;
        if (find_value("port", port_text)) {
            long v = strtol(port_text.c_str(), nullptr, 10);
            if (v > 0 && v <= 65535) port = static_cast<uint16_t>(v);
        }
        // Link-local IPv6 needs a scope id for connect()/getaddrinfo().
        if (!host.empty() && host.find('%') == std::string::npos &&
            host.find(':') != std::string::npos &&
            (host.rfind("fe80", 0) == 0 || host.rfind("FE80", 0) == 0)) {
            std::string ifname = cfg.ncm_ifname;
            if (ifname.empty()) {
                const char* candidates[] = {"usb0", "ncm0", "eth0"};
                for (const char* c : candidates) {
                    std::string sys = std::string("/sys/class/net/") + c;
                    if (access(sys.c_str(), F_OK) == 0) {
                        ifname = c;
                        break;
                    }
                }
            }
            if (!ifname.empty()) host += "%" + ifname;
        }
    }

    std::vector<std::string> collect_neighbor_hosts() {
        std::vector<std::string> hosts;
        std::vector<std::string> ifnames;
        if (!cfg.ncm_ifname.empty()) {
            ifnames.push_back(cfg.ncm_ifname);
        } else {
            const char* candidates[] = {"usb0", "ncm0", "eth0"};
            for (const char* c : candidates) {
                std::string sys = std::string("/sys/class/net/") + c;
                if (access(sys.c_str(), F_OK) == 0) ifnames.push_back(c);
            }
        }
        for (const std::string& ifname : ifnames) {
            std::string cmd = "ip neigh show dev " + ifname +
                              " 2>/dev/null; ip -6 neigh show dev " + ifname +
                              " 2>/dev/null";
            FILE* p = popen(cmd.c_str(), "r");
            if (p == nullptr) continue;
            char line[512];
            while (fgets(line, sizeof(line), p) != nullptr) {
                char tok[128];
                if (std::sscanf(line, "%127s", tok) != 1) continue;
                std::string t(tok);
                if (t.find('.') == std::string::npos &&
                    t.find(':') == std::string::npos) {
                    continue;
                }
                if (t == "fe80::" || t.find('%') != std::string::npos) continue;
                if (t.rfind("fe80", 0) == 0) {
                    t += "%" + ifname;
                }
                hosts.push_back(t);
            }
            pclose(p);
        }
        if (!cfg.session_endpoint_file.empty()) {
            std::string content;
            if (read_small_file(cfg.session_endpoint_file, content)) {
                size_t pos = content.find("host=");
                if (pos != std::string::npos) {
                    pos += 5;
                    size_t end = content.find_first_of("\r\n ", pos);
                    std::string h = content.substr(pos, end == std::string::npos
                                                            ? std::string::npos
                                                            : end - pos);
                    if (!h.empty()) hosts.push_back(h);
                }
            }
        }
        return hosts;
    }

    bool discover_target(std::string& host_out, uint16_t& port_out) {
        if (!running.load()) return false;
        // 1) Prefer the wired endpoint the accessory advertised in 0x4301
        //    (host=/port= lines written next to the 0x4301 TLV dump).
        std::string file_host;
        uint16_t file_port = 0;
        read_session_file_target(file_host, file_port);
        if (!file_host.empty()) {
            uint16_t ports[4] = {file_port, 7000, 5000, 7100};
            int count = file_port != 0 ? 4 : 3;
            for (int i = 0; i < count; ++i) {
                uint16_t port = ports[i];
                if (port == 0) continue;
                // Link-local IPv6 connect() includes neighbor discovery, so
                // allow more than the neighbor-probe timeout.
                int fd = connect_tcp_timeout(file_host, port,
                                             i == 0 ? 1500 : 500);
                if (fd >= 0) {
                    close(fd);
                    host_out = file_host;
                    port_out = port;
                    logf("discovered AirPlay target %s:%u (0x4301 "
                         "host=%u)",
                         file_host.c_str(), static_cast<unsigned>(port),
                         static_cast<unsigned>(file_port));
                    return true;
                }
            }
        }
        // 2) Fall back to IPv6 neighbor entries on the NCM interface.
        auto hosts = collect_neighbor_hosts();
        if (hosts.empty()) return false;
        const uint16_t ports[2] = {7000, 5000};
        for (const std::string& h : hosts) {
            if (!running.load()) return false;
            for (uint16_t port : ports) {
                int fd = connect_tcp_timeout(h, port, 280);
                if (fd >= 0) {
                    close(fd);
                    host_out = h;
                    port_out = port;
                    logf("discovered AirPlay target %s:%u", h.c_str(),
                         static_cast<unsigned>(port));
                    return true;
                }
            }
        }
        return false;
    }

    // -----------------------------------------------------------------------
    // RTSP session + screen data stream
    // -----------------------------------------------------------------------
    std::string rtsp_request_read(int fd, int timeout_ms) {
        std::string resp;
        read_until_headers(fd, resp, timeout_ms);
        return resp;
    }

    bool run_rtsp_session(const std::string& host, uint16_t port) {
        int fd = connect_tcp_timeout(host, port, 1200);
        if (fd < 0) return false;
        set_tcp_nodelay(fd);
        {
            std::lock_guard<std::mutex> lk(data_mu);
            rtsp_fd = fd;
            rtsp_session = "1";
            rtsp_cseq = 0;
        }
        logf("connected RTSP %s:%u", host.c_str(),
             static_cast<unsigned>(port));

        // GET /info
        char reqbuf[1024];
        std::snprintf(reqbuf, sizeof(reqbuf),
                      "GET /info RTSP/1.0\r\n"
                      "CSeq: %d\r\n"
                      "User-Agent: AirPlay/950.7.1\r\n"
                      "Content-Length: 0\r\n\r\n",
                      ++rtsp_cseq);
        if (!send_all_str(fd, reqbuf, 1500)) {
            close(fd);
            return false;
        }
        std::string info_resp = rtsp_request_read(fd, 1200);
        if (info_resp.empty()) {
            logf("RTSP /info no response");
            close(fd);
            return false;
        }

        // SETUP screen stream (streamType 110)
        std::snprintf(reqbuf, sizeof(reqbuf),
                      "SETUP rtsp://%s/stream RTSP/1.0\r\n"
                      "CSeq: %d\r\n"
                      "User-Agent: AirPlay/950.7.1\r\n"
                      "Transport: RTP/PTCP/UDP;unicast;mode=record;"
                      "timing_port=%u\r\n"
                      "X-Apple-StreamType: 110\r\n"
                      "streamType: 110\r\n"
                      "X-Apple-StreamID: 1\r\n"
                      "Content-Length: 0\r\n\r\n",
                      host.c_str(), ++rtsp_cseq,
                      static_cast<unsigned>(local_timing_port.load()));
        if (!send_all_str(fd, reqbuf, 1500)) {
            close(fd);
            return false;
        }
        std::string setup_resp = rtsp_request_read(fd, 1500);
        if (setup_resp.empty() || !http_response_200(setup_resp)) {
            logf("RTSP SETUP failed: %s", setup_resp.c_str());
            close(fd);
            return false;
        }
        std::string sid = extract_header_session(setup_resp);
        if (!sid.empty()) {
            std::lock_guard<std::mutex> lk(data_mu);
            rtsp_session = sid;
        }
        std::string dport_str = extract_int_field(setup_resp, "dataPort");
        uint16_t data_port =
            dport_str.empty() ? 0
                              : static_cast<uint16_t>(std::strtoul(
                                    dport_str.c_str(), nullptr, 10));
        std::string eport_str = extract_int_field(setup_resp, "eventPort");
        uint16_t event_port =
            eport_str.empty() ? 0
                              : static_cast<uint16_t>(std::strtoul(
                                    eport_str.c_str(), nullptr, 10));
        if (event_port > 0) {
            logf("RTSP SETUP eventPort=%u", static_cast<unsigned>(event_port));
        }

        // RECORD
        std::snprintf(reqbuf, sizeof(reqbuf),
                      "RECORD rtsp://%s/stream RTSP/1.0\r\n"
                      "CSeq: %d\r\n"
                      "Session: %s\r\n"
                      "Range: npt=0-\r\n"
                      "RTP-Info: seq=0;rtptime=0\r\n"
                      "Content-Length: 0\r\n\r\n",
                      host.c_str(), ++rtsp_cseq, rtsp_session.c_str());
        if (!send_all_str(fd, reqbuf, 1500)) {
            close(fd);
            return false;
        }
        std::string record_resp = rtsp_request_read(fd, 1500);
        if (record_resp.empty() || !http_response_200(record_resp)) {
            logf("RTSP RECORD failed: %s", record_resp.c_str());
            close(fd);
            return false;
        }
        rtsp_ready.store(true);
        logf("RTSP RECORD ready (session=%s dataPort=%u)",
             rtsp_session.c_str(), static_cast<unsigned>(data_port));
        if (data_port == 0) {
            logf("RTSP SETUP response missing dataPort");
            close(fd);
            return false;
        }

        int dfd = connect_tcp_timeout(host, data_port, 1500);
        if (dfd < 0) {
            logf("screen dataPort %u connect failed", (unsigned)data_port);
            close(fd);
            return false;
        }
        set_tcp_nodelay(dfd);
        tune_video_data_socket(dfd);
        data_stream_lost.store(false);
        clear_video_queue();
        {
            std::lock_guard<std::mutex> lk(data_mu);
            data_fd = dfd;
        }
        screen_connected.store(true);
        logf("screen stream connected to %s:%u", host.c_str(),
             static_cast<unsigned>(data_port));

        // Initial VideoConfig (opcode=1) + IDR VideoFrame (opcode=0) within
        // the first 100 ms.
        auto sps_pps = airplay_fallback_sps_pps_annexb();
        auto config = build_config_packet(sps_pps);
        if (!send_all_timeout(dfd, config.data(), config.size(), 2000)) {
            logf("screen config frame send failed");
            goto done;
        }
        {
            auto idr = airplay_fallback_idr_annexb();
            send_video_annexb(idr, now_mono_ns());
        }

        {
            int64_t last_frame = now_mono_ms();
            int64_t last_keepalive = now_mono_ms();
            int64_t last_feedback = now_mono_ms();
            int keep_ms = cfg.keepalive_interval_ms > 0
                              ? cfg.keepalive_interval_ms
                              : 1000;
            int fb_ms = cfg.feedback_interval_ms > 0 ? cfg.feedback_interval_ms
                                                     : 2000;
            while (running.load()) {
                if (data_stream_lost.load()) {
                    logf("airplay: screen stream lost after write timeout -> "
                         "reconnect");
                    break;
                }
                struct pollfd pfd;
                pfd.fd = fd;
                pfd.events = POLLIN;
                pfd.revents = 0;
                int pr = poll(&pfd, 1, 20);
                if (pr > 0 && (pfd.revents & (POLLIN | POLLHUP | POLLERR))) {
                    char tmp[512];
                    ssize_t rn = recv(fd, tmp, sizeof(tmp), MSG_DONTWAIT);
                    if (rn == 0) {
                        logf("RTSP peer closed");
                        break;
                    }
                }
                int64_t now = now_mono_ms();
                if (!hardware_active.load() && now - last_frame >= 33) {
                    last_frame = now;
                    auto idr = airplay_fallback_idr_annexb();
                    if (!send_video_annexb(idr, now_mono_ns())) {
                        logf("screen frame send failed");
                        break;
                    }
                }
                if (now - last_keepalive >= keep_ms) {
                    last_keepalive = now;
                    if (!send_keepalive()) {
                        logf("screen keepalive send failed");
                        break;
                    }
                }
                if (now - last_feedback >= fb_ms) {
                    last_feedback = now;
                    if (!send_feedback()) {
                        logf("RTSP feedback send failed");
                        break;
                    }
                }
            }
        }

    done:
        rtsp_ready.store(false);
        screen_connected.store(false);
        {
            std::lock_guard<std::mutex> lk(data_mu);
            if (data_fd >= 0) {
                close(data_fd);
                data_fd = -1;
            }
            if (rtsp_fd >= 0) {
                close(rtsp_fd);
                rtsp_fd = -1;
            }
        }
        return true;
    }

    void session_loop() {
        while (running.load()) {
            std::string host;
            uint16_t port = 0;
            get_target(host, port);
            if (host.empty()) {
                if (cfg.wait_for_ctrl_invite && !ctrl_invite.load()) {
                    sleep_ms(100);
                    continue;
                }
                if (cfg.enable_discovery_probe) {
                    std::string found_host;
                    uint16_t found_port = 0;
                    if (discover_target(found_host, found_port)) {
                        set_target_if_empty(found_host, found_port);
                    }
                }
                sleep_ms(100);
                continue;
            }
            if (port == 0) {
                // Probe common AirPlay ports for an invited/provided host.
                int fd = connect_tcp_timeout(host, 7000, 350);
                if (fd >= 0) {
                    close(fd);
                    port = 7000;
                } else {
                    fd = connect_tcp_timeout(host, 5000, 350);
                    if (fd >= 0) {
                        close(fd);
                        port = 5000;
                    }
                }
                if (port == 0) {
                    sleep_ms(200);
                    continue;
                }
                std::lock_guard<std::mutex> lk(target_mu);
                if (target_port == 0) target_port = port;
            }
            if (cfg.selftest_mode) {
                run_rtsp_session(host, port);  // M3 selftest fake server
            } else {
                run_native_rtsp_session(host, port);
            }
            if (running.load()) sleep_ms(200);
        }
    }

    // -----------------------------------------------------------------------
    // Optional hardware screenrecord pipe
    // -----------------------------------------------------------------------
    void hardware_loop() {
        if (!cfg.enable_screenrecord || cfg.selftest_mode) return;
        while (running.load()) {
            int fd = -1;
            {
                std::lock_guard<std::mutex> lk(data_mu);
                fd = data_fd;
            }
            if (fd >= 0) break;
            sleep_ms(100);
        }
        if (!running.load()) return;
        // Original CarCast topology: a real virtual display carries the OCar
        // launcher and every app it starts; its surface feeds a MediaCodec
        // H.264 encoder whose Annex-B output is this pipe.  The physical
        // display (and wm size/density) is left completely untouched.
        tune_current_thread("video-read");
        std::thread([this]() {
            (void)system(
                "cmd deviceidle whitelist +com.oplus.ocar "
                ">/dev/null 2>&1; "
                "cmd deviceidle whitelist +com.miui.carlink "
                ">/dev/null 2>&1; "
                "cmd deviceidle whitelist +com.n.ocarhost "
                ">/dev/null 2>&1; "
                "cmd activity set-inactive --user 0 com.oplus.ocar false "
                ">/dev/null 2>&1; "
                "am set-bg-restriction-level --user 0 com.oplus.ocar "
                "unrestricted >/dev/null 2>&1; "
                "am set-bg-restriction-level --user 0 com.miui.carlink "
                "unrestricted >/dev/null 2>&1; "
                "am set-bg-restriction-level --user 0 com.n.ocarhost "
                "unrestricted >/dev/null 2>&1; "
                "am set-standby-bucket --user 0 com.oplus.ocar active "
                ">/dev/null 2>&1; "
                "am set-standby-bucket --user 0 com.miui.carlink active "
                ">/dev/null 2>&1");
            while (running.load()) {
                // Guard every OCar process (main + :connect + other
                // sub-processes), not just the main process.  ColorOS froze
                // com.oplus.ocar:connect while the main process stayed
                // unfrozen; the previous loop only matched pidof
                // com.oplus.ocar, so :connect was left frozen.  Also raise
                // oom_score_adj so LMK does not kill the cast engine during
                // long screen-off sessions.  The CarPlay virtual-display path
                // is not a foreground CarLife session, so ColorOS sleep
                // standby freezes it ~15-20 min after the main screen turns
                // off; keep the host package unfrozen too.
                (void)system(
                    "am unfreeze --sticky com.oplus.ocar >/dev/null 2>&1; "
                    "am unfreeze --sticky com.oplus.ocar:connect "
                    ">/dev/null 2>&1; "
                    "am unfreeze --sticky com.miui.carlink >/dev/null 2>&1; "
                    "am unfreeze --sticky com.n.ocarhost >/dev/null 2>&1; "
                    "for p in $(ps -A -o PID,NAME | "
                    "grep -E 'com\\.oplus\\.ocar($|:)|com\\.miui\\.carlink($|:)' | "
                    "awk '{print $1}'); do "
                    "cg=$(sed -n 's/^0:://p' /proc/$p/cgroup 2>/dev/null); "
                    "[ -n \"$cg\" ] && echo 0 > "
                    "/sys/fs/cgroup$cg/cgroup.freeze 2>/dev/null; "
                    "echo -1000 > /proc/$p/oom_score_adj 2>/dev/null; "
                    "done >/dev/null 2>&1");
                usleep(800000);
            }
        }).detach();
        inject_display_id = 0;
        const int cast_w = cfg.screen_width > 0 ? cfg.screen_width : 1024;
        const int cast_h = cfg.screen_height > 0 ? cfg.screen_height : 600;
        const int cast_dpi = car_ui_dpi_for(cast_w, cast_h);
        // OCar's own connect engine (com.oplus.ocar:connect) runs
        // ConnectionEngine$startProcessAliveChecker: when its connection state
        // stays INIT for 6 minutes it calls System.exit(0).  In CarLife the
        // engine reaches CONNECTED so this never fires; on the virtual-display
        // CarPlay path the state stays INIT, so exactly 6:00 after :connect
        // starts it exits -> the system tears down OCar's car display
        // (mirage_car_display_removed) -> map/music killed and the cast UI
        // destroyed -> video freezes (0 fps, only rare redraws).  The primary
        // fix is the LSPosed module (xposed/ocarhook.apk): it forces
        // ConnectionState.isCasting() to true for the alive-checker call site
        // so :connect never exits and the cast is never torn down.  This
        // watchdog stays as the fallback for devices without the module: watch
        // for the missing process and re-run OCar's cast-mode entry point so
        // the freeze self-heals as fast as possible.
        bool skip_ocar_watchdog = false;
        {
            FILE* csf = fopen(
                "/data/local/tmp/carplay/cast_source.conf", "r");
            if (csf != nullptr) {
                char cline[256];
                while (fgets(cline, sizeof(cline), csf) != nullptr) {
                    std::string l(cline);
                    while (!l.empty() &&
                           (l.back() == '\n' || l.back() == '\r' ||
                            l.back() == ' ' || l.back() == '\t')) {
                        l.pop_back();
                    }
                    if (l == "source=carwith" || l == "source=selfui") {
                        skip_ocar_watchdog = true;
                        break;
                    }
                }
                fclose(csf);
            }
        }
        if (!skip_ocar_watchdog) std::thread([this, cast_w, cast_h, cast_dpi]() {
            int missing = 0;
            bool seen_alive = false;
            int64_t last_relaunch = 0;
            while (running.load()) {
                sleep_ms(1500);
                if (!running.load() || !hardware_active.load()) break;
                // dumpsys (not ps) so the check also works when the daemon
                // runs as shell uid 2000, where /proc hides other uids' names.
                const int rc = system(
                    "dumpsys activity processes 2>/dev/null | "
                    "grep -q 'com.oplus.ocar:connect'");
                if (rc == 0) {
                    seen_alive = true;
                    missing = 0;
                    continue;
                }
                // Never fire before the engine has been seen at least once:
                // right after startup :connect takes a moment to spawn and a
                // premature relaunch would just bounce OCar's cast UI.
                if (!seen_alive) continue;
                // Relaunch on the first miss (a stale dumpsys is harmless:
                // OCar answers "Cast mode already running" and keeps casting),
                // so the black/home window after an engine exit is ~1.5s
                // instead of ~5s.
                ++missing;
                if (missing < 1) continue;
                const int64_t now = now_mono_ms();
                if (now - last_relaunch < 15000) continue;
                const int did = read_int_file(
                    "/data/local/tmp/carplay/ocar_cast_display_id");
                if (did <= 0) continue;
                last_relaunch = now;
                char call[1024];
                std::snprintf(call, sizeof(call),
                    "content call --uri "
                    "content://com.oplus.ocar.OCarEntryProvider "
                    "--method startOCarLauncher "
                    "--extra android.activity.launchDisplayId:i:%d "
                    "--extra com.oplus.ocar.screenWidthPx:i:%d "
                    "--extra com.oplus.ocar.screenHeightPx:i:%d "
                    "--extra com.oplus.ocar.screenDpi:i:%d "
                    "--extra com.oplus.ocar.screenZoomLevel:i:1",
                    did, cast_w, cast_h, cast_dpi);
                char cmd[1536];
                std::snprintf(cmd, sizeof(cmd),
                    "(if [ \"$(id -u)\" = 0 ]; then %s; "
                    "else /system/bin/su 0 -c '%s'; fi) >/dev/null 2>&1",
                    call, call);
                const int launch_rc = system(cmd);
                logf("ocar connect watchdog: :connect missing -> relaunch "
                     "display=%d rc=%d", did, launch_rc);
            }
        }).detach();
        // Resolution-based defaults tuned for sharp text and smooth UI
        // animation: full HD uses 60 fps / 12 Mbps, 720p+ uses 60 fps /
        // 10 Mbps, and smaller dashboards (e.g. 1024x600) use 60 fps /
        // 6 Mbps.  An optional override file lets WinPlay or low-bandwidth
        // receivers select e.g. fps=30 / bitrate=8000000 without rebuilding.
        const bool large_display = cast_w >= 1280 && cast_h >= 720;
        const bool full_hd = cast_w >= 1920 && cast_h >= 1080;
        int cast_fps = 60;
        int cast_bitrate = full_hd ? 12000000
                                   : (large_display ? 10000000 : 6000000);
        {
            FILE* pconf =
                fopen("/data/local/tmp/carplay/video_profile.conf", "r");
            if (pconf != nullptr) {
                char line[256];
                while (fgets(line, sizeof(line), pconf) != nullptr) {
                    char* s = line;
                    while (*s == ' ' || *s == '\t') ++s;
                    if (strncmp(s, "fps=", 4) == 0) {
                        const int v = atoi(s + 4);
                        if (v >= 24 && v <= 60) cast_fps = v;
                    } else if (strncmp(s, "bitrate=", 8) == 0) {
                        const int v = atoi(s + 8);
                        if (v >= 100000 && v <= 100000000) {
                            cast_bitrate = v;
                        }
                    }
                }
                fclose(pconf);
                logf("video profile override: fps=%d bitrate=%d",
                     cast_fps, cast_bitrate);
            }
        }
        active_cast_fps.store(cast_fps);
        std::string helper_cmd =
            "rm -f /data/local/tmp/carplay/ocar_cast_display_id "
            "/data/local/tmp/carplay/ocar_cast.pid "
            "/data/local/tmp/carplay/touch.port; "
            "touch /data/local/tmp/carplay/ocarhost.log 2>/dev/null; "
            "chown 2000:2000 /data/local/tmp/carplay/ocarhost.log 2>/dev/null; "
            "/system/bin/su 2000 -c '"
            "CLASSPATH=/data/local/tmp/carplay/ocarhost.dex "
            "/system/bin/app_process /system/bin "
            "com.n.ocarhost.OcarCastHost " +
            std::to_string(cast_w) + " " + std::to_string(cast_h) + " " +
            std::to_string(cast_dpi) + " " + std::to_string(cast_bitrate) +
            " " + std::to_string(cast_fps) +
            "' 2>>/data/local/tmp/carplay/ocarhost.log";
        FILE* p = popen(helper_cmd.c_str(), "r");
        if (p == nullptr) {
            hw_failed.store(true);
            logf("ocar cast host popen failed -> using fallback video");
            return;
        }
        int pfd = fileno(p);
        if (pfd >= 0) {
            int flags = fcntl(pfd, F_GETFL, 0);
            if (flags >= 0) fcntl(pfd, F_SETFL, flags | O_NONBLOCK);
        }
        hardware_active.store(true);
        logf("ocar cast host pipe started (virtual display %dx%d dpi=%d "
             "fps=%d bitrate=%d)",
             cast_w, cast_h, cast_dpi, cast_fps, cast_bitrate);
        std::vector<uint8_t> accum;
        bool hw_framing_detected = false;
        bool hw_framed_ocf1 = false;
        std::vector<uint8_t> hw_sps;
        std::vector<uint8_t> hw_pps;
        std::vector<uint8_t> hw_idr;
        uint64_t hw_last_nal_hash = 0;
        size_t hw_last_nal_size = 0;
        auto fnv1a64 = [](const std::vector<uint8_t>& data) -> uint64_t {
            uint64_t h = 0xcbf29ce484222325ULL;
            for (uint8_t b : data) {
                h ^= static_cast<uint64_t>(b);
                h *= 1099511628211ULL;
            }
            return h;
        };
        auto split_annexb_nals =
            [](const std::vector<uint8_t>& data) {
                std::vector<std::vector<uint8_t>> out;
                size_t start = 0;
                bool have = false;
                for (size_t i = 0; i + 2 < data.size(); ++i) {
                    size_t sl = 0;
                    if (i + 3 < data.size() && data[i] == 0 &&
                        data[i + 1] == 0 && data[i + 2] == 0 &&
                        data[i + 3] == 1) {
                        sl = 4;
                    } else if (data[i] == 0 && data[i + 1] == 0 &&
                               data[i + 2] == 1) {
                        sl = 3;
                    }
                    if (sl == 0) continue;
                    if (have && i > start) {
                        out.emplace_back(data.begin() +
                                             static_cast<ptrdiff_t>(start),
                                         data.begin() +
                                             static_cast<ptrdiff_t>(i));
                    }
                    start = i;
                    have = true;
                    i += sl - 1;
                }
                if (have && start < data.size()) {
                    out.emplace_back(data.begin() +
                                         static_cast<ptrdiff_t>(start),
                                     data.end());
                }
                return out;
            };
        uint64_t hw_dup_skips = 0;
        int64_t hw_last_idr_ms = 0;
        int64_t hw_last_send_ms = 0;
        int hw_idr_repeats = 0;
        bool hw_config_done = false;
        bool hw_config_failed = false;
        bool hw_cfg_dirty = false;
        uint8_t buf[65536];
        long long hw_bytes = 0;
        int hw_nals = 0;
        int64_t hw_last_status = now_mono_ms();
        while (running.load() && !hw_config_failed) {
            ssize_t n = (pfd >= 0) ? read(pfd, buf, sizeof(buf)) : -1;
            if (n > 0) {
                if (hw_bytes == 0) {
                    logf("hardware screenrecord: first %zd bytes read", n);
                }
                hw_bytes += n;
                accum.insert(accum.end(), buf, buf + n);
                if (!hw_framing_detected && accum.size() >= 4) {
                    hw_framing_detected = true;
                    if (accum[0] == 'O' && accum[1] == 'C' &&
                        accum[2] == 'F' && accum[3] == '1') {
                        hw_framed_ocf1 = true;
                        logf("hardware video: OCF1 framed AU mode enabled");
                    }
                }
                if (hw_framed_ocf1) {
                    while (accum.size() >= 8) {
                        if (!(accum[0] == 'O' && accum[1] == 'C' &&
                              accum[2] == 'F' && accum[3] == '1')) {
                            static const uint8_t kMagic[4] = {'O', 'C', 'F',
                                                               '1'};
                            auto mit = std::search(accum.begin(), accum.end(),
                                                   kMagic, kMagic + 4);
                            if (mit == accum.end()) {
                                if (accum.size() > 3) {
                                    accum.erase(accum.begin(),
                                                accum.end() - 3);
                                }
                                break;
                            }
                            accum.erase(accum.begin(), mit);
                            if (accum.size() < 8) break;
                        }
                        const uint32_t frame_len =
                            (static_cast<uint32_t>(accum[4]) << 24) |
                            (static_cast<uint32_t>(accum[5]) << 16) |
                            (static_cast<uint32_t>(accum[6]) << 8) |
                            static_cast<uint32_t>(accum[7]);
                        if (frame_len == 0 ||
                            frame_len > 8u * 1024u * 1024u) {
                            accum.erase(accum.begin());
                            continue;
                        }
                        if (accum.size() <
                            8u + static_cast<size_t>(frame_len)) {
                            break;
                        }
                        std::vector<uint8_t> au(
                            accum.begin() + 8,
                            accum.begin() + 8 +
                                static_cast<ptrdiff_t>(frame_len));
                        accum.erase(
                            accum.begin(),
                            accum.begin() + 8 +
                                static_cast<ptrdiff_t>(frame_len));
                        bool au_has_sps = false;
                        bool au_has_pps = false;
                        bool au_has_idr = false;
                        bool au_has_vcl = false;
                        for (const auto& nal : split_annexb_nals(au)) {
                            size_t hp = 0;
                            while (hp < nal.size() && nal[hp] == 0) ++hp;
                            if (hp < nal.size() && nal[hp] == 1) ++hp;
                            int nt = hp < nal.size() ? (nal[hp] & 0x1f) : 0;
                            if (nt == 7) {
                                au_has_sps = true;
                                if (hw_config_done && hw_sps != nal) {
                                    hw_cfg_dirty = true;
                                    logf("hardware video: SPS changed -> "
                                         "VideoConfig pending resend (%zuB)",
                                         nal.size());
                                }
                                hw_sps = nal;
                            } else if (nt == 8) {
                                au_has_pps = true;
                                if (hw_config_done && hw_pps != nal) {
                                    hw_cfg_dirty = true;
                                    logf("hardware video: PPS changed -> "
                                         "VideoConfig pending resend (%zuB)",
                                         nal.size());
                                }
                                hw_pps = nal;
                            } else if (nt >= 1 && nt <= 5) {
                                au_has_vcl = true;
                                if (nt == 5) au_has_idr = true;
                            }
                        }
                        if (!hw_config_done && !hw_config_failed) {
                            if (!hw_sps.empty() && !hw_pps.empty()) {
                                    std::vector<uint8_t> cfg_annexb;
                                    cfg_annexb.insert(cfg_annexb.end(),
                                                      hw_sps.begin(),
                                                      hw_sps.end());
                                    cfg_annexb.insert(cfg_annexb.end(),
                                                      hw_pps.begin(),
                                                      hw_pps.end());
                                    auto config =
                                        build_config_packet(cfg_annexb);
                                    // Flush any fallback/P frames from the old
                                    // config before sending the real avcC; the
                                    // next valid IDR clears the skip state.
                                    clear_video_queue(false);
                                    int cfd = -1;
                                    {
                                        std::lock_guard<std::mutex> lk(data_mu);
                                        cfd = data_fd;
                                    }
                                    bool cok = false;
                                    if (cfd >= 0) {
                                        std::lock_guard<std::mutex> tx_lk(
                                            data_tx_mu);
                                        cok = send_all_timeout(cfd,
                                                               config.data(),
                                                               config.size(),
                                                               2000);
                                    }
                                    if (cok) {
                                        hw_config_done = true;
                                        hw_config_sent.store(true);
                                        logf("hardware video: VideoConfig sent "
                                             "(%zu bytes, SPS %zu PPS %zu "
                                             "profile=0x%02x level=0x%02x)",
                                             config.size(), hw_sps.size(),
                                             hw_pps.size(),
                                             hw_sps.size() > 5 ? hw_sps[5] : 0,
                                             hw_sps.size() > 7 ? hw_sps[7] : 0);
                                    } else {
                                        hw_config_failed = true;
                                        logf("hardware video: VideoConfig send "
                                             "failed (errno=%d %s)",
                                             errno, strerror(errno));
                                    }
                            } else if (au_has_vcl) {
                                hw_config_failed = true;
                                logf("hardware video: first VCL before "
                                     "SPS/PPS (sps=%zu pps=%zu)",
                                     hw_sps.size(), hw_pps.size());
                            }
                        }
                        if (hw_config_done && hw_cfg_dirty) {
                            hw_cfg_dirty = false;
                            if (!hw_sps.empty() && !hw_pps.empty()) {
                                    std::vector<uint8_t> cfg_annexb;
                                    cfg_annexb.insert(cfg_annexb.end(),
                                                      hw_sps.begin(),
                                                      hw_sps.end());
                                    cfg_annexb.insert(cfg_annexb.end(),
                                                      hw_pps.begin(),
                                                      hw_pps.end());
                                    auto config =
                                        build_config_packet(cfg_annexb);
                                    // Drop queued frames that belong to the
                                    // old SPS/PPS/profile before swapping.
                                    clear_video_queue(false);
                                    int cfd = -1;
                                    {
                                        std::lock_guard<std::mutex> lk(data_mu);
                                        cfd = data_fd;
                                    }
                                    bool cok = false;
                                    if (cfd >= 0) {
                                        std::lock_guard<std::mutex> tx_lk(
                                            data_tx_mu);
                                        cok = send_all_timeout(cfd,
                                                               config.data(),
                                                               config.size(),
                                                               2000);
                                    }
                                    if (cok) {
                                        hw_config_done = true;
                                        hw_config_sent.store(true);
                                        hw_last_nal_hash = 0;
                                        hw_last_nal_size = 0;
                                        logf("hardware video: VideoConfig "
                                             "re-sent after SPS/PPS change "
                                             "(%zu bytes, SPS %zu PPS %zu "
                                             "profile=0x%02x level=0x%02x)",
                                             config.size(), hw_sps.size(),
                                             hw_pps.size(),
                                             hw_sps.size() > 5 ? hw_sps[5] : 0,
                                             hw_sps.size() > 7 ? hw_sps[7] : 0);
                                    } else {
                                        hw_config_failed = true;
                                        data_stream_lost.store(true);
                                        logf("hardware video: VideoConfig "
                                             "resend failed (errno=%d %s) -> "
                                             "stream lost", errno,
                                             strerror(errno));
                                    }
                            }
                        }
                        if (hw_config_done && au_has_vcl) {
                            std::vector<uint8_t> send_au;
                            if (au_has_idr &&
                                !(au_has_sps && au_has_pps)) {
                                send_au.reserve(hw_sps.size() +
                                                hw_pps.size() + au.size());
                                if (!au_has_sps) {
                                    send_au.insert(send_au.end(),
                                                   hw_sps.begin(),
                                                   hw_sps.end());
                                }
                                if (!au_has_pps) {
                                    send_au.insert(send_au.end(),
                                                   hw_pps.begin(),
                                                   hw_pps.end());
                                }
                                send_au.insert(send_au.end(), au.begin(),
                                               au.end());
                            } else {
                                send_au = au;
                            }
                            if (au_has_idr) {
                                hw_idr = au;
                                hw_last_idr_ms = now_mono_ms();
                                hw_idr_repeats = 0;
                            }
                            const uint64_t send_hash = fnv1a64(send_au);
                            const size_t send_size = send_au.size();
                            bool ok = true;
                            const bool duplicate =
                                hw_last_nal_size != 0 &&
                                hw_last_nal_size == send_size &&
                                hw_last_nal_hash == send_hash;
                            if (duplicate) {
                                ++hw_dup_skips;
                                if (hw_dup_skips <= 3) {
                                    logf("hardware screenrecord: skipped "
                                         "identical repeated frame #%llu "
                                         "(%zu bytes)",
                                         static_cast<unsigned long long>(
                                             hw_dup_skips),
                                         send_size);
                                }
                            } else {
                                hw_last_nal_hash = send_hash;
                                hw_last_nal_size = send_size;
                                ok = send_video_annexb(send_au, now_mono_ns());
                                if (ok) hw_last_send_ms = now_mono_ms();
                            }
                            ++hw_nals;
                            if (!duplicate && hw_nals <= 3) {
                                logf("hardware screenrecord: nal #%d %s "
                                     "(%zu bytes, type=%d, sent=%zu, "
                                     "read total=%lld)",
                                     hw_nals, ok ? "sent" : "send-failed",
                                     au.size(), au_has_idr ? 5 : 1,
                                     send_au.size(), hw_bytes);
                            }
                            if (!ok) hw_config_failed = true;
                        }
                    }
                } else {
                // Send complete NAL units delimited by the next start code.
                size_t search = 0;
                size_t last_start = 0;
                bool have_last = false;
                for (size_t i = 0; i + 3 < accum.size(); ++i) {
                    size_t sl = 0;
                    if (accum[i] == 0 && accum[i + 1] == 0 &&
                        accum[i + 2] == 0 && accum[i + 3] == 1) {
                        sl = 4;
                    } else if (accum[i] == 0 && accum[i + 1] == 0 &&
                               accum[i + 2] == 1) {
                        sl = 3;
                    }
                    if (sl == 0) continue;
                    if (i < search) continue;
                    if (have_last && i > last_start) {
                        std::vector<uint8_t> nal(
                            accum.begin() + static_cast<ptrdiff_t>(last_start),
                            accum.begin() + static_cast<ptrdiff_t>(i));
                        // NAL header byte after the start code (3 or 4 bytes).
                        size_t hp = 0;
                        while (hp < nal.size() && nal[hp] == 0) ++hp;
                        if (hp < nal.size() && nal[hp] == 1) ++hp;
                        int nt = hp < nal.size() ? (nal[hp] & 0x1f) : 0;
                        if (nt == 7) {
                            if (hw_config_done && hw_sps != nal) {
                                hw_cfg_dirty = true;
                                logf("hardware video: SPS changed -> VideoConfig "
                                     "pending resend (%zuB)", nal.size());
                            }
                            hw_sps = nal;
                        } else if (nt == 8) {
                            if (hw_config_done && hw_pps != nal) {
                                hw_cfg_dirty = true;
                                logf("hardware video: PPS changed -> VideoConfig "
                                     "pending resend (%zuB)", nal.size());
                            }
                            hw_pps = nal;
                        } else {
                            // Build VideoConfig from the real screenrecord
                            // SPS/PPS once, before the first VCL NAL.  The
                            // fallback stream is Baseline 3.1 while the phone
                            // encoder is High 4.0; using the fallback avcC
                            // for real frames leaves the head unit decoder
                            // unable to decode (black screen).
                            if (!hw_config_done && !hw_config_failed) {
                                if (hw_sps.empty() || hw_pps.empty()) {
                                    hw_config_failed = true;
                                    logf("hardware video: first VCL before "
                                         "SPS/PPS (sps=%zu pps=%zu)",
                                         hw_sps.size(), hw_pps.size());
                                } else {
                                    std::vector<uint8_t> cfg_annexb;
                                    cfg_annexb.insert(cfg_annexb.end(),
                                                      hw_sps.begin(),
                                                      hw_sps.end());
                                    cfg_annexb.insert(cfg_annexb.end(),
                                                      hw_pps.begin(),
                                                      hw_pps.end());
                                    auto config =
                                        build_config_packet(cfg_annexb);
                                    // Flush any fallback/P frames from the old
                                    // config before sending the real avcC; the
                                    // next valid IDR clears the skip state.
                                    clear_video_queue(false);
                                    int cfd = -1;
                                    {
                                        std::lock_guard<std::mutex> lk(data_mu);
                                        cfd = data_fd;
                                    }
                                    bool cok = false;
                                    if (cfd >= 0) {
                                        std::lock_guard<std::mutex> tx_lk(
                                            data_tx_mu);
                                        cok = send_all_timeout(cfd,
                                                               config.data(),
                                                               config.size(),
                                                               2000);
                                    }
                                    if (cok) {
                                        hw_config_done = true;
                                        hw_config_sent.store(true);
                                        logf("hardware video: VideoConfig sent "
                                             "(%zu bytes, SPS %zu PPS %zu "
                                             "profile=0x%02x level=0x%02x)",
                                             config.size(), hw_sps.size(),
                                             hw_pps.size(),
                                             hw_sps.size() > 5 ? hw_sps[5] : 0,
                                             hw_sps.size() > 7 ? hw_sps[7] : 0);
                                    } else {
                                        hw_config_failed = true;
                                        logf("hardware video: VideoConfig send "
                                             "failed (errno=%d %s)",
                                             errno, strerror(errno));
                                    }
                                }
                            }
                            if (hw_config_done && hw_cfg_dirty) {
                                hw_cfg_dirty = false;
                                if (!hw_sps.empty() && !hw_pps.empty()) {
                                    std::vector<uint8_t> cfg_annexb;
                                    cfg_annexb.insert(cfg_annexb.end(),
                                                      hw_sps.begin(),
                                                      hw_sps.end());
                                    cfg_annexb.insert(cfg_annexb.end(),
                                                      hw_pps.begin(),
                                                      hw_pps.end());
                                    auto config =
                                        build_config_packet(cfg_annexb);
                                    // Drop queued frames that belong to the
                                    // old SPS/PPS/profile before swapping.
                                    clear_video_queue(false);
                                    int cfd = -1;
                                    {
                                        std::lock_guard<std::mutex> lk(data_mu);
                                        cfd = data_fd;
                                    }
                                    bool cok = false;
                                    if (cfd >= 0) {
                                        std::lock_guard<std::mutex> tx_lk(
                                            data_tx_mu);
                                        cok = send_all_timeout(cfd,
                                                               config.data(),
                                                               config.size(),
                                                               2000);
                                    }
                                    if (cok) {
                                        hw_config_done = true;
                                        hw_config_sent.store(true);
                                        hw_last_nal_hash = 0;
                                        hw_last_nal_size = 0;
                                        logf("hardware video: VideoConfig "
                                             "re-sent after SPS/PPS change "
                                             "(%zu bytes, SPS %zu PPS %zu "
                                             "profile=0x%02x level=0x%02x)",
                                             config.size(), hw_sps.size(),
                                             hw_pps.size(),
                                             hw_sps.size() > 5 ? hw_sps[5] : 0,
                                             hw_sps.size() > 7 ? hw_sps[7] : 0);
                                    } else {
                                        hw_config_failed = true;
                                        data_stream_lost.store(true);
                                        logf("hardware video: VideoConfig "
                                             "resend failed (errno=%d %s) -> "
                                             "stream lost", errno,
                                             strerror(errno));
                                    }
                                }
                            }
                            if (hw_config_done) {
                                std::vector<uint8_t> send_nal = nal;
                                if (nt == 5) {
                                    // Keep the last IDR; also prepend SPS/PPS
                                    // in-band for decoders that expect them.
                                    hw_idr = nal;
                                    hw_last_idr_ms = now_mono_ms();
                                    hw_idr_repeats = 0;
                                    send_nal.clear();
                                    send_nal.insert(send_nal.end(),
                                                    hw_sps.begin(),
                                                    hw_sps.end());
                                    send_nal.insert(send_nal.end(),
                                                    hw_pps.begin(),
                                                    hw_pps.end());
                                    send_nal.insert(send_nal.end(), nal.begin(),
                                                    nal.end());
                                }
                                const uint64_t send_hash = fnv1a64(send_nal);
                                const size_t send_size = send_nal.size();
                                bool ok = true;
                                const bool duplicate =
                                    hw_last_nal_size != 0 &&
                                    hw_last_nal_size == send_size &&
                                    hw_last_nal_hash == send_hash;
                                if (duplicate) {
                                    // KEY_REPEAT_PREVIOUS_FRAME_AFTER repeats
                                    // the last encoded buffer verbatim.  It
                                    // must not be re-encrypted/re-sent as a
                                    // fresh IDR (huge bandwidth bursts and
                                    // WinPlay decoder backpressure).
                                    ++hw_dup_skips;
                                    if (hw_dup_skips <= 3) {
                                        logf("hardware screenrecord: skipped "
                                             "identical repeated frame #%llu "
                                             "(%zu bytes)",
                                             static_cast<unsigned long long>(
                                                 hw_dup_skips),
                                             send_size);
                                    }
                                } else {
                                    hw_last_nal_hash = send_hash;
                                    hw_last_nal_size = send_size;
                                    ok = send_video_annexb(send_nal,
                                                           now_mono_ns());
                                    if (ok) hw_last_send_ms = now_mono_ms();
                                }
                                ++hw_nals;
                                if (!duplicate && hw_nals <= 3) {
                                    logf("hardware screenrecord: nal #%d %s "
                                         "(%zu bytes, type=%d, sent=%zu, "
                                         "read total=%lld)",
                                         hw_nals, ok ? "sent" : "send-failed",
                                         nal.size(), nt, send_nal.size(),
                                         hw_bytes);
                                }
                                if (!ok) hw_config_failed = true;
                            }
                        }
                    }
                    last_start = i;
                    have_last = true;
                    i += sl - 1;
                }
                if (have_last && last_start > 0) {
                    accum.erase(accum.begin(),
                                accum.begin() +
                                    static_cast<ptrdiff_t>(last_start));
                }
                if (accum.size() > 1024 * 1024) accum.clear();
                }
                const int64_t hw_now = now_mono_ms();
                if (hw_now - hw_last_status >= 2000) {
                    hw_last_status = hw_now;
                    logf("hardware video: read=%lld accum=%zu nal=%d sps=%zu "
                         "pps=%zu cfg=%d failed=%d dups=%llu",
                         hw_bytes, accum.size(), hw_nals, hw_sps.size(),
                         hw_pps.size(), hw_config_done ? 1 : 0,
                         hw_config_failed ? 1 : 0,
                         static_cast<unsigned long long>(hw_dup_skips));
                }
            } else if (n == 0) {
                break;
            } else {
                if (errno != EAGAIN && errno != EWOULDBLOCK &&
                    errno != EINTR) {
                    break;
                }
                if (pfd >= 0) {
                    struct pollfd hw_pollfd;
                    hw_pollfd.fd = pfd;
                    hw_pollfd.events = POLLIN;
                    hw_pollfd.revents = 0;
                    (void)poll(&hw_pollfd, 1, 5);
                } else {
                    sleep_ms(2);
                }
            }
        }
        hardware_active.store(false);
        if (hw_config_failed) hw_failed.store(true);
        const int cast_pid = read_int_file(kCastPidFile);
        if (cast_pid > 1) kill(cast_pid, SIGTERM);
        (void)system("pkill -f com.n.ocarhost.OcarCastHost "
                     ">/dev/null 2>&1");
        pclose(p);
        close_touch_client();
        inject_display_id = 0;
        logf("ocar cast host pipe stopped (read=%lld nal=%d cfg=%d "
             "failed=%d)", hw_bytes, hw_nals, hw_config_done ? 1 : 0,
             hw_failed.load() ? 1 : 0);
    }
};

// fd-returning listener/socket helpers used by Impl::start and selftest.
namespace {
int create_tcp_listener_fd(uint16_t req_port, uint16_t& out_port) {
    int fd = socket(AF_INET6, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd >= 0) {
        int one = 1;
        int zero = 0;
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
        if (setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &zero, sizeof(zero)) !=
            0) {
            close(fd);
            fd = -1;
        }
    }
    if (fd >= 0) {
        struct sockaddr_in6 sin6;
        std::memset(&sin6, 0, sizeof(sin6));
        sin6.sin6_family = AF_INET6;
        sin6.sin6_addr = in6addr_any;
        sin6.sin6_port = htons(req_port);
        if (bind(fd, reinterpret_cast<struct sockaddr*>(&sin6),
                 sizeof(sin6)) == 0 &&
            listen(fd, 8) == 0) {
            socklen_t sl = sizeof(sin6);
            getsockname(fd, reinterpret_cast<struct sockaddr*>(&sin6), &sl);
            out_port = ntohs(sin6.sin6_port);
            return fd;
        }
        close(fd);
    }
    fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    int one = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in sin;
    std::memset(&sin, 0, sizeof(sin));
    sin.sin_family = AF_INET;
    sin.sin_addr.s_addr = htonl(INADDR_ANY);
    sin.sin_port = htons(req_port);
    if (bind(fd, reinterpret_cast<struct sockaddr*>(&sin), sizeof(sin)) != 0 ||
        listen(fd, 8) != 0) {
        close(fd);
        return -1;
    }
    socklen_t sl = sizeof(sin);
    getsockname(fd, reinterpret_cast<struct sockaddr*>(&sin), &sl);
    out_port = ntohs(sin.sin_port);
    return fd;
}

int create_udp_socket_fd(uint16_t req_port, uint16_t& out_port) {
    int fd = socket(AF_INET6, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd >= 0) {
        int one = 1;
        int zero = 0;
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
        if (setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &zero, sizeof(zero)) !=
            0) {
            close(fd);
            fd = -1;
        }
    }
    if (fd >= 0) {
        struct sockaddr_in6 sin6;
        std::memset(&sin6, 0, sizeof(sin6));
        sin6.sin6_family = AF_INET6;
        sin6.sin6_addr = in6addr_any;
        sin6.sin6_port = htons(req_port);
        if (bind(fd, reinterpret_cast<struct sockaddr*>(&sin6),
                 sizeof(sin6)) == 0) {
            socklen_t sl = sizeof(sin6);
            getsockname(fd, reinterpret_cast<struct sockaddr*>(&sin6), &sl);
            out_port = ntohs(sin6.sin6_port);
            return fd;
        }
        close(fd);
    }
    fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    int one = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in sin;
    std::memset(&sin, 0, sizeof(sin));
    sin.sin_family = AF_INET;
    sin.sin_addr.s_addr = htonl(INADDR_ANY);
    sin.sin_port = htons(req_port);
    if (bind(fd, reinterpret_cast<struct sockaddr*>(&sin), sizeof(sin)) != 0) {
        close(fd);
        return -1;
    }
    socklen_t sl = sizeof(sin);
    getsockname(fd, reinterpret_cast<struct sockaddr*>(&sin), &sl);
    out_port = ntohs(sin.sin_port);
    return fd;
}
}  // namespace

// Replace Impl::start body using fd-returning helpers.
bool AirPlayCarPlaySession::Impl::start() {
    if (running.exchange(true)) return true;
    mkdir(cfg.state_dir.c_str(), 0775);
    load_last_vehicle_profile();
    inject_slots.assign(16, TouchInjectSlot());
    last_hid_touch_down = false;
    inject_display_id = 0;
    unlink(kCastDisplayFile);
    unlink(kCastPidFile);
    audio_stop.store(false);
    audio_started_once = false;
    audio_sample_rate = 48000;
    audio_candidate_stream_type = 100;
    audio_candidate_aac = false;

    auto& native = cardeck_airplay_native();
    std::string libpath = cfg.library_path.empty()
                              ? std::string(default_airplay_library_path())
                              : cfg.library_path;
    if (!native.loaded() && !native.load(libpath)) {
        logf("native library unavailable (%s), using built-in primitives",
             native.last_error().c_str());
    } else {
        logf("native library loaded: %s", native.path().c_str());
    }
    if (!cfg.selftest_mode && !native.loaded()) {
        logf("native library unavailable; AirPlay control session will use "
             "the legacy plaintext RTSP fallback");
    }

    uint16_t cport = 0;
    ctrl_listen_fd = create_tcp_listener_fd(cfg.ctrl_port, cport);
    if (ctrl_listen_fd < 0) {
        logf("ctrl listener bind failed: %s", strerror(errno));
        running.store(false);
        return false;
    }
    local_ctrl_port.store(cport);

    uint16_t tport = 0;
    timing_fd = create_udp_socket_fd(cfg.timing_port, tport);
    if (timing_fd < 0) {
        logf("timing socket bind failed: %s", strerror(errno));
        close(ctrl_listen_fd);
        ctrl_listen_fd = -1;
        running.store(false);
        return false;
    }
    local_timing_port.store(tport);
    logf("services ready: ctrl_port=%u timing_port=%u", (unsigned)cport,
         (unsigned)tport);

    if (!cfg.target_host.empty()) {
        std::lock_guard<std::mutex> lk(target_mu);
        target_host = cfg.target_host;
        target_port = cfg.target_port;
    }

    ctrl_thread = std::thread([this] { ctrl_loop(); });
    stats_thread = std::thread([this] { stats_loop(); });
    data_sender_stop.store(false);
    data_sender_thread = std::thread([this] { data_sender_loop(); });
    timing_thread = std::thread([this] { timing_loop(); });
    if (cfg.enable_mdns && !cfg.selftest_mode) {
        mdns_thread = std::thread([this] { mdns_loop(); });
    }
    session_thread = std::thread([this] { session_loop(); });
    if (cfg.enable_screenrecord && !cfg.selftest_mode) {
        hardware_thread = std::thread([this] { hardware_loop(); });
    }
    return true;
}

void AirPlayCarPlaySession::Impl::stop() {
    bool was_running = running.exchange(false);
    (void)was_running;
    data_sender_stop.store(true);
    data_q_cv.notify_all();
    if (data_sender_thread.joinable()) data_sender_thread.join();
    clear_video_queue();
    if (ctrl_thread.joinable()) ctrl_thread.join();
    if (stats_thread.joinable()) stats_thread.join();
    if (timing_thread.joinable()) timing_thread.join();
    if (mdns_thread.joinable()) mdns_thread.join();
    if (session_thread.joinable()) session_thread.join();
    if (hardware_thread.joinable()) hardware_thread.join();
    if (ctrl_listen_fd >= 0) {
        close(ctrl_listen_fd);
        ctrl_listen_fd = -1;
    }
    if (timing_fd >= 0) {
        close(timing_fd);
        timing_fd = -1;
    }
    {
        std::lock_guard<std::mutex> lk(data_mu);
        if (data_fd >= 0) {
            close(data_fd);
            data_fd = -1;
        }
        if (rtsp_fd >= 0) {
            close(rtsp_fd);
            rtsp_fd = -1;
        }
    }
    if (inject_pipe != nullptr) {
        pclose(inject_pipe);
        inject_pipe = nullptr;
    }
    close_touch_client();
    const int64_t nh = native_handle.exchange(0);
    if (nh != 0) {
        auto& native = cardeck_airplay_native();
        if (native.loaded()) native.native_airplay_destroy(nh);
    }
}

// ---------------------------------------------------------------------------
// AirPlayCarPlaySession public API
// ---------------------------------------------------------------------------
AirPlayCarPlaySession::AirPlayCarPlaySession(AirPlaySessionConfig config)
    : impl_(new Impl()) {
    impl_->cfg = std::move(config);
}

AirPlayCarPlaySession::~AirPlayCarPlaySession() {
    if (impl_) impl_->stop();
}

bool AirPlayCarPlaySession::start() { return impl_->start(); }
void AirPlayCarPlaySession::stop() { impl_->stop(); }
bool AirPlayCarPlaySession::running() const { return impl_->running.load(); }
uint16_t AirPlayCarPlaySession::local_ctrl_port() const {
    return impl_->local_ctrl_port.load();
}
uint16_t AirPlayCarPlaySession::local_timing_port() const {
    return impl_->local_timing_port.load();
}
bool AirPlayCarPlaySession::ctrl_invite_received() const {
    return impl_->ctrl_invite.load();
}
bool AirPlayCarPlaySession::timing_exchanged() const {
    return impl_->timing_exchanged.load();
}
bool AirPlayCarPlaySession::rtsp_ready() const {
    return impl_->rtsp_ready.load();
}
bool AirPlayCarPlaySession::screen_stream_connected() const {
    return impl_->screen_connected.load();
}
int AirPlayCarPlaySession::frames_sent() const {
    return impl_->frames_sent.load();
}
int AirPlayCarPlaySession::keepalives_sent() const {
    return impl_->keepalives_sent.load();
}
int AirPlayCarPlaySession::feedbacks_sent() const {
    return impl_->feedbacks_sent.load();
}
std::string AirPlayCarPlaySession::last_ctrl_kind() const {
    std::lock_guard<std::mutex> lk(impl_->state_mu);
    return impl_->last_ctrl_kind;
}
std::string AirPlayCarPlaySession::last_hid_json() const {
    std::lock_guard<std::mutex> lk(impl_->state_mu);
    return impl_->last_hid_json;
}

bool AirPlayCarPlaySession::handle_hid_report(
    const std::vector<uint8_t>& descriptor, const std::vector<uint8_t>& report,
    std::string* json_out) {
    return impl_->handle_hid(descriptor, report, json_out);
}

void AirPlayCarPlaySession::handle_hid_report_raw(const uint8_t* descriptor,
                                                  size_t descriptor_len,
                                                  const uint8_t* report,
                                                  size_t report_len) {
    std::vector<uint8_t> d;
    std::vector<uint8_t> r;
    if (descriptor != nullptr && descriptor_len > 0) {
        d.assign(descriptor, descriptor + descriptor_len);
    }
    if (report != nullptr && report_len > 0) {
        r.assign(report, report + report_len);
    }
    impl_->handle_hid(d, r, nullptr);
}

// ---------------------------------------------------------------------------
// M3 loopback selftest
// ---------------------------------------------------------------------------
namespace {

const uint8_t kSelftestHidDescriptor[] = {
    0x05, 0x0D,                    // Usage Page (Digitizer)
    0x09, 0x04,                    // Usage (Touch Screen)
    0xA1, 0x01,                    // Collection (Application)
    0x09, 0x42,                    //   Usage (Tip Switch)
    0x15, 0x00,                    //   Logical Minimum (0)
    0x25, 0x01,                    //   Logical Maximum (1)
    0x75, 0x01,                    //   Report Size (1)
    0x95, 0x01,                    //   Report Count (1)
    0x81, 0x02,                    //   Input (Data,Var,Abs)
    0x75, 0x07,                    //   Report Size (7)
    0x95, 0x01,                    //   Report Count (1)
    0x81, 0x03,                    //   Input (Const,Var,Abs)
    0x05, 0x01,                    //   Usage Page (Generic Desktop)
    0x09, 0x30,                    //   Usage (X)
    0x15, 0x00,                    //   Logical Minimum (0)
    0x26, 0xFF, 0x7F,              //   Logical Maximum (32767)
    0x75, 0x10,                    //   Report Size (16)
    0x95, 0x01,                    //   Report Count (1)
    0x81, 0x02,                    //   Input (Data,Var,Abs)
    0x09, 0x31,                    //   Usage (Y)
    0x15, 0x00,                    //   Logical Minimum (0)
    0x26, 0xFF, 0x7F,              //   Logical Maximum (32767)
    0x75, 0x10,                    //   Report Size (16)
    0x95, 0x01,                    //   Report Count (1)
    0x81, 0x02,                    //   Input (Data,Var,Abs)
    0xC0                           // End Collection
};

std::vector<uint8_t> make_selftest_hid_report(bool down, uint16_t x,
                                              uint16_t y, uint8_t slot) {
    (void)slot;
    return {
        static_cast<uint8_t>(down ? 1 : 0),
        static_cast<uint8_t>(x & 0xFF),
        static_cast<uint8_t>((x >> 8) & 0xFF),
        static_cast<uint8_t>(y & 0xFF),
        static_cast<uint8_t>((y >> 8) & 0xFF)
    };
}

struct FakeCarServer {
    std::atomic<bool> stop{false};
    int rtsp_listen = -1;
    int data_listen = -1;
    uint16_t rtsp_port = 0;
    uint16_t data_port = 0;
    std::thread rtsp_thread;
    std::thread data_thread;
    std::atomic<bool> info_ok{false};
    std::atomic<bool> setup_110{false};
    std::atomic<bool> record_ok{false};
    std::atomic<bool> feedback_ok{false};
    std::atomic<bool> config_ok{false};
    std::atomic<bool> video_ok{false};
    std::atomic<bool> keepalive_ok{false};
    std::atomic<int> video_frames{0};

    bool start() {
        rtsp_listen = create_tcp_listener_fd(0, rtsp_port);
        if (rtsp_listen < 0) return false;
        data_listen = create_tcp_listener_fd(0, data_port);
        if (data_listen < 0) {
            close(rtsp_listen);
            rtsp_listen = -1;
            return false;
        }
        rtsp_thread = std::thread([this] { rtsp_loop(); });
        data_thread = std::thread([this] { data_loop(); });
        return true;
    }

    void shutdown() {
        stop.store(true);
        if (rtsp_thread.joinable()) rtsp_thread.join();
        if (data_thread.joinable()) data_thread.join();
        if (rtsp_listen >= 0) {
            close(rtsp_listen);
            rtsp_listen = -1;
        }
        if (data_listen >= 0) {
            close(data_listen);
            data_listen = -1;
        }
    }

    void rtsp_loop() {
        while (!stop.load()) {
            struct pollfd pfd;
            pfd.fd = rtsp_listen;
            pfd.events = POLLIN;
            pfd.revents = 0;
            int pr = poll(&pfd, 1, 80);
            if (pr <= 0) continue;
            if ((pfd.revents & POLLIN) == 0) continue;
            int conn = accept(rtsp_listen, nullptr, nullptr);
            if (conn < 0) continue;
            handle_rtsp_conn(conn);
            close(conn);
        }
    }

    void handle_rtsp_conn(int conn) {
        while (!stop.load()) {
            std::string req;
            bool got = false;
            int64_t deadline = now_mono_ms() + 500;
            while (!stop.load() && now_mono_ms() < deadline) {
                uint8_t buf[2048];
                ssize_t n = recv_some_timeout(conn, buf, sizeof(buf), 80);
                if (n > 0) {
                    req.append(reinterpret_cast<const char*>(buf),
                               static_cast<size_t>(n));
                    if (req.find("\r\n\r\n") != std::string::npos) {
                        got = true;
                        break;
                    }
                } else if (n == 0) {
                    return;
                }
            }
            if (!got) return;
            std::string lower = to_lower_copy(req);
            std::string cseq = extract_int_field(req, "CSeq");
            if (cseq.empty()) cseq = "1";
            std::string resp;
            char hdr[512];
            if (lower.find("get /info") != std::string::npos) {
                info_ok.store(true);
                std::snprintf(hdr, sizeof(hdr),
                              "RTSP/1.0 200 OK\r\nCSeq: %s\r\n"
                              "Content-Type: application/x-apple-binary-plist"
                              "\r\nContent-Length: 0\r\n\r\n",
                              cseq.c_str());
                resp = hdr;
            } else if (lower.find("setup ") != std::string::npos ||
                       lower.find("setup\t") != std::string::npos) {
                if (lower.find("110") != std::string::npos) {
                    setup_110.store(true);
                }
                std::string timing = extract_int_field(req, "timing_port");
                if (timing.empty()) timing = "0";
                std::snprintf(
                    hdr, sizeof(hdr),
                    "RTSP/1.0 200 OK\r\nCSeq: %s\r\nSession: 12345678\r\n"
                    "Transport: RTP/PTCP/UDP;unicast;mode=record;"
                    "timing_port=%s;dataPort=%u;eventPort=0\r\n\r\n",
                    cseq.c_str(), timing.c_str(),
                    static_cast<unsigned>(data_port));
                resp = hdr;
            } else if (lower.find("record ") != std::string::npos) {
                record_ok.store(true);
                std::snprintf(hdr, sizeof(hdr),
                              "RTSP/1.0 200 OK\r\nCSeq: %s\r\n"
                              "Session: 12345678\r\n\r\n",
                              cseq.c_str());
                resp = hdr;
            } else if (lower.find("post /feedback") != std::string::npos) {
                feedback_ok.store(true);
                std::snprintf(hdr, sizeof(hdr),
                              "RTSP/1.0 200 OK\r\nCSeq: %s\r\n"
                              "Session: 12345678\r\nContent-Length: 0\r\n\r\n",
                              cseq.c_str());
                resp = hdr;
            } else if (lower.find("teardown") != std::string::npos) {
                std::snprintf(hdr, sizeof(hdr),
                              "RTSP/1.0 200 OK\r\nCSeq: %s\r\n\r\n",
                              cseq.c_str());
                resp = hdr;
            } else {
                std::snprintf(hdr, sizeof(hdr),
                              "RTSP/1.0 200 OK\r\nCSeq: %s\r\n"
                              "Content-Length: 0\r\n\r\n",
                              cseq.c_str());
                resp = hdr;
            }
            if (!send_all_str(conn, resp, 1000)) return;
        }
    }

    void data_loop() {
        while (!stop.load()) {
            struct pollfd pfd;
            pfd.fd = data_listen;
            pfd.events = POLLIN;
            pfd.revents = 0;
            int pr = poll(&pfd, 1, 80);
            if (pr <= 0) continue;
            if ((pfd.revents & POLLIN) == 0) continue;
            int conn = accept(data_listen, nullptr, nullptr);
            if (conn < 0) continue;
            handle_data_conn(conn);
            close(conn);
        }
    }

    bool read_exact(int fd, uint8_t* out, size_t len) {
        size_t done = 0;
        while (!stop.load() && done < len) {
            ssize_t n = recv_some_timeout(fd, out + done, len - done, 80);
            if (n > 0) {
                done += static_cast<size_t>(n);
            } else if (n == 0) {
                return false;
            }
        }
        return done == len;
    }

    void handle_data_conn(int conn) {
        while (!stop.load()) {
            uint8_t hdr[128];
            if (!read_exact(conn, hdr, sizeof(hdr))) return;
            uint32_t body_len = static_cast<uint32_t>(hdr[0]) |
                                (static_cast<uint32_t>(hdr[1]) << 8) |
                                (static_cast<uint32_t>(hdr[2]) << 16) |
                                (static_cast<uint32_t>(hdr[3]) << 24);
            uint8_t opcode = hdr[4];
            if (body_len > 4 * 1024 * 1024) return;
            std::vector<uint8_t> body(body_len, 0);
            if (body_len > 0 && !read_exact(conn, body.data(), body_len)) {
                return;
            }
            if (opcode == 1 && body_len >= 7 && body[0] == 1) {
                config_ok.store(true);
            } else if (opcode == 0 && body_len >= 4) {
                uint32_t nal_len = (static_cast<uint32_t>(body[0]) << 24) |
                                   (static_cast<uint32_t>(body[1]) << 16) |
                                   (static_cast<uint32_t>(body[2]) << 8) |
                                   static_cast<uint32_t>(body[3]);
                if (nal_len > 0 && nal_len <= body_len - 4) {
                    video_ok.store(true);
                    video_frames.fetch_add(1);
                }
            } else if (opcode == 2 && body_len == 0) {
                keepalive_ok.store(true);
            }
        }
    }
};

}  // namespace

int run_airplay_m3_selftest() {
    printf("[M3] ========== AIRPLAY/VIDEO SELFTEST BEGIN ==========\n");
    fflush(stdout);
    bool ok = true;
    auto fail = [&ok](const char* what) {
        printf("[M3] CHECK FAILED: %s\n", what);
        fflush(stdout);
        ok = false;
    };

    auto& native = cardeck_airplay_native();
    std::string libpath = default_airplay_library_path();
    if (!native.load(libpath)) {
        printf("[M3] native library unavailable (%s); built-in fallbacks "
               "will be verified\n",
               native.last_error().c_str());
        fflush(stdout);
    } else {
        printf("[M3] native library loaded: %s\n", libpath.c_str());
        fflush(stdout);
    }

    // 1) FakeJniEnv bridge checks.
    std::string version;
    std::string hello;
    if (native.loaded()) {
        if (!native.native_version(version) || version.empty()) {
            fail("nativeVersion");
        } else {
            printf("[M3] nativeVersion = %s\n", version.c_str());
        }
        if (!native.native_hello(hello) || hello.empty()) {
            fail("nativeHello");
        } else {
            printf("[M3] nativeHello = %s\n", hello.c_str());
        }
    } else {
        version = "cardeck-airplay-builtin";
        hello = "builtin";
    }

    auto sps_pps = airplay_fallback_sps_pps_annexb();
    auto idr = airplay_fallback_idr_annexb();
    std::vector<uint8_t> annexb = sps_pps;
    annexb.insert(annexb.end(), idr.begin(), idr.end());

    std::vector<uint8_t> avcc;
    bool avcc_native = false;
    if (native.loaded()) {
        avcc_native = native.native_media_avcc(annexb, avcc);
        if (!avcc_native || avcc.size() < 7 || avcc[0] != 0x01) {
            fail("nativeMediaAvcC");
            avcc = airplay_builtin_avcc(annexb);
        }
    } else {
        avcc = airplay_builtin_avcc(annexb);
        if (avcc.size() < 7 || avcc[0] != 0x01) fail("builtin avcC");
    }
    printf("[M3] avcC = %zu bytes (%s)\n", avcc.size(),
           avcc_native ? "native" : "builtin");
    fflush(stdout);

    std::vector<uint8_t> packed;
    bool pack_native = false;
    if (native.loaded()) {
        pack_native = native.native_media_pack_nals(annexb, packed);
        if (!pack_native || packed.size() < 4) {
            fail("nativeMediaPackNals");
            packed = airplay_builtin_pack_nals(annexb);
        }
    } else {
        packed = airplay_builtin_pack_nals(annexb);
        if (packed.size() < 4) fail("builtin packNals");
    }
    printf("[M3] packed NALs = %zu bytes (%s)\n", packed.size(),
           pack_native ? "native" : "builtin");
    fflush(stdout);

    std::vector<uint8_t> keepalive;
    bool keep_native = false;
    if (native.loaded()) {
        keep_native = native.native_screen_keep_alive_frame(keepalive);
        if (!keep_native || keepalive.size() != 128 || keepalive[4] != 2) {
            fail("nativeAirplayScreenKeepAliveFrame");
            keepalive = airplay_build_keepalive_frame();
        }
    } else {
        keepalive = airplay_build_keepalive_frame();
        if (keepalive.size() != 128 || keepalive[4] != 2) {
            fail("builtin keepalive");
        }
    }
    printf("[M3] keepalive frame = %zu bytes opcode=%u (%s)\n",
           keepalive.size(), keepalive.size() > 4 ? keepalive[4] : 0,
           keep_native ? "native" : "builtin");
    fflush(stdout);

    const std::string ctrl_req =
        "GET /ctrl-int/1/connect HTTP/1.1\r\n"
        "Host: 127.0.0.1\r\n"
        "Connection: close\r\n\r\n";
    std::vector<uint8_t> ctrl_req_bytes(ctrl_req.begin(), ctrl_req.end());
    std::string ctrl_kind;
    if (native.loaded()) {
        if (!native.native_ctrl_kind(ctrl_req_bytes, ctrl_kind) ||
            ctrl_kind.empty()) {
            fail("nativeAirplayCtrlKind");
            ctrl_kind = builtin_ctrl_kind(ctrl_req);
        }
    } else {
        ctrl_kind = builtin_ctrl_kind(ctrl_req);
    }
    printf("[M3] ctrl kind = %s\n", ctrl_kind.c_str());
    fflush(stdout);

    std::vector<uint8_t> ctrl_resp;
    if (native.loaded()) {
        if (!native.native_ctrl_respond(ctrl_req_bytes, ctrl_resp) ||
            ctrl_resp.empty()) {
            fail("nativeAirplayCtrlRespond");
            std::string r = builtin_ctrl_response(ctrl_req);
            ctrl_resp.assign(r.begin(), r.end());
        }
    } else {
        std::string r = builtin_ctrl_response(ctrl_req);
        ctrl_resp.assign(r.begin(), r.end());
    }
    if (ctrl_resp.empty()) fail("ctrl response empty");
    printf("[M3] ctrl response = %zu bytes\n", ctrl_resp.size());
    fflush(stdout);

    std::vector<uint8_t> ntp_req(32, 0);
    ntp_req[0] = 0x23;
    for (int i = 0; i < 8; ++i) {
        ntp_req[24 + i] = static_cast<uint8_t>(0x11 * (i + 1));
    }
    std::vector<uint8_t> ntp_req48(48, 0);
    ntp_req48[0] = 0x23;
    for (int i = 0; i < 8; ++i) {
        ntp_req48[40 + i] = static_cast<uint8_t>(0x11 * (i + 1));
    }
    std::vector<uint8_t> ntp_resp;
    bool timing_native = false;
    if (native.loaded()) {
        timing_native = native.native_timing_respond(
            ntp_req, now_mono_ns(), now_mono_ns(),
            static_cast<int32_t>(time(nullptr)), ntp_resp);
        if (!timing_native || ntp_resp.size() < 32) {
            ntp_resp.clear();
            timing_native = native.native_timing_respond(
                ntp_req48, now_mono_ns(), now_mono_ns(),
                static_cast<int32_t>(time(nullptr)), ntp_resp);
        }
        if (!timing_native || ntp_resp.size() < 32) {
            fail("nativeAirplayTimingRespond");
            ntp_resp = airplay_build_ntp_response(ntp_req);
        }
    } else {
        ntp_resp = airplay_build_ntp_response(ntp_req);
        if (ntp_resp.size() < 32) fail("builtin timing response");
    }
    printf("[M3] timing response = %zu bytes (%s)\n", ntp_resp.size(),
           timing_native ? "native" : "builtin");
    fflush(stdout);

    std::vector<uint8_t> hid_desc(std::begin(kSelftestHidDescriptor),
                                  std::end(kSelftestHidDescriptor));
    auto hid_report = make_selftest_hid_report(true, 640, 360, 0);
    std::string hid_json;
    bool hid_native = false;
    if (native.loaded()) {
        hid_native = native.native_hid_dispatch(hid_desc, hid_report, hid_json);
        if (hid_native) {
            std::vector<TouchContact> tmp;
            if (!parse_contacts_json(hid_json, tmp) || tmp.empty()) {
                hid_native = false;
            }
        }
    }
    if (!hid_native) {
        hid_json = airplay_builtin_hid_touch_json(hid_desc, hid_report);
    }
    std::vector<TouchContact> hid_contacts;
    if (!parse_contacts_json(hid_json, hid_contacts) ||
        hid_contacts.empty() || !hid_contacts[0].down ||
        hid_contacts[0].slot != 0) {
        fail("HID touch dispatch JSON");
    }
    std::string builtin_hid_json =
        airplay_builtin_hid_touch_json(hid_desc, hid_report);
    std::vector<TouchContact> builtin_contacts;
    if (!parse_contacts_json(builtin_hid_json, builtin_contacts) ||
        builtin_contacts.empty() || !builtin_contacts[0].down ||
        std::fabs(builtin_contacts[0].x - 640.0f) > 1.0f ||
        std::fabs(builtin_contacts[0].y - 360.0f) > 1.0f) {
        fail("builtin HID touch parser");
    }
    printf("[M3] HID JSON (%s) = %s\n", hid_native ? "native" : "builtin",
           hid_json.c_str());
    fflush(stdout);

    // 2) Full loopback session test.
    FakeCarServer server;
    if (!server.start()) {
        fail("fake car server start");
        printf("M3 AIRPLAY/VIDEO SELFTEST FAILED\nSELFTEST FAILED\n");
        fflush(stdout);
        return 1;
    }
    printf("[M3] fake car RTSP=127.0.0.1:%u dataPort=%u\n",
           static_cast<unsigned>(server.rtsp_port),
           static_cast<unsigned>(server.data_port));
    fflush(stdout);

    AirPlaySessionConfig cfg;
    cfg.selftest_mode = true;
    cfg.enable_mdns = false;
    cfg.enable_discovery_probe = false;
    cfg.enable_screenrecord = false;
    cfg.enable_touch_injection = false;
    cfg.target_host = "127.0.0.1";
    cfg.target_port = server.rtsp_port;
    cfg.keepalive_interval_ms = 100;
    cfg.feedback_interval_ms = 100;
    cfg.logger = [](const std::string& line) {
        printf("[M3][SESSION] %s\n", line.c_str());
        fflush(stdout);
    };
    std::mutex obs_mu;
    TouchContact observed;
    bool observed_any = false;
    cfg.touch_observer = [&](const TouchContact& c, int, int) {
        std::lock_guard<std::mutex> lk(obs_mu);
        observed = c;
        observed_any = true;
    };

    AirPlayCarPlaySession session(cfg);
    if (!session.start()) {
        fail("AirPlayCarPlaySession start");
        server.shutdown();
        printf("M3 AIRPLAY/VIDEO SELFTEST FAILED\nSELFTEST FAILED\n");
        fflush(stdout);
        return 1;
    }

    // 2a) ctrl-int connect invitation
    {
        int fd = connect_tcp_timeout("127.0.0.1", session.local_ctrl_port(),
                                     1000);
        if (fd < 0) {
            fail("connect local ctrl port");
        } else {
            send_all_str(fd, ctrl_req, 1000);
            std::string resp;
            read_until_headers(fd, resp, 1000);
            close(fd);
            if (resp.find("200") == std::string::npos) {
                fail("ctrl-int 200 response");
            } else {
                printf("[M3] ctrl-int invite response OK\n");
                fflush(stdout);
            }
        }
        for (int i = 0; i < 30 && !session.ctrl_invite_received(); ++i) {
            sleep_ms(20);
        }
        if (!session.ctrl_invite_received()) fail("ctrl invite flag");
        if (session.last_ctrl_kind().empty()) fail("last_ctrl_kind empty");
    }

    // 2b) UDP timing sync
    {
        int ufd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
        if (ufd < 0) {
            fail("udp socket");
        } else {
            struct sockaddr_in dst;
            std::memset(&dst, 0, sizeof(dst));
            dst.sin_family = AF_INET;
            dst.sin_port = htons(session.local_timing_port());
            inet_pton(AF_INET, "127.0.0.1", &dst.sin_addr);
            sendto(ufd, ntp_req.data(), ntp_req.size(), 0,
                   reinterpret_cast<struct sockaddr*>(&dst), sizeof(dst));
            uint8_t rbuf[256];
            ssize_t rn = recv_some_timeout(ufd, rbuf, sizeof(rbuf), 1000);
            close(ufd);
            if (rn < 32) {
                fail("timing UDP response");
            } else {
                printf("[M3] timing UDP sync OK (%zd bytes)\n", rn);
                fflush(stdout);
            }
        }
        for (int i = 0; i < 30 && !session.timing_exchanged(); ++i) {
            sleep_ms(20);
        }
        if (!session.timing_exchanged()) fail("timing_exchanged flag");
    }

    // 2c) HID touch parse through session + observer callback
    {
        std::string jout;
        if (!session.handle_hid_report(hid_desc, hid_report, &jout)) {
            fail("session handle_hid_report");
        }
        if (session.last_hid_json().empty()) fail("last_hid_json empty");
        {
            std::lock_guard<std::mutex> lk(obs_mu);
            if (!observed_any || observed.slot != 0 || !observed.down) {
                fail("touch observer callback");
            }
        }
        printf("[M3] session HID dispatch OK: %s\n", jout.c_str());
        fflush(stdout);
    }

    // 2d) wait for full RTSP + screen data port + feedback roundtrip
    bool loop_ok = false;
    int64_t deadline = now_mono_ms() + 5000;
    while (now_mono_ms() < deadline) {
        if (server.info_ok.load() && server.setup_110.load() &&
            server.record_ok.load() && server.config_ok.load() &&
            server.video_ok.load() && server.keepalive_ok.load() &&
            server.feedback_ok.load() && session.rtsp_ready() &&
            session.screen_stream_connected() && session.frames_sent() > 0 &&
            session.keepalives_sent() > 0 && session.feedbacks_sent() > 0) {
            loop_ok = true;
            break;
        }
        sleep_ms(40);
    }
    if (!loop_ok) {
        fail("full loopback RTSP/video/keepalive/feedback");
        printf("[M3] state info=%d setup110=%d record=%d config=%d video=%d "
               "keepalive=%d feedback=%d rtsp_ready=%d screen=%d frames=%d "
               "keepalives=%d feedbacks=%d\n",
               (int)server.info_ok.load(), (int)server.setup_110.load(),
               (int)server.record_ok.load(), (int)server.config_ok.load(),
               (int)server.video_ok.load(), (int)server.keepalive_ok.load(),
               (int)server.feedback_ok.load(), (int)session.rtsp_ready(),
               (int)session.screen_stream_connected(), session.frames_sent(),
               session.keepalives_sent(), session.feedbacks_sent());
    } else {
        printf("[M3] loopback RTSP/video/keepalive/feedback OK "
               "(frames=%d keepalives=%d feedbacks=%d)\n",
               session.frames_sent(), session.keepalives_sent(),
               session.feedbacks_sent());
        fflush(stdout);
    }

    session.stop();
    server.shutdown();

    if (ok) {
        printf("M3 AIRPLAY/VIDEO SELFTEST PASSED\n");
        printf("SELFTEST PASSED\n");
        fflush(stdout);
        return 0;
    }
    printf("M3 AIRPLAY/VIDEO SELFTEST FAILED\n");
    printf("SELFTEST FAILED\n");
    fflush(stdout);
    return 1;
}
