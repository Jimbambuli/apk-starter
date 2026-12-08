/*
 * ahl-vaenc: one VA-API encoder (vaenc.h), started by an app process in the app's own sandbox, with the socket on fd 3 and no
 * other descriptor but the log. It keeps the sandbox's bounds (namespaces, no capabilities, the app's seccomp filter) and adds
 * its own before the first byte from the app is read: Landlock (the system's files, the GPU; no file of the app) and the
 * seccomp filter of isolated processes (no sockets, nothing opened for writing, no exec, no other process). The app is not
 * trusted: every number is checked, the memfd has to be sealed. It ends with the socket or with the app.
 */
#define _GNU_SOURCE
#include "vaenc.h"
#include "seal.h"
#include "hevc_params.h"
#include <dlfcn.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <libavutil/hwcontext.h>
#include <libavutil/opt.h>
#include <va/va.h>

#define SOCK 3
#define VLOG(...) do { fprintf(stderr, "ahl-vaenc: " __VA_ARGS__); fputc('\n', stderr); } while (0)

static AVBufferRef *dev;
static AVCodecContext *x;
static vaenc_config c;
static uint8_t *map; static uint32_t used;   /* of the room for packets, in this request */
static int32_t fed, headers;

/* Another bit rate in the session: FFmpeg sends the rate control's parameters with IDR pictures only, so this program's own
 * vaCreateBuffer and vaBeginPicture stand before libva's: they keep what FFmpeg sent and send it with the new rate along with the next picture */
static struct { uint32_t type; VAEncMiscParameterRateControl rc; } rc_buffer;
static struct { uint32_t type; VAEncMiscParameterHRD hrd; } hrd_buffer;
static int32_t rc_rate, rc_new;   /* of rc_buffer (the target); 0: nothing to send */
VAStatus vaCreateBuffer(VADisplay d, VAContextID x, VABufferType type, unsigned int size, unsigned int n, void *data, VABufferID *id) {
    static VAStatus (*next)(VADisplay, VAContextID, VABufferType, unsigned int, unsigned int, void *, VABufferID *);
    if (!next) next = dlsym(RTLD_NEXT, "vaCreateBuffer");
    if (type == VAEncMiscParameterBufferType && data) {
        const VAEncMiscParameterBuffer *m = data;
        if (m->type == VAEncMiscParameterTypeRateControl && size >= sizeof rc_buffer) { memcpy(&rc_buffer, data, sizeof rc_buffer); rc_rate = c.bitrate; }
        if (m->type == VAEncMiscParameterTypeHRD && size >= sizeof hrd_buffer) memcpy(&hrd_buffer, data, sizeof hrd_buffer);
    }
    return next(d, x, type, size, n, data, id);
}
static void send_misc(VADisplay d, VAContextID x, void *data, unsigned int size) {
    VABufferID b;
    if (vaCreateBuffer(d, x, VAEncMiscParameterBufferType, size, 1, data, &b) == VA_STATUS_SUCCESS) { vaRenderPicture(d, x, &b, 1); vaDestroyBuffer(d, b); }
}
VAStatus vaBeginPicture(VADisplay d, VAContextID x, VASurfaceID s) {
    static VAStatus (*next)(VADisplay, VAContextID, VASurfaceID);
    if (!next) next = dlsym(RTLD_NEXT, "vaBeginPicture");
    const VAStatus r = next(d, x, s);
    if (r == VA_STATUS_SUCCESS && rc_new && rc_rate) {
        const double f = (double)rc_new / rc_rate;
        rc_buffer.rc.bits_per_second = (uint32_t)(rc_buffer.rc.bits_per_second * f);
        hrd_buffer.hrd.buffer_size = (uint32_t)(hrd_buffer.hrd.buffer_size * f);
        hrd_buffer.hrd.initial_buffer_fullness = (uint32_t)(hrd_buffer.hrd.initial_buffer_fullness * f);
        c.bitrate = rc_new; rc_new = 0;
        send_misc(d, x, &rc_buffer, sizeof rc_buffer);
        if (hrd_buffer.hrd.buffer_size) send_misc(d, x, &hrd_buffer, sizeof hrd_buffer);
    }
    return r;
}

static int32_t open_encoder(void) {
    const AVCodec *codec = avcodec_find_encoder_by_name(c.hevc ? "hevc_vaapi" : "h264_vaapi");
    if (!codec || !(x = avcodec_alloc_context3(codec))) return -1;
    x->time_base = (AVRational){1, 1000000};
    x->framerate = av_d2q(c.fps_milli / 1000.0, 1000);
    x->flags |= AV_CODEC_FLAG_GLOBAL_HEADER | AV_CODEC_FLAG_COPY_OPAQUE;   /* parameter sets as codec specific data; the tag */
    x->width = c.width; x->height = c.height; x->pix_fmt = AV_PIX_FMT_VAAPI; x->profile = c.profile;
    if (c.level > 9) x->level = c.level;   /* 1b: FFmpeg finds it itself */
    rc_rate = rc_new = 0; hrd_buffer.hrd.buffer_size = 0;
    x->bit_rate = c.bitrate; x->gop_size = c.gop; x->max_b_frames = 0;
    if (c.cbr) { x->rc_max_rate = x->bit_rate; x->rc_buffer_size = c.bitrate; }
    x->color_range = c.color_range; x->color_primaries = c.color_primaries; x->color_trc = c.color_transfer; x->colorspace = c.color_matrix;
    av_opt_set(x->priv_data, "async_depth", "1", 0);   /* a picture's packet comes with it */
    if (!(x->hw_frames_ctx = av_hwframe_ctx_alloc(dev))) return -1;
    AVHWFramesContext *h = (AVHWFramesContext *)x->hw_frames_ctx->data;
    h->format = AV_PIX_FMT_VAAPI; h->sw_format = AV_PIX_FMT_NV12; h->width = c.width; h->height = c.height; h->initial_pool_size = 8;
    if (av_hwframe_ctx_init(x->hw_frames_ctx) < 0 || avcodec_open2(x, codec, NULL) < 0) { avcodec_free_context(&x); return -1; }
    fed = 0;
    return 0;
}

static int32_t answer(const vaenc_msg *m) {
    ssize_t n;
    while ((n = send(SOCK, m, sizeof *m, MSG_NOSIGNAL)) < 0 && errno == EINTR) { }
    return n == (ssize_t)sizeof *m ? 0 : -1;
}
static int32_t packet(const uint8_t *d, int32_t size, int64_t tag, uint32_t flags) {
    const uint32_t at = vaenc_out(&c) + used;
    if (size <= 0) return 0;
    if ((uint32_t)size > vaenc_size(&c) - at) { VLOG("a packet of %d bytes has no room", size); return -1; }
    memcpy(map + at, d, (size_t)size);
    used += (uint32_t)size;
    const vaenc_msg m = {.type = VAENC_PACKET, .flags = flags, .offset = at, .size = (uint32_t)size, .tag = tag};
    return answer(&m);
}
static int32_t packets(void) {
    AVPacket *p = av_packet_alloc();
    int32_t r = p ? 0 : -1;
    while (r == 0 && avcodec_receive_packet(x, p) == 0) {
        if (!headers) {   /* HEVC: the driver's own, which are not those FFmpeg announces */
            uint8_t *b; int32_t n = hevc_params(p->data, p->size, &b);
            r = packet(b, n, 0, VAENC_CONFIG);
            av_free(b);
            headers = 1;
        }
        if (r == 0) r = packet(p->data, p->size, (int64_t)(intptr_t)p->opaque, p->flags & AV_PKT_FLAG_KEY ? VAENC_KEY : 0);
        av_packet_unref(p);
    }
    av_packet_free(&p);
    return r;
}

static int32_t in(int32_t v, int32_t lo, int32_t hi) { return v >= lo && v <= hi; }
static int32_t do_open(const vaenc_msg *m, int32_t fd) {
    if (map || fd < 0) return -1;
    c = m->c;
    struct stat st;
    if (!in(c.hevc, 0, 1) || !in(c.width, 1, VAENC_MAX) || !in(c.height, 1, VAENC_MAX) || !in(c.bitrate, 1, 1000000000) || !in(c.fps_milli, 1, 1000000)
        || !in(c.gop, 1, 1 << 20) || !in(c.profile, 1, 1 << 12) || !in(c.level, 0, 255) || !in(c.cbr, 0, 1) || !in(c.color_range, 0, AVCOL_RANGE_NB - 1)
        || !in(c.color_primaries, 0, 255) || !in(c.color_transfer, 0, 255) || !in(c.color_matrix, 0, 255)) return -1;
    const int32_t seals = fcntl(fd, F_GET_SEALS);   /* -1: no memfd */
    if (seals < 0 || !(seals & F_SEAL_SHRINK) || fstat(fd, &st) != 0 || st.st_size != (off_t)vaenc_size(&c)) return -1;
    if ((map = mmap(NULL, vaenc_size(&c), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0)) == MAP_FAILED) { map = NULL; return -1; }
    if (open_encoder() < 0) return -1;
    if (c.hevc) return 0;
    headers = 1;
    return packet(x->extradata, x->extradata_size, 0, VAENC_CONFIG);
}
static int32_t do_frame(const vaenc_msg *m) {
    if (!map || (!x && open_encoder() < 0)) return -1;
    AVFrame *hw = av_frame_alloc(), *sw = av_frame_alloc();
    int32_t r = -1;
    if (hw && sw && av_hwframe_get_buffer(x->hw_frames_ctx, hw, 0) == 0) {
        const int32_t pitch = (int32_t)vaenc_pitch(&c);
        sw->format = AV_PIX_FMT_NV12; sw->width = c.width; sw->height = c.height;
        sw->data[0] = map; sw->data[1] = map + (size_t)pitch * c.height;
        sw->linesize[0] = sw->linesize[1] = pitch;
        if (av_hwframe_transfer_data(hw, sw, 0) == 0) {
            hw->pts = m->time_us; hw->opaque = (void *)(intptr_t)m->tag;
            hw->color_range = x->color_range; hw->color_primaries = x->color_primaries; hw->color_trc = x->color_trc; hw->colorspace = x->colorspace;
            hw->pict_type = m->flags & VAENC_KEY ? AV_PICTURE_TYPE_I : AV_PICTURE_TYPE_NONE;
            const int32_t e = avcodec_send_frame(x, hw);
            if (e == 0 || e == AVERROR(EAGAIN)) { fed = 1; r = packets(); }
        }
    }
    av_frame_free(&hw); av_frame_free(&sw);
    return r;
}
static int32_t do_end(int32_t drain) {   /* the encoder is opened again with the next picture */
    int32_t r = 0;
    if (!map) return -1;
    if (x && drain && fed) { avcodec_send_frame(x, NULL); r = packets(); }
    avcodec_free_context(&x);
    return r;
}
static int32_t do_bitrate(int32_t rate) {
    if (!map || !in(rate, 1, 1000000000)) return -1;
    if (x) rc_new = rate; else c.bitrate = rate;
    return 0;
}

/* one message and what came along; its length, 0: the end */
static ssize_t receive(vaenc_msg *m, int32_t *fd) {
    union { char b[CMSG_SPACE(sizeof(int))]; struct cmsghdr align; } cb;
    struct iovec io = {m, sizeof *m};
    struct msghdr h = {.msg_iov = &io, .msg_iovlen = 1, .msg_control = cb.b, .msg_controllen = CMSG_LEN(sizeof(int))};
    ssize_t n;
    *fd = -1;
    while ((n = recvmsg(SOCK, &h, MSG_CMSG_CLOEXEC)) < 0 && errno == EINTR) { }
    if (n <= 0) return 0;
    for (struct cmsghdr *cm = CMSG_FIRSTHDR(&h); cm; cm = CMSG_NXTHDR(&h, cm))   /* room for one */
        if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS && cm->cmsg_len == CMSG_LEN(sizeof(int))) memcpy(fd, CMSG_DATA(cm), sizeof(int));
    return n;
}

int main(void) {
    const struct rlimit core = {0, 0}, files = {64, 64}, data = {1u << 30, 1u << 30};
    setrlimit(RLIMIT_CORE, &core); setrlimit(RLIMIT_NOFILE, &files); setrlimit(RLIMIT_DATA, &data);
    const int32_t app = (int32_t)syscall(SYS_pidfd_open, getppid(), 0);   /* readable: the app has ended (-1: an old kernel, the socket tells) */
    const char *ro[] = {"/usr", "/etc", "/sys", "/app", "/run/ld-so-cache-dir"};
    if (prctl(PR_SET_DUMPABLE, 0, 0, 0, 0) != 0) return 1;
    if (seal_landlock_abi() >= 1 && seal_landlock(ro, sizeof ro / sizeof ro[0], "/dev/dri", NULL, 0) != 0) { VLOG("Landlock: %s", strerror(errno)); return 1; }
    const int32_t no_gpu = av_hwdevice_ctx_create(&dev, AV_HWDEVICE_TYPE_VAAPI, NULL, NULL, 0) < 0;
    if (seal_seccomp() != 0) { VLOG("seccomp: %s", strerror(errno)); return 1; }
    for (;;) {
        struct pollfd p[2] = {{SOCK, POLLIN, 0}, {app, POLLIN, 0}};
        while (poll(p, 2, -1) < 0 && errno == EINTR) { }
        if (p[1].revents) break;
        vaenc_msg m; int32_t fd;
        const ssize_t n = receive(&m, &fd);
        if (n == 0) break;
        vaenc_msg done = {.type = VAENC_DONE, .status = -1};
        used = 0;
        if (n == (ssize_t)sizeof m && !no_gpu) switch (m.type) {
        case VAENC_OPEN: done.status = do_open(&m, fd); break;
        case VAENC_FRAME: done.status = do_frame(&m); break;
        case VAENC_DRAIN: done.status = do_end(1); break;
        case VAENC_FLUSH: done.status = do_end(0); break;
        case VAENC_BITRATE: done.status = do_bitrate(m.c.bitrate); break;
        }
        if (fd >= 0) close(fd);
        if (answer(&done) < 0) break;
    }
    avcodec_free_context(&x); av_buffer_unref(&dev);
    return 0;
}
