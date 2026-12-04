// What AndroidRuntime has at start for libaudioeffect_jni, here when the library is loaded (the host libandroid_runtime has
// no audio classes and starts no runtime): AudioEffect.Descriptor's natives (REG_JNI register_android_media_AudioEffectDescriptor)
// before its JNI_OnLoad, and threads that may call Java (startReg) for its copy of libutils: the Visualizer's capture thread
#include <android_runtime/AndroidRuntime.h>
#include <utils/AndroidThreads.h>

#include <memory>
#include <string>

extern int register_android_media_AudioEffectDescriptor(JNIEnv* env);

namespace {

struct ThreadStart {   // as Jni.cpp of libwegc_stagefright
    android_thread_func_t entry;
    void* data;
    std::string name;
};
int javaThread(void* arg) {
    std::unique_ptr<ThreadStart> t(static_cast<ThreadStart*>(arg));
    JavaVM* vm = android::AndroidRuntime::getJavaVM();
    JNIEnv* env = nullptr;
    JavaVMAttachArgs args = {JNI_VERSION_1_6, t->name.empty() ? nullptr : t->name.c_str(), nullptr};
    if (vm != nullptr) vm->AttachCurrentThread(&env, &args);
    const int r = t->entry(t->data);
    if (env != nullptr) vm->DetachCurrentThread();
    return r;
}
int javaCreateThread(android_thread_func_t entry, void* data, const char* name, int32_t priority, size_t stack, android_thread_id_t* id) {
    return androidCreateRawThreadEtc(javaThread, new ThreadStart{entry, data, name ? name : ""}, name, priority, stack, id);
}

__attribute__((constructor)) void startReg() {
    androidSetCreateThreadFunc(javaCreateThread);
    if (JNIEnv* env = android::AndroidRuntime::getJNIEnv(); env != nullptr) register_android_media_AudioEffectDescriptor(env);
}

}  // namespace
