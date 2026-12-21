#pragma once
// Host stub: Android logcat calls become no-ops in tests.
#define ANDROID_LOG_INFO 4
#define ANDROID_LOG_ERROR 6
static inline int __android_log_print(int, const char*, const char*, ...) {
    return 0;
}
