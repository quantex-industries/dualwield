// Tests of the multiplayer sessions with small fake cores and a fake network, on any Linux:
//   g++ -std=c++20 -O1 -g -fsanitize=address,undefined -Iapp/src/main/cpp -Iapp/src/main/cpp/third_party/libretro
//       tests/netplay_test.cpp app/src/main/cpp/netplay.cpp -lz -lpthread -o /tmp/netplay_test && /tmp/netplay_test
#include "hub.h"

// ---------------------------------------------------------------- one console, several pads

struct FakeCore {
    std::vector<uint8_t> ram = std::vector<uint8_t>(1 << 20), sram = std::vector<uint8_t>(512, 0xff);
    uint32_t plugged = 1, count = 0;
    void run(const Netplay& net) {
        count++;
        uint32_t x = count * 2654435761u ^ plugged;
        for (unsigned p = 0; p < 4; p++) {
            const NetInput in = net.input(p);
            x = x * 31 + in.buttons;
            for (int a : in.axes) x = x * 31 + (uint8_t)a;
        }
        for (int i = 0; i < 64; i++) {
            uint32_t at = (x = x * 1664525u + 1013904223u) % (uint32_t)ram.size();
            ram[at] = (uint8_t)(ram[at] * 5 + ram[(at + 77) % ram.size()] + x);
        }
        if (count % 50 == 0) sram[x % sram.size()] = (uint8_t)x;
    }
    size_t size() const { return ram.size() + 8; }
    NetHost host() {
        NetHost h;
        h.stateSize = [this] { return size(); };
        h.save = [this](void* p, size_t n) {
            if (n != size()) return false;
            memcpy(p, &count, 4); memcpy((char*)p + 4, &plugged, 4); memcpy((char*)p + 8, ram.data(), ram.size());
            return true;
        };
        h.load = [this](const void* p, size_t n) {
            if (n != size()) return false;
            uint32_t pads;
            memcpy(&count, p, 4); memcpy(&pads, (const char*)p + 4, 4); memcpy(ram.data(), (const char*)p + 8, ram.size());
            CHECK(pads == plugged);
            return true;
        };
        h.memory = [this](unsigned id) -> void* { return id == RETRO_MEMORY_SAVE_RAM ? sram.data() : id == RETRO_MEMORY_SYSTEM_RAM ? ram.data() : nullptr; };
        h.memorySize = [this](unsigned id) -> size_t { return id == RETRO_MEMORY_SAVE_RAM ? sram.size() : id == RETRO_MEMORY_SYSTEM_RAM ? ram.size() : 0; };
        h.plug = [this](unsigned p, bool on) { if (on) plugged |= 1u << p; else plugged &= ~(1u << p); };
        h.core[0] = 1; h.rom[0] = 2; h.options[0] = 3;
        return h;
    }
};

struct Player {
    FakeCore core;
    Netplay net;
    int slot;
    std::mutex m;
    std::vector<std::string> events;
    std::map<uint32_t, uint32_t> trace;  // console frame -> checksum, of the newest state
    std::atomic<int> frames{0}, waits{0};
    std::atomic<bool> quit{false}, paused{false}, corrupt{false}, reset{false};
    std::atomic<uint32_t> count{0};
    std::vector<uint8_t> ownSave;
    double fps;
    std::thread t;

    Player(Hub& hub, int slot, int delay = 0, double fps = 60, std::function<void(NetHost&)> change = {}, int startMs = 0) : slot(slot), fps(fps) {
        for (auto& b : core.sram) b = (uint8_t)(slot + 1);
        ownSave = core.sram;
        t = std::thread([=, this, fd = hub.peer[slot]] {
            std::this_thread::sleep_for(std::chrono::milliseconds(startMs));
            NetHost h = core.host();
            h.event = [this](const std::string& s) { std::lock_guard<std::mutex> l(m); events.push_back(s); if (s == "syncing") trace.clear(); };
            h.interrupted = [this] { return quit || paused; };
            if (change) change(h);
            net.attach(fd, NetMode::Sync, slot, delay, h);
            std::mt19937 rng((unsigned)slot * 7 + 1);
            auto next = Clock::now();
            NetInput in;
            while (!quit) {
                net.setPaused(paused);
                if (rng() % 8 == 0) { in.buttons = (uint16_t)rng(); in.axes[0] = (int8_t)rng(); in.axes[3] = (int8_t)rng(); }
                if (reset.exchange(false)) { core.count = 0; std::fill(core.ram.begin(), core.ram.end(), 0); net.resync("reset"); }
                if (!net.step(in, 8)) { waits++; next = Clock::now(); continue; }
                if (!net.active() && paused) { std::this_thread::sleep_for(5ms); continue; }
                core.run(net);
                net.afterFrame();
                if (corrupt.exchange(false)) core.ram[5] ^= 1;
                frames++;
                count = core.count;
                { std::lock_guard<std::mutex> l(m); trace[core.count] = (uint32_t)crc32(0, core.ram.data(), (uInt)core.ram.size()); }
                next += std::chrono::microseconds((int)(1e6 / this->fps * net.pace()));
                if (Clock::now() - next > 60ms) next = Clock::now(); else std::this_thread::sleep_until(next);
            }
            net.detach();
        });
    }
    void end() { quit = true; if (t.joinable()) t.join(); }
    ~Player() { end(); }
    int seen(const std::string& s) { std::lock_guard<std::mutex> l(m); int n = 0; for (auto& e : events) n += e.rfind(s, 0) == 0; return n; }
    std::string all() { std::lock_guard<std::mutex> l(m); std::string r; for (auto& e : events) r += e + "; "; return r; }
};

template <class F> bool until(F f, int msec) {
    for (int i = 0; i < msec / 5; i++) { if (f()) return true; std::this_thread::sleep_for(5ms); }
    return f();
}

// Frames both have run since the last common state, and how many of them differ.
static std::pair<int, int> compare(Player& a, Player& b) {
    std::scoped_lock l(a.m, b.m);
    int same = 0, differ = 0;
    for (auto& [f, c] : a.trace) if (auto it = b.trace.find(f); it != b.trace.end()) (it->second == c ? same : differ)++;
    return {same, differ};
}

static const char* start2 = "{\"type\":\"start\",\"slot\":%d,\"players\":%d}";
static void startAll(Hub& h) {
    char b[80];
    for (int i = 0; i < (int)h.hub.size(); i++) { snprintf(b, sizeof b, start2, i, (int)h.hub.size()); h.control(i, b); }
}

static void testSync(const char* name, int players, double delay, double jitter, double loss, int seconds, int minFrames) {
    printf("%s\n", name);
    Hub hub(players, delay, jitter, loss);
    startAll(hub);
    std::vector<std::unique_ptr<Player>> p;
    // Clocks of real devices are not equal.
    for (int i = 0; i < players; i++) p.push_back(std::make_unique<Player>(hub, i, 0, 60 + 0.1 * i));
    for (auto& x : p) CHECK(until([&] { return x->seen("synced"); }, 15000));
    const int f0 = p[0]->frames, w0 = p[0]->waits;
    std::this_thread::sleep_for(std::chrono::seconds(seconds));
    const int ran = p[0]->frames - f0;
    for (int i = 1; i < players; i++) {
        auto [same, differ] = compare(*p[0], *p[i]);
        CHECK(same >= minFrames * 9 / 10 && differ == 0);
        CHECK(p[i]->net.foreign() && !p[0]->net.foreign());
    }
    CHECK(ran >= minFrames);
    CHECK(hub.biggestUnreliable <= 1200);
    printf("  %.1f fps, delay %d, %d waits, largest unreliable %zu; host: %s\n", (double)ran / seconds, p[0]->net.delay(), p[0]->waits - w0,
           (size_t)hub.biggestUnreliable, p[0]->all().c_str());
    for (auto& x : p) { x->quit = true; }
}

static void testLife() {
    printf("Leaving, pause, reset, late join, differences\n");
    Hub hub(4, 15, 5, 0.03);
    hub.control(0, "{\"type\":\"start\",\"slot\":0,\"players\":3}");
    Player a(hub, 0), b(hub, 1), c(hub, 2);
    CHECK(until([&] { return a.seen("synced") && b.seen("synced") && c.seen("synced"); }, 10000));
    std::this_thread::sleep_for(1s);

    b.paused = true;
    CHECK(until([&] { return a.seen("paused 1") && c.seen("paused 1"); }, 1000));
    std::this_thread::sleep_for(200ms);
    int f = a.frames;
    std::this_thread::sleep_for(300ms);
    CHECK(a.frames - f <= 1);
    b.paused = false;
    CHECK(until([&] { return a.frames > f + 30; }, 3000));

    a.reset = true;
    CHECK(until([&] { return c.seen("synced") == 2 && b.seen("synced") == 2; }, 3000));
    CHECK(until([&] { return compare(a, b).first > 60; }, 5000));
    CHECK(compare(a, b).second == 0 && compare(a, c).second == 0);

    c.end();
    CHECK(until([&] { return a.seen("left 2") && b.seen("left 2"); }, 2000));
    f = a.frames;
    CHECK(until([&] { return a.frames > f + 60; }, 3000));
    CHECK(compare(a, b).second == 0);

    Player d(hub, 3);
    CHECK(until([&] { return d.seen("synced"); }, 10000));
    CHECK(until([&] { return compare(a, d).first > 60 && compare(b, d).first > 60; }, 5000));
    CHECK(compare(a, d).second == 0 && compare(b, d).second == 0);

    std::this_thread::sleep_for(10s);  // a new state at most every 10 s
    const int synced = b.seen("synced");
    b.corrupt = true;
    CHECK(until([&] { return a.seen("desync"); }, 8000));
    CHECK(until([&] { return b.seen("synced") > synced; }, 12000));
    CHECK(until([&] { return compare(a, b).first > 100; }, 5000));
    CHECK(compare(a, b).second == 0);

    a.end();
    CHECK(until([&] { return b.seen("ended host") && d.seen("ended host"); }, 2000));
    f = b.frames;
    CHECK(until([&] { return b.frames > f + 20; }, 2000));
    CHECK(b.net.foreign());  // still not this player's save
    CHECK(b.core.sram != b.ownSave);
    printf("  host: %s\n  guest: %s\n", a.all().c_str(), b.all().c_str());
}

static void testRefuse() {
    printf("Other game, core or settings\n");
    Hub hub(4, 5, 0, 0);
    startAll(hub);
    Player a(hub, 0);
    Player b(hub, 1, 0, 60, [](NetHost& h) { h.rom[3] ^= 1; });
    Player c(hub, 2, 0, 60, [](NetHost& h) { h.core[3] ^= 1; });
    Player d(hub, 3, 0, 60, [](NetHost& h) { h.options[3] ^= 1; });
    CHECK(until([&] { return b.seen("ended game") && c.seen("ended core") && d.seen("ended settings"); }, 6000));
    const int f = a.frames;
    CHECK(until([&] { return a.frames > f + 60; }, 2000));
    CHECK(!a.seen("syncing"));
    Player* all[] = {&b, &c, &d};
    for (auto* p : all) CHECK(!p->seen("syncing"));
}

// ---------------------------------------------------------------- hostile players

static std::vector<uint8_t> le(std::initializer_list<std::pair<uint64_t, int>> v, uint8_t type) {
    std::vector<uint8_t> b{type};
    for (auto [x, n] : v) for (int i = 0; i < n; i++) b.push_back((uint8_t)(x >> (8 * i)));
    return b;
}
enum { HELLO = 1, WELCOME, REFUSE, PACKET, PAUSE, PING, PONG, INPUT, SYNC, STATE, READY, GO, HASH, DROP, BYE };

static std::vector<uint8_t> noise(std::mt19937& r) {
    std::vector<uint8_t> d(1 + r() % (r() % 10 ? 64 : 3000));
    for (auto& b : d) b = r() % 3 ? (uint8_t)r() : (r() & 1 ? 0 : 255);
    d[0] = (uint8_t)(r() % 17);
    // Often with the right epoch, so that it gets further than the first check.
    if (r() % 2 && d.size() > 5) { d[1] = (uint8_t)(1 + r() % 2); d[2] = d[3] = d[4] = 0; }
    return d;
}

static void testHostile() {
    printf("Hostile guest\n");
    {
        Hub hub(3, 5, 3, 0.02);
        hub.control(0, "{\"type\":\"start\",\"slot\":0,\"players\":2}");
        Player a(hub, 0), b(hub, 1);
        CHECK(until([&] { return a.seen("synced") && b.seen("synced"); }, 10000));
        std::mt19937 r(5);
        // Slot 2 never said hello, but sends everything it likes to both, also states.
        for (int i = 0; i < 6000; i++) {
            auto d = noise(r);
            if (d[0] == HELLO) d[0] = SYNC;
            hub.raw(2, r() % 2, d, r() % 2);
            if (i % 50 == 0) std::this_thread::sleep_for(10ms);
        }
        hub.raw(2, 1, le({{9, 4}, {a.core.size(), 4}, {512, 4}, {100, 4}, {0, 8}, {3, 1}, {3, 1}}, SYNC));
        for (const char* j : {"{", "{\"type\":\"start\",\"slot\":99,\"players\":99999999999}", "{\"type\":\"leave\",\"slot\":-4}", "{\"type\":\"leave\"", "{\"type\":", "\"type\":\"join\"slot\":"}) hub.control(1, j);
        const int f = a.frames;
        CHECK(until([&] { return a.frames > f + 100; }, 5000));
        auto [same, differ] = compare(a, b);
        CHECK(same > 100 && differ == 0);
        CHECK(a.seen("syncing") == 1 && b.seen("syncing") == 1);
    }
    printf("Hostile accepted guest\n");
    {
        Hub hub(2, 1, 0, 0);
        Player a(hub, 0);
        std::vector<uint8_t> hello = le({{0x314e5744, 4}, {1, 1}}, HELLO);
        for (int k = 1; k <= 3; k++) { hello.push_back((uint8_t)k); hello.insert(hello.end(), 31, 0); }
        hub.raw(1, 0, hello);
        CHECK(until([&] { return a.seen("syncing"); }, 8000));
        CHECK(until([&] { hub.raw(1, 0, le({{1, 4}, {1, 1}}, READY)); return a.seen("synced"); }, 3000));
        std::mt19937 r(6);
        for (int i = 0; i < 6000; i++) {
            auto d = noise(r);
            if (d[0] == BYE) d[0] = INPUT;
            hub.raw(1, 0, d);
            if (i % 50 == 0) std::this_thread::sleep_for(10ms);
        }
        hub.raw(1, 0, le({}, BYE));
        const int f = a.frames;
        CHECK(until([&] { return a.frames > f + 60; }, 4000));  // the host plays on
    }
    printf("Hostile host\n");
    std::vector<uint8_t> zeros(1 << 20), bomb(compressBound(8 << 20));
    uLongf small = bomb.size();
    { std::vector<uint8_t> big(8 << 20); compress(bomb.data(), &small, big.data(), big.size()); bomb.resize(small); }
    const uint32_t size = FakeCore().size();
    struct Case { const char* what; std::vector<std::vector<uint8_t>> send; bool ends; };
    auto header = [&](uint32_t raw, uint32_t sram, uint32_t packed, uint8_t delay = 3, uint8_t mask = 3) {
        return le({{1, 4}, {raw, 4}, {sram, 4}, {packed, 4}, {77, 8}, {delay, 1}, {mask, 1}}, SYNC);
    };
    auto chunk = [&](uint32_t at, const std::vector<uint8_t>& d) { auto b = le({{1, 4}, {at, 4}}, STATE); b.insert(b.end(), d.begin(), d.end()); return b; };
    std::vector<Case> cases = {
        {"huge state", {header(0xfffffff0, 512, 100)}, true}, {"other size", {header(size + 1, 512, 100)}, true},
        {"huge save", {header(size, 0x7fffffff, 100)}, true}, {"huge packed", {header(size, 512, 0xffffffff)}, true},
        {"no room for me", {header(size, 512, 100, 3, 1)}, true}, {"delay", {header(size, 512, 100, 255)}, true},
        {"unpacks to more", {header(size, 512, (uint32_t)bomb.size()), chunk(0, bomb)}, true},
        {"garbage", {header(size, 512, 100), chunk(0, std::vector<uint8_t>(100, 7))}, true},
        {"too many bytes", {header(size, 512, 100), chunk(0, std::vector<uint8_t>(101, 7)), chunk(50, std::vector<uint8_t>(50, 7)), le({{1, 4}}, GO)}, false},
    };
    for (auto& c : cases) {
        const int before = failures;
        Hub hub(2, 1, 0, 0);
        Player b(hub, 1);
        for (auto& d : c.send) hub.raw(0, 1, d);  // not joined yet: nothing may be taken
        std::this_thread::sleep_for(100ms);
        CHECK(!b.seen("syncing") && !b.seen("ended"));
        hub.raw(0, 1, le({{3, 2}}, WELCOME));
        for (auto& d : c.send) hub.raw(0, 1, d);
        CHECK(until([&] { return b.seen("ended state"); }, 700) == c.ends);
        CHECK(!b.seen("synced"));
        if (failures > before) printf("  case: %s, %s\n", c.what, b.all().c_str());
    }
    {
        Hub hub(2, 1, 0, 0);
        Player b(hub, 1);
        hub.raw(0, 1, le({{3, 2}}, WELCOME));
        std::mt19937 r(7);
        for (int i = 0; i < 6000 && !b.seen("ended"); i++) {
            auto d = noise(r);
            if (d[0] == BYE || d[0] == REFUSE || (d[0] == SYNC && r() % 50)) d[0] = INPUT;
            hub.raw(0, 1, d);
            if (i % 50 == 0) std::this_thread::sleep_for(10ms);
        }
    }
}

// ---------------------------------------------------------------- cores with packets of their own

// The waiting is copied from melonDS DS 1.4.0 (net/mp.cpp), the game is reduced to its exchanges:
// the host sends a command and waits for the reply, the client answers and waits for the next command.
struct FakeDs {
    Netplay* net;
    bool host;
    int slot;
    retro_netpacket_send_t sendFn = nullptr;
    retro_netpacket_poll_receive_t pollFn = nullptr;
    std::queue<std::vector<uint8_t>> in;
    int exchanges = 0, timeouts = 0, breaths = 0, goodbyes = 0;
    bool linked = true;
    uint64_t time = 1000;

    std::optional<std::vector<uint8_t>> next(bool block) {
        auto pop = [&] { auto d = in.front(); in.pop(); return d; };
        if (!in.empty()) return pop();
        if (!sendFn) return {};
        for (std::clock_t s = std::clock(); std::clock() < s + 25 * CLOCKS_PER_SEC / 1000;) {
            sendFn(RETRO_NETPACKET_FLUSH_HINT, nullptr, 0, RETRO_NETPACKET_BROADCAST);
            pollFn();
            if (!in.empty()) return pop();
            if (!block) return {};
        }
        return {};
    }
    std::vector<uint8_t> frame(uint8_t type, uint8_t aid, size_t len = 60) {
        std::vector<uint8_t> d(10 + 12 + len, 0);
        for (int i = 0; i < 8; i++) d[i] = (uint8_t)(time >> (56 - 8 * i));
        d[8] = aid; d[9] = type;
        d[18] = 0x14; d[19] = 7; d[20] = (uint8_t)len; d[21] = (uint8_t)(len >> 8);
        for (int i = 0; i < 6; i++) d[22 + 10 + i] = d[22 + 16 + i] = (uint8_t)(slot * 16 + i);
        return d;
    }
    void out(const std::vector<uint8_t>& d, uint16_t to) {
        sendFn(RETRO_NETPACKET_UNSEQUENCED | RETRO_NETPACKET_UNRELIABLE | RETRO_NETPACKET_FLUSH_HINT, d.data(), d.size(), to);
    }
    void run() {
        time += 16700;
        if (!sendFn || !linked) return;
        if (host) {
            out(frame(2, 0), RETRO_NETPACKET_BROADCAST);
            while (auto d = next(true)) {
                if ((*d)[9] == 0 && (*d)[22] == 0xc0) { goodbyes++; linked = false; return; }
                if ((*d)[9] == 1) { exchanges++; return; }
            }
            timeouts++;
            return;
        }
        // The hardware timer asks again every 8 us of emulated time, so a silent host would freeze the console.
        for (int tick = 0; tick < 2000; tick++) {
            auto d = next(true);
            if (!d) { timeouts++; continue; }
            if ((*d)[9] == 0 && (*d)[22] == 0xc0) { goodbyes++; linked = false; return; }
            uint32_t ahead;
            memcpy(&ahead, d->data() + 10, 4);
            if (ahead) { breaths++; return; }
            if ((*d)[9] == 2) { exchanges++; out(frame(1, 1), 0); return; }
        }
    }
};

struct DsPlayer {
    Netplay net;
    FakeDs ds;
    std::atomic<bool> quit{false}, paused{false};
    std::atomic<int> frames{0};
    std::mutex m;
    std::vector<std::string> events;
    std::thread t;
    static thread_local FakeDs* me;
    DsPlayer(Hub& hub, int slot, bool wireless = true) : ds{&net, slot == 0, slot} {
        t = std::thread([=, this, fd = hub.peer[slot]] {
            me = &ds;
            retro_netpacket_callback cb{};
            cb.start = [](uint16_t, retro_netpacket_send_t s, retro_netpacket_poll_receive_t p) { me->sendFn = s; me->pollFn = p; };
            cb.stop = [] { me->sendFn = nullptr; me->pollFn = nullptr; };
            cb.receive = [](const void* p, size_t n, uint16_t) { CHECK(n >= 10); me->in.push({(const uint8_t*)p, (const uint8_t*)p + n}); };
            net.setInterface(&cb);
            cb = {};
            NetHost h;
            h.dsWireless = wireless;
            h.event = [this](const std::string& s) { std::lock_guard<std::mutex> l(m); events.push_back(s); };
            h.interrupted = [this] { return quit || paused; };
            net.attach(fd, NetMode::Packet, slot, 0, h);
            while (!quit) {
                net.setPaused(paused);
                if (!net.step({}, 8)) continue;
                if (paused) { std::this_thread::sleep_for(1ms); continue; }
                const auto next = Clock::now() + 16700us;
                ds.run();
                net.afterFrame();
                frames++;
                std::this_thread::sleep_until(next);
            }
            net.detach();
        });
    }
    void end() { quit = true; if (t.joinable()) t.join(); }
    ~DsPlayer() { end(); }
    int seen(const std::string& s) { std::lock_guard<std::mutex> l(m); int n = 0; for (auto& e : events) n += e.rfind(s, 0) == 0; return n; }
};
thread_local FakeDs* DsPlayer::me = nullptr;

static void testDs(double delay, double jitter, double loss) {
    Hub hub(2, delay, jitter, loss);
    startAll(hub);
    DsPlayer a(hub, 0), b(hub, 1);
    CHECK(until([&] { return a.seen("joined 1") && b.seen("joined 0"); }, 3000));
    std::this_thread::sleep_for(500ms);
    const int e0 = a.ds.exchanges, t0 = a.ds.timeouts;
    std::this_thread::sleep_for(4s);
    const int e = a.ds.exchanges - e0, lost = a.ds.timeouts - t0;
    printf("  DS exchanges, round trip %3.0f ms, loss %2.0f%%: %.1f per second (a console makes 60), %d failed\n", delay * 2 + jitter, loss * 100, e / 4.0, lost);
    if (!loss) CHECK(e > 10 && lost == 0);

    // The client is inside of its frame when the host stops; it must come out of it.
    a.paused = true;
    CHECK(until([&] { return b.seen("paused 0"); }, 1000));
    std::this_thread::sleep_for(300ms);
    int f = b.frames;
    std::this_thread::sleep_for(200ms);
    CHECK(b.frames - f <= 1);
    a.paused = false;
    int x = a.ds.exchanges;
    CHECK(until([&] { return a.ds.exchanges > x + 5; }, 3000));
    // Host gone: the client's game must run on, not freeze.
    a.end();
    CHECK(until([&] { return b.seen("ended host"); }, 1000));
    f = b.frames;
    CHECK(until([&] { return b.frames > f + 20; }, 1500));
}

static void testDsLeave() {
    Hub hub(2, 5, 0, 0);
    startAll(hub);
    DsPlayer a(hub, 0), b(hub, 1);
    CHECK(until([&] { return a.ds.exchanges > 5; }, 3000));
    b.end();
    CHECK(until([&] { return a.ds.goodbyes == 1; }, 2000));
    int f = a.frames;
    CHECK(until([&] { return a.frames > f + 20; }, 1500));

    printf("Hostile DS packets\n");
    Hub bad(2, 0, 0, 0);
    DsPlayer c(bad, 0);
    std::vector<uint8_t> hello = le({{0x314e5744, 4}, {0, 1}}, HELLO);
    hello.insert(hello.end(), 96, 0);
    bad.raw(1, 0, hello);
    CHECK(until([&] { return c.seen("joined 1"); }, 2000));
    FakeDs forge{};
    forge.slot = 1;
    std::atomic<int> got{0};
    auto sendDs = [&](std::vector<uint8_t> d) { d.insert(d.begin(), PACKET); bad.raw(1, 0, d); };
    const int before = c.ds.exchanges;
    sendDs(forge.frame(1, 0));               // player 0 would write in front of the core's buffer
    sendDs(forge.frame(1, 16));
    sendDs(forge.frame(1, 200));
    sendDs(forge.frame(1, 1, 1100));         // longer than its place
    { auto d = forge.frame(1, 1); d[20] = 0xff; d[21] = 0xff; sendDs(d); }  // says it is longer than it is
    { auto d = forge.frame(3, 1); sendDs(d); }
    sendDs(std::vector<uint8_t>(9, 1));
    sendDs(std::vector<uint8_t>(3000, 1));
    std::this_thread::sleep_for(600ms);
    CHECK(c.ds.exchanges == before);
    sendDs(forge.frame(1, 1));
    CHECK(until([&] { return c.ds.exchanges == before + 1; }, 1000));
}

int main() {
    setvbuf(stdout, nullptr, _IOLBF, 0);
    Sha256 s;
    s.add("a", 1); s.add("bc", 2);
    const NetHash h = s.done();
    CHECK(h[0] == 0xba && h[1] == 0x78 && h[31] == 0xad);
    for (int n : {0, 55, 56, 63, 64, 65, 119, 120, 1000}) {  // the same in one piece and byte by byte
        std::vector<uint8_t> d((size_t)n, 'x');
        Sha256 a, b;
        a.add(d.data(), d.size());
        for (auto& c : d) b.add(&c, 1);
        CHECK(a.done() == b.done());
    }
    testSync("Two players, one home", 2, 2, 2, 0, 6, 340);
    testSync("Two players, 60 ms round trip, 5% loss, reordering", 2, 25, 10, 0.05, 15, 850);
    testSync("Three players, 80 ms, 10% loss", 3, 30, 15, 0.10, 12, 640);
    testSync("Two players, 250 ms, 20% loss", 2, 110, 30, 0.20, 10, 350);
    testLife();
    testRefuse();
    testHostile();
    printf("DS wireless\n");
    testDs(1, 1, 0);
    testDs(8, 2, 0);
    testDs(20, 5, 0);
    testDs(45, 10, 0);
    testDs(20, 5, 0.05);
    testDsLeave();
    printf(failures ? "%d checks FAILED\n" : "All passed\n", failures);
    return failures != 0;
}
