// A fake network for the tests.
#pragma once
#include "netplay.h"

#include <fcntl.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>
#include <zlib.h>

#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <memory>
#include <mutex>
#include <optional>
#include <queue>
#include <random>
#include <thread>

using namespace std::chrono_literals;
using Clock = std::chrono::steady_clock;

static int failures = 0;
#define CHECK(x) do { if (!(x)) { failures++; printf("  FAILED line %d: %s\n", __LINE__, #x); } } while (0)

// ---------------------------------------------------------------- network

// Passes datagrams between slots like the service does, late, and drops or reorders the unreliable ones.
struct Hub {
    struct Item { Clock::time_point at; uint64_t n; int to; std::vector<uint8_t> d; bool operator<(const Item& o) const { return at != o.at ? at > o.at : n > o.n; } };
    std::vector<int> hub, peer;
    std::vector<bool> up;
    double delayMs, jitterMs, loss;
    std::priority_queue<Item> q;
    std::map<std::pair<int, int>, Clock::time_point> lastReliable;
    std::mutex m;
    std::atomic<bool> stop{false};
    std::atomic<size_t> biggestUnreliable{0}, messages{0};
    uint64_t n = 0;
    std::mt19937 rng{1};
    std::thread t;

    Hub(int players, double delayMs, double jitterMs, double loss, std::vector<int> open = {}) : hub(open), up(open.size(), true), delayMs(delayMs), jitterMs(jitterMs), loss(loss) {
        for (int i = 0; i < players; i++) {
            int s[2];
            if (socketpair(AF_UNIX, SOCK_SEQPACKET, 0, s)) abort();
            int size = 1 << 20;
            setsockopt(s[0], SOL_SOCKET, SO_SNDBUF, &size, sizeof size);
            hub.push_back(s[0]); peer.push_back(s[1]); up.push_back(true);
        }
        t = std::thread([this] { run(); });
    }
    ~Hub() { stop = true; t.join(); for (int f : hub) if (f >= 0) close(f); }

    void control(int to, const std::string& j) {
        std::vector<uint8_t> d{0, 2};
        d.insert(d.end(), j.begin(), j.end());
        std::lock_guard<std::mutex> l(m);
        q.push({Clock::now(), n++, to, d});
    }
    void raw(int from, int to, std::vector<uint8_t> payload, bool reliable = true) {
        payload.insert(payload.begin(), {(uint8_t)from, (uint8_t)reliable});
        std::lock_guard<std::mutex> l(m);
        q.push({Clock::now(), n++, to, payload});
    }
    void run() {
        std::vector<uint8_t> buf(1 << 17);
        while (!stop) {
            std::vector<pollfd> p;
            for (size_t i = 0; i < hub.size(); i++) p.push_back({up[i] ? hub[i] : -1, POLLIN, 0});
            poll(p.data(), p.size(), 1);
            std::lock_guard<std::mutex> l(m);
            const auto now = Clock::now();
            for (int i = 0; i < (int)hub.size(); i++) {
                if (!up[i]) continue;
                ssize_t k;
                while ((k = recv(hub[i], buf.data(), buf.size(), MSG_DONTWAIT)) > 0) {
                    messages++;
                    const bool reliable = buf[1] & 1;
                    if (!reliable) biggestUnreliable = std::max<size_t>(biggestUnreliable, k - 2);
                    CHECK(k >= 3 && !(buf[1] & 2) && k <= 60 * 1024 + 2);
                    const int to = buf[0];
                    for (int j = 0; j < (int)hub.size(); j++) {
                        if (j == i || (to != 255 && to != j)) continue;
                        std::vector<uint8_t> d(buf.begin(), buf.begin() + k);
                        d[0] = (uint8_t)i;
                        double late = delayMs + std::uniform_real_distribution<>(0, jitterMs + 0.01)(rng);
                        auto at = now + std::chrono::microseconds((int)(late * 1000));
                        if (reliable) {
                            auto& last = lastReliable[{i, j}];
                            if (std::uniform_real_distribution<>(0, 1)(rng) < loss) at += std::chrono::microseconds((int)(delayMs * 2000));  // sent again
                            at = last = std::max(at, last);
                        } else if (std::uniform_real_distribution<>(0, 1)(rng) < loss) continue;
                        q.push({at, n++, j, d});
                    }
                }
                if (k == 0) {  // this player is gone
                    up[i] = false;
                    for (int j = 0; j < (int)hub.size(); j++) {
                        if (j == i) continue;
                        std::string s = "{\"type\":\"leave\",\"slot\":" + std::to_string(i) + "}";
                        std::vector<uint8_t> d(s.begin(), s.end());
                        d.insert(d.begin(), {0, 2});
                        q.push({now + 5ms, n++, j, d});
                    }
                }
            }
            while (!q.empty() && q.top().at <= now) {
                const Item& it = q.top();
                if (up[it.to] && send(hub[it.to], it.d.data(), it.d.size(), MSG_DONTWAIT | MSG_NOSIGNAL) < 0 && errno == EAGAIN) break;
                q.pop();
            }
        }
    }
};
