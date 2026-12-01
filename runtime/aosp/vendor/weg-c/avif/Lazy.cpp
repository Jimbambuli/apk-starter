// libmediandk as crabbyavif uses it: libwegc_stagefright, loaded with the first call (not exported)
#include <dlfcn.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>

static void* real(const char* name) {
    static void* h = dlopen("libwegc_stagefright.so", RTLD_NOW);
    return h ? dlsym(h, name) : nullptr;
}
#define LAZY(none, type, name, params, args)                                   \
    extern "C" __attribute__((visibility("hidden"))) type name params {        \
        static const auto f = reinterpret_cast<decltype(&name)>(real(#name));  \
        return f ? f args : none;                                              \
    }
#ifdef __LP64__
using Offset = off_t;
#else
using Offset = int32_t;
#endif
constexpr media_status_t kNo = AMEDIA_ERROR_UNSUPPORTED;
LAZY(nullptr, AMediaCodec*, AMediaCodec_createCodecByName, (const char* n), (n))
LAZY(nullptr, AMediaCodec*, AMediaCodec_createDecoderByType, (const char* t), (t))
LAZY(kNo, media_status_t, AMediaCodec_configure, (AMediaCodec* c, const AMediaFormat* f_, ANativeWindow* w, AMediaCrypto* y, uint32_t flags), (c, f_, w, y, flags))
LAZY(kNo, media_status_t, AMediaCodec_delete, (AMediaCodec* c), (c))
LAZY(kNo, media_status_t, AMediaCodec_start, (AMediaCodec* c), (c))
LAZY(kNo, media_status_t, AMediaCodec_stop, (AMediaCodec* c), (c))
LAZY(-1, ssize_t, AMediaCodec_dequeueInputBuffer, (AMediaCodec* c, int64_t t), (c, t))
LAZY(-1, ssize_t, AMediaCodec_dequeueOutputBuffer, (AMediaCodec* c, AMediaCodecBufferInfo* i, int64_t t), (c, i, t))
LAZY(nullptr, uint8_t*, AMediaCodec_getInputBuffer, (AMediaCodec* c, size_t i, size_t* n), (c, i, n))
LAZY(nullptr, uint8_t*, AMediaCodec_getOutputBuffer, (AMediaCodec* c, size_t i, size_t* n), (c, i, n))
LAZY(nullptr, AMediaFormat*, AMediaCodec_getOutputFormat, (AMediaCodec* c), (c))
LAZY(kNo, media_status_t, AMediaCodec_queueInputBuffer, (AMediaCodec* c, size_t i, Offset o, size_t n, uint64_t t, uint32_t flags), (c, i, o, n, t, flags))
LAZY(kNo, media_status_t, AMediaCodec_releaseOutputBuffer, (AMediaCodec* c, size_t i, bool r), (c, i, r))
LAZY(nullptr, AMediaFormat*, AMediaFormat_new, (), ())
LAZY(kNo, media_status_t, AMediaFormat_delete, (AMediaFormat* m), (m))
LAZY(false, bool, AMediaFormat_getBuffer, (AMediaFormat* m, const char* k, void** d, size_t* n), (m, k, d, n))
LAZY(false, bool, AMediaFormat_getInt32, (AMediaFormat* m, const char* k, int32_t* v), (m, k, v))
#define LAZY_SET(name, params, args)                                           \
    extern "C" __attribute__((visibility("hidden"))) void name params {        \
        static const auto f = reinterpret_cast<decltype(&name)>(real(#name));  \
        if (f) f args;                                                         \
    }
LAZY_SET(AMediaFormat_setBuffer, (AMediaFormat* m, const char* k, const void* d, size_t n), (m, k, d, n))
LAZY_SET(AMediaFormat_setInt32, (AMediaFormat* m, const char* k, int32_t v), (m, k, v))
LAZY_SET(AMediaFormat_setString, (AMediaFormat* m, const char* k, const char* v), (m, k, v))
// the keys' names (NdkMediaFormat.cpp)
#define KEY(n, s) extern "C" __attribute__((visibility("hidden"))) const char* AMEDIAFORMAT_KEY_##n = s;
KEY(MIME, "mime") KEY(WIDTH, "width") KEY(HEIGHT, "height") KEY(COLOR_FORMAT, "color-format") KEY(MAX_INPUT_SIZE, "max-input-size")
KEY(CSD_0, "csd-0") KEY(SLICE_HEIGHT, "slice-height") KEY(STRIDE, "stride")
