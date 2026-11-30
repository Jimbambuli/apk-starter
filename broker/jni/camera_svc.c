/*
 * CameraService's native side (libwegc_camsvc.so): the broker, and app processes once they use a camera.
 *  1. CameraMetadataNative natives on AOSP's libcamera_metadata (system/media/camera, compiled in): the host
 *     libandroid_runtime has no camera2 JNI. Parcel layout as CameraMetadata::writeToParcel (size, blob, offset), the
 *     blob in place (Parcel.writeByteArray) instead of Parcel::writeBlob's ashmem.
 *  2. CameraDeviceImpl's FMQ natives (results always come in the callback, never through the queue) and SurfaceUtils
 *     (what the camera framework asks a Surface: format, dataspace, usage, size), on the ANativeWindow of the Surface.
 *  3. PipeWire: the broker enumerates camera nodes (media.class Video/Source, media.role Camera, as xdg-desktop-portal
 *     defines a camera) on its own connection and opens, per connectDevice, a new connection whose permissions it
 *     reduces to the camera node (and the client-node factory) before it hands the socket to the app (as the camera
 *     portal does with OpenPipeWireRemote; in a Flatpak that portal gives both). The app's provider (probe.Camera.Device,
 *     the HAL's place; camera_jni.c) streams from that node. No FFmpeg in here: the broker does not touch pictures.
 */
#include "camera.h"
#include <system/camera_metadata.h>
#include <camera_metadata_hidden.h>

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

static ANativeWindow *anw_checked(JNIEnv *e, jobject s) {
    ANativeWindow *w = anw_of(e, s);
    if (!w) throw_(e, "java/lang/IllegalArgumentException", "Surface had no valid native window.");
    return w;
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

/* raw formats the app's side (raw_pix_fmt in camera_jni.c) reads */
static int raw_ok(uint32_t f) {
    switch (f) {
    case SPA_VIDEO_FORMAT_YUY2: case SPA_VIDEO_FORMAT_UYVY: case SPA_VIDEO_FORMAT_NV12: case SPA_VIDEO_FORMAT_NV21: case SPA_VIDEO_FORMAT_I420:
    case SPA_VIDEO_FORMAT_RGB: case SPA_VIDEO_FORMAT_BGR: case SPA_VIDEO_FORMAT_RGBx: case SPA_VIDEO_FORMAT_BGRx: case SPA_VIDEO_FORMAT_RGBA: case SPA_VIDEO_FORMAT_BGRA: return 1;
    default: return 0;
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
    if (!sz->width || !sz->height || n->n_modes >= MAX_MODES) return;
    if (!n->modes) n->modes = calloc(MAX_MODES, sizeof *n->modes);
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
        if (ms == SPA_MEDIA_SUBTYPE_raw && !raw_ok(fmts[f])) continue;
        for (uint32_t s = 0; s < ns; s++) {
            if (!rates || !nr) add_mode(n, ms, fmts[f], &sizes[s], NULL);
            for (uint32_t r = 0; rates && r < nr; r++) if (rates[r].num && rates[r].denom) add_mode(n, ms, fmts[f], &sizes[s], &rates[r]);
        }
    }
}
static void on_node_info(void *data, const struct pw_node_info *info) {
    struct node *n = data;
    if (!(info->change_mask & PW_NODE_CHANGE_MASK_PROPS)) return;
    const char *l = info->props ? spa_dict_lookup(info->props, "api.libcamera.location") : NULL;
    snprintf(n->location, sizeof n->location, "%s", l ? l : "");
}
static const struct pw_node_events node_events = { PW_VERSION_NODE_EVENTS, .info = on_node_info, .param = on_node_param };

static void changed(struct cam *c) { if (c->watcher) c->change_seq = pw_core_sync(c->core, PW_ID_CORE, c->seq); }

static void on_global(void *data, uint32_t id, uint32_t perm, const char *type, uint32_t ver, const struct spa_dict *props) {
    (void)perm; (void)ver;
    struct cam *c = data;
    c->n_globals++;
    const char *fn = props ? spa_dict_lookup(props, PW_KEY_FACTORY_NAME) : NULL;
    if (!strcmp(type, PW_TYPE_INTERFACE_Factory) && fn && !strcmp(fn, "client-node")) c->factory = id;
    if (strcmp(type, PW_TYPE_INTERFACE_Node) || !props) return;
    const char *cls = spa_dict_lookup(props, PW_KEY_MEDIA_CLASS), *role = spa_dict_lookup(props, PW_KEY_MEDIA_ROLE);
    if (!cls || strcmp(cls, "Video/Source") || !role || strcmp(role, "Camera")) return;
    struct node *n = NULL;
    for (int i = 0; i < c->n_nodes && !n; i++) if (c->nodes[i].removed) n = &c->nodes[i];
    if (!n && c->n_nodes < 16) n = &c->nodes[c->n_nodes++];
    if (!n) return;
    free(n->modes);
    memset(n, 0, sizeof *n);
    const char *serial = spa_dict_lookup(props, PW_KEY_OBJECT_SERIAL), *name = spa_dict_lookup(props, PW_KEY_NODE_DESCRIPTION);
    if (!name) name = spa_dict_lookup(props, PW_KEY_NODE_NAME);
    n->id = id;
    snprintf(n->serial, sizeof n->serial, "%s", serial ? serial : "");
    snprintf(n->name, sizeof n->name, "%s", name ? name : "camera");
    n->proxy = pw_registry_bind(c->reg, id, PW_TYPE_INTERFACE_Node, PW_VERSION_NODE, 0);
    pw_proxy_add_object_listener(n->proxy, &n->listener, &node_events, n);
    pw_node_enum_params((struct pw_node *)n->proxy, 0, SPA_PARAM_EnumFormat, 0, -1, NULL);
    changed(c);   /* told when its formats are here */
}
static void on_global_remove(void *data, uint32_t id) {
    struct cam *c = data;
    for (int i = 0; i < c->n_nodes; i++)
        if (c->nodes[i].id == id && !c->nodes[i].removed) {
            c->nodes[i].removed = 1;
            spa_hook_remove(&c->nodes[i].listener);
            pw_proxy_destroy(c->nodes[i].proxy);
            changed(c);
        }
}
static const struct pw_registry_events reg_events = { PW_VERSION_REGISTRY_EVENTS, .global = on_global, .global_remove = on_global_remove };

static void tell(struct cam *c) {
    if (!c->watcher) return;
    JNIEnv *e = env_attached();
    (*e)->CallVoidMethod(e, c->watcher, c->on_change);
    if ((*e)->ExceptionCheck(e)) (*e)->ExceptionDescribe(e);
}
static void on_done(void *data, uint32_t id, int seq) {
    struct cam *c = data;
    if (id == PW_ID_CORE && seq == c->change_seq) tell(c);
    if (id == PW_ID_CORE && seq == c->seq) { c->synced = 1; pw_thread_loop_signal(c->loop, false); }
}
static void on_error(void *data, uint32_t id, int seq, int res, const char *msg) {
    (void)seq;
    struct cam *c = data;
    LOG("PipeWire error %d on %u: %s", res, id, msg);
    if (id == PW_ID_CORE) { if (!c->failed) { c->failed = 1; tell(c); } c->synced = 1; pw_thread_loop_signal(c->loop, false); }
}
static const struct pw_core_events core_events = { PW_VERSION_CORE_EVENTS, .done = on_done, .error = on_error };

static void roundtrip(struct cam *c) {   /* loop locked */
    if (c->failed) return;
    c->synced = 0;
    c->seq = pw_core_sync(c->core, PW_ID_CORE, c->seq);
    while (!c->synced) pw_thread_loop_wait(c->loop);
}

/* connect (fd: the camera remote the broker handed over; -1: the PipeWire of PIPEWIRE_REMOTE, broker only) and
 * enumerate the camera nodes with their formats; watcher.onChange() on the loop's thread for what happens later */
static void pwClose(JNIEnv *e, jclass k, jlong h);
static jlong pwOpen(JNIEnv *e, jclass k, jint fd, jobject watcher) {
    pw_init(NULL, NULL);
    struct cam *c = calloc(1, sizeof *c);
    c->factory = SPA_ID_INVALID;
    c->loop = pw_thread_loop_new("wegc-camera", NULL);
    c->ctx = pw_context_new(pw_thread_loop_get_loop(c->loop), NULL, 0);
    pw_thread_loop_lock(c->loop);
    pw_thread_loop_start(c->loop);
    c->core = fd >= 0 ? pw_context_connect_fd(c->ctx, fd, NULL, 0) : pw_context_connect(c->ctx, NULL, 0);
    if (!c->core) {
        LOG("no PipeWire connection (%s)", strerror(errno));
        pw_thread_loop_unlock(c->loop);
        pwClose(e, k, (jlong)(intptr_t)c);
        return 0;
    }
    pw_core_add_listener(c->core, &c->core_l, &core_events, c);
    c->reg = pw_core_get_registry(c->core, PW_VERSION_REGISTRY, 0);
    pw_registry_add_listener(c->reg, &c->reg_l, &reg_events, c);
    roundtrip(c);   /* globals */
    roundtrip(c);   /* their EnumFormat params */
    c->watcher = (*e)->NewGlobalRef(e, watcher);
    c->on_change = (*e)->GetMethodID(e, (*e)->GetObjectClass(e, watcher), "onChange", "()V");
    LOG("%s: %d objects visible, %d camera(s)", fd >= 0 ? "camera remote" : "PipeWire", c->n_globals, c->n_nodes);
    pw_thread_loop_unlock(c->loop);
    return (jlong)(intptr_t)c;
}

/* the cameras: "id\tserial\tname\tw h num den subtype format;...\tlocation" */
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
        static const int size = 512 + MAX_MODES * 64;
        char *s = malloc(size); int l = snprintf(s, size, "%u\t%s\t%s\t", nd->id, nd->serial, nd->name);
        for (int m = 0; m < nd->n_modes; m++)
            l += snprintf(s + l, size - l, "%d %d %d %d %u %u;", nd->modes[m].w, nd->modes[m].h, nd->modes[m].num, nd->modes[m].den, nd->modes[m].subtype, nd->modes[m].format);
        snprintf(s + l, size - l, "\t%s", nd->location);
        (*e)->SetObjectArrayElement(e, out, j++, (*e)->NewStringUTF(e, s));
        free(s);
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

static jboolean pwFailed(JNIEnv *e, jclass k, jlong h) { (void)e; (void)k; return !h || ((struct cam *)(intptr_t)h)->failed; }
static void pwClose(JNIEnv *e, jclass k, jlong h) {
    (void)k;
    struct cam *c = (struct cam *)(intptr_t)h;
    if (!c) return;
    if (c->app_close) c->app_close(e, c);
    pw_thread_loop_lock(c->loop);
    if (c->core) {
        spa_hook_remove(&c->reg_l);
        for (int i = 0; i < c->n_nodes; i++) if (!c->nodes[i].removed) { spa_hook_remove(&c->nodes[i].listener); pw_proxy_destroy(c->nodes[i].proxy); }
        pw_proxy_destroy((struct pw_proxy *)c->reg);
        spa_hook_remove(&c->core_l);
        pw_core_disconnect(c->core);
    }
    pw_thread_loop_unlock(c->loop);
    pw_thread_loop_stop(c->loop);
    pw_context_destroy(c->ctx);
    pw_thread_loop_destroy(c->loop);
    if (c->watcher) (*e)->DeleteGlobalRef(e, c->watcher);
    for (int i = 0; i < c->n_nodes; i++) free(c->nodes[i].modes);
    free(c);
}
static const JNINativeMethod cam_methods[] = {
    {"nOpen", "(ILjava/lang/Object;)J", (void *)pwOpen}, {"nNodes", "(J)[Ljava/lang/String;", (void *)pwNodes},
    {"nRemote", "(JI)I", (void *)pwRemote}, {"nFailed", "(J)Z", (void *)pwFailed}, {"nClose", "(J)V", (void *)pwClose},
};

/* camera2 natives of the unchanged framework classes, registered when the camera service is first looked up */
static jint nRegisterCamera2(JNIEnv *e, jclass k) {
    (void)k;
    if ((*e)->RegisterNatives(e, (*e)->FindClass(e, "android/hardware/camera2/impl/CameraMetadataNative"), md_methods, sizeof md_methods / sizeof md_methods[0])) return -1;
    if ((*e)->RegisterNatives(e, (*e)->FindClass(e, "android/hardware/camera2/impl/CameraDeviceImpl"), fmq_methods, 3)) return -2;
    if ((*e)->RegisterNatives(e, (*e)->FindClass(e, "android/hardware/camera2/utils/SurfaceUtils"), su_methods, 5)) return -3;
    return 0;
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    jvm = vm;
    pthread_key_create(&detach_key, detach);
    JNIEnv *e;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cam = (*e)->FindClass(e, "probe/Camera");
    if (!cam || (*e)->RegisterNatives(e, cam, cam_methods, sizeof cam_methods / sizeof cam_methods[0])) return JNI_ERR;
    JNINativeMethod reg = {"nRegisterCamera2", "()I", (void *)nRegisterCamera2};
    return (*e)->RegisterNatives(e, cam, &reg, 1) ? JNI_ERR : JNI_VERSION_1_6;
}
