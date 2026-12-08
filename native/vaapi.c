/*
 * ahl_vaapi FD PROGRAM ARG...: the VA-API helper of AHL's Codec2 HAL (aosp/vendor/ahl/hal/codec2, protocol ahl_vaapi.h).
 * It makes the control socket pair, runs PROGRAM (the HAL's sandbox, box.sh hal) with one end at fd FD and serves the other
 * in a child that ends with it. It decodes with FFmpeg's VA-API decoders (hardware only: a stream the GPU does not decode
 * fails, there is no software path here) and copies a picture by the video processor into the dma-buf of the HAL's
 * graphic block (imported as a VA surface, DRM PRIME 2, linear NV12).
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <unistd.h>
#include <libavcodec/avcodec.h>
#include <libavutil/hwcontext.h>
#include <libavutil/hwcontext_vaapi.h>
#include <va/va.h>
#include <va/va_drmcommon.h>
#include <va/va_vpp.h>

#include "ahl_vaapi.h"

#define LOG(...) fprintf(stderr, "ahl_vaapi: " __VA_ARGS__)
#define MAX_PICTURES 64u

/* FFmpeg's own decoder of each kind by name: those have the VA-API hwaccel (for AV1 FFmpeg's default is libdav1d, without);
 * the VA-API profiles of its 8 and 10 bit streams (VAProfileNone: none; AV1's profile 0 has both) */
static const struct { const char* decoder; VAProfile profile, profile10; } kinds[AHL_VAAPI_KINDS] = {
    [AHL_VAAPI_AVC] = {"h264", VAProfileH264High, VAProfileNone},
    [AHL_VAAPI_HEVC] = {"hevc", VAProfileHEVCMain, VAProfileHEVCMain10},
    [AHL_VAAPI_VP9] = {"vp9", VAProfileVP9Profile0, VAProfileVP9Profile2},
    [AHL_VAAPI_AV1] = {"av1", VAProfileAV1Profile0, VAProfileAV1Profile0},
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
    LOG("%s: decodes mask 0x%x\n", vaQueryVendorString(display()), mask);
    return mask;
}

/* ---------------- a session: one decoder of a component ---------------- */
typedef struct session {
    int32_t sock;
    uint32_t kind;
    AVCodecContext* ctx;
    uint8_t* in;            /* the input memfd, mapped */
    uint32_t in_size;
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

/* picture id by the video processor into the dma-buf fd (linear NV12 or P010 by the HAL's plane layout) */
static int32_t output(session* s, const ahl_vaapi_msg* m, int32_t fd) {
    AVFrame* f = m->id < MAX_PICTURES ? s->pictures[m->id] : NULL;
    if (f == NULL) return -ENOENT;
    const off_t size = lseek(fd, 0, SEEK_END);
    if (size <= 0) return -EINVAL;
    VADRMPRIMESurfaceDescriptor d = {0};
    const int32_t p010 = (m->flags & AHL_VAAPI_FLAG_OUTPUT_P010) != 0;
    d.fourcc = p010 ? VA_FOURCC_P010 : VA_FOURCC_NV12; d.width = m->width; d.height = m->height; d.num_objects = 1;
    d.objects[0].fd = fd; d.objects[0].size = (uint32_t)size; d.objects[0].drm_format_modifier = 0;   /* DRM_FORMAT_MOD_LINEAR */
    d.num_layers = 2;
    d.layers[0].drm_format = p010 ? 0x20363152 : 0x20203852; d.layers[0].num_planes = 1;   /* R16 or R8 */
    d.layers[0].offset[0] = m->offset[0]; d.layers[0].pitch[0] = m->pitch[0];
    d.layers[1].drm_format = p010 ? 0x32335247 : 0x38385247; d.layers[1].num_planes = 1;   /* GR1616 or GR88 */
    d.layers[1].offset[0] = m->offset[1]; d.layers[1].pitch[0] = m->pitch[1];
    VASurfaceAttrib a[2] = {0};
    a[0].type = VASurfaceAttribMemoryType; a[0].flags = VA_SURFACE_ATTRIB_SETTABLE;
    a[0].value.type = VAGenericValueTypeInteger; a[0].value.value.i = VA_SURFACE_ATTRIB_MEM_TYPE_DRM_PRIME_2;
    a[1].type = VASurfaceAttribExternalBufferDescriptor; a[1].flags = VA_SURFACE_ATTRIB_SETTABLE;
    a[1].value.type = VAGenericValueTypePointer; a[1].value.value.p = &d;
    VASurfaceID dst;
    if (vaCreateSurfaces(display(), p010 ? VA_RT_FORMAT_YUV420_10 : VA_RT_FORMAT_YUV420, m->width, m->height, &dst, 1, a, 2) != VA_STATUS_SUCCESS) return -EINVAL;
    int32_t r = 0;
    if (s->vpp == VA_INVALID_ID) {
        if (vaCreateConfig(display(), VAProfileNone, VAEntrypointVideoProc, NULL, 0, &s->vpp_config) != VA_STATUS_SUCCESS
                || vaCreateContext(display(), s->vpp_config, (int32_t)m->width, (int32_t)m->height, VA_PROGRESSIVE, NULL, 0, &s->vpp) != VA_STATUS_SUCCESS) {
            s->vpp = VA_INVALID_ID;
            vaDestroySurfaces(display(), &dst, 1);
            return -ENOSYS;
        }
    }
    const VARectangle region = {.x = 0, .y = 0, .width = (uint16_t)f->width, .height = (uint16_t)f->height};
    VAProcPipelineParameterBuffer pp = {0};
    pp.surface = (VASurfaceID)(uintptr_t)f->data[3];
    pp.surface_region = &region;
    pp.output_region = &region;
    VABufferID b;
    if (vaCreateBuffer(display(), s->vpp, VAProcPipelineParameterBufferType, sizeof pp, 1, &pp, &b) != VA_STATUS_SUCCESS) r = -ENOMEM;
    else {
        if (vaBeginPicture(display(), s->vpp, dst) != VA_STATUS_SUCCESS || vaRenderPicture(display(), s->vpp, &b, 1) != VA_STATUS_SUCCESS
                || vaEndPicture(display(), s->vpp) != VA_STATUS_SUCCESS || vaSyncSurface(display(), dst) != VA_STATUS_SUCCESS) r = -EIO;
        vaDestroyBuffer(display(), b);
    }
    vaDestroySurfaces(display(), &dst, 1);
    av_frame_free(&s->pictures[m->id]);
    return r;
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
            r = decode(s, &m);
            if (done(s->sock, r) != 0) goto end;
            break;
        case AHL_VAAPI_OUTPUT:
            if (fd < 0) { if (m.id < MAX_PICTURES) av_frame_free(&s->pictures[m.id]); break; }
            r = output(s, &m, fd);
            if (done(s->sock, r) != 0) goto end;
            break;
        case AHL_VAAPI_FLUSH:
            drop_pictures(s);
            avcodec_flush_buffers(s->ctx);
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
    avcodec_free_context(&s->ctx);
    if (s->in != NULL) munmap(s->in, s->in_size);
    close(s->sock);
    free(s);
    return NULL;
}

/* a session for a kind: its socket to the HAL, or -errno */
static int32_t open_session(uint32_t kind, int32_t* out) {
    if (kind >= AHL_VAAPI_KINDS || device == NULL || !(probe() & (1u << kind))) return -ENOSYS;
    int32_t sv[2];
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) != 0) return -errno;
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
        else if (m.type == AHL_VAAPI_OPEN) reply.status = open_session((uint32_t)m.status, &session_fd);
        else reply.status = -EINVAL;
        const int32_t r = send_msg(control, &reply, session_fd);
        if (session_fd >= 0) close(session_fd);
        if (r != 0) break;
    }
}

int main(int argc, char** argv) {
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
