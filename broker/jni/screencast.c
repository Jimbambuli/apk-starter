/*
 * The screen cast of an app process (in libwegc_camera.so): a MediaProjection's virtual display shows the desktop's
 * ScreenCast stream (probe.ScreenCast). The PipeWire connection is the one the portal opened for that stream
 * (OpenPipeWireRemote, through the broker); frames go into the display's Surface as ContentRecorder places the recorded
 * content: scaled to fit, centered, black around. Buffers this process can map (memfd); RGBA, RGBX, BGRA and
 * IMPLEMENTATION_DEFINED consumers (ImageReader, encoder input, SurfaceTexture).
 */
#include "camera.h"
#include <poll.h>
#include <spa/param/buffers.h>
#include <libswscale/swscale.h>

struct cast {
    struct pw_thread_loop *loop; struct pw_context *ctx; struct pw_core *core; struct pw_stream *stream; struct spa_hook sl;
    enum AVPixelFormat pix; int w, h;
    pthread_mutex_t m; ANativeWindow *win; int tw, th; struct SwsContext *sws; int warned;
};

#define SW_WRITE 0x30   /* GRALLOC_USAGE_SW_WRITE_OFTEN */
static int (*cast_lock)(ANativeWindowBuffer *, uint64_t, void **);
static void (*cast_unlock)(ANativeWindowBuffer *);

static enum AVPixelFormat pix_of(uint32_t f) {
    switch (f) {
    case SPA_VIDEO_FORMAT_BGRx: return AV_PIX_FMT_BGR0; case SPA_VIDEO_FORMAT_RGBx: return AV_PIX_FMT_RGB0;
    case SPA_VIDEO_FORMAT_BGRA: return AV_PIX_FMT_BGRA; case SPA_VIDEO_FORMAT_RGBA: return AV_PIX_FMT_RGBA;
    default: return AV_PIX_FMT_NONE;
    }
}

static void on_param(void *data, uint32_t id, const struct spa_pod *param) {
    struct cast *c = data;
    struct spa_video_info_raw i;
    uint32_t mt, ms;
    if (id != SPA_PARAM_Format || !param || spa_format_parse(param, &mt, &ms) < 0 || ms != SPA_MEDIA_SUBTYPE_raw || spa_format_video_raw_parse(param, &i) < 0) return;
    pthread_mutex_lock(&c->m);
    c->pix = pix_of(i.format); c->w = i.size.width; c->h = i.size.height;
    pthread_mutex_unlock(&c->m);
    LOG("screen cast %ux%u format %u", c->w, c->h, i.format);
    uint8_t b[128];
    struct spa_pod_builder pb = SPA_POD_BUILDER_INIT(b, sizeof b);
    const struct spa_pod *params[1] = { spa_pod_builder_add_object(&pb, SPA_TYPE_OBJECT_ParamBuffers, SPA_PARAM_Buffers,
        SPA_PARAM_BUFFERS_dataType, SPA_POD_CHOICE_FLAGS_Int((1 << SPA_DATA_MemFd) | (1 << SPA_DATA_MemPtr))) };
    pw_stream_update_params(c->stream, params, 1);
}

/* one frame into the target: dequeue, lock, black, the picture scaled to fit and centered, queue */
static void draw(struct cast *c, const uint8_t *src, int stride) {
    pthread_mutex_lock(&c->m);
    ANativeWindow *w = c->win;
    if (!w || !cast_unlock || c->pix == AV_PIX_FMT_NONE || c->w <= 0 || c->h <= 0) goto out;
    int fmt = surface_format(w);
    if (fmt != HAL_PIXEL_FORMAT_RGBA_8888 && fmt != HAL_PIXEL_FORMAT_RGBX_8888 && fmt != HAL_PIXEL_FORMAT_BGRA_8888 && fmt != HAL_PIXEL_FORMAT_IMPLEMENTATION_DEFINED) {
        if (!c->warned++) LOG("screen cast: surface format %#x not built", fmt);
        goto out;
    }
    ANativeWindowBuffer *b = NULL;
    int fence = -1;
    if (w->dequeueBuffer(w, &b, &fence) != 0 || !b) goto out;
    if (fence >= 0) { struct pollfd p = {fence, POLLIN, 0}; poll(&p, 1, 1000); close(fence); }
    void *px = NULL;
    if (cast_lock(b, SW_WRITE, &px) != 0) { w->cancelBuffer(w, b, -1); goto out; }
    int tw = b->width, th = b->height, sw, sh;
    if ((int64_t)c->w * th <= (int64_t)c->h * tw) { sh = th; sw = (int)((int64_t)c->w * th / c->h); }
    else { sw = tw; sh = (int)((int64_t)c->h * tw / c->w); }
    if (sw < 1) sw = 1;
    if (sh < 1) sh = 1;
    uint32_t *row = px;
    for (int y = 0; y < th; y++, row += b->stride) for (int x = 0; x < tw; x++) row[x] = 0xff000000u;   /* opaque black in RGBA and BGRA */
    enum AVPixelFormat pix = fmt == HAL_PIXEL_FORMAT_BGRA_8888 ? AV_PIX_FMT_BGRA : fmt == HAL_PIXEL_FORMAT_RGBX_8888 ? AV_PIX_FMT_RGB0 : AV_PIX_FMT_RGBA;
    c->sws = sws_getCachedContext(c->sws, c->w, c->h, c->pix, sw, sh, pix, SWS_BILINEAR, NULL, NULL, NULL);
    if (c->sws) {
        const uint8_t *s[4] = {src}; int sl[4] = {stride};
        uint8_t *d[4] = {(uint8_t *)px + ((size_t)((th - sh) / 2) * b->stride + (tw - sw) / 2) * 4}; int dl[4] = {b->stride * 4};
        sws_scale(c->sws, s, sl, 0, c->h, d, dl);
    }
    cast_unlock(b);
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    native_window_set_buffers_timestamp(w, now.tv_sec * 1000000000LL + now.tv_nsec);
    w->queueBuffer(w, b, -1);
out:
    pthread_mutex_unlock(&c->m);
}

static void on_process(void *data) {
    struct cast *c = data;
    struct pw_buffer *b = pw_stream_dequeue_buffer(c->stream);
    if (!b) return;
    struct spa_data *d = &b->buffer->datas[0];
    if (d->data && d->chunk && d->chunk->size) draw(c, (const uint8_t *)d->data + d->chunk->offset, d->chunk->stride > 0 ? d->chunk->stride : c->w * 4);
    pw_stream_queue_buffer(c->stream, b);
}
static void on_state(void *data, enum pw_stream_state old, enum pw_stream_state st, const char *err) {
    (void)data;
    LOG("screen cast %s -> %s%s%s", pw_stream_state_as_string(old), pw_stream_state_as_string(st), err ? ": " : "", err ? err : "");
}
static const struct pw_stream_events cast_events = { PW_VERSION_STREAM_EVENTS, .state_changed = on_state, .param_changed = on_param, .process = on_process };

static jlong csOpen(JNIEnv *e, jclass k, jint fd, jint node) {
    if (!cast_unlock) {
        void *rt = dlopen("libandroid_runtime.so", RTLD_NOW | RTLD_NOLOAD);
        cast_lock = rt ? dlsym(rt, "wegc_buffer_lock") : NULL; cast_unlock = rt && cast_lock ? dlsym(rt, "wegc_buffer_unlock") : NULL;
    }
    pw_init(NULL, NULL);
    struct cast *c = calloc(1, sizeof *c);
    pthread_mutex_init(&c->m, NULL);
    c->pix = AV_PIX_FMT_NONE;
    c->loop = pw_thread_loop_new("wegc-cast", NULL);
    c->ctx = pw_context_new(pw_thread_loop_get_loop(c->loop), NULL, 0);
    pw_thread_loop_lock(c->loop);
    pw_thread_loop_start(c->loop);
    c->core = pw_context_connect_fd(c->ctx, fd, NULL, 0);
    if (c->core) {
        c->stream = pw_stream_new(c->core, "wegc-screencast", pw_properties_new(PW_KEY_MEDIA_TYPE, "Video", PW_KEY_MEDIA_CATEGORY, "Capture", PW_KEY_MEDIA_ROLE, "Screen", NULL));
        pw_stream_add_listener(c->stream, &c->sl, &cast_events, c);
        uint8_t buf[1024];
        struct spa_pod_builder b = SPA_POD_BUILDER_INIT(buf, sizeof buf);
        const struct spa_pod *params[1] = { spa_pod_builder_add_object(&b, SPA_TYPE_OBJECT_Format, SPA_PARAM_EnumFormat,
            SPA_FORMAT_mediaType, SPA_POD_Id(SPA_MEDIA_TYPE_video), SPA_FORMAT_mediaSubtype, SPA_POD_Id(SPA_MEDIA_SUBTYPE_raw),
            SPA_FORMAT_VIDEO_format, SPA_POD_CHOICE_ENUM_Id(5, SPA_VIDEO_FORMAT_BGRx, SPA_VIDEO_FORMAT_BGRx, SPA_VIDEO_FORMAT_RGBx, SPA_VIDEO_FORMAT_BGRA, SPA_VIDEO_FORMAT_RGBA),
            SPA_FORMAT_VIDEO_size, SPA_POD_CHOICE_RANGE_Rectangle(&SPA_RECTANGLE(1920, 1080), &SPA_RECTANGLE(1, 1), &SPA_RECTANGLE(16384, 16384)),
            SPA_FORMAT_VIDEO_framerate, SPA_POD_CHOICE_RANGE_Fraction(&SPA_FRACTION(30, 1), &SPA_FRACTION(0, 1), &SPA_FRACTION(1000, 1))) };
        int r = pw_stream_connect(c->stream, PW_DIRECTION_INPUT, (uint32_t)node, PW_STREAM_FLAG_AUTOCONNECT | PW_STREAM_FLAG_MAP_BUFFERS, params, 1);
        LOG("screen cast: connect node %d: %d", node, r);
    } else LOG("screen cast: no PipeWire connection");
    pw_thread_loop_unlock(c->loop);
    return (jlong)(intptr_t)c;
}
static void csTarget(JNIEnv *e, jclass k, jlong h, jobject surface, jint w, jint hh) {
    struct cast *c = (struct cast *)(intptr_t)h;
    ANativeWindow *n = anw_of(e, surface);
    pthread_mutex_lock(&c->m);
    if (c->win) { native_window_api_disconnect(c->win, NATIVE_WINDOW_API_EGL); anw_put(c->win); }
    c->win = n;
    if (n) {   /* as SurfaceFlinger's virtual display: a producer of display-sized frames */
        native_window_api_connect(n, NATIVE_WINDOW_API_EGL);
        native_window_set_buffers_dimensions(n, w, hh);
        native_window_set_usage(n, SW_WRITE);
        n->perform(n, NATIVE_WINDOW_SET_DEQUEUE_TIMEOUT, (int64_t)200000000);   /* a consumer holding every buffer: drop */
    }
    pthread_mutex_unlock(&c->m);
}
static void csClose(JNIEnv *e, jclass k, jlong h) {
    struct cast *c = (struct cast *)(intptr_t)h;
    pw_thread_loop_lock(c->loop);
    if (c->stream) pw_stream_destroy(c->stream);
    if (c->core) pw_core_disconnect(c->core);
    pw_thread_loop_unlock(c->loop);
    pw_thread_loop_stop(c->loop);
    pw_context_destroy(c->ctx);
    pw_thread_loop_destroy(c->loop);
    csTarget(e, k, h, NULL, 0, 0);
    if (c->sws) sws_freeContext(c->sws);
    free(c);
}

static const JNINativeMethod cast_methods[] = {
    {"nOpen", "(II)J", (void *)csOpen}, {"nTarget", "(JLandroid/view/Surface;II)V", (void *)csTarget}, {"nClose", "(J)V", (void *)csClose},
};
/* from JNI_OnLoad (camera_jni.c); a process without probe.ScreenCast (the broker) has none */
void screencast_register(JNIEnv *e) {
    jclass k = (*e)->FindClass(e, "probe/ScreenCast");
    if (!k) { (*e)->ExceptionClear(e); return; }
    if ((*e)->RegisterNatives(e, k, cast_methods, sizeof cast_methods / sizeof cast_methods[0])) (*e)->ExceptionClear(e);
}
