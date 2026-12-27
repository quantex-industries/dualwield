#include "audio.h"
#include "log.h"
#include <algorithm>
#include <cstring>

bool Audio::open() {
    AAudioStreamBuilder* b = nullptr;
    if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return false;
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
    AAudioStreamBuilder_setChannelCount(b, 2);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_GAME);
    AAudioStreamBuilder_setDataCallback(b, onData, this);
    AAudioStreamBuilder_setErrorCallback(b, onError, this);
    aaudio_result_t r = AAudioStreamBuilder_openStream(b, &stream_);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK) {
        LOGW("Audio open failed: %s", AAudio_convertResultToText(r));
        stream_ = nullptr;
        return false;
    }
    deviceRate_ = AAudioStream_getSampleRate(stream_);
    AAudioStream_setBufferSizeInFrames(stream_, AAudioStream_getFramesPerBurst(stream_) * 2);
    primed_ = false;
    lost_ = false;
    read_.store(write_.load());
    AAudioStream_requestStart(stream_);
    LOGI("Audio: core %.0f Hz -> device %d Hz", coreRate_.load(), deviceRate_);
    return true;
}

void Audio::close() {
    if (!stream_) return;
    AAudioStream_requestStop(stream_);
    AAudioStream_close(stream_);
    stream_ = nullptr;
}

void Audio::setPaused(bool paused) {
    if (paused == paused_) return;
    paused_ = paused;
    if (paused) close();  // reopened by the next push()
}

void Audio::push(const int16_t* s, size_t frames) {
    if (paused_) return;
    if (lost_) close();   // output device changed, e.g. headphones
    if (!stream_ && !open()) return;
    size_t w = write_.load(std::memory_order_relaxed);
    size_t space = kCap - (w - read_.load(std::memory_order_acquire));
    frames = std::min(frames, space);  // overflow only happens in fast-forward: drop
    for (size_t i = 0; i < frames; i++) {
        size_t k = ((w + i) & (kCap - 1)) * 2;
        ring_[k] = s[i * 2];
        ring_[k + 1] = s[i * 2 + 1];
    }
    write_.store(w + frames, std::memory_order_release);
}

void Audio::render(float* out, int32_t frames) {
    const double rate = coreRate_.load();
    const double target = rate * 0.045;  // ~45 ms queued
    size_t r = read_.load(std::memory_order_relaxed);
    const size_t w = write_.load(std::memory_order_acquire);
    double avail = (double)(w - r);
    if (!primed_) {
        if (avail < target) { memset(out, 0, sizeof(float) * 2 * frames); return; }
        primed_ = true;
        smooth_ = avail;
        pos_ = 0;
    }
    if (avail > target * 4) {  // far behind (after fast-forward or a stall): catch up
        r = w - (size_t)target;
        avail = target;
        smooth_ = target;
    }
    smooth_ += (avail - smooth_) * 0.02;
    const double adjust = std::clamp((smooth_ - target) / target, -1.0, 1.0) * 0.005;
    const double step = rate / deviceRate_ * (1.0 + adjust);
    auto at = [&](size_t i, int c) { return (float)ring_[(i & (kCap - 1)) * 2 + c]; };
    for (int32_t i = 0; i < frames; i++) {
        if (w - r < 4) {
            memset(out + i * 2, 0, sizeof(float) * 2 * (frames - i));
            primed_ = false;
            break;
        }
        const float t = (float)pos_;
        for (int c = 0; c < 2; c++) {  // 4-point Hermite
            float a = at(r, c), b = at(r + 1, c), d = at(r + 2, c), e = at(r + 3, c);
            float c1 = 0.5f * (d - a), c2 = a - 2.5f * b + 2.f * d - 0.5f * e, c3 = 0.5f * (e - a) + 1.5f * (b - d);
            out[i * 2 + c] = std::clamp((((c3 * t + c2) * t + c1) * t + b) / 32768.f, -1.f, 1.f);
        }
        pos_ += step;
        const size_t adv = (size_t)pos_;
        pos_ -= (double)adv;
        r += std::min(adv, w - r);
    }
    read_.store(r, std::memory_order_release);
}

aaudio_data_callback_result_t Audio::onData(AAudioStream*, void* u, void* out, int32_t n) {
    ((Audio*)u)->render((float*)out, n);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}
void Audio::onError(AAudioStream*, void* u, aaudio_result_t) { ((Audio*)u)->lost_ = true; }
