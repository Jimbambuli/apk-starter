// What AOSP's android_hardware_camera2_CameraMetadata.cpp gives DngCreator: the metadata of a CameraMetadataNative. Its
// mMetadataPtr points to what broker/jni/camera_svc.c keeps (struct md: one camera_metadata_t, NULL while empty) where AOSP
// has a shared_ptr<CameraMetadata>; the result is a copy, as AOSP's. JNI_OnLoad registers DngCreator's natives.
#define LOG_TAG "CameraMetadata-JNI"
#include <android_runtime/android_hardware_camera2_CameraMetadata.h>
#include <camera/CameraMetadata.h>
#include <jni.h>
#include <utils/Log.h>

int register_android_hardware_camera2_DngCreator(JNIEnv* env);

namespace {
struct md {   // camera_svc.c
    camera_metadata_t* b;
};
jfieldID metadataPtr;
}  // namespace

namespace android {
status_t CameraMetadata_getNativeMetadata(JNIEnv* env, jobject thiz, /*out*/ CameraMetadata* metadata) {
    if (!thiz) {
        ALOGE("%s: Invalid java metadata object.", __FUNCTION__);
        return BAD_VALUE;
    }
    if (!metadata) {
        ALOGE("%s: Invalid output metadata object.", __FUNCTION__);
        return BAD_VALUE;
    }
    auto m = reinterpret_cast<md*>(env->GetLongField(thiz, metadataPtr));
    if (m == nullptr) {
        ALOGE("%s: Invalid native pointer in java metadata object.", __FUNCTION__);
        return BAD_VALUE;
    }
    if (m->b) {
        *metadata = m->b;   // clone_camera_metadata
    } else {
        metadata->clear();
    }
    return OK;
}
}  // namespace android

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return -1;
    jclass c = env->FindClass("android/hardware/camera2/impl/CameraMetadataNative");
    if (c == nullptr) return -1;
    metadataPtr = env->GetFieldID(c, "mMetadataPtr", "J");
    if (metadataPtr == nullptr) return -1;
    register_android_hardware_camera2_DngCreator(env);
    return JNI_VERSION_1_6;
}
