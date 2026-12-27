// AAudio output with a resampler that nudges its rate to track the emulation clock.
#pragma once
#include <aaudio/AAudio.h>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <vector>

class Audio {
public:
    ~Audio() { close(); }
    void setRate(double coreRate) { coreRate_.store(coreRate); }
    void push(const int16_t* stereo, size_t frames);  // game thread; never blocks
    void setPaused(bool paused);
    void close();

private:
    static constexpr size_t kCap = 1 << 14;  // frames, power of two
    int16_t ring_[kCap * 2]{};
    std::atomic<size_t> write_{0}, read_{0};
    std::atomic<double> coreRate_{48000.0};
    std::atomic<bool> lost_{false};
    AAudioStream* stream_ = nullptr;
    int deviceRate_ = 48000;
    bool paused_ = false;
    double pos_ = 0;          // fractional read position (callback only)
    double smooth_ = 0;       // smoothed fill level (callback only)
    bool primed_ = false;     // callback only

    bool open();
    void render(float* out, int32_t frames);
    static aaudio_data_callback_result_t onData(AAudioStream*, void*, void*, int32_t);
    static void onError(AAudioStream*, void*, aaudio_result_t);
};
