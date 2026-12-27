#pragma once
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "DualWield", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "DualWield", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "DualWield", __VA_ARGS__)
