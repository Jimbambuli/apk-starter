// The CAS HAL of base_vendor.mk (com.android.hardware.cas: AOSP's AIDL default MediaCasService, which loads the plugins
// of /vendor/lib64/mediacas) in the broker instead of its own process: the broker serves it to the apps as
// "android.hardware.cas.IMediaCasService/default" (ahl.Cas), as servicemanager does for the HAL's process.
#define LOG_TAG "ahl-cas"
#include <android/binder_libbinder.h>
#include <android_util_Binder.h>
#include <jni.h>

#include "MediaCasService.h"

using aidl::android::hardware::cas::MediaCasService;

extern "C" JNIEXPORT jobject JNICALL Java_ahl_Cas_nService(JNIEnv* env, jclass) {
    static const std::shared_ptr<MediaCasService> service = ::ndk::SharedRefBase::make<MediaCasService>();
    return android::javaObjectForIBinder(env, AIBinder_toPlatformBinder(service->asBinder().get()));
}
