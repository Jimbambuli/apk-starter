/*
 * The codec layer (wegc_codec.h): FFmpeg in the app process, video with VA-API when the process has the GPU (/dev/dri). On it
 * stand the Codec2 components of vendor/weg-c/media (MediaCodec, AMediaCodec) and the picture of MediaPlayer (media_render.c).
 * Names as Codec2's c2.android.* ones, own vendor part:
 *   c2.wegc.vaapi.<x>.decoder  VA-API (hardware, listed only for profiles the VA driver decodes)
 *   c2.wegc.<x>.decoder        FFmpeg software
 *   c2.wegc.vaapi.<x>.encoder  VA-API (avc, hevc: listed only if the VA driver encodes it; what it does not encode: software), in a process of its own (vaenc.h)
 *   c2.wegc.<x>.encoder        FFmpeg software (avc: libx264 or OpenH264, hevc: libx265 if FFmpeg has it, aac ...)
 * Decoders take Android's bitstream forms: H.264/HEVC Annex B with SPS/PPS as csd or BUFFER_FLAG_CODEC_CONFIG buffers,
 * AAC raw with the AudioSpecificConfig as csd-0, Opus with OpusHead.
 */
#include "media.h"
#include "vaenc.h"
#include <drm_fourcc.h>
#include <errno.h>
#include <stdlib.h>
#include <string.h>
#include <libavutil/hwcontext.h>
#include <libavutil/hwcontext_vaapi.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
#include <libavutil/pixdesc.h>
#include <libswresample/swresample.h>
#include <libswscale/swscale.h>
#include <va/va.h>
#include <va/va_drmcommon.h>
#include <va/va_vpp.h>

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
    {"g711.alaw", "audio/g711-alaw", AV_CODEC_ID_PCM_ALAW, 0, VAProfileNone},
    {"g711.mlaw", "audio/g711-mlaw", AV_CODEC_ID_PCM_MULAW, 0, VAProfileNone},
    {"gsm", "audio/gsm", AV_CODEC_ID_GSM_MS, 0, VAProfileNone},
    {"raw", "audio/raw", AV_CODEC_ID_PCM_S16LE, 0, VAProfileNone},
};
#define KINDS (int)(sizeof kinds / sizeof *kinds)

static AVBufferRef *va_dev;   /* the process's VA-API device (render node), NULL without GPU */
static pthread_once_t va_once = PTHREAD_ONCE_INIT;
static VAProfile va_profiles[64]; static int va_nprofiles, va_avc_enc, va_hevc_enc;
static VADisplay va_display(void) { return ((AVVAAPIDeviceContext *)((AVHWDeviceContext *)va_dev->data)->hwctx)->display; }
static void va_probe(void) {
    if (getenv("WEGC_MEDIA_NO_VAAPI")) return;
    if (av_hwdevice_ctx_create(&va_dev, AV_HWDEVICE_TYPE_VAAPI, NULL, NULL, 0) < 0) { va_dev = NULL; MLOG("VA-API: no device"); return; }
    VADisplay dpy = va_display();
    VAProfile all[64]; int n = 0;
    if (vaMaxNumProfiles(dpy) > 64 || vaQueryConfigProfiles(dpy, all, &n) != VA_STATUS_SUCCESS) n = 0;
    for (int i = 0; i < n; i++) {
        VAEntrypoint ep[32]; int ne = 0;
        if (vaMaxNumEntrypoints(dpy) > 32 || vaQueryConfigEntrypoints(dpy, all[i], ep, &ne) != VA_STATUS_SUCCESS) continue;
        for (int j = 0; j < ne; j++) if (ep[j] == VAEntrypointEncSlice) {
            if (all[i] == VAProfileH264ConstrainedBaseline) va_avc_enc = 1;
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

static wegc_codec_desc descs[96]; static int ndescs;
static pthread_once_t list_once = PTHREAD_ONCE_INIT;
static void add(const char *a, int kind, const char *b, int encoder, int hw) {
    char s[96]; snprintf(s, sizeof s, "%s%s%s", a, kinds[kind].tag, b);
    descs[ndescs++] = (wegc_codec_desc){strdup(s), kinds[kind].mime, kind, encoder, kinds[kind].video, hw};
}
static const AVCodec *find_encoder(enum AVCodecID id) {
    const AVCodec *c = NULL;
    switch (id) {
    case AV_CODEC_ID_H264: c = avcodec_find_encoder_by_name("libx264"); return c ? c : avcodec_find_encoder_by_name("libopenh264");
    case AV_CODEC_ID_HEVC: return avcodec_find_encoder_by_name("libx265");
    case AV_CODEC_ID_VP8: return avcodec_find_encoder_by_name("libvpx");
    case AV_CODEC_ID_VP9: return avcodec_find_encoder_by_name("libvpx-vp9");
    case AV_CODEC_ID_MPEG4: return avcodec_find_encoder_by_name("mpeg4");
    case AV_CODEC_ID_AAC: return avcodec_find_encoder_by_name("aac");
    case AV_CODEC_ID_OPUS: return avcodec_find_encoder_by_name("libopus");
    case AV_CODEC_ID_FLAC: return avcodec_find_encoder_by_name("flac");
    case AV_CODEC_ID_AMR_NB: return avcodec_find_encoder_by_name("libopencore_amrnb");
    case AV_CODEC_ID_AMR_WB: return avcodec_find_encoder_by_name("libvo_amrwbenc");
    default: return NULL;
    }
}
/* VA-API is in FFmpeg's own decoders (AV1's does nothing else) */
static const AVCodec *find_decoder(enum AVCodecID id, int hw) {
    void *it = NULL; const AVCodec *c;
    if (!hw) return avcodec_find_decoder(id);
    while ((c = av_codec_iterate(&it))) {
        const AVCodecHWConfig *h;
        if (c->id == id && av_codec_is_decoder(c))
            for (int i = 0; (h = avcodec_get_hw_config(c, i)); i++)
                if (h->device_type == AV_HWDEVICE_TYPE_VAAPI && h->methods & AV_CODEC_HW_CONFIG_METHOD_HW_DEVICE_CTX) return c;
    }
    return NULL;
}
static void build_list(void) {
    pthread_once(&va_once, va_probe);
    for (int i = 0; i < KINDS; i++)
        if (va_dev && kinds[i].va != VAProfileNone && va_decodes(kinds[i].va) && find_decoder(kinds[i].id, 1)) add("c2.wegc.vaapi.", i, ".decoder", 0, 1);
    for (int i = 0; i < KINDS; i++) if (avcodec_find_decoder(kinds[i].id)) add("c2.wegc.", i, ".decoder", 0, 0);
    if (va_avc_enc && avcodec_find_encoder_by_name("h264_vaapi")) add("c2.wegc.vaapi.", 0, ".encoder", 1, 1);
    if (va_hevc_enc && avcodec_find_encoder_by_name("hevc_vaapi")) add("c2.wegc.vaapi.", 1, ".encoder", 1, 1);
    for (int i = 0; i < KINDS; i++) if (find_encoder(kinds[i].id)) add("c2.wegc.", i, ".encoder", 1, 0);
}
int wegc_codec_list(const wegc_codec_desc **out) { pthread_once(&list_once, build_list); *out = descs; return ndescs; }
const wegc_codec_desc *codec_desc_of(int av_id) {   /* decoder of an FFmpeg codec, VA-API first */
    const wegc_codec_desc *d; int n = wegc_codec_list(&d);
    for (int i = 0; i < n; i++) if (!d[i].encoder && (int)kinds[d[i].id].id == av_id) return &d[i];
    return NULL;
}

/* ---------------- a codec ---------------- */
struct wegc_codec {
    const wegc_codec_desc *d; wegc_codec_config c; wegc_codec_sink s;
    AVCodecContext *ctx; int opened;
    vaenc *va; vaenc_config vc;   /* VA-API encoder, instead of ctx */
    uint8_t *extra; int extra_len;   /* decoder: csd collected until the decoder opens */
    AVPacket *pkt; AVFrame *fr;
    SwrContext *swr; int o_rate, o_ch, o_fmt;
    struct SwsContext *sws;
    uint8_t *pcm; int pcm_len; int64_t enc_samples; uint64_t enc_tag;   /* audio encoder: PCM until a full frame */
    int force_key, fed, headers;
};
static enum AVCodecID id_of(const wegc_codec *k) { return kinds[k->d->id].id; }

static int extra_add(wegc_codec *k, const uint8_t *p, int n) {
    if (n <= 0 || k->extra_len + n > 1 << 20) return -1;
    uint8_t *e = av_realloc(k->extra, k->extra_len + n + AV_INPUT_BUFFER_PADDING_SIZE);
    if (!e) return -1;
    k->extra = e;
    memcpy(e + k->extra_len, p, n); k->extra_len += n;
    memset(e + k->extra_len, 0, AV_INPUT_BUFFER_PADDING_SIZE);
    return 0;
}

static enum AVPixelFormat pick_vaapi(AVCodecContext *ctx, const enum AVPixelFormat *f) {
    (void)ctx;
    for (const enum AVPixelFormat *p = f; *p != AV_PIX_FMT_NONE; p++) if (*p == AV_PIX_FMT_VAAPI) return *p;
    MLOG("VA-API: profile not offered, software decoding");
    for (const enum AVPixelFormat *p = f; *p != AV_PIX_FMT_NONE; p++)
        if (!(av_pix_fmt_desc_get(*p)->flags & AV_PIX_FMT_FLAG_HWACCEL)) return *p;
    return AV_PIX_FMT_NONE;
}

static int open_decoder(wegc_codec *k) {
    const AVCodec *codec = find_decoder(id_of(k), k->d->hw && va_dev);
    if (!codec) return -1;
    AVCodecContext *x = k->ctx = avcodec_alloc_context3(codec);
    if (!x) return -1;
    x->pkt_timebase = (AVRational){1, 1000000};
    x->flags |= AV_CODEC_FLAG_COPY_OPAQUE;   /* packet -> frame: the tag */
    if (k->extra_len && !k->c.adts) {
        x->extradata = av_mallocz(k->extra_len + AV_INPUT_BUFFER_PADDING_SIZE);
        if (!x->extradata) return -1;
        memcpy(x->extradata, k->extra, k->extra_len); x->extradata_size = k->extra_len;
    }
    int hw = 0;
    if (k->d->video) {
        x->width = k->c.width; x->height = k->c.height;
        if (k->d->hw && va_dev) {
            x->hw_device_ctx = av_buffer_ref(va_dev); x->get_format = pick_vaapi;
            x->extra_hw_frames = 16;   /* frames the renderer holds */
            hw = 1;
        }
        if (!hw) { x->thread_count = 4; x->thread_type = FF_THREAD_SLICE; }   /* a picture comes out with its input: apps count on it */
        if (!strcmp(codec->name, "libdav1d")) av_opt_set_int(x->priv_data, "max_frame_delay", 1, 0);
    } else {
        if (k->c.rate > 0) x->sample_rate = k->c.rate;
        if (k->c.channels > 0) av_channel_layout_default(&x->ch_layout, k->c.channels);
        if (id_of(k) == AV_CODEC_ID_GSM_MS) x->block_align = 65;
    }
    if (avcodec_open2(x, codec, NULL) < 0) { MLOG("%s: avcodec_open2 failed", k->d->name); return -1; }
    k->opened = 1;
    MLOG("%s: decoder %s open (%s)", k->d->name, codec->name, hw ? "vaapi" : "software");
    return 0;
}

static int gop_of(const wegc_codec_config *c, double fps) { return c->intra_refresh > 0 ? c->intra_refresh : c->key_interval_s < 0 ? 1 << 20 : c->key_interval_s == 0 ? 1 : FFMAX(1, (int)FFMIN(1 << 20, c->key_interval_s * fps + 0.5)); }
static void va_packet(void *u, const uint8_t *data, int32_t size, int64_t tag, int32_t flags);
static int open_va_encoder(wegc_codec *k) {
    const wegc_codec_config *c = &k->c;
    const double fps = c->fps > 0 ? c->fps : 30;
    const int hevc = id_of(k) == AV_CODEC_ID_HEVC;
    k->vc = (vaenc_config){.hevc = hevc, .width = c->width, .height = c->height, .bitrate = c->bitrate, .fps_milli = (int32_t)(fps * 1000), .gop = gop_of(c, fps),
        .profile = hevc ? AV_PROFILE_HEVC_MAIN : c->profile == AV_PROFILE_H264_HIGH || c->profile == AV_PROFILE_H264_MAIN ? c->profile : AV_PROFILE_H264_CONSTRAINED_BASELINE,
        .level = hevc ? 0 : c->level, .cbr = c->constant_bitrate, .color_range = c->color_range < 0 ? AVCOL_RANGE_UNSPECIFIED : c->color_range ? AVCOL_RANGE_JPEG : AVCOL_RANGE_MPEG,
        .color_primaries = c->color_primaries < 0 ? AVCOL_PRI_UNSPECIFIED : c->color_primaries, .color_transfer = c->color_transfer < 0 ? AVCOL_TRC_UNSPECIFIED : c->color_transfer,
        .color_matrix = c->color_matrix < 0 ? AVCOL_SPC_UNSPECIFIED : c->color_matrix};
    if (!(k->va = vaenc_open(&k->vc, va_packet, k))) { MLOG("%s: no VA-API encoder for %dx%d, software", k->d->name, c->width, c->height); return -1; }
    MLOG("%s: encoder %s_vaapi open %dx%d %d bit/s", k->d->name, hevc ? "hevc" : "h264", c->width, c->height, c->bitrate);
    return 0;
}
static int open_encoder(wegc_codec *k) {
    const wegc_codec_config *c = &k->c;
    const AVCodec *codec = find_encoder(id_of(k));
    if (!codec) return -1;
    AVCodecContext *x = k->ctx = avcodec_alloc_context3(codec);
    if (!x) return -1;
    x->time_base = codec->id == AV_CODEC_ID_MPEG4 ? (AVRational){1, 60000} : (AVRational){1, 1000000};   /* its denominator has 16 bits */
    if (codec->capabilities & AV_CODEC_CAP_ENCODER_REORDERED_OPAQUE) x->flags |= AV_CODEC_FLAG_COPY_OPAQUE;   /* the tag */
    if (id_of(k) != AV_CODEC_ID_AMR_NB && id_of(k) != AV_CODEC_ID_AMR_WB) x->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;   /* parameter sets as csd */
    x->bit_rate = c->bitrate;
    if (k->d->video) {
        if (c->width <= 0 || c->height <= 0) return -1;
        x->width = c->width; x->height = c->height;
        x->pix_fmt = codec->id == AV_CODEC_ID_HEVC && c->profile == AV_PROFILE_HEVC_MAIN_10 ? AV_PIX_FMT_YUV420P10 : AV_PIX_FMT_YUV420P;
        double fps = c->fps > 0 ? c->fps : 30;
        x->framerate = av_d2q(fps, 1000);
        x->gop_size = gop_of(c, fps);
        x->max_b_frames = 0;   /* presentation order = decoding order */
        if (c->constant_bitrate) { x->rc_max_rate = x->bit_rate; x->rc_buffer_size = x->bit_rate; }
        if (c->color_range >= 0) x->color_range = c->color_range ? AVCOL_RANGE_JPEG : AVCOL_RANGE_MPEG;
        if (c->color_primaries >= 0) x->color_primaries = c->color_primaries;
        if (c->color_transfer >= 0) x->color_trc = c->color_transfer;
        if (c->color_matrix >= 0) x->colorspace = c->color_matrix;
        if (!strcmp(codec->name, "libx264")) {
            av_opt_set(x->priv_data, "preset", "veryfast", 0); av_opt_set(x->priv_data, "tune", "zerolatency", 0);
            av_opt_set(x->priv_data, "profile", c->profile == AV_PROFILE_H264_HIGH ? "high" : c->profile == AV_PROFILE_H264_MAIN ? "main" : "baseline", 0);
            av_opt_set(x->priv_data, "forced-idr", "1", 0);
            if (c->level > 0) x->level = c->level;
            if (c->intra_refresh > 0) av_opt_set(x->priv_data, "intra-refresh", "1", 0);
            if (c->constant_quality >= 0) { av_opt_set_int(x->priv_data, "crf", 51 - c->constant_quality * 51 / 100, 0); x->bit_rate = 0; }
        } else if (!strcmp(codec->name, "libx265")) {
            av_opt_set(x->priv_data, "preset", "ultrafast", 0); av_opt_set(x->priv_data, "tune", "zerolatency", 0);
            av_opt_set(x->priv_data, "x265-params", "log-level=warning:pools=4", 0);
            av_opt_set(x->priv_data, "forced-idr", "1", 0);
            if (c->constant_quality >= 0) { av_opt_set_int(x->priv_data, "crf", 51 - c->constant_quality * 51 / 100, 0); x->bit_rate = 0; }
        } else if (!strncmp(codec->name, "libvpx", 6)) {
            av_opt_set(x->priv_data, "deadline", "realtime", 0); av_opt_set_int(x->priv_data, "cpu-used", 8, 0);
            av_opt_set_int(x->priv_data, "lag-in-frames", 0, 0); av_opt_set_int(x->priv_data, "auto-alt-ref", 0, 0);
            x->thread_count = 4;
        } else if (!strcmp(codec->name, "mpeg4") && x->gop_size > 600) x->gop_size = 600;
    } else {
        x->sample_rate = c->rate > 0 ? c->rate : 44100;
        av_channel_layout_default(&x->ch_layout, c->channels > 0 ? c->channels : 1);
        const void *fmts = NULL; int nf = 0;
        x->sample_fmt = AV_SAMPLE_FMT_FLTP;
        if (avcodec_get_supported_config(x, codec, AV_CODEC_CONFIG_SAMPLE_FORMAT, 0, &fmts, &nf) >= 0 && fmts && nf > 0)
            x->sample_fmt = ((const enum AVSampleFormat *)fmts)[0];
        if (id_of(k) == AV_CODEC_ID_AAC) x->profile = AV_PROFILE_AAC_LOW;
        if (id_of(k) == AV_CODEC_ID_FLAC && c->pcm_float) { x->sample_fmt = AV_SAMPLE_FMT_S32; x->bits_per_raw_sample = 24; }
        x->strict_std_compliance = FF_COMPLIANCE_EXPERIMENTAL;
    }
    if (avcodec_open2(x, codec, NULL) < 0) { MLOG("%s: avcodec_open2 failed", k->d->name); return -1; }
    if (!k->d->video) {
        AVChannelLayout in; av_channel_layout_default(&in, x->ch_layout.nb_channels);
        if (swr_alloc_set_opts2(&k->swr, &x->ch_layout, x->sample_fmt, x->sample_rate, &in, c->pcm_float ? AV_SAMPLE_FMT_FLT : AV_SAMPLE_FMT_S16, x->sample_rate, 0, NULL) < 0
            || swr_init(k->swr) < 0) return -1;
    }
    k->opened = 1;
    MLOG("%s: encoder %s open %dx%d %d bit/s", k->d->name, codec->name, x->width, x->height, (int)x->bit_rate);
    return 0;
}

wegc_codec *wegc_codec_open(const wegc_codec_desc *d, const wegc_codec_config *c, const wegc_codec_sink *s) {
    wegc_codec *k = calloc(1, sizeof *k);
    if (!k) return NULL;
    k->d = d; k->c = *c; k->s = *s;
    k->pkt = av_packet_alloc(); k->fr = av_frame_alloc();
    if (!k->pkt || !k->fr || (d->encoder && (!d->hw || open_va_encoder(k) < 0) && open_encoder(k) < 0)) { wegc_codec_close(k); return NULL; }
    return k;
}
void wegc_codec_close(wegc_codec *k) {
    vaenc_close(k->va);
    avcodec_free_context(&k->ctx);
    swr_free(&k->swr); sws_freeContext(k->sws);
    av_packet_free(&k->pkt); av_frame_free(&k->fr);
    av_free(k->extra); free(k->pcm);
    free(k);
}
void wegc_codec_flush(wegc_codec *k) {
    if (k->va) vaenc_flush(k->va);
    if (!k->opened) return;
    if (k->d->encoder && !(k->ctx->codec->capabilities & AV_CODEC_CAP_ENCODER_FLUSH)) {   /* opened again for what follows */
        AVCodecContext *old = k->ctx; k->ctx = NULL; k->opened = 0;
        avcodec_free_context(&old); swr_free(&k->swr);
        open_encoder(k);
    } else avcodec_flush_buffers(k->ctx);
    k->pcm_len = 0; k->enc_samples = 0; k->fed = 0;
}
void wegc_codec_request_key(wegc_codec *k) { k->force_key = 1; }

/* ---------------- decoding ---------------- */
static int bits10(const AVFrame *f) {
    enum AVPixelFormat p = f->format;
    if (p == AV_PIX_FMT_VAAPI && f->hw_frames_ctx) p = ((AVHWFramesContext *)f->hw_frames_ctx->data)->sw_format;
    const AVPixFmtDescriptor *d = av_pix_fmt_desc_get(p);
    return d && d->comp[0].depth > 8;
}
static void pcm_out(wegc_codec *k, AVFrame *f) {
    int ch = f->ch_layout.nb_channels;
    if (ch <= 0 || f->nb_samples <= 0) return;
    if (!k->swr || k->o_rate != f->sample_rate || k->o_ch != ch || k->o_fmt != f->format) {
        swr_free(&k->swr);
        if (swr_alloc_set_opts2(&k->swr, &f->ch_layout, k->c.pcm_float ? AV_SAMPLE_FMT_FLT : AV_SAMPLE_FMT_S16, f->sample_rate,
                                &f->ch_layout, f->format, f->sample_rate, 0, NULL) < 0 || swr_init(k->swr) < 0) { swr_free(&k->swr); return; }
        k->o_rate = f->sample_rate; k->o_ch = ch; k->o_fmt = f->format;
    }
    int bps = k->c.pcm_float ? 4 : 2, n = swr_get_out_samples(k->swr, f->nb_samples);
    uint8_t *b = n > 0 ? malloc((size_t)n * ch * bps) : NULL;
    if (!b) return;
    int got = swr_convert(k->swr, &b, n, (const uint8_t **)f->extended_data, f->nb_samples);
    if (got > 0) k->s.pcm(k->s.u, b, got * ch * bps, f->sample_rate, ch, (uint64_t)(uintptr_t)f->opaque);
    free(b);
}
static void receive_frames(wegc_codec *k) {
    while (avcodec_receive_frame(k->ctx, k->fr) == 0) {
        AVFrame *f = k->fr;
        if (!k->d->video) { pcm_out(k, f); av_frame_unref(f); continue; }
        wegc_frame w = {f, f->width, f->height, bits10(f), !!(f->flags & AV_FRAME_FLAG_KEY), f->format == AV_PIX_FMT_VAAPI, (uint64_t)(uintptr_t)f->opaque,
                        f->color_range == AVCOL_RANGE_JPEG, f->color_primaries, f->color_trc, f->colorspace};
        k->s.picture(k->s.u, &w);
        av_frame_unref(f);
    }
}

/* ---------------- encoding ---------------- */
/* Annex B with four bytes of start code before every NAL, which Android's muxer counts on; returns its size, *out: av_malloc'ed */
static int annexb4(const uint8_t *p, int n, uint8_t **out) {
    *out = av_malloc((size_t)n + n / 3 + 8);
    if (!*out) return 0;
    int o = 0;
    for (int i = 0; i < n;) {
        if (i + 2 < n && p[i] == 0 && p[i + 1] == 0 && p[i + 2] == 1) { memcpy(*out + o, "\0\0\0\1", 4); o += 4; i += 3; }
        else if (i + 3 < n && p[i] == 0 && p[i + 1] == 0 && p[i + 2] == 0 && p[i + 3] == 1) { memcpy(*out + o, "\0\0\0\1", 4); o += 4; i += 4; }
        else (*out)[o++] = p[i++];
    }
    return o;
}
static void send_packet(wegc_codec *k, const uint8_t *data, int size, uint64_t tag, int flags) {
    uint8_t *b = NULL;
    if (k->d->video && (id_of(k) == AV_CODEC_ID_H264 || id_of(k) == AV_CODEC_ID_HEVC) && (size = annexb4(data, size, &b)) <= 0) { av_free(b); return; }
    k->s.packet(k->s.u, b ? b : data, size, tag, flags);
    av_free(b);
}
static void va_packet(void *u, const uint8_t *data, int32_t size, int64_t tag, int32_t flags) {
    send_packet(u, data, size, (uint64_t)tag, flags);
}
static void headers(wegc_codec *k) {   /* once, before the first packet */
    if (k->headers || !k->opened) return;
    k->headers = 1;
    if (id_of(k) == AV_CODEC_ID_FLAC && k->ctx->extradata_size == 34) {   /* Android's: the stream's beginning */
        uint8_t b[42] = {'f', 'L', 'a', 'C', 0x80, 0, 0, 34};
        memcpy(b + 8, k->ctx->extradata, 34);
        send_packet(k, b, sizeof b, 0, WEGC_CODEC_CONFIG);
    } else if (k->ctx->extradata_size > 0) send_packet(k, k->ctx->extradata, k->ctx->extradata_size, 0, WEGC_CODEC_CONFIG);
}
static void receive_packets(wegc_codec *k) {
    headers(k);
    while (avcodec_receive_packet(k->ctx, k->pkt) == 0) {
        AVPacket *p = k->pkt;
        uint64_t tag = !k->d->video ? (uint64_t)FFMAX(0, p->pts) : k->ctx->flags & AV_CODEC_FLAG_COPY_OPAQUE ? (uint64_t)(uintptr_t)p->opaque : k->enc_tag;
        send_packet(k, p->data, p->size, tag, p->flags & AV_PKT_FLAG_KEY ? WEGC_CODEC_KEY : 0);
        av_packet_unref(p);
    }
}
/* p as a picture of want, w x h, into dst */
static int convert(wegc_codec *k, const wegc_picture *p, enum AVPixelFormat want, int w, int h, uint8_t *const dst[4], const int dls[4], int range, int matrix) {
    enum AVPixelFormat in;
    const uint8_t *src[4] = {p->y, p->u, p->v, NULL}; int ls[4] = {p->y_stride, p->uv_stride, p->uv_stride, 0};
    if (!p->u) in = p->ten_bit ? AV_PIX_FMT_X2BGR10LE : AV_PIX_FMT_RGBA;
    else if (p->uv_step == 4) in = AV_PIX_FMT_P010LE;
    else if (p->uv_step == 2) { in = p->u < p->v ? AV_PIX_FMT_NV12 : AV_PIX_FMT_NV21; if (p->v < p->u) src[1] = p->v; src[2] = NULL; }
    else in = AV_PIX_FMT_YUV420P;
    if (in == want && p->width == w && p->height == h) { av_image_copy((uint8_t **)dst, dls, src, ls, want, w, h); return 0; }
    k->sws = sws_getCachedContext(k->sws, p->width, p->height, in, w, h, want, SWS_BILINEAR, NULL, NULL, NULL);
    if (!k->sws) return -1;
    const int *cs = sws_getCoefficients(matrix == AVCOL_SPC_BT709 ? SWS_CS_ITU709 : matrix == AVCOL_SPC_BT2020_NCL ? SWS_CS_BT2020 : SWS_CS_ITU601);
    int full = range == AVCOL_RANGE_JPEG;
    sws_setColorspaceDetails(k->sws, cs, p->u ? full : 1, cs, full, 0, 1 << 16, 1 << 16);
    AVFrame *pad = NULL;   /* swscale reads up to a vector beyond a row: a picture without room after its rows goes into a copy that has it */
    if (p->y_stride < FFALIGN(p->width * (p->u ? 1 : 4), 64) + 64 && (pad = av_frame_alloc())) {
        pad->format = in; pad->width = p->width; pad->height = p->height;
        if (av_frame_get_buffer(pad, 64) < 0) { av_frame_free(&pad); return -1; }
        av_image_copy(pad->data, pad->linesize, src, ls, in, p->width, p->height);
        for (int i = 0; i < 4; i++) { src[i] = pad->data[i]; ls[i] = pad->linesize[i]; }
    }
    sws_scale(k->sws, src, ls, 0, p->height, dst, dls);
    av_frame_free(&pad);
    return 0;
}
int wegc_codec_encode(wegc_codec *k, const wegc_picture *p, uint64_t tag, int64_t time_us) {
    if (p->width <= 0 || p->height <= 0) return -1;
    if (k->va) {
        uint8_t *y = vaenc_picture(k->va); const int pitch = (int)vaenc_pitch(&k->vc);
        if (convert(k, p, AV_PIX_FMT_NV12, k->vc.width, k->vc.height, (uint8_t *[4]){y, y + (size_t)pitch * k->vc.height}, (int[4]){pitch, pitch}, k->vc.color_range, k->vc.color_matrix) < 0) return -1;
        const int key = k->force_key;
        k->force_key = 0;
        return vaenc_frame(k->va, (int64_t)tag, time_us, key);
    }
    AVCodecContext *x = k->ctx; AVFrame *f = k->fr;
    if (!k->opened) return -1;
    k->enc_tag = tag;
    headers(k);
    av_frame_unref(f);
    f->format = x->pix_fmt; f->width = x->width; f->height = x->height;
    if (av_frame_get_buffer(f, 0) < 0 || convert(k, p, x->pix_fmt, x->width, x->height, f->data, f->linesize, x->color_range, x->colorspace) < 0) return -1;
    f->pts = av_rescale_q(time_us, (AVRational){1, 1000000}, x->time_base); f->opaque = (void *)(uintptr_t)tag;
    f->color_range = x->color_range; f->color_primaries = x->color_primaries; f->color_trc = x->color_trc; f->colorspace = x->colorspace;
    f->pict_type = k->force_key ? AV_PICTURE_TYPE_I : AV_PICTURE_TYPE_NONE;
    k->force_key = 0;
    int r = avcodec_send_frame(x, f);
    av_frame_unref(f);
    if (r < 0 && r != AVERROR(EAGAIN)) return -1;
    k->fed = 1;
    receive_packets(k);
    return 0;
}
void wegc_codec_set_bitrate(wegc_codec *k, int bitrate) {
    k->c.bitrate = bitrate;
    if (k->va) vaenc_bitrate(k->va, bitrate);
    if (!k->opened) return;
    k->ctx->bit_rate = bitrate;
    if (!k->d->video || !k->fed || !strcmp(k->ctx->codec->name, "libx264") || !strcmp(k->ctx->codec->name, "mpeg4")) return;   /* they take it */
    avcodec_send_frame(k->ctx, NULL);   /* the others: another encoder, from a key picture on */
    receive_packets(k);
    AVCodecContext *old = k->ctx; k->ctx = NULL; k->opened = 0; k->fed = 0;
    avcodec_free_context(&old);
    open_encoder(k);
}
/* PCM (16 bit, or float) interleaved, in frames of frame_size samples */
static int encode_pcm(wegc_codec *k, const uint8_t *data, int size, uint64_t tag, int last) {
    AVCodecContext *x = k->ctx;
    int ch = x->ch_layout.nb_channels, fs = x->frame_size > 0 ? x->frame_size : 1024, bpf = (k->c.pcm_float ? 4 : 2) * ch;
    if (size > 0) {
        uint8_t *b = realloc(k->pcm, k->pcm_len + size);
        if (!b) return -1;
        k->pcm = b; memcpy(b + k->pcm_len, data, size); k->pcm_len += size;
    }
    int off = 0;
    while (k->pcm_len - off >= fs * bpf || (last && k->pcm_len - off >= bpf)) {
        int n = FFMIN(fs, (k->pcm_len - off) / bpf);
        AVFrame *f = k->fr; av_frame_unref(f);
        f->nb_samples = n; f->format = x->sample_fmt; av_channel_layout_copy(&f->ch_layout, &x->ch_layout); f->sample_rate = x->sample_rate;
        if (av_frame_get_buffer(f, 0) < 0) return -1;
        const uint8_t *in[1] = {k->pcm + off};
        swr_convert(k->swr, f->extended_data, n, in, n);
        f->pts = k->enc_samples * 1000000 / x->sample_rate; f->opaque = (void *)(uintptr_t)tag;
        k->enc_samples += n; off += n * bpf;
        if (avcodec_send_frame(x, f) < 0) { av_frame_unref(f); return -1; }
        k->fed = 1;
        receive_packets(k);
    }
    memmove(k->pcm, k->pcm + off, k->pcm_len - off); k->pcm_len -= off;
    return 0;
}

int wegc_codec_process(wegc_codec *k, const uint8_t *data, int size, uint64_t tag, int flags) {
    if (k->d->encoder) { headers(k); k->enc_tag = tag; return k->d->video ? -1 : encode_pcm(k, data, size, tag, 0); }
    if (flags & WEGC_CODEC_CONFIG) {   /* codec-specific data: extradata before the decoder opens, in-band afterwards */
        if (!k->opened) return extra_add(k, data, size);
        if (id_of(k) != AV_CODEC_ID_H264 && id_of(k) != AV_CODEC_ID_HEVC) return 0;
    }
    if (size <= 0) return 0;
    if (!k->opened && open_decoder(k) < 0) return -1;
    av_packet_unref(k->pkt);
    if (av_new_packet(k->pkt, size) < 0) return -1;
    memcpy(k->pkt->data, data, size);
    k->pkt->pts = k->pkt->dts = AV_NOPTS_VALUE; k->pkt->opaque = (void *)(uintptr_t)tag;
    if (flags & WEGC_CODEC_KEY) k->pkt->flags |= AV_PKT_FLAG_KEY;
    int r = avcodec_send_packet(k->ctx, k->pkt);
    for (int i = 0; r == AVERROR(EAGAIN) && i < 64; i++) { receive_frames(k); r = avcodec_send_packet(k->ctx, k->pkt); }
    av_packet_unref(k->pkt);
    receive_frames(k);
    return r == AVERROR(ENOMEM) ? -1 : 0;
}
int wegc_codec_drain(wegc_codec *k) {
    if (k->va) return vaenc_drain(k->va);
    if (!k->opened) return 0;
    if (k->d->encoder) {
        if (!k->d->video) encode_pcm(k, NULL, 0, k->enc_tag, 1);
        headers(k);
        if (k->fed) { avcodec_send_frame(k->ctx, NULL); receive_packets(k); }
        wegc_codec_flush(k);   /* ready for more input */
        return 0;
    }
    avcodec_send_packet(k->ctx, NULL);
    receive_frames(k);
    avcodec_flush_buffers(k->ctx);
    return 0;
}

/* ---------------- pictures ---------------- */
int wegc_frame_copy(const wegc_frame *w, uint8_t *y, uint8_t *uv, int ys, int uvs, int ten_bit) {
    AVFrame *f = w->frame, *sw = NULL;
    static __thread struct SwsContext *sws;
    int r = -1;
    if (f->format == AV_PIX_FMT_VAAPI) {
        if (!(sw = av_frame_alloc()) || av_hwframe_transfer_data(sw, f, 0) < 0) goto out;
        sw->width = f->width; sw->height = f->height;
        f = sw;
    }
    enum AVPixelFormat want = ten_bit ? AV_PIX_FMT_P010LE : AV_PIX_FMT_NV12;
    uint8_t *dst[4] = {y, uv}; int ls[4] = {ys, uvs};
    if (f->format == want) av_image_copy(dst, ls, (const uint8_t **)f->data, f->linesize, want, w->width, w->height);
    else if (!ten_bit && (f->format == AV_PIX_FMT_YUV420P || f->format == AV_PIX_FMT_YUVJ420P)) {
        av_image_copy_plane(y, ys, f->data[0], f->linesize[0], w->width, w->height);
        for (int j = 0; j < (w->height + 1) / 2; j++) {
            const uint8_t *u = f->data[1] + j * f->linesize[1], *v = f->data[2] + j * f->linesize[2];
            uint8_t *o = uv + j * uvs;
            for (int i = 0; i < (w->width + 1) / 2; i++) { o[2 * i] = u[i]; o[2 * i + 1] = v[i]; }
        }
    } else {
        sws = sws_getCachedContext(sws, w->width, w->height, f->format, w->width, w->height, want, SWS_POINT, NULL, NULL, NULL);
        if (!sws) goto out;
        sws_scale(sws, (const uint8_t *const *)f->data, f->linesize, 0, w->height, dst, ls);
    }
    r = 0;
out:
    av_frame_free(&sw);
    return r;
}

static pthread_mutex_t vpp_m = PTHREAD_MUTEX_INITIALIZER;
static VAConfigID vpp_cfg = VA_INVALID_ID; static VAContextID vpp_ctx = VA_INVALID_ID; static int vpp_bad;
int wegc_frame_blit(const wegc_frame *w, int fd, uint32_t fourcc, uint32_t size, const uint32_t off[2], const uint32_t pitch[2], int width, int height) {
    AVFrame *f = w->frame;
    if (f->format != AV_PIX_FMT_VAAPI || !va_dev || vpp_bad) return -1;
    VADisplay dpy = va_display();
    int ten = fourcc == DRM_FORMAT_P010;
    VADRMPRIMESurfaceDescriptor d = {.fourcc = ten ? VA_FOURCC_P010 : VA_FOURCC_NV12, .width = width, .height = height, .num_objects = 1, .num_layers = 1};
    d.objects[0].fd = fd; d.objects[0].size = size; d.objects[0].drm_format_modifier = DRM_FORMAT_MOD_LINEAR;
    d.layers[0].drm_format = fourcc; d.layers[0].num_planes = 2;
    for (int i = 0; i < 2; i++) { d.layers[0].offset[i] = off[i]; d.layers[0].pitch[i] = pitch[i]; }
    VASurfaceAttrib a[3] = {
        {.type = VASurfaceAttribMemoryType, .flags = VA_SURFACE_ATTRIB_SETTABLE, .value = {.type = VAGenericValueTypeInteger, .value.i = VA_SURFACE_ATTRIB_MEM_TYPE_DRM_PRIME_2}},
        {.type = VASurfaceAttribExternalBufferDescriptor, .flags = VA_SURFACE_ATTRIB_SETTABLE, .value = {.type = VAGenericValueTypePointer, .value.p = &d}},
        {.type = VASurfaceAttribPixelFormat, .flags = VA_SURFACE_ATTRIB_SETTABLE, .value = {.type = VAGenericValueTypeInteger, .value.i = d.fourcc}},
    };
    int r = -1;
    VASurfaceID dst = VA_INVALID_ID;
    pthread_mutex_lock(&vpp_m);
    if (vpp_ctx == VA_INVALID_ID) {
        if (vaCreateConfig(dpy, VAProfileNone, VAEntrypointVideoProc, NULL, 0, &vpp_cfg) != VA_STATUS_SUCCESS
            || vaCreateContext(dpy, vpp_cfg, width, height, 0, NULL, 0, &vpp_ctx) != VA_STATUS_SUCCESS) { vpp_bad = 1; MLOG("VA-API: no video processing, pictures are copied"); goto out; }
    }
    if (vaCreateSurfaces(dpy, ten ? VA_RT_FORMAT_YUV420_10 : VA_RT_FORMAT_YUV420, width, height, &dst, 1, a, 3) != VA_STATUS_SUCCESS) { dst = VA_INVALID_ID; goto out; }
    VARectangle rc = {0, 0, (uint16_t)w->width, (uint16_t)w->height};
    VAProcPipelineParameterBuffer p = {.surface = (VASurfaceID)(uintptr_t)f->data[3], .surface_region = &rc, .output_region = &rc};
    /* the same standard in and out: the numbers are copied */
    p.surface_color_standard = p.output_color_standard = w->matrix == AVCOL_SPC_BT709 ? VAProcColorStandardBT709 : VAProcColorStandardBT601;
    if (ten) p.surface_color_standard = p.output_color_standard = VAProcColorStandardBT2020;
    p.input_color_properties.color_range = p.output_color_properties.color_range = w->full_range ? VA_SOURCE_RANGE_FULL : VA_SOURCE_RANGE_REDUCED;
    VABufferID b = VA_INVALID_ID;
    if (vaCreateBuffer(dpy, vpp_ctx, VAProcPipelineParameterBufferType, sizeof p, 1, &p, &b) != VA_STATUS_SUCCESS) goto out;
    if (vaBeginPicture(dpy, vpp_ctx, dst) == VA_STATUS_SUCCESS && vaRenderPicture(dpy, vpp_ctx, &b, 1) == VA_STATUS_SUCCESS
        && vaEndPicture(dpy, vpp_ctx) == VA_STATUS_SUCCESS && vaSyncSurface(dpy, dst) == VA_STATUS_SUCCESS) r = 0;
    vaDestroyBuffer(dpy, b);
out:
    if (dst != VA_INVALID_ID) vaDestroySurfaces(dpy, &dst, 1);
    pthread_mutex_unlock(&vpp_m);
    return r;
}
