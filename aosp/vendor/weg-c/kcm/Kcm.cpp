// probe.A3.nKcmParcel(path) as in libprobe_a3_rt (loader/ProbeLoader.cpp): the parcel form of a .kcm file as
// InputManager hands KeyCharacterMaps to apps (deviceId, present flag, KeyCharacterMap::writeToParcel).
#include <android-base/logging.h>
#include <binder/Parcel.h>
#include <input/KeyCharacterMap.h>
#include <jni.h>

using namespace android;

namespace {
jbyteArray kcmParcel(JNIEnv* env, jclass, jstring jpath) {
    const char* path = env->GetStringUTFChars(jpath, nullptr);
    auto kcm = KeyCharacterMap::load(path, KeyCharacterMap::Format::BASE);
    env->ReleaseStringUTFChars(jpath, path);
    if (!kcm.ok()) { LOG(ERROR) << "KeyCharacterMap::load: " << kcm.error(); return nullptr; }
    Parcel p;
    p.writeInt32(-1);
    p.writeBool(true);
    (*kcm)->writeToParcel(&p);
    jbyteArray a = env->NewByteArray(p.dataSize());
    env->SetByteArrayRegion(a, 0, p.dataSize(), reinterpret_cast<const jbyte*>(p.data()));
    return a;
}
} // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    const JNINativeMethod kcm[] = {{"nKcmParcel", "(Ljava/lang/String;)[B", (void*)kcmParcel}};
    jclass c = env->FindClass("probe/A3");
    if (!c || env->RegisterNatives(c, kcm, 1) != 0) return JNI_ERR;
    return JNI_VERSION_1_6;
}
