/* libandroid_servers for the services of services.jar the broker runs (ahl.SystemServices loads it as SystemServer
 * does): the natives of those services, with the answers of AOSP's code (services/core/jni) on a device without the
 * hardware behind them.
 * HardwarePropertiesManagerService (com_android_server_HardwarePropertiesManagerService.cpp): there is no thermal HAL,
 * so nativeInit finds none and every query answers as AOSP's does then: no fan speeds, no temperatures, no CPU usages.
 * GameManagerService (com_android_server_app_GameManagerService.cpp): the frame rate overrides it gives SurfaceFlinger
 * per uid go to the broker's window list (ahl.Windows.frameRateOverride), which hands them to the uid's processes.
 * VerityUtils (framework, com_android_internal_security_VerityUtils.cpp in libandroid_runtime, which the broker does not
 * register): fs-verity for the files the services write (FileIntegrity, ResilientAtomicFile), with the same ioctl; a file
 * system without fs-verity answers EOPNOTSUPP, which the callers handle as on such a device. */
#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <linux/fsverity.h>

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

static jint verity_fd(JNIEnv* e, jclass c, jint fd) {
    if (fd < 0) return EBADF;
    struct fsverity_enable_arg arg = {.version = 1, .hash_algorithm = FS_VERITY_HASH_ALG_SHA256, .block_size = 4096};
    return ioctl((int32_t) fd, FS_IOC_ENABLE_VERITY, &arg) < 0 ? errno : 0;
}
static jint verity_path(JNIEnv* e, jclass c, jstring path) {
    const char* p = (*e)->GetStringUTFChars(e, path, NULL);
    if (!p) return ENOMEM;
    int32_t fd = open(p, O_RDONLY | O_CLOEXEC);
    int32_t err = errno;
    (*e)->ReleaseStringUTFChars(e, path, p);
    if (fd < 0) return err;
    jint r = verity_fd(e, c, fd);
    close(fd);
    return r;
}
static const JNINativeMethod VERITY[] = {
    {"enableFsverityNative", "(Ljava/lang/String;)I", (void*) verity_path},
    {"enableFsverityForFdNative", "(I)I", (void*) verity_fd},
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
    jclass w = (*e)->FindClass(e, "ahl/Windows");
    if (!w || !(frame_rate = (*e)->GetStaticMethodID(e, w, "frameRateOverride", "(IIF)V"))) return -1;
    windows = (*e)->NewGlobalRef(e, w);
    c = (*e)->FindClass(e, "com/android/internal/security/VerityUtils");
    if (!c || (*e)->RegisterNatives(e, c, VERITY, sizeof VERITY / sizeof VERITY[0]) != 0) return -1;
    c = (*e)->FindClass(e, "com/android/server/utils/LazyJniRegistrar");
    if (!c || (*e)->RegisterNatives(e, c, LAZY, sizeof LAZY / sizeof LAZY[0]) != 0) return -1;
    return JNI_VERSION_1_6;
}
