#define _GNU_SOURCE
// Natives the unchanged ActivityThread/LoadedApk path calls in an app process that the host libandroid_runtime does
// not register (the class loader namespace code is device-only). Found by JNI name
// (System.loadLibrary from ahl.D, same class loader as framework.jar). Linux behaviour, no cgroups/SELinux.
#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <sys/syscall.h>
#include <time.h>
#include <errno.h>
#include <string.h>
#include <stdlib.h>

// liblog's output (Java android.util.Log and the apps' native __android_log_*): on Android it goes to logd, never to the
// process' fd 2; the host liblog writes to stderr. Apps may take fd 1/2 over (VLC: dup2 of a pipe it reads and logs from,
// which then feeds itself until the pipe is full and every writer blocks). So liblog writes to a copy of the stderr the
// process started with, in liblog's own host format (filestream_logger of logger_write.cpp).
#include <dlfcn.h>
#include <fcntl.h>
#include <unistd.h>
#include <inttypes.h>
struct ahl_log_message { size_t struct_size; int32_t buffer_id; int32_t priority; const char* tag; const char* file;
                          uint32_t line; const char* message; };   // struct __android_log_message (android/log.h)
static FILE* log_stream;
static void ahl_logger(const struct ahl_log_message* m) {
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
    void (*set)(void (*)(const struct ahl_log_message*)) = (void (*)(void (*)(const struct ahl_log_message*)))dlsym(RTLD_DEFAULT, "__android_log_set_logger");
    int fd = fcntl(2, F_DUPFD_CLOEXEC, 3);
    if (set == NULL || fd < 0 || (log_stream = fdopen(fd, "a")) == NULL) { fprintf(stderr, "ahl_app: liblog stays on stderr\n"); return; }
    setvbuf(log_stream, NULL, _IOLBF, 0);
    set(ahl_logger);
}
// ahl.Zygote: a forked child logs to the file the broker sent (stdio too, zygote.c)
int32_t ahl_log_fd(void) { return log_stream != NULL ? fileno(log_stream) : -1; }
void ahl_log_redirect(int32_t fd) { if (log_stream != NULL) { fflush(log_stream); dup2(fd, fileno(log_stream)); } }

// No linker namespaces on the host: success (null = no error message)
JNIEXPORT jstring JNICALL Java_com_android_internal_os_ClassLoaderFactory_createClassloaderNamespace(
        JNIEnv* env, jclass c, jobject loader, jint target, jstring lib, jstring libPermitted, jboolean shared,
        jstring dexPath, jstring sonames) {
    return NULL;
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
// PerfettoTrackEventExtra, the event builder (MessageQueue.quit counts the messages: PerfettoTrace.counter loads it); with
// categories never enabled only its no-op builder is used, the class itself still asks for its free function
#define PE(name) Java_android_os_PerfettoTrackEventExtra_##name
JNIEXPORT jlong JNICALL PE(native_1init)(JNIEnv* env, jclass c) { return (jlong)(intptr_t)calloc(1, 8); }
JNIEXPORT jlong JNICALL PE(native_1delete)(JNIEnv* env, jclass c) { return (jlong)(intptr_t)&perfettoNoFree; }
JNIEXPORT void JNICALL PE(native_1add_1arg)(JNIEnv* env, jclass c, jlong p, jlong extra) {}
JNIEXPORT void JNICALL PE(native_1clear_1args)(JNIEnv* env, jclass c, jlong p) {}
JNIEXPORT void JNICALL PE(native_1emit)(JNIEnv* env, jclass c, jint type, jlong tag, jstring name, jlong p) {}

// android.tracing.perfetto.DataSource/Producer (ProtoLog of every ViewRootImpl; the broker's system windows too): no
// perfetto, never an active instance (as native/wlwin.c for the window layer of apps)
static jlong tpCreate(JNIEnv* env, jclass c, jobject t, jstring n) { return 1; }
static jobject tpInstance(JNIEnv* env, jclass c, jlong p, jint i) { return NULL; }
static void tpInstanceVoid(JNIEnv* env, jclass c, jlong p, jint i) {}
static void tpRegister(JNIEnv* env, jclass c, jlong p, jint a, jboolean x, jboolean y, jboolean z) {}
static void tpLong(JNIEnv* env, jclass c, jlong p) {}
static jlong tpFinalizer(JNIEnv* env, jclass c) { return (jlong)(intptr_t)&perfettoNoFree; }
static jboolean tpCrFalse(jlong p) { return JNI_FALSE; }   // @CriticalNative
static void tpCrVoid(jlong p) {}                           // @CriticalNative
static jint tpCrZero(jlong p) { return 0; }                // @CriticalNative
static void tpWrite(JNIEnv* env, jclass c, jlong p, jobjectArray a) {}
static void tpInit(JNIEnv* env, jclass c, jint a, jint b) {}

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


// MediaMetrics.Item.record: there is no media.metrics service to take the item (a device without it drops them as well)
static jint nSubmitMetrics(JNIEnv* env, jclass c, jobject buffer, jint length) { (void)env; (void)c; (void)buffer; (void)length; return 0; }

// NetworkUtilsInternal (com_android_internal_net_NetworkUtilsInternal.cpp, netd client): there is no VPN here, so a socket is
// protected from one as it is (netd would mark it); processes are not kept from networking per process (the sandbox is)
static jboolean nProtectFd(JNIEnv* env, jclass c, jint fd) { (void)env; (void)c; (void)fd; return JNI_TRUE; }
static jboolean nProtect(JNIEnv* env, jclass c, jobject fd) { (void)env; (void)c; (void)fd; return JNI_TRUE; }
static void nAllowNetworking(JNIEnv* env, jclass c, jboolean allow) { (void)env; (void)c; (void)allow; }

// UsbDevice.getDeviceId(String)/getDeviceName(int) (android_hardware_UsbDevice.cpp): libusbhost's conversion between a
// device's usbfs name and its id, bus * 1000 + device (usb_device_get_unique_id_from_name, usb_device_get_name_from_unique_id)
static jint nUsbDeviceId(JNIEnv* env, jclass c, jstring name) {
    (void)c;
    const char* n = (*env)->GetStringUTFChars(env, name, NULL);
    if (n == NULL) return 0;
    int32_t bus = 0, dev = 0;
    sscanf(n, "/dev/bus/usb/%d/%d", &bus, &dev);
    (*env)->ReleaseStringUTFChars(env, name, n);
    return bus * 1000 + dev;
}
static jstring nUsbDeviceName(JNIEnv* env, jclass c, jint id) {
    (void)c;
    char n[sizeof "/dev/bus/usb/%03d/%03d"];   // libusbhost: strlen(USB_FS_ID_FORMAT) - 1 characters at most
    snprintf(n, sizeof n - 2, "/dev/bus/usb/%03d/%03d", (int32_t)id / 1000, (int32_t)id % 1000);
    return (*env)->NewStringUTF(env, n);
}

// StorageManager.setQuotaProjectId (frameworks/base/core/jni/android_os_storage_StorageManager.cpp, without the sdcardfs
// case): the file's project id for quota tracking of shared storage (MediaProvider). Where the filesystem or the
// sandbox does not allow it, false as there (StorageManager throws IOException, MediaProvider logs it).
#include <linux/fs.h>
#include <sys/ioctl.h>
static jboolean nSetQuotaProjectId(JNIEnv* env, jobject self, jstring path, jlong projectId) {
    (void)self;
    if (projectId > UINT32_MAX) { fprintf(stderr, "StorageManager: Invalid project id: %" PRId64 "\n", (int64_t)projectId); return JNI_FALSE; }
    const char* p = (*env)->GetStringUTFChars(env, path, NULL);
    if (p == NULL) return JNI_FALSE;
    jboolean ok = JNI_FALSE;
    int fd;
    do fd = open(p, O_RDONLY | O_CLOEXEC); while (fd == -1 && errno == EINTR);
    struct fsxattr fsx;
    if (fd == -1) fprintf(stderr, "StorageManager: Failed to open %s to set project id: %s\n", p, strerror(errno));
    else if (ioctl(fd, FS_IOC_FSGETXATTR, &fsx) == -1) fprintf(stderr, "StorageManager: Failed to get extended attributes for %s to get project id: %s\n", p, strerror(errno));
    else {
        fsx.fsx_projid = (uint32_t)projectId;
        if (ioctl(fd, FS_IOC_FSSETXATTR, &fsx) == -1) fprintf(stderr, "StorageManager: Failed to set extended attributes for %s to set project id: %s\n", p, strerror(errno));
        else ok = JNI_TRUE;
    }
    if (fd != -1) close(fd);
    (*env)->ReleaseStringUTFChars(env, path, p);
    return ok;
}

// framework.jar is on the boot class path (as on Android, so app class loaders see it): JNI name lookup only searches
// libraries of the declaring class loader, so register explicitly, method by method (a missing one is reported only).
static void reg(JNIEnv* env, const char* cls, const char* name, const char* sig, void* fn) {
    jclass c = (*env)->FindClass(env, cls);
    if (c == NULL) { (*env)->ExceptionClear(env); fprintf(stderr, "ahl_app: no class %s\n", cls); return; }
    JNINativeMethod m = {(char*)name, (char*)sig, fn};
    if ((*env)->RegisterNatives(env, c, &m, 1) != 0) {
        (*env)->ExceptionClear(env);
        fprintf(stderr, "ahl_app: cannot register %s.%s%s\n", cls, name, sig);
    }
    (*env)->DeleteLocalRef(env, c);
}

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* r) {
    JNIEnv* env;
    if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    log_to_own_stderr();
    reg(env, "com/android/internal/os/ClassLoaderFactory", "createClassloaderNamespace",
        "(Ljava/lang/ClassLoader;ILjava/lang/String;Ljava/lang/String;ZLjava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
        Java_com_android_internal_os_ClassLoaderFactory_createClassloaderNamespace);
    reg(env, "android/os/storage/StorageManager", "setQuotaProjectId", "(Ljava/lang/String;J)Z", nSetQuotaProjectId);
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
    const char* PX = "android/os/PerfettoTrackEventExtra";
    reg(env, PX, "native_init", "()J", PE(native_1init));
    reg(env, PX, "native_delete", "()J", PE(native_1delete));
    reg(env, PX, "native_add_arg", "(JJ)V", PE(native_1add_1arg));
    reg(env, PX, "native_clear_args", "(J)V", PE(native_1clear_1args));
    reg(env, PX, "native_emit", "(IJLjava/lang/String;J)V", PE(native_1emit));
    const char* TD = "android/tracing/perfetto/DataSource";
    reg(env, TD, "nativeRegisterDataSource", "(JIZZZ)V", tpRegister);
    reg(env, TD, "nativeCreate", "(Landroid/tracing/perfetto/DataSource;Ljava/lang/String;)J", tpCreate);
    reg(env, TD, "nativeFlushAll", "(J)V", tpLong);
    reg(env, TD, "nativeGetFinalizer", "()J", tpFinalizer);
    reg(env, TD, "nativeGetPerfettoInstanceLocked", "(JI)Landroid/tracing/perfetto/DataSourceInstance;", tpInstance);
    reg(env, TD, "nativeReleasePerfettoInstanceLocked", "(JI)V", tpInstanceVoid);
    reg(env, TD, "nativeStopDonePerfettoInstanceLocked", "(JI)V", tpInstanceVoid);
    reg(env, TD, "nativePerfettoDsTraceIterateBegin", "(J)Z", tpCrFalse);
    reg(env, TD, "nativePerfettoDsTraceIterateNext", "(J)Z", tpCrFalse);
    reg(env, TD, "nativePerfettoDsTraceIterateBreak", "(J)V", tpCrVoid);
    reg(env, TD, "nativeGetPerfettoDsInstanceIndex", "(J)I", tpCrZero);
    reg(env, TD, "nativeWritePackets", "(J[[B)V", tpWrite);
    reg(env, "android/tracing/perfetto/Producer", "nativePerfettoProducerInit", "(II)V", tpInit);
    const char* PI = "android/app/PropertyInvalidatedCache";
    reg(env, PI, "nativeGetMaxNonce", "(J)I", PIC(nativeGetMaxNonce));
    reg(env, PI, "nativeGetMaxByte", "(J)I", PIC(nativeGetMaxByte));
    reg(env, PI, "nativeSetByteBlock", "(JI[B)V", PIC(nativeSetByteBlock));
    reg(env, PI, "nativeGetByteBlock", "(JI[B)I", PIC(nativeGetByteBlock));
    reg(env, PI, "nativeGetByteBlockHash", "(J)I", PIC(nativeGetByteBlockHash));
    reg(env, PI, "nativeSetNonce", "(JIJ)Z", PIC(nativeSetNonce));
    reg(env, PI, "nativeGetNonce", "(JI)J", PIC(nativeGetNonce));
    reg(env, "android/media/MediaMetrics", "native_submit_bytebuffer", "(Ljava/nio/ByteBuffer;I)I", nSubmitMetrics);
    reg(env, "com/android/internal/net/NetworkUtilsInternal", "protectFromVpn", "(I)Z", nProtectFd);
    reg(env, "com/android/internal/net/NetworkUtilsInternal", "protectFromVpn", "(Ljava/io/FileDescriptor;)Z", nProtect);
    reg(env, "com/android/internal/net/NetworkUtilsInternal", "setAllowNetworkingForProcess", "(Z)V", nAllowNetworking);
    reg(env, "android/hardware/usb/UsbDevice", "native_get_device_id", "(Ljava/lang/String;)I", nUsbDeviceId);
    reg(env, "android/hardware/usb/UsbDevice", "native_get_device_name", "(I)Ljava/lang/String;", nUsbDeviceName);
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
