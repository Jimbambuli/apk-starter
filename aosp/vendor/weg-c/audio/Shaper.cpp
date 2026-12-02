// AOSP's VolumeHandler for C (broker/jni/audio_shaper.h)
#define LOG_TAG "wegc-audio"
#include <jni.h>
#include <log/log.h>
#include <media/VolumeShaper.h>

#include "android_media_VolumeShaper.h"

using namespace android;
using media::VolumeHandler;
using media::VolumeShaper;

#define EXPORT extern "C" __attribute__((visibility("default")))

static const VolumeShaperHelper::fields_t& fields(JNIEnv* env) {
    static const VolumeShaperHelper::fields_t f = [env] {
        VolumeShaperHelper::fields_t f;
        f.init(env);
        return f;
    }();
    return f;
}

EXPORT void* wegc_shaper_new(uint32_t rate) {
    auto* h = new VolumeHandler(rate);
    h->incStrong(nullptr);
    return h;
}
EXPORT void wegc_shaper_delete(void* h) { static_cast<VolumeHandler*>(h)->decStrong(nullptr); }
// as AudioTrack::applyVolumeShaper and the JNI's: the id, or an error
EXPORT int32_t wegc_shaper_apply(JNIEnv* env, void* h, jobject config, jobject operation) {
    const sp<VolumeShaper::Configuration> c = VolumeShaperHelper::convertJobjectToConfiguration(env, fields(env), config);
    const sp<VolumeShaper::Operation> o = VolumeShaperHelper::convertJobjectToOperation(env, fields(env), operation);
    if (c == nullptr || o == nullptr) return BAD_VALUE;
    static_cast<VolumeHandler*>(h)->setIdIfNecessary(c);
    return static_cast<VolumeHandler*>(h)->applyVolumeShaper(c, o);
}
EXPORT jobject wegc_shaper_state(JNIEnv* env, void* h, jint id) {
    const sp<VolumeShaper::State> s = static_cast<VolumeHandler*>(h)->getVolumeShaperState(id);
    return s == nullptr ? nullptr : VolumeShaperHelper::convertStateToJobject(env, fields(env), s);
}
// the volume at the frame; what had not begun begins with it. *active: it is still moving
EXPORT float wegc_shaper_volume(void* h, int64_t frame, int32_t* active) {
    const auto [volume, moving] = static_cast<VolumeHandler*>(h)->getVolume(frame);
    *active = moving;
    return volume;
}
