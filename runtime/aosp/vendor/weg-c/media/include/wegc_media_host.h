// what bionic's headers have and the host's do not (force included)
#pragma once
#include <netdb.h> // a member of its structs is called __unused, a macro later
#include <sys/stat.h>   // has members of this name
#include <stddef.h>
#include <sys/ioctl.h>
#include <math.h>
#undef OVERFLOW   // a name in AIDL
#undef UNDERFLOW
#include <sys/endian.h>
#include <sys/cdefs.h>
#include <android/api-level.h>
typedef unsigned int uint_t;
#ifdef __cplusplus
extern "C" int android_get_application_target_sdk_version();   // Jni.cpp
struct _JNIEnv;
typedef _JNIEnv JNIEnv;
JNIEnv* wegcJniEnv();   // Jni.cpp
#define WEGC_JNIENV wegcJniEnv()   // for android_media_*.cpp of frameworks/base/media/jni
namespace android {
template <typename T> class sp;
class IBinder;
sp<IBinder> wegcMediaService();   // Service.cpp
sp<IBinder> wegcCameraService();
}
#include "wegc_host_libc.h"
#include <string.h>
#include <strings.h>
inline size_t strlcpy(char* to, const char* from, size_t size) {
    const size_t n = strlen(from);
    if (size != 0) {
        const size_t k = n < size ? n : size - 1;
        memcpy(to, from, k);
        to[k] = 0;
    }
    return n;
}
inline size_t strlcat(char* to, const char* from, size_t size) {
    const size_t n = strnlen(to, size);
    return n == size ? n + strlen(from) : n + strlcpy(to + n, from, size - n);
}
inline pid_t getTid() { return gettid(); }   // Thread::getTid
inline int androidGetThreadPriority(pid_t) { return 0; }
#else
#include <string.h>
static inline size_t strlcpy(char* to, const char* from, size_t size) {   // as above, for C (AOSP's effects factory)
    const size_t n = strlen(from);
    if (size != 0) {
        const size_t k = n < size ? n : size - 1;
        memcpy(to, from, k);
        to[k] = 0;
    }
    return n;
}
static inline size_t strlcat(char* to, const char* from, size_t size) {
    const size_t n = strnlen(to, size);
    return n == size ? n + strlen(from) : n + strlcpy(to + n, from, size - n);
}
#endif
#ifndef __unused
#define __unused __attribute__((__unused__))
#endif
#ifndef __packed
#define __packed __attribute__((__packed__))
#endif
#ifndef __INTRODUCED_IN
#define __INTRODUCED_IN(x)
#define __INTRODUCED_IN_LLNDK(x)
#endif
#ifdef __cplusplus
#include <algorithm>
#include <chrono>
#include <functional>
#include <list>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <vector>
#include <cutils/native_handle.h>
#include <hardware/gralloc.h>
// Codec2's handles as on a device: native_handle_t
#define __ANDROID__ 1
#include <C2Buffer.h>
#undef __ANDROID__
#endif
