#include <jni.h>

extern "C" jint wegc_window_register(JNIEnv* env);   // EglWindow.cpp, in the host libandroid_runtime

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    return wegc_window_register(env) == 0 ? JNI_VERSION_1_6 : JNI_ERR;
}
