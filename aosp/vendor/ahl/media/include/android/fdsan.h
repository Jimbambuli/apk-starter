#pragma once
enum android_fdsan_error_level { ANDROID_FDSAN_ERROR_LEVEL_WARN_ONCE, ANDROID_FDSAN_ERROR_LEVEL_WARN_ALWAYS };
static inline void android_fdsan_set_error_level(enum android_fdsan_error_level) {}
