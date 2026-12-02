/*
 * Video output to an app Surface: an EGL window of libwegc_gl (a SurfaceView's BLASTBufferQueue, or the BufferQueue of a
 * SurfaceTexture, whose buffers then have the picture's size and the presentation time as timestamp). A renderer thread owns an EGL context on the window layer's
 * wl_display and draws each frame with GLES 3:
 *   VAAPI frames: vaExportSurfaceHandle (DRM PRIME, separate layers) -> EGLImages (EGL_EXT_image_dma_buf_import,
 *                 R8 + GR88) -> textures; the GPU reads the decoder's surface, nothing goes through the CPU
 *   software frames: planes uploaded as R8 (+ RG8) textures
 * and the same shader converts YUV to RGB (BT.601/709, limited/full range from the frame). Frames wait for their
 * presentation time; a few frames are read back (glReadPixels) and
 * logged, which the media smoke test checks against the test pattern.
 * Also here: VideoSink, the picture of MediaPlayer (libwegc_player): decodes a stream's packets with a codec component
 * and shows each frame when the player's clock (audio position) reaches it.
 */
#include "media.h"
#include <dlfcn.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <drm_fourcc.h>
#include <math.h>
#include <libavutil/display.h>
#include <libavutil/hwcontext.h>
#include <libavutil/hwcontext_vaapi.h>
#include <libavutil/pixdesc.h>
#include <libswscale/swscale.h>
#include <va/va.h>
#include <va/va_drmcommon.h>
#include <system/window.h>


static int64_t now_ns(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000000LL + t.tv_nsec; }

/* the NDK's ANativeWindow_fromSurface/ANativeWindow_release, as the host libandroid_runtime exports them (android::Surface
 * is not at offset 0 of its ANativeWindow, so the pointer in Surface.mNativeObject cannot be used directly) */
static void *(*from_surface)(JNIEnv *, jobject);
static void (*release_window)(void *);
void *surface_window(JNIEnv *e, jobject surface) {
    if (!surface) return NULL;
    if (!from_surface) {
        void *rt = dlopen("libandroid_runtime.so", RTLD_NOW | RTLD_NOLOAD);
        from_surface = rt ? dlsym(rt, "ANativeWindow_fromSurface") : NULL;
        release_window = rt ? dlsym(rt, "ANativeWindow_release") : NULL;
        if (!from_surface || !release_window) { MLOG("no ANativeWindow_fromSurface"); from_surface = NULL; return NULL; }
    }
    ANativeWindow *w = from_surface(e, surface);   /* acquires a reference */
    if (!w) MLOG("Surface without native window");
    return w;
}
void window_unref(void *anw) { if (anw && release_window) release_window(anw); }

/* ---------------- renderer ---------------- */
/* the calls on the surface go through libwegc_gl (loaded with libandroid_runtime): it knows Android's windows */
static struct {
    __typeof__(eglCreateWindowSurface) *create; __typeof__(eglDestroySurface) *destroy; __typeof__(eglMakeCurrent) *current;
    __typeof__(eglReleaseThread) *release; __typeof__(eglGetDisplay) *display; __typeof__(eglSwapInterval) *interval; __typeof__(eglQuerySurface) *query; __typeof__(eglSwapBuffers) *swap;
    PFNEGLPRESENTATIONTIMEANDROIDPROC time;
} wgl;
static int wgl_load(void) {
    void *l = dlopen("libwegc_gl.so", RTLD_NOW | RTLD_NOLOAD);
    if (!l) return -1;
    wgl.create = dlsym(l, "eglCreateWindowSurface"); wgl.destroy = dlsym(l, "eglDestroySurface"); wgl.current = dlsym(l, "eglMakeCurrent");
    wgl.release = dlsym(l, "eglReleaseThread"); wgl.display = dlsym(l, "eglGetDisplay"); wgl.interval = dlsym(l, "eglSwapInterval"); wgl.query = dlsym(l, "eglQuerySurface"); wgl.swap = dlsym(l, "eglSwapBuffers");
    wgl.time = (PFNEGLPRESENTATIONTIMEANDROIDPROC)dlsym(l, "eglPresentationTimeANDROID");
    return wgl.create && wgl.destroy && wgl.current && wgl.release && wgl.display && wgl.interval && wgl.query && wgl.swap && wgl.time ? 0 : -1;
}
#define RQ 4
typedef struct { AVFrame *f; int64_t t; } Item;
struct Renderer {
    ANativeWindow *anw; int queue, w, h;   /* queue: a BufferQueue, not a window */
    int rot;                               /* the picture turned clockwise as shown (0, 90, 180, 270) */
    EGLDisplay dpy; EGLContext ctx; EGLSurface surf;
    PFNEGLCREATEIMAGEKHRPROC create_image; PFNEGLDESTROYIMAGEKHRPROC destroy_image;
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC target_tex;
    GLuint prog, tex[3], vbo; GLint u_nv12, u_m, u_off, u_rot, u_rc;
    pthread_t th; pthread_mutex_t m; pthread_cond_t cv; int quit, ok, ready;
    Item q[RQ]; int qn;
    int64_t shown, dropped, import_ns, draw_ns, n_vaapi, n_sw;
    struct SwsContext *sws; AVFrame *conv;
};

static const char *vs_src =
    "#version 300 es\nin vec2 p; out vec2 uv; uniform mat2 rot; uniform vec2 rc;\n"
    "void main() { uv = rot * vec2((p.x + 1.0) * 0.5, (1.0 - p.y) * 0.5) + rc; gl_Position = vec4(p, 0.0, 1.0); }\n";
static const char *fs_src =
    "#version 300 es\nprecision highp float; in vec2 uv; out vec4 o;\n"
    "uniform sampler2D ty, tu, tv; uniform int nv12; uniform mat3 m; uniform vec3 off;\n"
    "void main() { float y = texture(ty, uv).r; vec2 c = nv12 == 1 ? texture(tu, uv).rg : vec2(texture(tu, uv).r, texture(tv, uv).r);\n"
    "  o = vec4(clamp(m * (vec3(y, c) - off), 0.0, 1.0), 1.0); }\n";

static GLuint shader(GLenum t, const char *s) {
    GLuint h = glCreateShader(t); glShaderSource(h, 1, &s, NULL); glCompileShader(h);
    GLint ok; glGetShaderiv(h, GL_COMPILE_STATUS, &ok);
    if (!ok) { char l[512]; glGetShaderInfoLog(h, sizeof l, NULL, l); MLOG("shader: %s", l); }
    return h;
}
static int gl_setup(Renderer *r) {
    r->dpy = wgl.display(EGL_DEFAULT_DISPLAY);   /* the window layer's */
    if (r->dpy == EGL_NO_DISPLAY || !eglInitialize(r->dpy, NULL, NULL)) { MLOG("renderer: eglInitialize failed"); return -1; }
    eglBindAPI(EGL_OPENGL_ES_API);
    const EGLint ca[] = {EGL_SURFACE_TYPE, EGL_WINDOW_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8,
                         EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
    EGLConfig cfg; EGLint n = 0;
    if (!eglChooseConfig(r->dpy, ca, &cfg, 1, &n) || n < 1) { MLOG("renderer: no EGL config"); return -1; }
    const EGLint cx[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    r->ctx = eglCreateContext(r->dpy, cfg, EGL_NO_CONTEXT, cx);
    r->surf = wgl.create(r->dpy, cfg, (EGLNativeWindowType)r->anw, NULL);
    if (r->ctx == EGL_NO_CONTEXT || r->surf == EGL_NO_SURFACE || !wgl.current(r->dpy, r->surf, r->surf, r->ctx)) {
        MLOG("renderer: EGL surface/context failed 0x%x", eglGetError()); return -1;
    }
    wgl.interval(r->dpy, 0);   /* paced by presentation times */
    r->create_image = (PFNEGLCREATEIMAGEKHRPROC)eglGetProcAddress("eglCreateImageKHR");
    r->destroy_image = (PFNEGLDESTROYIMAGEKHRPROC)eglGetProcAddress("eglDestroyImageKHR");
    r->target_tex = (PFNGLEGLIMAGETARGETTEXTURE2DOESPROC)eglGetProcAddress("glEGLImageTargetTexture2DOES");
    const char *ext = eglQueryString(r->dpy, EGL_EXTENSIONS);
    if (!ext || !strstr(ext, "EGL_EXT_image_dma_buf_import")) r->create_image = NULL;
    r->prog = glCreateProgram();
    glAttachShader(r->prog, shader(GL_VERTEX_SHADER, vs_src)); glAttachShader(r->prog, shader(GL_FRAGMENT_SHADER, fs_src));
    glBindAttribLocation(r->prog, 0, "p"); glLinkProgram(r->prog); glUseProgram(r->prog);
    glUniform1i(glGetUniformLocation(r->prog, "ty"), 0); glUniform1i(glGetUniformLocation(r->prog, "tu"), 1);
    glUniform1i(glGetUniformLocation(r->prog, "tv"), 2);
    r->u_nv12 = glGetUniformLocation(r->prog, "nv12"); r->u_m = glGetUniformLocation(r->prog, "m"); r->u_off = glGetUniformLocation(r->prog, "off");
    r->u_rot = glGetUniformLocation(r->prog, "rot"); r->u_rc = glGetUniformLocation(r->prog, "rc");
    glGenTextures(3, r->tex);
    for (int i = 0; i < 3; i++) {
        glActiveTexture(GL_TEXTURE0 + i); glBindTexture(GL_TEXTURE_2D, r->tex[i]);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }
    static const float quad[] = {-1, -1, 1, -1, -1, 1, 1, 1};
    glGenBuffers(1, &r->vbo); glBindBuffer(GL_ARRAY_BUFFER, r->vbo);
    glBufferData(GL_ARRAY_BUFFER, sizeof quad, quad, GL_STATIC_DRAW);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, 0); glEnableVertexAttribArray(0);
    MLOG("renderer: EGL %s, GL %s, dmabuf import %s", eglQueryString(r->dpy, EGL_VENDOR), (const char *)glGetString(GL_RENDERER),
         r->create_image ? "yes" : "no");
    return 0;
}

/* YUV -> RGB for the frame's matrix and range (unspecified: BT.601 below 720 lines, else BT.709) */
static void set_matrix(Renderer *r, const AVFrame *f) {
    int bt709 = f->colorspace == AVCOL_SPC_BT709 || (f->colorspace == AVCOL_SPC_UNSPECIFIED && f->height >= 720);
    int full = f->color_range == AVCOL_RANGE_JPEG;
    float kr = bt709 ? 0.2126f : 0.299f, kb = bt709 ? 0.0722f : 0.114f, kg = 1 - kr - kb;
    float ys = full ? 1 : 255.0f / 219, cs = full ? 1 : 255.0f / 224;
    /* columns: Y, U, V */
    float m[9] = {ys, ys, ys,
                  0, -cs * 2 * (1 - kb) * kb / kg, cs * 2 * (1 - kb),
                  cs * 2 * (1 - kr), -cs * 2 * (1 - kr) * kr / kg, 0};
    glUniformMatrix3fv(r->u_m, 1, GL_FALSE, m);
    glUniform3f(r->u_off, full ? 0 : 16 / 255.0f, 128 / 255.0f, 128 / 255.0f);
}

static void upload(GLuint tex, int unit, GLenum ifmt, GLenum fmt, int w, int h, const uint8_t *p, int ls, int bpp) {
    glActiveTexture(GL_TEXTURE0 + unit); glBindTexture(GL_TEXTURE_2D, tex);
    glPixelStorei(GL_UNPACK_ROW_LENGTH, ls / bpp); glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    glTexImage2D(GL_TEXTURE_2D, 0, ifmt, w, h, 0, fmt, GL_UNSIGNED_BYTE, p);
    glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
}

/* VAAPI frame -> two EGLImages on the decoder's own dmabufs; returns the number of images (0: failed) */
static int import_vaapi(Renderer *r, AVFrame *f, EGLImageKHR img[2]) {
    if (!r->create_image) return 0;
    AVHWFramesContext *fc = (AVHWFramesContext *)f->hw_frames_ctx->data;
    VADisplay vd = ((AVVAAPIDeviceContext *)fc->device_ctx->hwctx)->display;
    VASurfaceID sid = (VASurfaceID)(uintptr_t)f->data[3];
    VADRMPRIMESurfaceDescriptor d;
    if (vaExportSurfaceHandle(vd, sid, VA_SURFACE_ATTRIB_MEM_TYPE_DRM_PRIME_2,
                              VA_EXPORT_SURFACE_READ_ONLY | VA_EXPORT_SURFACE_SEPARATE_LAYERS, &d) != VA_STATUS_SUCCESS) return 0;
    vaSyncSurface(vd, sid);
    int n = 0;
    for (uint32_t l = 0; l < d.num_layers && l < 2; l++) {
        int o = d.layers[l].object_index[0];
        uint64_t mod = d.objects[o].drm_format_modifier;
        int w = l ? (f->width + 1) / 2 : f->width, h = l ? (f->height + 1) / 2 : f->height;
        EGLint a[] = {EGL_WIDTH, w, EGL_HEIGHT, h, EGL_LINUX_DRM_FOURCC_EXT, (EGLint)d.layers[l].drm_format,
                      EGL_DMA_BUF_PLANE0_FD_EXT, d.objects[o].fd, EGL_DMA_BUF_PLANE0_OFFSET_EXT, (EGLint)d.layers[l].offset[0],
                      EGL_DMA_BUF_PLANE0_PITCH_EXT, (EGLint)d.layers[l].pitch[0],
                      EGL_DMA_BUF_PLANE0_MODIFIER_LO_EXT, (EGLint)(mod & 0xffffffff), EGL_DMA_BUF_PLANE0_MODIFIER_HI_EXT, (EGLint)(mod >> 32),
                      EGL_NONE};
        if (mod == DRM_FORMAT_MOD_INVALID) a[12] = EGL_NONE;
        img[n] = r->create_image(r->dpy, EGL_NO_CONTEXT, EGL_LINUX_DMA_BUF_EXT, NULL, a);
        if (img[n] == EGL_NO_IMAGE_KHR) { MLOG("renderer: dmabuf import failed 0x%x (fourcc %.4s)", eglGetError(), (char *)&d.layers[l].drm_format); break; }
        n++;
    }
    for (uint32_t i = 0; i < d.num_objects; i++) close(d.objects[i].fd);   /* the EGLImages hold their own references */
    if (n != 2 || d.num_layers != 2) { for (int i = 0; i < n; i++) r->destroy_image(r->dpy, img[i]); return 0; }
    return 2;
}

static void readback(Renderer *r, int w, int h) {
    uint8_t px[4][4]; int pts[4][2] = {{w / 4, h * 3 / 4}, {w * 3 / 4, h * 3 / 4}, {w / 4, h / 4}, {w * 3 / 4, h / 4}};   /* TL TR BL BR */
    for (int i = 0; i < 4; i++) glReadPixels(pts[i][0], pts[i][1], 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px[i]);
    MLOG("render frame %lld %dx%d %s TL=%d,%d,%d TR=%d,%d,%d BL=%d,%d,%d BR=%d,%d,%d", (long long)r->shown, w, h,
         r->n_vaapi > r->n_sw ? "vaapi-dmabuf" : "software", px[0][0], px[0][1], px[0][2], px[1][0], px[1][1], px[1][2],
         px[2][0], px[2][1], px[2][2], px[3][0], px[3][1], px[3][2]);
}

static void draw(Renderer *r, AVFrame *f, int64_t t) {
    int64_t t0 = now_ns();
    EGLImageKHR img[2]; int ni = 0;
    glUseProgram(r->prog);
    if (f->format == AV_PIX_FMT_VAAPI) {
        ni = import_vaapi(r, f, img);
        if (ni) {
            for (int i = 0; i < 2; i++) { glActiveTexture(GL_TEXTURE0 + i); glBindTexture(GL_TEXTURE_2D, r->tex[i]); r->target_tex(GL_TEXTURE_2D, img[i]); }
            glUniform1i(r->u_nv12, 1); r->n_vaapi++;
        } else {   /* no dmabuf import: through the CPU */
            AVFrame *s = av_frame_alloc();
            if (av_hwframe_transfer_data(s, f, 0) < 0) { av_frame_free(&s); return; }
            av_frame_copy_props(s, f); av_frame_unref(f); av_frame_move_ref(f, s); av_frame_free(&s);
        }
    }
    if (!ni) {
        AVFrame *s = f;
        if (f->format != AV_PIX_FMT_YUV420P && f->format != AV_PIX_FMT_YUVJ420P && f->format != AV_PIX_FMT_NV12) {
            if (!r->conv) r->conv = av_frame_alloc();
            av_frame_unref(r->conv);
            r->conv->format = AV_PIX_FMT_YUV420P; r->conv->width = f->width; r->conv->height = f->height;
            av_frame_get_buffer(r->conv, 0);
            r->sws = sws_getCachedContext(r->sws, f->width, f->height, f->format, f->width, f->height, AV_PIX_FMT_YUV420P, SWS_BILINEAR, NULL, NULL, NULL);
            sws_scale(r->sws, (const uint8_t *const *)f->data, f->linesize, 0, f->height, r->conv->data, r->conv->linesize);
            av_frame_copy_props(r->conv, f); s = r->conv;
        }
        int cw = (s->width + 1) / 2, ch = (s->height + 1) / 2;
        upload(r->tex[0], 0, GL_R8, GL_RED, s->width, s->height, s->data[0], s->linesize[0], 1);
        if (s->format == AV_PIX_FMT_NV12) { upload(r->tex[1], 1, GL_RG8, GL_RG, cw, ch, s->data[1], s->linesize[1], 2); glUniform1i(r->u_nv12, 1); }
        else {
            upload(r->tex[1], 1, GL_R8, GL_RED, cw, ch, s->data[1], s->linesize[1], 1);
            upload(r->tex[2], 2, GL_R8, GL_RED, cw, ch, s->data[2], s->linesize[2], 1);
            glUniform1i(r->u_nv12, 0);
        }
        r->n_sw++;
    }
    int64_t t1 = now_ns();
    set_matrix(r, f);
    /* where each point shown takes its color from, turned clockwise: 90 (v, 1-u), 180 (1-u, 1-v), 270 (1-v, u) */
    static const float rot[4][6] = {{1, 0, 0, 1, 0, 0}, {0, -1, 1, 0, 0, 1}, {-1, 0, 0, -1, 1, 1}, {0, 1, -1, 0, 1, 0}};
    const float *q = rot[r->rot / 90 & 3];
    glUniformMatrix2fv(r->u_rot, 1, GL_FALSE, q); glUniform2f(r->u_rc, q[4], q[5]);
    const int bw = r->rot % 180 ? f->height : f->width, bh = r->rot % 180 ? f->width : f->height;
    EGLint w = 0, h = 0;
    if (r->queue && (r->w != bw || r->h != bh)) native_window_set_buffers_dimensions(r->anw, r->w = bw, r->h = bh);
    wgl.query(r->dpy, r->surf, EGL_WIDTH, &w); wgl.query(r->dpy, r->surf, EGL_HEIGHT, &h);
    glViewport(0, 0, w, h);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    r->shown++;
    if (r->shown == 1 || r->shown % 60 == 0) readback(r, w, h);
    if (r->queue) wgl.time(r->dpy, r->surf, t ? t : f->best_effort_timestamp * 1000);   /* releaseOutputBuffer without a time: the frame's */
    wgl.swap(r->dpy, r->surf);
    for (int i = 0; i < ni; i++) r->destroy_image(r->dpy, img[i]);
    r->import_ns += t1 - t0; r->draw_ns += now_ns() - t1;
}

static void *rn_run(void *u) {
    Renderer *r = u;
    int ok = gl_setup(r) == 0;
    pthread_mutex_lock(&r->m); r->ok = ok; r->ready = 1; pthread_cond_broadcast(&r->cv);
    while (ok) {
        while (!r->quit && r->qn == 0) pthread_cond_wait(&r->cv, &r->m);
        if (r->quit) break;
        Item it = r->q[0];
        int64_t wait = it.t ? it.t - now_ns() : 0;
        if (wait > 0) {   /* presentation time: wait for it (or for a newer frame / flush) */
            if (wait > 1000000000LL) wait = 1000000000LL;
            struct timespec ts; clock_gettime(CLOCK_REALTIME, &ts);
            int64_t d = ts.tv_sec * 1000000000LL + ts.tv_nsec + wait;
            ts.tv_sec = d / 1000000000LL; ts.tv_nsec = d % 1000000000LL;
            pthread_cond_timedwait(&r->cv, &r->m, &ts);
            continue;   /* look at the queue again (time reached, newer frames, flush) */
        }
        memmove(r->q, r->q + 1, --r->qn * sizeof *r->q);
        pthread_cond_broadcast(&r->cv);
        pthread_mutex_unlock(&r->m);
        draw(r, it.f, it.t);
        av_frame_free(&it.f);
        pthread_mutex_lock(&r->m);
    }
    for (int i = 0; i < r->qn; i++) av_frame_free(&r->q[i].f);
    r->qn = 0;
    pthread_mutex_unlock(&r->m);
    if (r->shown)
        MLOG("renderer: %lld frames shown (%lld vaapi-dmabuf, %lld software), %lld dropped, upload/import %.0f us, draw+swap %.0f us per frame",
             (long long)r->shown, (long long)r->n_vaapi, (long long)r->n_sw, (long long)r->dropped,
             r->import_ns / 1000.0 / r->shown, r->draw_ns / 1000.0 / r->shown);
    if (r->dpy != EGL_NO_DISPLAY) {
        wgl.current(r->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (r->surf != EGL_NO_SURFACE) wgl.destroy(r->dpy, r->surf);
        if (r->ctx != EGL_NO_CONTEXT) eglDestroyContext(r->dpy, r->ctx);
        wgl.release();
    }
    sws_freeContext(r->sws); av_frame_free(&r->conv);
    JNIEnv *e;   /* a SurfaceTexture's frame listener attached the thread */
    if ((*media_jvm)->GetEnv(media_jvm, (void **)&e, JNI_VERSION_1_6) == JNI_OK) (*media_jvm)->DetachCurrentThread(media_jvm);
    return NULL;
}

Renderer *rn_open(void *anw) {
    ANativeWindow *w = anw; uint64_t usage = 0;
    if (!w || !w->perform || wgl_load() != 0) return NULL;
    native_window_get_consumer_usage(w, &usage);
    Renderer *r = calloc(1, sizeof *r);
    r->anw = anw; r->queue = !(usage & 0x800 /* GRALLOC_USAGE_HW_COMPOSER */); r->dpy = EGL_NO_DISPLAY; r->ctx = EGL_NO_CONTEXT; r->surf = EGL_NO_SURFACE;
    pthread_mutex_init(&r->m, NULL); pthread_cond_init(&r->cv, NULL);
    pthread_create(&r->th, NULL, rn_run, r);
    pthread_mutex_lock(&r->m);
    while (!r->ready) pthread_cond_wait(&r->cv, &r->m);
    int ok = r->ok;
    pthread_mutex_unlock(&r->m);
    if (!ok) { pthread_join(r->th, NULL); free(r); return NULL; }
    return r;
}
void rn_queue(Renderer *r, AVFrame *f, int64_t t) {
    pthread_mutex_lock(&r->m);
    if (r->qn == RQ) { av_frame_free(&r->q[0].f); memmove(r->q, r->q + 1, --r->qn * sizeof *r->q); r->dropped++; }
    r->q[r->qn++] = (Item){f, t};
    pthread_cond_broadcast(&r->cv);
    pthread_mutex_unlock(&r->m);
}
void rn_flush(Renderer *r) {
    pthread_mutex_lock(&r->m);
    for (int i = 0; i < r->qn; i++) av_frame_free(&r->q[i].f);
    r->qn = 0; pthread_cond_broadcast(&r->cv);
    pthread_mutex_unlock(&r->m);
}
void rn_close(Renderer *r) {
    pthread_mutex_lock(&r->m); r->quit = 1; pthread_cond_broadcast(&r->cv); pthread_mutex_unlock(&r->m);
    pthread_join(r->th, NULL);
    free(r);
}

/* ---------------- VideoSink (MediaPlayer) ---------------- */
#define VQ 480   /* MediaPlayer queues a demuxed stretch of video ahead of its clock */
struct VideoSink {
    wegc_codec *c; Renderer *r; void *anw; AVRational tb;
    clock_fn clock; void *clock_u;
    pthread_t th; pthread_mutex_t m; pthread_cond_t cv;
    AVPacket *q[VQ]; int head, n, busy, flushing, quit, frames;   /* NULL in the queue: end of stream */
};
static int vs_stopped(VideoSink *v) { pthread_mutex_lock(&v->m); int s = v->flushing || v->quit; pthread_mutex_unlock(&v->m); return s; }
static void vs_picture(void *u, const wegc_frame *w) {   /* show it when the player's clock reaches it; late frames (> 100 ms) are dropped */
    VideoSink *v = u;
    while (!vs_stopped(v)) {
        int64_t d = (int64_t)w->tag - v->clock(v->clock_u);
        if (d <= 0) {
            AVFrame *f = d < -100000 && v->frames > 0 ? NULL : av_frame_clone(w->frame);
            if (f) { rn_queue(v->r, f, now_ns()); v->frames++; }
            return;
        }
        usleep(d > 10000 ? 10000 : d);
    }
}
static void *vs_run(void *u) {
    VideoSink *v = u;
    pthread_mutex_lock(&v->m);
    for (;;) {
        while (!v->quit && v->n == 0) pthread_cond_wait(&v->cv, &v->m);
        if (v->quit) break;
        AVPacket *p = v->q[v->head]; v->head = (v->head + 1) % VQ; v->n--; v->busy = 1;
        pthread_cond_broadcast(&v->cv);
        pthread_mutex_unlock(&v->m);
        if (p) {
            int64_t t = p->pts != AV_NOPTS_VALUE ? av_rescale_q(p->pts, v->tb, (AVRational){1, 1000000}) : 0;
            if (wegc_codec_process(v->c, p->data, p->size, (uint64_t)t, p->flags & AV_PKT_FLAG_KEY ? WEGC_CODEC_KEY : 0) < 0) MLOG("player video: decoder error");
        } else wegc_codec_drain(v->c);
        av_packet_free(&p);
        pthread_mutex_lock(&v->m); v->busy = 0; pthread_cond_broadcast(&v->cv);
    }
    pthread_mutex_unlock(&v->m);
    return NULL;
}
VideoSink *vs_open(void *anw, const AVCodecParameters *par, AVRational tb, clock_fn clock, void *clock_u) {
    const wegc_codec_desc *d = codec_desc_of(par->codec_id);
    if (!d) { MLOG("player: no decoder for %s", avcodec_get_name(par->codec_id)); return NULL; }
    Renderer *r = rn_open(anw);
    if (!r) return NULL;
    /* the file's display matrix (a phone's portrait recording): shown turned, as NuPlayer has the Surface turn it */
    const AVPacketSideData *dm = av_packet_side_data_get(par->coded_side_data, par->nb_coded_side_data, AV_PKT_DATA_DISPLAYMATRIX);
    if (dm && dm->size >= 9 * sizeof(int32_t)) r->rot = ((int)lrint(-av_display_rotation_get((const int32_t *)dm->data)) % 360 + 360) % 360 / 90 * 90;
    VideoSink *v = calloc(1, sizeof *v);
    v->r = r; v->anw = anw; v->tb = tb; v->clock = clock; v->clock_u = clock_u;
    pthread_mutex_init(&v->m, NULL); pthread_cond_init(&v->cv, NULL);
    wegc_codec_config c = {.width = par->width, .height = par->height};
    wegc_codec_sink s = {.u = v, .picture = vs_picture};
    v->c = wegc_codec_open(d, &c, &s);
    if (!v->c) { rn_close(r); free(v); return NULL; }
    if (par->extradata_size) wegc_codec_process(v->c, par->extradata, par->extradata_size, 0, WEGC_CODEC_CONFIG);   /* avcC as is: FFmpeg reads it */
    pthread_create(&v->th, NULL, vs_run, v);
    MLOG("player: video %s %dx%d with %s", avcodec_get_name(par->codec_id), par->width, par->height, d->name);
    return v;
}
int vs_packet(VideoSink *v, AVPacket *pkt) {
    AVPacket *p = pkt ? av_packet_clone(pkt) : NULL;
    if (pkt && !p) return -1;
    pthread_mutex_lock(&v->m);
    while (v->n == VQ && !v->quit && !v->flushing) pthread_cond_wait(&v->cv, &v->m);
    int full = v->n == VQ || v->quit;
    if (!full) { v->q[(v->head + v->n++) % VQ] = p; pthread_cond_broadcast(&v->cv); }
    pthread_mutex_unlock(&v->m);
    if (full) av_packet_free(&p);
    return full ? -1 : 0;
}
static void vs_drop(VideoSink *v) { for (; v->n; v->n--, v->head = (v->head + 1) % VQ) av_packet_free(&v->q[v->head]); }
void vs_flush(VideoSink *v) {
    pthread_mutex_lock(&v->m); v->flushing = 1; vs_drop(v); pthread_cond_broadcast(&v->cv);
    while (v->busy) pthread_cond_wait(&v->cv, &v->m);
    wegc_codec_flush(v->c);
    pthread_mutex_unlock(&v->m);
    rn_flush(v->r);
    pthread_mutex_lock(&v->m); v->flushing = 0; v->frames = 0; pthread_mutex_unlock(&v->m);
}
int vs_frames(VideoSink *v) { return v->frames; }
void vs_close(VideoSink *v) {
    pthread_mutex_lock(&v->m); v->quit = 1; pthread_cond_broadcast(&v->cv); pthread_mutex_unlock(&v->m);
    pthread_join(v->th, NULL);
    vs_drop(v);
    wegc_codec_close(v->c); rn_close(v->r);
    free(v);
}

JavaVM *media_jvm;
JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *r) { (void)r; media_jvm = vm; return JNI_VERSION_1_6; }
