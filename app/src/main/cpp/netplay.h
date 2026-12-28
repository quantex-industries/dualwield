// Multiplayer sessions for libretro cores, over the "game channel" of the network service: a SOCK_SEQPACKET socket
// where every datagram is [slot][flags][payload]. Two ways to play:
//  - Packet: the core emulates its console's own wireless or cable and sends packets itself (libretro netpacket).
//    Every player has an own console and an own save.
//  - Sync: one console with several controllers. Every device runs the same game from the same state and only the
//    inputs travel. A frame runs when the inputs of all players for it are there, so a slow network stalls the game
//    but never makes it differ. Slot 0 hosts: it owns the state and the save, and passes inputs on.
// Everything here runs on the emulation thread. Nothing is Android specific, see tests/netplay_test.cpp.
#pragma once
#include <libretro.h>

#include <array>
#include <chrono>
#include <cstdint>
#include <deque>
#include <functional>
#include <map>
#include <string>
#include <vector>

struct NetInput {
    uint16_t buttons = 0;
    int8_t axes[4]{};
    bool operator==(const NetInput&) const = default;
};

enum class NetMode : uint8_t { Packet = 0, Sync = 1 };
using NetHash = std::array<uint8_t, 32>;

/// What a session needs from the host and its core.
struct NetHost {
    std::function<size_t()> stateSize;
    std::function<bool(void*, size_t)> save;
    std::function<bool(const void*, size_t)> load;
    std::function<void*(unsigned)> memory;          // RETRO_MEMORY_*
    std::function<size_t(unsigned)> memorySize;
    std::function<void(unsigned, bool)> plug;       // controller in this port or not
    std::function<void(const std::string&)> event;  // see Netplay::attach
    std::function<bool()> interrupted;              // the emulation thread is wanted elsewhere
    bool dsWireless = false;     // the core is melonDS DS: check its packets, and help it through long waits
    bool sharedPad = false;      // the console has one controller: everybody holds it
    bool fixedStateSize = true;  // a received state must be exactly as large as our own
    uint16_t buttonMask = 0xffff;
    NetHash core{}, rom{}, options{};  // must be equal on all devices; zero in Packet mode where it may differ
};

struct Sha256 {
    Sha256();
    void add(const void* data, size_t size);
    NetHash done();
private:
    void block(const uint8_t* p);
    uint32_t h_[8];
    uint8_t buf_[64];
    uint64_t size_ = 0;
};
NetHash netHashFile(const std::string& path);

/// Settings that change only the picture on this screen, so players may choose them freely in a Sync session.
bool netCosmeticOption(const std::string& key);

class Netplay {
public:
    using Clock = std::chrono::steady_clock;
    static constexpr int kPorts = 4, kSlots = 16;
    static constexpr int kWarmFrames = 130;  // cores can take a state only when the game really runs

    ~Netplay();
    void setInterface(const retro_netpacket_callback* cb);  // copied: cores pass a temporary
    bool hasInterface() const { return hasCb_; }
    const char* protocol() const { return cb_.protocol_version; }

    /// Takes over the socket. delay: input delay in frames, 0 = from the ping. Events (text):
    /// "waiting" (for the host), "joined S", "left S", "refused S why", "syncing", "synced DELAY", "delay D", "paused S", "unpaused",
    /// "stalled S", "resumed", "desync FRAME", "ended why". S is the slot of the player it is about.
    void attach(int fd, NetMode mode, int slot, int delay, NetHost host);
    void detach();
    bool active() const { return fd_ >= 0; }
    bool sync() const { return active() && mode_ == NetMode::Sync; }
    /// True once this device plays with the state of somebody else: its battery save must not be written.
    bool foreign() const { return foreign_; }

    /// Before every frame. False: do not run one now (it has waited up to waitMs), call again.
    bool step(const NetInput& local, int waitMs);
    void afterFrame();
    NetInput input(unsigned port) const { return port < kPorts ? latched_[port] : NetInput{}; }
    /// Where the pads of a Sync session come from; before it starts the local player has the first port.
    bool drives() const { return sync() || foreign_; }
    void setPaused(bool on);
    bool held() const { return held_; }     // waiting for something slow, so sound can be turned off
    double pace() const;                    // factor for the length of a frame, to stay next to the others
    void resync(const char* why);           // the host's state changed (reset): give it to everybody
    int delay() const { return delay_; }
    int slot() const { return slot_; }

private:
    enum Msg : uint8_t { HELLO = 1, WELCOME, REFUSE, PACKET, PAUSE, PING, PONG, INPUT, SYNC, STATE, READY, GO, HASH, DROP, BYE };
    enum class Phase { Open, Hello, Waiting, Loading, Running, Ended };
    struct Peer {
        bool known = false, greeted = false, ready = false, refused = false, paused = false;
        double rtt = 0, jitter = 0;
        int pongs = 0, mismatches = 0;
        float slack = 0;
        uint8_t stalls = 0;
        uint32_t ack[kPorts]{};
        size_t sent = 0;                    // of the packed state
        Clock::time_point heard{}, packet{};
        uint8_t mac[6]{};                   // of the emulated DS
        bool hasMac = false;
    };
    struct Out { std::vector<uint8_t> data; };
    struct In { int from; std::vector<uint8_t> data; Clock::time_point at; };

    void pump();
    void flush();
    void handle(int from, uint8_t flags, const uint8_t* p, size_t n);
    void control(const std::string& json);
    void send(int to, bool reliable, std::vector<uint8_t> payload);
    bool sendNow(const std::vector<uint8_t>& datagram);
    void waitSocket(int ms);
    void sayHello();
    void onHello(int from, const uint8_t* p, size_t n);
    void refuse(int slot, uint8_t why);
    void welcomeAll();
    void leave(int slot);
    void end(const char* why, bool tell);
    void event(const std::string& s) { if (host_.event) host_.event(s); }
    int pausedBy() const;
    void pings();

    // Sync
    bool stepSync(const NetInput& local, int waitMs);
    void beginSync();
    void pushState();
    void onSync(const uint8_t* p, size_t n);
    void onState(const uint8_t* p, size_t n);
    bool applyState();
    bool loadState(std::vector<uint8_t>& raw);
    void start(uint8_t mask);
    void onInput(int from, const uint8_t* p, size_t n);
    void sendInputs();
    void produce(const NetInput& local);
    bool complete(uint32_t frame) const;
    int missing(uint32_t frame) const;
    int pickDelay() const;
    void adapt();
    uint64_t memoryHash() const;
    void compareHashes();

    // Packet
    static void RETRO_CALLCONV coreSend(int flags, const void* buf, size_t len, uint16_t client);
    static void RETRO_CALLCONV corePoll();
    void onCoreSend(int flags, const void* buf, size_t len, uint16_t client);
    void onCorePoll();
    bool deliver();
    void startCore();
    void stopCore();
    bool dsPacketOk(const std::vector<uint8_t>& d) const;
    void dsBreathe();
    void dsGoodbye(int slot);
    bool wanted() const;
    void runLate();

    int fd_ = -1, slot_ = 0, delay_ = 2, players_ = 0;
    bool autoDelay_ = true, foreign_ = false, held_ = false, localPause_ = false, eof_ = false;
    NetMode mode_ = NetMode::Packet;
    Phase phase_ = Phase::Open;
    NetHost host_;
    Peer peers_[kSlots];
    std::deque<Out> outq_;
    std::vector<uint8_t> rx_;
    int ran_ = 0;
    Clock::time_point lastHello_{}, firstGreeting_{}, lastPing_{}, lastInputs_{}, phaseStart_{}, stallStart_{};
    int shownPause_ = -1;
    bool shownStall_ = false;

    // Sync
    static constexpr uint32_t kRing = 256, kAhead = 64;
    uint32_t epoch_ = 0, frame_ = 0, delayFrame_ = 0;
    uint8_t mask_ = 0;
    NetInput ring_[kPorts][kRing], latched_[kPorts], lastLocal_;
    uint32_t have_[kPorts]{}, dropAt_[kPorts]{};
    std::vector<uint8_t> packed_;             // the state: sent by the host, received by a guest
    size_t packedSize_ = 0, rawSize_ = 0, sramSize_ = 0, got_ = 0;
    uint64_t packedHash_ = 0;
    std::map<uint32_t, uint64_t> hashes_;
    std::map<uint32_t, uint64_t> theirs_[kPorts];
    float slack_ = 0;
    uint8_t stalls_ = 0;
    int windowStalls_ = 0;
    uint32_t windowStart_ = 0, calmSince_ = 0;
    float lowSlack_ = 99;
    bool counted_ = false;
    Clock::time_point lastResync_{};
    bool wantSync_ = false, applied_ = false;
    size_t outBytes_ = 0;

    // Packet
    retro_netpacket_callback cb_{};
    bool hasCb_ = false, coreRuns_ = false;
    std::deque<In> inq_;
    size_t inqBytes_ = 0;
    bool inCore_ = false, spent_ = false;
    struct Late { bool control; int from; std::vector<uint8_t> data; };
    std::deque<Late> late_;                   // arrived while the core was running
    int spins_ = 0, emptyWaits_ = 0;
    Clock::time_point lastPoll_{}, lastCmdSent_{}, lastCmdHeard_{};
    uint64_t dsTime_ = 0;
    uint8_t dsChannel_ = 0, dsHostMac_[6]{}, dsBssid_[6]{}, dsMyMac_[6]{};
    int dsHost_ = -1;
    std::deque<std::vector<uint8_t>> inject_;
};
