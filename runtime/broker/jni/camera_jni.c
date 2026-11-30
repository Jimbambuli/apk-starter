/*
 * Camera of Weg C (libwegc_camera.so), loaded by the broker and by every app process.
 *  1. CameraMetadataNative natives on AOSP's libcamera_metadata (system/media/camera, compiled in): the host
 *     libandroid_runtime has no camera2 JNI. Parcel layout as CameraMetadata::writeToParcel (size, blob, offset), the
 *     blob in place (Parcel.writeByteArray) instead of Parcel::writeBlob's ashmem.
 *  2. CameraDeviceImpl's FMQ natives (results always come in the callback, never through the queue) and SurfaceUtils
 *     (what the camera framework asks a Surface: format, dataspace, usage, size), on the ANativeWindow of the Surface.
 *  3. PipeWire: the broker enumerates camera nodes (media.class Video/Source, media.role Camera, as xdg-desktop-portal
 *     defines a camera) on its own connection and opens, per connectDevice, a new connection whose permissions it
 *     reduces to the camera node (and the client-node factory) before it hands the socket to the app (as the camera
 *     portal does with OpenPipeWireRemote). The app's provider (probe.Camera.Device, the HAL's place) streams from that
 *     node and fills the app's Surfaces: RGBA (ImageReader, recorder input, CPU surfaces) and BLOB (JPEG, with the
 *     camera3 blob trailer as ImageReader expects it).
 *  4. MediaRecorder: natives of the unchanged class delegate to probe.Recorder; H.264 (FFmpeg: libx264, else
 *     libopenh264) and AAC (AMR, Opus where FFmpeg has them) into the container on the app's file descriptor.
 */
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
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
#include <libswscale/swscale.h>

#include <system/camera_metadata.h>
#include <camera_metadata_hidden.h>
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

static void throw_(JNIEnv *e, const char *cls, const char *msg) {
    jclass c = (*e)->FindClass(e, cls);
    if (c) (*e)->ThrowNew(e, c, msg);
}

/* ================================================================ 1. CameraMetadataNative */

struct md { camera_metadata_t *b; };   /* the Java mMetadataPtr (AOSP: a shared_ptr<CameraMetadata>) */
#define MD(p) ((struct md *)(intptr_t)(p))

static int md_type(struct md *m, uint32_t tag) {
    return m && m->b ? get_local_camera_metadata_tag_type(tag, m->b) : get_camera_metadata_tag_type(tag);
}

/* CameraMetadata::update: replace or add one entry, growing the buffer as resizeIfNeeded does */
static int md_put(struct md *m, uint32_t tag, int type, const void *data, size_t count) {
    size_t need = calculate_camera_metadata_entry_data_size(type, count);
    if (!m->b) m->b = allocate_camera_metadata(1, need);
    camera_metadata_entry_t en;
    int found = find_camera_metadata_entry(m->b, tag, &en) == 0;
    size_t ec = get_camera_metadata_entry_count(m->b) + (found ? 0 : 1), dc = get_camera_metadata_data_count(m->b) + need;
    if (ec > get_camera_metadata_entry_capacity(m->b) || dc > get_camera_metadata_data_capacity(m->b)) {
        camera_metadata_t *n = allocate_camera_metadata(ec * 2, dc * 2);
        if (!n) return -ENOMEM;
        append_camera_metadata(n, m->b);
        free_camera_metadata(m->b);
        m->b = n;
        found = find_camera_metadata_entry(m->b, tag, &en) == 0;
    }
    if (found) return update_camera_metadata_entry(m->b, en.index, data, count, NULL);
    return add_camera_metadata_entry(m->b, tag, data, count);
}

static jint mdSetupGlobalVendorTagDescriptor(JNIEnv *e, jclass c) { (void)e; (void)c; return 0; }   /* no vendor tags */
static jlong mdAllocate(JNIEnv *e, jclass c) { (void)e; (void)c; return (jlong)(intptr_t)calloc(1, sizeof(struct md)); }
static jlong mdAllocateCopy(JNIEnv *e, jclass c, jlong p) {
    (void)c;
    if (!p) { throw_(e, "java/lang/NullPointerException", "Metadata is a null pointer"); return 0; }
    struct md *n = calloc(1, sizeof *n);
    if (MD(p)->b) n->b = clone_camera_metadata(MD(p)->b);
    return (jlong)(intptr_t)n;
}
static void mdUpdate(JNIEnv *e, jclass c, jlong dst, jlong src) {
    (void)e; (void)c;
    struct md *d = MD(dst), *s = MD(src);
    if (!d || !s || !s->b) return;
    size_t n = get_camera_metadata_entry_count(s->b);
    for (size_t i = 0; i < n; i++) {
        camera_metadata_ro_entry_t en;
        get_camera_metadata_ro_entry(s->b, i, &en);
        md_put(d, en.tag, en.type, en.data.u8, en.count);
    }
}
static void mdWriteToParcel(JNIEnv *e, jclass c, jobject parcel, jlong p) {
    (void)c;
    jclass pc = (*e)->GetObjectClass(e, parcel);
    jmethodID wi = (*e)->GetMethodID(e, pc, "writeInt", "(I)V"), wb = (*e)->GetMethodID(e, pc, "writeByteArray", "([B)V");
    struct md *m = MD(p);
    if (!m || !m->b) { (*e)->CallVoidMethod(e, parcel, wi, 0); return; }
    camera_metadata_t *compact = copy_camera_metadata(malloc(get_camera_metadata_compact_size(m->b)),
                                                      get_camera_metadata_compact_size(m->b), m->b);
    size_t size = get_camera_metadata_size(compact), al = get_camera_metadata_alignment();
    jbyteArray a = (*e)->NewByteArray(e, (jsize)(size + al));
    (*e)->SetByteArrayRegion(e, a, 0, (jsize)size, (const jbyte *)compact);
    free(compact);
    (*e)->CallVoidMethod(e, parcel, wi, (jint)(size + al));
    (*e)->CallVoidMethod(e, parcel, wb, a);
    (*e)->CallVoidMethod(e, parcel, wi, 0);   /* offset of the metadata in the blob */
}
static void mdReadFromParcel(JNIEnv *e, jclass c, jobject parcel, jlong p) {
    (void)c;
    jclass pc = (*e)->GetObjectClass(e, parcel);
    jmethodID ri = (*e)->GetMethodID(e, pc, "readInt", "()I"), rb = (*e)->GetMethodID(e, pc, "createByteArray", "()[B");
    struct md *m = MD(p);
    jint size = (*e)->CallIntMethod(e, parcel, ri);
    if (m->b) { free_camera_metadata(m->b); m->b = NULL; }
    if (size == 0) return;
    jbyteArray a = (*e)->CallObjectMethod(e, parcel, rb);
    jint off = (*e)->CallIntMethod(e, parcel, ri);
    if (!a || off < 0 || off >= (*e)->GetArrayLength(e, a)) { throw_(e, "java/lang/IllegalArgumentException", "Failed to read metadata from parcel"); return; }
    jsize n = (*e)->GetArrayLength(e, a) - off;
    void *buf = malloc(n);   /* malloc'ed: aligned as the metadata needs */
    (*e)->GetByteArrayRegion(e, a, off, n, buf);
    m->b = allocate_copy_camera_metadata_checked(buf, n);
    free(buf);
    if (!m->b) throw_(e, "java/lang/IllegalArgumentException", "Failed to read metadata from parcel");
}
static void mdSwap(JNIEnv *e, jclass c, jlong a, jlong b) {
    (void)c;
    if (!a || !b) { throw_(e, "java/lang/NullPointerException", "Metadata is a null pointer"); return; }
    camera_metadata_t *t = MD(a)->b; MD(a)->b = MD(b)->b; MD(b)->b = t;
}
static void mdSetVendorId(JNIEnv *e, jclass c, jlong p, jlong id) {
    (void)e; (void)c;
    if (!MD(p)->b) MD(p)->b = allocate_camera_metadata(1, 1);
    set_camera_metadata_vendor_id(MD(p)->b, (metadata_vendor_id_t)id);
}
static void mdClose(JNIEnv *e, jclass c, jlong p) {
    (void)e; (void)c;
    if (!p) return;
    if (MD(p)->b) free_camera_metadata(MD(p)->b);
    free(MD(p));
}
static jint mdGetEntryCount(JNIEnv *e, jclass c, jlong p) { (void)e; (void)c; return MD(p)->b ? (jint)get_camera_metadata_entry_count(MD(p)->b) : 0; }
static jboolean mdIsEmpty(JNIEnv *e, jclass c, jlong p) { return mdGetEntryCount(e, c, p) == 0; }
static jlong mdGetBufferSize(JNIEnv *e, jclass c, jlong p) { (void)e; (void)c; return MD(p)->b ? (jlong)get_camera_metadata_size(MD(p)->b) : 0; }
static jbyteArray mdReadValues(JNIEnv *e, jclass c, jint tag, jlong p) {
    (void)c;
    camera_metadata_ro_entry_t en;
    if (!MD(p)->b || find_camera_metadata_ro_entry(MD(p)->b, (uint32_t)tag, &en) != 0) return NULL;
    size_t n = en.count * camera_metadata_type_size[en.type];
    jbyteArray a = (*e)->NewByteArray(e, (jsize)n);
    (*e)->SetByteArrayRegion(e, a, 0, (jsize)n, (const jbyte *)en.data.u8);
    return a;
}
static void mdWriteValues(JNIEnv *e, jclass c, jint tag, jbyteArray src, jlong p) {
    (void)c;
    struct md *m = MD(p);
    int type = md_type(m, (uint32_t)tag);
    if (type < 0) { throw_(e, "java/lang/IllegalArgumentException", "Tag did not have a type"); return; }
    if (!src) {   /* null: remove the entry */
        camera_metadata_entry_t en;
        if (m->b && find_camera_metadata_entry(m->b, (uint32_t)tag, &en) == 0) delete_camera_metadata_entry(m->b, en.index);
        return;
    }
    jsize n = (*e)->GetArrayLength(e, src);
    jbyte *d = (*e)->GetByteArrayElements(e, src, NULL);
    if (md_put(m, (uint32_t)tag, type, d, n / camera_metadata_type_size[type]) != 0)
        throw_(e, "java/lang/IllegalArgumentException", "Failed to update metadata entry");
    (*e)->ReleaseByteArrayElements(e, src, d, JNI_ABORT);
}
static void mdDump(JNIEnv *e, jclass c, jlong p) { (void)e; (void)c; if (MD(p)->b) dump_camera_metadata(MD(p)->b, 2, 1); }
static jobject mdGetAllVendorKeys(JNIEnv *e, jclass c, jlong p, jclass k) { (void)e; (void)c; (void)p; (void)k; return NULL; }   /* no vendor tags */

/* CameraMetadata::getTagFromName: "section.name" against the AOSP sections (no vendor sections here) */
static jint tag_from_name(JNIEnv *e, jstring key) {
    const char *s = (*e)->GetStringUTFChars(e, key, NULL);
    for (uint32_t sec = 0; sec < ANDROID_SECTION_COUNT; sec++) {
        size_t l = strlen(camera_metadata_section_names[sec]);
        if (strncmp(s, camera_metadata_section_names[sec], l) || s[l] != '.') continue;
        for (uint32_t t = camera_metadata_section_bounds[sec][0]; t < camera_metadata_section_bounds[sec][1]; t++) {
            const char *n = get_camera_metadata_tag_name(t);
            if (n && !strcmp(n, s + l + 1)) { (*e)->ReleaseStringUTFChars(e, key, s); return (jint)t; }
        }
    }
    char msg[256];
    snprintf(msg, sizeof msg, "Could not find tag for key '%s')", s);
    (*e)->ReleaseStringUTFChars(e, key, s);
    throw_(e, "java/lang/IllegalArgumentException", msg);
    return 0;
}
static jint mdGetTagFromKey(JNIEnv *e, jclass c, jstring key, jlong vid) { (void)c; (void)vid; return tag_from_name(e, key); }
static jint mdGetTagFromKeyLocal(JNIEnv *e, jclass c, jlong p, jstring key) { (void)c; (void)p; return tag_from_name(e, key); }
static jint type_of(JNIEnv *e, struct md *m, jint tag) {
    int t = md_type(m, (uint32_t)tag);
    if (t < 0) { char msg[64]; snprintf(msg, sizeof msg, "Tag (%d) did not have a type", tag); throw_(e, "java/lang/IllegalArgumentException", msg); }
    return t;
}
static jint mdGetTypeFromTag(JNIEnv *e, jclass c, jint tag, jlong vid) { (void)c; (void)vid; return type_of(e, NULL, tag); }
static jint mdGetTypeFromTagLocal(JNIEnv *e, jclass c, jlong p, jint tag) { (void)c; return type_of(e, MD(p), tag); }

static const JNINativeMethod md_methods[] = {
    {"nativeSetupGlobalVendorTagDescriptor", "()I", (void *)mdSetupGlobalVendorTagDescriptor},
    {"nativeAllocate", "()J", (void *)mdAllocate}, {"nativeAllocateCopy", "(J)J", (void *)mdAllocateCopy},
    {"nativeUpdate", "(JJ)V", (void *)mdUpdate},
    {"nativeWriteToParcel", "(Landroid/os/Parcel;J)V", (void *)mdWriteToParcel},
    {"nativeReadFromParcel", "(Landroid/os/Parcel;J)V", (void *)mdReadFromParcel},
    {"nativeSwap", "(JJ)V", (void *)mdSwap}, {"nativeSetVendorId", "(JJ)V", (void *)mdSetVendorId},
    {"nativeClose", "(J)V", (void *)mdClose}, {"nativeIsEmpty", "(J)Z", (void *)mdIsEmpty},
    {"nativeGetEntryCount", "(J)I", (void *)mdGetEntryCount}, {"nativeGetBufferSize", "(J)J", (void *)mdGetBufferSize},
    {"nativeReadValues", "(IJ)[B", (void *)mdReadValues}, {"nativeWriteValues", "(I[BJ)V", (void *)mdWriteValues},
    {"nativeDump", "(J)V", (void *)mdDump},
    {"nativeGetAllVendorKeys", "(JLjava/lang/Class;)Ljava/util/ArrayList;", (void *)mdGetAllVendorKeys},
    {"nativeGetTagFromKeyLocal", "(JLjava/lang/String;)I", (void *)mdGetTagFromKeyLocal},
    {"nativeGetTypeFromTagLocal", "(JI)I", (void *)mdGetTypeFromTagLocal},
    {"nativeGetTagFromKey", "(Ljava/lang/String;J)I", (void *)mdGetTagFromKey},
    {"nativeGetTypeFromTag", "(IJ)I", (void *)mdGetTypeFromTag},
};

/* ================================================================ 2. CameraDeviceImpl FMQ, SurfaceUtils */

static jlong fmqCreate(JNIEnv *e, jclass c, jobject p) { (void)e; (void)c; (void)p; return 0; }
static jlong fmqRead(JNIEnv *e, jclass c, jlong p, jlong n) { (void)c; (void)p; (void)n; throw_(e, "java/lang/IllegalStateException", "no result queue"); return 0; }
static void fmqClose(JNIEnv *e, jclass c, jlong p) { (void)e; (void)c; (void)p; }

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
static ANativeWindow *anw_checked(JNIEnv *e, jobject s) {
    ANativeWindow *w = anw_of(e, s);
    if (!w) throw_(e, "java/lang/IllegalArgumentException", "Surface had no valid native window.");
    return w;
}
/* the HAL format of a Surface's consumer */
static int surface_format(ANativeWindow *w) {
    int v = 0;
    w->query(w, NATIVE_WINDOW_FORMAT, &v);
    return v;
}
static jint suType(JNIEnv *e, jclass c, jobject s) {
    (void)c; ANativeWindow *w = anw_checked(e, s);
    int v = w ? surface_format(w) : 0;
    anw_put(w);
    return v;
}
static jint suDataspace(JNIEnv *e, jclass c, jobject s) {
    (void)c; ANativeWindow *w = anw_checked(e, s); int v = 0;
    if (w) w->query(w, NATIVE_WINDOW_DEFAULT_DATASPACE, &v);
    anw_put(w);
    return v;
}
static jlong suUsage(JNIEnv *e, jclass c, jobject s) {
    (void)c; ANativeWindow *w = anw_checked(e, s); uint64_t u = 0;
    if (w && native_window_get_consumer_usage(w, &u) != 0) { int v = 0; w->query(w, NATIVE_WINDOW_CONSUMER_USAGE_BITS, &v); u = (uint32_t)v; }
    anw_put(w);
    return (jlong)u;
}
static jint suDimens(JNIEnv *e, jclass c, jobject s, jintArray dims) {
    (void)c; ANativeWindow *w = anw_checked(e, s);
    if (!w) return -EINVAL;
    jint v[2] = {0, 0};
    w->query(w, NATIVE_WINDOW_WIDTH, &v[0]);
    w->query(w, NATIVE_WINDOW_HEIGHT, &v[1]);
    anw_put(w);
    (*e)->SetIntArrayRegion(e, dims, 0, 2, v);
    return 0;
}
static jlong suId(JNIEnv *e, jclass c, jobject s) { (void)c; ANativeWindow *w = anw_of(e, s); anw_put(w); return (jlong)(intptr_t)w; }

static const JNINativeMethod fmq_methods[] = {
    {"nativeCreateFMQReader", "(Landroid/os/Parcel;)J", (void *)fmqCreate},
    {"nativeReadResultMetadata", "(JJ)J", (void *)fmqRead}, {"nativeClose", "(J)V", (void *)fmqClose},
};
static const JNINativeMethod su_methods[] = {
    {"nativeDetectSurfaceType", "(Landroid/view/Surface;)I", (void *)suType},
    {"nativeDetectSurfaceDataspace", "(Landroid/view/Surface;)I", (void *)suDataspace},
    {"nativeDetectSurfaceUsageFlags", "(Landroid/view/Surface;)J", (void *)suUsage},
    {"nativeDetectSurfaceDimens", "(Landroid/view/Surface;[I)I", (void *)suDimens},
    {"nativeGetSurfaceId", "(Landroid/view/Surface;)J", (void *)suId},
};

/* ================================================================ 3. PipeWire */

struct mode { uint32_t subtype, format; int32_t w, h, num, den; };
struct node {
    uint32_t id; char serial[32], name[128];
    struct mode modes[64]; int n_modes;
    struct pw_proxy *proxy; struct spa_hook listener;
    int removed;
};
struct cam {   /* one PipeWire connection: the broker's enumeration, or an app's camera remote */
    struct pw_thread_loop *loop; struct pw_context *ctx; struct pw_core *core; struct pw_registry *reg;
    struct spa_hook core_l, reg_l;
    struct node nodes[16]; int n_nodes;
    int seq, synced, failed, n_globals;
    uint32_t factory;   /* the client-node factory (broker's connection) */
    /* app side: the stream and the frame during onFrame */
    struct pw_stream *stream; struct spa_hook stream_l;
    uint32_t subtype; enum AVPixelFormat pix; int w, h;
    AVCodecContext *dec; AVFrame *decoded; AVPacket *pkt;
    AVFrame *cur;
    jobject listener; jmethodID on_frame;
    struct SwsContext *sws; int sws_key[5];
};

static enum AVPixelFormat raw_pix_fmt(uint32_t f) {
    switch (f) {
    case SPA_VIDEO_FORMAT_YUY2: return AV_PIX_FMT_YUYV422; case SPA_VIDEO_FORMAT_UYVY: return AV_PIX_FMT_UYVY422;
    case SPA_VIDEO_FORMAT_NV12: return AV_PIX_FMT_NV12; case SPA_VIDEO_FORMAT_NV21: return AV_PIX_FMT_NV21;
    case SPA_VIDEO_FORMAT_I420: return AV_PIX_FMT_YUV420P; case SPA_VIDEO_FORMAT_RGB: return AV_PIX_FMT_RGB24;
    case SPA_VIDEO_FORMAT_BGR: return AV_PIX_FMT_BGR24; case SPA_VIDEO_FORMAT_RGBx: return AV_PIX_FMT_RGB0;
    case SPA_VIDEO_FORMAT_BGRx: return AV_PIX_FMT_BGR0; case SPA_VIDEO_FORMAT_RGBA: return AV_PIX_FMT_RGBA;
    case SPA_VIDEO_FORMAT_BGRA: return AV_PIX_FMT_BGRA;
    default: return AV_PIX_FMT_NONE;
    }
}

/* values of a format property: the fixed value, the alternatives of an enum, the default of a range */
static const void *prop_values(const struct spa_pod *pod, uint32_t type, uint32_t *n) {
    uint32_t choice;
    const struct spa_pod *val = spa_pod_get_values(pod, n, &choice);
    if (val->type != type || *n == 0) return NULL;
    if (choice == SPA_CHOICE_Enum && *n > 1) { *n -= 1; return (const uint8_t *)SPA_POD_BODY_CONST(val) + val->size; }
    if (choice == SPA_CHOICE_Range || choice == SPA_CHOICE_Step) *n = 1;
    return SPA_POD_BODY_CONST(val);
}

static void add_mode(struct node *n, uint32_t sub, uint32_t fmt, const struct spa_rectangle *sz, const struct spa_fraction *r) {
    if (!sz->width || !sz->height || n->n_modes >= 64) return;
    struct mode m = {sub, fmt, (int32_t)sz->width, (int32_t)sz->height, r ? (int32_t)r->num : 0, r ? (int32_t)r->denom : 1};
    for (int i = 0; i < n->n_modes; i++) if (!memcmp(&n->modes[i], &m, sizeof m)) return;
    n->modes[n->n_modes++] = m;
}

static void on_node_param(void *data, int seq, uint32_t id, uint32_t index, uint32_t next, const struct spa_pod *param) {
    (void)seq; (void)index; (void)next;
    struct node *n = data;
    uint32_t mt, ms;
    if (id != SPA_PARAM_EnumFormat || spa_format_parse(param, &mt, &ms) < 0 || mt != SPA_MEDIA_TYPE_video) return;
    if (ms != SPA_MEDIA_SUBTYPE_raw && ms != SPA_MEDIA_SUBTYPE_mjpg) return;
    const struct spa_pod_prop *p;
    uint32_t nf = 1, ns = 0, nr = 0;
    const uint32_t *fmts = (uint32_t[]){0};
    const struct spa_rectangle *sizes; const struct spa_fraction *rates = NULL;
    if (ms == SPA_MEDIA_SUBTYPE_raw && (!(p = spa_pod_find_prop(param, NULL, SPA_FORMAT_VIDEO_format)) || !(fmts = prop_values(&p->value, SPA_TYPE_Id, &nf)))) return;
    if (!(p = spa_pod_find_prop(param, NULL, SPA_FORMAT_VIDEO_size)) || !(sizes = prop_values(&p->value, SPA_TYPE_Rectangle, &ns))) return;
    if ((p = spa_pod_find_prop(param, NULL, SPA_FORMAT_VIDEO_framerate))) rates = prop_values(&p->value, SPA_TYPE_Fraction, &nr);
    for (uint32_t f = 0; f < nf; f++) {
        if (ms == SPA_MEDIA_SUBTYPE_raw && raw_pix_fmt(fmts[f]) == AV_PIX_FMT_NONE) continue;
        for (uint32_t s = 0; s < ns; s++) {
            if (!rates || !nr) add_mode(n, ms, fmts[f], &sizes[s], NULL);
            for (uint32_t r = 0; rates && r < nr; r++) if (rates[r].num && rates[r].denom) add_mode(n, ms, fmts[f], &sizes[s], &rates[r]);
        }
    }
}
static const struct pw_node_events node_events = { PW_VERSION_NODE_EVENTS, .param = on_node_param };

static void on_global(void *data, uint32_t id, uint32_t perm, const char *type, uint32_t ver, const struct spa_dict *props) {
    (void)perm; (void)ver;
    struct cam *c = data;
    c->n_globals++;
    const char *fn = props ? spa_dict_lookup(props, PW_KEY_FACTORY_NAME) : NULL;
    if (!strcmp(type, PW_TYPE_INTERFACE_Factory) && fn && !strcmp(fn, "client-node")) c->factory = id;
    if (strcmp(type, PW_TYPE_INTERFACE_Node) || !props || c->n_nodes >= 16) return;
    const char *cls = spa_dict_lookup(props, PW_KEY_MEDIA_CLASS), *role = spa_dict_lookup(props, PW_KEY_MEDIA_ROLE);
    if (!cls || strcmp(cls, "Video/Source") || !role || strcmp(role, "Camera")) return;
    struct node *n = &c->nodes[c->n_nodes++];
    memset(n, 0, sizeof *n);
    const char *serial = spa_dict_lookup(props, PW_KEY_OBJECT_SERIAL), *name = spa_dict_lookup(props, PW_KEY_NODE_DESCRIPTION);
    if (!name) name = spa_dict_lookup(props, PW_KEY_NODE_NAME);
    n->id = id;
    snprintf(n->serial, sizeof n->serial, "%s", serial ? serial : "");
    snprintf(n->name, sizeof n->name, "%s", name ? name : "camera");
    n->proxy = pw_registry_bind(c->reg, id, PW_TYPE_INTERFACE_Node, PW_VERSION_NODE, 0);
    pw_proxy_add_object_listener(n->proxy, &n->listener, &node_events, n);
    pw_node_enum_params((struct pw_node *)n->proxy, 0, SPA_PARAM_EnumFormat, 0, -1, NULL);
}
static void on_global_remove(void *data, uint32_t id) {
    struct cam *c = data;
    for (int i = 0; i < c->n_nodes; i++)
        if (c->nodes[i].id == id && !c->nodes[i].removed) {
            c->nodes[i].removed = 1;
            spa_hook_remove(&c->nodes[i].listener);
            pw_proxy_destroy(c->nodes[i].proxy);
        }
}
static const struct pw_registry_events reg_events = { PW_VERSION_REGISTRY_EVENTS, .global = on_global, .global_remove = on_global_remove };

static void on_done(void *data, uint32_t id, int seq) {
    struct cam *c = data;
    if (id == PW_ID_CORE && seq == c->seq) { c->synced = 1; pw_thread_loop_signal(c->loop, false); }
}
static void on_error(void *data, uint32_t id, int seq, int res, const char *msg) {
    (void)seq;
    struct cam *c = data;
    LOG("PipeWire error %d on %u: %s", res, id, msg);
    if (id == PW_ID_CORE) { c->failed = 1; c->synced = 1; pw_thread_loop_signal(c->loop, false); }
}
static const struct pw_core_events core_events = { PW_VERSION_CORE_EVENTS, .done = on_done, .error = on_error };

static void roundtrip(struct cam *c) {   /* loop locked */
    c->synced = 0;
    c->seq = pw_core_sync(c->core, PW_ID_CORE, c->seq);
    while (!c->synced) pw_thread_loop_wait(c->loop);
}

/* connect (fd: the camera remote the broker handed over; -1: the PipeWire of PIPEWIRE_REMOTE, broker only) and
 * enumerate the camera nodes with their formats */
static jlong pwOpen(JNIEnv *e, jclass k, jint fd) {
    (void)e; (void)k;
    pw_init(NULL, NULL);
    struct cam *c = calloc(1, sizeof *c);
    c->factory = SPA_ID_INVALID;
    c->loop = pw_thread_loop_new("wegc-camera", NULL);
    c->ctx = pw_context_new(pw_thread_loop_get_loop(c->loop), NULL, 0);
    pw_thread_loop_lock(c->loop);
    pw_thread_loop_start(c->loop);
    c->core = fd >= 0 ? pw_context_connect_fd(c->ctx, fd, NULL, 0) : pw_context_connect(c->ctx, NULL, 0);
    if (!c->core) { pw_thread_loop_unlock(c->loop); LOG("no PipeWire connection (%s)", strerror(errno)); return 0; }
    pw_core_add_listener(c->core, &c->core_l, &core_events, c);
    c->reg = pw_core_get_registry(c->core, PW_VERSION_REGISTRY, 0);
    pw_registry_add_listener(c->reg, &c->reg_l, &reg_events, c);
    roundtrip(c);   /* globals */
    roundtrip(c);   /* their EnumFormat params */
    LOG("%s: %d objects visible, %d camera(s)", fd >= 0 ? "camera remote" : "PipeWire", c->n_globals, c->n_nodes);
    pw_thread_loop_unlock(c->loop);
    return (jlong)(intptr_t)c;
}

/* the cameras: "id\tserial\tname\tw h num den subtype format;..." */
static jobjectArray pwNodes(JNIEnv *e, jclass k, jlong h) {
    (void)k;
    struct cam *c = (struct cam *)(intptr_t)h;
    jobjectArray out = (*e)->NewObjectArray(e, 0, (*e)->FindClass(e, "java/lang/String"), NULL);
    if (!c) return out;
    pw_thread_loop_lock(c->loop);
    roundtrip(c);
    int n = 0;
    for (int i = 0; i < c->n_nodes; i++) if (!c->nodes[i].removed) n++;
    out = (*e)->NewObjectArray(e, n, (*e)->FindClass(e, "java/lang/String"), NULL);
    for (int i = 0, j = 0; i < c->n_nodes; i++) {
        struct node *nd = &c->nodes[i];
        if (nd->removed) continue;
        char s[4096]; int l = snprintf(s, sizeof s, "%u\t%s\t%s\t", nd->id, nd->serial, nd->name);
        for (int m = 0; m < nd->n_modes && l < (int)sizeof s - 64; m++)
            l += snprintf(s + l, sizeof s - l, "%d %d %d %d %u %u;", nd->modes[m].w, nd->modes[m].h, nd->modes[m].num, nd->modes[m].den, nd->modes[m].subtype, nd->modes[m].format);
        (*e)->SetObjectArrayElement(e, out, j++, (*e)->NewStringUTF(e, s));
    }
    pw_thread_loop_unlock(c->loop);
    return out;
}

/* broker: a new connection whose permissions the broker sets, as the session manager does for a camera portal
 * client (the broker's own connection has the manager permission on clients): nothing but the core, the camera node
 * and the client-node factory (for the app's stream). The session manager (WirePlumber) gives every new client its
 * default permissions shortly after it connects and again when its properties change (the app's hello); the broker
 * marks the client access "restricted", waits for the defaults (300 ms, then until its permission list is not empty),
 * then sets its own and checks what the connection sees before it hands its socket to the app. */
static int count_globals, n_perms;
static void count_global(void *data, uint32_t id, uint32_t perm, const char *type, uint32_t ver, const struct spa_dict *props) {
    (void)data; (void)id; (void)perm; (void)type; (void)ver; (void)props;
    count_globals++;
}
static const struct pw_registry_events count_events = { PW_VERSION_REGISTRY_EVENTS, .global = count_global };
static void on_permissions(void *data, uint32_t index, uint32_t n, const struct pw_permission *p) {
    (void)data; (void)index; (void)p;
    n_perms += n;
}
static const struct pw_client_events client_events = { PW_VERSION_CLIENT_EVENTS, .permissions = on_permissions };

static int visible(struct cam *c) {   /* c->loop locked */
    count_globals = 0;
    struct pw_registry *reg = pw_core_get_registry(c->core, PW_VERSION_REGISTRY, 0);
    struct spa_hook rl; spa_zero(rl);
    pw_registry_add_listener(reg, &rl, &count_events, NULL);
    roundtrip(c);
    spa_hook_remove(&rl);
    pw_proxy_destroy((struct pw_proxy *)reg);
    return count_globals;
}

static jint pwRemote(JNIEnv *e, jclass k, jlong h, jint node) {
    (void)e; (void)k;
    struct cam *m = (struct cam *)(intptr_t)h;
    struct cam c = {0};
    if (!m) return -1;
    c.loop = pw_thread_loop_new("wegc-camera-remote", NULL);
    c.ctx = pw_context_new(pw_thread_loop_get_loop(c.loop), NULL, 0);
    pw_thread_loop_lock(c.loop);
    pw_thread_loop_start(c.loop);
    int fd = -1, seen = -1, tries = 0;
    uint32_t cid = SPA_ID_INVALID;
    c.core = pw_context_connect(c.ctx, pw_properties_new(PW_KEY_APP_NAME, "wegc camera remote", NULL), 0);
    if (c.core) {
        pw_core_add_listener(c.core, &c.core_l, &core_events, &c);
        roundtrip(&c);
        cid = pw_proxy_get_bound_id((struct pw_proxy *)pw_core_get_client(c.core));
    }
    pw_thread_loop_unlock(c.loop);
    if (cid != SPA_ID_INVALID) {
        struct pw_permission perms[4]; int np = 0;
        perms[np++] = PW_PERMISSION_INIT(PW_ID_ANY, 0);
        perms[np++] = PW_PERMISSION_INIT(PW_ID_CORE, PW_PERM_R | PW_PERM_X);
        perms[np++] = PW_PERMISSION_INIT((uint32_t)node, PW_PERM_R | PW_PERM_X);
        if (m->factory != SPA_ID_INVALID) perms[np++] = PW_PERMISSION_INIT(m->factory, PW_PERM_R | PW_PERM_X);
        pw_thread_loop_lock(m->loop);
        roundtrip(m);   /* the registry knows the new client */
        struct pw_proxy *cl = pw_registry_bind(m->reg, cid, PW_TYPE_INTERFACE_Client, PW_VERSION_CLIENT, 0);
        struct spa_hook cll; spa_zero(cll);
        pw_proxy_add_object_listener(cl, &cll, &client_events, NULL);
        /* access "restricted" (module-access' value for clients whose permissions the session manager does not
         * widen): without it WirePlumber grants everything again when the app's connection says hello */
        struct spa_dict_item it[] = { SPA_DICT_ITEM_INIT(PW_KEY_ACCESS, "restricted") };
        struct spa_dict d = SPA_DICT_INIT(it, 1);
        pw_client_update_properties((struct pw_client *)cl, &d);
        roundtrip(m);
        /* WirePlumber answers the property change with its permissions for a restricted client; ours come after */
        pw_thread_loop_unlock(m->loop); usleep(300000); pw_thread_loop_lock(m->loop);
        for (int i = 0; i < 40; i++) {   /* up to 2 s for the session manager's defaults (none: go on) */
            n_perms = 0;
            pw_client_get_permissions((struct pw_client *)cl, 0, UINT32_MAX);
            roundtrip(m);
            if (n_perms > 0) break;
            pw_thread_loop_unlock(m->loop); usleep(50000); pw_thread_loop_lock(m->loop);
        }
        for (tries = 1; tries <= 5; tries++) {
            pw_client_update_permissions((struct pw_client *)cl, np, perms);
            roundtrip(m);
            pw_thread_loop_lock(c.loop);
            seen = visible(&c);
            pw_thread_loop_unlock(c.loop);
            if (seen <= np) break;
            pw_thread_loop_unlock(m->loop); usleep(50000); pw_thread_loop_lock(m->loop);
        }
        spa_hook_remove(&cll);
        pw_proxy_destroy(cl);
        pw_thread_loop_unlock(m->loop);
        pw_thread_loop_lock(c.loop);
        if (!c.failed && seen <= np) fd = pw_core_steal_fd(c.core);
        pw_thread_loop_unlock(c.loop);
    }
    pw_thread_loop_lock(c.loop);
    if (c.core) pw_core_disconnect(c.core);
    pw_thread_loop_unlock(c.loop);
    pw_thread_loop_stop(c.loop);
    pw_context_destroy(c.ctx);
    pw_thread_loop_destroy(c.loop);
    LOG("camera remote for node %d: client %u, %d objects visible to it after %d permission update(s), fd %d", node, cid, seen, tries, fd);
    return fd;
}

/* ---- app side: the stream */

static void on_param_changed(void *data, uint32_t id, const struct spa_pod *param) {
    struct cam *c = data;
    uint32_t mt, ms;
    if (id != SPA_PARAM_Format || !param || spa_format_parse(param, &mt, &ms) < 0) return;
    c->subtype = ms;
    if (ms == SPA_MEDIA_SUBTYPE_raw) {
        struct spa_video_info_raw i;
        if (spa_format_video_raw_parse(param, &i) < 0) return;
        c->pix = raw_pix_fmt(i.format); c->w = i.size.width; c->h = i.size.height;
    } else if (ms == SPA_MEDIA_SUBTYPE_mjpg) {
        struct spa_video_info_mjpg i;
        if (spa_format_video_mjpg_parse(param, &i) < 0) return;
        c->w = i.size.width; c->h = i.size.height;
        if (!c->dec) {
            c->dec = avcodec_alloc_context3(avcodec_find_decoder(AV_CODEC_ID_MJPEG));
            avcodec_open2(c->dec, c->dec->codec, NULL);
            c->decoded = av_frame_alloc(); c->pkt = av_packet_alloc();
        }
    }
    LOG("stream format %ux%u subtype %u", c->w, c->h, ms);
    /* buffers this process can map: memfd or DMA-BUF (a V4L2 camera exports them only then) */
    uint8_t b[256];
    struct spa_pod_builder pb = SPA_POD_BUILDER_INIT(b, sizeof b);
    const struct spa_pod *params[1] = { spa_pod_builder_add_object(&pb, SPA_TYPE_OBJECT_ParamBuffers, SPA_PARAM_Buffers,
        SPA_PARAM_BUFFERS_dataType, SPA_POD_CHOICE_FLAGS_Int((1 << SPA_DATA_MemFd) | (1 << SPA_DATA_DmaBuf) | (1 << SPA_DATA_MemPtr))) };
    pw_stream_update_params(c->stream, params, 1);
}

static AVFrame *buffer_frame(struct cam *c, struct spa_buffer *buf, AVFrame *raw) {
    struct spa_data *d = &buf->datas[0];
    if (!d->data || !d->chunk || !d->chunk->size) return NULL;
    uint8_t *p = (uint8_t *)d->data + d->chunk->offset;
    if (c->subtype == SPA_MEDIA_SUBTYPE_mjpg) {
        if (!c->dec || av_new_packet(c->pkt, d->chunk->size) < 0) return NULL;
        memcpy(c->pkt->data, p, d->chunk->size);
        int r = avcodec_send_packet(c->dec, c->pkt);
        av_packet_unref(c->pkt);
        return r < 0 || avcodec_receive_frame(c->dec, c->decoded) < 0 ? NULL : c->decoded;
    }
    if (c->pix == AV_PIX_FMT_NONE) return NULL;
    raw->format = c->pix; raw->width = c->w; raw->height = c->h;
    int ls[4];
    if (av_image_fill_linesizes(ls, c->pix, c->w) < 0) return NULL;
    if (d->chunk->stride > 0) { int sc = d->chunk->stride / (ls[0] > 0 ? ls[0] : 1); for (int i = 0; i < 4; i++) ls[i] = i ? ls[i] * sc : d->chunk->stride; }
    if (av_image_fill_pointers(raw->data, c->pix, c->h, p, ls) < 0) return NULL;
    memcpy(raw->linesize, ls, sizeof ls);
    return raw;
}

static void on_process(void *data) {
    struct cam *c = data;
    struct pw_buffer *b = pw_stream_dequeue_buffer(c->stream);
    if (!b) return;
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);   /* SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN: time of arrival */
    jlong ts = now.tv_sec * 1000000000LL + now.tv_nsec;
    AVFrame raw = {0};
    AVFrame *f = buffer_frame(c, b->buffer, &raw);
    if (f && c->listener) {
        JNIEnv *e = env_attached();
        c->cur = f;
        (*e)->CallVoidMethod(e, c->listener, c->on_frame, ts);
        if ((*e)->ExceptionCheck(e)) (*e)->ExceptionDescribe(e);
        c->cur = NULL;
    }
    pw_stream_queue_buffer(c->stream, b);
}
static void on_state(void *data, enum pw_stream_state old, enum pw_stream_state st, const char *err) {
    (void)data;
    LOG("stream %s -> %s%s%s", pw_stream_state_as_string(old), pw_stream_state_as_string(st), err ? ": " : "", err ? err : "");
}
static const struct pw_stream_events stream_events = { PW_VERSION_STREAM_EVENTS, .state_changed = on_state,
    .param_changed = on_param_changed, .process = on_process };

static jboolean pwStart(JNIEnv *e, jclass k, jlong h, jint node, jint w, jint hh, jint num, jint den, jint sub, jint fmt, jobject listener) {
    (void)k;
    struct cam *c = (struct cam *)(intptr_t)h;
    if (!c || node < 0 || node >= c->n_nodes) return JNI_FALSE;
    pw_thread_loop_lock(c->loop);
    if (c->stream) { pw_thread_loop_unlock(c->loop); return JNI_TRUE; }
    if (c->listener) (*e)->DeleteGlobalRef(e, c->listener);
    c->listener = (*e)->NewGlobalRef(e, listener);
    c->on_frame = (*e)->GetMethodID(e, (*e)->GetObjectClass(e, listener), "onFrame", "(J)V");
    struct pw_properties *pr = pw_properties_new(PW_KEY_MEDIA_TYPE, "Video", PW_KEY_MEDIA_CATEGORY, "Capture",
        PW_KEY_MEDIA_ROLE, "Camera", PW_KEY_TARGET_OBJECT, c->nodes[node].serial, NULL);
    c->stream = pw_stream_new(c->core, "wegc-camera", pr);
    pw_stream_add_listener(c->stream, &c->stream_l, &stream_events, c);
    uint8_t buf[1024];
    struct spa_pod_builder b = SPA_POD_BUILDER_INIT(buf, sizeof buf);
    struct spa_pod_frame f;
    spa_pod_builder_push_object(&b, &f, SPA_TYPE_OBJECT_Format, SPA_PARAM_EnumFormat);
    spa_pod_builder_add(&b, SPA_FORMAT_mediaType, SPA_POD_Id(SPA_MEDIA_TYPE_video), SPA_FORMAT_mediaSubtype, SPA_POD_Id((uint32_t)sub), 0);
    if ((uint32_t)sub == SPA_MEDIA_SUBTYPE_raw) spa_pod_builder_add(&b, SPA_FORMAT_VIDEO_format, SPA_POD_Id((uint32_t)fmt), 0);
    spa_pod_builder_add(&b, SPA_FORMAT_VIDEO_size, SPA_POD_Rectangle(&SPA_RECTANGLE(w, hh)), 0);
    if (num) spa_pod_builder_add(&b, SPA_FORMAT_VIDEO_framerate, SPA_POD_Fraction(&SPA_FRACTION(num, den)), 0);
    const struct spa_pod *params[1] = { spa_pod_builder_pop(&b, &f) };
    int r = pw_stream_connect(c->stream, PW_DIRECTION_INPUT, PW_ID_ANY, PW_STREAM_FLAG_AUTOCONNECT | PW_STREAM_FLAG_MAP_BUFFERS, params, 1);
    LOG("connect %s %dx%d %d/%d: %d", c->nodes[node].serial, w, hh, num, den, r);
    pw_thread_loop_unlock(c->loop);
    return r >= 0;
}
static void pwStop(JNIEnv *e, jclass k, jlong h) {
    (void)e; (void)k;
    struct cam *c = (struct cam *)(intptr_t)h;
    if (!c) return;
    pw_thread_loop_lock(c->loop);
    if (c->stream) { pw_stream_destroy(c->stream); c->stream = NULL; }
    pw_thread_loop_unlock(c->loop);
}
static void pwClose(JNIEnv *e, jclass k, jlong h) {
    struct cam *c = (struct cam *)(intptr_t)h;
    if (!c) return;
    pwStop(e, k, h);
    pw_thread_loop_lock(c->loop);
    pw_core_disconnect(c->core);
    pw_thread_loop_unlock(c->loop);
    pw_thread_loop_stop(c->loop);
    pw_context_destroy(c->ctx);
    pw_thread_loop_destroy(c->loop);
    if (c->listener) (*e)->DeleteGlobalRef(e, c->listener);
    if (c->dec) { avcodec_free_context(&c->dec); av_frame_free(&c->decoded); av_packet_free(&c->pkt); }
    if (c->sws) sws_freeContext(c->sws);
    free(c);
}

/* the current frame scaled into dst (pix fmt, w x h) */
static int scale_to(struct cam *c, enum AVPixelFormat pix, int w, int h, uint8_t *const dst[4], const int ls[4]) {
    AVFrame *f = c->cur;
    int key[5] = {f->format, f->width, f->height, w * 65536 + h, pix};
    if (!c->sws || memcmp(key, c->sws_key, sizeof key)) {
        if (c->sws) sws_freeContext(c->sws);
        c->sws = sws_getContext(f->width, f->height, f->format, w, h, pix, SWS_BILINEAR, NULL, NULL, NULL);
        memcpy(c->sws_key, key, sizeof key);
    }
    if (!c->sws) return -1;
    sws_scale(c->sws, (const uint8_t *const *)f->data, f->linesize, 0, f->height, dst, ls);
    return 0;
}

/* JPEG of the current frame (FFmpeg's MJPEG encoder, full-range 4:2:0); quality 1..100 -> qscale 31..2 */
static AVPacket *encode_jpeg(struct cam *c, int w, int h, int quality) {
    const AVCodec *codec = avcodec_find_encoder(AV_CODEC_ID_MJPEG);
    AVCodecContext *x = avcodec_alloc_context3(codec);
    x->width = w; x->height = h; x->pix_fmt = AV_PIX_FMT_YUVJ420P; x->time_base = (AVRational){1, 30};
    x->color_range = AVCOL_RANGE_JPEG; x->flags |= AV_CODEC_FLAG_QSCALE;
    int q = 2 + (100 - (quality < 1 ? 1 : quality > 100 ? 100 : quality)) * 29 / 99;
    x->global_quality = FF_QP2LAMBDA * q;
    AVPacket *pkt = NULL;
    if (avcodec_open2(x, codec, NULL) == 0) {
        AVFrame *f = av_frame_alloc();
        f->format = x->pix_fmt; f->width = w; f->height = h; f->quality = x->global_quality;
        av_frame_get_buffer(f, 32);
        if (scale_to(c, AV_PIX_FMT_YUVJ420P, w, h, f->data, f->linesize) == 0 && avcodec_send_frame(x, f) == 0) {
            pkt = av_packet_alloc();
            avcodec_send_frame(x, NULL);
            if (avcodec_receive_packet(x, pkt) != 0) av_packet_free(&pkt);
        }
        av_frame_free(&f);
    }
    avcodec_free_context(&x);
    return pkt;
}

struct jpeg_blob { uint16_t jpeg_blob_id; uint32_t jpeg_size; };   /* camera3_jpeg_blob_v2 */

/* during onFrame: the current frame into one Surface of the request, as the HAL fills a stream buffer:
 * dequeueBuffer, write, timestamp, queueBuffer. The buffer memory: the host BufferQueue (layoutlib's hostgraphics,
 * frameworks-base-0008) has one RGBA GraphicBuffer of the default size whose pixels are ANativeWindowBuffer.reserved[0]
 * (no gralloc mapping on the host). BLOB: JPEG with the camera3 blob trailer at the end of a square RGBA buffer of
 * jpegBufferSize (ImageReader reads it as width * height * 4 bytes, usingRGBAOverride); RGBA/RGBX/BGRA: scaled. Returns 0,
 * or <0 (format not built, no buffer: the frame's buffer is lost for this target) */
static jint pwDeliver(JNIEnv *e, jclass k, jlong h, jobject surface, jint quality, jint jpegBufferSize, jlong ts) {
    (void)k;
    struct cam *c = (struct cam *)(intptr_t)h;
    ANativeWindow *w = anw_of(e, surface);
    if (!c || !c->cur || !w) { anw_put(w); return -EINVAL; }
    int fmt = surface_format(w), r = -ENOTSUP;
    ANativeWindowBuffer *b = NULL;
    int fence = -1;
    if (fmt != HAL_PIXEL_FORMAT_BLOB && fmt != HAL_PIXEL_FORMAT_RGBA_8888 && fmt != HAL_PIXEL_FORMAT_RGBX_8888 && fmt != HAL_PIXEL_FORMAT_BGRA_8888) goto out;
    int jw = 0, jh = 0;   /* a JPEG has the stream size: the consumer's default size */
    w->query(w, NATIVE_WINDOW_DEFAULT_WIDTH, &jw);
    w->query(w, NATIVE_WINDOW_DEFAULT_HEIGHT, &jh);
    if (fmt == HAL_PIXEL_FORMAT_BLOB) {   /* RGBA override as Camera3OutputStream: a square RGBA buffer of jpegBufferSize */
        int side = 1;
        while ((int64_t)side * side * 4 < jpegBufferSize) side++;
        native_window_set_buffers_dimensions(w, side, side);
    }
    w->perform(w, NATIVE_WINDOW_SET_DEQUEUE_TIMEOUT, (int64_t)200000000);   /* a consumer holding every buffer: drop */
    if ((r = w->dequeueBuffer(w, &b, &fence)) != 0 || !b || !b->reserved[0]) { r = r ? r : -ENOMEM; goto out; }
    if (fence >= 0) close(fence);
    uint8_t *px = b->reserved[0];
    int stride = b->width;   /* the host GraphicBuffer: w * h pixels (getStride() == width; its stride field stays unset) */
    size_t bytes = (size_t)stride * b->height * 4;
    if (fmt == HAL_PIXEL_FORMAT_BLOB) {
        AVPacket *p = encode_jpeg(c, jw, jh, quality);
        if (p && p->size + sizeof(struct jpeg_blob) <= bytes) {
            memcpy(px, p->data, p->size);
            struct jpeg_blob t = {0x00FF, (uint32_t)p->size};
            memcpy(px + bytes - sizeof t, &t, sizeof t);
            r = 0;
        } else r = -ENOSPC;
        if (p) av_packet_free(&p);
    } else {
        enum AVPixelFormat pix = fmt == HAL_PIXEL_FORMAT_BGRA_8888 ? AV_PIX_FMT_BGRA : fmt == HAL_PIXEL_FORMAT_RGBX_8888 ? AV_PIX_FMT_RGB0 : AV_PIX_FMT_RGBA;
        uint8_t *dst[4] = {px}; int ls[4] = {stride * 4};
        r = scale_to(c, pix, b->width, b->height, dst, ls);
    }
    if (r == 0) {
        native_window_set_buffers_timestamp(w, ts);
        r = w->queueBuffer(w, b, -1);
    } else if (w->cancelBuffer) w->cancelBuffer(w, b, -1);
out:
    anw_put(w);
    if (r) LOG("deliver to surface format %#x: %d", fmt, r);
    return r;
}

/* the current frame as RGBA (w x h) into a direct buffer: the GL path of the provider (SurfaceView) */
static jint pwFrameRgba(JNIEnv *e, jclass k, jlong h, jobject buf, jint w, jint hh) {
    (void)k;
    struct cam *c = (struct cam *)(intptr_t)h;
    uint8_t *dst = (*e)->GetDirectBufferAddress(e, buf);
    if (!c || !c->cur || !dst || (*e)->GetDirectBufferCapacity(e, buf) < (jlong)w * hh * 4) return -EINVAL;
    uint8_t *d[4] = {dst}; int ls[4] = {w * 4};
    return scale_to(c, AV_PIX_FMT_RGBA, w, hh, d, ls);
}

#define HWUI_HOST_PERFORM_GET_EGL_WINDOW 0x57430001   /* frameworks/base hwui platform/host HostEgl.h (frameworks-base-0003) */
/* a Surface with a native EGL window (SurfaceView on the GPU path): the provider draws it with GL */
static jboolean pwIsEglWindow(JNIEnv *e, jclass k, jobject surface) {
    (void)k;
    ANativeWindow *w = anw_of(e, surface);
    void *out = NULL;
    jboolean r = w && w->perform && w->perform(w, HWUI_HOST_PERFORM_GET_EGL_WINDOW, &out) == 0 && out != NULL;
    anw_put(w);
    return r;
}

static const JNINativeMethod cam_methods[] = {
    {"nOpen", "(I)J", (void *)pwOpen}, {"nNodes", "(J)[Ljava/lang/String;", (void *)pwNodes},
    {"nRemote", "(JI)I", (void *)pwRemote},
    {"nStart", "(JIIIIIIILjava/lang/Object;)Z", (void *)pwStart}, {"nStop", "(J)V", (void *)pwStop},
    {"nClose", "(J)V", (void *)pwClose}, {"nDeliver", "(JLandroid/view/Surface;IIJ)I", (void *)pwDeliver},
    {"nFrameRgba", "(JLjava/nio/ByteBuffer;II)I", (void *)pwFrameRgba}, {"nIsEglWindow", "(Landroid/view/Surface;)Z", (void *)pwIsEglWindow},
};

/* camera2 natives of the unchanged framework classes, registered when the camera service is first looked up */
static jint nRegisterCamera2(JNIEnv *e, jclass k) {
    (void)k;
    if ((*e)->RegisterNatives(e, (*e)->FindClass(e, "android/hardware/camera2/impl/CameraMetadataNative"), md_methods, sizeof md_methods / sizeof md_methods[0])) return -1;
    if ((*e)->RegisterNatives(e, (*e)->FindClass(e, "android/hardware/camera2/impl/CameraDeviceImpl"), fmq_methods, 3)) return -2;
    if ((*e)->RegisterNatives(e, (*e)->FindClass(e, "android/hardware/camera2/utils/SurfaceUtils"), su_methods, 5)) return -3;
    return 0;
}

/* ================================================================ 4. MediaRecorder: H.264 into a container on a fd */

struct enc {   /* one thread feeds video, one audio; the muxer is shared (lock) */
    int fd; AVFormatContext *fmt; AVIOContext *io; pthread_mutex_t lock;
    AVCodecContext *x; AVStream *st;   /* video, or NULL */
    struct SwsContext *sws; AVFrame *f; AVPacket *pkt; long frames; int64_t last_pts;
    AVCodecContext *ax; AVStream *ast; AVFrame *af; AVPacket *apkt; int fill; int64_t samples, apts0;   /* audio, or NULL */
};
static int io_write(void *o, const uint8_t *buf, int n) {
    struct enc *s = o; int done = 0;
    while (done < n) { ssize_t w = write(s->fd, buf + done, n - done); if (w <= 0) return AVERROR(errno); done += w; }
    return n;
}
static int64_t io_seek(void *o, int64_t off, int whence) {
    struct enc *s = o;
    if (whence == AVSEEK_SIZE) { struct stat st; return fstat(s->fd, &st) ? -1 : st.st_size; }
    return lseek(s->fd, off, whence & ~AVSEEK_FORCE);
}
static int drain(struct enc *s, AVCodecContext *x, AVStream *st, AVPacket *pkt) {
    int r;
    while ((r = avcodec_receive_packet(x, pkt)) == 0) {
        av_packet_rescale_ts(pkt, x->time_base, st->time_base);
        pkt->stream_index = st->index;
        pthread_mutex_lock(&s->lock);
        int w = av_interleaved_write_frame(s->fmt, pkt);
        pthread_mutex_unlock(&s->lock);
        if (w < 0) return -1;
    }
    return r == AVERROR(EAGAIN) || r == AVERROR_EOF ? 0 : r;
}
static void enc_free(struct enc *s) {
    if (s->f) av_frame_free(&s->f);
    if (s->af) av_frame_free(&s->af);
    av_packet_free(&s->pkt); av_packet_free(&s->apkt);
    if (s->x) avcodec_free_context(&s->x);
    if (s->ax) avcodec_free_context(&s->ax);
    if (s->io) { av_freep(&s->io->buffer); avio_context_free(&s->io); }
    if (s->fmt) avformat_free_context(s->fmt);
    if (s->sws) sws_freeContext(s->sws);
    pthread_mutex_destroy(&s->lock);
    close(s->fd);
    free(s);
}
static int open_video(struct enc *s, int w, int h, int fps, int bitrate) {
    const AVCodec *codec = avcodec_find_encoder_by_name("libx264");
    if (!codec) codec = avcodec_find_encoder_by_name("libopenh264");
    if (!codec) codec = avcodec_find_encoder(AV_CODEC_ID_H264);
    if (!codec) { LOG("no H.264 encoder"); return -1; }
    s->x = avcodec_alloc_context3(codec);
    s->x->width = w; s->x->height = h; s->x->pix_fmt = AV_PIX_FMT_YUV420P;
    s->x->time_base = (AVRational){1, 1000000};   /* microseconds: the camera's buffer timestamps */
    s->x->framerate = (AVRational){fps > 0 ? fps : 30, 1};
    s->x->bit_rate = bitrate > 0 ? bitrate : 2000000;
    s->x->gop_size = (fps > 0 ? fps : 30);   /* I-frame interval 1 s (MediaRecorder default) */
    s->x->max_b_frames = 0;
    if (s->fmt->oformat->flags & AVFMT_GLOBALHEADER) s->x->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;
    if (!strcmp(codec->name, "libx264")) { av_opt_set(s->x->priv_data, "preset", "veryfast", 0); av_opt_set(s->x->priv_data, "profile", "baseline", 0); }
    if (avcodec_open2(s->x, codec, NULL) < 0) { LOG("cannot open %s", codec->name); return -1; }
    s->st = avformat_new_stream(s->fmt, NULL);
    avcodec_parameters_from_context(s->st->codecpar, s->x);
    s->st->time_base = s->x->time_base;
    s->f = av_frame_alloc(); s->f->format = AV_PIX_FMT_YUV420P; s->f->width = w; s->f->height = h; av_frame_get_buffer(s->f, 32);
    LOG("recorder: %s %dx%d %d fps %d bit/s", codec->name, w, h, fps, (int)s->x->bit_rate);
    return 0;
}
/* codec: MediaRecorder.AudioEncoder (1 AMR_NB, 2 AMR_WB, 7 OPUS; 3..5 AAC); AMR without an encoder here: AAC where the container takes it */
static int open_audio(struct enc *s, int acodec, int rate, int channels, int bitrate, const char *mux) {
    const AVCodec *codec = acodec == 1 ? avcodec_find_encoder(AV_CODEC_ID_AMR_NB) : acodec == 2 ? avcodec_find_encoder(AV_CODEC_ID_AMR_WB)
        : acodec == 7 ? avcodec_find_encoder_by_name("libopus") : NULL;
    if (!codec && (acodec == 7 || !strcmp(mux, "amr"))) { LOG("no audio encoder %d", acodec); return -1; }
    if (!codec) codec = avcodec_find_encoder(AV_CODEC_ID_AAC);
    if (!codec) { LOG("no AAC encoder"); return -1; }
    s->ax = avcodec_alloc_context3(codec);
    s->ax->sample_rate = rate;
    av_channel_layout_default(&s->ax->ch_layout, channels);
    s->ax->sample_fmt = codec->id == AV_CODEC_ID_AAC ? AV_SAMPLE_FMT_FLTP : AV_SAMPLE_FMT_S16;
    s->ax->bit_rate = bitrate > 0 ? bitrate : codec->id == AV_CODEC_ID_AMR_NB ? 12200 : 64000 * channels;
    s->ax->time_base = (AVRational){1, rate};
    if (s->fmt->oformat->flags & AVFMT_GLOBALHEADER) s->ax->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;
    if (avcodec_open2(s->ax, codec, NULL) < 0) { LOG("cannot open %s at %d Hz", codec->name, rate); return -1; }
    s->ast = avformat_new_stream(s->fmt, NULL);
    avcodec_parameters_from_context(s->ast->codecpar, s->ax);
    s->ast->time_base = s->ax->time_base;
    s->af = av_frame_alloc(); s->af->format = s->ax->sample_fmt; s->af->nb_samples = s->ax->frame_size > 0 ? s->ax->frame_size : 1024;
    s->af->sample_rate = rate; av_channel_layout_copy(&s->af->ch_layout, &s->ax->ch_layout);
    av_frame_get_buffer(s->af, 0);
    s->apts0 = -1;
    LOG("recorder: %s %d Hz %d channel(s) %d bit/s", codec->name, rate, channels, (int)s->ax->bit_rate);
    return 0;
}

/* container: MediaRecorder.OutputFormat; w 0: no video; rate 0: no audio; bit rates in bit/s */
static jlong encOpen(JNIEnv *e, jclass k, jint fd, jint container, jint w, jint h, jint fps, jint bitrate, jint acodec, jint rate, jint channels, jint abitrate) {
    (void)e; (void)k;
    const char *mux = container == 1 ? "3gp" : container == 3 || container == 4 ? "amr" : container == 6 ? "adts" : container == 8 ? "mpegts" : container == 11 ? "ogg" : "mp4";
    struct enc *s = calloc(1, sizeof *s);
    s->fd = dup(fd);
    pthread_mutex_init(&s->lock, NULL);
    s->pkt = av_packet_alloc(); s->apkt = av_packet_alloc();
    s->last_pts = -1;
    avformat_alloc_output_context2(&s->fmt, NULL, mux, NULL);
    s->io = avio_alloc_context(av_malloc(65536), 65536, 1, s, NULL, io_write, io_seek);
    s->fmt->pb = s->io;
    if ((w > 0 && open_video(s, w, h, fps, bitrate) < 0) || (rate > 0 && open_audio(s, acodec, rate, channels, abitrate, mux) < 0)
        || avformat_write_header(s->fmt, NULL) < 0) { LOG("cannot record into %s", mux); enc_free(s); return 0; }
    return (jlong)(intptr_t)s;
}
/* one RGBA frame (Image plane of the recorder's input surface); pts in microseconds since the first frame */
static jint encFrame(JNIEnv *e, jclass k, jlong h, jobject buf, jint stride, jint w, jint hh, jlong pts) {
    (void)k;
    struct enc *s = (struct enc *)(intptr_t)h;
    const uint8_t *src = (*e)->GetDirectBufferAddress(e, buf);
    if (!s || !src || pts <= s->last_pts) return -1;
    s->sws = sws_getCachedContext(s->sws, w, hh, AV_PIX_FMT_RGBA, s->x->width, s->x->height, AV_PIX_FMT_YUV420P, SWS_BILINEAR, NULL, NULL, NULL);
    av_frame_make_writable(s->f);
    sws_scale(s->sws, (const uint8_t *const[]){src}, (const int[]){stride}, 0, hh, s->f->data, s->f->linesize);
    s->f->pts = pts; s->last_pts = pts;
    if (avcodec_send_frame(s->x, s->f) < 0 || drain(s, s->x, s->st, s->pkt) < 0) return -1;
    s->frames++;
    return 0;
}
static int audio_frame(struct enc *s) {
    int n = s->fill;
    if (!n) return 0;
    int full = s->af->nb_samples;
    s->af->nb_samples = n;
    s->af->pts = s->samples;
    s->samples += n; s->fill = 0;
    int r = avcodec_send_frame(s->ax, s->af) < 0 || drain(s, s->ax, s->ast, s->apkt) < 0 ? -1 : 0;
    s->af->nb_samples = full;
    return r;
}
/* PCM 16 bit interleaved, n bytes; pts in microseconds of the first sample ever (then counted); returns the peak (getMaxAmplitude) */
static jint encAudio(JNIEnv *e, jclass k, jlong h, jbyteArray pcm, jint n, jlong pts) {
    (void)k;
    struct enc *s = (struct enc *)(intptr_t)h;
    int ch = s->ax->ch_layout.nb_channels, peak = 0;
    if (s->apts0 < 0) { s->apts0 = pts > 0 ? pts : 0; s->samples = av_rescale(s->apts0, s->ax->sample_rate, 1000000); }
    jbyte *b = (*e)->GetByteArrayElements(e, pcm, NULL);
    const int16_t *p = (const int16_t *)b;
    for (int i = 0; i < n / 2 / ch; i++) {
        if (!s->fill) av_frame_make_writable(s->af);
        for (int c = 0; c < ch; c++) {
            int v = p[i * ch + c];
            if (abs(v) > peak) peak = abs(v);
            if (s->af->format == AV_SAMPLE_FMT_FLTP) ((float *)s->af->data[c])[s->fill] = v / 32768.f;
            else ((int16_t *)s->af->data[0])[s->fill * ch + c] = v;
        }
        if (++s->fill == s->af->nb_samples && audio_frame(s) < 0) { peak = -1; break; }
    }
    (*e)->ReleaseByteArrayElements(e, pcm, b, JNI_ABORT);
    return peak;
}
/* frames of video, else of audio in samples */
static jlong encClose(JNIEnv *e, jclass k, jlong h) {
    (void)e; (void)k;
    struct enc *s = (struct enc *)(intptr_t)h;
    if (!s) return 0;
    if (s->ax) { audio_frame(s); avcodec_send_frame(s->ax, NULL); drain(s, s->ax, s->ast, s->apkt); }
    if (s->x) { avcodec_send_frame(s->x, NULL); drain(s, s->x, s->st, s->pkt); }
    av_write_trailer(s->fmt);
    avio_flush(s->io);
    long n = s->x ? s->frames : (long)s->samples;
    enc_free(s);
    return n;
}
static const JNINativeMethod enc_methods[] = {
    {"nEncOpen", "(IIIIIIIIII)J", (void *)encOpen}, {"nEncFrame", "(JLjava/nio/ByteBuffer;IIIJ)I", (void *)encFrame},
    {"nEncAudio", "(J[BIJ)I", (void *)encAudio}, {"nEncClose", "(J)J", (void *)encClose},
};

/* MediaRecorder natives -> probe.Recorder.call(recorder, op, int a, int b, long l, Object o) */
static jclass rec_cls;
static jmethodID rec_call;
static jobject rcall(JNIEnv *e, jobject t, const char *op, jint a, jint b, jlong l, jobject o) {
    return (*e)->CallStaticObjectMethod(e, rec_cls, rec_call, t, (*e)->NewStringUTF(e, op), a, b, l, o);
}
static jint rint_(JNIEnv *e, jobject r) {
    if ((*e)->ExceptionCheck(e) || !r) return 0;
    return (*e)->CallIntMethod(e, r, (*e)->GetMethodID(e, (*e)->FindClass(e, "java/lang/Integer"), "intValue", "()I"));
}
#define R_V(n) static void r_##n(JNIEnv *e, jobject t) { rcall(e, t, #n, 0, 0, 0, NULL); }
#define R_VI(n) static void r_##n(JNIEnv *e, jobject t, jint a) { rcall(e, t, #n, a, 0, 0, NULL); }
#define R_VZ(n) static void r_##n(JNIEnv *e, jobject t, jboolean a) { rcall(e, t, #n, a, 0, 0, NULL); }
#define R_VO(n) static void r_##n(JNIEnv *e, jobject t, jobject o) { rcall(e, t, #n, 0, 0, 0, o); }
#define R_II(n) static jint r_##n(JNIEnv *e, jobject t, jint a) { return rint_(e, rcall(e, t, #n, a, 0, 0, NULL)); }
#define R_I(n) static jint r_##n(JNIEnv *e, jobject t) { return rint_(e, rcall(e, t, #n, 0, 0, 0, NULL)); }
R_VO(setCamera) R_VO(native_setInputSurface) R_VI(setAudioSource) R_VZ(setPrivacySensitive) R_VI(setVideoSource)
R_VI(setOutputFormat) R_VI(setVideoFrameRate) R_VI(setMaxDuration) R_VI(setAudioEncoder) R_VI(setVideoEncoder)
R_VO(_setOutputFile) R_VO(_setNextOutputFile) R_V(_prepare) R_V(start) R_V(stop) R_V(pause) R_V(resume) R_V(native_reset)
R_I(getMaxAmplitude) R_VZ(native_enableDeviceCallback) R_II(native_setPreferredMicrophoneDirection) R_I(native_getPortId)
R_V(release) R_V(native_finalize) R_VO(setParameter)
static jobject r_getSurface(JNIEnv *e, jobject t) { return rcall(e, t, "getSurface", 0, 0, 0, NULL); }
static jboolean r_isPrivacySensitive(JNIEnv *e, jobject t) { return rint_(e, rcall(e, t, "isPrivacySensitive", 0, 0, 0, NULL)) != 0; }
static void r_setVideoSize(JNIEnv *e, jobject t, jint w, jint h) { rcall(e, t, "setVideoSize", w, h, 0, NULL); }
static void r_setMaxFileSize(JNIEnv *e, jobject t, jlong l) { rcall(e, t, "setMaxFileSize", 0, 0, l, NULL); }
static jboolean r_native_setInputDevice(JNIEnv *e, jobject t, jint d) { (void)e; (void)t; (void)d; return JNI_FALSE; }
static jintArray r_native_getRoutedDeviceIds(JNIEnv *e, jobject t) { (void)t; return (*e)->NewIntArray(e, 0); }
static jint r_native_getActiveMicrophones(JNIEnv *e, jobject t, jobject l) { (void)e; (void)t; (void)l; return 0; }
static jint r_native_setPreferredMicrophoneFieldDimension(JNIEnv *e, jobject t, jfloat z) { (void)e; (void)t; (void)z; return 0; }
static void r_native_init(JNIEnv *e, jclass c) { (void)e; (void)c; }
static void r_native_setup(JNIEnv *e, jobject t, jobject weak, jstring pkg, jobject parcel) { (void)parcel; rcall(e, t, "native_setup", 0, 0, 0, pkg); (void)weak; }
static jobject r_native_getMetrics(JNIEnv *e, jobject t) { return rcall(e, t, "native_getMetrics", 0, 0, 0, NULL); }
#define M(n, s) {#n, s, (void *)r_##n}
static const JNINativeMethod rec_methods[] = {
    M(setCamera, "(Landroid/hardware/Camera;)V"), M(getSurface, "()Landroid/view/Surface;"),
    M(native_setInputSurface, "(Landroid/view/Surface;)V"), M(setAudioSource, "(I)V"), M(setPrivacySensitive, "(Z)V"),
    M(isPrivacySensitive, "()Z"), M(setVideoSource, "(I)V"), M(setOutputFormat, "(I)V"), M(setVideoSize, "(II)V"),
    M(setVideoFrameRate, "(I)V"), M(setMaxDuration, "(I)V"), M(setMaxFileSize, "(J)V"), M(setAudioEncoder, "(I)V"),
    M(setVideoEncoder, "(I)V"), M(_setOutputFile, "(Ljava/io/FileDescriptor;)V"), M(_setNextOutputFile, "(Ljava/io/FileDescriptor;)V"),
    M(_prepare, "()V"), M(start, "()V"), M(stop, "()V"), M(pause, "()V"), M(resume, "()V"), M(native_reset, "()V"),
    M(getMaxAmplitude, "()I"), M(native_setInputDevice, "(I)Z"), M(native_getRoutedDeviceIds, "()[I"),
    M(native_enableDeviceCallback, "(Z)V"), M(native_getActiveMicrophones, "(Ljava/util/ArrayList;)I"),
    M(native_setPreferredMicrophoneDirection, "(I)I"), M(native_setPreferredMicrophoneFieldDimension, "(F)I"),
    M(native_getPortId, "()I"), M(release, "()V"), M(native_init, "()V"),
    M(native_setup, "(Ljava/lang/Object;Ljava/lang/String;Landroid/os/Parcel;)V"), M(native_finalize, "()V"),
    M(setParameter, "(Ljava/lang/String;)V"), M(native_getMetrics, "()Landroid/os/PersistableBundle;"),
};

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    jvm = vm;
    pthread_key_create(&detach_key, detach);
    JNIEnv *e;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cam = (*e)->FindClass(e, "probe/Camera");
    if (!cam || (*e)->RegisterNatives(e, cam, cam_methods, sizeof cam_methods / sizeof cam_methods[0])) return JNI_ERR;
    JNINativeMethod reg = {"nRegisterCamera2", "()I", (void *)nRegisterCamera2};
    if ((*e)->RegisterNatives(e, cam, &reg, 1)) return JNI_ERR;
    jclass rec = (*e)->FindClass(e, "probe/Recorder");
    if (!rec || (*e)->RegisterNatives(e, rec, enc_methods, sizeof enc_methods / sizeof *enc_methods)) return JNI_ERR;
    rec_cls = (*e)->NewGlobalRef(e, rec);
    rec_call = (*e)->GetStaticMethodID(e, rec, "call", "(Ljava/lang/Object;Ljava/lang/String;IIJLjava/lang/Object;)Ljava/lang/Object;");
    return JNI_VERSION_1_6;
}

/* app processes: MediaRecorder's natives (the broker does not record) */
JNIEXPORT jint JNICALL Java_probe_Recorder_nRegister(JNIEnv *e, jclass k) {
    (void)k;
    return (*e)->RegisterNatives(e, (*e)->FindClass(e, "android/media/MediaRecorder"), rec_methods, sizeof rec_methods / sizeof rec_methods[0]);
}
