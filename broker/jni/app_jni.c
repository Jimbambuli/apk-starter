#define _GNU_SOURCE
// Natives the unchanged ActivityThread/LoadedApk path calls in an app process that the host libandroid_runtime does
// not register (android_util_Process.cpp and the class loader namespace code are device-only). Found by JNI name
// (System.loadLibrary from probe.D, same class loader as framework.jar). Linux behaviour, no cgroups/SELinux.
#include <jni.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <time.h>
#include <errno.h>
#include <string.h>
#include <stdlib.h>

JNIEXPORT void JNICALL Java_android_os_Process_setArgV0Native(JNIEnv* env, jclass c, jstring name) {
    const char* s = (*env)->GetStringUTFChars(env, name, NULL);
    prctl(PR_SET_NAME, s); // what the kernel shows as comm; Android also rewrites argv[0]
    (*env)->ReleaseStringUTFChars(env, name, s);
}

JNIEXPORT void JNICALL Java_android_os_Process_setThreadPriorityNative(JNIEnv* env, jclass c, jint tid, jint prio) {
    if (setpriority(PRIO_PROCESS, tid, prio) != 0 && errno != EACCES && errno != EPERM) {
        jclass e = (*env)->FindClass(env, "java/lang/IllegalArgumentException");
        (*env)->ThrowNew(env, e, strerror(errno));
    }
}

JNIEXPORT jint JNICALL Java_android_os_Process_getThreadPriority(JNIEnv* env, jclass c, jint tid) {
    errno = 0;
    return getpriority(PRIO_PROCESS, tid);
}

// cgroups are the desktop's business (no Android process groups): accepted, no effect
JNIEXPORT void JNICALL Java_android_os_Process_setProcessGroup(JNIEnv* env, jclass c, jint pid, jint g) {}
JNIEXPORT void JNICALL Java_android_os_Process_setThreadGroup(JNIEnv* env, jclass c, jint tid, jint g) {}
JNIEXPORT void JNICALL Java_android_os_Process_setThreadGroupAndCpuset(JNIEnv* env, jclass c, jint tid, jint g) {}

JNIEXPORT jlong JNICALL Java_android_os_Process_getElapsedCpuTime(JNIEnv* env, jclass c) {
    struct timespec ts;
    clock_gettime(CLOCK_PROCESS_CPUTIME_ID, &ts);
    return (jlong)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

// android_util_Process.cpp: signals (Process.killProcess, the crash handler's end of the process, SIGQUIT dumps) and
// the memory figures of /proc/meminfo (ProcessList.getMemoryInfo); pids are those of the caller's pid namespace
#include <signal.h>
#include <sys/syscall.h>
#include <stdio.h>
JNIEXPORT void JNICALL Java_android_os_Process_sendSignal(JNIEnv* env, jclass c, jint pid, jint sig) {
    if (pid > 0) { fprintf(stderr, "wegc_app: Sending signal. PID: %d SIG: %d\n", pid, sig); kill(pid, sig); }
}
JNIEXPORT void JNICALL Java_android_os_Process_sendSignalQuiet(JNIEnv* env, jclass c, jint pid, jint sig) {
    if (pid > 0) kill(pid, sig);
}
static void throwErrno(JNIEnv* env, const char* cls, const char* fmt, int a, int b) {
    char m[160]; snprintf(m, sizeof m, fmt, a, b);
    (*env)->ThrowNew(env, (*env)->FindClass(env, cls), m);
}
JNIEXPORT void JNICALL Java_android_os_Process_sendSignalThrows(JNIEnv* env, jclass c, jint pid, jint sig) {
    if (pid <= 0) { throwErrno(env, "java/lang/IllegalArgumentException", "Invalid argument: pid(%d)", pid, 0); return; }
    if (kill(pid, sig) != 0) {
        if (errno == ESRCH) throwErrno(env, "java/util/NoSuchElementException", "PID %d does not exist", pid, 0);
        else if (errno == EINVAL) throwErrno(env, "java/lang/IllegalArgumentException", "Invalid argument: sig(%d)", sig, 0);
        else throwErrno(env, "java/lang/RuntimeException", "Unknown error %d", errno, 0);
    }
}
JNIEXPORT void JNICALL Java_android_os_Process_sendTgSignalThrows(JNIEnv* env, jclass c, jint tgid, jint tid, jint sig) {
    if (tgid <= 0 || tid <= 0) { throwErrno(env, "java/lang/IllegalArgumentException", "Invalid argument: tgid(%d), tid(%d)", tgid, tid); return; }
    if (syscall(SYS_tgkill, tgid, tid, sig) != 0) {
        if (errno == ESRCH) throwErrno(env, "java/util/NoSuchElementException", "TGID %d, TID %d does not exist", tgid, tid);
        else throwErrno(env, "java/lang/RuntimeException", "Unknown error %d", errno, 0);
    }
}
// android_os_Process_getFreeMemory/getAvailableMemory/getTotalMemory: one /proc/meminfo field in bytes, -1 if absent
static jlong meminfo(const char* key) {
    FILE* f = fopen("/proc/meminfo", "re");
    if (!f) return -1;
    char l[256]; jlong v = -1; size_t n = strlen(key);
    while (fgets(l, sizeof l, f)) if (strncmp(l, key, n) == 0 && l[n] == ':') { v = strtoll(l + n + 1, NULL, 10) * 1024; break; }
    fclose(f);
    return v;
}
JNIEXPORT jlong JNICALL Java_android_os_Process_getMemAvailable(JNIEnv* env, jclass c) { return meminfo("MemAvailable"); }
JNIEXPORT jlong JNICALL Java_android_os_Process_getMemFree(JNIEnv* env, jclass c) { return meminfo("MemFree"); }
JNIEXPORT jlong JNICALL Java_android_os_Process_getTotalMemory(JNIEnv* env, jclass c) { return meminfo("MemTotal"); }

// liblog's output (Java android.util.Log and the apps' native __android_log_*): on Android it goes to logd, never to the
// process' fd 2; the host liblog writes to stderr. Apps may take fd 1/2 over (VLC: dup2 of a pipe it reads and logs from,
// which then feeds itself until the pipe is full and every writer blocks). So liblog writes to a copy of the stderr the
// process started with, in liblog's own host format (filestream_logger of logger_write.cpp).
#include <dlfcn.h>
#include <fcntl.h>
#include <unistd.h>
#include <inttypes.h>
struct wegc_log_message { size_t struct_size; int32_t buffer_id; int32_t priority; const char* tag; const char* file;
                          uint32_t line; const char* message; };   // struct __android_log_message (android/log.h)
static FILE* log_stream;
static void wegc_logger(const struct wegc_log_message* m) {
    struct timespec ts; clock_gettime(CLOCK_REALTIME, &ts);
    struct tm now; localtime_r(&ts.tv_sec, &now);
    char t[32]; size_t n = strftime(t, sizeof t, "%m-%d %H:%M:%S", &now);
    snprintf(t + n, sizeof t - n, ".%03ld", ts.tv_nsec / (1000 * 1000));
    static const char pc[] = "XXVDIWEF";
    int32_t p = m->priority > 8 || m->priority < 0 ? 7 : m->priority;   // > ANDROID_LOG_SILENT: FATAL
    const char* tag = m->tag ? m->tag : " nullptr";
    if (m->file != NULL)
        fprintf(log_stream, "%s %5d %5" PRIu64 " %c %-8s: %s:%u %s\n", t, getpid(), (uint64_t)syscall(SYS_gettid), pc[p], tag, m->file, m->line, m->message);
    else
        fprintf(log_stream, "%s %5d %5" PRIu64 " %c %-8s: %s\n", t, getpid(), (uint64_t)syscall(SYS_gettid), pc[p], tag, m->message);
}
static void log_to_own_stderr(void) {
    void (*set)(void (*)(const struct wegc_log_message*)) = (void (*)(void (*)(const struct wegc_log_message*)))dlsym(RTLD_DEFAULT, "__android_log_set_logger");
    int fd = fcntl(2, F_DUPFD_CLOEXEC, 3);
    if (set == NULL || fd < 0 || (log_stream = fdopen(fd, "a")) == NULL) { fprintf(stderr, "wegc_app: liblog stays on stderr\n"); return; }
    setvbuf(log_stream, NULL, _IOLBF, 0);
    set(wegc_logger);
}
// probe.Zygote: a forked child logs to the file the broker sent (stdio too, zygote.c)
int32_t wegc_log_fd(void) { return log_stream != NULL ? fileno(log_stream) : -1; }
void wegc_log_redirect(int32_t fd) { if (log_stream != NULL) { fflush(log_stream); dup2(fd, fileno(log_stream)); } }

// No linker namespaces on the host: success (null = no error message)
JNIEXPORT jstring JNICALL Java_com_android_internal_os_ClassLoaderFactory_createClassloaderNamespace(
        JNIEnv* env, jclass c, jobject loader, jint target, jstring lib, jstring libPermitted, jboolean shared,
        jstring dexPath, jstring sonames) {
    return NULL;
}

// com.android.internal.os.ApplicationSharedMemory (device-only native in AOSP: ashmem region created by system_server,
// mapped read-only by every app in bindApplication). Same role here with a memfd; layout private to this file, used
// by broker (create/write) and app (map/read) alike.
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdint.h>
enum { kMaxSystemFeatures = 512, kNonceBytes = 4096 };
struct WegcShm {
    int64_t networkTimeOffset;
    float animatorScale;
    int32_t featureCount;
    int32_t features[kMaxSystemFeatures];
    uint8_t nonces[kNonceBytes];
};

static void throwIse(JNIEnv* env, const char* what) {
    char m[160];
    snprintf(m, sizeof m, "%s: %s", what, strerror(errno));
    (*env)->ThrowNew(env, (*env)->FindClass(env, "java/lang/IllegalStateException"), m);
}

#define ASM(name) Java_com_android_internal_os_ApplicationSharedMemory_##name
JNIEXPORT jint JNICALL ASM(nativeCreate)(JNIEnv* env, jclass c) {
    int fd = memfd_create("ApplicationSharedMemory", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    if (fd < 0 || ftruncate(fd, sizeof(struct WegcShm)) != 0) { throwIse(env, "memfd"); return -1; }
    fcntl(fd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW);
    return fd;
}
JNIEXPORT jlong JNICALL ASM(nativeMap)(JNIEnv* env, jclass c, jint fd, jboolean mutable) {
    void* p = mmap(NULL, sizeof(struct WegcShm), PROT_READ | (mutable ? PROT_WRITE : 0), MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) { throwIse(env, "mmap"); return 0; }
    return (jlong)(intptr_t)p;
}
JNIEXPORT void JNICALL ASM(nativeInit)(JNIEnv* env, jclass c, jlong ptr) {
    struct WegcShm* s = (struct WegcShm*)(intptr_t)ptr;
    memset(s, 0, sizeof *s);
    s->animatorScale = 1.0f;
}
JNIEXPORT void JNICALL ASM(nativeUnmap)(JNIEnv* env, jclass c, jlong ptr) { munmap((void*)(intptr_t)ptr, sizeof(struct WegcShm)); }
JNIEXPORT jint JNICALL ASM(nativeDupAsReadOnly)(JNIEnv* env, jclass c, jint fd) {
    char p[64];
    snprintf(p, sizeof p, "/proc/self/fd/%d", fd);
    int ro = open(p, O_RDONLY | O_CLOEXEC);
    if (ro < 0) throwIse(env, "reopen read-only");
    return ro;
}
// android.os.SharedMemory (MemoryFile, the font map): the host libandroid_runtime registers no natives for it; as libcutils' ashmem
// on memfd (ashmem-dev.cpp): protection is only ever taken away, for mappings made from then on
static int32_t sm_fd(JNIEnv* env, jobject o) { return (*env)->GetIntField(env, o, (*env)->GetFieldID(env, (*env)->GetObjectClass(env, o), "descriptor", "I")); }
static jobject sm_create(JNIEnv* env, jclass c, jstring name, jint size) {
    const char* n = name ? (*env)->GetStringUTFChars(env, name, NULL) : NULL;
    int32_t fd = memfd_create(n ? n : "none", MFD_CLOEXEC | MFD_ALLOW_SEALING), e = errno;
    if (n) (*env)->ReleaseStringUTFChars(env, name, n);
    if (fd >= 0 && (ftruncate(fd, size) != 0 || fcntl(fd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW) != 0)) { e = errno; close(fd); fd = -1; }
    if (fd < 0) {
        jclass x = (*env)->FindClass(env, "android/system/ErrnoException");
        (*env)->Throw(env, (*env)->NewObject(env, x, (*env)->GetMethodID(env, x, "<init>", "(Ljava/lang/String;I)V"), (*env)->NewStringUTF(env, "SharedMemory_create"), e));
        return NULL;
    }
    jclass f = (*env)->FindClass(env, "java/io/FileDescriptor");
    jobject o = (*env)->NewObject(env, f, (*env)->GetMethodID(env, f, "<init>", "()V"));
    (*env)->SetIntField(env, o, (*env)->GetFieldID(env, f, "descriptor", "I"), fd);
    return o;
}
static jint sm_size(JNIEnv* env, jclass c, jobject o) {
    struct stat st;
    return fstat(sm_fd(env, o), &st) == 0 && S_ISREG(st.st_mode) && st.st_nlink == 0 ? (jint)(st.st_size > INT32_MAX ? INT32_MAX : st.st_size) : -1;
}
static jint sm_prot(JNIEnv* env, jclass c, jobject o, jint prot) {
    int32_t fd = sm_fd(env, o), seals = fcntl(fd, F_GET_SEALS);
    if (seals < 0) return errno;
    if (prot & PROT_WRITE) return seals & (F_SEAL_WRITE | F_SEAL_FUTURE_WRITE) ? EINVAL : 0;
    return seals & (F_SEAL_WRITE | F_SEAL_FUTURE_WRITE) || fcntl(fd, F_ADD_SEALS, F_SEAL_FUTURE_WRITE) == 0 ? 0 : errno;
}
// @CriticalNative: no JNIEnv/jclass
JNIEXPORT void JNICALL ASM(nativeSetLatestNetworkTimeUnixEpochMillisAtZeroElapsedRealtimeMillis)(jlong ptr, jlong v) {
    ((struct WegcShm*)(intptr_t)ptr)->networkTimeOffset = v;
}
JNIEXPORT jlong JNICALL ASM(nativeGetLatestNetworkTimeUnixEpochMillisAtZeroElapsedRealtimeMillis)(jlong ptr) {
    return ((struct WegcShm*)(intptr_t)ptr)->networkTimeOffset;
}
JNIEXPORT jlong JNICALL ASM(nativeGetSystemNonceBlock)(JNIEnv* env, jclass c, jlong ptr) {
    return (jlong)(intptr_t)((struct WegcShm*)(intptr_t)ptr)->nonces;
}
JNIEXPORT void JNICALL ASM(nativeWriteSystemFeaturesCache)(JNIEnv* env, jclass c, jlong ptr, jintArray a) {
    struct WegcShm* s = (struct WegcShm*)(intptr_t)ptr;
    jsize n = (*env)->GetArrayLength(env, a);
    if (n > kMaxSystemFeatures) n = kMaxSystemFeatures;
    (*env)->GetIntArrayRegion(env, a, 0, n, s->features);
    s->featureCount = n;
}
JNIEXPORT jintArray JNICALL ASM(nativeReadSystemFeaturesCache)(JNIEnv* env, jclass c, jlong ptr) {
    struct WegcShm* s = (struct WegcShm*)(intptr_t)ptr;
    jintArray a = (*env)->NewIntArray(env, s->featureCount);
    (*env)->SetIntArrayRegion(env, a, 0, s->featureCount, s->features);
    return a;
}
JNIEXPORT void JNICALL ASM(nativeSetCurrentAnimatorScale)(JNIEnv* env, jclass c, jlong ptr, jfloat v) {
    ((struct WegcShm*)(intptr_t)ptr)->animatorScale = v;
}
JNIEXPORT jfloat JNICALL ASM(nativeGetCurrentAnimatorScale)(JNIEnv* env, jclass c, jlong ptr) {
    return ((struct WegcShm*)(intptr_t)ptr)->animatorScale;
}

// com.android.internal.os.DebugStore (device-only native ring buffer for ANR reports): not kept
JNIEXPORT jlong JNICALL Java_com_android_internal_os_DebugStore_beginEventNative(JNIEnv* env, jclass c, jstring n, jobject l) { return 0; }
JNIEXPORT void JNICALL Java_com_android_internal_os_DebugStore_endEventNative(JNIEnv* env, jclass c, jlong id, jobject l) {}
JNIEXPORT void JNICALL Java_com_android_internal_os_DebugStore_recordEventNative(JNIEnv* env, jclass c, jstring n, jobject l) {}

// android.os.PerfettoTrace (device-only Perfetto SDK): categories exist but are never enabled, no tracing backend
#include <stdlib.h>
static void perfettoNoFree(void* p) {}
#define PT(name) Java_android_os_PerfettoTrace_00024Category_##name
JNIEXPORT jlong JNICALL PT(native_1init)(JNIEnv* env, jclass c, jstring n, jstring t, jstring s) { return (jlong)(intptr_t)calloc(1, 8); }
JNIEXPORT jlong JNICALL PT(native_1delete)(JNIEnv* env, jclass c) { return (jlong)(intptr_t)&perfettoNoFree; }
JNIEXPORT void JNICALL PT(native_1register)(JNIEnv* env, jclass c, jlong p) {}
JNIEXPORT void JNICALL PT(native_1unregister)(JNIEnv* env, jclass c, jlong p) {}
JNIEXPORT jboolean JNICALL PT(native_1is_1enabled)(JNIEnv* env, jclass c, jlong p) { return JNI_FALSE; }
JNIEXPORT jlong JNICALL PT(native_1get_1extra_1ptr)(JNIEnv* env, jclass c, jlong p) { return 0; }
JNIEXPORT void JNICALL Java_android_os_PerfettoTrace_native_1register(JNIEnv* env, jclass c, jboolean inProcess) {}

// android.app.PropertyInvalidatedCache nonce store in ApplicationSharedMemory (device-only native): an empty store,
// i.e. no nonce is ever published, so every cache answers "unset" and queries go to the service (correct, uncached).
#define PIC(name) Java_android_app_PropertyInvalidatedCache_##name
JNIEXPORT jint JNICALL PIC(nativeGetMaxNonce)(JNIEnv* env, jclass c, jlong p) { return 0; }
JNIEXPORT jint JNICALL PIC(nativeGetMaxByte)(JNIEnv* env, jclass c, jlong p) { return 0; }
JNIEXPORT void JNICALL PIC(nativeSetByteBlock)(JNIEnv* env, jclass c, jlong p, jint hash, jbyteArray b) {}
JNIEXPORT jint JNICALL PIC(nativeGetByteBlock)(JNIEnv* env, jclass c, jlong p, jint hash, jbyteArray b) { return 0; }
JNIEXPORT jint JNICALL PIC(nativeGetByteBlockHash)(jlong p) { return 0; }
JNIEXPORT jboolean JNICALL PIC(nativeSetNonce)(jlong p, jint i, jlong v) { return JNI_FALSE; }
JNIEXPORT jlong JNICALL PIC(nativeGetNonce)(jlong p, jint i) { return 0; }

// android.app.ActivityThread / Activity (android_app_ActivityThread.cpp, android_app_Activity.cpp: device-only)
JNIEXPORT void JNICALL Java_android_app_ActivityThread_nPurgePendingResources(JNIEnv* env, jobject o) {}
JNIEXPORT void JNICALL Java_android_app_ActivityThread_nInitZygoteChildHeapProfiling(JNIEnv* env, jobject o) {} // no zygote
JNIEXPORT jstring JNICALL Java_android_app_Activity_getDlWarning(JNIEnv* env, jclass c) { return NULL; }

// android.os.GraphicsEnvironment (android_os_GraphicsEnvironment.cpp, device-only: driver/layer selection for the
// Android EGL loader). Our GL comes from the desktop (Mesa); nothing to select. Rendering itself: step 3.
#define GE(name) Java_android_os_GraphicsEnvironment_##name
JNIEXPORT jboolean JNICALL GE(isDebuggable)(JNIEnv* env, jclass c) { return JNI_FALSE; }
JNIEXPORT void JNICALL GE(setLayerPaths)(JNIEnv* env, jclass c, jobject cl, jstring p) {}
JNIEXPORT void JNICALL GE(setDebugLayers)(JNIEnv* env, jclass c, jstring l) {}
JNIEXPORT void JNICALL GE(setDebugLayersGLES)(JNIEnv* env, jclass c, jstring l) {}
JNIEXPORT void JNICALL GE(setDriverPathAndSphalLibraries)(JNIEnv* env, jclass c, jstring p, jstring s) {}
JNIEXPORT jboolean JNICALL GE(setInjectLayersPrSetDumpable)(JNIEnv* env, jclass c) { return JNI_FALSE; }
JNIEXPORT void JNICALL GE(nativeToggleAngleAsSystemDriver)(JNIEnv* env, jclass c, jboolean e) {}
JNIEXPORT jstring JNICALL GE(nativeGetPersistGraphicsEgl)(JNIEnv* env, jclass c) { return NULL; }
JNIEXPORT void JNICALL GE(hintActivityLaunch)(JNIEnv* env, jclass c) {}
JNIEXPORT void JNICALL GE(setGpuStats)(JNIEnv* env, jclass c, jstring a, jstring b, jlong v, jlong t, jstring p, jint vk) {}
JNIEXPORT void JNICALL GE(nativeSetAngleInfo)(JNIEnv* env, jclass c, jstring p, jboolean n, jstring pkg, jobjectArray f) {}

// IncrementalManager (android_os_incremental_IncrementalManager.cpp, device-only): there is no IncFS here, so the answers
// are libincfs' without it. ApkSignatureVerifier (PackageManager certificate check) asks for a V4 signature first.
#define INC(m) Java_android_os_incremental_IncrementalManager_##m
JNIEXPORT jboolean JNICALL INC(nativeIsEnabled)(JNIEnv* env, jclass c) { return JNI_FALSE; }
JNIEXPORT jboolean JNICALL INC(nativeIsV2Available)(JNIEnv* env, jclass c) { return JNI_FALSE; }
JNIEXPORT jboolean JNICALL INC(nativeIsIncrementalPath)(JNIEnv* env, jclass c, jstring path) { return JNI_FALSE; }
JNIEXPORT jboolean JNICALL INC(nativeIsIncrementalFd)(JNIEnv* env, jclass c, jint fd) { return JNI_FALSE; }
JNIEXPORT jbyteArray JNICALL INC(nativeUnsafeGetFileSignature)(JNIEnv* env, jclass c, jstring path) { return NULL; }

// SystemSensorManager (android_hardware_SensorManager.cpp): sensors and event queues of probe.SensorClient (the broker's
// SensorService); no dynamic or runtime sensors, no data injection, direct channels unsupported.
#define SSM(m) Java_android_hardware_SystemSensorManager_##m
static jclass cSensors;
static jmethodID mSensorAt, mInitQueue, mEnableSensor, mDisableSensor, mFlushSensors, mCloseQueue;
static void SSM(nativeClassInit)(JNIEnv* env, jclass c) {}
static jlong SSM(nativeCreate)(JNIEnv* env, jclass c, jstring op) { return 1; }
static jboolean SSM(nativeGetSensorAtIndex)(JNIEnv* env, jclass c, jlong m, jobject s, jint i) {
    return (*env)->CallStaticBooleanMethod(env, cSensors, mSensorAt, s, i);
}
static void SSM(nativeGetDynamicSensors)(JNIEnv* env, jclass c, jlong m, jobject l) {}
static void SSM(nativeGetRuntimeSensors)(JNIEnv* env, jclass c, jlong m, jint d, jobject l) {}
static jboolean SSM(nativeIsDataInjectionEnabled)(JNIEnv* env, jclass c, jlong m) { return JNI_FALSE; }
static jint SSM(nativeCreateDirectChannel)(JNIEnv* env, jclass c, jlong m, jint d, jlong size, jint type, jint fd, jobject hb) { return -ENODEV; }
static void SSM(nativeDestroyDirectChannel)(JNIEnv* env, jclass c, jlong m, jint h) {}
static jint SSM(nativeConfigDirectChannel)(JNIEnv* env, jclass c, jlong m, jint h, jint s, jint r) { return -ENODEV; }
static jint SSM(nativeSetOperationParameter)(JNIEnv* env, jclass c, jlong m, jint h, jint t, jfloatArray f, jintArray i) { return -ENODEV; }
static jlong nInitQueue(JNIEnv* env, jclass c, jlong m, jobject weak, jobject mq, jstring pkg, jint mode, jstring op, jstring tag) {
    return (*env)->CallStaticLongMethod(env, cSensors, mInitQueue, weak, mq, op);
}
static jint nEnableSensor(JNIEnv* env, jclass c, jlong q, jint h, jint us, jint latency) { return (*env)->CallStaticIntMethod(env, cSensors, mEnableSensor, q, h, us); }
static jint nDisableSensor(JNIEnv* env, jclass c, jlong q, jint h) { return (*env)->CallStaticIntMethod(env, cSensors, mDisableSensor, q, h); }
static void nDestroyQueue(JNIEnv* env, jclass c, jlong q) { (*env)->CallStaticVoidMethod(env, cSensors, mCloseQueue, q); }
static jint nFlushSensor(JNIEnv* env, jclass c, jlong q) { return (*env)->CallStaticIntMethod(env, cSensors, mFlushSensors, q); }
static jint nInjectSensorData(JNIEnv* env, jclass c, jlong q, jint h, jfloatArray v, jint a, jlong t) { return -EPERM; }

// framework.jar is on the boot class path (as on Android, so app class loaders see it): JNI name lookup only searches
// libraries of the declaring class loader, so register explicitly, method by method (a missing one is reported only).
static void reg(JNIEnv* env, const char* cls, const char* name, const char* sig, void* fn) {
    jclass c = (*env)->FindClass(env, cls);
    if (c == NULL) { (*env)->ExceptionClear(env); fprintf(stderr, "wegc_app: no class %s\n", cls); return; }
    JNINativeMethod m = {(char*)name, (char*)sig, fn};
    if ((*env)->RegisterNatives(env, c, &m, 1) != 0) {
        (*env)->ExceptionClear(env);
        fprintf(stderr, "wegc_app: cannot register %s.%s%s\n", cls, name, sig);
    }
    (*env)->DeleteLocalRef(env, c);
}

JNIEXPORT void JNICALL Java_android_os_Process_readProcLines(JNIEnv* env, jclass c, jstring fileStr, jobjectArray reqFields, jlongArray outFields);
JNIEXPORT jboolean JNICALL Java_android_os_Process_parseProcLine(JNIEnv* env, jclass c, jbyteArray buffer, jint startIndex,
        jint endIndex, jintArray format, jobjectArray outStrings, jlongArray outLongs, jfloatArray outFloats);
JNIEXPORT jboolean JNICALL Java_android_os_Process_readProcFile(JNIEnv* env, jclass c, jstring file, jintArray format,
        jobjectArray outStrings, jlongArray outLongs, jfloatArray outFloats);
JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* r) {
    JNIEnv* env;
    if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    log_to_own_stderr();
    const char* P = "android/os/Process";
    reg(env, P, "setArgV0Native", "(Ljava/lang/String;)V", Java_android_os_Process_setArgV0Native);
    reg(env, P, "setThreadPriorityNative", "(II)V", Java_android_os_Process_setThreadPriorityNative);
    reg(env, P, "getThreadPriority", "(I)I", Java_android_os_Process_getThreadPriority);
    reg(env, P, "setProcessGroup", "(II)V", Java_android_os_Process_setProcessGroup);
    reg(env, P, "setThreadGroup", "(II)V", Java_android_os_Process_setThreadGroup);
    reg(env, P, "setThreadGroupAndCpuset", "(II)V", Java_android_os_Process_setThreadGroupAndCpuset);
    reg(env, P, "getElapsedCpuTime", "()J", Java_android_os_Process_getElapsedCpuTime);
    reg(env, P, "sendSignal", "(II)V", Java_android_os_Process_sendSignal);
    reg(env, P, "sendSignalQuiet", "(II)V", Java_android_os_Process_sendSignalQuiet);
    reg(env, P, "sendSignalThrows", "(II)V", Java_android_os_Process_sendSignalThrows);
    reg(env, P, "sendTgSignalThrows", "(III)V", Java_android_os_Process_sendTgSignalThrows);
    reg(env, P, "getFreeMemory", "()J", Java_android_os_Process_getMemAvailable);
    reg(env, P, "getMemAvailable", "()J", Java_android_os_Process_getMemAvailable);
    reg(env, P, "getMemFree", "()J", Java_android_os_Process_getMemFree);
    reg(env, P, "getTotalMemory", "()J", Java_android_os_Process_getTotalMemory);
    reg(env, P, "readProcLines", "(Ljava/lang/String;[Ljava/lang/String;[J)V", Java_android_os_Process_readProcLines);
    reg(env, P, "parseProcLine", "([BII[I[Ljava/lang/String;[J[F)Z", Java_android_os_Process_parseProcLine);
    reg(env, P, "readProcFile", "(Ljava/lang/String;[I[Ljava/lang/String;[J[F)Z", Java_android_os_Process_readProcFile);
    const char* SM = "android/hardware/SystemSensorManager";
    cSensors = (*env)->NewGlobalRef(env, (*env)->FindClass(env, "probe/SensorClient"));
    mSensorAt = (*env)->GetStaticMethodID(env, cSensors, "sensorAt", "(Landroid/hardware/Sensor;I)Z");
    mInitQueue = (*env)->GetStaticMethodID(env, cSensors, "init", "(Ljava/lang/ref/WeakReference;Landroid/os/MessageQueue;Ljava/lang/String;)J");
    mEnableSensor = (*env)->GetStaticMethodID(env, cSensors, "enable", "(JII)I");
    mDisableSensor = (*env)->GetStaticMethodID(env, cSensors, "disable", "(JI)I");
    mFlushSensors = (*env)->GetStaticMethodID(env, cSensors, "flush", "(J)I");
    mCloseQueue = (*env)->GetStaticMethodID(env, cSensors, "close", "(J)V");
    const char* SQ = "android/hardware/SystemSensorManager$BaseEventQueue";
    reg(env, SQ, "nativeInitBaseEventQueue", "(JLjava/lang/ref/WeakReference;Landroid/os/MessageQueue;Ljava/lang/String;ILjava/lang/String;Ljava/lang/String;)J", nInitQueue);
    reg(env, SQ, "nativeEnableSensor", "(JIII)I", nEnableSensor);
    reg(env, SQ, "nativeDisableSensor", "(JI)I", nDisableSensor);
    reg(env, SQ, "nativeDestroySensorEventQueue", "(J)V", nDestroyQueue);
    reg(env, SQ, "nativeFlushSensor", "(J)I", nFlushSensor);
    reg(env, SQ, "nativeInjectSensorData", "(JI[FIJ)I", nInjectSensorData);
    reg(env, SM, "nativeClassInit", "()V", SSM(nativeClassInit));
    reg(env, SM, "nativeCreate", "(Ljava/lang/String;)J", SSM(nativeCreate));
    reg(env, SM, "nativeGetSensorAtIndex", "(JLandroid/hardware/Sensor;I)Z", SSM(nativeGetSensorAtIndex));
    reg(env, SM, "nativeGetDefaultDeviceSensorAtIndex", "(JLandroid/hardware/Sensor;I)Z", SSM(nativeGetSensorAtIndex));
    reg(env, SM, "nativeGetDynamicSensors", "(JLjava/util/List;)V", SSM(nativeGetDynamicSensors));
    reg(env, SM, "nativeGetRuntimeSensors", "(JILjava/util/List;)V", SSM(nativeGetRuntimeSensors));
    reg(env, SM, "nativeIsDataInjectionEnabled", "(J)Z", SSM(nativeIsDataInjectionEnabled));
    reg(env, SM, "nativeIsReplayDataInjectionEnabled", "(J)Z", SSM(nativeIsDataInjectionEnabled));
    reg(env, SM, "nativeIsHalBypassReplayDataInjectionEnabled", "(J)Z", SSM(nativeIsDataInjectionEnabled));
    reg(env, SM, "nativeCreateDirectChannel", "(JIJIILandroid/hardware/HardwareBuffer;)I", SSM(nativeCreateDirectChannel));
    reg(env, SM, "nativeDestroyDirectChannel", "(JI)V", SSM(nativeDestroyDirectChannel));
    reg(env, SM, "nativeConfigDirectChannel", "(JIII)I", SSM(nativeConfigDirectChannel));
    reg(env, SM, "nativeSetOperationParameter", "(JII[F[I)I", SSM(nativeSetOperationParameter));
    reg(env, "com/android/internal/os/ClassLoaderFactory", "createClassloaderNamespace",
        "(Ljava/lang/ClassLoader;ILjava/lang/String;Ljava/lang/String;ZLjava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
        Java_com_android_internal_os_ClassLoaderFactory_createClassloaderNamespace);
    const char* SHM = "android/os/SharedMemory";
    reg(env, SHM, "nCreate", "(Ljava/lang/String;I)Ljava/io/FileDescriptor;", sm_create);
    reg(env, SHM, "nGetSize", "(Ljava/io/FileDescriptor;)I", sm_size);
    reg(env, SHM, "nSetProt", "(Ljava/io/FileDescriptor;I)I", sm_prot);
    const char* A = "com/android/internal/os/ApplicationSharedMemory";
    reg(env, A, "nativeCreate", "()I", ASM(nativeCreate));
    reg(env, A, "nativeMap", "(IZ)J", ASM(nativeMap));
    reg(env, A, "nativeInit", "(J)V", ASM(nativeInit));
    reg(env, A, "nativeUnmap", "(J)V", ASM(nativeUnmap));
    reg(env, A, "nativeDupAsReadOnly", "(I)I", ASM(nativeDupAsReadOnly));
    reg(env, A, "nativeSetLatestNetworkTimeUnixEpochMillisAtZeroElapsedRealtimeMillis", "(JJ)V",
        ASM(nativeSetLatestNetworkTimeUnixEpochMillisAtZeroElapsedRealtimeMillis));
    reg(env, A, "nativeGetLatestNetworkTimeUnixEpochMillisAtZeroElapsedRealtimeMillis", "(J)J",
        ASM(nativeGetLatestNetworkTimeUnixEpochMillisAtZeroElapsedRealtimeMillis));
    reg(env, A, "nativeGetSystemNonceBlock", "(J)J", ASM(nativeGetSystemNonceBlock));
    reg(env, A, "nativeWriteSystemFeaturesCache", "(J[I)V", ASM(nativeWriteSystemFeaturesCache));
    reg(env, A, "nativeReadSystemFeaturesCache", "(J)[I", ASM(nativeReadSystemFeaturesCache));
    reg(env, A, "nativeSetCurrentAnimatorScale", "(JF)V", ASM(nativeSetCurrentAnimatorScale));
    reg(env, A, "nativeGetCurrentAnimatorScale", "(J)F", ASM(nativeGetCurrentAnimatorScale));
    const char* DS = "com/android/internal/os/DebugStore";
    reg(env, DS, "beginEventNative", "(Ljava/lang/String;Ljava/util/List;)J", Java_com_android_internal_os_DebugStore_beginEventNative);
    reg(env, DS, "endEventNative", "(JLjava/util/List;)V", Java_com_android_internal_os_DebugStore_endEventNative);
    reg(env, DS, "recordEventNative", "(Ljava/lang/String;Ljava/util/List;)V", Java_com_android_internal_os_DebugStore_recordEventNative);
    const char* PC = "android/os/PerfettoTrace$Category";
    reg(env, PC, "native_init", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)J", PT(native_1init));
    reg(env, PC, "native_delete", "()J", PT(native_1delete));
    reg(env, PC, "native_register", "(J)V", PT(native_1register));
    reg(env, PC, "native_unregister", "(J)V", PT(native_1unregister));
    reg(env, PC, "native_is_enabled", "(J)Z", PT(native_1is_1enabled));
    reg(env, PC, "native_get_extra_ptr", "(J)J", PT(native_1get_1extra_1ptr));
    reg(env, "android/os/PerfettoTrace", "native_register", "(Z)V", Java_android_os_PerfettoTrace_native_1register);
    const char* PI = "android/app/PropertyInvalidatedCache";
    reg(env, PI, "nativeGetMaxNonce", "(J)I", PIC(nativeGetMaxNonce));
    reg(env, PI, "nativeGetMaxByte", "(J)I", PIC(nativeGetMaxByte));
    reg(env, PI, "nativeSetByteBlock", "(JI[B)V", PIC(nativeSetByteBlock));
    reg(env, PI, "nativeGetByteBlock", "(JI[B)I", PIC(nativeGetByteBlock));
    reg(env, PI, "nativeGetByteBlockHash", "(J)I", PIC(nativeGetByteBlockHash));
    reg(env, PI, "nativeSetNonce", "(JIJ)Z", PIC(nativeSetNonce));
    reg(env, PI, "nativeGetNonce", "(JI)J", PIC(nativeGetNonce));
    reg(env, "android/app/ActivityThread", "nPurgePendingResources", "()V", Java_android_app_ActivityThread_nPurgePendingResources);
    reg(env, "android/app/ActivityThread", "nInitZygoteChildHeapProfiling", "()V", Java_android_app_ActivityThread_nInitZygoteChildHeapProfiling);
    reg(env, "android/app/Activity", "getDlWarning", "()Ljava/lang/String;", Java_android_app_Activity_getDlWarning);
    const char* IM = "android/os/incremental/IncrementalManager";
    reg(env, IM, "nativeIsEnabled", "()Z", INC(nativeIsEnabled));
    reg(env, IM, "nativeIsV2Available", "()Z", INC(nativeIsV2Available));
    reg(env, IM, "nativeIsIncrementalPath", "(Ljava/lang/String;)Z", INC(nativeIsIncrementalPath));
    reg(env, IM, "nativeIsIncrementalFd", "(I)Z", INC(nativeIsIncrementalFd));
    reg(env, IM, "nativeUnsafeGetFileSignature", "(Ljava/lang/String;)[B", INC(nativeUnsafeGetFileSignature));
    const char* G = "android/os/GraphicsEnvironment";
    reg(env, G, "isDebuggable", "()Z", GE(isDebuggable));
    reg(env, G, "setLayerPaths", "(Ljava/lang/ClassLoader;Ljava/lang/String;)V", GE(setLayerPaths));
    reg(env, G, "setDebugLayers", "(Ljava/lang/String;)V", GE(setDebugLayers));
    reg(env, G, "setDebugLayersGLES", "(Ljava/lang/String;)V", GE(setDebugLayersGLES));
    reg(env, G, "setDriverPathAndSphalLibraries", "(Ljava/lang/String;Ljava/lang/String;)V", GE(setDriverPathAndSphalLibraries));
    reg(env, G, "setGpuStats", "(Ljava/lang/String;Ljava/lang/String;JJLjava/lang/String;I)V", GE(setGpuStats));
    reg(env, G, "nativeSetAngleInfo", "(Ljava/lang/String;ZLjava/lang/String;[Ljava/lang/String;)V", GE(nativeSetAngleInfo));
    reg(env, G, "setInjectLayersPrSetDumpable", "()Z", GE(setInjectLayersPrSetDumpable));
    reg(env, G, "nativeToggleAngleAsSystemDriver", "(Z)V", GE(nativeToggleAngleAsSystemDriver));
    reg(env, G, "nativeGetPersistGraphicsEgl", "()Ljava/lang/String;", GE(nativeGetPersistGraphicsEgl));
    reg(env, G, "hintActivityLaunch", "()V", GE(hintActivityLaunch));
    return JNI_VERSION_1_6;
}


// android_util_Process.cpp android_os_Process_readProcLines: the numbers after the given line prefixes of a /proc file
// (ActivityThread's post-GC memory snapshot reads /proc/self/status this way)
#include <fcntl.h>
#include <stdlib.h>
#include <unistd.h>
JNIEXPORT void JNICALL Java_android_os_Process_readProcLines(JNIEnv* env, jclass c, jstring fileStr, jobjectArray reqFields, jlongArray outFields) {
    (void)c;
    if (!fileStr || !reqFields || !outFields) { (*env)->ThrowNew(env, (*env)->FindClass(env, "java/lang/NullPointerException"), NULL); return; }
    jsize count = (*env)->GetArrayLength(env, reqFields);
    if (count > (*env)->GetArrayLength(env, outFields)) {
        (*env)->ThrowNew(env, (*env)->FindClass(env, "java/lang/IllegalArgumentException"), "Array lengths differ");
        return;
    }
    char **fields = calloc(count ? count : 1, sizeof *fields);
    for (jsize i = 0; i < count; i++) {
        jstring o = (*env)->GetObjectArrayElement(env, reqFields, i);
        if (!o) { (*env)->ThrowNew(env, (*env)->FindClass(env, "java/lang/NullPointerException"), "Element in reqFields"); goto out; }
        const char *s = (*env)->GetStringUTFChars(env, o, NULL); fields[i] = strdup(s); (*env)->ReleaseStringUTFChars(env, o, s);
    }
    const char *file = (*env)->GetStringUTFChars(env, fileStr, NULL);
    int fd = open(file, O_RDONLY | O_CLOEXEC);
    (*env)->ReleaseStringUTFChars(env, fileStr, file);
    jlong *sizes = (*env)->GetLongArrayElements(env, outFields, NULL);
    if (fd >= 0) {
        for (jsize i = 0; i < count; i++) sizes[i] = 0;
        char buf[4096]; int len = read(fd, buf, sizeof buf - 1); close(fd);
        buf[len < 0 ? 0 : len] = 0;
        int found = 0; char *p = buf;
        while (*p && found < count) {
            int skipToEol = 1;
            for (jsize i = 0; i < count; i++) {
                size_t l = strlen(fields[i]);
                if (strncmp(p, fields[i], l) == 0) {
                    p += l;
                    while (*p == ' ' || *p == '\t') p++;
                    char *num = p;
                    while (*p >= '0' && *p <= '9') p++;
                    skipToEol = *p != '\n';
                    if (*p) { *p = 0; p++; }
                    sizes[i] = strtoll(num, NULL, 10);
                    found++;
                    break;
                }
            }
            if (skipToEol) { while (*p && *p != '\n') p++; if (*p == '\n') p++; }
        }
    }
    (*env)->ReleaseLongArrayElements(env, outFields, sizes, 0);
out:
    for (jsize i = 0; i < count; i++) free(fields[i]);
    free(fields);
}

// android_util_Process.cpp parseProcLineArray/parseProcLine/readProcFile (ProcfsMemoryUtil, ProcessCpuTracker ...)
#include <ctype.h>
enum { PROC_TERM_MASK = 0xff, PROC_COMBINE = 0x100, PROC_PARENS = 0x200, PROC_QUOTES = 0x400, PROC_CHAR = 0x800,
       PROC_OUT_STRING = 0x1000, PROC_OUT_LONG = 0x2000, PROC_OUT_FLOAT = 0x4000 };
static jboolean parseProcLineArray(JNIEnv* env, char* buffer, jint startIndex, jint endIndex, jintArray format,
                                   jobjectArray outStrings, jlongArray outLongs, jfloatArray outFloats) {
    const jsize NF = (*env)->GetArrayLength(env, format);
    const jsize NS = outStrings ? (*env)->GetArrayLength(env, outStrings) : 0;
    const jsize NL = outLongs ? (*env)->GetArrayLength(env, outLongs) : 0;
    const jsize NR = outFloats ? (*env)->GetArrayLength(env, outFloats) : 0;
    jint* formatData = (*env)->GetIntArrayElements(env, format, 0);
    jlong* longsData = outLongs ? (*env)->GetLongArrayElements(env, outLongs, 0) : NULL;
    jfloat* floatsData = outFloats ? (*env)->GetFloatArrayElements(env, outFloats, 0) : NULL;
    jsize i = startIndex, di = 0;
    jboolean res = JNI_TRUE;
    for (jsize fi = 0; fi < NF; fi++) {
        jint mode = formatData[fi];
        if (mode & PROC_PARENS) i++;
        else if (mode & PROC_QUOTES) { if (buffer[i] == '"') i++; else mode &= ~PROC_QUOTES; }
        const char term = (char)(mode & PROC_TERM_MASK);
        const jsize start = i;
        if (i >= endIndex) { res = JNI_FALSE; break; }
        jsize end = -1;
        if (mode & PROC_PARENS) { while (i < endIndex && buffer[i] != ')') i++; end = i; i++; }
        else if (mode & PROC_QUOTES) { while (i < endIndex && buffer[i] != '"') i++; end = i; i++; }
        while (i < endIndex && buffer[i] != term) i++;
        if (end < 0) end = i;
        if (i < endIndex) { i++; if (mode & PROC_COMBINE) while (i < endIndex && buffer[i] == term) i++; }
        if (mode & (PROC_OUT_FLOAT | PROC_OUT_LONG | PROC_OUT_STRING)) {
            char c = buffer[end];
            buffer[end] = 0;
            if ((mode & PROC_OUT_FLOAT) && di < NR) floatsData[di] = strtof(buffer + start, NULL);
            if ((mode & PROC_OUT_LONG) && di < NL)
                longsData[di] = (mode & PROC_CHAR) ? buffer[start] : strtoll(buffer + start, NULL, 10);
            if ((mode & PROC_OUT_STRING) && di < NS) {
                for (char* q = buffer + start; q < buffer + end; q++) if (!isprint((unsigned char)*q)) *q = '?';
                (*env)->SetObjectArrayElement(env, outStrings, di, (*env)->NewStringUTF(env, buffer + start));
            }
            buffer[end] = c;
            di++;
        }
    }
    (*env)->ReleaseIntArrayElements(env, format, formatData, 0);
    if (longsData) (*env)->ReleaseLongArrayElements(env, outLongs, longsData, 0);
    if (floatsData) (*env)->ReleaseFloatArrayElements(env, outFloats, floatsData, 0);
    return res;
}
JNIEXPORT jboolean JNICALL Java_android_os_Process_parseProcLine(JNIEnv* env, jclass c, jbyteArray buffer, jint startIndex,
        jint endIndex, jintArray format, jobjectArray outStrings, jlongArray outLongs, jfloatArray outFloats) {
    (void)c;
    jbyte* b = (*env)->GetByteArrayElements(env, buffer, NULL);
    jboolean r = parseProcLineArray(env, (char*)b, startIndex, endIndex, format, outStrings, outLongs, outFloats);
    (*env)->ReleaseByteArrayElements(env, buffer, b, 0);
    return r;
}
JNIEXPORT jboolean JNICALL Java_android_os_Process_readProcFile(JNIEnv* env, jclass c, jstring file, jintArray format,
        jobjectArray outStrings, jlongArray outLongs, jfloatArray outFloats) {
    (void)c;
    if (!file || !format) { (*env)->ThrowNew(env, (*env)->FindClass(env, "java/lang/NullPointerException"), NULL); return JNI_FALSE; }
    const char* f = (*env)->GetStringUTFChars(env, file, NULL);
    int fd = open(f, O_RDONLY | O_CLOEXEC);
    (*env)->ReleaseStringUTFChars(env, file, f);
    if (fd < 0) return JNI_FALSE;
    size_t cap = 4096, off = 0; char* buf = malloc(cap); ssize_t n;
    while ((n = pread(fd, buf + off, cap - off, off)) > 0) {
        off += n;
        if (off == cap) { if (cap >= (64u << 20)) { close(fd); free(buf); return JNI_FALSE; } cap *= 2; buf = realloc(buf, cap); }
    }
    close(fd);
    if (n < 0) { free(buf); return JNI_FALSE; }
    jboolean r = parseProcLineArray(env, buf, 0, off, format, outStrings, outLongs, outFloats);
    free(buf);
    return r;
}
