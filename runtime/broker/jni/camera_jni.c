/*
 * Camera and MediaRecorder of an app process (libwegc_camera.so), loaded when the app first uses either.
 *  1. The provider's stream (probe.Camera.Device, the HAL's place; the connection is camera_svc.c's): frames of the
 *     camera node into the app's Surfaces: RGBA (ImageReader, recorder input, CPU surfaces), YCbCr_420_888 and YV12, and
 *     BLOB (JPEG, with the camera3 blob trailer as ImageReader expects it); for camera1 into byte arrays.
 *  2. MediaRecorder: natives of the unchanged class delegate to probe.Recorder; H.264 and HEVC and AAC (AMR, Opus where
 *     FFmpeg has them) into the container on the app's file descriptor.
 */
#include "camera.h"
#include <linux/dma-buf.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <spa/buffer/meta.h>
#include <spa/param/buffers.h>
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
#include <libswscale/swscale.h>
#include "vaenc.h"

/* ================================================================ 1. the stream */

struct cap {
    struct pw_stream *stream; struct spa_hook stream_l;
    uint32_t subtype; enum AVPixelFormat pix; int w, h;
    AVCodecContext *dec; AVFrame *decoded; AVPacket *pkt;
    AVFrame *cur;   /* the frame during onFrame */
    jobject listener; jmethodID on_frame;
    struct { struct SwsContext *x; int key[6]; } sws[4]; int sws_next;   /* one per kind of target */
};
static void cap_close(JNIEnv *e, struct cam *c);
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

/* ================================================================ 2. MediaRecorder: into a container on a fd */

struct enc {   /* one thread feeds video, one audio; the muxer is shared (lock) */
    int fd; AVFormatContext *fmt; AVIOContext *io; pthread_mutex_t lock;
    AVCodecContext *x; AVStream *st;   /* video, or NULL */
    vaenc *va; uint8_t *params; int params_n, va_bad;   /* VA-API's, in its own process: x is only its description */
    struct SwsContext *sws; AVFrame *f; AVPacket *pkt; long frames; int64_t last_pts, bytes, max;   /* max: of the file, 0 none */
    AVCodecContext *ax; AVStream *ast; AVFrame *af; AVPacket *apkt; int fill; int64_t samples;   /* audio, or NULL */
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
/* bytes of the file so far: the samples plus the index the muxer still has to write */
static int64_t file_size(struct enc *s) { return s->bytes + 4096 + s->frames * 20 + (s->ax ? s->samples / s->af->nb_samples * 12 : 0); }
static int put(struct enc *s, AVCodecContext *x, AVStream *st, AVPacket *pkt) {   /* pkt is taken */
    av_packet_rescale_ts(pkt, x->time_base, st->time_base);
    pkt->stream_index = st->index;
    pthread_mutex_lock(&s->lock);
    if (s->max && file_size(s) + pkt->size > s->max) { pthread_mutex_unlock(&s->lock); av_packet_unref(pkt); return 0; }   /* the file is full: what the encoder still has is lost */
    s->bytes += pkt->size;
    int w = av_interleaved_write_frame(s->fmt, pkt);
    pthread_mutex_unlock(&s->lock);
    return w < 0 ? -1 : 0;
}
static int drain(struct enc *s, AVCodecContext *x, AVStream *st, AVPacket *pkt) {
    int r;
    while ((r = avcodec_receive_packet(x, pkt)) == 0) if (put(s, x, st, pkt) < 0) return -1;
    return r == AVERROR(EAGAIN) || r == AVERROR_EOF ? 0 : r;
}
/* of the VA-API encoder; before the file has its header: parameter sets, and the picture they came with, which is not recorded */
static void va_packet(void *u, const uint8_t *data, int32_t size, int64_t tag, int32_t flags) {
    struct enc *s = u;
    if (flags & VAENC_CONFIG) {
        if (!s->params && (s->params = av_mallocz(size + AV_INPUT_BUFFER_PADDING_SIZE))) { memcpy(s->params, data, size); s->params_n = size; }
        return;
    }
    if (!s->st) return;
    if (av_new_packet(s->pkt, size) < 0) { s->va_bad = 1; return; }
    memcpy(s->pkt->data, data, size);
    s->pkt->pts = s->pkt->dts = tag;
    if (flags & VAENC_KEY) s->pkt->flags |= AV_PKT_FLAG_KEY;
    if (put(s, s->x, s->st, s->pkt) < 0) s->va_bad = 1;
}
static void enc_free(struct enc *s) {
    if (s->f) av_frame_free(&s->f);
    if (s->af) av_frame_free(&s->af);
    av_packet_free(&s->pkt); av_packet_free(&s->apkt);
    vaenc_close(s->va); av_free(s->params);
    if (s->x) avcodec_free_context(&s->x);
    if (s->ax) avcodec_free_context(&s->ax);
    if (s->io) { av_freep(&s->io->buffer); avio_context_free(&s->io); }
    if (s->fmt) avformat_free_context(s->fmt);
    if (s->sws) sws_freeContext(s->sws);
    pthread_mutex_destroy(&s->lock);
    close(s->fd);
    free(s);
}
/* 0, or -1: this encoder cannot */
static int try_video(struct enc *s, const char *name, int w, int h, int fps, int bitrate) {
    const AVCodec *codec = avcodec_find_encoder_by_name(name);
    if (!codec) return -1;
    AVCodecContext *x = avcodec_alloc_context3(codec);
    x->width = w; x->height = h; x->pix_fmt = AV_PIX_FMT_YUV420P;
    x->time_base = (AVRational){1, 1000000};   /* microseconds: the camera's buffer timestamps */
    x->framerate = (AVRational){fps > 0 ? fps : 30, 1};
    x->bit_rate = bitrate > 0 ? bitrate : 2000000;
    x->gop_size = (fps > 0 ? fps : 30);   /* I-frame interval 1 s (MediaRecorder default) */
    x->max_b_frames = 0;
    x->colorspace = AVCOL_SPC_SMPTE170M; x->color_range = AVCOL_RANGE_MPEG;
    if (s->fmt->oformat->flags & AVFMT_GLOBALHEADER) x->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;
    if (!strcmp(name, "libx264")) { av_opt_set(x->priv_data, "preset", "veryfast", 0); av_opt_set(x->priv_data, "profile", "baseline", 0); }
    if (!strcmp(name, "libx265")) { av_opt_set(x->priv_data, "preset", "ultrafast", 0); av_opt_set(x->priv_data, "x265-params", "log-level=warning:pools=4", 0); }
    if (avcodec_open2(x, codec, NULL) < 0) { LOG("recorder: %s cannot do %dx%d", name, w, h); avcodec_free_context(&x); return -1; }
    s->x = x;
    return 0;
}
/* VA-API's (vaenc.h); 0, or -1: it cannot */
static int try_va(struct enc *s, int hevc, int w, int h, int fps, int bitrate) {
    if (getenv("WEGC_MEDIA_NO_VAAPI")) return -1;
    const vaenc_config c = {.hevc = hevc, .width = w, .height = h, .bitrate = bitrate > 0 ? bitrate : 2000000, .fps_milli = (fps > 0 ? fps : 30) * 1000, .gop = fps > 0 ? fps : 30,
        .profile = hevc ? AV_PROFILE_HEVC_MAIN : AV_PROFILE_H264_CONSTRAINED_BASELINE, .color_range = AVCOL_RANGE_MPEG, .color_primaries = AVCOL_PRI_UNSPECIFIED,
        .color_transfer = AVCOL_TRC_UNSPECIFIED, .color_matrix = AVCOL_SPC_SMPTE170M};
    if (!(s->va = vaenc_open(&c, va_packet, s))) return -1;
    if (hevc) {   /* its parameter sets come with a picture: a black one */
        const size_t y = (size_t)vaenc_pitch(&c) * h;
        memset(vaenc_picture(s->va), 16, y); memset(vaenc_picture(s->va) + y, 128, vaenc_out(&c) - y);
        if (vaenc_frame(s->va, 0, 0, 0) < 0 || vaenc_flush(s->va) < 0) s->params_n = 0;
    }
    AVCodecContext *x = s->params_n ? avcodec_alloc_context3(avcodec_find_encoder_by_name(hevc ? "hevc_vaapi" : "h264_vaapi")) : NULL;
    if (!x) { vaenc_close(s->va); s->va = NULL; av_freep(&s->params); return -1; }
    x->width = w; x->height = h; x->pix_fmt = AV_PIX_FMT_NV12; x->time_base = (AVRational){1, 1000000}; x->framerate = (AVRational){fps > 0 ? fps : 30, 1};
    x->bit_rate = c.bitrate; x->profile = c.profile; x->colorspace = AVCOL_SPC_SMPTE170M; x->color_range = AVCOL_RANGE_MPEG;
    x->extradata = s->params; x->extradata_size = s->params_n; s->params = NULL;
    s->x = x;
    return 0;
}
/* codec: MediaRecorder.VideoEncoder (0 DEFAULT and 2 H264, 5 HEVC); as MediaCodecList::findMatchingCodecs hardware first */
static int open_video(struct enc *s, int vcodec, int w, int h, int fps, int bitrate) {
    static const char *const avc[] = {"libx264", "libopenh264"}, *const hevc[] = {"libx265", NULL};
    const char *const *l = vcodec == 5 ? hevc : avc;
    try_va(s, vcodec == 5, w, h, fps, bitrate);
    for (int i = 0; i < 2 && l[i] && !s->x; i++) try_video(s, l[i], w, h, fps, bitrate);
    if (!s->x) { LOG("no encoder for video codec %d %dx%d", vcodec, w, h); return -1; }
    s->st = avformat_new_stream(s->fmt, NULL);
    avcodec_parameters_from_context(s->st->codecpar, s->x);
    if (vcodec == 5 && av_codec_get_id(s->fmt->oformat->codec_tag, MKTAG('h', 'v', 'c', '1'))) s->st->codecpar->codec_tag = MKTAG('h', 'v', 'c', '1');   /* as MPEG4Writer */
    s->st->time_base = s->x->time_base;
    s->f = av_frame_alloc(); s->f->format = s->x->pix_fmt; s->f->width = w; s->f->height = h; av_frame_get_buffer(s->f, 32);
    LOG("recorder: %s %dx%d %d fps %d bit/s", s->x->codec->name, w, h, fps, (int)s->x->bit_rate);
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
    LOG("recorder: %s %d Hz %d channel(s) %d bit/s", codec->name, rate, channels, (int)s->ax->bit_rate);
    return 0;
}

/* container: MediaRecorder.OutputFormat; w 0: no video; rate 0: no audio; bit rates in bit/s */
static jlong encOpen(JNIEnv *e, jclass k, jint fd, jint container, jint vcodec, jint w, jint h, jint fps, jint bitrate, jint acodec, jint rate, jint channels, jint abitrate) {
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
    if ((w > 0 && open_video(s, vcodec, w, h, fps, bitrate) < 0) || (rate > 0 && open_audio(s, acodec, rate, channels, abitrate, mux) < 0)
        || avformat_write_header(s->fmt, NULL) < 0) { LOG("cannot record into %s", mux); enc_free(s); return 0; }
    return (jlong)(intptr_t)s;
}
/* one RGBA frame (Image plane of the recorder's input surface); pts in microseconds since the first frame */
static jint encFrame(JNIEnv *e, jclass k, jlong h, jobject buf, jint stride, jint w, jint hh, jlong pts) {
    (void)k;
    struct enc *s = (struct enc *)(intptr_t)h;
    const uint8_t *src = (*e)->GetDirectBufferAddress(e, buf);
    if (!s || !src || pts <= s->last_pts) return -1;
    s->sws = sws_getCachedContext(s->sws, w, hh, AV_PIX_FMT_RGBA, s->x->width, s->x->height, s->f->format, SWS_BILINEAR, NULL, NULL, NULL);
    uint8_t *const *dst = s->f->data; const int *dls = s->f->linesize;
    uint8_t *vd[4] = {0}; int vl[4] = {0};
    if (s->va) {
        vl[0] = vl[1] = (s->x->width + 63) & ~63;   /* vaenc_pitch */
        vd[0] = vaenc_picture(s->va); vd[1] = vd[0] + (size_t)vl[0] * s->x->height;
        dst = vd; dls = vl;
    } else av_frame_make_writable(s->f);
    sws_scale(s->sws, (const uint8_t *const[]){src}, (const int[]){stride}, 0, hh, dst, dls);
    s->f->pts = pts; s->last_pts = pts;
    int r = s->va ? vaenc_frame(s->va, pts, pts, 0) < 0 || s->va_bad ? -1 : 0
        : avcodec_send_frame(s->x, s->f) < 0 || drain(s, s->x, s->st, s->pkt) < 0 ? -1 : 0;
    if (r) return r;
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
/* PCM 16 bit interleaved, n bytes; pts in microseconds of the first sample (-1: follows the one before); returns the peak (getMaxAmplitude) */
static jint encAudio(JNIEnv *e, jclass k, jlong h, jbyteArray pcm, jint n, jlong pts) {
    (void)k;
    struct enc *s = (struct enc *)(intptr_t)h;
    int ch = s->ax->ch_layout.nb_channels, peak = 0;
    if (pts >= 0) {   /* the first block, or the first one after a pause */
        int64_t at = av_rescale(pts, s->ax->sample_rate, 1000000) - s->fill;
        if (at > s->samples) s->samples = at;
    }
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
    if (s->va && s->frames) vaenc_drain(s->va);
    else if (s->x && s->frames) { avcodec_send_frame(s->x, NULL); drain(s, s->x, s->st, s->pkt); }
    av_write_trailer(s->fmt);
    avio_flush(s->io);
    long n = s->x ? s->frames : (long)s->samples;
    enc_free(s);
    return n;
}
static jlong encSize(JNIEnv *e, jclass k, jlong h) {
    (void)e; (void)k;
    struct enc *s = (struct enc *)(intptr_t)h;
    pthread_mutex_lock(&s->lock);
    jlong n = file_size(s);
    pthread_mutex_unlock(&s->lock);
    return n;
}
static void encMax(JNIEnv *e, jclass k, jlong h, jlong max) { (void)e; (void)k; ((struct enc *)(intptr_t)h)->max = max; }   /* setMaxFileSize */
static const JNINativeMethod enc_methods[] = {
    {"nEncSize", "(J)J", (void *)encSize}, {"nEncMax", "(JJ)V", (void *)encMax},
    {"nEncOpen", "(IIIIIIIIIII)J", (void *)encOpen}, {"nEncFrame", "(JLjava/nio/ByteBuffer;IIIJ)I", (void *)encFrame},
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
    if (!cam || (*e)->RegisterNatives(e, cam, cap_methods, sizeof cap_methods / sizeof cap_methods[0])) return JNI_ERR;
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
