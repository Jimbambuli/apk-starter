// What the apps' first media class loads (broker/jni/audio_sys.c): AOSP's natives of media_jni, without the parts that are
// clients of audioserver, mediaserver or a DRM plugin
#define LOG_TAG "wegc-media"
#include <android-base/properties.h>
#include <android/hardware/cas/native/1.0/IDescrambler.h>
#include <jni.h>
#include <mediadrm/ICrypto.h>

#include <android_runtime/AndroidRuntime.h>
#include <mediadrm/DrmUtils.h>
#include <processgroup/sched_policy.h>
#include <utils/AndroidThreads.h>

#include <memory>
#include <string>

#include "android_media_MediaCrypto.h"
#include "android_media_MediaDescrambler.h"
#include "android_os_HwRemoteBinder.h"

extern int register_android_media_CodecCapabilities(JNIEnv* env);
extern int register_android_media_MediaCodec(JNIEnv* env);
extern int register_android_media_MediaCodecList(JNIEnv* env);
extern int register_android_media_MediaExtractor(JNIEnv* env);
extern int register_android_media_MediaHTTPConnection(JNIEnv* env);
extern int register_android_media_MediaMetadataRetriever(JNIEnv* env);
extern int register_android_media_MediaMuxer(JNIEnv* env);
extern int register_android_media_MediaProfiles(JNIEnv* env);
extern int register_android_media_MediaRecorder(JNIEnv* env);
extern int register_android_media_ToneGenerator(JNIEnv* env);

namespace android {

void wegcRecorderCamera(JNIEnv* env);   // RecorderCamera.cpp

// no DRM plugin, no CAS: no such object exists
sp<ICrypto> JCrypto::GetCrypto(JNIEnv*, jobject) { return nullptr; }
sp<IDescrambler> GetDescrambler(JNIEnv*, jobject) { return nullptr; }
sp<JHwRemoteBinder> JHwRemoteBinder::GetNativeContext(JNIEnv*, jobject) { return nullptr; }
sp<hardware::IBinder> JHwRemoteBinder::getBinder() const { return nullptr; }
jint MediaErrorToJavaError(status_t err) { return err; }
DrmStatus::DrmStatus(status_t status, const char* message) : mStatus(status), mErrMsg(message) {}
std::string DrmUtils::GetExceptionMessage(const DrmStatus&, const char* message, const Vector<::V1_4::LogMessage>&) {
    return message;
}

}  // namespace android

// of bionic and libprocessgroup
extern "C" int android_get_application_target_sdk_version() {
    static const int version = [] {
        JNIEnv* env = android::AndroidRuntime::getJNIEnv();
        if (env == nullptr) return 36;
        jclass c = env->FindClass("dalvik/system/VMRuntime");
        jobject r = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "getRuntime", "()Ldalvik/system/VMRuntime;"));
        return env->CallIntMethod(r, env->GetMethodID(c, "getTargetSdkVersion", "()I"));
    }();
    return version;
}
// RTP output only
extern "C" int android_setsocknetwork(uint64_t, int) {
    errno = ENONET;
    return -1;
}
extern "C" int set_sched_policy(pid_t, SchedPolicy) { return 0; }

// Threads that may call Java, as AndroidRuntime::startReg has them (the host's runtime does not)
struct ThreadStart {
    android_thread_func_t entry;
    void* data;
    std::string name;
};
static int javaThread(void* arg) {
    std::unique_ptr<ThreadStart> t(static_cast<ThreadStart*>(arg));
    JavaVM* vm = android::AndroidRuntime::getJavaVM();
    JNIEnv* env = nullptr;
    JavaVMAttachArgs args = {JNI_VERSION_1_6, t->name.empty() ? nullptr : t->name.c_str(), nullptr};
    if (vm != nullptr) vm->AttachCurrentThread(&env, &args);
    const int r = t->entry(t->data);
    if (env != nullptr) vm->DetachCurrentThread();
    return r;
}
static int javaCreateThread(android_thread_func_t entry, void* data, const char* name, int32_t priority, size_t stack,
                            android_thread_id_t* id) {
    return androidCreateRawThreadEtc(javaThread, new ThreadStart{entry, data, name ? name : ""}, name, priority, stack, id);
}

// Java objects of data sources are also released by threads that are not Java's (on a device they are in another process than
// the extractor): attached until they end
JNIEnv* wegcJniEnv() {
    JNIEnv* env = android::AndroidRuntime::getJNIEnv();
    if (env != nullptr) return env;
    struct Attached {
        JNIEnv* env = nullptr;
        Attached() {
            JavaVMAttachArgs args = {JNI_VERSION_1_6, nullptr, nullptr};
            android::AndroidRuntime::getJavaVM()->AttachCurrentThreadAsDaemon(&env, &args);
        }
        ~Attached() { android::AndroidRuntime::getJavaVM()->DetachCurrentThread(); }
    };
    static thread_local Attached attached;
    return attached.env;
}

// properties of this library's own libbase
__attribute__((constructor)) static void properties() {
    using android::base::SetProperty;
    androidSetCreateThreadFunc(javaCreateThread);
    SetProperty("media.stagefright.extractremote", "false");   // extractors in the process
    SetProperty("media.metrics.enabled", "0");
    SetProperty("media.settings.xml", "/system/etc/media_profiles.xml");
    SetProperty("media.c2.hal.selection", "aidl");   // Service.cpp
    SetProperty("ro.vendor.api_level", "202404");
    SetProperty("debug.stagefright.c2inputsurface", "-1");   // AidlGraphicBufferSource
    // linear blocks: BLOB buffers of gralloc (no dma heaps), graphic blocks: the buffer queue (C2PlatformAllocatorStore ids)
    SetProperty("debug.stagefright.c2-poolmask", std::to_string(1 << 18 | 1 << 19));
}

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return -1;
    register_android_media_MediaCodec(env);
    register_android_media_MediaCodecList(env);
    register_android_media_CodecCapabilities(env);
    register_android_media_MediaExtractor(env);
    register_android_media_MediaMuxer(env);
    register_android_media_MediaProfiles(env);
    register_android_media_MediaRecorder(env);
    android::wegcRecorderCamera(env);
    register_android_media_MediaMetadataRetriever(env);
    register_android_media_MediaHTTPConnection(env);
    register_android_media_ToneGenerator(env);   // of libandroid_runtime on a device, on AudioTrack.cpp here
    return JNI_VERSION_1_6;
}
