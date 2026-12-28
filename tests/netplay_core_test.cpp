// Input sync with a real core on two "devices" (processes), over a slow network that loses packets. Linux:
//   g++ -std=c++20 -O1 -g -Iapp/src/main/cpp -Iapp/src/main/cpp/third_party/libretro tests/netplay_core_test.cpp
//       app/src/main/cpp/netplay.cpp -lz -lpthread -ldl -o /tmp/core_test
//   /tmp/core_test SECONDS CORE.so GAME|gba [option=value ...]      (DIFFER=1: expect that a difference is noticed)
// GAME "gba" is a tiny program made here, which mixes the buttons into memory as fast as it can.
#include "hub.h"

#include <dlfcn.h>
#include <signal.h>
#include <sys/wait.h>

static std::vector<std::pair<std::string, std::string>> options;
static std::string dir;
static Netplay net;
static bool n64 = false, differ = getenv("DIFFER") != nullptr;

static void quiet(retro_log_level, const char*, ...) {}

static bool environment(unsigned cmd, void* data) {
    switch (cmd) {
        case RETRO_ENVIRONMENT_GET_VARIABLE: {
            auto* v = (retro_variable*)data;
            for (auto& [k, o] : options) if (k == v->key) { v->value = o.c_str(); return true; }
            v->value = nullptr;
            return false;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE: *(bool*)data = false; return true;
        case RETRO_ENVIRONMENT_SET_PIXEL_FORMAT: case RETRO_ENVIRONMENT_GET_INPUT_BITMASKS: return true;
        case RETRO_ENVIRONMENT_GET_CORE_OPTIONS_VERSION: *(unsigned*)data = 2; return true;
        case RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY: case RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY: *(const char**)data = dir.c_str(); return true;
        case RETRO_ENVIRONMENT_GET_LOG_INTERFACE: ((retro_log_callback*)data)->log = quiet; return true;
        case (3 | 0x800000): *(retro_environment_t*)data = [](unsigned, void*) { return true; }; return true;
        case RETRO_ENVIRONMENT_SET_NETPACKET_INTERFACE: net.setInterface((const retro_netpacket_callback*)data); return true;
        default: return false;
    }
}

static int16_t input(unsigned port, unsigned device, unsigned index, unsigned id) {
    NetInput in = net.input(port);
    if (differ && net.slot() == 1) in.buttons ^= 0x10;  // one device goes wrong
    if ((device & RETRO_DEVICE_MASK) == RETRO_DEVICE_JOYPAD) return id == RETRO_DEVICE_ID_JOYPAD_MASK ? (int16_t)in.buttons : id < 16 ? in.buttons >> id & 1 : 0;
    if ((device & RETRO_DEVICE_MASK) == RETRO_DEVICE_ANALOG && index <= 1 && id <= 1) return (int16_t)(in.axes[index * 2 + id] * 258);
    return 0;
}

static int play(int fd, int slot, int seconds, const char* path, const std::string& game, FILE* out) {
    void* lib = dlopen(path, RTLD_NOW);
    if (!lib) { printf("%s\n", dlerror()); return 2; }
#define FN(f) auto f##_ = (decltype(&::f))dlsym(lib, #f)
    FN(retro_set_environment); FN(retro_set_video_refresh); FN(retro_set_audio_sample); FN(retro_set_audio_sample_batch); FN(retro_set_input_poll);
    FN(retro_set_input_state); FN(retro_init); FN(retro_load_game); FN(retro_run); FN(retro_serialize_size); FN(retro_serialize); FN(retro_unserialize);
    FN(retro_get_memory_data); FN(retro_get_memory_size); FN(retro_set_controller_port_device); FN(retro_get_system_info);
    retro_set_environment_(environment);
    retro_set_video_refresh_([](const void*, unsigned, unsigned, size_t) {});
    retro_set_audio_sample_([](int16_t, int16_t) {});
    retro_set_audio_sample_batch_([](const int16_t*, size_t n) { return n; });
    retro_set_input_poll_([] {});
    retro_set_input_state_(input);
    retro_init_();
    retro_system_info info{};
    retro_get_system_info_(&info);
    std::vector<uint8_t> rom;
    if (FILE* f = fopen(game.c_str(), "rb")) { rom.resize(64 << 20); rom.resize(fread(rom.data(), 1, rom.size(), f)); fclose(f); }
    retro_game_info g{};
    g.path = game.c_str();
    if (!info.need_fullpath) { g.data = rom.data(); g.size = rom.size(); }
    if (!retro_load_game_(&g)) { printf("The core did not load the game\n"); return 2; }
    retro_set_controller_port_device_(0, RETRO_DEVICE_JOYPAD);
    // Different saves, so that a guest who keeps an own one is noticed.
    if (void* s = retro_get_memory_data_(RETRO_MEMORY_SAVE_RAM)) memset(s, slot + 1, retro_get_memory_size_(RETRO_MEMORY_SAVE_RAM));

    NetHost h;
    h.stateSize = [=] { return retro_serialize_size_(); };
    h.save = [=](void* p, size_t n) { return retro_serialize_(p, n); };
    h.load = [=](const void* p, size_t n) { return retro_unserialize_(p, n); };
    h.memory = [=](unsigned id) { return retro_get_memory_data_(id); };
    h.memorySize = [=](unsigned id) { return retro_get_memory_size_(id); };
    if (n64) h.plug = [=](unsigned p, bool on) { retro_set_controller_port_device_(p, on ? RETRO_DEVICE_JOYPAD : RETRO_DEVICE_NONE); };
    h.event = [=](const std::string& s) {
        printf("  [%d] %s\n", slot, s.c_str());
        fprintf(out, "%s\n", s.c_str());
    };
    h.sharedPad = !n64;
    h.fixedStateSize = n64;
    if (!n64) h.buttonMask = 0x0dfd;
    net.attach(fd, NetMode::Sync, slot, 0, h);
    std::mt19937 rng((unsigned)slot + 3);
    NetInput in;
    for (int i = 0; i < slot * 40; i++) { retro_run_(); net.afterFrame(); }  // the guest's core has done something else before
    auto next = Clock::now();
    const auto end = next + std::chrono::seconds(seconds);
    int frames = 0;
    double busy = 0;
    while (Clock::now() < end) {
        if (rng() % 6 == 0) {
            in.buttons = (uint16_t)(rng() & ~(1u << 3));  // START may restart a demo
            in.axes[0] = (int8_t)(rng() % 255 - 127); in.axes[1] = (int8_t)(rng() % 255 - 127);
        }
        if (!net.step(in, 8)) { next = Clock::now(); continue; }
        const auto t = Clock::now();
        retro_run_();
        net.afterFrame();
        busy += std::chrono::duration<double, std::milli>(Clock::now() - t).count();
        frames++;
        next += std::chrono::microseconds((int)(16667 * net.pace()));
        if (Clock::now() - next > 60ms) next = Clock::now(); else std::this_thread::sleep_until(next);
    }
    printf("  [%d] %d frames, %.2f ms each, state %zu, memory %zu, save %zu\n", slot, frames, busy / frames, retro_serialize_size_(),
           retro_get_memory_size_(RETRO_MEMORY_SYSTEM_RAM), retro_get_memory_size_(RETRO_MEMORY_SAVE_RAM));
    fflush(out);
    fflush(stdout);
    if (slot == 0) std::this_thread::sleep_for(300ms);
    net.detach();
    return 0;
}

int main(int argc, char** argv) {
    setvbuf(stdout, nullptr, _IOLBF, 0);
    if (argc < 4) return 2;
    std::string game = argv[3];
    n64 = game != "gba";
    for (int i = 4; i < argc; i++) { std::string o = argv[i]; options.emplace_back(o.substr(0, o.find('=')), o.substr(o.find('=') + 1)); }
    char tmp[] = "/tmp/netcoreXXXXXX";
    dir = mkdtemp(tmp);
    if (!n64) {
        std::vector<uint8_t> rom(1 << 16);
        auto put = [&](size_t at, std::vector<uint32_t> w) { memcpy(&rom[at], w.data(), w.size() * 4); };
        put(0, {0xea00002e});
        memcpy(&rom[0xa0], "NETTEST", 7);
        rom[0xb2] = 0x96;
        put(0xc0, {0xe3a00301, 0xe3a01402, 0xe3a03000,   // r0 = I/O, r1 = memory, r3 = 0
                   0xe2802e13, 0xe1d220b0, 0xe0833002,   // loop: r3 += buttons
                   0xe02332e3, 0xe20340fc, 0xe7813004,   // r3 ^= r3 ror 5; memory[r3 & 0xfc] = r3
                   0xeafffff8});
        game = dir + "/test.gba";
        FILE* f = fopen(game.c_str(), "wb");
        fwrite(rom.data(), 1, rom.size(), f);
        fclose(f);
    }
    int pipes[2][2];
    pid_t pids[2];
    int down[2][2];
    for (int i = 0; i < 2; i++) if (socketpair(AF_UNIX, SOCK_SEQPACKET, 0, pipes[i]) || pipe(down[i])) return 2;
    for (int i = 0; i < 2; i++) {
        if ((pids[i] = fork())) continue;
        for (int j = 0; j < 2; j++) { close(pipes[j][0]); if (j != i) close(pipes[j][1]); }
        exit(play(pipes[i][1], i, atoi(argv[1]), argv[2], game, fdopen(down[i][1], "w")));
    }
    {
        Hub hub(0, 25, 10, 0.04, {pipes[0][0], pipes[1][0]});
        for (int i = 0; i < 2; i++) { close(pipes[i][1]); close(down[i][1]); }
        for (int i = 0; i < 2; i++) { int st = 1; waitpid(pids[i], &st, 0); CHECK(WIFEXITED(st) && WEXITSTATUS(st) == 0); }
    }
    for (int i = 0; i < 2; i++) {
        std::string s;
        char b[4096];
        for (ssize_t n; (n = read(down[i][0], b, sizeof b)) > 0;) s.append(b, (size_t)n);
        CHECK(s.find("synced") != std::string::npos);
        CHECK((s.find("desync") != std::string::npos) == (differ && i == 0) && s.find("refused") == std::string::npos);
    }
    printf(failures ? "FAILED\n" : "Passed\n");
    return failures != 0;
}
