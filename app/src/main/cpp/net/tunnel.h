// Carries the UDP traffic of an engine with network code of its own over the game channel (channel 1).
// Every remote player is one UDP port on 127.0.0.1. Nothing here listens on another interface.
#pragma once

#include <array>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <mutex>
#include <string>
#include <thread>

namespace dw {

// Channel messages: [slot][flags][payload]. The payload's first byte says what it is.
constexpr int kSlots = 16;
constexpr uint8_t kReliable = 1, kControl = 2;
constexpr uint8_t kDatagram = 1, kHello = 2, kAsk = 3;
constexpr size_t kUnreliableMax = 1200;  // payload, with the first byte
constexpr size_t kDatagramMax = 2048;    // larger ones are no engine's
constexpr size_t kHelloMax = 1024, kControlMax = 4096, kMessageMax = 61 * 1024;

/** Lowers the packet size that ENet offers in its CONNECT and VERIFY_CONNECT commands. True if it changed something. */
bool clampEnet(uint8_t* data, size_t size, uint32_t mtu);

class Tunnel {
public:
    struct Stats { uint64_t out, in, reliable, dropped, bad; };

    /** Takes over [fd], one end of a SOCK_SEQPACKET pair. */
    explicit Tunnel(int fd);
    ~Tunnel();
    Tunnel(const Tunnel&) = delete;
    Tunnel& operator=(const Tunnel&) = delete;

    /**
     * Opens a local port for every slot in [peers]. The engine is at 127.0.0.1:[enginePort], or with 0 it is whoever
     * speaks first and stays so until it has been silent for 3 s. [enetMtu] 0 leaves packets alone. Works once.
     */
    bool route(uint16_t peers, uint16_t enginePort, uint32_t enetMtu);
    /** The local port that stands for a slot, or 0. */
    int port(int slot);
    /** The engine has closed its socket, so the next one to speak is the engine again. */
    void forget();
    /** Slots that get data. Others are added when they speak. */
    void present(int slot, bool on);
    /** The host's answer to guests that ask for the session's details. */
    void offer(std::string hello);
    /** Guest: asks the host until the answer has come. */
    void ask();
    /** "C" + control JSON, "H" + hello, "E" when the session is over, "" after [timeoutMs]. Texts come from outside. */
    std::string next(int timeoutMs);
    Stats stats();

private:
    using Clock = std::chrono::steady_clock;
    void run();
    void fromChannel(const uint8_t* data, size_t size);
    void fromEngine(int slot, uint8_t* message, size_t size, uint16_t port);
    bool send(uint8_t slot, uint8_t flags, uint8_t kind, const void* data, size_t size);
    bool write(const uint8_t* message, size_t size);
    void event(char type, const uint8_t* data, size_t size);
    void end();
    void wake();

    int fd_, wake_ = -1;
    std::thread thread_;
    std::atomic<bool> quit_{false};
    std::mutex lock_;  // everything below
    std::condition_variable changed_;
    std::deque<std::string> events_;
    bool ended_ = false, routed_ = false, asking_ = false;
    std::array<int, kSlots> sockets_;
    std::array<int, kSlots> ports_{};
    std::array<Clock::time_point, kSlots> answered_{};
    uint16_t present_ = 1;
    uint16_t enginePort_ = 0;
    bool learn_ = false;
    std::array<uint16_t, kSlots> learned_{};
    std::array<Clock::time_point, kSlots> heard_{};
    uint32_t enetMtu_ = 0;
    Clock::time_point asked_{};
    std::string offer_;
    Stats stats_{};
};

}  // namespace dw
