/*
 * Codec components in the shape of Codec2 (C2Component): a component is configured, then takes work items (one input
 * buffer each: bytes, timestamp, flags) on its own thread and hands finished outputs (blocks) to its listener; flush
 * drops work and codec state. Today it runs in the app process on FFmpeg (libavcodec), video decoders with VA-API when
 * the process has the GPU (/dev/dri); the interface carries only bytes, formats and frames, so an out-of-process codec
 * service can take its place later.
 * Components (names as Codec2's c2.android.* ones, own vendor part):
 *   c2.wegc.vaapi.<x>.decoder  VA-API (hardware, listed only for profiles the VA driver decodes)
 *   c2.wegc.<x>.decoder        FFmpeg software
 *   c2.wegc.vaapi.<x>.encoder  VA-API (avc, hevc: hardware, listed only if the VA driver encodes it)
 *   c2.wegc.<x>.encoder        FFmpeg software (avc: libx264 or OpenH264, hevc: libx265 if FFmpeg has it, aac)
 * Decoders take Android's bitstream forms: H.264/HEVC Annex B with SPS/PPS as csd or BUFFER_FLAG_CODEC_CONFIG buffers,
 * AAC raw with the AudioSpecificConfig as csd-0, Opus with OpusHead. Video output: VAAPI frames (Surface mode), else
 * YUV420 bytes (I420; NV12 when COLOR_FormatYUV420SemiPlanar was asked for). Audio output: 16-bit PCM interleaved (or
 * float with pcm-encoding 4), as Codec2's software decoders.
 */
#include "media.h"
#include "hevc_params.h"
#include <errno.h>
#include <stdlib.h>
#include <string.h>
#include <libavutil/hwcontext.h>
#include <libavutil/hwcontext_vaapi.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
#include <libswresample/swresample.h>
#include <libswscale/swscale.h>
#include <va/va.h>

enum { COLOR_YUV420Planar = 19, COLOR_YUV420SemiPlanar = 21, COLOR_YUV420Flexible = 0x7F420888 };

/* ---------------- component list ---------------- */
static const struct { const char *tag, *mime; enum AVCodecID id; int video; VAProfile va; } kinds[] = {
    {"avc", "video/avc", AV_CODEC_ID_H264, 1, VAProfileH264High},
    {"hevc", "video/hevc", AV_CODEC_ID_HEVC, 1, VAProfileHEVCMain},
    {"vp9", "video/x-vnd.on2.vp9", AV_CODEC_ID_VP9, 1, VAProfileVP9Profile0},
    {"vp8", "video/x-vnd.on2.vp8", AV_CODEC_ID_VP8, 1, VAProfileVP8Version0_3},
    {"av1", "video/av01", AV_CODEC_ID_AV1, 1, VAProfileAV1Profile0},
    {"mpeg4", "video/mp4v-es", AV_CODEC_ID_MPEG4, 1, VAProfileNone},
    {"h263", "video/3gpp", AV_CODEC_ID_H263, 1, VAProfileNone},
    {"aac", "audio/mp4a-latm", AV_CODEC_ID_AAC, 0, VAProfileNone},
    {"mp3", "audio/mpeg", AV_CODEC_ID_MP3, 0, VAProfileNone},
    {"opus", "audio/opus", AV_CODEC_ID_OPUS, 0, VAProfileNone},
    {"vorbis", "audio/vorbis", AV_CODEC_ID_VORBIS, 0, VAProfileNone},
    {"flac", "audio/flac", AV_CODEC_ID_FLAC, 0, VAProfileNone},
    {"amrnb", "audio/3gpp", AV_CODEC_ID_AMR_NB, 0, VAProfileNone},
    {"amrwb", "audio/amr-wb", AV_CODEC_ID_AMR_WB, 0, VAProfileNone},
};
const char *mime_of(enum AVCodecID id) {
    for (size_t i = 0; i < sizeof kinds / sizeof *kinds; i++) if (kinds[i].id == id) return kinds[i].mime;
    if (id == AV_CODEC_ID_PCM_S16LE) return "audio/raw";
    return NULL;
}
enum AVCodecID codec_of_mime(const char *m) {
    for (size_t i = 0; m && i < sizeof kinds / sizeof *kinds; i++) if (!strcasecmp(kinds[i].mime, m)) return kinds[i].id;
    return AV_CODEC_ID_NONE;
}

static AVBufferRef *va_dev;   /* the process's VA-API device (render node), NULL without GPU */
static pthread_once_t va_once = PTHREAD_ONCE_INIT;
static VAProfile va_profiles[64]; static int va_nprofiles, va_avc_enc, va_hevc_enc;
static void va_probe(void) {
    if (getenv("WEGC_MEDIA_NO_VAAPI")) return;
    if (av_hwdevice_ctx_create(&va_dev, AV_HWDEVICE_TYPE_VAAPI, NULL, NULL, 0) < 0) { va_dev = NULL; MLOG("VA-API: no device"); return; }
    VADisplay dpy = ((AVVAAPIDeviceContext *)((AVHWDeviceContext *)va_dev->data)->hwctx)->display;
    VAProfile all[64]; int n = 0;
    if (vaQueryConfigProfiles(dpy, all, &n) != VA_STATUS_SUCCESS) n = 0;
    for (int i = 0; i < n && i < 64; i++) {
        VAEntrypoint ep[16]; int ne = 0;
        if (vaQueryConfigEntrypoints(dpy, all[i], ep, &ne) != VA_STATUS_SUCCESS) continue;
        for (int j = 0; j < ne; j++) if (ep[j] == VAEntrypointEncSlice || ep[j] == VAEntrypointEncSliceLP) {
            if (all[i] == VAProfileH264High) va_avc_enc = 1;
            if (all[i] == VAProfileHEVCMain) va_hevc_enc = 1;
        }
        for (int j = 0; j < ne; j++) if (ep[j] == VAEntrypointVLD) { va_profiles[va_nprofiles++] = all[i]; break; }
    }
    MLOG("VA-API: %s, %d decode profiles", vaQueryVendorString(dpy), va_nprofiles);
}
static int va_decodes(VAProfile p) {
    for (int i = 0; i < va_nprofiles; i++) if (va_profiles[i] == p) return 1;
    return 0;
}

static C2Desc descs[64]; static int ndescs;
static pthread_once_t list_once = PTHREAD_ONCE_INIT;
static char *dup_name(const char *a, const char *tag, const char *b) {
    char s[96]; snprintf(s, sizeof s, "%s%s%s", a, tag, b); return strdup(s);
}
static const AVCodec *find_encoder(enum AVCodecID id) {
    if (id == AV_CODEC_ID_H264) {
        const AVCodec *c = avcodec_find_encoder_by_name("libx264");
        return c ? c : avcodec_find_encoder_by_name("libopenh264");
    }
    if (id == AV_CODEC_ID_HEVC) return avcodec_find_encoder_by_name("libx265");
    if (id == AV_CODEC_ID_AAC) return avcodec_find_encoder_by_name("aac");
    return NULL;
}
static void build_list(void) {
    pthread_once(&va_once, va_probe);
    for (size_t i = 0; i < sizeof kinds / sizeof *kinds; i++)   /* hardware first, as vendor codecs come first on Android */
        if (va_dev && kinds[i].va != VAProfileNone && va_decodes(kinds[i].va) && avcodec_find_decoder(kinds[i].id))
            descs[ndescs++] = (C2Desc){dup_name("c2.wegc.vaapi.", kinds[i].tag, ".decoder"), kinds[i].mime, kinds[i].id, 0, 1, 1};
    for (size_t i = 0; i < sizeof kinds / sizeof *kinds; i++)
        if (avcodec_find_decoder(kinds[i].id))
            descs[ndescs++] = (C2Desc){dup_name("c2.wegc.", kinds[i].tag, ".decoder"), kinds[i].mime, kinds[i].id, 0, kinds[i].video, 0};
    if (va_dev && va_avc_enc && avcodec_find_encoder_by_name("h264_vaapi"))
        descs[ndescs++] = (C2Desc){"c2.wegc.vaapi.avc.encoder", "video/avc", AV_CODEC_ID_H264, 1, 1, 1};
    if (va_dev && va_hevc_enc && avcodec_find_encoder_by_name("hevc_vaapi"))
        descs[ndescs++] = (C2Desc){"c2.wegc.vaapi.hevc.encoder", "video/hevc", AV_CODEC_ID_HEVC, 1, 1, 1};
    for (size_t i = 0; i < sizeof kinds / sizeof *kinds; i++)
        if (find_encoder(kinds[i].id))
            descs[ndescs++] = (C2Desc){dup_name("c2.wegc.", kinds[i].tag, ".encoder"), kinds[i].mime, kinds[i].id, 1, kinds[i].video, 0};
}
int c2_list(const C2Desc **out) { pthread_once(&list_once, build_list); *out = descs; return ndescs; }
const C2Desc *c2_find(const char *name) {
    const C2Desc *d; int n = c2_list(&d);
    for (int i = 0; i < n; i++) if (!strcmp(d[i].name, name)) return &d[i];
    return NULL;
}

/* ---------------- component ---------------- */
typedef struct { int slot; uint8_t *data; int size; int64_t pts; uint32_t flags; } Work;
#define QCAP 512   /* MediaPlayer queues a demuxed stretch of video ahead of its clock */
struct C2Component {
    const C2Desc *d; C2Listener l;
    Fmt cfg; int surface;
    AVCodecContext *ctx; int opened, hw_on; const char *path;
    uint8_t *extra; int extra_len;   /* decoder: csd collected until the decoder opens */
    Work q[QCAP]; int qhead, qn;
    pthread_t th; int th_on; pthread_mutex_t m; pthread_cond_t cv; int quit, busy;
    AVPacket *pkt; AVFrame *fr, *sw;
    SwrContext *swr; int pcm_float;
    int color; int ow, oh; int64_t o_rate, o_ch;   /* output format sent */
    int64_t enc_samples, enc_pts0; uint8_t *pcm; int pcm_len;   /* audio encoder: PCM until a full frame */
    int force_key, fed;
};

static void extra_add(C2Component *c, const uint8_t *p, int n) {
    c->extra = av_realloc(c->extra, c->extra_len + n + AV_INPUT_BUFFER_PADDING_SIZE);
    memcpy(c->extra + c->extra_len, p, n); c->extra_len += n;
    memset(c->extra + c->extra_len, 0, AV_INPUT_BUFFER_PADDING_SIZE);
}

static enum AVPixelFormat pick_vaapi(AVCodecContext *ctx, const enum AVPixelFormat *f) {
    for (const enum AVPixelFormat *p = f; *p != AV_PIX_FMT_NONE; p++) if (*p == AV_PIX_FMT_VAAPI) return *p;
    MLOG("VA-API: profile not offered, software decoding");
    C2Component *c = ctx->opaque; c->hw_on = 0; c->path = "software";
    for (const enum AVPixelFormat *p = f; *p != AV_PIX_FMT_NONE; p++)
        if (!(av_pix_fmt_desc_get(*p)->flags & AV_PIX_FMT_FLAG_HWACCEL)) return *p;
    return AV_PIX_FMT_NONE;
}

static int open_decoder(C2Component *c) {
    const AVCodec *codec = avcodec_find_decoder(c->d->id);
    if (!codec) return -1;
    c->ctx = avcodec_alloc_context3(codec);
    c->ctx->opaque = c;
    c->ctx->pkt_timebase = (AVRational){1, 1000000};
    if (c->extra_len) {
        c->ctx->extradata = av_mallocz(c->extra_len + AV_INPUT_BUFFER_PADDING_SIZE);
        memcpy(c->ctx->extradata, c->extra, c->extra_len); c->ctx->extradata_size = c->extra_len;
    }
    c->path = "software";
    if (c->d->video) {
        c->ctx->width = fmt_int(&c->cfg, "width", 0); c->ctx->height = fmt_int(&c->cfg, "height", 0);
        if (c->d->hw) {
            pthread_once(&va_once, va_probe);
            if (va_dev) {
                c->ctx->hw_device_ctx = av_buffer_ref(va_dev); c->ctx->get_format = pick_vaapi;
                c->ctx->extra_hw_frames = 16;   /* frames the app and the renderer hold */
                c->hw_on = 1; c->path = "vaapi";
            } else MLOG("%s: no VA-API device, software decoding", c->d->name);
        }
        if (!c->hw_on) c->ctx->thread_count = 0;   /* FFmpeg picks the number of threads */
    } else {
        int rate = fmt_int(&c->cfg, "sample-rate", 0), ch = fmt_int(&c->cfg, "channel-count", 0);
        if (rate) c->ctx->sample_rate = rate;
        if (ch) av_channel_layout_default(&c->ctx->ch_layout, ch);
        c->pcm_float = fmt_int(&c->cfg, "pcm-encoding", 2) == 4;
    }
    if (avcodec_open2(c->ctx, codec, NULL) < 0) { MLOG("%s: avcodec_open2 failed", c->d->name); return -1; }
    c->opened = 1;
    MLOG("%s: decoder %s open (%s)", c->d->name, codec->name, c->path);
    return 0;
}

static int open_encoder(C2Component *c) {
    const AVCodec *codec = c->d->hw ? avcodec_find_encoder_by_name(c->d->id == AV_CODEC_ID_HEVC ? "hevc_vaapi" : "h264_vaapi") : find_encoder(c->d->id);
    if (!codec) return -1;
    AVCodecContext *x = c->ctx = avcodec_alloc_context3(codec);
    x->time_base = (AVRational){1, 1000000};
    x->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;   /* parameter sets as csd / CODEC_CONFIG output, as Android encoders */
    x->bit_rate = fmt_int(&c->cfg, "bitrate", c->d->video ? 2000000 : 128000);
    if (c->d->video) {
        x->width = fmt_int(&c->cfg, "width", 0); x->height = fmt_int(&c->cfg, "height", 0);
        x->pix_fmt = AV_PIX_FMT_YUV420P;
        double fps = fmt_float(&c->cfg, "frame-rate", 30);
        x->framerate = av_d2q(fps > 0 ? fps : 30, 1000);
        double iv = fmt_float(&c->cfg, "i-frame-interval", 1);
        x->gop_size = iv <= 0 ? 1 : (int)(iv * (fps > 0 ? fps : 30));
        x->max_b_frames = 0;   /* presentation order = decoding order (MediaMuxer writes dts = pts) */
        int prof = fmt_int(&c->cfg, "profile", 1);   /* AVCProfileBaseline 1, Main 2, High 8 */
        if (!strcmp(codec->name, "libx264")) {
            av_opt_set(x->priv_data, "preset", "veryfast", 0); av_opt_set(x->priv_data, "tune", "zerolatency", 0);
            av_opt_set(x->priv_data, "profile", prof == 8 ? "high" : prof == 2 ? "main" : "baseline", 0);
        }
        if (!strcmp(codec->name, "libx265")) {
            av_opt_set(x->priv_data, "preset", "ultrafast", 0); av_opt_set(x->priv_data, "tune", "zerolatency", 0);
            av_opt_set(x->priv_data, "x265-params", "log-level=warning:pools=4", 0);
        }
        c->color = fmt_int(&c->cfg, "color-format", COLOR_YUV420Flexible);
        if (c->d->hw) {
            x->pix_fmt = AV_PIX_FMT_VAAPI;
            x->profile = c->d->id == AV_CODEC_ID_HEVC ? AV_PROFILE_HEVC_MAIN : prof == 8 ? AV_PROFILE_H264_HIGH : prof == 2 ? AV_PROFILE_H264_MAIN : AV_PROFILE_H264_CONSTRAINED_BASELINE;
            av_opt_set(x->priv_data, "async_depth", "1", 0);   /* every frame's packet at once, as the software encoder's zerolatency */
            x->hw_frames_ctx = av_hwframe_ctx_alloc(va_dev);
            AVHWFramesContext *h = (AVHWFramesContext *)x->hw_frames_ctx->data;
            h->format = AV_PIX_FMT_VAAPI; h->sw_format = AV_PIX_FMT_NV12; h->width = x->width; h->height = x->height; h->initial_pool_size = 8;
            if (av_hwframe_ctx_init(x->hw_frames_ctx) < 0) { MLOG("%s: no VA-API surfaces", c->d->name); return -1; }
        }
    } else {
        x->sample_rate = fmt_int(&c->cfg, "sample-rate", 44100);
        av_channel_layout_default(&x->ch_layout, fmt_int(&c->cfg, "channel-count", 1));
        x->sample_fmt = AV_SAMPLE_FMT_FLTP;
        x->profile = AV_PROFILE_AAC_LOW;
    }
    uint8_t *params = NULL; int np = 0;
    if (c->d->hw && c->d->id == AV_CODEC_ID_HEVC) {   /* what the driver writes, from an encoder like this one */
        AVCodecContext *t = avcodec_alloc_context3(codec);
        t->time_base = x->time_base; t->flags = x->flags; t->bit_rate = x->bit_rate; t->width = x->width; t->height = x->height; t->pix_fmt = x->pix_fmt;
        t->framerate = x->framerate; t->gop_size = x->gop_size; t->max_b_frames = 0; t->profile = x->profile;
        av_opt_set(t->priv_data, "async_depth", "1", 0);
        t->hw_frames_ctx = av_buffer_ref(x->hw_frames_ctx);
        if (avcodec_open2(t, codec, NULL) == 0) np = hevc_written_params(t, &params);
        avcodec_free_context(&t);
    }
    if (avcodec_open2(x, codec, NULL) < 0) { MLOG("%s: avcodec_open2 failed", c->d->name); return -1; }
    if (np) { av_freep(&x->extradata); x->extradata = params; x->extradata_size = np; }
    if (!c->d->video) {
        AVChannelLayout in; av_channel_layout_default(&in, x->ch_layout.nb_channels);
        swr_alloc_set_opts2(&c->swr, &x->ch_layout, AV_SAMPLE_FMT_FLTP, x->sample_rate, &in, AV_SAMPLE_FMT_S16, x->sample_rate, 0, NULL);
        swr_init(c->swr);
    }
    c->opened = 1; c->path = c->d->hw ? "vaapi" : "software";
    MLOG("%s: encoder %s open %dx%d %d bit/s", c->d->name, codec->name, x->width, x->height, (int)x->bit_rate);
    /* output format with csd, then the parameter sets as the first (CODEC_CONFIG) output */
    Fmt o = {0};
    fmt_set_str(&o, "mime", c->d->mime);
    if (c->d->video) {
        fmt_set_int(&o, "width", x->width); fmt_set_int(&o, "height", x->height);
        /* Annex B extradata: csd-0 = SPS, csd-1 = PPS (each with its start code); HEVC: VPS, SPS, PPS in csd-0 */
        const uint8_t *e = x->extradata; int n = x->extradata_size, k = 0, start[8], cnt = 0;
        for (int i = 0; i + 3 < n && cnt < 8; i++)
            if (e[i] == 0 && e[i + 1] == 0 && (e[i + 2] == 1 || (e[i + 2] == 0 && e[i + 3] == 1))) { start[cnt++] = i; i += 2; }
        if (c->d->id == AV_CODEC_ID_HEVC && n > 0) fmt_set_buf(&o, "csd-0", e, n);
        else for (k = 0; k < cnt && k < 2; k++) {
            char key[8]; snprintf(key, sizeof key, "csd-%d", k);
            fmt_set_buf(&o, key, e + start[k], (k + 1 < cnt ? start[k + 1] : n) - start[k]);
        }
    } else {
        fmt_set_int(&o, "sample-rate", x->sample_rate); fmt_set_int(&o, "channel-count", x->ch_layout.nb_channels);
        if (x->extradata_size) fmt_set_buf(&o, "csd-0", x->extradata, x->extradata_size);
    }
    if (c->l.on_format) c->l.on_format(c->l.u, &o);
    fmt_free(&o);
    if (x->extradata_size) {
        C2Block b = {0}; b.data = malloc(x->extradata_size); memcpy(b.data, x->extradata, x->extradata_size);
        b.size = x->extradata_size; b.flags = C2_FLAG_CONFIG;
        c->l.on_output(c->l.u, &b);
    }
    return 0;
}

/* decoded video frame -> YUV420 bytes (I420, or NV12 for COLOR_FormatYUV420SemiPlanar) */
static int frame_bytes(C2Component *c, AVFrame *f, uint8_t **out) {
    int w = f->width, h = f->height, nv12 = c->color == COLOR_YUV420SemiPlanar;
    enum AVPixelFormat want = nv12 ? AV_PIX_FMT_NV12 : AV_PIX_FMT_YUV420P;
    int size = av_image_get_buffer_size(want, w, h, 1);
    *out = malloc(size);
    uint8_t *dst[4]; int ls[4];
    av_image_fill_arrays(dst, ls, *out, want, w, h, 1);
    if (f->format == want) av_image_copy(dst, ls, (const uint8_t **)f->data, f->linesize, want, w, h);
    else {
        struct SwsContext *s = sws_getContext(w, h, f->format, w, h, want, SWS_POINT, NULL, NULL, NULL);
        sws_scale(s, (const uint8_t *const *)f->data, f->linesize, 0, h, dst, ls);
        sws_freeContext(s);
    }
    return size;
}

static void video_format(C2Component *c, AVFrame *f) {
    if (c->ow == f->width && c->oh == f->height) return;
    c->ow = f->width; c->oh = f->height;
    Fmt o = {0};
    fmt_set_str(&o, "mime", "video/raw");
    fmt_set_int(&o, "width", f->width); fmt_set_int(&o, "height", f->height);
    fmt_set_int(&o, "stride", f->width); fmt_set_int(&o, "slice-height", f->height);
    fmt_set_int(&o, "crop-left", 0); fmt_set_int(&o, "crop-top", 0);
    fmt_set_int(&o, "crop-right", f->width - 1); fmt_set_int(&o, "crop-bottom", f->height - 1);
    fmt_set_int(&o, "color-format", c->surface ? 0x7F000789 /* COLOR_FormatSurface */ : c->color);
    fmt_set_int(&o, "color-range", f->color_range == AVCOL_RANGE_JPEG ? 1 : 2);   /* MediaFormat.COLOR_RANGE_FULL/LIMITED */
    fmt_set_int(&o, "color-standard", f->colorspace == AVCOL_SPC_BT709 ? 1 : f->colorspace == AVCOL_SPC_BT2020_NCL ? 6 : 4);
    fmt_set_int(&o, "color-transfer", f->color_trc == AVCOL_TRC_SMPTE2084 ? 6 : f->color_trc == AVCOL_TRC_ARIB_STD_B67 ? 7 : 3);
    int64_t dur = fmt_int(&c->cfg, "durationUs", -1);
    if (dur > 0) fmt_set_long(&o, "durationUs", dur);
    if (c->l.on_format) c->l.on_format(c->l.u, &o);
    fmt_free(&o);
}

static void audio_out(C2Component *c, AVFrame *f) {
    int ch = f->ch_layout.nb_channels;
    if (!c->swr || c->o_rate != f->sample_rate || c->o_ch != ch) {
        swr_free(&c->swr);
        swr_alloc_set_opts2(&c->swr, &f->ch_layout, c->pcm_float ? AV_SAMPLE_FMT_FLT : AV_SAMPLE_FMT_S16, f->sample_rate,
                            &f->ch_layout, f->format, f->sample_rate, 0, NULL);
        swr_init(c->swr);
        c->o_rate = f->sample_rate; c->o_ch = ch;
        Fmt o = {0};
        fmt_set_str(&o, "mime", "audio/raw");
        fmt_set_int(&o, "sample-rate", f->sample_rate); fmt_set_int(&o, "channel-count", ch);
        fmt_set_int(&o, "pcm-encoding", c->pcm_float ? 4 : 2);
        if (c->l.on_format) c->l.on_format(c->l.u, &o);
        fmt_free(&o);
    }
    int bps = c->pcm_float ? 4 : 2, n = swr_get_out_samples(c->swr, f->nb_samples);
    C2Block b = {0};
    b.data = malloc((size_t)n * ch * bps);
    uint8_t *o[1] = {b.data};
    int got = swr_convert(c->swr, o, n, (const uint8_t **)f->extended_data, f->nb_samples);
    if (got <= 0) { free(b.data); return; }
    b.size = got * ch * bps;
    b.pts_us = f->best_effort_timestamp != AV_NOPTS_VALUE ? f->best_effort_timestamp : f->pts;
    c->l.on_output(c->l.u, &b);
}

static void receive_frames(C2Component *c) {
    while (avcodec_receive_frame(c->ctx, c->fr) == 0) {
        AVFrame *f = c->fr;
        if (c->d->video) {
            if (f->format == AV_PIX_FMT_VAAPI && !c->surface) {   /* ByteBuffer mode on a VA-API decoder: download */
                av_frame_unref(c->sw);
                if (av_hwframe_transfer_data(c->sw, f, 0) < 0) { av_frame_unref(f); continue; }
                av_frame_copy_props(c->sw, f);
                av_frame_unref(f); f = c->sw;
            }
            video_format(c, f);
            C2Block b = {0};
            b.pts_us = f->best_effort_timestamp != AV_NOPTS_VALUE ? f->best_effort_timestamp : f->pts;
            if (f->flags & AV_FRAME_FLAG_KEY) b.flags |= C2_FLAG_KEY;
            if (c->surface) { b.frame = av_frame_alloc(); av_frame_move_ref(b.frame, f); }
            else { b.size = frame_bytes(c, f, &b.data); av_frame_unref(f); }
            c->l.on_output(c->l.u, &b);
        } else { audio_out(c, f); av_frame_unref(f); }
    }
}

static void receive_packets(C2Component *c) {
    while (avcodec_receive_packet(c->ctx, c->pkt) == 0) {
        C2Block b = {0};
        b.data = malloc(c->pkt->size); memcpy(b.data, c->pkt->data, c->pkt->size); b.size = c->pkt->size;
        b.pts_us = c->pkt->pts; if (c->pkt->flags & AV_PKT_FLAG_KEY) b.flags |= C2_FLAG_KEY;
        av_packet_unref(c->pkt);
        c->l.on_output(c->l.u, &b);
    }
}

static void eos_block(C2Component *c) { C2Block b = {0}; b.flags = C2_FLAG_EOS; c->l.on_output(c->l.u, &b); }

static void encode(C2Component *c, Work *w) {
    AVCodecContext *x = c->ctx;
    if (c->d->video) {
        if (w->size > 0) {
            AVFrame *f = c->fr; av_frame_unref(f);
            enum AVPixelFormat in = c->color == COLOR_YUV420SemiPlanar ? AV_PIX_FMT_NV12 : AV_PIX_FMT_YUV420P, want = c->d->hw ? AV_PIX_FMT_NV12 : AV_PIX_FMT_YUV420P;
            f->format = want; f->width = x->width; f->height = x->height;
            av_frame_get_buffer(f, 0);
            uint8_t *src[4]; int ls[4];
            av_image_fill_arrays(src, ls, w->data, in, x->width, x->height, 1);
            if (in == want) av_image_copy(f->data, f->linesize, (const uint8_t **)src, ls, want, x->width, x->height);
            else {
                struct SwsContext *s = sws_getContext(x->width, x->height, in, x->width, x->height, want, SWS_POINT, NULL, NULL, NULL);
                sws_scale(s, (const uint8_t *const *)src, ls, 0, x->height, f->data, f->linesize); sws_freeContext(s);
            }
            if (c->d->hw) {
                AVFrame *hf = av_frame_alloc();
                if (av_hwframe_get_buffer(x->hw_frames_ctx, hf, 0) < 0 || av_hwframe_transfer_data(hf, f, 0) < 0) { av_frame_free(&hf); c->l.on_error(c->l.u, -1); return; }
                av_frame_unref(f); av_frame_move_ref(f, hf); av_frame_free(&hf);
            }
            f->pts = w->pts;
            if (c->force_key) { f->pict_type = AV_PICTURE_TYPE_I; c->force_key = 0; } else f->pict_type = AV_PICTURE_TYPE_NONE;
            avcodec_send_frame(x, f);
            c->fed = 1;
            receive_packets(c);
        }
    } else if (w->size > 0) {   /* PCM 16-bit interleaved, frames of frame_size samples */
        int ch = x->ch_layout.nb_channels, fs = x->frame_size ? x->frame_size : 1024, bpf = 2 * ch;
        if (c->pcm_len == 0) c->enc_pts0 = w->pts - c->enc_samples * 1000000 / x->sample_rate;
        c->pcm = realloc(c->pcm, c->pcm_len + w->size); memcpy(c->pcm + c->pcm_len, w->data, w->size); c->pcm_len += w->size;
        int off = 0;
        while (c->pcm_len - off >= fs * bpf) {
            AVFrame *f = c->fr; av_frame_unref(f);
            f->nb_samples = fs; f->format = AV_SAMPLE_FMT_FLTP; av_channel_layout_copy(&f->ch_layout, &x->ch_layout);
            f->sample_rate = x->sample_rate; av_frame_get_buffer(f, 0);
            const uint8_t *in[1] = {c->pcm + off};
            swr_convert(c->swr, f->extended_data, fs, in, fs);
            f->pts = c->enc_pts0 + c->enc_samples * 1000000 / x->sample_rate;
            c->enc_samples += fs; off += fs * bpf;
            avcodec_send_frame(x, f);
            receive_packets(c);
        }
        memmove(c->pcm, c->pcm + off, c->pcm_len - off); c->pcm_len -= off;
    }
    if (w->flags & C2_FLAG_EOS) {
        if (c->fed || !c->d->video) { avcodec_send_frame(x, NULL); receive_packets(c); }   /* h264_vaapi crashes on a flush without frames */
        eos_block(c);
    }
}

static void process(C2Component *c, Work *w) {
    if (c->d->encoder) {
        if (!c->opened && open_encoder(c) < 0) { c->l.on_error(c->l.u, -1); return; }
        encode(c, w);
        return;
    }
    if (w->flags & C2_FLAG_CONFIG) {   /* codec-specific data: extradata before the decoder opens, in-band afterwards */
        if (!c->opened) { extra_add(c, w->data, w->size); return; }
        if (c->d->id != AV_CODEC_ID_H264 && c->d->id != AV_CODEC_ID_HEVC) return;
    }
    if (!c->opened && (w->size > 0 || !(w->flags & C2_FLAG_EOS)) && open_decoder(c) < 0) { c->l.on_error(c->l.u, -1); return; }
    if (w->size > 0) {
        av_packet_unref(c->pkt);
        av_new_packet(c->pkt, w->size); memcpy(c->pkt->data, w->data, w->size);
        c->pkt->pts = c->pkt->dts = w->pts;
        if (w->flags & C2_FLAG_KEY) c->pkt->flags |= AV_PKT_FLAG_KEY;
        int r;
        while ((r = avcodec_send_packet(c->ctx, c->pkt)) == AVERROR(EAGAIN)) receive_frames(c);
        av_packet_unref(c->pkt);
        receive_frames(c);
    }
    if (w->flags & C2_FLAG_EOS) {
        if (c->opened) {
            avcodec_send_packet(c->ctx, NULL);
            receive_frames(c);
            avcodec_flush_buffers(c->ctx);   /* ready for more input after the app's flush */
        }
        eos_block(c);
    }
}

static void *run(void *u) {
    C2Component *c = u;
    pthread_mutex_lock(&c->m);
    for (;;) {
        while (!c->quit && c->qn == 0) pthread_cond_wait(&c->cv, &c->m);
        if (c->quit) break;
        Work w = c->q[c->qhead]; c->qhead = (c->qhead + 1) % QCAP; c->qn--;
        c->busy = 1;
        pthread_mutex_unlock(&c->m);
        if (c->l.on_input_done) c->l.on_input_done(c->l.u, w.slot);   /* the data is ours now (copied in c2_queue) */
        process(c, &w);
        free(w.data);
        pthread_mutex_lock(&c->m);
        c->busy = 0; pthread_cond_broadcast(&c->cv);
    }
    pthread_mutex_unlock(&c->m);
    media_detach();
    return NULL;
}

C2Component *c2_create(const C2Desc *d, const C2Listener *l) {
    C2Component *c = calloc(1, sizeof *c);
    c->d = d; c->l = *l; c->color = COLOR_YUV420Flexible; c->path = "none";
    pthread_mutex_init(&c->m, NULL); pthread_cond_init(&c->cv, NULL);
    c->pkt = av_packet_alloc(); c->fr = av_frame_alloc(); c->sw = av_frame_alloc();
    return c;
}
int c2_config(C2Component *c, const Fmt *f, int surface) {
    fmt_free(&c->cfg); fmt_copy(&c->cfg, f); c->surface = surface;
    if (!c->d->encoder) {
        int col = fmt_int(f, "color-format", COLOR_YUV420Flexible);
        c->color = col == COLOR_YUV420SemiPlanar || col == COLOR_YUV420Planar ? col : COLOR_YUV420Flexible;
        c->extra_len = 0;
        for (int i = 0; i < 4; i++) {   /* csd-0..3 in order (H.264: SPS, PPS) */
            char k[8]; snprintf(k, sizeof k, "csd-%d", i);
            const Kv *v = fmt_get(f, k);
            if (v && v->type == KV_BUF) extra_add(c, v->b, v->blen);
        }
    } else if (c->d->video && (!fmt_int(f, "width", 0) || !fmt_int(f, "height", 0))) return -1;
    return 0;
}
int c2_start(C2Component *c) {
    if (c->th_on) return 0;
    c->quit = 0;
    if (c->d->encoder && !c->opened) {   /* encoders announce their format (csd) right away, as Android's do */
        if (open_encoder(c) < 0) return -1;
    }
    pthread_create(&c->th, NULL, run, c); c->th_on = 1;
    return 0;
}
int c2_queue(C2Component *c, int slot, const uint8_t *data, int size, int64_t pts_us, uint32_t flags) {
    Work w = {slot, NULL, size, pts_us, flags};
    if (size > 0) { w.data = malloc(size); memcpy(w.data, data, size); }
    pthread_mutex_lock(&c->m);
    if (c->qn == QCAP) { pthread_mutex_unlock(&c->m); free(w.data); return -1; }
    c->q[(c->qhead + c->qn) % QCAP] = w; c->qn++;
    pthread_cond_broadcast(&c->cv);
    pthread_mutex_unlock(&c->m);
    return 0;
}
int c2_pending(C2Component *c) { pthread_mutex_lock(&c->m); int n = c->qn; pthread_mutex_unlock(&c->m); return n; }
void c2_request_sync(C2Component *c) { c->force_key = 1; }
static void drop_queue(C2Component *c) {
    while (c->qn) { free(c->q[c->qhead].data); c->qhead = (c->qhead + 1) % QCAP; c->qn--; }
}
/* the listener must not block in on_output while this runs (MediaCodec's flush releases its waiters first) */
void c2_flush(C2Component *c) {
    pthread_mutex_lock(&c->m);
    drop_queue(c);
    while (c->busy) pthread_cond_wait(&c->cv, &c->m);
    if (c->opened) avcodec_flush_buffers(c->ctx);
    c->pcm_len = 0;
    pthread_mutex_unlock(&c->m);
}
void c2_stop(C2Component *c) {
    pthread_mutex_lock(&c->m);
    drop_queue(c); c->quit = 1; pthread_cond_broadcast(&c->cv);
    pthread_mutex_unlock(&c->m);
    if (c->th_on) { pthread_join(c->th, NULL); c->th_on = 0; }
    if (c->ctx) avcodec_free_context(&c->ctx);
    swr_free(&c->swr);
    c->opened = 0; c->hw_on = 0; c->fed = 0; c->ow = c->oh = 0; c->o_rate = c->o_ch = 0; c->enc_samples = 0; c->pcm_len = 0;
}
void c2_release(C2Component *c) {
    c2_stop(c);
    av_packet_free(&c->pkt); av_frame_free(&c->fr); av_frame_free(&c->sw);
    av_free(c->extra); free(c->pcm); fmt_free(&c->cfg);
    free(c);
}
const char *c2_path(C2Component *c) { return c->path; }
