// What AndroidRuntime registers at start for libaudioeffect_jni (REG_JNI register_android_media_AudioEffectDescriptor): here
// when the library is loaded, before its JNI_OnLoad (the host libandroid_runtime has no audio classes)
#include <android_runtime/AndroidRuntime.h>

extern int register_android_media_AudioEffectDescriptor(JNIEnv* env);

__attribute__((constructor)) static void registerDescriptor() {
    if (JNIEnv* env = android::AndroidRuntime::getJNIEnv(); env != nullptr) register_android_media_AudioEffectDescriptor(env);
}
