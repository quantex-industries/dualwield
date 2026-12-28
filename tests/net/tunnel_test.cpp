// Tests of the UDP tunnel with the engines' own network code. Runs on Linux, see run.sh.
#include "tunnel.h"

#include <arpa/inet.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <map>
#include <memory>
#include <poll.h>
#include <random>
#include <sys/socket.h>
#include <sys/wait.h>
#include <unistd.h>
#include <vector>

#include "network/room.h"
#include "network/room_member.h"
#include <enet/enet.h>

extern "C" {
#include "native/net/net.h"
extern const NcNetBackend nc_net_nat = {}, nc_net_all = {};  // not part of the test
}

using namespace std::chrono_literals;
using Clock = std::chrono::steady_clock;
#define CHECK(x) do { if (!(x)) { printf("FAILED %s:%d: %s\n", __FILE__, __LINE__, #x); fflush(stdout); _exit(1); } } while (0)

/** The network service and the internet: hands messages between the players, and loses, delays and swaps the unreliable ones. */
class Relay {
public:
    Relay(int players, double loss, int delayMs, int jitterMs) : loss_(loss), delay_(delayMs), jitter_(jitterMs) {
        for (int i = 0; i < players; i++) {
            int p[2];
            CHECK(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, p) == 0);
            mine.push_back(p[0]); theirs.push_back(p[1]);
        }
        thread_ = std::thread([this] { run(); });
    }
    ~Relay() { quit_ = true; thread_.join(); for (int f : mine) if (f >= 0) close(f); }
    std::vector<int> mine, theirs;
    std::atomic<size_t> largest{0};
    std::atomic<int> reliable{0}, lost{0}, moved{0};
private:
    struct Item { Clock::time_point at; int to; std::vector<uint8_t> data; };
    void run() {
        std::mt19937 random(7);
        std::multimap<Clock::time_point, Item> wire;
        std::map<std::pair<int, int>, Clock::time_point> last;
        std::vector<uint8_t> b(70000);
        while (!quit_) {
            std::vector<pollfd> f;
            for (int m : mine) f.push_back({m, POLLIN, 0});
            poll(f.data(), f.size(), 1);
            for (size_t from = 0; from < mine.size(); from++) for (;;) {
                const ssize_t n = recv(mine[from], b.data(), b.size(), MSG_DONTWAIT);
                if (n <= 0) break;
                CHECK(n >= 3);
                const bool sure = b[1] & 1;
                CHECK(!(b[1] & 2));
                if (sure) reliable++; else { CHECK(n - 2 <= 1200); largest = std::max<size_t>(largest, n - 2); }
                CHECK(n - 2 <= 60 * 1024);
                for (size_t to = 0; to < mine.size(); to++) {
                    if (to == from || (b[0] != 255 && b[0] != to)) continue;
                    if (!sure && std::uniform_real_distribution<>(0, 1)(random) < loss_) { lost++; continue; }
                    Item item{{}, int(to), {b.begin(), b.begin() + n}};
                    item.data[0] = uint8_t(from);
                    auto at = Clock::now() + std::chrono::milliseconds(delay_ + (jitter_ ? random() % jitter_ : 0));
                    auto& before = last[{int(from), int(to)}];
                    if (sure) at = std::max(at, before); else if (at < before) moved++;
                    before = std::max(before, at);
                    wire.emplace(at, std::move(item));
                }
            }
            while (!wire.empty() && wire.begin()->first <= Clock::now()) {
                const auto& i = wire.begin()->second;
                send(mine[i.to], i.data.data(), i.data.size(), MSG_NOSIGNAL | MSG_DONTWAIT);
                wire.erase(wire.begin());
            }
        }
    }
    double loss_; int delay_, jitter_;
    std::atomic<bool> quit_{false};
    std::thread thread_;
};

static int udp(uint16_t* port, uint32_t address = INADDR_LOOPBACK) {
    const int s = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    sockaddr_in a{}; a.sin_family = AF_INET; a.sin_addr.s_addr = htonl(address);
    CHECK(bind(s, (sockaddr*)&a, sizeof a) == 0);
    socklen_t n = sizeof a; getsockname(s, (sockaddr*)&a, &n); *port = ntohs(a.sin_port);
    timeval t{0, 300000}; setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &t, sizeof t);
    return s;
}
static void put(int s, uint16_t port, const std::string& d) {
    sockaddr_in a{}; a.sin_family = AF_INET; a.sin_addr.s_addr = htonl(INADDR_LOOPBACK); a.sin_port = htons(port);
    sendto(s, d.data(), d.size(), 0, (sockaddr*)&a, sizeof a);
}
static std::string get(int s, uint16_t* from = nullptr) {
    char b[70000]; sockaddr_in a{}; socklen_t l = sizeof a;
    const ssize_t n = recvfrom(s, b, sizeof b, 0, (sockaddr*)&a, &l);
    if (from) *from = ntohs(a.sin_port);
    return n < 0 ? "<none>" : std::string(b, n);
}
static uint16_t freePort() { uint16_t p; close(udp(&p)); return p; }

static void clampTest() {
    std::vector<uint8_t> p(4 + 8 + 48, 0);
    p[0] = 0x8f; p[4] = 1; p[12] = 0x82; p[20 + 2] = 0x05; p[20 + 3] = 0x70;  // an acknowledgement, then CONNECT with 1392
    CHECK(dw::clampEnet(p.data(), p.size(), 1100) && p[22] == 0x04 && p[23] == 0x4c);
    CHECK(!dw::clampEnet(p.data(), p.size(), 1100));
    std::mt19937 random(1);
    for (int i = 0; i < 300000; i++) {  // the address sanitizer watches
        std::unique_ptr<uint8_t[]> g(new uint8_t[random() % 90 + 1]);
        const size_t n = random() % 90 + 1;
        g.reset(new uint8_t[n]);
        for (size_t k = 0; k < n; k++) g[k] = random();
        if (i & 1 && n > 4) { g[0] &= 0xbf; g[(g[0] & 0x80) ? 4 : 2] = 2 + (i & 2) / 2; }
        dw::clampEnet(g.get(), n, 1100);
    }
}

static void rawTest() {
    int p[2]; CHECK(socketpair(AF_UNIX, SOCK_SEQPACKET, 0, p) == 0);
    timeval t{0, 700000}; setsockopt(p[0], SOL_SOCKET, SO_RCVTIMEO, &t, sizeof t);
    auto say = [&](std::string m) { CHECK(send(p[0], m.data(), m.size(), 0) == (ssize_t)m.size()); };
    auto hear = [&] { char b[70000]; const ssize_t n = recv(p[0], b, sizeof b, 0); return n < 0 ? std::string("<none>") : std::string(b, n); };
    dw::Tunnel tunnel(p[1]);
    CHECK(tunnel.next(20).empty());
    say(std::string("\xff\x03{\"type\":\"start\",\"slot\":1,\"players\":2}"));
    CHECK(tunnel.next(500) == "C{\"type\":\"start\",\"slot\":1,\"players\":2}");
    // The host's details: asked for until they come, and only slot 0 may answer.
    say(std::string("\x00\x01\x02" "early", 8));
    CHECK(tunnel.next(100).empty());
    tunnel.ask();
    CHECK(hear() == std::string("\x00\x01\x03", 3) && hear() == std::string("\x00\x01\x03", 3));
    say(std::string("\x02\x01\x02" "wrong", 8));
    say(std::string("\x00\x01\x02", 3) + std::string(5000, 'x'));
    say(std::string("\x00\x01\x02" "right", 8));
    CHECK(tunnel.next(500) == "Hright");
    say(std::string("\x00\x01\x02" "twice", 8));
    CHECK(tunnel.next(100).empty());
    // A guest: the engine speaks first.
    CHECK(tunnel.route(1, 0, 0) && !tunnel.route(1, 0, 0) && tunnel.port(0) && !tunnel.port(1) && !tunnel.port(99));
    uint16_t mine, other, from;
    const int engine = udp(&mine), stranger = udp(&other);
    say(std::string("\x00\x00\x01" "nobody there yet", 19));
    put(engine, tunnel.port(0), "hello");
    std::string m = hear();
    while (m == std::string("\x00\x01\x03", 3)) m = hear();
    CHECK(m == std::string("\x00\x00\x01" "hello", 8));
    put(stranger, tunnel.port(0), "me too");
    CHECK(hear() == "<none>");
    say(std::string("\x00\x00\x01" "back", 7));
    CHECK(get(engine, &from) == "back" && from == tunnel.port(0) && get(stranger) == "<none>");
    // Large, oversized, empty and senseless.
    put(engine, tunnel.port(0), std::string(1199, 'a')); m = hear(); CHECK(m.size() == 1202 && m[1] == 0);
    put(engine, tunnel.port(0), std::string(1200, 'a')); m = hear(); CHECK(m.size() == 1203 && m[1] == 1);
    put(engine, tunnel.port(0), std::string(2048, 'a')); m = hear(); CHECK(m.size() == 2051 && m[1] == 1);
    put(engine, tunnel.port(0), std::string(2049, 'a')); put(engine, tunnel.port(0), std::string(60000, 'a')); put(engine, tunnel.port(0), "");
    CHECK(hear() == "<none>");
    std::mt19937 random(3);
    for (int i = 0; i < 20000; i++) {
        std::string g(random() % (i % 50 ? 40 : 60000) + 1, '\0');
        for (char& c : g) c = char(random());
        if (g.size() > 2) { if (i & 1) g[0] = 0; if (g[1] & 2 && i % 10) g[1] &= ~2; if (i & 2) g[2] = char(4 + (g[2] & 63)); else if (g[2] == 1) g[0] = 5; }
        send(p[0], g.data(), g.size(), 0);
    }
    say(std::string("\x00\x00\x01", 3) + std::string(2049, 'b'));
    say(std::string("\x00\x00\x01", 3));
    say(std::string("\x00\x00\x01" "alive", 8));
    while ((m = get(engine)) != "alive") CHECK(m != "<none>" && m.size() <= dw::kDatagramMax);
    CHECK(tunnel.stats().bad > 10000);
    // The learned address may change once the engine has been silent.
    std::this_thread::sleep_for(3100ms);
    put(stranger, tunnel.port(0), "new socket"); CHECK(hear() == std::string("\x00\x00\x01" "new socket", 13));
    close(p[0]);
    for (int i = 0; i < 70 && (m = tunnel.next(1000)) != "E"; i++) CHECK(m[0] == 'C');
    CHECK(m == "E");
    close(engine); close(stranger);

    // The host: fixed engine port. The kernel keeps strangers out, and nothing is reachable from outside.
    CHECK(socketpair(AF_UNIX, SOCK_SEQPACKET, 0, p) == 0);
    setsockopt(p[0], SOL_SOCKET, SO_RCVTIMEO, &t, sizeof t);
    uint16_t room; const int host = udp(&room); const int bad = udp(&other);
    dw::Tunnel h(p[1]);
    CHECK(h.route(0xfffe, room, 0));
    for (int i = 1; i < 16; i++) CHECK(h.port(i) && h.port(i) != h.port(i % 15 + 1));
    put(bad, h.port(3), "stranger"); put(host, h.port(3), "to nobody"); CHECK(hear() == "<none>");
    h.offer("{}"); say(std::string("\x03\x01\x03", 3)); CHECK(hear() == std::string("\x03\x01\x02{}", 5));
    say(std::string("\x03\x01\x03", 3)); CHECK(hear() == "<none>");  // not more often than five times a second
    put(host, h.port(3), "to three"); CHECK(hear() == std::string("\x03\x00\x01" "to three", 11));
    h.present(3, false); put(host, h.port(3), "gone"); CHECK(hear() == "<none>");
    FILE* f = fopen("/proc/net/udp", "r"); char line[256]; int open = 0;
    while (fgets(line, sizeof line, f)) for (int i = 1; i < 16; i++) { char want[16]; snprintf(want, 16, ":%04X ", h.port(i)); char* c = strstr(line, want); if (c && c < line + 20) { CHECK(!strncmp(c - 8, "0100007F", 8)); open++; } }
    fclose(f); CHECK(open == 15);
    close(host); close(bad); close(p[0]);
}

/** Rooms of the Switch engines, as RoomLink.kt sets them up: one host, two guests, a bad network. */
static void roomTest(double loss, int delay, int jitter) {
    using namespace Network;
    CHECK(enet_initialize() == 0);
    Relay relay(3, loss, delay, jitter);
    std::vector<std::unique_ptr<dw::Tunnel>> t;
    for (int f : relay.theirs) t.push_back(std::make_unique<dw::Tunnel>(f));
    const uint16_t port = freePort();
    Room room;
    CHECK(room.Create("DualWield", "", "127.0.0.1", port, "KEY", 16, "Host-1.0", {.name = "g", .id = 1}, std::make_unique<VerifyUser::NullBackend>()));
    CHECK(t[0]->route(0xfffe, port, 1100));
    RoomMember member[3];
    std::mutex lock;
    std::vector<int> seen[3][3];
    std::vector<std::shared_ptr<void>> keep;
    for (int i = 0; i < 3; i++) keep.push_back(member[i].BindOnLdnPacketReceived([&, i](const LDNPacket& p) {
        int k; CHECK(p.data.size() >= 4); memcpy(&k, p.data.data(), 4);
        CHECK(p.data.size() == size_t(4 + k * 37 % 5000));
        std::lock_guard g(lock);
        seen[i][p.local_ip[3] - 1].push_back(k);
    }));
    member[0].Join("Host-1.0", "127.0.0.1", port, 0, NoPreferredIP, "KEY");
    auto in = [&](int i) { return member[i].GetState() == RoomMember::State::Joined || member[i].GetState() == RoomMember::State::Moderator; };
    auto wait = [&](auto what, int ms) { for (int i = 0; i < ms / 20 && !what(); i++) std::this_thread::sleep_for(20ms); return what(); };
    CHECK(wait([&] { return in(0); }, 3000));
    // Without the session's key nobody gets in, also not from the same device.
    CHECK(t[1]->route(1, 0, 1100));
    member[1].Join("Guest-2.0", "127.0.0.1", t[1]->port(0), 0, NoPreferredIP, "WRONG");
    CHECK(wait([&] { return member[1].GetState() == RoomMember::State::Idle; }, 5000));
    member[1].Leave(); t[1]->forget();
    CHECK(t[2]->route(1, 0, 1100));
    for (int i = 1; i < 3; i++) {
        const auto start = Clock::now();
        for (int n = 0; n < 5 && !in(i); n++) {
            if (n) { member[i].Leave(); t[i]->forget(); }
            member[i].Join(i == 1 ? "Guest-2.1" : "Guest-3.0", "127.0.0.1", t[i]->port(0), 0, NoPreferredIP, "KEY");
            wait([&] { return in(i); }, 5000);
        }
        CHECK(in(i));
        printf("  guest %d joined after %d ms\n", i, int((Clock::now() - start) / 1ms));
    }
    CHECK(wait([&] { return member[2].GetMemberInformation().size() == 3 && member[0].GetMemberInformation().size() == 3; }, 5000));
    const int count = 300;
    const auto start = Clock::now();
    for (int k = 0; k < count; k++) {
        for (int i = 0; i < 3; i++) {
            LDNPacket p{LDNPacketType::Scan, member[i].GetFakeIpAddress(), {}, true, {}};
            CHECK(p.local_ip[3] >= 1 && p.local_ip[3] <= 3);
            p.data.assign(4 + k * 37 % 5000, u8(k)); memcpy(p.data.data(), &k, 4);
            member[i].SendLdnPacket(p);
        }
        std::this_thread::sleep_for(10ms);
    }
    CHECK(wait([&] { std::lock_guard g(lock); size_t n = 0; for (auto& a : seen) for (auto& b : a) n += b.size(); return n == size_t(count * 6); }, 60000));
    for (auto& a : seen) for (auto& b : a) for (size_t k = 0; k < b.size(); k++) CHECK(b[k] == int(k));
    printf("  %d packets of up to 5 KB in order after %d ms; %d datagrams lost, %d overtaken, largest %zu bytes, %d too large\n", count * 6,
           int((Clock::now() - start) / 1ms), relay.lost.load(), relay.moved.load(), relay.largest.load(), relay.reliable.load());
    CHECK(relay.largest <= 1101 && relay.reliable == 0);
    for (auto& m : member) m.Leave();
    room.Destroy();
}

/** Three Xbox consoles with the core's own LAN code, each in a process as it has one console only. */
static void xboxTest(bool twins) {
    fflush(stdout);
    int p[3][2];
    for (auto& a : p) CHECK(socketpair(AF_UNIX, SOCK_SEQPACKET, 0, a) == 0);
    pid_t child[3];
    for (int me = 0; me < 3; me++) if (!(child[me] = fork())) {
        for (int i = 0; i < 3; i++) { close(p[i][0]); if (i != me) close(p[i][1]); }
        dw::Tunnel t(p[me][1]);
        const uint16_t port = freePort();
        CHECK(t.route(0x1ff & ~(1 << me), port, 0));
        for (int i = 0; i < 3; i++) t.present(i, true);
        std::string arg = "net=lan lanlocal=1 lanport=" + std::to_string(port) + " lanbcast=127.0.0.1 lanpeers=";
        for (int i = 0; i < 9; i++) if (i != me) arg += "127.0.0.1:" + std::to_string(t.port(i)) + ",";
        arg.pop_back(); CHECK(arg.size() < 255);
        setenv("NC_NET", arg.c_str(), 1);
        nc_net_start(); CHECK(nc_net_link());
        uint8_t mac[6] = {0, 0x50, 0xf2, 0, 0, uint8_t(twins ? 7 : me + 1)};
        nc_net_set_mac(mac);
        std::this_thread::sleep_for(300ms);
        int got[3] = {}, foreign = 0;
        uint8_t f[NC_NET_FRAME_MAX];
        auto hear = [&] {
            while (size_t n = nc_net_recv(f, sizeof f)) {
                const int who = f[11] - 1;
                if (who < 0 || who > 2 || who == me || f[12] != 8) { foreign++; continue; }
                CHECK(n == size_t(60 + f[20] * 256 + f[21])); got[who]++;
            }
        };
        for (int k = 0; k < 200; k++) {
            for (int to = -1; to < 3; to++) {
                if (to == me) continue;
                const int extra = k % 10 ? 40 : 1454;  // up to a full Ethernet frame
                memset(f, k, sizeof f);
                memset(f, 0xff, 6);
                if (to >= 0) { memcpy(f, mac, 6); f[5] = uint8_t(to + 1); }
                memcpy(f + 6, mac, 6); f[12] = 8; f[13] = 1; f[20] = extra >> 8; f[21] = extra & 255; f[22] = uint8_t(to + 1);
                nc_net_send(f, 60 + extra);
            }
            hear();
            std::this_thread::sleep_for(3ms);
        }
        std::this_thread::sleep_for(500ms); hear();
        char who[64]; const bool twin = nc_net_take_twin(who, sizeof who);
        if (twins) CHECK(twin && !got[0] && !got[1] && !got[2]);
        else {
            CHECK(!twin && !foreign);
            // Broadcasts and those to us; before a MAC is known, the ones to others come as well.
            for (int i = 0; i < 3; i++) if (i != me) CHECK(got[i] >= 400 && got[i] <= 440);
        }
        const auto s = t.stats();
        printf("  console %d: %d + %d + %d frames, %d of them sent as reliable for their size%s\n", me, got[0], got[1], got[2], int(s.reliable), twin ? ", same identity noticed" : "");
        fflush(stdout);
        nc_net_stop();
        _exit(0);
    }
    for (auto& a : p) close(a[1]);
    int left = 3;
    std::vector<char> b(70000);
    while (left) {
        pollfd f[3]; for (int i = 0; i < 3; i++) f[i] = {p[i][0], POLLIN, 0};
        poll(f, 3, 100);
        for (int i = 0; i < 3; i++) for (ssize_t n; (n = recv(p[i][0], b.data(), b.size(), MSG_DONTWAIT)) > 0;) {
            const int to = uint8_t(b[0]); CHECK(to < 3 && to != i); b[0] = char(i); send(p[to][0], b.data(), n, MSG_NOSIGNAL);
        }
        int s; for (pid_t w; (w = waitpid(-1, &s, WNOHANG)) > 0; left--) CHECK(WIFEXITED(s) && !WEXITSTATUS(s));
    }
    for (auto& a : p) close(a[0]);
}

/** The PS2 core's Local Link is a star like the rooms: packets of up to 1044 bytes, a guest asks every second. */
static void starTest() {
    Relay relay(4, 0, 5, 3);
    std::vector<std::unique_ptr<dw::Tunnel>> t;
    for (int f : relay.theirs) t.push_back(std::make_unique<dw::Tunnel>(f));
    uint16_t port, own[4]; const int host = udp(&port); int guest[4];
    CHECK(t[0]->route(0x1fe, port, 0));
    for (int i = 1; i < 4; i++) { CHECK(t[i]->route(1, 0, 0)); guest[i] = udp(&own[i]); }
    for (int k = 0; k < 100; k++) for (int i = 1; i < 4; i++) {
        put(guest[i], t[i]->port(0), std::string(1044, char('a' + i)));
        uint16_t from; const std::string m = get(host, &from);
        CHECK(m == std::string(1044, char('a' + i)) && from == t[0]->port(i));
        put(host, from, m + "!");
        CHECK(get(guest[i], &from) == m + "!" && from == t[i]->port(0));
    }
    CHECK(relay.reliable == 0);
    close(host); for (int i = 1; i < 4; i++) close(guest[i]);
}

int main() {
    setvbuf(stdout, nullptr, _IOLBF, 0);
    clampTest(); puts("ENet packet size: ok");
    rawTest(); puts("garbage, sizes, strangers, end: ok");
    starTest(); puts("PS2 star with 4 players: ok");
    xboxTest(false); puts("Xbox LAN code with 3 consoles: ok");
    xboxTest(true); puts("Xbox consoles with a copied identity: ok");
    puts("rooms, good network (20 ms):"); roomTest(0, 20, 0);
    puts("rooms, bad network (60-100 ms, 10% loss, swapped):"); roomTest(0.10, 60, 40);
    puts("all ok");
}
