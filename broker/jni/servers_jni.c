/* libandroid_servers for the services of services.jar the broker runs (probe.SystemServices loads it as SystemServer
 * does): the natives of those services, with the answers of AOSP's code (services/core/jni) on a device without the
 * hardware behind them.
 * HardwarePropertiesManagerService (com_android_server_HardwarePropertiesManagerService.cpp): there is no thermal HAL,
 * so nativeInit finds none and every query answers as AOSP's does then: no fan speeds, no temperatures, no CPU usages.
 * GameManagerService (com_android_server_app_GameManagerService.cpp): the frame rate overrides it gives SurfaceFlinger
 * per uid go to the broker's window list (probe.Windows.frameRateOverride), which hands them to the uid's processes. */
#include <jni.h>

static void hpm_init(JNIEnv* e, jclass c) {}
static jfloatArray hpm_floats(JNIEnv* e, jclass c) { return (*e)->NewFloatArray(e, 0); }
static jfloatArray hpm_temperatures(JNIEnv* e, jclass c, jint type, jint source) { return (*e)->NewFloatArray(e, 0); }
static jobjectArray hpm_cpu_usages(JNIEnv* e, jclass c) {
    jclass k = (*e)->FindClass(e, "android/os/CpuUsageInfo");
    return k ? (*e)->NewObjectArray(e, 0, k, NULL) : NULL;
}
static const JNINativeMethod HPM[] = {
    {"nativeInit", "()V", (void*) hpm_init},
    {"nativeGetFanSpeeds", "()[F", (void*) hpm_floats},
    {"nativeGetDeviceTemperatures", "(II)[F", (void*) hpm_temperatures},
    {"nativeGetCpuUsages", "()[Landroid/os/CpuUsageInfo;", (void*) hpm_cpu_usages},
};

static jclass windows;
static jmethodID frame_rate;
static void gms_rate(JNIEnv* e, jint uid, jint kind, jfloat hz) { (*e)->CallStaticVoidMethod(e, windows, frame_rate, uid, kind, hz); }
static void gms_mode(JNIEnv* e, jclass c, jint uid, jfloat hz) { gms_rate(e, uid, 0, hz); }
static void gms_default(JNIEnv* e, jclass c, jint uid, jfloat hz) { gms_rate(e, uid, 1, hz); }
static const JNINativeMethod GMS[] = {
    {"nativeSetGameModeFrameRateOverride", "(IF)V", (void*) gms_mode},
    {"nativeSetGameDefaultFrameRateOverride", "(IF)V", (void*) gms_default},
};

/* LazyJniRegistrar (onload.cpp): a service's class registers its natives when it is loaded */
static void lazy_gms(JNIEnv* e, jclass k) {
    jclass c = (*e)->FindClass(e, "com/android/server/app/GameManagerService");
    if (c) (*e)->RegisterNatives(e, c, GMS, sizeof GMS / sizeof GMS[0]);
}
static const JNINativeMethod LAZY[] = {
    {"registerGameManagerService", "()V", (void*) lazy_gms},
};

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* r) {
    JNIEnv* e;
    if ((*vm)->GetEnv(vm, (void**) &e, JNI_VERSION_1_6) != JNI_OK) return -1;
    jclass c = (*e)->FindClass(e, "com/android/server/HardwarePropertiesManagerService");
    if (!c || (*e)->RegisterNatives(e, c, HPM, sizeof HPM / sizeof HPM[0]) != 0) return -1;
    jclass w = (*e)->FindClass(e, "probe/Windows");
    if (!w || !(frame_rate = (*e)->GetStaticMethodID(e, w, "frameRateOverride", "(IIF)V"))) return -1;
    windows = (*e)->NewGlobalRef(e, w);
    c = (*e)->FindClass(e, "com/android/server/utils/LazyJniRegistrar");
    if (!c || (*e)->RegisterNatives(e, c, LAZY, sizeof LAZY / sizeof LAZY[0]) != 0) return -1;
    return JNI_VERSION_1_6;
}
