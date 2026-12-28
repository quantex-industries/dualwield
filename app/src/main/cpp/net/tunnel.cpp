#include "tunnel.h"

#include <arpa/inet.h>
#include <cerrno>
#include <cstring>
#include <netinet/in.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <unistd.h>

namespace dw {

namespace {

sockaddr_in loopback(uint16_t port) {
    sockaddr_in a{};
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    a.sin_port = htons(port);
    return a;
}

uint16_t get16(const uint8_t* p) { return static_cast<uint16_t>(p[0] << 8 | p[1]); }
uint32_t get32(const uint8_t* p) { return uint32_t(p[0]) << 24 | uint32_t(p[1]) << 16 | uint32_t(p[2]) << 8 | p[3]; }

}  // namespace

bool clampEnet(uint8_t* data, size_t size, uint32_t mtu) {
    // Sizes of ENet 1.3's commands, and where those that carry data keep its length.
    static constexpr uint8_t sizes[16] = {0, 8, 48, 44, 8, 4, 6, 8, 24, 8, 12, 16, 24};
    static constexpr uint8_t lengths[16] = {0, 0, 0, 0, 0, 0, 4, 6, 6, 6, 0, 0, 6};
    if (size < 4) return false;
    const uint16_t head = get16(data);
    if (head & 0x4000) return false;  // compressed
    bool changed = false;
    for (size_t at = head & 0x8000 ? 4 : 2; at < size;) {
        const uint8_t type = data[at] & 15;
        if (!sizes[type] || size - at < sizes[type]) break;
        if (type == 2 || type == 3) {
            uint8_t* p = data + at + 8;
            if (get32(p) > mtu) {
                const uint32_t v = htonl(mtu);
                memcpy(p, &v, 4);
                changed = true;
            }
        }
        const size_t more = lengths[type] ? get16(data + at + lengths[type]) : 0;
        at += sizes[type] + more;
    }
    return changed;
}

Tunnel::Tunnel(int fd) : fd_(fd), wake_(eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC)) {
    sockets_.fill(-1);
    thread_ = std::thread([this] { run(); });
}

Tunnel::~Tunnel() {
    quit_ = true;
    wake();
    thread_.join();
    for (int s : sockets_) if (s >= 0) close(s);
    if (wake_ >= 0) close(wake_);
    if (fd_ >= 0) close(fd_);
}

void Tunnel::wake() {
    const uint64_t one = 1;
    (void)!::write(wake_, &one, sizeof one);
}

bool Tunnel::route(uint16_t peers, uint16_t enginePort, uint32_t enetMtu) {
    std::lock_guard guard(lock_);
    if (routed_ || ended_ || !peers) return false;
    std::array<int, kSlots> opened;
    opened.fill(-1);
    bool ok = true;
    for (int i = 0; i < kSlots && ok; i++) {
        if (!(peers >> i & 1)) continue;
        const int s = opened[i] = socket(AF_INET, SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
        sockaddr_in me = loopback(0);
        socklen_t length = sizeof me;
        ok = s >= 0 && bind(s, reinterpret_cast<sockaddr*>(&me), sizeof me) == 0 &&
             getsockname(s, reinterpret_cast<sockaddr*>(&me), &length) == 0;
        if (!ok) break;
        const int buffer = 1 << 20;
        setsockopt(s, SOL_SOCKET, SO_RCVBUF, &buffer, sizeof buffer);
        setsockopt(s, SOL_SOCKET, SO_SNDBUF, &buffer, sizeof buffer);
        ports_[i] = ntohs(me.sin_port);
        if (enginePort) {
            // From here on the kernel drops what other programs on this device send to the port.
            const sockaddr_in engine = loopback(enginePort);
            ok = connect(s, reinterpret_cast<const sockaddr*>(&engine), sizeof engine) == 0;
        }
    }
    if (!ok) {
        for (int s : opened) if (s >= 0) close(s);
        ports_.fill(0);
        return false;
    }
    sockets_ = opened;
    enginePort_ = enginePort;
    learn_ = enginePort == 0;
    enetMtu_ = enetMtu;
    routed_ = true;
    wake();
    return true;
}

int Tunnel::port(int slot) {
    std::lock_guard guard(lock_);
    return slot >= 0 && slot < kSlots ? ports_[slot] : 0;
}

void Tunnel::forget() {
    std::lock_guard guard(lock_);
    learned_.fill(0);
}

void Tunnel::present(int slot, bool on) {
    if (slot < 0 || slot >= kSlots) return;
    std::lock_guard guard(lock_);
    const auto bit = static_cast<uint16_t>(1 << slot);
    present_ = static_cast<uint16_t>(on ? present_ | bit : present_ & ~bit);
}

void Tunnel::offer(std::string hello) {
    if (hello.size() > kHelloMax) return;
    std::lock_guard guard(lock_);
    offer_ = std::move(hello);
}

void Tunnel::ask() {
    std::lock_guard guard(lock_);
    asking_ = true;
    asked_ = {};
    wake();
}

std::string Tunnel::next(int timeoutMs) {
    std::unique_lock guard(lock_);
    changed_.wait_for(guard, std::chrono::milliseconds(timeoutMs), [this] { return ended_ || !events_.empty(); });
    if (events_.empty()) return ended_ ? "E" : "";
    std::string e = std::move(events_.front());
    events_.pop_front();
    return e;
}

Tunnel::Stats Tunnel::stats() {
    std::lock_guard guard(lock_);
    return stats_;
}

void Tunnel::event(char type, const uint8_t* data, size_t size) {
    if (events_.size() >= 64) events_.pop_front();
    std::string e(1, type);
    e.append(reinterpret_cast<const char*>(data), size);
    events_.push_back(std::move(e));
    changed_.notify_all();
}

void Tunnel::end() {
    ended_ = true;
    changed_.notify_all();
}

bool Tunnel::write(const uint8_t* message, size_t size) {
    const ssize_t n = ::send(fd_, message, size, MSG_DONTWAIT | MSG_NOSIGNAL);
    if (n == static_cast<ssize_t>(size)) return true;
    if (n < 0 && (errno == EPIPE || errno == ECONNRESET || errno == ENOTCONN)) end();
    stats_.dropped++;  // The channel is full. Games and ENet cope with loss, but not with a wait here.
    return false;
}

bool Tunnel::send(uint8_t slot, uint8_t flags, uint8_t kind, const void* data, size_t size) {
    uint8_t message[3 + kHelloMax];
    if (size > kHelloMax) return false;
    message[0] = slot;
    message[1] = flags;
    message[2] = kind;
    if (size) memcpy(message + 3, data, size);
    return write(message, size + 3);
}

void Tunnel::fromChannel(const uint8_t* data, size_t size) {
    if (size < 3) { stats_.bad++; return; }
    if (data[1] & kControl) {  // from the service itself, with any slot
        if (size - 2 <= kControlMax) event('C', data + 2, size - 2); else stats_.bad++;
        return;
    }
    const int slot = data[0];
    if (slot >= kSlots) { stats_.bad++; return; }
    const uint8_t* body = data + 3;
    const size_t length = size - 3;
    switch (data[2]) {
        case kDatagram: {
            if (!length || length > kDatagramMax || sockets_[slot] < 0) { stats_.bad++; return; }
            present_ = static_cast<uint16_t>(present_ | 1 << slot);
            const uint16_t port = learn_ ? learned_[slot] : enginePort_;
            if (!port) { stats_.dropped++; return; }
            const sockaddr_in to = loopback(port);
            const ssize_t n = learn_ ? sendto(sockets_[slot], body, length, MSG_DONTWAIT, reinterpret_cast<const sockaddr*>(&to), sizeof to)
                                     : ::send(sockets_[slot], body, length, MSG_DONTWAIT);
            if (n < 0) stats_.dropped++; else stats_.in++;
            return;
        }
        case kAsk: {
            const auto now = Clock::now();
            if (offer_.empty() || slot == 0 || now - answered_[slot] < std::chrono::milliseconds(200)) return;
            answered_[slot] = now;
            present_ = static_cast<uint16_t>(present_ | 1 << slot);
            send(data[0], kReliable, kHello, offer_.data(), offer_.size());
            return;
        }
        case kHello:
            if (slot != 0 || !asking_ || !length || length > kHelloMax) { stats_.bad++; return; }
            asking_ = false;
            event('H', body, length);
            return;
        default: stats_.bad++;
    }
}

/** [message] has room for the three bytes of the head before the datagram. */
void Tunnel::fromEngine(int slot, uint8_t* message, size_t size, uint16_t port) {
    if (!size || size > kDatagramMax) { stats_.bad++; return; }
    if (learn_) {
        const auto now = Clock::now();
        if (learned_[slot] != port) {
            if (learned_[slot] && now - heard_[slot] < std::chrono::seconds(3)) { stats_.bad++; return; }
            learned_[slot] = port;
        }
        heard_[slot] = now;
    }
    if (!(present_ >> slot & 1)) return;
    if (enetMtu_) clampEnet(message + 3, size, enetMtu_);
    const bool large = size + 1 > kUnreliableMax;
    message[0] = static_cast<uint8_t>(slot);
    message[1] = large ? kReliable : 0;
    message[2] = kDatagram;
    if (write(message, size + 3)) { stats_.out++; if (large) stats_.reliable++; }
}

void Tunnel::run() {
    std::string buffer(kMessageMax, '\0');
    auto* data = reinterpret_cast<uint8_t*>(buffer.data());
    while (!quit_) {
        pollfd fds[2 + kSlots];
        int slots[2 + kSlots];
        nfds_t count = 0;
        int timeout = -1;
        {
            std::lock_guard guard(lock_);
            if (asking_ && !ended_) {
                const auto now = Clock::now();
                if (now - asked_ >= std::chrono::milliseconds(500)) {
                    asked_ = now;
                    send(0, kReliable, kAsk, nullptr, 0);
                }
                timeout = static_cast<int>(std::chrono::duration_cast<std::chrono::milliseconds>(asked_ - now).count()) + 501;
            }
            fds[count] = {wake_, POLLIN, 0}; slots[count++] = -1;
            if (!ended_) {
                fds[count] = {fd_, POLLIN, 0}; slots[count++] = -2;
                for (int i = 0; i < kSlots; i++) if (sockets_[i] >= 0) { fds[count] = {sockets_[i], POLLIN, 0}; slots[count++] = i; }
            }
        }
        if (poll(fds, count, timeout) <= 0) continue;
        std::lock_guard guard(lock_);
        for (nfds_t f = 0; f < count; f++) {
            if (!fds[f].revents) continue;
            if (slots[f] == -1) {
                uint64_t v;
                (void)!read(wake_, &v, sizeof v);
            } else if (slots[f] == -2) {
                for (int i = 0; i < 64 && !ended_; i++) {
                    const ssize_t n = recv(fd_, data, kMessageMax, MSG_DONTWAIT | MSG_TRUNC);
                    if (n < 0 && errno == EINTR) continue;
                    if (n < 0 && errno == EAGAIN) break;
                    if (n <= 0) end();
                    else if (static_cast<size_t>(n) > kMessageMax) stats_.bad++;
                    else fromChannel(data, static_cast<size_t>(n));
                }
            } else {
                for (int i = 0; i < 64 && !ended_; i++) {
                    sockaddr_in from{};
                    socklen_t length = sizeof from;
                    const ssize_t n = recvfrom(fds[f].fd, data + 3, kDatagramMax, MSG_DONTWAIT | MSG_TRUNC,
                                               reinterpret_cast<sockaddr*>(&from), &length);
                    if (n < 0) {
                        if (errno == EAGAIN) break;
                        continue;  // ECONNREFUSED: the engine is not listening yet
                    }
                    fromEngine(slots[f], data, static_cast<size_t>(n), ntohs(from.sin_port));
                }
            }
        }
    }
}

}  // namespace dw
