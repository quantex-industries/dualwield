// Libretro host. One game per process: cores keep global state, so the game activity
// runs in its own process and that process is discarded when the game ends.
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <deque>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <set>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include "audio.h"
#include "log.h"
#include "netplay.h"
#include "vk.h"

// RetroArch extensions that are not in the public libretro.h (values from retroarch.h)
#ifndef RETRO_ENVIRONMENT_RETROARCH_START_BLOCK
#define RETRO_ENVIRONMENT_RETROARCH_START_BLOCK 0x800000
#endif
#define RETRO_ENVIRONMENT_GET_CLEAR_ALL_THREAD_WAITS_CB (3 | RETRO_ENVIRONMENT_RETROARCH_START_BLOCK)

namespace {

using Clock = std::chrono::steady_clock;

enum System { NDS = 0, GBA = 1, N64 = 2, PS2 = 3, XBOX = 6 };  // the place in enum Sys
enum Event { EV_MESSAGE = 0, EV_FATAL = 1, EV_RUNNING = 2, EV_CORE_EXIT = 3, EV_RUMBLE = 4, EV_NET = 5 };

#define CORE_FNS(X) \
    X(retro_set_environment) X(retro_set_video_refresh) X(retro_set_audio_sample) \
    X(retro_set_audio_sample_batch) X(retro_set_input_poll) X(retro_set_input_state) X(retro_set_controller_port_device) \
    X(retro_init) X(retro_deinit) X(retro_get_system_info) X(retro_get_system_av_info) \
    X(retro_run) X(retro_reset) X(retro_serialize_size) X(retro_serialize) X(retro_unserialize) \
    X(retro_load_game) X(retro_unload_game) X(retro_get_memory_data) X(retro_get_memory_size) \
    X(retro_cheat_set)

struct Core {
    void* lib = nullptr;
#define MEMBER(fn) decltype(&::fn) fn = nullptr;
    CORE_FNS(MEMBER)
#undef MEMBER
    bool load(const std::string& path) {
        lib = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
        if (!lib) { LOGE("dlopen: %s", dlerror()); return false; }
#define SYM(fn) if (!(fn = (decltype(fn))dlsym(lib, #fn))) { LOGE("core lacks %s", #fn); return false; }
        CORE_FNS(SYM)
#undef SYM
        return true;
    }
};

struct Option {
    std::string key, label, value;
    std::vector<std::pair<std::string, std::string>> values;  // value, label
};

struct Config {
    std::string core, rom, systemDir, saveDir, sram, hookDir, driverDir, driverName;
    int system = NDS;
    std::vector<std::pair<std::string, std::string>> overrides;  // value may list fallbacks: "a|b"
};

JavaVM* gVm = nullptr;
jobject gActivity = nullptr;
jmethodID gOnEvent = nullptr;
pthread_t gThread;
bool gThreadStarted = false;

Config cfg;
Core core;
Presenter vk;
Audio audio;

std::mutex optMutex;
std::vector<Option> options;
std::set<std::string> interned;  // option strings handed to the core stay valid forever
std::atomic<bool> optionsDirty{false};

std::mutex cmdMutex;
std::condition_variable cmdCv;
std::deque<std::function<void()>> commands;

std::atomic<bool> quit{false}, finished{false}, paused{false}, fastForward{false};
std::atomic<bool> swapScreens{false}, integerScale{false}, fillScreen{false}, exactScale{false};
std::atomic<int> filterMode{0};
// How one window shows both DS screens. The order matches enum DsLayout in Kotlin.
enum DsLayout { DS_SIDE = 0, DS_STACKED = 1, DS_LARGE = 2, DS_BLEND = 3, DS_ONE = 4 };
std::atomic<int> dsLayout{DS_SIDE}, dsCorner{0}, dsSize{1};
std::atomic<float> measuredFps{0};

std::atomic<uint32_t> buttons{0};
std::atomic<int16_t> axes[4]{};
std::atomic<bool> analogPolled{false};  // has the core ever read a stick?
std::atomic<int16_t> pointerX{0}, pointerY{0};
std::atomic<bool> pointerDown{false};

std::mutex touchMutex;
int touchWindow = -1;   // window that currently shows the DS touch screen
Rect touchRect;

retro_pixel_format pixelFormat = RETRO_PIXEL_FORMAT_0RGB1555;
retro_hw_render_callback hwRender{};
bool wantsHw = false;
const retro_hw_render_context_negotiation_interface_vulkan* negotiation = nullptr;
std::atomic<double> coreFps{60};
std::atomic<float> coreAspect{0};
std::vector<uint32_t> convert;
std::vector<uint32_t> lastFrame;   // of a DS game, to show another layout while the game is paused
struct Inset { bool on = false; int big = 0; float x = 0, y = 0, w = 0, h = 0; } inset;   // relative to the big screen
std::vector<uint8_t> romData, sramShadow;
Clock::time_point lastPresent{};

// Multiplayer. The session belongs to the game thread; what is known before the core starts comes from prepareNet.
Netplay net;
struct NetPlan { bool on = false, sync = false; int slot = 0; std::string name; } netPlan;
std::atomic<bool> netRuns{false};    // for other threads
uint64_t frameCount = 0, shownFrames = 0;
unsigned lastW = 0, lastH = 0;

void emit(int type, const std::string& text) {
    if (!gVm || !gActivity) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    if (gVm->GetEnv((void**)&env, JNI_VERSION_1_6) != JNI_OK) {
        char name[16] = "DualWieldNative";
        pthread_getname_np(pthread_self(), name, sizeof name);  // attaching would rename the thread
        JavaVMAttachArgs args{JNI_VERSION_1_6, name, nullptr};
        if (gVm->AttachCurrentThread(&env, &args) != JNI_OK) return;
        attached = true;
    }
    // Core messages are not guaranteed to be valid UTF-8; NewStringUTF aborts on bad input.
    std::string safe;
    for (char c : text) safe += ((unsigned char)c < 0x80 && c) ? c : '?';
    jstring s = env->NewStringUTF(safe.c_str());
    env->CallVoidMethod(gActivity, gOnEvent, type, s);
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(s);
    if (attached) gVm->DetachCurrentThread();
}

void post(std::function<void()> fn) {
    { std::lock_guard<std::mutex> l(cmdMutex); commands.push_back(std::move(fn)); }
    cmdCv.notify_all();
}

void drainCommands() {
    for (;;) {
        std::function<void()> fn;
        {
            std::lock_guard<std::mutex> l(cmdMutex);
            if (commands.empty()) return;
            fn = std::move(commands.front());
            commands.pop_front();
        }
        fn();
    }
}

// ---------------------------------------------------------------- options

bool hasValue(const Option& o, const std::string& v) {
    for (auto& p : o.values) if (p.first == v) return true;
    return false;
}

void addOption(Option o, const char* def) {
    if (o.values.empty()) return;
    o.value = def && hasValue(o, def) ? def : o.values[0].first;
    for (auto& ov : cfg.overrides) {
        if (ov.first != o.key) continue;
        std::stringstream ss(ov.second);
        std::string candidate;
        bool found = false;
        while (!found && std::getline(ss, candidate, '|'))
            if (hasValue(o, candidate)) { o.value = candidate; found = true; }
        if (!found) LOGW("Option %s has no value '%s'; using %s", o.key.c_str(), ov.second.c_str(), o.value.c_str());
    }
    for (auto& e : options) if (e.key == o.key) { e = std::move(o); return; }
    options.push_back(std::move(o));
}

template <class Def>
void addDefinitions(const Def* d) {
    std::lock_guard<std::mutex> l(optMutex);
    for (; d && d->key; d++) {
        Option o;
        o.key = d->key;
        o.label = d->desc ? d->desc : d->key;
        for (const auto& v : d->values) {
            if (!v.value) break;
            o.values.emplace_back(v.value, v.label ? v.label : v.value);
        }
        addOption(std::move(o), d->default_value);
    }
}

void addVariables(const retro_variable* v) {
    std::lock_guard<std::mutex> l(optMutex);
    for (; v && v->key; v++) {
        std::string s = v->value ? v->value : "";
        size_t semi = s.find(';');
        if (semi == std::string::npos) continue;
        Option o;
        o.key = v->key;
        o.label = s.substr(0, semi);
        size_t start = s.find_first_not_of(' ', semi + 1);
        std::stringstream ss(start == std::string::npos ? "" : s.substr(start));
        std::string item;
        while (std::getline(ss, item, '|')) o.values.emplace_back(item, item);
        addOption(std::move(o), nullptr);
    }
}

std::string jsonEscape(const std::string& s) {
    std::string out;
    for (char c : s) {
        unsigned char u = (unsigned char)c;
        if (c == '"' || c == '\\') { out += '\\'; out += c; }
        else if (u < 0x20 || u >= 0x80) out += ' ';
        else out += c;
    }
    return out;
}

// ---------------------------------------------------------------- libretro callbacks

void coreLog(retro_log_level level, const char* fmt, ...) {
    int prio = level == RETRO_LOG_ERROR ? ANDROID_LOG_ERROR : level == RETRO_LOG_WARN ? ANDROID_LOG_WARN
             : level == RETRO_LOG_INFO ? ANDROID_LOG_INFO : ANDROID_LOG_DEBUG;
    va_list ap;
    va_start(ap, fmt);
    __android_log_vprint(prio, "DualWieldCore", fmt, ap);
    va_end(ap);
}

retro_time_t perfTime() {
    return std::chrono::duration_cast<std::chrono::microseconds>(Clock::now().time_since_epoch()).count();
}
retro_perf_tick_t perfCounter() { return (retro_perf_tick_t)Clock::now().time_since_epoch().count(); }
uint64_t perfFeatures() {
#if defined(__aarch64__)
    return RETRO_SIMD_NEON | RETRO_SIMD_ASIMD;
#else
    return RETRO_SIMD_SSE | RETRO_SIMD_SSE2;
#endif
}
void perfLog() {}
void perfNoop(retro_perf_counter*) {}

bool fast() { return fastForward && !netRuns; }

bool setRumble(unsigned port, retro_rumble_effect effect, uint16_t strength) {
    static std::atomic<int> level[2];
    static std::atomic<int> sent{0};
    if (port != (net.drives() ? (unsigned)net.slot() : 0)) return false;
    level[effect == RETRO_RUMBLE_STRONG ? 0 : 1] = strength;
    int amp = std::max(level[0].load(), level[1].load() / 2) >> 8;
    if (sent.exchange(amp) != amp) emit(EV_RUMBLE, std::to_string(amp));
    return true;
}

bool clearThreadWaits(unsigned, void*) { return true; }

void setTiming(const retro_system_av_info* av) {
    if (av->timing.fps > 1) coreFps = av->timing.fps;
    if (av->timing.sample_rate > 1) audio.setRate(av->timing.sample_rate);
    coreAspect = av->geometry.aspect_ratio;
    LOGI("Core timing %.3f fps, %.0f Hz", av->timing.fps, av->timing.sample_rate);
}

bool environment(unsigned cmd, void* data) {
    switch (cmd) {
        case RETRO_ENVIRONMENT_GET_CAN_DUPE: *(bool*)data = true; return true;
        case RETRO_ENVIRONMENT_SET_MESSAGE: emit(EV_MESSAGE, ((const retro_message*)data)->msg); return true;
        case RETRO_ENVIRONMENT_GET_MESSAGE_INTERFACE_VERSION: *(unsigned*)data = 1; return true;
        case RETRO_ENVIRONMENT_SET_MESSAGE_EXT: {
            auto* m = (const retro_message_ext*)data;
            if (m->target != RETRO_MESSAGE_TARGET_LOG && m->type != RETRO_MESSAGE_TYPE_PROGRESS) emit(EV_MESSAGE, m->msg);
            return true;
        }
        case RETRO_ENVIRONMENT_SHUTDOWN: quit = true; emit(EV_CORE_EXIT, ""); return true;
        case RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY:
        case RETRO_ENVIRONMENT_GET_CORE_ASSETS_DIRECTORY: *(const char**)data = cfg.systemDir.c_str(); return true;
        case RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY: *(const char**)data = cfg.saveDir.c_str(); return true;
        case RETRO_ENVIRONMENT_GET_LIBRETRO_PATH: *(const char**)data = cfg.core.c_str(); return true;
        case RETRO_ENVIRONMENT_SET_PIXEL_FORMAT: pixelFormat = *(const retro_pixel_format*)data; return true;
        case RETRO_ENVIRONMENT_GET_LOG_INTERFACE: ((retro_log_callback*)data)->log = coreLog; return true;
        case RETRO_ENVIRONMENT_GET_PERF_INTERFACE: {
            auto* p = (retro_perf_callback*)data;
            p->get_time_usec = perfTime;
            p->get_cpu_features = perfFeatures;
            p->get_perf_counter = perfCounter;
            p->perf_register = p->perf_start = p->perf_stop = perfNoop;
            p->perf_log = perfLog;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_RUMBLE_INTERFACE:
            ((retro_rumble_interface*)data)->set_rumble_state = setRumble; return true;
        case RETRO_ENVIRONMENT_GET_INPUT_BITMASKS: return true;
        case RETRO_ENVIRONMENT_GET_LANGUAGE: *(unsigned*)data = RETRO_LANGUAGE_ENGLISH; return true;
        case RETRO_ENVIRONMENT_GET_JIT_CAPABLE: *(bool*)data = true; return true;
        case RETRO_ENVIRONMENT_GET_FASTFORWARDING: *(bool*)data = fast(); return true;
        case RETRO_ENVIRONMENT_SET_FASTFORWARDING_OVERRIDE: return netRuns;
        case RETRO_ENVIRONMENT_SET_NETPACKET_INTERFACE:
            net.setInterface((const retro_netpacket_callback*)data); return true;
        case RETRO_ENVIRONMENT_GET_USERNAME:
            // The DS core also makes the console's network address from it, which must differ between players.
            if (!netPlan.on || netPlan.name.empty()) return false;
            *(const char**)data = netPlan.name.c_str(); return true;
        case RETRO_ENVIRONMENT_GET_AUDIO_VIDEO_ENABLE: if (data) *(int*)data = 3; return true;
        case RETRO_ENVIRONMENT_GET_CLEAR_ALL_THREAD_WAITS_CB:
            // mupen64plus calls this pointer without checking it.
            *(retro_environment_t*)data = clearThreadWaits; return true;

        case RETRO_ENVIRONMENT_GET_CORE_OPTIONS_VERSION: *(unsigned*)data = 2; return true;
        case RETRO_ENVIRONMENT_SET_VARIABLES: addVariables((const retro_variable*)data); return true;
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS: addDefinitions((const retro_core_option_definition*)data); return true;
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_INTL:
            addDefinitions(((const retro_core_options_intl*)data)->us); return true;
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_V2:
            if (data) addDefinitions(((const retro_core_options_v2*)data)->definitions);
            return true;
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_V2_INTL:
            if (auto* us = ((const retro_core_options_v2_intl*)data)->us) addDefinitions(us->definitions);
            return true;
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_DISPLAY:
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_UPDATE_DISPLAY_CALLBACK: return true;
        case RETRO_ENVIRONMENT_SET_VARIABLE: {
            if (!data) return true;
            auto* v = (const retro_variable*)data;
            std::lock_guard<std::mutex> l(optMutex);
            for (auto& o : options)
                if (v->key && v->value && o.key == v->key && hasValue(o, v->value)) {
                    o.value = v->value;
                    optionsDirty = true;
                    return true;
                }
            return false;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE: {
            auto* v = (retro_variable*)data;
            v->value = nullptr;
            std::lock_guard<std::mutex> l(optMutex);
            for (auto& o : options)
                if (o.key == v->key) { v->value = interned.insert(o.value).first->c_str(); return true; }
            return false;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE: *(bool*)data = optionsDirty.exchange(false); return true;

        case RETRO_ENVIRONMENT_GET_PREFERRED_HW_RENDER: *(unsigned*)data = RETRO_HW_CONTEXT_VULKAN; return true;
        case RETRO_ENVIRONMENT_SET_HW_RENDER: {
            auto* cb = (retro_hw_render_callback*)data;
            if (cb->context_type == RETRO_HW_CONTEXT_NONE) { wantsHw = false; return true; }
            if (cb->context_type != RETRO_HW_CONTEXT_VULKAN) return false;
            hwRender = *cb;
            wantsHw = true;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_HW_RENDER_CONTEXT_NEGOTIATION_INTERFACE_SUPPORT: {
            auto* i = (retro_hw_render_context_negotiation_interface*)data;
            i->interface_version = i->interface_type == RETRO_HW_RENDER_CONTEXT_NEGOTIATION_INTERFACE_VULKAN
                // The other cores are tested with version 1 and choose another way when they see 2.
                ? (cfg.system == XBOX ? 2 : 1) : 0;
            return true;
        }
        case RETRO_ENVIRONMENT_SET_HW_RENDER_CONTEXT_NEGOTIATION_INTERFACE: {
            auto* i = (const retro_hw_render_context_negotiation_interface*)data;
            if (i->interface_type != RETRO_HW_RENDER_CONTEXT_NEGOTIATION_INTERFACE_VULKAN) return false;
            negotiation = (const retro_hw_render_context_negotiation_interface_vulkan*)i;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_HW_RENDER_INTERFACE:
            if (!wantsHw || !vk.ready()) return false;
            *(const retro_hw_render_interface**)data = (const retro_hw_render_interface*)vk.interface();
            return true;
        case RETRO_ENVIRONMENT_SET_SYSTEM_AV_INFO: setTiming((const retro_system_av_info*)data); return true;
        case RETRO_ENVIRONMENT_SET_GEOMETRY:
            coreAspect = ((const retro_game_geometry*)data)->aspect_ratio; return true;
        case RETRO_ENVIRONMENT_SET_INPUT_DESCRIPTORS:
        case RETRO_ENVIRONMENT_SET_CONTROLLER_INFO:
        case RETRO_ENVIRONMENT_SET_SUBSYSTEM_INFO:
        case RETRO_ENVIRONMENT_SET_SUPPORT_NO_GAME:
        case RETRO_ENVIRONMENT_SET_MEMORY_MAPS:
        case RETRO_ENVIRONMENT_SET_CONTENT_INFO_OVERRIDE:
        case RETRO_ENVIRONMENT_SET_PERFORMANCE_LEVEL:
            // The content-info override is declined so need_fullpath from system_info stays authoritative.
            return cmd != RETRO_ENVIRONMENT_SET_CONTENT_INFO_OVERRIDE;
        default: return false;
    }
}

// ---------------------------------------------------------------- layout

Rect fit(float ww, float wh, float aspect, unsigned nativeW, unsigned nativeH) {
    if (fillScreen) return {0, 0, ww, wh};
    float w = ww, h = ww / aspect;
    if (h > wh) { h = wh; w = wh * aspect; }
    if (integerScale && nativeW && nativeH) {
        int k = (int)std::min(ww / nativeW, wh / nativeH);
        if (k >= 1) { w = (float)(k * nativeW); h = (float)(k * nativeH); }
    }
    return {std::floor((ww - w) / 2), std::floor((wh - h) / 2), std::floor(w), std::floor(h)};
}

// The largest 4:3 rectangle, whatever the Widescreen setting says: the small DS screen is never stretched.
Rect plain(float x, float y, float ww, float wh) {
    float w = std::min(ww, wh * 4 / 3), h = w * 3 / 4;
    return {std::floor(x + (ww - w) / 2), std::floor(y + (wh - h) / 2), std::floor(w), std::floor(h)};
}

// Both DS screens in one window. "Swap screens" decides which one is first or big.
void singleWindow(std::vector<Region>& out, float ww, float wh, unsigned nw, unsigned nh, Rect& touch) {
    const Rect src[2] = {{0, 0, 1, 0.5f}, {0, 0.5f, 1, 0.5f}};
    const float aspect = 4.f / 3;
    const int big = swapScreens ? 1 : 0, small = 1 - big;
    const bool lying = ww >= wh;
    Rect dst[2];
    int layout = dsLayout;
    if (layout == DS_SIDE && !lying) layout = DS_STACKED;
    if (layout == DS_ONE || layout == DS_BLEND) {
        dst[big] = fit(ww, wh, aspect, nw, nh);
        out.push_back({src[big], dst[big]});
        if (layout == DS_ONE) { touch = big == 1 ? dst[1] : Rect{}; return; }
        const Rect& b = dst[big];
        static const float sizes[] = {0.26f, 0.34f, 0.44f};
        const float h = std::min(b.h * sizes[std::clamp(dsSize.load(), 0, 2)], b.w * 0.6f), w = h * aspect, gap = b.h * 0.02f;
        const int corner = dsCorner;
        const Rect s{corner & 1 ? b.x + gap : b.x + b.w - w - gap, corner & 2 ? b.y + gap : b.y + b.h - h - gap, w, h};
        // Drawn into the picture on the CPU, because the presenter can only copy.
        inset = {true, big, (s.x - b.x) / b.w, (s.y - b.y) / b.h, w / b.w, h / b.h};
        out.back().src = {0, 0, 1, 1};
        touch = small == 1 ? s : b;
        return;
    }
    if (layout == DS_LARGE && lying) {
        float bw = fillScreen ? ww * 0.7f : std::min(wh * aspect, ww * 0.72f);
        float sw = std::min(ww - bw, wh * 0.6f * aspect), left = std::floor((ww - bw - sw) / 2);
        dst[big] = fit(bw, wh, aspect, nw, nh); dst[big].x += left;
        dst[small] = plain(left + bw, 0, sw, wh);
    } else if (layout == DS_LARGE) {
        dst[big] = fit(ww, std::min(wh * 0.62f, ww / aspect), aspect, nw, nh);
        dst[small] = plain(0, dst[big].y + dst[big].h, ww, wh - dst[big].y - dst[big].h);
    } else {
        const bool side = layout == DS_SIDE;
        dst[big] = fit(side ? ww / 2 : ww, side ? wh : wh / 2, aspect, nw, nh);
        dst[small] = dst[big];
        if (side) dst[small].x += ww / 2; else dst[small].y += wh / 2;
    }
    out.push_back({src[big], dst[big]});
    out.push_back({src[small], dst[small]});
    touch = dst[1];
}

void buildLayout(std::vector<Region> (&out)[2], unsigned w, unsigned h) {
    const int main = swapScreens ? 1 : 0, other = 1 - main;
    const bool both = vk.hasWindow(0) && vk.hasWindow(1);
    const int only = vk.hasWindow(main) ? main : other;
    if (cfg.system == NDS) {
        const Rect top{0, 0, 1, 0.5f}, bottom{0, 0.5f, 1, 0.5f};
        const float aspect = 256.f / 192.f;
        int win;
        Rect dst, touch;
        inset.on = false;
        if (both) {
            out[main].push_back({top, fit(vk.width(main), vk.height(main), aspect, w, h / 2)});
            win = other;
            dst = fit(vk.width(win), vk.height(win), aspect, w, h / 2);
        } else {
            singleWindow(out[only], vk.width(only), vk.height(only), w, h / 2, touch);
            std::lock_guard<std::mutex> l(touchMutex);
            touchWindow = only;
            touchRect = touch;
            return;
        }
        out[win].push_back({bottom, dst});
        std::lock_guard<std::mutex> l(touchMutex);
        touchWindow = win;
        touchRect = dst;
    } else {
        float aspect = coreAspect;
        if (aspect <= 0) aspect = (float)w / (float)h;
        // Integer scale only makes sense for the pixel-art system here.
        const bool pixel = cfg.system == GBA;
        out[only].push_back({{0, 0, 1, 1}, fit(vk.width(only), vk.height(only), aspect,
                                               pixel ? w : 0, pixel ? h : 0)});
    }
}

// Draws the small DS screen into the big one, with edges that fade out, so there is no frame between the two.
const uint32_t* blend(const uint32_t* px, unsigned w, unsigned h, int k, unsigned& outW, unsigned& outH) {
    static std::vector<uint32_t> canvas;
    static std::vector<uint8_t> mask;
    static int maskW = 0, maskH = 0;
    const int nh = (int)h / 2, cw = (int)w * k, ch = nh * k;
    canvas.resize((size_t)cw * ch);
    const uint32_t* big = px + (size_t)(inset.big ? nh : 0) * w;
    const uint32_t* small = px + (size_t)(inset.big ? 0 : nh) * w;
    for (int y = 0; y < nh; y++) {
        uint32_t* row = &canvas[(size_t)y * k * cw];
        for (unsigned x = 0; x < w; x++) std::fill_n(row + x * k, k, big[(size_t)y * w + x]);
        for (int i = 1; i < k; i++) memcpy(row + (size_t)i * cw, row, (size_t)cw * 4);
    }
    const int iw = std::clamp((int)(inset.w * cw), 8, cw), ih = std::clamp((int)(inset.h * ch), 8, ch);
    const int x0 = std::clamp((int)(inset.x * cw), 0, cw - iw), y0 = std::clamp((int)(inset.y * ch), 0, ch - ih);
    if (maskW != iw || maskH != ih) {
        maskW = iw; maskH = ih;
        mask.resize((size_t)iw * ih);
        // Measured in the height of the small screen, so the fade is as wide on the sides as above, also when stretched.
        const float ax = 4.f / 3 / iw, ay = 1.f / ih, soft = 0.09f, round = 0.12f;
        for (int y = 0; y < ih; y++) for (int x = 0; x < iw; x++) {
            const float qx = std::fabs((x + 0.5f) * ax - 2.f / 3) - 2.f / 3 + round, qy = std::fabs((y + 0.5f) * ay - 0.5f) - 0.5f + round;
            const float d = std::hypot(std::max(qx, 0.f), std::max(qy, 0.f)) + std::min(std::max(qx, qy), 0.f) - round;
            const float t = std::clamp(-d / soft, 0.f, 1.f);
            mask[(size_t)y * iw + x] = (uint8_t)(t * t * (3 - 2 * t) * 255);
        }
    }
    auto mix = [](uint32_t a, uint32_t b, uint32_t t) {   // t: 0 to 256
        const uint32_t rb = ((a & 0xff00ff) * (256 - t) + (b & 0xff00ff) * t) >> 8 & 0xff00ff;
        const uint32_t g = ((a & 0x00ff00) * (256 - t) + (b & 0x00ff00) * t) >> 8 & 0x00ff00;
        return rb | g;
    };
    const uint32_t stepX = ((uint32_t)w << 8) / iw, stepY = ((uint32_t)nh << 8) / ih;
    for (int y = 0; y < ih; y++) {
        const uint32_t sy = std::min(y * stepY, (uint32_t)(nh - 1) << 8);
        const uint32_t* a = small + (size_t)(sy >> 8) * w;
        const uint32_t* b = (int)(sy >> 8) + 1 < nh ? a + w : a;
        uint32_t* d = &canvas[(size_t)(y0 + y) * cw + x0];
        const uint8_t* m = &mask[(size_t)y * iw];
        for (int x = 0; x < iw; x++) {
            if (!m[x]) continue;
            const uint32_t sx = std::min(x * stepX, (uint32_t)(w - 1) << 8), i = sx >> 8, j = std::min(i + 1, w - 1);
            const uint32_t c = mix(mix(a[i], a[j], sx & 255), mix(b[i], b[j], sx & 255), sy & 255);
            d[x] = mix(d[x], c, m[x] + (m[x] >> 7));
        }
    }
    outW = cw; outH = ch;
    return canvas.data();
}

void showSoftware(const void* data, unsigned w, unsigned h, size_t pitch, const std::vector<Region> (&regions)[2]) {
    const Filter filter = (Filter)filterMode.load();
    if (inset.on && pitch == (size_t)w * 4 && (vk.hasWindow(0) || vk.hasWindow(1))) {
        unsigned cw, ch;
        const uint32_t* px = blend((const uint32_t*)data, w, h, filter == Filter::Smooth ? 2 : 4, cw, ch);
        vk.presentSoftware(px, cw, ch, (size_t)cw * 4, regions, Filter::Smooth, false);
        return;
    }
    vk.presentSoftware(data, w, h, pitch, regions, filter, exactScale);
}

// Shows the last picture of a paused DS game again, after the layout or the window changed.
void redraw() {
    if (!paused || !vk.ready() || lastFrame.empty() || !lastW || !lastH) return;
    std::vector<Region> regions[2];
    if (!vk.hasWindow(0) && !vk.hasWindow(1)) return;
    vk.beginFrame();
    buildLayout(regions, lastW, lastH);
    showSoftware(lastFrame.data(), lastW, lastH, (size_t)lastW * 4, regions);
}

void videoRefresh(const void* data, unsigned w, unsigned h, size_t pitch) {
    if (!data || !w || !h) return;  // duplicate frame: the screens keep showing the last one
    auto now = Clock::now();
    if (fast() && now - lastPresent < std::chrono::milliseconds(15)) return;
    lastPresent = now;
    std::vector<Region> regions[2];
    if (vk.hasWindow(0) || vk.hasWindow(1)) buildLayout(regions, w, h);
    const Filter filter = (Filter)filterMode.load();
    if (w != lastW || h != lastH) {  // a 1x1 or 50x16 picture means the N64 renderer has nothing to show
        LOGI("Core picture %ux%u, %s", w, h, data == RETRO_HW_FRAME_BUFFER_VALID ? "Vulkan" : "software");
        lastW = w; lastH = h;
    }
    shownFrames++;
    if (data == RETRO_HW_FRAME_BUFFER_VALID) {
        vk.presentHardware(w, h, regions, filter == Filter::Nearest ? filter : Filter::Smooth);
        return;
    }
    if (pixelFormat != RETRO_PIXEL_FORMAT_XRGB8888) {
        convert.resize((size_t)w * h);
        for (unsigned y = 0; y < h; y++) {
            auto* s = (const uint16_t*)((const uint8_t*)data + y * pitch);
            uint32_t* d = &convert[(size_t)y * w];
            for (unsigned x = 0; x < w; x++) {
                uint32_t p = s[x], r, g, b;
                if (pixelFormat == RETRO_PIXEL_FORMAT_RGB565) {
                    r = p >> 11; g = (p >> 5) & 63; b = p & 31;
                    g = (g << 2) | (g >> 4);
                } else {
                    r = (p >> 10) & 31; g = (p >> 5) & 31; b = p & 31;
                    g = (g << 3) | (g >> 2);
                }
                r = (r << 3) | (r >> 2);
                b = (b << 3) | (b >> 2);
                d[x] = 0xff000000u | (r << 16) | (g << 8) | b;
            }
        }
        data = convert.data();
        pitch = (size_t)w * 4;
    }
    if (cfg.system == NDS) {
        lastFrame.resize((size_t)w * h);
        for (unsigned y = 0; y < h; y++) memcpy(&lastFrame[(size_t)y * w], (const uint8_t*)data + y * pitch, (size_t)w * 4);
        data = lastFrame.data();
        pitch = (size_t)w * 4;
    }
    showSoftware(data, w, h, pitch, regions);
}

void audioSample(int16_t l, int16_t r) { int16_t s[2] = {l, r}; audio.push(s, 1); }
size_t audioBatch(const int16_t* d, size_t n) { audio.push(d, n); return n; }
void inputPoll() {}

NetInput localInput() {
    NetInput in;
    in.buttons = (uint16_t)buttons.load();
    for (int i = 0; i < 4; i++) in.axes[i] = (int8_t)(axes[i].load() / 258);
    return in;
}

int16_t sessionInput(unsigned port, unsigned device, unsigned index, unsigned id) {
    const NetInput in = net.input(port);
    switch (device & RETRO_DEVICE_MASK) {
        case RETRO_DEVICE_JOYPAD:
            if (id == RETRO_DEVICE_ID_JOYPAD_MASK) return (int16_t)in.buttons;
            return id < 16 ? (in.buttons >> id) & 1 : 0;
        case RETRO_DEVICE_ANALOG:
            if (index <= RETRO_DEVICE_INDEX_ANALOG_RIGHT && id <= 1) return (int16_t)(in.axes[index * 2 + id] * 258);
            if (index == RETRO_DEVICE_INDEX_ANALOG_BUTTON && id < 16) return ((in.buttons >> id) & 1) ? 0x7fff : 0;
            return 0;
        default: return 0;
    }
}

int16_t inputState(unsigned port, unsigned device, unsigned index, unsigned id) {
    if (net.drives()) return sessionInput(port, device, index, id);
    if (port != 0) return 0;
    switch (device & RETRO_DEVICE_MASK) {
        case RETRO_DEVICE_JOYPAD:
            if (id == RETRO_DEVICE_ID_JOYPAD_MASK) return (int16_t)(buttons.load() & 0xffff);
            return id < 16 ? (buttons.load() >> id) & 1 : 0;
        case RETRO_DEVICE_ANALOG:
            if (index != RETRO_DEVICE_INDEX_ANALOG_BUTTON) analogPolled = true;
            if (index <= RETRO_DEVICE_INDEX_ANALOG_RIGHT && id <= 1) return axes[index * 2 + id];
            if (index == RETRO_DEVICE_INDEX_ANALOG_BUTTON && id < 16) return ((buttons.load() >> id) & 1) ? 0x7fff : 0;
            return 0;
        case RETRO_DEVICE_POINTER:
            if (index != 0) return 0;
            if (id == RETRO_DEVICE_ID_POINTER_X) return pointerX;
            if (id == RETRO_DEVICE_ID_POINTER_Y) return pointerY;
            if (id == RETRO_DEVICE_ID_POINTER_PRESSED) return pointerDown;
            if (id == RETRO_DEVICE_ID_POINTER_COUNT) return pointerDown;
            return 0;
        default: return 0;
    }
}

// ---------------------------------------------------------------- files

bool readFile(const std::string& path, std::vector<uint8_t>& out) {
    FILE* f = fopen(path.c_str(), "rb");
    if (!f) return false;
    fseeko(f, 0, SEEK_END);
    off_t size = ftello(f);
    fseeko(f, 0, SEEK_SET);
    out.resize(size > 0 ? (size_t)size : 0);
    bool ok = size >= 0 && fread(out.data(), 1, out.size(), f) == out.size();
    fclose(f);
    return ok;
}

// Write to a temporary file first so a crash or a full disk never damages the old one.
bool writeFile(const std::string& path, const void* data, size_t size) {
    std::string tmp = path + ".tmp";
    FILE* f = fopen(tmp.c_str(), "wb");
    if (!f) return false;
    bool ok = fwrite(data, 1, size, f) == size;
    ok = fflush(f) == 0 && ok;
    fsync(fileno(f));
    ok = fclose(f) == 0 && ok;
    if (ok && rename(tmp.c_str(), path.c_str()) == 0) return true;
    unlink(tmp.c_str());
    return false;
}

void loadSram() {
    size_t size = core.retro_get_memory_size(RETRO_MEMORY_SAVE_RAM);
    auto* mem = (uint8_t*)core.retro_get_memory_data(RETRO_MEMORY_SAVE_RAM);
    if (!mem || !size) return;
    std::vector<uint8_t> file;
    if (readFile(cfg.sram, file) && !file.empty()) {
        if (file.size() != size) LOGW("Save file is %zu bytes, core expects %zu", file.size(), size);
        memcpy(mem, file.data(), std::min(size, file.size()));
        LOGI("Loaded save %s", cfg.sram.c_str());
    }
    sramShadow.assign(mem, mem + size);
}

void saveSram() {
    if (net.foreign() || (netPlan.on && netPlan.sync && netPlan.slot)) return;  // the host's game, not ours
    size_t size = core.retro_get_memory_size(RETRO_MEMORY_SAVE_RAM);
    auto* mem = (uint8_t*)core.retro_get_memory_data(RETRO_MEMORY_SAVE_RAM);
    if (!mem || !size) return;
    if (sramShadow.size() == size && !memcmp(sramShadow.data(), mem, size)) return;
    std::vector<uint8_t> snap(mem, mem + size);
    if (writeFile(cfg.sram, snap.data(), size)) sramShadow.swap(snap);
    else emit(EV_MESSAGE, "Could not write the save file. Check storage access and free space.");
}

// ---------------------------------------------------------------- multiplayer

void attachNet(int fd, int mode, int slot, int delay) {
    const bool sync = mode == (int)NetMode::Sync;
    if (sync && cfg.system != GBA && cfg.system != N64) {
        close(fd);
        emit(EV_NET, "ended unsupported");
        return;
    }
    retro_system_info info{};
    core.retro_get_system_info(&info);
    NetHost h;
    h.stateSize = [] { return core.retro_serialize_size(); };
    h.save = [](void* p, size_t n) { return core.retro_serialize(p, n); };
    h.load = [](const void* p, size_t n) { return core.retro_unserialize(p, n); };
    h.memory = [](unsigned id) { return core.retro_get_memory_data(id); };
    h.memorySize = [](unsigned id) { return core.retro_get_memory_size(id); };
    if (cfg.system == N64) h.plug = [](unsigned port, bool on) {
        core.retro_set_controller_port_device(port, on ? RETRO_DEVICE_JOYPAD : RETRO_DEVICE_NONE);
    };
    h.event = [](const std::string& s) { LOGI("Session event: %s", s.c_str()); emit(EV_NET, s); };
    h.interrupted = [] { std::lock_guard<std::mutex> l(cmdMutex); return quit || paused || !commands.empty(); };
    h.dsWireless = cfg.system == NDS;
    h.sharedPad = cfg.system == GBA;
    h.fixedStateSize = cfg.system == N64;
    if (cfg.system == GBA) h.buttonMask = 0x0dfd;  // the others are turbo and light sensor keys with a memory of their own
    Sha256 id;
    const uint8_t system = (uint8_t)cfg.system;
    id.add(&system, 1);
    if (sync) {
        const NetHash file = netHashFile(cfg.core);
        id.add(file.data(), file.size());
        h.rom = netHashFile(cfg.rom);
        std::map<std::string, std::string> all;
        {
            std::lock_guard<std::mutex> l(optMutex);
            for (auto& o : options) if (!netCosmeticOption(o.key)) all[o.key] = o.value;
        }
        Sha256 o;
        for (auto& [k, v] : all) { o.add(k.c_str(), k.size() + 1); o.add(v.c_str(), v.size() + 1); }
        h.options = o.done();
    } else {
        const std::string name = info.library_name ? info.library_name : "";
        const char* version = net.protocol() ? net.protocol() : info.library_version ? info.library_version : "";
        id.add(name.data(), name.size());
        id.add(version, strlen(version));
    }
    h.core = id.done();
    net.attach(fd, (NetMode)mode, slot, delay, std::move(h));
    netRuns = net.active();
}

// ---------------------------------------------------------------- game thread

bool boot() {
    if (!core.load(cfg.core)) { emit(EV_FATAL, "The emulator core could not be loaded."); return false; }
    core.retro_set_environment(environment);
    core.retro_set_video_refresh(videoRefresh);
    core.retro_set_audio_sample(audioSample);
    core.retro_set_audio_sample_batch(audioBatch);
    core.retro_set_input_poll(inputPoll);
    core.retro_set_input_state(inputState);
    core.retro_init();

    retro_system_info info{};
    core.retro_get_system_info(&info);
    LOGI("Core: %s %s", info.library_name, info.library_version);
    retro_game_info game{};
    game.path = cfg.rom.c_str();
    if (!info.need_fullpath) {
        if (!readFile(cfg.rom, romData) || romData.empty()) {
            emit(EV_FATAL, "The game file could not be read.");
            return false;
        }
        game.data = romData.data();
        game.size = romData.size();
    }
    if (!core.retro_load_game(&game)) {
        emit(EV_FATAL, cfg.system == PS2
                 ? "The PS2 core could not start this game. Check that your PS2 BIOS is in DualWield/system/pcsx2/bios."
                 : "The core could not load this game. The file may be damaged or unsupported.");
        return false;
    }
    core.retro_set_controller_port_device(0, RETRO_DEVICE_JOYPAD);  // a pad with sticks, as RetroArch announces it
    loadSram();

    if (!vk.loadDriver(cfg.hookDir, cfg.driverDir, cfg.driverName) ||
        !vk.createDevice(wantsHw ? negotiation : nullptr)) {
        emit(EV_FATAL, "Vulkan could not be started with this graphics driver. Try the system driver in Settings.");
        return false;
    }
    if (wantsHw && hwRender.context_reset) hwRender.context_reset();
    retro_system_av_info av{};
    core.retro_get_system_av_info(&av);
    setTiming(&av);
    LOGI("Running on %s", vk.gpuName().c_str());
    return true;
}

void loop() {
    auto next = Clock::now();
    auto fpsStart = next;
    uint64_t fpsFrames = 0;
    bool announced = false;
    double runMs = 0;
    int timed = 0;
    bool pauseSaved = false;
    while (!quit) {
        drainCommands();
        if (net.active() || net.drives()) {
            net.setPaused(paused);
            const bool run = net.step(localInput(), 8);
            netRuns = net.active();
            if (!run) {
                next = Clock::now();
                if (net.held()) { audio.setPaused(true); fpsStart = next; fpsFrames = shownFrames; }
                if (paused && !pauseSaved) { pauseSaved = true; saveSram(); }
                continue;
            }
            pauseSaved = false;
        }
        if (paused && !net.active()) {
            audio.setPaused(true);
            saveSram();
            std::unique_lock<std::mutex> l(cmdMutex);
            cmdCv.wait(l, [] { return !paused || quit || !commands.empty(); });
            next = fpsStart = Clock::now();
            fpsFrames = shownFrames;
            continue;
        }
        audio.setPaused(false);
        vk.beginFrame();
        const auto runStart = Clock::now();
        core.retro_run();
        net.afterFrame();
        runMs += std::chrono::duration<double, std::milli>(Clock::now() - runStart).count();
        frameCount++;
        if (++timed == 300) {  // about every 5 s: enough to diagnose a slow game from logcat
            LOGI("%.1f fps shown, %.2f ms per frame in the core and submit", measuredFps.load(), runMs / timed);
            timed = 0;
            runMs = 0;
        }
        if (frameCount % 300 == 0) saveSram();
        if (!announced && shownFrames >= 120) { announced = true; emit(EV_RUNNING, vk.gpuName()); }

        auto now = Clock::now();
        std::chrono::duration<double> span = now - fpsStart;
        if (span.count() >= 1.0) {
            measuredFps = (float)((shownFrames - fpsFrames) / span.count());
            fpsStart = now;
            fpsFrames = shownFrames;
        }
        if (fast()) { next = now; continue; }
        next += std::chrono::nanoseconds((int64_t)(1e9 / coreFps.load() * net.pace()));
        if (now - next > std::chrono::milliseconds(60)) next = now;  // too slow: do not try to catch up
        else std::this_thread::sleep_until(next);
    }
}

void* gameThread(void*) {
    pthread_setname_np(pthread_self(), "DualWieldGame");
    setpriority(PRIO_PROCESS, gettid(), -10);
    if (boot()) {
        loop();
        saveSram();
        net.detach();
        audio.close();
        core.retro_unload_game();  // PS2 memory cards are flushed here
    }
    // Nothing else is torn down: the process exits right after this.
    finished = true;
    cmdCv.notify_all();
    return nullptr;
}

std::string str(JNIEnv* env, jstring s) {
    if (!s) return "";
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    env->ReleaseStringUTFChars(s, c);
    return out;
}

}  // namespace

#define JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_dev_dualwield_emu_Native_##name

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) { gVm = vm; return JNI_VERSION_1_6; }

JNI(void, start)(JNIEnv* env, jobject, jobject activity, jint system, jobjectArray paths, jobjectArray opts) {
    if (gThreadStarted) return;
    auto at = [&](jobjectArray a, int i) {
        auto s = (jstring)env->GetObjectArrayElement(a, i);
        std::string r = str(env, s);
        env->DeleteLocalRef(s);
        return r;
    };
    cfg.system = system;
    std::string* fields[] = {&cfg.core, &cfg.rom, &cfg.systemDir, &cfg.saveDir, &cfg.sram,
                             &cfg.hookDir, &cfg.driverDir, &cfg.driverName};
    for (int i = 0; i < 8; i++) *fields[i] = at(paths, i);
    for (int i = 0; i + 1 < env->GetArrayLength(opts); i += 2) cfg.overrides.emplace_back(at(opts, i), at(opts, i + 1));
    gActivity = env->NewGlobalRef(activity);
    gOnEvent = env->GetMethodID(env->GetObjectClass(activity), "onNativeEvent", "(ILjava/lang/String;)V");
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, 8 * 1024 * 1024);
    gThreadStarted = pthread_create(&gThread, &attr, gameThread, nullptr) == 0;
    pthread_attr_destroy(&attr);
}

// Asks the game to end and waits until saves are on disk. Returns false on timeout.
JNI(jboolean, stop)(JNIEnv*, jobject, jint timeoutMs) {
    if (!gThreadStarted) return true;
    { std::lock_guard<std::mutex> l(cmdMutex); quit = true; }
    cmdCv.notify_all();
    for (int i = 0; i < timeoutMs / 10 && !finished; i++) usleep(10000);
    return finished;
}

JNI(void, setSurface)(JNIEnv* env, jobject, jint index, jobject surface) {
    ANativeWindow* w = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    auto done = std::make_shared<std::atomic<bool>>(false);
    post([=] {
        if (vk.ready()) { vk.setWindow(index, w); redraw(); }
        else if (w) ANativeWindow_release(w);
        *done = true;
    });
    // On teardown let the renderer drop its swapchain before Android frees the surface.
    if (!surface) for (int i = 0; i < 100 && !*done && !finished; i++) usleep(10000);
}

JNI(void, setPaused)(JNIEnv*, jobject, jboolean p) {
    { std::lock_guard<std::mutex> l(cmdMutex); paused = p; }
    cmdCv.notify_all();
}

JNI(void, setButton)(JNIEnv*, jobject, jint id, jboolean down) {
    if (down) buttons.fetch_or(1u << id); else buttons.fetch_and(~(1u << id));
}

JNI(void, setAxis)(JNIEnv*, jobject, jint axis, jfloat v) {
    if (axis < 0 || axis >= 4) return;
    axes[axis] = (int16_t)(std::max(-1.f, std::min(1.f, v)) * 32767.f);
    static int logged = 0;  // UI thread only
    static Clock::time_point last{};
    if (std::fabs(v) < 0.5f || logged >= 6 || Clock::now() - last < std::chrono::seconds(5)) return;
    logged++;
    last = Clock::now();
    LOGI("Stick axis %d is %.2f; the core %s the sticks", axis, v, analogPolled ? "reads" : "has never read");
}

JNI(jboolean, touch)(JNIEnv*, jobject, jint window, jfloat x, jfloat y, jint action) {
    static bool tracking = false;  // UI thread only
    if (action == 2) { tracking = false; pointerDown = false; return true; }
    std::lock_guard<std::mutex> l(touchMutex);
    if (window != touchWindow || touchRect.w <= 0) return false;
    float u = (x - touchRect.x) / touchRect.w, v = (y - touchRect.y) / touchRect.h;
    if (action == 0) tracking = u >= 0 && u <= 1 && v >= 0 && v <= 1;
    if (!tracking) return false;
    u = std::max(0.f, std::min(1.f, u));
    v = std::max(0.f, std::min(1.f, v));
    pointerX = (int16_t)((u * 2 - 1) * 32767);
    pointerY = (int16_t)(v * 32767);  // the touch screen is the lower half of the core's frame
    pointerDown = true;
    return true;
}

JNI(void, setDisplay)(JNIEnv*, jobject, jint filter, jboolean integer, jboolean swap,
                        jboolean fill, jboolean exact) {
    filterMode = filter;
    integerScale = integer;
    swapScreens = swap;
    fillScreen = fill;
    exactScale = exact;
    post(redraw);
}

JNI(void, setDsLayout)(JNIEnv*, jobject, jint layout, jint corner, jint size) {
    dsLayout = layout;
    dsCorner = corner;
    dsSize = size;
    post(redraw);
}

JNI(void, setFastForward)(JNIEnv*, jobject, jboolean on) { fastForward = on; }
JNI(jfloat, fps)(JNIEnv*, jobject) { return measuredFps; }
JNI(void, reset)(JNIEnv*, jobject) {
    post([] {
        if (net.sync() && net.slot()) { emit(EV_MESSAGE, "Only the host can restart the game"); return; }
        core.retro_reset();
        net.resync("reset");
    });
}

JNI(void, saveState)(JNIEnv* env, jobject, jstring path) {
    post([p = str(env, path)] {
        if (net.drives() && net.slot()) { emit(EV_MESSAGE, "This is the host's game. Only the host can save it."); return; }
        size_t size = core.retro_serialize_size();
        std::vector<uint8_t> buf(size);
        bool ok = size && core.retro_serialize(buf.data(), size) && writeFile(p, buf.data(), size);
        emit(EV_MESSAGE, ok ? "State saved" : "This game's state could not be saved");
    });
}

JNI(void, loadState)(JNIEnv* env, jobject, jstring path) {
    post([p = str(env, path)] {
        if (netPlan.on || net.active()) { emit(EV_MESSAGE, "Saved states can not be loaded while you play together"); return; }
        std::vector<uint8_t> buf;
        if (!readFile(p, buf) || buf.empty()) { emit(EV_MESSAGE, "No saved state in this slot"); return; }
        emit(EV_MESSAGE, core.retro_unserialize(buf.data(), buf.size()) ? "State loaded" : "The state could not be loaded");
    });
}

JNI(void, setOption)(JNIEnv* env, jobject, jstring key, jstring value) {
    std::string k = str(env, key), v = str(env, value);
    if (netRuns && netPlan.sync && !netCosmeticOption(k)) return;  // must stay equal for all players
    std::lock_guard<std::mutex> l(optMutex);
    for (auto& o : options) if (o.key == k && hasValue(o, v)) { o.value = v; optionsDirty = true; }
}

// Codes run every frame. The N64 core puts the old values back when one is turned off; the DS core does not.
JNI(void, setCheat)(JNIEnv* env, jobject, jstring code, jboolean on) {
    post([c = str(env, code), on] { if (!net.drives()) core.retro_cheat_set(0, on, c.c_str()); });
}

JNI(jstring, options)(JNIEnv* env, jobject) {
    std::string j = "[";
    std::lock_guard<std::mutex> l(optMutex);
    for (auto& o : options) {
        if (j.size() > 1) j += ',';
        j += "{\"key\":\"" + jsonEscape(o.key) + "\",\"label\":\"" + jsonEscape(o.label) +
             "\",\"value\":\"" + jsonEscape(o.value) + "\",\"values\":[";
        for (size_t i = 0; i < o.values.size(); i++)
            j += std::string(i ? "," : "") + "[\"" + jsonEscape(o.values[i].first) + "\",\"" + jsonEscape(o.values[i].second) + "\"]";
        j += "]}";
    }
    j += "]";
    return env->NewStringUTF(j.c_str());
}

JNI(jstring, gpuName)(JNIEnv* env, jobject) { return env->NewStringUTF(querySystemGpuName().c_str()); }

// ---------------------------------------------------------------- multiplayer

// Before start: how this game will be played together. mode: 0 the core's own wireless, 1 input sync. slot: 0 hosts.
JNI(void, prepareNet)(JNIEnv* env, jobject, jint mode, jint slot, jstring name) {
    if (gThreadStarted) return;
    netPlan = {true, mode == (int)NetMode::Sync, slot, str(env, name)};
}

// Takes over the file descriptor of the game channel. delay: input delay in frames, 0 = from the ping.
JNI(void, setNetFd)(JNIEnv*, jobject, jint fd, jint mode, jint slot, jint delay) {
    if (fd < 0) return;
    if (!gThreadStarted || finished || mode < 0 || mode > 1) { close(fd); return; }
    post([=] { attachNet(fd, mode, slot, delay); });
}

JNI(void, stopNet)(JNIEnv*, jobject) {
    post([] { net.detach(); netRuns = false; });
}

// Whether players may choose this setting freely while they play together.
JNI(jboolean, netCosmetic)(JNIEnv* env, jobject, jstring key) { return netCosmeticOption(str(env, key)); }
