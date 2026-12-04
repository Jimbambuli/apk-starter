/*
 * The camera of an app process (libwegc_camera.so), loaded when the app first uses one: the provider's stream
 * (probe.Camera.Device, the HAL's place; the connection is camera_svc.c's): frames of the camera node into the app's Surfaces:
 * RGBA (ImageReader, recorder input, CPU surfaces), YCbCr_420_888 and YV12, and BLOB (JPEG, with the camera3 blob trailer as
 * ImageReader expects it); for camera1 into byte arrays.
 */
#include "camera.h"
#include <linux/dma-buf.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <spa/buffer/meta.h>
#include <spa/param/buffers.h>
#include <libavcodec/avcodec.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
#include <libswscale/swscale.h>

struct cap {
    struct pw_stream *stream; struct spa_hook stream_l;
    uint32_t subtype; enum AVPixelFormat pix; int w, h;
    AVCodecContext *dec; AVFrame *decoded; AVPacket *pkt;
    AVFrame *cur;   /* the frame during onFrame */
    jobject listener; jmethodID on_frame;
    struct { struct SwsContext *x; int key[6]; } sws[4]; int sws_next;   /* one per kind of target */
};
static void cap_close(JNIEnv *e, struct cam *c);
void screencast_register(JNIEnv *e);   /* screencast.c */
static struct cap *cap_of(struct cam *c) {
    if (!c->app) { c->app = calloc(1, sizeof(struct cap)); c->app_close = cap_close; }
    return c->app;
}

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

static void on_param_changed(void *data, uint32_t id, const struct spa_pod *param) {
    struct cap *c = data;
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
    const struct spa_pod *params[2] = { spa_pod_builder_add_object(&pb, SPA_TYPE_OBJECT_ParamBuffers, SPA_PARAM_Buffers,
        SPA_PARAM_BUFFERS_dataType, SPA_POD_CHOICE_FLAGS_Int((1 << SPA_DATA_MemFd) | (1 << SPA_DATA_DmaBuf) | (1 << SPA_DATA_MemPtr))),
        spa_pod_builder_add_object(&pb, SPA_TYPE_OBJECT_ParamMeta, SPA_PARAM_Meta, SPA_PARAM_META_type, SPA_POD_Id(SPA_META_Header),
        SPA_PARAM_META_size, SPA_POD_Int(sizeof(struct spa_meta_header))) };
    pw_stream_update_params(c->stream, params, 2);
}

static AVFrame *buffer_frame(struct cap *c, struct spa_buffer *buf, AVFrame *raw) {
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
    struct cap *c = data;
    struct pw_buffer *b = pw_stream_dequeue_buffer(c->stream);
    if (!b) return;
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    jlong ts = now.tv_sec * 1000000000LL + now.tv_nsec;
    /* the driver's time of the frame (V4L2: CLOCK_MONOTONIC); sources with a clock of their own: time of arrival */
    struct spa_meta_header *mh = spa_buffer_find_meta_data(b->buffer, SPA_META_Header, sizeof *mh);
    if (mh && mh->pts > ts - 500000000 && mh->pts <= ts) ts = mh->pts;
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
    struct cam *m = (struct cam *)(intptr_t)h;
    struct node *nd = NULL;
    if (!m) return JNI_FALSE;
    struct cap *c = cap_of(m);
    pw_thread_loop_lock(m->loop);
    for (int i = 0; i < m->n_nodes; i++) if (!m->nodes[i].removed && m->nodes[i].id == (uint32_t)node) nd = &m->nodes[i];
    if (!nd || m->failed || c->stream) { pw_thread_loop_unlock(m->loop); return nd && c->stream; }
    if (c->listener) (*e)->DeleteGlobalRef(e, c->listener);
    c->listener = (*e)->NewGlobalRef(e, listener);
    c->on_frame = (*e)->GetMethodID(e, (*e)->GetObjectClass(e, listener), "onFrame", "(J)V");
    struct pw_properties *pr = pw_properties_new(PW_KEY_MEDIA_TYPE, "Video", PW_KEY_MEDIA_CATEGORY, "Capture",
        PW_KEY_MEDIA_ROLE, "Camera", PW_KEY_TARGET_OBJECT, nd->serial, NULL);
    c->stream = pw_stream_new(m->core, "wegc-camera", pr);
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
    LOG("connect %s %dx%d %d/%d: %d", nd->serial, w, hh, num, den, r);
    pw_thread_loop_unlock(m->loop);
    return r >= 0;
}
static void stream_stop(struct cam *m) {
    struct cap *c = m->app;
    if (!c) return;
    pw_thread_loop_lock(m->loop);
    if (c->stream) { pw_stream_destroy(c->stream); c->stream = NULL; }
    pw_thread_loop_unlock(m->loop);
}
static void pwStop(JNIEnv *e, jclass k, jlong h) { (void)e; (void)k; if (h) stream_stop((struct cam *)(intptr_t)h); }
static void cap_close(JNIEnv *e, struct cam *m) {
    struct cap *c = m->app;
    stream_stop(m);
    if (c->listener) (*e)->DeleteGlobalRef(e, c->listener);
    if (c->dec) { avcodec_free_context(&c->dec); av_frame_free(&c->decoded); av_packet_free(&c->pkt); }
    for (int i = 0; i < 4; i++) if (c->sws[i].x) sws_freeContext(c->sws[i].x);
    free(c);
    m->app = NULL;
}

/* the current frame scaled into dst (pix fmt, w x h) */
static int scale_to(struct cap *c, enum AVPixelFormat pix, int w, int h, uint8_t *const dst[4], const int ls[4]) {
    AVFrame *f = c->cur;
    int key[6] = {f->format, f->width, f->height, w, h, pix}, i = 0;
    while (i < 4 && (!c->sws[i].x || memcmp(key, c->sws[i].key, sizeof key))) i++;
    if (i == 4) {
        i = c->sws_next++ & 3;
        if (c->sws[i].x) sws_freeContext(c->sws[i].x);
        c->sws[i].x = sws_getContext(f->width, f->height, f->format, w, h, pix, SWS_BILINEAR, NULL, NULL, NULL);
        memcpy(c->sws[i].key, key, sizeof key);
        /* pictures are JFIF (HAL_DATASPACE_V0_JFIF): BT.601, full range where the target is Y'CbCr */
        if (c->sws[i].x && (pix == AV_PIX_FMT_NV21 || pix == AV_PIX_FMT_YUV420P || pix == AV_PIX_FMT_YUVJ420P)) {
            const int *t = sws_getCoefficients(SWS_CS_ITU601);
            int full = f->color_range == AVCOL_RANGE_JPEG || f->format == AV_PIX_FMT_YUVJ420P || f->format == AV_PIX_FMT_YUVJ422P || f->format == AV_PIX_FMT_YUVJ444P;
            sws_setColorspaceDetails(c->sws[i].x, t, full, t, 1, 0, 1 << 16, 1 << 16);
        }
    }
    if (!c->sws[i].x) return -1;
    sws_scale(c->sws[i].x, (const uint8_t *const *)f->data, f->linesize, 0, f->height, dst, ls);
    return 0;
}

/* Exif as the external camera HAL writes it (ExifUtils): size, date, orientation (JPEG_ORIENTATION), behind the SOI */
static void put16(uint8_t **p, int v) { *(*p)++ = v; *(*p)++ = v >> 8; }
static void put32(uint8_t **p, uint32_t v) { put16(p, v & 0xffff); put16(p, v >> 16); }
static void entry(uint8_t **p, int tag, int type, uint32_t n, uint32_t v) { put16(p, tag); put16(p, type); put32(p, n); put32(p, v); }
static AVPacket *add_exif(AVPacket *j, int w, int h, int orientation) {
    char date[20], make[] = "Android", model[] = "Camera";
    time_t t = time(NULL); struct tm tm; localtime_r(&t, &tm);
    strftime(date, sizeof date, "%Y:%m:%d %H:%M:%S", &tm);
    uint8_t b[256], *p = b;
    const uint32_t ifd0 = 8, n0 = 5, data = ifd0 + 2 + n0 * 12 + 4, exif = data + 8 + 8 + 20, n1 = 4, data1 = exif + 2 + n1 * 12 + 4;
    memcpy(p, "Exif\0\0", 6); p += 6;
    memcpy(p, "II*\0", 4); p += 4; put32(&p, ifd0);
    put16(&p, n0);
    entry(&p, 0x010f, 2, 8, data); entry(&p, 0x0110, 2, 7, data + 8);
    entry(&p, 0x0112, 3, 1, orientation == 90 ? 6 : orientation == 180 ? 3 : orientation == 270 ? 8 : 1);
    entry(&p, 0x0132, 2, 20, data + 16); entry(&p, 0x8769, 4, 1, exif); put32(&p, 0);
    memcpy(p, make, 8); p += 8; memcpy(p, model, 7); p[7] = 0; p += 8; memcpy(p, date, 20); p += 20;
    put16(&p, n1);
    entry(&p, 0x9000, 7, 4, 0x30323230);   /* "0220" */
    entry(&p, 0x9003, 2, 20, data1); entry(&p, 0xa002, 4, 1, w); entry(&p, 0xa003, 4, 1, h); put32(&p, 0);
    memcpy(p, date, 20); p += 20;
    int len = p - b;
    AVPacket *o = av_packet_alloc();
    if (j->size < 2 || av_new_packet(o, j->size + 4 + len) < 0) { av_packet_free(&o); return j; }
    uint8_t *q = o->data;
    *q++ = 0xff; *q++ = 0xd8; *q++ = 0xff; *q++ = 0xe1; *q++ = (len + 2) >> 8; *q++ = len + 2;
    memcpy(q, b, len); q += len;
    memcpy(q, j->data + 2, j->size - 2);
    av_packet_free(&j);
    return o;
}

/* JPEG of the current frame (FFmpeg's MJPEG encoder, full-range 4:2:0); quality 1..100 -> qscale 31..2 */
static AVPacket *encode_jpeg(struct cap *c, int w, int h, int quality, int orientation) {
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
    return pkt ? add_exif(pkt, w, h, orientation) : NULL;
}

struct jpeg_blob { uint16_t jpeg_blob_id; uint32_t jpeg_size; };   /* camera3_jpeg_blob_v2 */

/* The windows frames go to, connected as camera (BufferQueue: one producer) from the first frame to nRelease */
static pthread_mutex_t win_m = PTHREAD_MUTEX_INITIALIZER;
static ANativeWindow *wins[16];
static int win_connect(ANativeWindow *w) {
    int free_ = -1;
    for (int i = 0; i < 16; i++) { if (wins[i] == w) return 0; if (!wins[i]) free_ = i; }
    if (free_ < 0) return -ENOMEM;
    int r = native_window_api_connect(w, NATIVE_WINDOW_API_CAMERA);
    if (r) return r;
    w->common.incRef(&w->common);
    wins[free_] = w;
    return 0;
}
static void pwRelease(JNIEnv *e, jclass k, jobject surface) {
    (void)k;
    ANativeWindow *w = anw_of(e, surface);
    pthread_mutex_lock(&win_m);
    for (int i = 0; i < 16; i++) if (w && wins[i] == w) {
        wins[i] = NULL;
        native_window_api_disconnect(w, NATIVE_WINDOW_API_CAMERA);
        w->common.decRef(&w->common);
    }
    pthread_mutex_unlock(&win_m);
    anw_put(w);
}

/* during onFrame: the current frame into one Surface of the request, as the HAL fills a stream buffer:
 * dequeueBuffer, lock, write, timestamp, queueBuffer. BLOB: JPEG with the camera3 blob trailer at the end of a buffer of
 * jpegBufferSize bytes; YCbCr 4:2:0 and RGBA/RGBX/BGRA: scaled. Returns 0, or <0 (format not built, no buffer: the frame's
 * buffer is lost for this target) */
#define SW_WRITE 0x30   /* GRALLOC_USAGE_SW_WRITE_OFTEN */
static int (*buffer_lock)(ANativeWindowBuffer *, uint64_t, void **);
static int (*buffer_lock_ycbcr)(ANativeWindowBuffer *, uint64_t, struct android_ycbcr *);
static void (*buffer_unlock)(ANativeWindowBuffer *);
static jint pwDeliver(JNIEnv *e, jclass k, jlong h, jobject surface, jint quality, jint orientation, jint jpegBufferSize, jint transform, jlong ts) {
    (void)k;
    struct cap *c = h ? ((struct cam *)(intptr_t)h)->app : NULL;
    ANativeWindow *w = anw_of(e, surface);
    if (!c || !c->cur || !w) { anw_put(w); return -EINVAL; }
    if (!buffer_unlock) {
        void *rt = dlopen("libandroid_runtime.so", RTLD_NOW | RTLD_NOLOAD);
        buffer_lock = rt ? dlsym(rt, "wegc_buffer_lock") : NULL; buffer_lock_ycbcr = rt ? dlsym(rt, "wegc_buffer_lock_ycbcr") : NULL;
        buffer_unlock = rt ? dlsym(rt, "wegc_buffer_unlock") : NULL;
    }
    int fmt = surface_format(w), r = -ENOTSUP;
    ANativeWindowBuffer *b = NULL;
    int fence = -1;
    int yuv = fmt == HAL_PIXEL_FORMAT_YCbCr_420_888 || fmt == HAL_PIXEL_FORMAT_YV12;
    pthread_mutex_lock(&win_m);
    if (fmt != HAL_PIXEL_FORMAT_BLOB && !yuv && fmt != HAL_PIXEL_FORMAT_IMPLEMENTATION_DEFINED && fmt != HAL_PIXEL_FORMAT_RGBA_8888 && fmt != HAL_PIXEL_FORMAT_RGBX_8888 && fmt != HAL_PIXEL_FORMAT_BGRA_8888) goto out;
    if ((r = win_connect(w)) != 0) goto out;
    int jw = 0, jh = 0;   /* a JPEG has the stream size: the consumer's default size */
    w->query(w, NATIVE_WINDOW_DEFAULT_WIDTH, &jw);
    w->query(w, NATIVE_WINDOW_DEFAULT_HEIGHT, &jh);
    if (fmt == HAL_PIXEL_FORMAT_BLOB) native_window_set_buffers_dimensions(w, jpegBufferSize, 1);
    native_window_set_usage(w, SW_WRITE);
    w->perform(w, NATIVE_WINDOW_SET_DEQUEUE_TIMEOUT, (int64_t)200000000);   /* a consumer holding every buffer: drop */
    if ((r = w->dequeueBuffer(w, &b, &fence)) != 0 || !b) { r = r ? r : -ENOMEM; goto out; }
    if (fence >= 0) { struct pollfd p = {fence, POLLIN, 0}; poll(&p, 1, 1000); close(fence); }
    void *px = NULL;
    struct android_ycbcr ycc;
    if (!buffer_unlock || (r = yuv ? buffer_lock_ycbcr(b, SW_WRITE, &ycc) : buffer_lock(b, SW_WRITE, &px)) != 0) {
        w->cancelBuffer(w, b, -1);
        r = r ? r : -ENOMEM;
        goto out;
    }
    if (fmt == HAL_PIXEL_FORMAT_BLOB) {
        size_t bytes = (size_t)b->width;
        AVPacket *p = encode_jpeg(c, jw, jh, quality, orientation);
        if (p && p->size + sizeof(struct jpeg_blob) <= bytes) {
            memcpy(px, p->data, p->size);
            struct jpeg_blob t = {0x00FF, (uint32_t)p->size};
            memcpy((uint8_t *)px + bytes - sizeof t, &t, sizeof t);
            r = 0;
        } else r = -ENOSPC;
        if (p) av_packet_free(&p);
    } else if (yuv) {
        int planar = ycc.chroma_step == 1;
        uint8_t *dst[4] = {ycc.y, planar ? ycc.cb : ycc.cr, planar ? ycc.cr : NULL};   /* chroma_step 2: CrCb */
        int ls[4] = {(int)ycc.ystride, (int)ycc.cstride, planar ? (int)ycc.cstride : 0};
        r = scale_to(c, planar ? AV_PIX_FMT_YUV420P : AV_PIX_FMT_NV21, b->width, b->height, dst, ls);
    } else {
        enum AVPixelFormat pix = fmt == HAL_PIXEL_FORMAT_BGRA_8888 ? AV_PIX_FMT_BGRA : fmt == HAL_PIXEL_FORMAT_RGBX_8888 ? AV_PIX_FMT_RGB0 : AV_PIX_FMT_RGBA;
        uint8_t *dst[4] = {px}; int ls[4] = {b->stride * 4};
        r = scale_to(c, pix, b->width, b->height, dst, ls);
    }
    buffer_unlock(b);
    if (r == 0) {
        native_window_set_buffers_timestamp(w, ts);
        native_window_set_buffers_transform(w, transform);
        r = w->queueBuffer(w, b, -1);
    } else w->cancelBuffer(w, b, -1);
out:
    pthread_mutex_unlock(&win_m);
    anw_put(w);
    if (r) LOG("deliver to surface format %#x: %d", fmt, r);
    return r;
}

static jint pwDeliverSized(JNIEnv *e, jclass k, jlong h, jobject surface, jint w, jint hh, jint transform, jlong ts) {
    ANativeWindow *win = anw_of(e, surface);
    if (!win) return -EINVAL;
    native_window_set_buffers_dimensions(win, w, hh);
    anw_put(win);
    return pwDeliver(e, k, h, surface, 90, 0, 0, transform, ts);
}

/* the current frame as RGBA (w x h) into a direct buffer: the GL path of the provider (SurfaceView) */
static jint pwFrameRgba(JNIEnv *e, jclass k, jlong h, jobject buf, jint w, jint hh) {
    (void)k;
    struct cap *c = h ? ((struct cam *)(intptr_t)h)->app : NULL;
    uint8_t *dst = (*e)->GetDirectBufferAddress(e, buf);
    if (!c || !c->cur || !dst || (*e)->GetDirectBufferCapacity(e, buf) < (jlong)w * hh * 4) return -EINVAL;
    uint8_t *d[4] = {dst}; int ls[4] = {w * 4};
    return scale_to(c, AV_PIX_FMT_RGBA, w, hh, d, ls);
}

/* camera1: the current frame as NV21 (17) or YV12 in a preview callback's byte array (ImageFormat's layouts) */
static jint pwFrameYuv(JNIEnv *e, jclass k, jlong h, jbyteArray buf, jint fmt, jint w, jint hh) {
    (void)k;
    struct cap *c = h ? ((struct cam *)(intptr_t)h)->app : NULL;
    int ys = fmt == 17 ? w : (w + 15) & ~15, cs = fmt == 17 ? (w + 1) / 2 * 2 : (ys / 2 + 15) & ~15, ch = (hh + 1) / 2;
    if (!c || !c->cur || (*e)->GetArrayLength(e, buf) < ys * hh + cs * ch * (fmt == 17 ? 1 : 2)) return -EINVAL;
    jbyte *b = (*e)->GetByteArrayElements(e, buf, NULL);
    uint8_t *y = (uint8_t *)b, *cr = y + ys * hh;
    uint8_t *dst[4] = {y, fmt == 17 ? cr : cr + cs * ch, fmt == 17 ? NULL : cr}; int ls[4] = {ys, cs, fmt == 17 ? 0 : cs};
    int r = scale_to(c, fmt == 17 ? AV_PIX_FMT_NV21 : AV_PIX_FMT_YUV420P, w, hh, dst, ls);
    (*e)->ReleaseByteArrayElements(e, buf, b, 0);
    return r;
}
/* camera1: the current frame as a JPEG */
static jbyteArray pwJpeg(JNIEnv *e, jclass k, jlong h, jint w, jint hh, jint quality, jint orientation) {
    (void)k;
    struct cap *c = h ? ((struct cam *)(intptr_t)h)->app : NULL;
    AVPacket *p = c && c->cur ? encode_jpeg(c, w, hh, quality, orientation) : NULL;
    if (!p) return NULL;
    jbyteArray a = (*e)->NewByteArray(e, p->size);
    if (a) (*e)->SetByteArrayRegion(e, a, 0, p->size, (const jbyte *)p->data);
    av_packet_free(&p);
    return a;
}

/* a Surface of a layer (SurfaceView on the GPU path): the provider draws it with GL */
static jboolean pwIsEglWindow(JNIEnv *e, jclass k, jobject surface) {
    (void)k;
    ANativeWindow *w = anw_of(e, surface);
    uint64_t usage = 0;
    jboolean r = w && w->perform && native_window_get_consumer_usage(w, &usage) == 0 && (usage & 0x800 /* GRALLOC_USAGE_HW_COMPOSER */) && access("/dev/dri", F_OK) == 0;
    anw_put(w);
    return r;
}

static const JNINativeMethod cap_methods[] = {
    {"nStart", "(JIIIIIIILjava/lang/Object;)Z", (void *)pwStart}, {"nStop", "(J)V", (void *)pwStop},
    {"nDeliver", "(JLandroid/view/Surface;IIIIJ)I", (void *)pwDeliver}, {"nDeliverSized", "(JLandroid/view/Surface;IIIJ)I", (void *)pwDeliverSized}, {"nFrameRgba", "(JLjava/nio/ByteBuffer;II)I", (void *)pwFrameRgba},
    {"nFrameYuv", "(J[BIII)I", (void *)pwFrameYuv}, {"nJpeg", "(JIIII)[B", (void *)pwJpeg},
    {"nIsEglWindow", "(Landroid/view/Surface;)Z", (void *)pwIsEglWindow}, {"nRelease", "(Landroid/view/Surface;)V", (void *)pwRelease},
};

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    jvm = vm;
    pthread_key_create(&detach_key, detach);
    JNIEnv *e;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cam = (*e)->FindClass(e, "probe/Camera");
    if (!cam || (*e)->RegisterNatives(e, cam, cap_methods, sizeof cap_methods / sizeof cap_methods[0])) return JNI_ERR;
    screencast_register(e);
    return JNI_VERSION_1_6;
}
