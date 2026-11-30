/* shared by libwegc_camsvc (camera_svc.c) and libwegc_camera (camera_jni.c) */
#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <sys/stat.h>
#include <unistd.h>
#include <dlfcn.h>

#include <pipewire/pipewire.h>
#include <spa/param/format-utils.h>
#include <spa/param/video/format-utils.h>
#include <spa/pod/builder.h>

#include <system/window.h>

#define LOG(...) do { fprintf(stderr, "wegc-camera: " __VA_ARGS__); fputc('\n', stderr); } while (0)

static JavaVM *jvm;

/* threads of PipeWire's loop call Java: attached once, detached when the thread ends (ART aborts otherwise) */
static pthread_key_t detach_key;
static void detach(void *unused) { (void)unused; (*jvm)->DetachCurrentThread(jvm); }
static JNIEnv *env_attached(void) {
    JNIEnv *e;
    if ((*jvm)->GetEnv(jvm, (void **)&e, JNI_VERSION_1_6) == JNI_OK) return e;
    (*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&e, NULL);
    pthread_setspecific(detach_key, (void *)1);
    return e;
}

/* the NDK's ANativeWindow_fromSurface/ANativeWindow_release as the host libandroid_runtime exports them (they take a
 * reference; android::Surface does not start with its ANativeWindow, so Surface.mNativeObject is not one) */
static ANativeWindow *(*from_surface)(JNIEnv *, jobject);
static void (*release_window)(ANativeWindow *);
static ANativeWindow *anw_of(JNIEnv *e, jobject surface) {
    if (!surface) return NULL;
    if (!from_surface) {
        void *rt = dlopen("libandroid_runtime.so", RTLD_NOW | RTLD_NOLOAD);
        from_surface = rt ? dlsym(rt, "ANativeWindow_fromSurface") : NULL;
        release_window = rt ? dlsym(rt, "ANativeWindow_release") : NULL;
        if (!from_surface || !release_window) { from_surface = NULL; return NULL; }
    }
    return from_surface(e, surface);
}
static void anw_put(ANativeWindow *w) { if (w) release_window(w); }
/* the HAL format of a Surface's consumer */
static int surface_format(ANativeWindow *w) {
    int v = 0;
    w->query(w, NATIVE_WINDOW_FORMAT, &v);
    return v;
}

struct mode { uint32_t subtype, format; int32_t w, h, num, den; };
#define MAX_MODES 512
struct node {
    uint32_t id; char serial[32], name[128];
    char location[16];   /* libcamera: front, back, external */
    struct mode *modes; int n_modes;
    struct pw_proxy *proxy; struct spa_hook listener;
    int removed;
};
struct cam {   /* one PipeWire connection: the broker's enumeration, or an app's camera remote */
    struct pw_thread_loop *loop; struct pw_context *ctx; struct pw_core *core; struct pw_registry *reg;
    struct spa_hook core_l, reg_l;
    struct node nodes[16]; int n_nodes;
    int seq, synced, failed, n_globals, change_seq;
    uint32_t factory;   /* the client-node factory (broker's connection) */
    jobject watcher; jmethodID on_change;   /* a camera came or went, or the connection broke */
    void *app; void (*app_close)(JNIEnv *, struct cam *);   /* libwegc_camera: the stream */
};
