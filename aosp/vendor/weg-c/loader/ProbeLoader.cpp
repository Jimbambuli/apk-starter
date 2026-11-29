// JNI_OnLoad of libprobe_a3_rt: same as layoutlib's LayoutlibLoader, but the property callback is probe.A3.setSystemProperties().
// Load after libandroid_runtime with -Duse_base_native_hostruntime=false (then its own JNI_OnLoad registers nothing).
#include <android-base/logging.h>
#include <android_runtime/AndroidRuntime.h>
#include <binder/Parcel.h>
#include <input/KeyCharacterMap.h>
#include <jni.h>

using namespace android;

namespace {
jclass gProbe;

// android.os.Trace: android_os_Trace.cpp is not in the host libandroid_runtime. Same table, tracing off (as when
// no atrace session runs on a device). Signatures and @FastNative/@CriticalNative split as in android_os_Trace.cpp.
void tBool(JNIEnv*, jclass, jboolean) {}
void tCounter(JNIEnv*, jclass, jlong, jstring, jlong) {}
void tName(JNIEnv*, jclass, jlong, jstring) {}
void tNameInt(JNIEnv*, jclass, jlong, jstring, jint) {}
void tNameNameInt(JNIEnv*, jclass, jlong, jstring, jstring, jint) {}
void tNameName(JNIEnv*, jclass, jlong, jstring, jstring) {}
jboolean tIsTagEnabled(jlong) { return JNI_FALSE; }
void tEnd(jlong) {}
const JNINativeMethod gTrace[] = {
        {"nativeSetAppTracingAllowed", "(Z)V", (void*)tBool},
        {"nativeSetTracingEnabled", "(Z)V", (void*)tBool},
        {"nativeTraceCounter", "(JLjava/lang/String;J)V", (void*)tCounter},
        {"nativeTraceBegin", "(JLjava/lang/String;)V", (void*)tName},
        {"nativeAsyncTraceBegin", "(JLjava/lang/String;I)V", (void*)tNameInt},
        {"nativeAsyncTraceEnd", "(JLjava/lang/String;I)V", (void*)tNameInt},
        {"nativeAsyncTraceForTrackBegin", "(JLjava/lang/String;Ljava/lang/String;I)V", (void*)tNameNameInt},
        {"nativeAsyncTraceForTrackEnd", "(JLjava/lang/String;I)V", (void*)tNameInt},
        {"nativeInstant", "(JLjava/lang/String;)V", (void*)tName},
        {"nativeInstantForTrack", "(JLjava/lang/String;Ljava/lang/String;)V", (void*)tNameName},
        {"nativeIsTagEnabled", "(J)Z", (void*)tIsTagEnabled},
        {"nativeTraceEnd", "(J)V", (void*)tEnd},
};

class ProbeRuntime : public AndroidRuntime {
public:
    ProbeRuntime() : AndroidRuntime(nullptr, 0) {}
    void onVmCreated(JNIEnv* env) override {
        AndroidRuntime::onVmCreated(env);
        android::base::InitLogging(nullptr, android::base::StderrLogger);
    }
    void onStarted() override {
        JNIEnv* env = AndroidRuntime::getJNIEnv();
        env->CallStaticVoidMethod(gProbe, env->GetStaticMethodID(gProbe, "setSystemProperties", "()V"));
        AndroidRuntime::onStarted(); // cpu abilist from ro.system.product.cpu.abilist*, ICU data, locale
    }
};

// probe.A3.nKcmParcel(path): the parcel form of a .kcm file as InputManager hands KeyCharacterMaps to apps
// (deviceId, present flag, KeyCharacterMap::writeToParcel; read back by KeyCharacterMap.CREATOR -> nativeReadFromParcel).
// The DisplayEventReceiver natives moved to libwlwin (Wayland frame callbacks).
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

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    gProbe = static_cast<jclass>(env->NewGlobalRef(env->FindClass("probe/A3")));
    Vector<String8> args;
    ProbeRuntime runtime;
    runtime.onVmCreated(env);
    runtime.start("ProbeRuntime", args, false);
    jclass trace = env->FindClass("android/os/Trace");
    if (env->RegisterNatives(trace, gTrace, sizeof(gTrace) / sizeof(gTrace[0])) != 0) return JNI_ERR;
    const JNINativeMethod kcm[] = {{"nKcmParcel", "(Ljava/lang/String;)[B", (void*)kcmParcel}};
    if (env->RegisterNatives(gProbe, kcm, 1) != 0) return JNI_ERR;
    return JNI_VERSION_1_6;
}
