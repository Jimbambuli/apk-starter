// What AndroidRuntime's register_android_media_midi gives libamidi (MidiDevice's fields), when libamidi is loaded
#include <android_runtime/AndroidRuntime.h>
#include <jni.h>

int register_android_media_midi(JNIEnv* env);   // android_media_midi.cpp

__attribute__((constructor)) static void init() {
    JavaVM* vm = android::AndroidRuntime::getJavaVM();
    JNIEnv* env = nullptr;
    if (vm != nullptr && vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) register_android_media_midi(env);
}
