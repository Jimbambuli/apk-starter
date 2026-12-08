/*
 * ahl_vaapi FD PROGRAM ARG...: the VA-API helper of AHL's Codec2 HAL (aosp/vendor/ahl/hal/codec2, protocol ahl_vaapi.h).
 * It makes the control socket pair, runs PROGRAM (the HAL's sandbox, box.sh hal) with one end at fd FD and serves the other
 * in a child that ends with it. It decodes with FFmpeg's VA-API decoders (hardware only: a stream the GPU does not decode
 * fails, there is no software path here) and copies a picture by the video processor into the dma-buf of the HAL's
 * graphic block (imported as a VA surface, DRM PRIME 2, linear NV12). It encodes with FFmpeg's VA-API encoders (H.264 and
 * HEVC): the video processor copies the dma-buf of the HAL's input block (NV12, planar YUV or RGBA, linear) into a picture
 * of the encoder, which converts RGB on the way; the bitstream goes back to the HAL in a memfd per packet.
 *
 * NAMED DEVIATION: each encoder session is a process of its own. The helper serves an OPEN of an encoder by spawning a
 * fresh instance of itself (`ahl_vaapi --encoder KIND PID`, /proc/self/exe) with the session's end of a socket pair at
 * fd AHL_VAAPI_SESSION_FD; it opens its own VA-API device, encodes one stream and ends with the socket or with the helper
 * (PR_SET_PDEATHSIG). The decoders stay sessions (threads) of the one helper. Reason: on AMD's VCN an encoder created in a
 * process after another one there was destroyed hangs the ring (MED6 probe C: picture 0 of the second session, "ring
 * vcn_unified_0 timeout", then every VA-API call of that process fails; one session per process clean, F1 to F5; VCN ENC
 * firmware 1.24 rev. 55). Mesa issue #16824 (open) reports the same and that a process per session avoids it; Mesa MR
 * !46500 (closed, not merged) names the cause: the session buffer is not cleared and the firmware reads stale data;
 * drm/amd issue #6158 was resolved by an older firmware. Mesa has no switch for it (AMD_DEBUG). This goes away with a fix
 * in Mesa (the session buffer) or in the VCN firmware. At most AHL_VAAPI_MAX_ENCODERS encoder sessions run at once.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <spawn.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <unistd.h>
#include <libavcodec/avcodec.h>
#include <libavutil/hwcontext.h>
#include <libavutil/opt.h>
#include <libavutil/hwcontext_vaapi.h>
#include <va/va.h>
#include <va/va_drmcommon.h>
#include <va/va_vpp.h>

#include "ahl_vaapi.h"

#define LOG(...) fprintf(stderr, "ahl_vaapi: " __VA_ARGS__)
#define MAX_PICTURES 64u
/* the encoder sessions (processes) at once; one more is refused with ENOSPC (the component fails to start, MediaCodec takes
 * the next codec of the type), as the codec list's concurrent-instances says */
#define AHL_VAAPI_MAX_ENCODERS 8u
#define AHL_VAAPI_SESSION_FD 3   /* an encoder instance's end of its session socket */

extern char** environ;

/* FFmpeg's own decoder of each kind by name: those have the VA-API hwaccel (for AV1 FFmpeg's default is libdav1d, without);
 * the VA-API profiles of its 8 and 10 bit streams (VAProfileNone: none; AV1's profile 0 has both) */
static const struct { const char* decoder; VAProfile profile, profile10; } kinds[AHL_VAAPI_KINDS] = {
    [AHL_VAAPI_AVC] = {"h264", VAProfileH264High, VAProfileNone},
    [AHL_VAAPI_HEVC] = {"hevc", VAProfileHEVCMain, VAProfileHEVCMain10},
    [AHL_VAAPI_VP9] = {"vp9", VAProfileVP9Profile0, VAProfileVP9Profile2},
    [AHL_VAAPI_AV1] = {"av1", VAProfileAV1Profile0, VAProfileAV1Profile0},
};

/* FFmpeg's VA-API encoder of the kinds the HAL encodes, and the VA-API profile the GPU must encode for it */
static const struct { const char* encoder; VAProfile profile; } encoders[AHL_VAAPI_KINDS] = {
    [AHL_VAAPI_AVC] = {"h264_vaapi", VAProfileH264Main},
    [AHL_VAAPI_HEVC] = {"hevc_vaapi", VAProfileHEVCMain},
    [AHL_VAAPI_VP9] = {NULL, VAProfileNone},
    [AHL_VAAPI_AV1] = {NULL, VAProfileNone},
};

static AVBufferRef* device;   /* the VA-API device of the render node, NULL without one */

static VADisplay display(void) { return ((AVVAAPIDeviceContext*)((AVHWDeviceContext*)device->data)->hwctx)->display; }

static int32_t send_msg(int32_t s, const ahl_vaapi_msg* m, int32_t fd) {
    struct iovec io = {.iov_base = (void*)m, .iov_len = sizeof *m};
    union { char buf[CMSG_SPACE(sizeof(int32_t))]; struct cmsghdr align; } c;
    struct msghdr h = {.msg_iov = &io, .msg_iovlen = 1};
    if (fd >= 0) {
        h.msg_control = c.buf; h.msg_controllen = sizeof c.buf;
        struct cmsghdr* cm = CMSG_FIRSTHDR(&h);
        cm->cmsg_level = SOL_SOCKET; cm->cmsg_type = SCM_RIGHTS; cm->cmsg_len = CMSG_LEN(sizeof(int32_t));
        memcpy(CMSG_DATA(cm), &fd, sizeof(int32_t));
    }
    return sendmsg(s, &h, MSG_NOSIGNAL) == (ssize_t)sizeof *m ? 0 : -1;
}

/* one message and its descriptor (-1 if none); 0, or -1 at the socket's end */
static int32_t recv_msg(int32_t s, ahl_vaapi_msg* m, int32_t* fd) {
    struct iovec io = {.iov_base = m, .iov_len = sizeof *m};
    union { char buf[CMSG_SPACE(sizeof(int32_t))]; struct cmsghdr align; } c;
    struct msghdr h = {.msg_iov = &io, .msg_iovlen = 1, .msg_control = c.buf, .msg_controllen = sizeof c.buf};
    *fd = -1;
    const ssize_t n = recvmsg(s, &h, MSG_CMSG_CLOEXEC);
    for (struct cmsghdr* cm = CMSG_FIRSTHDR(&h); cm != NULL; cm = CMSG_NXTHDR(&h, cm))
        if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) memcpy(fd, CMSG_DATA(cm), sizeof(int32_t));
    if (n != (ssize_t)sizeof *m) { if (*fd >= 0) close(*fd); *fd = -1; return -1; }
    return 0;
}

static int32_t done(int32_t s, int32_t status) {
    ahl_vaapi_msg m = {.type = AHL_VAAPI_DONE, .status = status};
    return send_msg(s, &m, -1);
}

/* 1 if the driver decodes streams of profile */
static int32_t decodes(VAProfile profile) {
    VAEntrypoint ep[32];
    int32_t n = 0;
    if (profile == VAProfileNone || vaMaxNumEntrypoints(display()) > 32
            || vaQueryConfigEntrypoints(display(), profile, ep, &n) != VA_STATUS_SUCCESS) return 0;
    for (int32_t i = 0; i < n; i++) if (ep[i] == VAEntrypointVLD) return 1;
    return 0;
}

/* 1 if the driver encodes pictures of profile */
static int32_t encodes(VAProfile profile) {
    VAEntrypoint ep[32];
    int32_t n = 0;
    if (profile == VAProfileNone || vaMaxNumEntrypoints(display()) > 32
            || vaQueryConfigEntrypoints(display(), profile, ep, &n) != VA_STATUS_SUCCESS) return 0;
    for (int32_t i = 0; i < n; i++) if (ep[i] == VAEntrypointEncSlice || ep[i] == VAEntrypointEncSliceLP) return 1;
    return 0;
}

static uint32_t probe(void) {
    static int32_t probed = 0;
    static uint32_t mask = 0;
    if (probed) return mask;
    probed = 1;
    if (device == NULL && av_hwdevice_ctx_create(&device, AV_HWDEVICE_TYPE_VAAPI, NULL, NULL, 0) < 0) {
        device = NULL;
        LOG("no VA-API device\n");
        return 0;
    }
    for (uint32_t k = 0; k < AHL_VAAPI_KINDS; k++)
        if (decodes(kinds[k].profile)) mask |= 1u << k | (uint32_t)decodes(kinds[k].profile10) << (AHL_VAAPI_10BIT + k);
    for (uint32_t k = 0; k < AHL_VAAPI_KINDS; k++)
        if (encoders[k].encoder != NULL && encodes(encoders[k].profile)) mask |= 1u << (AHL_VAAPI_ENCODES + k);
    LOG("%s: mask 0x%x\n", vaQueryVendorString(display()), mask);
    return mask;
}

/* ---------------- a session: one decoder or encoder of a component ---------------- */
typedef struct session {
    int32_t sock;
    uint32_t kind;
    int32_t encoder;
    AVCodecContext* ctx;    /* an encoder's: from its first picture to the end of the stream */
    AVBufferRef* frames;    /* an encoder's pictures (NV12 surfaces) */
    uint8_t* in;            /* the input memfd, mapped */
    uint32_t in_size;
    int32_t ended;          /* an encoder's stream has ended: the instance encodes no other (see the head) */
    AVFrame* pictures[MAX_PICTURES];
    uint32_t next_id;
    VAConfigID vpp_config;
    VAContextID vpp;
} session;

static enum AVPixelFormat hw_format(AVCodecContext* ctx, const enum AVPixelFormat* formats) {
    (void)ctx;
    for (const enum AVPixelFormat* f = formats; *f != AV_PIX_FMT_NONE; f++) if (*f == AV_PIX_FMT_VAAPI) return *f;
    LOG("the stream needs a format VA-API does not decode\n");
    return AV_PIX_FMT_NONE;
}

static int32_t open_decoder(session* s) {
    const AVCodec* c = avcodec_find_decoder_by_name(kinds[s->kind].decoder);
    if (c == NULL || (s->ctx = avcodec_alloc_context3(c)) == NULL) return -ENOSYS;
    s->ctx->hw_device_ctx = av_buffer_ref(device);
    s->ctx->get_format = hw_format;
    s->ctx->extra_hw_frames = 8;   /* pictures the HAL has not taken yet */
    s->ctx->thread_count = 1;
    return avcodec_open2(s->ctx, c, NULL) < 0 ? -EINVAL : 0;
}

static void drop_pictures(session* s) {
    for (uint32_t i = 0; i < MAX_PICTURES; i++) av_frame_free(&s->pictures[i]);
}

/* the decoder's pictures so far as FRAME messages; 0, or < 0 */
static int32_t receive(session* s) {
    for (;;) {
        AVFrame* f = av_frame_alloc();
        const int32_t r = avcodec_receive_frame(s->ctx, f);
        if (r < 0) { av_frame_free(&f); return r == AVERROR(EAGAIN) || r == AVERROR_EOF ? 0 : -EIO; }
        const uint32_t id = s->next_id++ % MAX_PICTURES;
        av_frame_free(&s->pictures[id]);   /* one the HAL never took: dropped */
        s->pictures[id] = f;
        const AVHWFramesContext* frames = (const AVHWFramesContext*)f->hw_frames_ctx->data;
        ahl_vaapi_msg m = {.type = AHL_VAAPI_FRAME, .tag = (uint64_t)f->pts, .id = id, .width = (uint32_t)f->width, .height = (uint32_t)f->height,
                           .flags = frames->sw_format == AV_PIX_FMT_P010 ? AHL_VAAPI_FLAG_FRAME_10BIT : 0u};
        if (send_msg(s->sock, &m, -1) != 0) return -EPIPE;
    }
}

static int32_t decode(session* s, const ahl_vaapi_msg* m) {
    if (m->size > s->in_size) return -EINVAL;
    int32_t r = 0;
    if (m->size > 0) {
        AVPacket* p = av_packet_alloc();
        if (p == NULL || av_new_packet(p, (int32_t)m->size) < 0) { av_packet_free(&p); return -ENOMEM; }
        memcpy(p->data, s->in, m->size);
        p->pts = (int64_t)m->tag;
        r = avcodec_send_packet(s->ctx, p);
        av_packet_free(&p);
        /* broken data: the decoder skips it as a device's would (its pictures conceal it) */
        if (r < 0 && r != AVERROR_INVALIDDATA) return -EIO;
        if ((r = receive(s)) < 0) return r;
    }
    if (m->flags & AHL_VAAPI_FLAG_EOS) {
        if (avcodec_send_packet(s->ctx, NULL) < 0) return -EIO;
        if ((r = receive(s)) < 0) return r;
        avcodec_flush_buffers(s->ctx);   /* ready for more input after the end */
    }
    return 0;
}

/* a VA surface on the linear dma-buf fd, one layer per plane (DRM PRIME 2): layers[i] its DRM format, at offset[i] with
 * pitch[i]; 0 or -errno */
static int32_t import_surface(int32_t fd, uint32_t va_fourcc, uint32_t rt_format, uint32_t width, uint32_t height,
                              uint32_t n, const uint32_t layers[], const uint32_t offset[], const uint32_t pitch[], VASurfaceID* out) {
    const off_t size = lseek(fd, 0, SEEK_END);
    if (size <= 0) return -EINVAL;
    VADRMPRIMESurfaceDescriptor d = {0};
    d.fourcc = va_fourcc; d.width = width; d.height = height; d.num_objects = 1;
    d.objects[0].fd = fd; d.objects[0].size = (uint32_t)size; d.objects[0].drm_format_modifier = 0;   /* DRM_FORMAT_MOD_LINEAR */
    d.num_layers = n;
    for (uint32_t i = 0; i < n; i++) {
        d.layers[i].drm_format = layers[i]; d.layers[i].num_planes = 1;
        d.layers[i].offset[0] = offset[i]; d.layers[i].pitch[0] = pitch[i];
    }
    VASurfaceAttrib a[2] = {0};
    a[0].type = VASurfaceAttribMemoryType; a[0].flags = VA_SURFACE_ATTRIB_SETTABLE;
    a[0].value.type = VAGenericValueTypeInteger; a[0].value.value.i = VA_SURFACE_ATTRIB_MEM_TYPE_DRM_PRIME_2;
    a[1].type = VASurfaceAttribExternalBufferDescriptor; a[1].flags = VA_SURFACE_ATTRIB_SETTABLE;
    a[1].value.type = VAGenericValueTypePointer; a[1].value.value.p = &d;
    return vaCreateSurfaces(display(), rt_format, width, height, out, 1, a, 2) == VA_STATUS_SUCCESS ? 0 : -EINVAL;
}

/* the video processor copies width x height of src into dst (converting the format); 0 or -errno */
static int32_t vpp_copy(session* s, VASurfaceID src, VASurfaceID dst, uint32_t width, uint32_t height) {
    if (s->vpp == VA_INVALID_ID) {
        if (vaCreateConfig(display(), VAProfileNone, VAEntrypointVideoProc, NULL, 0, &s->vpp_config) != VA_STATUS_SUCCESS
                || vaCreateContext(display(), s->vpp_config, (int32_t)width, (int32_t)height, VA_PROGRESSIVE, NULL, 0, &s->vpp) != VA_STATUS_SUCCESS) {
            s->vpp = VA_INVALID_ID;
            return -ENOSYS;
        }
    }
    int32_t r = 0;
    const VARectangle region = {.x = 0, .y = 0, .width = (uint16_t)width, .height = (uint16_t)height};
    VAProcPipelineParameterBuffer pp = {0};
    pp.surface = src;
    pp.surface_region = &region;
    pp.output_region = &region;
    VABufferID b;
    if (vaCreateBuffer(display(), s->vpp, VAProcPipelineParameterBufferType, sizeof pp, 1, &pp, &b) != VA_STATUS_SUCCESS) return -ENOMEM;
    if (vaBeginPicture(display(), s->vpp, dst) != VA_STATUS_SUCCESS || vaRenderPicture(display(), s->vpp, &b, 1) != VA_STATUS_SUCCESS
            || vaEndPicture(display(), s->vpp) != VA_STATUS_SUCCESS || vaSyncSurface(display(), dst) != VA_STATUS_SUCCESS) r = -EIO;
    vaDestroyBuffer(display(), b);
    return r;
}

#define DRM_R8 0x20203852u
#define DRM_GR88 0x38385247u
#define DRM_R16 0x20363152u
#define DRM_GR1616 0x32335247u

/* picture id by the video processor into the dma-buf fd (linear NV12 or P010 by the HAL's plane layout) */
static int32_t output(session* s, const ahl_vaapi_msg* m, int32_t fd) {
    AVFrame* f = m->id < MAX_PICTURES ? s->pictures[m->id] : NULL;
    if (f == NULL) return -ENOENT;
    const int32_t p010 = (m->flags & AHL_VAAPI_FLAG_OUTPUT_P010) != 0;
    const uint32_t layers[2] = {p010 ? DRM_R16 : DRM_R8, p010 ? DRM_GR1616 : DRM_GR88};
    VASurfaceID dst;
    int32_t r = import_surface(fd, p010 ? VA_FOURCC_P010 : VA_FOURCC_NV12, p010 ? VA_RT_FORMAT_YUV420_10 : VA_RT_FORMAT_YUV420,
                               m->width, m->height, 2, layers, m->offset, m->pitch, &dst);
    if (r != 0) return r;
    r = vpp_copy(s, (VASurfaceID)(uintptr_t)f->data[3], dst, (uint32_t)f->width, (uint32_t)f->height);
    vaDestroySurfaces(display(), &dst, 1);
    av_frame_free(&s->pictures[m->id]);
    return r;
}

/* ---------------- encoding ---------------- */

static void close_encoder(session* s) {
    avcodec_free_context(&s->ctx);
    av_buffer_unref(&s->frames);
}

/* the encoder with the settings of the stream's first picture m */
static int32_t open_encoder(session* s, const ahl_vaapi_msg* m) {
    const AVCodec* c = avcodec_find_encoder_by_name(encoders[s->kind].encoder);
    if (c == NULL || (s->ctx = avcodec_alloc_context3(c)) == NULL) return -ENOSYS;
    if ((s->frames = av_hwframe_ctx_alloc(device)) == NULL) return -ENOMEM;
    AVHWFramesContext* fc = (AVHWFramesContext*)s->frames->data;
    fc->format = AV_PIX_FMT_VAAPI; fc->sw_format = AV_PIX_FMT_NV12; fc->width = (int32_t)m->width; fc->height = (int32_t)m->height;
    if (av_hwframe_ctx_init(s->frames) < 0) return -EINVAL;
    AVCodecContext* x = s->ctx;
    x->width = (int32_t)m->width; x->height = (int32_t)m->height;
    x->pix_fmt = AV_PIX_FMT_VAAPI; x->hw_frames_ctx = av_buffer_ref(s->frames);
    x->framerate = (AVRational){(int32_t)(m->rate_num ? m->rate_num : 30u), (int32_t)(m->rate_den ? m->rate_den : 1u)};
    x->time_base = av_inv_q(x->framerate);   /* the tags count pictures */
    x->max_b_frames = 0;                     /* as AOSP's software encoders by default: every packet in input order */
    x->gop_size = m->gop ? (int32_t)m->gop : 1 << 20;   /* 0: only the first a sync frame */
    x->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;   /* the headers apart, the codec specific data of the format */
    /* the profile by its profile_idc (H.264: 66 constrained baseline, 77 main, 100 high; HEVC: 1 main) */
    x->profile = s->kind == AHL_VAAPI_HEVC ? AV_PROFILE_HEVC_MAIN
               : m->profile == 100u ? AV_PROFILE_H264_HIGH : m->profile == 77u ? AV_PROFILE_H264_MAIN
               : AV_PROFILE_H264_CONSTRAINED_BASELINE;
    static const char* const modes[] = {[AHL_VAAPI_RATE_VBR] = "VBR", [AHL_VAAPI_RATE_CBR] = "CBR", [AHL_VAAPI_RATE_CQP] = "CQP"};
    av_opt_set(x->priv_data, "rc_mode", modes[m->rate <= AHL_VAAPI_RATE_CQP ? m->rate : AHL_VAAPI_RATE_VBR], 0);
    if (m->rate == AHL_VAAPI_RATE_CQP) av_opt_set_int(x->priv_data, "qp", m->qp ? m->qp : 26, 0);
    else { x->bit_rate = m->bitrate; x->rc_max_rate = m->bitrate; }
    av_opt_set_int(x->priv_data, "async_depth", 1, 0);   /* each picture's packet before the next picture */
    if (avcodec_open2(x, c, NULL) < 0) return -EINVAL;
    LOG("encoder %s %ux%u %u/%u fps, gop %d, %s %u bit/s, profile %d\n", c->name, m->width, m->height, x->framerate.num,
        x->framerate.den, x->gop_size, modes[m->rate <= AHL_VAAPI_RATE_CQP ? m->rate : 0], m->bitrate, x->profile);
    return 0;
}

/* n bytes as a PACKET in a memfd of their own */
static int32_t send_packet(session* s, const uint8_t* data, uint32_t n, uint64_t tag, uint32_t flags) {
    const int32_t fd = memfd_create("ahl-vaapi-packet", MFD_CLOEXEC);
    if (fd < 0) return -ENOMEM;
    int32_t r = 0;
    for (uint32_t done_bytes = 0; done_bytes < n && r == 0;) {
        const ssize_t w = write(fd, data + done_bytes, n - done_bytes);
        if (w <= 0) r = -EIO; else done_bytes += (uint32_t)w;
    }
    ahl_vaapi_msg p = {.type = AHL_VAAPI_PACKET, .tag = tag, .size = n, .flags = flags};
    if (r == 0 && send_msg(s->sock, &p, fd) != 0) r = -EPIPE;
    close(fd);
    return r;
}

/* the encoder's packets so far; 0, or < 0 */
static int32_t send_packets(session* s) {
    AVPacket* p = av_packet_alloc();
    if (p == NULL) return -ENOMEM;
    int32_t r;
    while ((r = avcodec_receive_packet(s->ctx, p)) == 0) {
        r = send_packet(s, p->data, (uint32_t)p->size, (uint64_t)p->pts, (p->flags & AV_PKT_FLAG_KEY) ? AHL_VAAPI_FLAG_PACKET_KEY : 0u);
        av_packet_unref(p);
        if (r != 0) break;
    }
    av_packet_free(&p);
    return r == AVERROR(EAGAIN) || r == AVERROR_EOF ? 0 : r < 0 && r > -4096 ? r : -EIO;
}

/* the input picture's planes as VA-API imports them: its VA fourcc, render target format and a DRM format per plane */
static int32_t input_format(uint32_t fourcc, uint32_t* va_fourcc, uint32_t* rt, uint32_t* n, uint32_t layers[3]) {
    switch (fourcc) {
    case AHL_VAAPI_FOURCC_NV12: *va_fourcc = VA_FOURCC_NV12; *rt = VA_RT_FORMAT_YUV420; *n = 2; layers[0] = DRM_R8; layers[1] = DRM_GR88; return 0;
    case AHL_VAAPI_FOURCC_YUV420:   /* Y, Cb, Cr */
        *va_fourcc = VA_FOURCC_I420; *rt = VA_RT_FORMAT_YUV420; *n = 3; layers[0] = layers[1] = layers[2] = DRM_R8; return 0;
    case AHL_VAAPI_FOURCC_ABGR8888: *va_fourcc = VA_FOURCC_RGBA; *rt = VA_RT_FORMAT_RGB32; *n = 1; layers[0] = fourcc; return 0;
    case AHL_VAAPI_FOURCC_XBGR8888: *va_fourcc = VA_FOURCC_RGBX; *rt = VA_RT_FORMAT_RGB32; *n = 1; layers[0] = fourcc; return 0;
    default: return -EINVAL;
    }
}

/* picture m (dma-buf fd, -1 for none) into the encoder, its packets back; the end of the stream with flags EOS */
static int32_t encode(session* s, const ahl_vaapi_msg* m, int32_t fd) {
    int32_t r = 0;
    if (fd >= 0) {
        if (s->ended) return -ESTALE;
        uint32_t va_fourcc, rt, n, layers[3];
        if ((r = input_format(m->fourcc, &va_fourcc, &rt, &n, layers)) != 0) return r;
        if (s->ctx == NULL) {
            if ((r = open_encoder(s, m)) != 0) { close_encoder(s); return r; }
            /* the headers first, as the codec specific data */
            if ((r = send_packet(s, s->ctx->extradata, (uint32_t)s->ctx->extradata_size, m->tag, AHL_VAAPI_FLAG_PACKET_CONFIG)) != 0) return r;
        }
        AVFrame* f = av_frame_alloc();
        if (f == NULL || av_hwframe_get_buffer(s->frames, f, 0) < 0) { av_frame_free(&f); return -ENOMEM; }
        VASurfaceID src;
        if ((r = import_surface(fd, va_fourcc, rt, m->width, m->height, n, layers, m->offset, m->pitch, &src)) == 0) {
            r = vpp_copy(s, src, (VASurfaceID)(uintptr_t)f->data[3], m->width, m->height);
            vaDestroySurfaces(display(), &src, 1);
        }
        f->pts = (int64_t)m->tag;
        f->pict_type = (m->flags & AHL_VAAPI_FLAG_SYNC) ? AV_PICTURE_TYPE_I : AV_PICTURE_TYPE_NONE;   /* forced: an IDR */
        if (r == 0 && avcodec_send_frame(s->ctx, f) < 0) r = -EIO;
        av_frame_free(&f);
        if (r == 0) r = send_packets(s);
        if (r != 0) return r;
    }
    if ((m->flags & AHL_VAAPI_FLAG_EOS) && s->ctx != NULL) {
        if (avcodec_send_frame(s->ctx, NULL) < 0) return -EIO;
        if ((r = send_packets(s)) != 0) return r;
        close_encoder(s);
        s->ended = 1;   /* a new stream is a new session */
    }
    return 0;
}

static void* serve_session(void* arg) {
    session* s = arg;
    ahl_vaapi_msg m;
    int32_t fd;
    while (recv_msg(s->sock, &m, &fd) == 0) {
        int32_t r = 0;
        switch (m.type) {
        case AHL_VAAPI_INPUT:
            if (s->in != NULL) munmap(s->in, s->in_size);
            s->in = fd < 0 ? MAP_FAILED : mmap(NULL, m.size, PROT_READ, MAP_SHARED, fd, 0);
            if (s->in == MAP_FAILED) { s->in = NULL; s->in_size = 0; } else s->in_size = m.size;
            break;
        case AHL_VAAPI_DECODE:
            r = s->encoder ? -EINVAL : decode(s, &m);
            if (done(s->sock, r) != 0) goto end;
            break;
        case AHL_VAAPI_OUTPUT:
            if (fd < 0) { if (m.id < MAX_PICTURES) av_frame_free(&s->pictures[m.id]); break; }
            r = output(s, &m, fd);
            if (done(s->sock, r) != 0) goto end;
            break;
        case AHL_VAAPI_ENCODE:
            r = s->encoder ? encode(s, &m, fd) : -EINVAL;
            if (r != 0) LOG("encode: %s\n", strerror(-r));
            if (done(s->sock, r) != 0) goto end;
            break;
        case AHL_VAAPI_FLUSH:
            if (s->encoder) { s->ended = s->ended || s->ctx != NULL; close_encoder(s); }
            else { drop_pictures(s); avcodec_flush_buffers(s->ctx); }
            if (done(s->sock, 0) != 0) goto end;
            break;
        default:
            LOG("session: unknown message %u\n", m.type);
            goto end;
        }
        if (fd >= 0) close(fd);
    }
end:
    if (fd >= 0) close(fd);
    drop_pictures(s);
    if (s->vpp != VA_INVALID_ID) { vaDestroyContext(display(), s->vpp); vaDestroyConfig(display(), s->vpp_config); }
    close_encoder(s);
    if (s->in != NULL) munmap(s->in, s->in_size);
    close(s->sock);
    free(s);
    return NULL;
}

static _Atomic uint32_t encoder_instances;

/* waits for an encoder instance to end (no zombie) and frees its place */
static void* reap(void* pid) {
    waitpid((pid_t)(intptr_t)pid, NULL, 0);
    atomic_fetch_sub(&encoder_instances, 1u);
    return NULL;
}

/* an encoder instance of kind with the session socket sv1 (see the head); 0 or -errno */
static int32_t spawn_encoder(uint32_t kind, int32_t sv1) {
    if (atomic_fetch_add(&encoder_instances, 1u) >= AHL_VAAPI_MAX_ENCODERS) {
        atomic_fetch_sub(&encoder_instances, 1u);
        return -ENOSPC;
    }
    char k[12], parent[12];
    snprintf(k, sizeof k, "%u", kind);
    snprintf(parent, sizeof parent, "%d", (int)getpid());
    char* const args[] = {"ahl_vaapi", "--encoder", k, parent, NULL};
    posix_spawn_file_actions_t fa;
    posix_spawn_file_actions_init(&fa);
    posix_spawn_file_actions_adddup2(&fa, sv1, AHL_VAAPI_SESSION_FD);   /* not close-on-exec there */
    posix_spawn_file_actions_addclosefrom_np(&fa, AHL_VAAPI_SESSION_FD + 1);
    pid_t pid;
    const int32_t e = posix_spawn(&pid, "/proc/self/exe", &fa, NULL, args, environ);
    posix_spawn_file_actions_destroy(&fa);
    pthread_t t;
    if (e == 0 && pthread_create(&t, NULL, reap, (void*)(intptr_t)pid) == 0) { pthread_detach(t); return 0; }
    if (e == 0) { kill(pid, SIGKILL); waitpid(pid, NULL, 0); }
    atomic_fetch_sub(&encoder_instances, 1u);
    LOG("no encoder instance: %s\n", strerror(e != 0 ? e : EAGAIN));
    return e != 0 ? -e : -EAGAIN;
}

/* a session for a kind (an encoder with encoder): its socket to the HAL, or -errno */
static int32_t open_session(uint32_t kind, int32_t encoder, int32_t* out) {
    if (kind >= AHL_VAAPI_KINDS || device == NULL || !(probe() & (1u << ((encoder ? AHL_VAAPI_ENCODES : 0) + kind)))) return -ENOSYS;
    int32_t sv[2];
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) != 0) return -errno;
    if (encoder) {
        const int32_t r = spawn_encoder(kind, sv[1]);
        close(sv[1]);
        if (r != 0) { close(sv[0]); return r; }
        *out = sv[0];
        return 0;
    }
    session* s = calloc(1, sizeof *s);
    s->sock = sv[1]; s->kind = kind; s->vpp = VA_INVALID_ID;
    int32_t r = open_decoder(s);
    pthread_t t;
    if (r == 0 && pthread_create(&t, NULL, serve_session, s) == 0) { pthread_detach(t); *out = sv[0]; return 0; }
    avcodec_free_context(&s->ctx); free(s); close(sv[0]); close(sv[1]);
    return r != 0 ? r : -EAGAIN;
}

static void serve(int32_t control) {
    ahl_vaapi_msg m;
    int32_t fd;
    while (recv_msg(control, &m, &fd) == 0) {
        if (fd >= 0) close(fd);
        ahl_vaapi_msg reply = {.type = AHL_VAAPI_DONE};
        int32_t session_fd = -1;
        if (m.type == AHL_VAAPI_PROBE) reply.status = (int32_t)probe();
        else if (m.type == AHL_VAAPI_OPEN)
            reply.status = open_session((uint32_t)m.status, (m.flags & AHL_VAAPI_FLAG_OPEN_ENCODER) != 0, &session_fd);
        else reply.status = -EINVAL;
        const int32_t r = send_msg(control, &reply, session_fd);
        if (session_fd >= 0) close(session_fd);
        if (r != 0) break;
    }
}

/* an encoder instance (see the head): the session at AHL_VAAPI_SESSION_FD on a VA-API device of its own; ends with the
 * socket or with the helper (parent) */
static int32_t encoder_main(uint32_t kind, pid_t parent) {
    prctl(PR_SET_PDEATHSIG, SIGKILL);
    if (getppid() != parent) return 0;
    if (kind >= AHL_VAAPI_KINDS || !(probe() & (1u << (AHL_VAAPI_ENCODES + kind)))) return 1;
    session* s = calloc(1, sizeof *s);
    if (s == NULL) return 1;
    s->sock = AHL_VAAPI_SESSION_FD; s->kind = kind; s->encoder = 1; s->vpp = VA_INVALID_ID;
    serve_session(s);   /* an encoder opens with its first picture's settings */
    return 0;
}

int main(int argc, char** argv) {
    if (argc == 4 && strcmp(argv[1], "--encoder") == 0) return encoder_main((uint32_t)atoi(argv[2]), (pid_t)atoi(argv[3]));
    if (argc < 3) { fprintf(stderr, "usage: ahl_vaapi FD PROGRAM ARG...\n"); return 2; }
    const int32_t fd = atoi(argv[1]);
    int32_t sv[2];
    if (fd < 3 || socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) != 0) { perror("ahl_vaapi"); return 1; }
    const pid_t hal = getpid(), child = fork();
    if (child < 0) { perror("ahl_vaapi: fork"); return 1; }
    if (child == 0) {   /* the helper: ends with the HAL (the process that goes on as PROGRAM) */
        close(sv[0]);
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        if (getppid() != hal) _exit(0);
        serve(sv[1]);
        _exit(0);
    }
    close(sv[1]);
    if (dup2(sv[0], fd) < 0) { perror("ahl_vaapi: dup2"); return 1; }   /* the copy at FD is not close-on-exec */
    if (sv[0] != fd) close(sv[0]);
    else fcntl(fd, F_SETFD, 0);
    execvp(argv[2], argv + 2);
    perror("ahl_vaapi: exec");
    return 127;
}
