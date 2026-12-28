#include "netplay.h"

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>
#include <zlib.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>

#ifdef __ANDROID__
#include "log.h"
#else
#define LOGI(...) ((void)0)
#define LOGW(...) ((void)0)
#endif

namespace {

using namespace std::chrono_literals;

constexpr uint32_t kMagic = 0x314e5744;  // "DWN1": change it with every change of the messages
constexpr uint8_t kReliable = 1, kControl = 2, kEverybody = 255;
constexpr size_t kMaxUnreliable = 1200, kMaxReliable = 60 * 1024, kChunk = 48 * 1024;
constexpr size_t kMaxSram = 1 << 20, kMaxOut = 8 << 20;
constexpr int kMaxDelay = 15;
constexpr double kFrameMs = 1000.0 / 60;
constexpr uint32_t kNever = UINT32_MAX;
enum Why : uint8_t { W_VERSION = 1, W_CORE, W_GAME, W_SETTINGS, W_FULL, W_MODE, W_STATE, W_DIFFERS };
const char* const kWhy[] = {"unknown", "version", "core", "game", "settings", "full", "mode", "state", "differs"};

thread_local Netplay* self = nullptr;  // the core's callbacks carry no pointer of ours

struct Writer {
    std::vector<uint8_t> b;
    explicit Writer(uint8_t type) { b.push_back(type); }
    Writer& u8(uint8_t v) { b.push_back(v); return *this; }
    Writer& u16(uint16_t v) { return u8((uint8_t)v).u8((uint8_t)(v >> 8)); }
    Writer& u32(uint32_t v) { return u16((uint16_t)v).u16((uint16_t)(v >> 16)); }
    Writer& u64(uint64_t v) { return u32((uint32_t)v).u32((uint32_t)(v >> 32)); }
    Writer& raw(const void* p, size_t n) { auto* c = (const uint8_t*)p; b.insert(b.end(), c, c + n); return *this; }
};

struct Reader {  // after reading past the end everything is 0 and ok is false
    const uint8_t* p;
    size_t n;
    bool ok = true;
    uint8_t u8() { if (!n) { ok = false; return 0; } n--; return *p++; }
    uint16_t u16() { uint16_t a = u8(); return (uint16_t)(a | u8() << 8); }
    uint32_t u32() { uint32_t a = u16(); return a | (uint32_t)u16() << 16; }
    uint64_t u64() { uint64_t a = u32(); return a | (uint64_t)u32() << 32; }
    bool raw(void* out, size_t k) { if (k > n) { ok = false; n = 0; return false; } memcpy(out, p, k); p += k; n -= k; return true; }
    bool end() const { return ok && !n; }
};

double ms(Netplay::Clock::duration d) { return std::chrono::duration<double, std::milli>(d).count(); }
uint32_t stamp() { return (uint32_t)(Netplay::Clock::now().time_since_epoch() / 1ms); }

// The service sends flat objects with short words and numbers; anything else is ignored.
size_t jsonValue(const std::string& j, const char* key) {
    size_t at = j.find("\"" + std::string(key) + "\"");
    if (at == std::string::npos) return at;
    at = j.find_first_not_of(" \t", at + strlen(key) + 2);
    if (at == std::string::npos || j[at] != ':') return std::string::npos;
    return j.find_first_not_of(" \t", at + 1);
}
std::string jsonWord(const std::string& j, const char* key) {
    size_t at = jsonValue(j, key);
    if (at == std::string::npos || j[at] != '"') return "";
    size_t end = j.find('"', at + 1);
    return end == std::string::npos ? "" : j.substr(at + 1, end - at - 1);
}
int jsonInt(const std::string& j, const char* key) {
    size_t at = jsonValue(j, key);
    if (at == std::string::npos || j[at] < '0' || j[at] > '9') return -1;
    int v = 0;
    for (; at < j.size() && j[at] >= '0' && j[at] <= '9' && v < 100000; at++) v = v * 10 + (j[at] - '0');
    return v;
}

// Only to notice differences and damage, not against an attacker.
uint64_t quickHash(const void* data, size_t n, uint64_t seed = 0) {
    constexpr uint64_t k1 = 0x9e3779b185ebca87ull, k2 = 0xc2b2ae3d27d4eb4full;
    uint64_t h[4] = {seed + k1, seed ^ k2, seed + n, seed - k1};
    auto* p = (const uint8_t*)data;
    size_t i = 0;
    for (; i + 32 <= n; i += 32)
        for (int l = 0; l < 4; l++) {
            uint64_t v;
            memcpy(&v, p + i + l * 8, 8);
            v = (h[l] ^ v) * k2;
            h[l] = (v << 31 | v >> 33) * k1;
        }
    uint64_t r = n;
    for (; i < n; i++) r = (r ^ p[i]) * 0x100000001b3ull;
    for (uint64_t v : h) { r = (r ^ v) * k1; r ^= r >> 29; }
    return r;
}

}  // namespace

// ---------------------------------------------------------------- SHA-256

Sha256::Sha256() : h_{0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19} {}

void Sha256::block(const uint8_t* p) {
    static const uint32_t k[64] = {
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01,
        0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc,
        0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147,
        0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116, 0x1e376c08,
        0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
        0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2};
    auto ror = [](uint32_t x, int n) { return x >> n | x << (32 - n); };
    uint32_t w[64], a[8];
    for (int i = 0; i < 16; i++) w[i] = (uint32_t)p[i * 4] << 24 | p[i * 4 + 1] << 16 | p[i * 4 + 2] << 8 | p[i * 4 + 3];
    for (int i = 16; i < 64; i++)
        w[i] = w[i - 16] + (ror(w[i - 15], 7) ^ ror(w[i - 15], 18) ^ w[i - 15] >> 3) + w[i - 7] +
               (ror(w[i - 2], 17) ^ ror(w[i - 2], 19) ^ w[i - 2] >> 10);
    memcpy(a, h_, sizeof a);
    for (int i = 0; i < 64; i++) {
        uint32_t t1 = a[7] + (ror(a[4], 6) ^ ror(a[4], 11) ^ ror(a[4], 25)) + ((a[4] & a[5]) ^ (~a[4] & a[6])) + k[i] + w[i];
        uint32_t t2 = (ror(a[0], 2) ^ ror(a[0], 13) ^ ror(a[0], 22)) + ((a[0] & a[1]) ^ (a[0] & a[2]) ^ (a[1] & a[2]));
        memmove(a + 1, a, 28);
        a[4] += t1;
        a[0] = t1 + t2;
    }
    for (int i = 0; i < 8; i++) h_[i] += a[i];
}

void Sha256::add(const void* data, size_t n) {
    auto* p = (const uint8_t*)data;
    while (n) {
        size_t at = size_ % 64, k = std::min(n, 64 - at);
        if (!at && k == 64) block(p);
        else { memcpy(buf_ + at, p, k); if (at + k == 64) block(buf_); }
        size_ += k; p += k; n -= k;
    }
}

NetHash Sha256::done() {
    uint64_t bits = size_ * 8;
    uint8_t end[72] = {0x80};
    size_t pad = (119 - size_ % 64) % 64 + 1;
    for (int i = 0; i < 8; i++) end[pad + i] = (uint8_t)(bits >> (56 - 8 * i));
    add(end, pad + 8);
    NetHash out;
    for (int i = 0; i < 32; i++) out[i] = (uint8_t)(h_[i / 4] >> (24 - 8 * (i % 4)));
    return out;
}

NetHash netHashFile(const std::string& path) {
    FILE* f = fopen(path.c_str(), "rb");
    if (!f) return {};
    Sha256 h;
    std::vector<uint8_t> buf(1 << 18);
    while (size_t n = fread(buf.data(), 1, buf.size(), f)) h.add(buf.data(), n);
    bool bad = ferror(f);
    fclose(f);
    return bad ? NetHash{} : h.done();
}

bool netCosmeticOption(const std::string& key) {
    static const char* const keys[] = {
        // ParaLLEl-RDP draws the larger picture beside the console's own, which stays the same for the game.
        "mupen64plus-parallel-rdp-upscaling", "mupen64plus-parallel-rdp-downscaling", "mupen64plus-parallel-rdp-overscan",
        "mupen64plus-parallel-rdp-divot-filter", "mupen64plus-parallel-rdp-gamma-dither", "mupen64plus-parallel-rdp-vi-aa",
        "mupen64plus-parallel-rdp-vi-bilinear", "mupen64plus-parallel-rdp-dither-filter", "mupen64plus-parallel-rdp-deinterlace-method",
        "mupen64plus-43screensize", "mupen64plus-169screensize", "mupen64plus-aspect",
        "mgba_gb_colors", "mgba_gb_colors_preset", "mgba_color_correction", "mgba_interframe_blending",
        "mgba_audio_low_pass_filter", "mgba_audio_low_pass_range"};
    for (auto* k : keys) if (key == k) return true;
    return false;
}

// ---------------------------------------------------------------- session

Netplay::~Netplay() { detach(); }

void Netplay::setInterface(const retro_netpacket_callback* cb) {
    if (coreRuns_) return;
    hasCb_ = cb && cb->start && cb->receive;
    cb_ = hasCb_ ? *cb : retro_netpacket_callback{};
}

void Netplay::attach(int fd, NetMode mode, int slot, int delay, NetHost host) {
    detach();
    if (fd < 0) return;
    host_ = std::move(host);
    if (slot < 0 || slot >= kSlots || (mode == NetMode::Packet && !hasCb_)) {
        ::close(fd);
        event("ended unsupported");
        return;
    }
    fd_ = fd;
    fcntl(fd_, F_SETFL, fcntl(fd_, F_GETFL, 0) | O_NONBLOCK);
    int size = 1 << 20;
    setsockopt(fd_, SOL_SOCKET, SO_SNDBUF, &size, sizeof size);
    mode_ = mode;
    slot_ = slot;
    autoDelay_ = delay <= 0;
    delay_ = autoDelay_ ? 2 : std::min(delay, kMaxDelay);
    for (auto& p : peers_) p = Peer{};
    outq_.clear(); inq_.clear(); inject_.clear(); late_.clear();
    outBytes_ = inqBytes_ = 0;
    rx_.resize(kMaxReliable + 4096);
    players_ = 0;
    epoch_ = frame_ = 0;
    mask_ = 0;
    eof_ = wantSync_ = applied_ = shownStall_ = held_ = false;
    shownPause_ = -1;
    spins_ = emptyWaits_ = 0;
    dsHost_ = -1; dsChannel_ = 0;
    std::fill(std::begin(latched_), std::end(latched_), NetInput{});
    phase_ = slot_ ? Phase::Hello : Phase::Open;
    phaseStart_ = Clock::now();
    lastHello_ = lastPing_ = lastResync_ = {};
    if (sync() && slot_) foreign_ = true;
    if (localPause_) { localPause_ = false; setPaused(true); }
    LOGI("Session: %s, slot %d", sync() ? "input sync" : "netpacket", slot_);
}

void Netplay::detach() {
    if (!active()) return;
    send(kEverybody, true, Writer(BYE).b);
    for (int i = 0; i < 20 && !outq_.empty() && !eof_; i++) {
        pollfd p{fd_, POLLOUT, 0};
        ::poll(&p, 1, 10);
        flush();
    }
    stopCore();
    ::close(fd_);
    fd_ = -1;
    held_ = false;
}

void Netplay::end(const char* why, bool tell) {
    if (!active()) return;
    LOGI("Session ended: %s", why);
    if (!tell) eof_ = true;
    detach();
    phase_ = Phase::Ended;
    event(std::string("ended ") + why);
}

// ---------------------------------------------------------------- socket

bool Netplay::sendNow(const std::vector<uint8_t>& d) {
    if (eof_) return true;
    for (;;) {
        if (::send(fd_, d.data(), d.size(), MSG_DONTWAIT | MSG_NOSIGNAL) >= 0) return true;
        if (errno == EINTR) continue;
        if (errno == EAGAIN || errno == EWOULDBLOCK || errno == ENOBUFS) return false;
        if (errno == EMSGSIZE) { LOGW("Message of %zu bytes was not sent", d.size()); return true; }
        eof_ = true;
        return true;
    }
}

void Netplay::send(int to, bool reliable, std::vector<uint8_t> payload) {
    if (!active() || eof_) return;
    payload.insert(payload.begin(), {(uint8_t)to, reliable ? kReliable : (uint8_t)0});
    if (!reliable) { sendNow(payload); return; }
    if (outBytes_ > kMaxOut) { eof_ = true; return; }  // the service does not read any more
    outBytes_ += payload.size();
    outq_.push_back({std::move(payload)});
    flush();
}

void Netplay::flush() {
    while (!outq_.empty() && sendNow(outq_.front().data)) {
        outBytes_ -= outq_.front().data.size();
        outq_.pop_front();
    }
    if (outq_.empty() && sync() && slot_ == 0 && phase_ == Phase::Waiting) pushState();
}

void Netplay::waitSocket(int timeout) {
    pollfd p{fd_, POLLIN, 0};
    bool more = !outq_.empty();
    if (sync() && slot_ == 0 && phase_ == Phase::Waiting)
        for (int s = 1; s < kPorts; s++) more |= peers_[s].greeted && (mask_ >> s & 1) && peers_[s].sent < packed_.size();
    if (more) p.events |= POLLOUT;
    ::poll(&p, 1, timeout);
}

void Netplay::pump() {
    for (int i = 0; i < 512 && active() && !eof_; i++) {
        ssize_t n = ::recv(fd_, rx_.data(), rx_.size(), MSG_DONTWAIT | MSG_TRUNC);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
        if (n <= 0) { eof_ = true; break; }
        if (n < 3 || (size_t)n > rx_.size()) continue;
        const int from = rx_[0];
        const uint8_t flags = rx_[1], *p = rx_.data() + 2;
        const size_t len = (size_t)n - 2;
        if (flags & kControl) {
            if (len > 4096) continue;
            if (inCore_) late_.push_back({true, 0, {p, p + len}});
            else control(std::string((const char*)p, len));
            continue;
        }
        if (from >= kSlots || from == slot_) continue;
        // The core is in the middle of a frame: only what it waits for may be handled now.
        if (inCore_ && *p != PACKET && *p != PAUSE && *p != PING && *p != PONG) {
            if (late_.size() < 256) late_.push_back({false, from, {p, p + len}});
            continue;
        }
        handle(from, flags, p, len);
    }
    if (active()) flush();
}

void Netplay::runLate() {
    auto list = std::move(late_);
    late_.clear();
    for (auto& l : list) {
        if (!active()) return;
        if (l.control) control(std::string(l.data.begin(), l.data.end()));
        else handle(l.from, 0, l.data.data(), l.data.size());
    }
}

void Netplay::control(const std::string& j) {
    const std::string type = jsonWord(j, "type");
    const int s = jsonInt(j, "slot");
    if (type == "start") {
        const int players = jsonInt(j, "players");
        if (s >= 0 && s < kSlots && s != slot_ && (phase_ == Phase::Open || phase_ == Phase::Hello) && !coreRuns_ && !epoch_) {
            slot_ = s;
            phase_ = slot_ ? Phase::Hello : Phase::Open;
            if (sync() && slot_) foreign_ = true;
        }
        players_ = std::clamp(players, 0, kSlots);
        for (int i = 0; i < players_; i++) if (i != slot_) peers_[i].known = true;
    } else if (type == "join") {
        if (s >= 0 && s < kSlots && s != slot_) { peers_[s] = Peer{}; peers_[s].known = true; }
    } else if (type == "leave") {
        if (s >= 0 && s < kSlots && s != slot_) leave(s);
    } else if (type == "end") {
        end("closed", false);
    }
}

void Netplay::handle(int from, uint8_t, const uint8_t* p, size_t n) {
    Peer& peer = peers_[from];
    peer.heard = Clock::now();
    const uint8_t type = *p++;
    n--;
    Reader r{p, n};
    switch (type) {
        case HELLO: if (slot_ == 0) onHello(from, p, n); break;
        case WELCOME: {
            if (from != 0) break;
            const uint16_t members = r.u16();
            if (!r.end() || !(members >> slot_ & 1)) break;
            for (int s = 0; s < kSlots; s++) {
                if (s == slot_) continue;
                const bool in = members >> s & 1;
                if (in && !peers_[s].greeted) { peers_[s].greeted = true; event("joined " + std::to_string(s)); }
                else if (!in && peers_[s].greeted) leave(s);
                if (!active()) return;
            }
            if (phase_ == Phase::Hello) {
                phase_ = sync() ? Phase::Waiting : Phase::Running;
                if (!sync()) startCore();
                if (localPause_) send(kEverybody, true, Writer(PAUSE).u8(1).b);
            }
            break;
        }
        case REFUSE: {
            if (from != 0) break;
            const uint8_t why = r.u8();
            const char* word = kWhy[why < std::size(kWhy) ? why : 0];
            event("refused " + std::to_string(slot_) + " " + word);
            end(word, false);
            break;
        }
        case PACKET:
            if (sync() || !peer.greeted || !coreRuns_ || !n) break;
            {
                In in{from, {p, p + n}, Clock::now()};
                if (host_.dsWireless) {
                    if (!dsPacketOk(in.data)) break;
                    const uint8_t* d = in.data.data();
                    if (in.data.size() >= 10 + 36) {
                        dsChannel_ = d[10 + 9];
                        memcpy(peer.mac, d + 10 + 12 + (d[9] == 2 ? 16 : 10), 6);
                        peer.hasMac = true;
                    }
                    if (d[9] == 2) {
                        dsHost_ = from;
                        lastCmdHeard_ = in.at;
                        dsTime_ = 0;
                        for (int i = 0; i < 8; i++) dsTime_ = dsTime_ << 8 | d[i];
                        if (in.data.size() >= 10 + 36) {
                            memcpy(dsBssid_, d + 10 + 12 + 10, 6);
                            memcpy(dsHostMac_, d + 10 + 12 + 16, 6);
                        }
                    }
                }
                inqBytes_ += in.data.size();
                inq_.push_back(std::move(in));
                while (inq_.size() > 1024 || inqBytes_ > (4u << 20)) { inqBytes_ -= inq_.front().data.size(); inq_.pop_front(); }
            }
            break;
        case PAUSE: { const uint8_t on = r.u8(); if (r.end() && peer.greeted) peer.paused = on; break; }
        case PING: { const uint32_t t = r.u32(); if (r.end()) send(from, false, Writer(PONG).u32(t).b); break; }
        case PONG: {
            const uint32_t t = r.u32(), age = stamp() - t;
            if (!r.end() || age > 5000) break;
            const double v = age;
            if (!peer.pongs++) { peer.rtt = v; peer.jitter = v / 4; }
            else { peer.jitter += (std::fabs(v - peer.rtt) - peer.jitter) / 4; peer.rtt += (v - peer.rtt) / 8; }
            break;
        }
        case INPUT: if (sync()) onInput(from, p, n); break;
        case SYNC: if (sync() && from == 0) onSync(p, n); break;
        case STATE: if (sync() && from == 0) onState(p, n); break;
        case READY: {
            const uint32_t e = r.u32();
            const uint8_t good = r.u8();
            if (!r.end() || slot_ || !sync() || phase_ != Phase::Waiting || e != epoch_ || !peer.greeted) break;
            if (good) peer.ready = peer.sent >= packed_.size();
            else refuse(from, W_STATE);
            break;
        }
        case GO:
            if (from == 0 && sync() && phase_ == Phase::Loading && applied_ && r.u32() == epoch_ && r.end()) {
                phase_ = Phase::Running;
                stallStart_ = {};
                event("synced " + std::to_string(delay_));
            }
            break;
        case HASH: {
            const uint32_t e = r.u32(), f = r.u32();
            const uint64_t h = r.u64();
            if (!r.end() || slot_ || !sync() || phase_ != Phase::Running || e != epoch_ || from >= kPorts || !(mask_ >> from & 1)) break;
            theirs_[from][f] = h;
            while (theirs_[from].size() > 8) theirs_[from].erase(theirs_[from].begin());
            compareHashes();
            break;
        }
        case DROP: {
            const uint32_t e = r.u32();
            const uint8_t s = r.u8();
            const uint32_t at = r.u32();
            if (!r.end() || from != 0 || !sync() || e != epoch_ || s >= kPorts) break;
            if (s == slot_) { end("dropped", false); break; }
            if (at >= have_[s] && at <= frame_ + 2 * kAhead) dropAt_[s] = at;
            break;
        }
        case BYE: leave(from); break;
        default: break;
    }
}

void Netplay::sayHello() {
    if (Clock::now() - lastHello_ < 1s) return;
    if (Clock::now() - phaseStart_ > 120s) { end("nohost", true); return; }
    if (lastHello_ == Clock::time_point{}) event("waiting");
    lastHello_ = Clock::now();
    send(0, true, Writer(HELLO).u32(kMagic).u8((uint8_t)mode_).raw(host_.core.data(), 32).raw(host_.rom.data(), 32).raw(host_.options.data(), 32).b);
}

void Netplay::onHello(int from, const uint8_t* p, size_t n) {
    Peer& peer = peers_[from];
    if (peer.greeted || peer.refused) return;
    Reader r{p, n};
    NetHash core, rom, options;
    const uint32_t magic = r.u32();
    const uint8_t mode = r.u8();
    r.raw(core.data(), 32); r.raw(rom.data(), 32); r.raw(options.data(), 32);
    uint8_t why = 0;
    if (!r.end() || magic != kMagic) why = W_VERSION;
    else if (mode != (uint8_t)mode_) why = W_MODE;
    else if (core != host_.core) why = W_CORE;
    else if (rom != host_.rom) why = W_GAME;
    else if (options != host_.options) why = W_SETTINGS;
    else if (sync() && from >= kPorts) why = W_FULL;
    if (!why && !sync()) {
        startCore();
        if (cb_.connected && !cb_.connected((uint16_t)from)) why = W_FULL;
    }
    if (why) { refuse(from, why); return; }
    peer.known = peer.greeted = true;
    if (firstGreeting_ == Clock::time_point{}) firstGreeting_ = Clock::now();
    event("joined " + std::to_string(from));
    welcomeAll();
    if (localPause_) send(from, true, Writer(PAUSE).u8(1).b);
    lastPing_ = {};
}

void Netplay::refuse(int s, uint8_t why) {
    event("refused " + std::to_string(s) + " " + kWhy[why]);
    send(s, true, Writer(REFUSE).u8(why).b);
    if (peers_[s].greeted) leave(s);
    peers_[s].refused = true;
}

void Netplay::welcomeAll() {
    uint16_t members = 1;
    for (int s = 1; s < kSlots; s++) if (peers_[s].greeted) members |= (uint16_t)(1u << s);
    for (int s = 1; s < kSlots; s++) if (peers_[s].greeted) send(s, true, Writer(WELCOME).u16(members).b);
}

void Netplay::leave(int s) {
    const bool was = peers_[s].greeted;
    if (s == 0 && was) dsGoodbye(0);
    if (s == 0) { end("host", false); return; }
    if (was && !sync()) {
        dsGoodbye(s);
        if (slot_ == 0 && coreRuns_ && cb_.disconnected) cb_.disconnected((uint16_t)s);
    }
    peers_[s] = Peer{};
    if (!was) return;
    event("left " + std::to_string(s));
    if (slot_) return;
    welcomeAll();
    if (sync() && s < kPorts && (mask_ >> s & 1) && (phase_ == Phase::Running || phase_ == Phase::Waiting)) {
        dropAt_[s] = have_[s];
        theirs_[s].clear();
        for (int g = 1; g < kPorts; g++)
            if (peers_[g].greeted) send(g, true, Writer(DROP).u32(epoch_).u8((uint8_t)s).u32(dropAt_[s]).b);
    }
    bool anybody = false;
    for (int g = 1; g < kSlots; g++) anybody |= peers_[g].greeted;
    if (!anybody) firstGreeting_ = {};
    if (!anybody && sync() && (phase_ == Phase::Running || phase_ == Phase::Waiting)) {
        phase_ = Phase::Open;  // alone again: go on without waiting for anybody
        packed_ = {};
        if (shownStall_) { shownStall_ = false; event("resumed"); }
    }
}

int Netplay::pausedBy() const {
    if (localPause_) return slot_;
    for (int s = 0; s < kSlots; s++) if (peers_[s].greeted && peers_[s].paused) return s;
    return -1;
}

void Netplay::setPaused(bool on) {
    if (on == localPause_) return;
    localPause_ = on;
    if (active() && phase_ != Phase::Hello) send(kEverybody, true, Writer(PAUSE).u8(on).b);
}

void Netplay::pings() {
    if (Clock::now() - lastPing_ < 500ms) return;
    lastPing_ = Clock::now();
    for (int s = 0; s < kSlots; s++)
        if (peers_[s].greeted && (slot_ == 0 || s == 0)) send(s, false, Writer(PING).u32(stamp()).b);
}

bool Netplay::step(const NetInput& local, int waitMs) {
    self = this;
    held_ = false;
    if (active()) { runLate(); pump(); }
    if (active() && eof_) end("network", false);
    if (!active()) {
        // The session is over, but the game may go on alone.
        for (auto& l : latched_) l = NetInput{};
        latched_[0] = local;
        if (slot_ < kPorts) latched_[slot_] = local;
        return true;
    }
    pings();
    const int who = pausedBy();
    if (who != shownPause_) {
        shownPause_ = who;
        event(who >= 0 ? "paused " + std::to_string(who) : std::string("unpaused"));
        stallStart_ = {};
    }
    if (sync()) return stepSync(local, waitMs);

    if (slot_ == 0) { phase_ = Phase::Running; startCore(); }
    else if (phase_ == Phase::Hello) { sayHello(); if (!active()) return true; }
    if (who >= 0) { held_ = true; waitSocket(waitMs); return false; }
    if (coreRuns_) {
        // The DS core reads its packets while it runs. It would keep them for ever while its wireless is off.
        if (!host_.dsWireless) deliver();
        if (cb_.poll) cb_.poll();
    }
    return true;
}

void Netplay::afterFrame() {
    ran_++;
    if (!sync() || phase_ != Phase::Running) return;
    frame_++;
    counted_ = false;
    if (frame_ != 60 && frame_ % 300) return;
    const uint64_t h = memoryHash();
    if (slot_) { send(0, true, Writer(HASH).u32(epoch_).u32(frame_).u64(h).b); return; }
    hashes_[frame_] = h;
    while (hashes_.size() > 8) hashes_.erase(hashes_.begin());
    compareHashes();
}

// ---------------------------------------------------------------- input sync

bool Netplay::stepSync(const NetInput& local, int waitMs) {
    const auto now = Clock::now();
    auto wait = [&] { held_ = true; waitSocket(waitMs); return false; };
    if (slot_ == 0) {
        bool anybody = false, all = true, pinged = true, newcomer = false;
        for (int s = 1; s < kPorts; s++) {
            const Peer& p = peers_[s];
            if (p.known && !p.greeted && !p.refused) all = false;
            if (!p.greeted) continue;
            anybody = true;
            if (p.pongs < 3) pinged = false;
            if (p.pongs && (!(mask_ >> s & 1) || dropAt_[s] != kNever)) newcomer = true;
        }
        const auto since = now - firstGreeting_;
        const bool settled = (all || since > 8s) && (pinged || since > 3s);
        if (phase_ == Phase::Open) {
            if (anybody && ran_ >= kWarmFrames && settled) { beginSync(); return false; }
            if (localPause_) return wait();
            if (!pinged) lastPing_ = std::min(lastPing_, now - 400ms);
            for (auto& l : latched_) l = NetInput{};
            latched_[0] = local;
            return true;
        }
        if (phase_ == Phase::Waiting) {
            bool ready = true;
            for (int s = 1; s < kPorts && active(); s++) {
                if (!(mask_ >> s & 1) || !peers_[s].greeted || peers_[s].ready) continue;
                if (now - phaseStart_ > 120s) refuse(s, W_STATE);
                else ready = false;
            }
            if (phase_ != Phase::Waiting) return false;
            if (!ready) return wait();
            for (int s = 1; s < kPorts; s++)
                if (peers_[s].greeted && (mask_ >> s & 1)) send(s, true, Writer(GO).u32(epoch_).b);
            packed_ = {};
            phase_ = Phase::Running;
            stallStart_ = {};
            event("synced " + std::to_string(delay_));
        }
        if (newcomer || (wantSync_ && now - lastResync_ > 10s)) { beginSync(); return false; }
        adapt();
    } else if (phase_ == Phase::Hello) {
        if (ran_ >= kWarmFrames) { sayHello(); return active() ? wait() : true; }
        if (localPause_) return wait();
        for (auto& l : latched_) l = NetInput{};
        return true;
    } else if (phase_ != Phase::Running) {
        return wait();
    }

    if (pausedBy() >= 0) return wait();
    const uint32_t before = have_[slot_];
    produce(local);
    if (have_[slot_] != before || now - lastInputs_ > 10ms) sendInputs();

    if (!counted_) {
        counted_ = true;
        float lead = 99;
        for (int s = 0; s < kPorts; s++)
            if (s != slot_ && (mask_ >> s & 1) && dropAt_[s] == kNever) lead = std::min(lead, (float)have_[s] - (float)frame_);
        if (lead < 99) slack_ += (lead - slack_) / 16;
    }
    if (!complete(frame_)) {
        if (stallStart_ == Clock::time_point{}) stallStart_ = now;
        const auto stalled = now - stallStart_;
        if (stalled > 500ms && !shownStall_) { shownStall_ = true; event("stalled " + std::to_string(missing(frame_))); }
        held_ = stalled > 300ms;
        waitSocket(std::min(waitMs, 4));
        return false;
    }
    if (stallStart_ != Clock::time_point{}) {
        if (now - stallStart_ > 3ms) { stalls_++; windowStalls_++; }
        stallStart_ = {};
    }
    if (shownStall_) { shownStall_ = false; event("resumed"); }
    for (int s = 0; s < kPorts; s++)
        latched_[s] = (mask_ >> s & 1) && frame_ < dropAt_[s] ? ring_[s][frame_ % kRing] : NetInput{};
    if (host_.sharedPad) {
        for (int s = 1; s < kPorts; s++) latched_[0].buttons |= latched_[s].buttons;
        for (int s = 1; s < kPorts; s++) latched_[s] = NetInput{};
    }
    return true;
}

bool Netplay::complete(uint32_t f) const {
    for (int s = 0; s < kPorts; s++) if ((mask_ >> s & 1) && have_[s] <= f && f < dropAt_[s]) return false;
    return true;
}

int Netplay::missing(uint32_t f) const {
    for (int s = 0; s < kPorts; s++) if ((mask_ >> s & 1) && have_[s] <= f && f < dropAt_[s]) return s;
    return 0;
}

// An input is taken delay frames ahead of the frame it counts for. A longer delay repeats the last one, a shorter one
// skips: only the sender decides what the input of a frame is, so nobody has to agree on a change.
void Netplay::produce(const NetInput& local) {
    NetInput in = local;
    in.buttons &= host_.buttonMask;
    while (have_[slot_] <= frame_ + (uint32_t)delay_) ring_[slot_][have_[slot_]++ % kRing] = in;
}

// Every message repeats all inputs that are not confirmed yet, so a lost one costs nothing.
void Netplay::sendInputs() {
    lastInputs_ = Clock::now();
    for (int to = 0; to < kPorts; to++) {
        if (to == slot_ || !peers_[to].greeted || (slot_ && to)) continue;
        if (slot_ == 0 && (!(mask_ >> to & 1) || dropAt_[to] != kNever)) continue;
        Writer w(INPUT);
        w.u32(epoch_).u32(frame_).u8((uint8_t)delay_).u8((uint8_t)(int8_t)std::clamp(slack_ * 4, -120.f, 120.f)).u8(stalls_);
        for (uint32_t h : have_) w.u32(h);
        for (int s = 0; s < kPorts; s++) {
            if (s == to || !(mask_ >> s & 1) || (slot_ && s != slot_)) continue;
            const uint32_t first = peers_[to].ack[s];
            const uint32_t count = std::min(have_[s] - first, 32u);
            if (!count || have_[s] - first > kRing) continue;
            w.u8((uint8_t)s).u32(first).u8((uint8_t)count);
            for (uint32_t f = first; f < first + count; f++) {
                const NetInput& in = ring_[s][f % kRing];
                w.u16(in.buttons).raw(in.axes, 4);
            }
        }
        send(to, false, std::move(w.b));
    }
}

void Netplay::onInput(int from, const uint8_t* p, size_t n) {
    if (from >= kPorts || !(mask_ >> from & 1) || (slot_ && from) || (phase_ != Phase::Running && phase_ != Phase::Loading)) return;
    Peer& peer = peers_[from];
    if (!peer.greeted || dropAt_[from] != kNever) return;
    Reader r{p, n};
    if (r.u32() != epoch_) return;
    const uint32_t frame = r.u32();
    const uint8_t delay = r.u8();
    const float slack = (int8_t)r.u8() / 4.f;
    const uint8_t stalls = r.u8();
    uint32_t acks[kPorts];
    for (auto& a : acks) a = r.u32();
    if (!r.ok) return;
    for (int s = 0; s < kPorts; s++) if (acks[s] > peer.ack[s] && acks[s] <= have_[s]) peer.ack[s] = acks[s];
    peer.slack = slack;
    lowSlack_ = std::min(lowSlack_, slack);
    windowStalls_ += std::min<uint8_t>((uint8_t)(stalls - peer.stalls), 4);
    peer.stalls = stalls;
    if (slot_ && frame >= delayFrame_ && delay >= 1 && delay <= kMaxDelay) {
        delayFrame_ = frame;
        if (delay != delay_) { delay_ = delay; event("delay " + std::to_string(delay_)); }
    }
    while (r.ok && r.n) {
        const uint8_t s = r.u8();
        const uint32_t first = r.u32();
        const uint8_t count = r.u8();
        if (!r.ok || s >= kPorts || s == slot_ || !(mask_ >> s & 1) || (slot_ == 0 && s != from)) return;
        for (int i = 0; i < count; i++) {
            NetInput in;
            in.buttons = r.u16();
            r.raw(in.axes, 4);
            if (!r.ok) return;
            const uint32_t f = first + (uint32_t)i;
            // Known ones never change, gaps are not filled, and nobody may run far ahead.
            if (f != have_[s] || f >= frame_ + kAhead || f >= dropAt_[s]) continue;
            ring_[s][f % kRing] = in;
            have_[s]++;
        }
    }
}

int Netplay::pickDelay() const {
    double a = 0, b = 0, jitter = 0;  // the two slowest players: their inputs pass through the host
    for (int s = 1; s < kPorts; s++) {
        if (!peers_[s].greeted) continue;
        const double way = peers_[s].pongs ? peers_[s].rtt / 2 : 40;
        if (way > a) { b = a; a = way; } else b = std::max(b, way);
        jitter = std::max(jitter, peers_[s].jitter);
    }
    return std::clamp((int)std::ceil((a + b + 2 * jitter) / kFrameMs) + 1, 2, kMaxDelay);
}

// The host raises the delay when frames keep waiting for inputs, and lowers it after half a calm minute.
void Netplay::adapt() {
    if (!autoDelay_ || frame_ - windowStart_ < 120) return;
    int next = delay_;
    if (windowStalls_) calmSince_ = frame_;
    lowSlack_ = std::min(lowSlack_, slack_);
    if (windowStalls_ >= 4) next = std::min(delay_ + 1, kMaxDelay);
    else if (frame_ - calmSince_ >= 1800) {
        if (lowSlack_ >= 3) next = std::max(delay_ - 1, 2);
        calmSince_ = frame_;
        lowSlack_ = 99;
    }
    windowStart_ = frame_;
    windowStalls_ = 0;
    if (next == delay_) return;
    delay_ = next;
    event("delay " + std::to_string(delay_));
}

// Whoever has more inputs of the others in stock than they have of his is behind them. The one ahead slows down.
double Netplay::pace() const {
    if (!sync() || phase_ != Phase::Running) return 1;
    float ahead = 0;
    for (int s = 0; s < kPorts; s++)
        if (s != slot_ && peers_[s].greeted && (mask_ >> s & 1) && (slot_ == 0 || s == 0)) ahead = std::max(ahead, peers_[s].slack - slack_);
    return 1 + std::clamp((ahead - 1) * 0.01, 0.0, 0.04);
}

uint64_t Netplay::memoryHash() const {
    uint64_t h = 0;
    for (unsigned id : {RETRO_MEMORY_SYSTEM_RAM, RETRO_MEMORY_VIDEO_RAM, RETRO_MEMORY_SAVE_RAM}) {
        const size_t n = host_.memorySize(id);
        const void* p = host_.memory(id);
        if (p && n) h = quickHash(p, n, h);
    }
    return h;
}

void Netplay::compareHashes() {
    for (int s = 1; s < kPorts; s++) {
        for (auto it = theirs_[s].begin(); it != theirs_[s].end();) {
            auto mine = hashes_.find(it->first);
            if (mine == hashes_.end()) { ++it; continue; }
            if (mine->second == it->second) { it = theirs_[s].erase(it); continue; }
            event("desync " + std::to_string(it->first));
            LOGW("Player %d differs at frame %u", s, it->first);
            theirs_[s].clear();
            if (++peers_[s].mismatches > 5) refuse(s, W_DIFFERS);
            else wantSync_ = true;
            break;
        }
    }
}

void Netplay::resync(const char* why) {
    if (!sync() || slot_ || (phase_ != Phase::Running && phase_ != Phase::Waiting)) return;
    LOGI("New state for everybody: %s", why);
    beginSync();
}

void Netplay::start(uint8_t mask) {
    mask_ = mask;
    frame_ = delayFrame_ = windowStart_ = calmSince_ = 0;
    windowStalls_ = 0;
    lowSlack_ = 99;
    slack_ = 0;
    counted_ = false;
    stallStart_ = {};
    hashes_.clear();
    for (int s = 0; s < kPorts; s++) {
        std::fill(std::begin(ring_[s]), std::end(ring_[s]), NetInput{});
        have_[s] = (uint32_t)delay_;  // nobody presses anything in the first frames
        dropAt_[s] = kNever;
        theirs_[s].clear();
        latched_[s] = NetInput{};  // cores may run a little while they take or give a state
        std::fill(std::begin(peers_[s].ack), std::end(peers_[s].ack), (uint32_t)delay_);
        peers_[s].slack = 0;
        if (host_.plug) host_.plug((unsigned)s, mask_ >> s & 1);
    }
}

bool Netplay::loadState(std::vector<uint8_t>& raw) {
    auto battery = [&] {
        const size_t n = std::min(sramSize_, host_.memorySize(RETRO_MEMORY_SAVE_RAM));
        void* mem = host_.memory(RETRO_MEMORY_SAVE_RAM);
        if (mem && n) memcpy(mem, raw.data() + rawSize_, n);
    };
    battery();
    // Some cores ignore the size and read what they expect.
    std::vector<uint8_t> state(std::max(rawSize_, host_.stateSize()));
    memcpy(state.data(), raw.data(), rawSize_);
    if (!host_.load(state.data(), rawSize_)) return false;
    battery();  // a core may only now know what kind of save the game has
    return true;
}

void Netplay::beginSync() {
    epoch_++;
    wantSync_ = false;
    lastResync_ = phaseStart_ = Clock::now();
    if (autoDelay_) delay_ = pickDelay();
    uint8_t mask = 1;
    for (int s = 1; s < kPorts; s++) if (peers_[s].greeted) mask |= (uint8_t)(1 << s);
    event("syncing");
    start(mask);
    rawSize_ = host_.stateSize();
    std::vector<uint8_t> raw(rawSize_);
    if (!rawSize_ || !host_.save(raw.data(), rawSize_)) { end("state", true); return; }
    sramSize_ = host_.memory(RETRO_MEMORY_SAVE_RAM) ? std::min(host_.memorySize(RETRO_MEMORY_SAVE_RAM), kMaxSram) : 0;
    raw.resize(rawSize_ + sramSize_);
    if (sramSize_) memcpy(raw.data() + rawSize_, host_.memory(RETRO_MEMORY_SAVE_RAM), sramSize_);
    uLongf size = compressBound((uLong)raw.size());
    packed_.resize(size);
    // The host takes the state too, so that translated code and caches start out equal everywhere.
    if (compress2(packed_.data(), &size, raw.data(), (uLong)raw.size(), 1) != Z_OK || !loadState(raw)) { end("state", true); return; }
    packed_.resize(size);
    LOGI("State for the others: %zu bytes, %zu sent", raw.size(), packed_.size());
    const auto head = Writer(SYNC).u32(epoch_).u32((uint32_t)rawSize_).u32((uint32_t)sramSize_).u32((uint32_t)packed_.size())
                          .u64(quickHash(raw.data(), raw.size())).u8((uint8_t)delay_).u8(mask_).b;
    for (int s = 1; s < kPorts; s++) {
        if (!(mask_ >> s & 1)) continue;
        peers_[s].ready = false;
        peers_[s].sent = 0;
        send(s, true, head);
    }
    phase_ = Phase::Waiting;
}

void Netplay::pushState() {
    for (int s = 1; s < kPorts; s++) {
        Peer& p = peers_[s];
        if (!p.greeted || !(mask_ >> s & 1)) continue;
        while (p.sent < packed_.size()) {
            const size_t k = std::min(kChunk, packed_.size() - p.sent);
            Writer w(STATE);
            w.b.insert(w.b.begin(), {(uint8_t)s, kReliable});
            w.u32(epoch_).u32((uint32_t)p.sent).raw(packed_.data() + p.sent, k);
            if (!sendNow(w.b)) return;
            p.sent += k;
        }
    }
}

void Netplay::onSync(const uint8_t* p, size_t n) {
    if (!slot_ || phase_ == Phase::Hello || phase_ == Phase::Ended || !peers_[0].greeted) return;
    Reader r{p, n};
    const uint32_t epoch = r.u32(), raw = r.u32(), sram = r.u32(), packed = r.u32();
    const uint64_t hash = r.u64();
    const uint8_t delay = r.u8(), mask = r.u8();
    if (!r.end() || epoch <= epoch_) return;
    const size_t own = host_.stateSize();
    const bool fits = host_.fixedStateSize ? raw == own : raw <= own + (1u << 20);
    if (!own || !raw || !fits || sram > kMaxSram || !packed || packed > compressBound((uLong)raw + sram) || delay < 1 || delay > kMaxDelay ||
        slot_ >= kPorts || mask >> kPorts || !(mask & 1) || !(mask >> slot_ & 1)) {
        send(0, true, Writer(READY).u32(epoch).u8(0).b);
        end("state", true);
        return;
    }
    epoch_ = epoch;
    delay_ = delay;
    start(mask);
    rawSize_ = raw; sramSize_ = sram; packedSize_ = packed; packedHash_ = hash; got_ = 0;
    applied_ = false;
    packed_.clear();
    packed_.reserve(packed);
    phase_ = Phase::Loading;
    phaseStart_ = Clock::now();
    if (shownStall_) { shownStall_ = false; event("resumed"); }
    event("syncing");
}

void Netplay::onState(const uint8_t* p, size_t n) {
    Reader r{p, n};
    const uint32_t epoch = r.u32(), at = r.u32();
    if (!r.ok || !r.n || phase_ != Phase::Loading || applied_ || epoch != epoch_ || at != got_ || r.n > packedSize_ - got_) return;
    packed_.insert(packed_.end(), r.p, r.p + r.n);
    got_ += r.n;
    if (got_ < packedSize_) return;
    applied_ = applyState();
    packed_ = {};
    send(0, true, Writer(READY).u32(epoch_).u8(applied_).b);
    if (!applied_) end("state", true);
}

bool Netplay::applyState() {
    std::vector<uint8_t> raw(rawSize_ + sramSize_);
    uLongf size = (uLongf)raw.size();
    return uncompress(raw.data(), &size, packed_.data(), (uLong)packed_.size()) == Z_OK && size == raw.size() &&
           quickHash(raw.data(), raw.size()) == packedHash_ && loadState(raw);
}

// ---------------------------------------------------------------- libretro netpacket

void Netplay::startCore() {
    if (coreRuns_ || !hasCb_) return;
    self = this;
    coreRuns_ = true;
    cb_.start((uint16_t)slot_, coreSend, corePoll);
}

void Netplay::stopCore() {
    if (!coreRuns_) return;
    self = this;
    coreRuns_ = false;
    if (cb_.stop) cb_.stop();
}

void Netplay::coreSend(int flags, const void* buf, size_t len, uint16_t client) { if (self) self->onCoreSend(flags, buf, len, client); }
void Netplay::corePoll() { if (self) self->onCorePoll(); }

void Netplay::onCoreSend(int flags, const void* buf, size_t len, uint16_t client) {
    if (!active()) return;
    if (!buf || !len) { flush(); return; }
    if (len + 1 > kMaxReliable) { LOGW("The core's packet of %zu bytes is too large", len); return; }
    int to = kEverybody;
    if (client != RETRO_NETPACKET_BROADCAST) {
        if (client >= kSlots || client == slot_) return;
        to = client;
    }
    auto* d = (const uint8_t*)buf;
    if (host_.dsWireless && len >= 10) {
        if (d[9] == 2) lastCmdSent_ = Clock::now();
        if (len >= 10 + 36 && d[9] != 2) memcpy(dsMyMac_, d + 10 + 12 + 10, 6);
    }
    Writer w(PACKET);
    w.raw(buf, len);
    send(to, (flags & RETRO_NETPACKET_RELIABLE) || w.b.size() > kMaxUnreliable, std::move(w.b));
}

bool Netplay::deliver() {
    bool any = false;
    const int from = dsHost_ >= 0 ? dsHost_ : 0;
    while (!inject_.empty()) {
        auto d = std::move(inject_.front());
        inject_.pop_front();
        cb_.receive(d.data(), d.size(), (uint16_t)from);
        any = true;
    }
    const auto old = Clock::now() - 1500ms;
    while (!inq_.empty()) {
        In in = std::move(inq_.front());
        inq_.pop_front();
        inqBytes_ -= in.data.size();
        if (host_.dsWireless && in.at < old) continue;  // from before the game turned its wireless on
        cb_.receive(in.data.data(), in.data.size(), (uint16_t)in.from);
        any = true;
    }
    return any;
}

bool Netplay::wanted() const {
    return eof_ || !late_.empty() || pausedBy() >= 0 || (host_.interrupted && host_.interrupted());
}

// melonDS DS waits for packets by calling this in a loop until 25 ms of processor time have passed, which is made for
// one room with one Wi-Fi. Sleeping in here costs no processor time, so its wait becomes as long as the connection
// needs: the game slows down instead of losing the other player.
void Netplay::onCorePoll() {
    if (!active() || !coreRuns_ || inCore_) return;
    inCore_ = true;
    const auto called = Clock::now();
    pump();
    bool got = deliver();
    if (host_.dsWireless && !got) {
        const auto gap = called - lastPoll_;
        spins_ = gap < 20us ? spins_ + 1 : 0;
        if (gap > 100us) spent_ = false;
        if (spins_ >= 6 && !spent_) {
            const bool client = dsHost_ >= 0 && lastCmdHeard_ > lastCmdSent_;
            double rtt = 0;
            for (auto& p : peers_) if (p.greeted) rtt = std::max(rtt, p.rtt + 2 * p.jitter);
            const auto until = called + std::chrono::milliseconds(emptyWaits_ >= 5 ? 0 : (int)std::clamp(rtt * 1.5 + 40, 60.0, 250.0));
            while (!got && !wanted()) {
                const double left = ms(until - Clock::now());
                if (left <= 0) break;
                waitSocket(std::clamp((int)left, 1, 5));
                pump();
                got = deliver();
            }
            if (!got) {
                spent_ = true;
                if (!wanted()) emptyWaits_++;
                // A console that follows another one stands still between two packets, inside of the core's frame.
                // Let it run on for a frame, or this thread could not even pause or close the game.
                if (client) {
                    if (emptyWaits_ == 300) dsGoodbye(dsHost_); else dsBreathe();
                    deliver();
                }
            } else emptyWaits_ = 0;
        }
    } else if (got) { spins_ = 0; emptyWaits_ = 0; spent_ = false; }
    lastPoll_ = Clock::now();
    inCore_ = false;
}

// ---------------------------------------------------------------- melonDS DS

// Its packets: time (8, big endian), player (1), type (1: 0 frame, 1 reply, 2 command), then the frame as the DS
// hardware keeps it: 12 bytes with rate at 8, channel at 9 and length at 10, and the 802.11 frame. The core copies
// these into fixed buffers without checks of its own, so everything it would not send itself stops here.
bool Netplay::dsPacketOk(const std::vector<uint8_t>& d) const {
    if (d.size() < 10 || d.size() > 10 + 2000 || d[9] > 2) return false;
    const size_t n = d.size() - 10;
    if (!n) return d[9] == 1 && d[8] < 16;  // "I have no reply"
    if (n < 12 + 10 || (size_t)(d[10 + 10] | d[10 + 11] << 8) != n - 12) return false;
    return d[9] != 1 || (d[8] >= 1 && d[8] <= 15 && n <= 1024);
}

namespace {
std::vector<uint8_t> dsFrame(uint64_t time, uint8_t channel, uint32_t runAhead, uint16_t control, const uint8_t* to, const uint8_t* a2,
                             const uint8_t* a3, const std::vector<uint8_t>& body) {
    std::vector<uint8_t> d;
    for (int i = 7; i >= 0; i--) d.push_back((uint8_t)(time >> (i * 8)));
    d.push_back(0);
    d.push_back(0);
    const size_t len = 24 + body.size();
    for (int i = 0; i < 4; i++) d.push_back((uint8_t)(runAhead >> (i * 8)));
    d.insert(d.end(), {0, 0, 0, 0, 0x14, channel, (uint8_t)len, (uint8_t)(len >> 8), (uint8_t)control, (uint8_t)(control >> 8), 0, 0});
    d.insert(d.end(), to, to + 6);
    d.insert(d.end(), a2, a2 + 6);
    d.insert(d.end(), a3, a3 + 6);
    d.insert(d.end(), {0, 0});
    d.insert(d.end(), body.begin(), body.end());
    return d;
}
}  // namespace

// The end of an exchange without any result, which allows the console to run on for one frame.
void Netplay::dsBreathe() {
    static const uint8_t ack[6] = {3, 9, 0xbf, 0, 0, 3};
    if (dsChannel_) inject_.push_back(dsFrame(dsTime_, dsChannel_, 16700, 0x0218, ack, dsBssid_, dsHostMac_, std::vector<uint8_t>(8)));
}

// A console that disappeared can not say goodbye, and the game would wait for it for ever.
void Netplay::dsGoodbye(int s) {
    if (!host_.dsWireless || !coreRuns_ || !dsChannel_ || !peers_[s].hasMac) return;
    static const uint8_t all[6] = {255, 255, 255, 255, 255, 255}, none[6] = {};
    const uint8_t* mac = s == dsHost_ ? dsHostMac_ : peers_[s].mac;
    const uint8_t* me = memcmp(dsMyMac_, none, 6) ? dsMyMac_ : all;
    inject_.push_back(dsFrame(dsTime_ | 1, dsChannel_, 0, 0x00c0, me, mac, s == dsHost_ ? dsBssid_ : me, {3, 0, 0, 0, 0, 0}));
}
