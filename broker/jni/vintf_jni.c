/* libvintf_jni (VintfRuntimeInfo.<clinit> loads "vintf_jni"): android.os.VintfRuntimeInfo as AOSP's
 * android_os_VintfRuntimeInfo.cpp answers with libvintf's RuntimeInfo of the running kernel (RuntimeInfo-target.cpp):
 * uname(2), the release's version, /proc/cpuinfo; no SELinux policy version where security_policyvers() fails (0);
 * the AVB versions of the unset ro.boot properties ("0.0"). VintfObject (the device's VINTF manifests) is not here:
 * a device without manifests has no answer AOSP defines (data/jni-exceptions.txt). */
#include <jni.h>
#include <stdio.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/utsname.h>

static jstring uts(JNIEnv* e, int32_t field) {
    struct utsname u;
    if (uname(&u)) return (*e)->NewStringUTF(e, "");   // fetchVersion failed: the fields stay empty
    const char* s[] = {u.sysname, u.nodename, u.release, u.version, u.machine};
    return (*e)->NewStringUTF(e, s[field]);
}
static jstring os_name(JNIEnv* e, jclass c) { return uts(e, 0); }
static jstring node_name(JNIEnv* e, jclass c) { return uts(e, 1); }
static jstring os_release(JNIEnv* e, jclass c) { return uts(e, 2); }
static jstring os_version(JNIEnv* e, jclass c) { return uts(e, 3); }
static jstring hardware_id(JNIEnv* e, jclass c) { return uts(e, 4); }

/* RuntimeInfoFetcher::parseKernelVersion: "v.major.minor" up to the first non-digit after the second dot (a GKI
 * release "5.10.43-android12-9-..." gives the same three numbers); unparsable: KernelVersion's 0.0.0 */
static jstring kernel_version(JNIEnv* e, jclass c) {
    struct utsname u;
    uint32_t v = 0, ma = 0, mi = 0;
    char out[48] = "0.0.0";
    if (uname(&u) == 0 && sscanf(u.release, "%u.%u.%u", &v, &ma, &mi) == 3) snprintf(out, sizeof out, "%u.%u.%u", v, ma, mi);
    return (*e)->NewStringUTF(e, out);
}

/* fetchCpuInfo: the whole of /proc/cpuinfo */
static jstring cpu_info(JNIEnv* e, jclass c) {
    FILE* f = fopen("/proc/cpuinfo", "re");
    char* b = NULL; size_t n = 0, cap = 0;
    if (f) {
        for (;;) {
            if (n + 4096 + 1 > cap) { cap = cap ? cap * 2 : 65536; char* nb = realloc(b, cap); if (!nb) break; b = nb; }
            size_t r = fread(b + n, 1, cap - n - 1, f);
            if (r == 0) break;
            n += r;
        }
        fclose(f);
    }
    if (b) b[n] = 0;
    jstring s = (*e)->NewStringUTF(e, b ? b : "");
    free(b);
    return s;
}

static jstring avb_version(JNIEnv* e, jclass c) { return (*e)->NewStringUTF(e, "0.0"); }
static jlong sepolicy_version(JNIEnv* e, jclass c) { return 0; }

static const JNINativeMethod M[] = {
    {"getKernelSepolicyVersion", "()J", (void*) sepolicy_version},
    {"getCpuInfo", "()Ljava/lang/String;", (void*) cpu_info},
    {"getOsName", "()Ljava/lang/String;", (void*) os_name},
    {"getNodeName", "()Ljava/lang/String;", (void*) node_name},
    {"getOsRelease", "()Ljava/lang/String;", (void*) os_release},
    {"getOsVersion", "()Ljava/lang/String;", (void*) os_version},
    {"getHardwareId", "()Ljava/lang/String;", (void*) hardware_id},
    {"getKernelVersion", "()Ljava/lang/String;", (void*) kernel_version},
    {"getBootAvbVersion", "()Ljava/lang/String;", (void*) avb_version},
    {"getBootVbmetaAvbVersion", "()Ljava/lang/String;", (void*) avb_version},
};

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* r) {
    JNIEnv* e;
    if ((*vm)->GetEnv(vm, (void**) &e, JNI_VERSION_1_6) != JNI_OK) return -1;
    jclass c = (*e)->FindClass(e, "android/os/VintfRuntimeInfo");
    if (!c || (*e)->RegisterNatives(e, c, M, sizeof M / sizeof M[0]) != 0) return -1;
    return JNI_VERSION_1_6;
}
