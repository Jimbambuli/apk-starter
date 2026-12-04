/* libandroid_servers for the services of services.jar the broker runs (probe.SystemServices loads it as SystemServer
 * does): the natives of those services, with the answers of AOSP's code (services/core/jni) on a device without the
 * hardware behind them.
 * HardwarePropertiesManagerService (com_android_server_HardwarePropertiesManagerService.cpp): there is no thermal HAL,
 * so nativeInit finds none and every query answers as AOSP's does then: no fan speeds, no temperatures, no CPU usages. */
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

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* r) {
    JNIEnv* e;
    if ((*vm)->GetEnv(vm, (void**) &e, JNI_VERSION_1_6) != JNI_OK) return -1;
    jclass c = (*e)->FindClass(e, "com/android/server/HardwarePropertiesManagerService");
    if (!c || (*e)->RegisterNatives(e, c, HPM, sizeof HPM / sizeof HPM[0]) != 0) return -1;
    return JNI_VERSION_1_6;
}
