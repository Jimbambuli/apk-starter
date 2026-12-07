// Android-only parts of Android's libEGL/libGLESv1_CM. EGL entry points that see Android objects: the default display is Mesa's
// Wayland platform on a compositor in the process (ahl_wlsrv.h; the desktop's GPU), an ANativeWindow is the producer side of a
// BufferQueue, as on a device, and the surfaces are those here (struct Surf). Everything else passes through to Mesa, except:
//   EGL_NATIVE_BUFFER_ANDROID: the dmabuf in the buffer's handle (vendor/ahl/gralloc)
#define EGL_EGLEXT_PROTOTYPES
#define GL_GLEXT_PROTOTYPES
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <GLES/gl.h>
#include <cutils/native_handle.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <hardware/gralloc.h>
#include <poll.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include <atomic>
#include <map>
#include <mutex>
#include <set>
#include <string>
#include <vector>
#include <system/window.h>

#include "ahl_gralloc.h"
#include "ahl_wl.h"
#include "ahl_wlsrv.h"

void* ahl_gl_sym(const char* name);
#define REAL(name) static auto real = reinterpret_cast<decltype(&name)>(ahl_gl_sym(#name))

static void* wlwin(const char* name) {
    void* lib = dlopen("libwlwin.so", RTLD_NOW | RTLD_NOLOAD);
    return lib ? dlsym(lib, name) : nullptr;
}
// of the host libandroid_runtime (vendor/ahl/gpu), which has the buffers
static void* runtime(const char* name) {
    void* lib = dlopen("libandroid_runtime.so", RTLD_NOW | RTLD_NOLOAD);
    return lib ? dlsym(lib, name) : nullptr;
}

static ANativeWindow* window_of(void* win) {
    auto* w = static_cast<ANativeWindow*>(win);
    return w && w->common.magic == ANDROID_NATIVE_WINDOW_MAGIC && w->perform ? w : nullptr;
}
void* ahl_gbm_device();
static void* ahl_egl_display();

extern "C" {
EGLDisplay eglGetDisplay(EGLNativeDisplayType d) {
    static auto real = reinterpret_cast<EGLDisplay (*)(EGLNativeDisplayType)>(ahl_gl_sym("eglGetDisplay"));
    if (d == EGL_DEFAULT_DISPLAY) {
        static auto gpd = reinterpret_cast<EGLDisplay (*)(EGLenum, void*, const EGLAttrib*)>(ahl_gl_sym("eglGetPlatformDisplay"));
        if (void* display = ahl_egl_display()) return gpd(EGL_PLATFORM_WAYLAND_KHR, display, nullptr);
    }
    return real(d);
}
EGLDisplay eglGetPlatformDisplay(EGLenum platform, void* native, const EGLAttrib* attribs) {
    static auto real = reinterpret_cast<decltype(&eglGetPlatformDisplay)>(ahl_gl_sym("eglGetPlatformDisplay"));
    if (platform != EGL_PLATFORM_ANDROID_KHR) return real(platform, native, attribs);
    return eglGetDisplay(static_cast<EGLNativeDisplayType>(native));
}
// As Android's libEGL (egl_display_t): eglInitialize/eglTerminate are reference counted per display. hwui and an app's
// GLSurfaceView share the window layer's display; Mesa would terminate it for both on the app's eglTerminate (hwui then
// aborts with EGL_NOT_INITIALIZED).
static std::mutex sInitMu;
static std::map<EGLDisplay, int> sInitCount;
EGLBoolean eglInitialize(EGLDisplay dpy, EGLint* major, EGLint* minor) {
    static auto real = reinterpret_cast<EGLBoolean (*)(EGLDisplay, EGLint*, EGLint*)>(ahl_gl_sym("eglInitialize"));
    EGLBoolean r = real(dpy, major, minor);
    if (r) { std::lock_guard<std::mutex> l(sInitMu); sInitCount[dpy]++; }
    return r;
}
EGLBoolean eglTerminate(EGLDisplay dpy) {
    static auto real = reinterpret_cast<EGLBoolean (*)(EGLDisplay)>(ahl_gl_sym("eglTerminate"));
    {
        std::lock_guard<std::mutex> l(sInitMu);
        auto i = sInitCount.find(dpy);
        if (i != sInitCount.end() && --i->second > 0) return EGL_TRUE;
        if (i != sInitCount.end()) sInitCount.erase(i);
    }
    return real(dpy);
}
}

namespace {
thread_local EGLint sError = EGL_SUCCESS;   // of the calls answered here
EGLBoolean fail(EGLint error) {
    sError = error;
    return EGL_FALSE;
}

// ---- the GPU's render node; what Mesa makes the framebuffers with (a compositor in the process, ahl_wlsrv.h) ----
struct Device {
    void* gbm = nullptr;   // of vendor/ahl/gralloc
    dev_t node = 0;
    decltype(&ahl_srv_surface_new) surfaceNew = nullptr;
    decltype(&ahl_srv_surface_free) surfaceFree = nullptr;
    decltype(&ahl_srv_take) take = nullptr;
    decltype(&ahl_srv_give_back) giveBack = nullptr;
    decltype(&ahl_srv_poke) poke = nullptr;

    Device() {
        auto node = reinterpret_cast<int32_t (*)()>(wlwin("ahl_render_node"));
        int fd = -1;
        if (node) {
            fd = node();
        } else {   // no window layer
            char path[32];
            for (int i = 128; fd < 0 && i < 192; i++) {
                snprintf(path, sizeof path, "/dev/dri/renderD%d", i);
                fd = open(path, O_RDWR | O_CLOEXEC);
            }
        }
        struct stat st {};
        if (fd < 0 || fstat(fd, &st) != 0) return;
        void* lib = dlopen("libgbm.so.1", RTLD_NOW);
        auto create = lib ? reinterpret_cast<void* (*)(int)>(dlsym(lib, "gbm_create_device")) : nullptr;
        gbm = create ? create(fd) : nullptr;
        if (gbm && !allocates(lib)) {
            // a driver that makes no buffers counts as no GPU (virtio-gpu without 3D: Mesa's kms_swrast wants dumb
            // buffers, which a render node refuses): every buffer is a memfd then (vendor/ahl/gralloc)
            reinterpret_cast<void (*)(void*)>(dlsym(lib, "gbm_device_destroy"))(gbm);
            gbm = nullptr;
        }
        if (gbm) this->node = st.st_rdev;
        else close(fd);
    }
    bool allocates(void* lib) {   // a linear ARGB8888 buffer, as the gralloc asks for one
        constexpr uint32_t kArgb8888 = 0x34325241, kUseLinear = 1 << 4;
        auto boCreate = reinterpret_cast<void* (*)(void*, uint32_t, uint32_t, uint32_t, uint32_t)>(dlsym(lib, "gbm_bo_create"));
        void* bo = boCreate ? boCreate(gbm, 64, 64, kArgb8888, kUseLinear) : nullptr;
        if (bo) reinterpret_cast<void (*)(void*)>(dlsym(lib, "gbm_bo_destroy"))(bo);
        return bo != nullptr;
    }
    wl_display* display() {   // with the first EGL display
        static wl_display* d = connect();
        return d;
    }
    wl_display* connect() {
        std::vector<ahl_srv_format> formats;
        if (gbm) {
            static const uint32_t kCodes[] = {0x34325241, 0x34325258, 0x34324241, 0x34324258, 0x36314752, 0x30335241, 0x30335258, 0x30334241, 0x30334258, 0x48344241, 0x48344258};
            auto of = reinterpret_cast<decltype(&ahl_dmabuf_modifiers)>(wlwin("ahl_dmabuf_modifiers"));
            for (uint32_t code : kCodes) {   // what the compositor takes (and a buffer here can be); not known in this process: linear ones
                uint64_t m[256];
                int32_t n = of ? of(code, m, 256) : 0;
                for (int32_t i = 0; i < n; i++) formats.push_back({code, m[i]});
                if (!of) formats.push_back({code, 0});
            }
        }
        void* lib = dlopen("libahl_wlsrv.so", RTLD_NOW);
        if (!lib) return nullptr;
        auto open = reinterpret_cast<decltype(&ahl_srv_open)>(dlsym(lib, "ahl_srv_open"));
        surfaceNew = reinterpret_cast<decltype(surfaceNew)>(dlsym(lib, "ahl_srv_surface_new"));
        surfaceFree = reinterpret_cast<decltype(surfaceFree)>(dlsym(lib, "ahl_srv_surface_free"));
        take = reinterpret_cast<decltype(take)>(dlsym(lib, "ahl_srv_take"));
        giveBack = reinterpret_cast<decltype(giveBack)>(dlsym(lib, "ahl_srv_give_back"));
        poke = reinterpret_cast<decltype(poke)>(dlsym(lib, "ahl_srv_poke"));
        return open ? open(formats.empty() ? 0 : static_cast<uint64_t>(node), formats.data(), static_cast<int32_t>(formats.size())) : nullptr;
    }
    static Device& get() {
        static auto* d = new Device();
        return *d;
    }
};

struct ahl_producer;   // vendor/ahl/gpu
struct Producer {
    ahl_producer* (*open)(ANativeWindow*, void (*released)(void*), void*);
    void (*close)(ahl_producer*);
    int (*queue)(ahl_producer*, ANativeWindowBuffer*, int);
    ANativeWindowBuffer* (*reclaim)(ahl_producer*);
    ANativeWindowBuffer* (*make)(const ahl_planes*);
    void (*unref)(ANativeWindowBuffer*);
    static const Producer* get() {
        static const Producer p = {reinterpret_cast<decltype(open)>(runtime("ahl_producer_open")),
                                   reinterpret_cast<decltype(close)>(runtime("ahl_producer_close")),
                                   reinterpret_cast<decltype(queue)>(runtime("ahl_producer_queue")),
                                   reinterpret_cast<decltype(reclaim)>(runtime("ahl_producer_reclaim")),
                                   reinterpret_cast<decltype(make)>(runtime("ahl_buffer_make")),
                                   reinterpret_cast<decltype(unref)>(runtime("ahl_buffer_unref"))};
        return p.open && p.close && p.queue && p.reclaim && p.make && p.unref ? &p : nullptr;
    }
};

// the frames of a window that go through its queue themselves, and come back
struct Flow {
    ahl_producer* producer = nullptr;
    ahl_srv_surface* srv = nullptr;
    std::map<uint64_t, ahl_srv_buffer*> out;   // in the queue, by the id of the buffer
};
std::mutex sFlowMu;
std::set<Flow*> sFlows;
void released(void* d) {   // the queue has a free one (any thread)
    std::lock_guard<std::mutex> l(sFlowMu);
    auto* f = static_cast<Flow*>(d);
    if (sFlows.count(f) && f->srv) Device::get().poke(f->srv);
}
void reclaim(void* d) {   // the server's thread
    std::lock_guard<std::mutex> l(sFlowMu);
    auto* f = static_cast<Flow*>(d);
    if (!sFlows.count(f) || !f->producer) return;
    const Producer* p = Producer::get();
    while (ANativeWindowBuffer* b = p->reclaim(f->producer)) {
        if (const ahl_buffer* w = ahl_buffer_of(b->handle)) {   // (from a queue of another process: the same buffer, another object)
            auto i = f->out.find(w->id);
            if (i != f->out.end()) {
                Device::get().giveBack(i->second);
                f->out.erase(i);
            }
        }
        p->unref(b);
    }
}

// An EGL surface of Android's: of the ANativeWindow of a BufferQueue, or a pbuffer (window null). GL draws on a wl_egl_window of the
// compositor in the process.
//   frames for the desktop's compositor (BLASTBufferQueue): Mesa's buffers go through the queue themselves (Flow)
//   for other consumers: eglSwapBuffers copies framebuffer 0 into a buffer of the queue, whose memory is linear (Mesa swaps only
//   to make the framebuffer larger)
struct Surf {
    ANativeWindow* window = nullptr;
    EGLDisplay dpy = EGL_NO_DISPLAY;
    EGLSurface surface = EGL_NO_SURFACE;
    wl_surface* wlSurface = nullptr;
    void* eglWindow = nullptr;
    Flow* flow = nullptr;
    bool direct = false;   // frames go through the queue themselves
    EGLint width = 0, height = 0, bufferWidth = 0, bufferHeight = 0, samples = 0;
    std::map<ANativeWindowBuffer*, EGLImage> images;   // of the queue's dmabufs
    int current = 0;       // threads it is current on
    bool srgb = false;     // EGL_GL_COLORSPACE: its framebuffer is sRGB encoded, so are the buffers
    bool fresh = true;     // nothing is drawn yet of the next frame
    bool destroyed = false;
};
std::mutex sMu;
std::set<Surf*> sSurfs;
thread_local Surf *sDraw = nullptr, *sRead = nullptr;

Surf* find(EGLSurface s) {
    std::lock_guard<std::mutex> l(sMu);
    auto i = sSurfs.find(static_cast<Surf*>(s));
    return i == sSurfs.end() ? nullptr : *i;
}
EGLSurface real_of(EGLSurface s) {
    Surf* o = find(s);
    return o ? o->surface : s;
}

template <typename T> T wlegl(const char* name) {
    static void* lib = dlopen("libwayland-egl.so.1", RTLD_NOW);
    return lib ? reinterpret_cast<T>(dlsym(lib, name)) : nullptr;
}

void free_images(Surf* o) {
    for (auto& [buffer, image] : o->images) {
        eglDestroyImage(o->dpy, image);
        buffer->common.decRef(&buffer->common);
    }
    o->images.clear();
}
void free_surf(Surf* o) {
    REAL(eglDestroySurface);
    free_images(o);
    ahl_producer* producer = nullptr;
    std::vector<ahl_srv_buffer*> out;
    if (o->flow) {
        std::lock_guard<std::mutex> l(sFlowMu);
        sFlows.erase(o->flow);
        producer = o->flow->producer;
        for (auto& [id, b] : o->flow->out) out.push_back(b);
    }
    if (producer) Producer::get()->close(producer);
    else if (o->window) native_window_api_disconnect(o->window, NATIVE_WINDOW_API_EGL);
    if (o->window) o->window->common.decRef(&o->window->common);
    if (o->surface != EGL_NO_SURFACE) real(o->dpy, o->surface);
    if (o->eglWindow) wlegl<void (*)(void*)>("wl_egl_window_destroy")(o->eglWindow);
    for (ahl_srv_buffer* b : out) Device::get().giveBack(b);
    if (o->flow && o->flow->srv) Device::get().surfaceFree(o->flow->srv);
    delete o->flow;
    delete o;
}
// the thread's current surfaces; a destroyed one is freed when it is current nowhere any more
void set_current(Surf* draw, Surf* read) {
    Surf* old[2] = {sDraw, sRead};
    Surf* gone[2] = {};
    sDraw = draw;
    sRead = read;
    {
        std::lock_guard<std::mutex> l(sMu);
        if (draw) draw->current++;
        if (read) read->current++;
        for (int i = 0; i < 2; i++)
            if (old[i] && --old[i]->current == 0 && old[i]->destroyed) gone[i] = old[i];
    }
    for (Surf* o : gone)
        if (o) free_surf(o);
}

bool extension(EGLDisplay dpy, const char* name) {
    const char* e = eglQueryString(dpy, EGL_EXTENSIONS);
    return e && strstr(e, name);
}

// the size of the next buffer: the producer's (native_window_set_buffers_dimensions) or the consumer's
void next_size(ANativeWindow* window, EGLint* w, EGLint* h) {
    static auto size = reinterpret_cast<void (*)(ANativeWindow*, int*, int*)>(runtime("ahl_window_size"));
    if (size) size(window, w, h);
}
// direct: the window is connected (as a producer of its own buffers)
EGLSurface create_surf(EGLDisplay dpy, EGLConfig config, ANativeWindow* window, bool direct, EGLint width, EGLint height, const EGLint* attribs) {
    Device& d = Device::get();
    auto create = wlegl<void* (*)(void*, int, int)>("wl_egl_window_create");
    if (!d.display() || !create) return fail(EGL_BAD_NATIVE_WINDOW), EGL_NO_SURFACE;
    auto* o = new Surf{.dpy = dpy, .flow = new Flow(), .direct = direct, .width = width > 0 ? width : 1, .height = height > 0 ? height : 1};
    o->flow->srv = d.surfaceNew(&o->wlSurface, reclaim, o->flow);
    if (!o->flow->srv) {
        delete o->flow;
        delete o;
        return fail(EGL_BAD_ALLOC), EGL_NO_SURFACE;
    }
    {
        std::lock_guard<std::mutex> l(sFlowMu);
        sFlows.insert(o->flow);
    }
    o->eglWindow = create(o->wlSurface, o->width, o->height);
    static auto real = reinterpret_cast<decltype(&eglCreateWindowSurface)>(ahl_gl_sym("eglCreateWindowSurface"));
    EGLSurface s = real(dpy, config, reinterpret_cast<EGLNativeWindowType>(o->eglWindow), attribs);
    if (s == EGL_NO_SURFACE) {
        free_surf(o);
        return s;
    }
    if (direct) {
        ahl_producer* p = Producer::get()->open(window, released, o->flow);
        if (!p) {
            o->surface = s;
            free_surf(o);
            return fail(EGL_BAD_NATIVE_WINDOW), EGL_NO_SURFACE;
        }
        std::lock_guard<std::mutex> l(sFlowMu);
        o->flow->producer = p;
    }
    o->window = window;
    o->surface = s;
    o->bufferWidth = o->width;
    o->bufferHeight = o->height;
    for (const EGLint* a = attribs; a && *a != EGL_NONE; a += 2) o->srgb |= a[0] == EGL_GL_COLORSPACE_KHR && a[1] == EGL_GL_COLORSPACE_SRGB_KHR;
    if (window) window->common.incRef(&window->common);
    eglGetConfigAttrib(dpy, config, EGL_SAMPLES, &o->samples);
    if (window && o->srgb) native_window_set_buffers_data_space(window, HAL_DATASPACE_V0_SRGB);   // as Android's libEGL
    std::lock_guard<std::mutex> l(sMu);
    sSurfs.insert(o);
    return o;
}
// Android's libEGL: the window of a BufferQueue; a released SurfaceTexture is no valid window
EGLSurface create_window(EGLDisplay dpy, EGLConfig config, ANativeWindow* window, const EGLint* attribs) {
    uint64_t usage = 0;
    native_window_get_consumer_usage(window, &usage);
    const bool direct = Producer::get() && (usage & GRALLOC_USAGE_HW_COMPOSER) && !(usage & GRALLOC_USAGE_SW_READ_MASK);
    int w = 0, h = 0;
    next_size(window, &w, &h);
    if (direct) {
        native_window_set_buffers_format(window, HAL_PIXEL_FORMAT_BGRA_8888);   // frames in memory, if there is no GPU
        if (!Device::get().gbm) native_window_set_usage(window, GRALLOC_USAGE_SW_WRITE_OFTEN);
        return create_surf(dpy, config, window, true, w, h, attribs);
    }
    if (native_window_api_connect(window, NATIVE_WINDOW_API_EGL) != 0) return fail(EGL_BAD_NATIVE_WINDOW), EGL_NO_SURFACE;
    // as Android's libEGL: the format of the config; a consumer that reads with the CPU gets memory, not the GPU's
    EGLint alpha = 0;
    eglGetConfigAttrib(dpy, config, EGL_ALPHA_SIZE, &alpha);
    native_window_set_buffers_format(window, alpha > 0 ? HAL_PIXEL_FORMAT_RGBA_8888 : HAL_PIXEL_FORMAT_RGBX_8888);
    native_window_set_usage(window, usage & GRALLOC_USAGE_SW_READ_MASK ? GRALLOC_USAGE_SW_WRITE_OFTEN : GRALLOC_USAGE_HW_RENDER | GRALLOC_USAGE_HW_TEXTURE);
    EGLSurface s = create_surf(dpy, config, window, false, w, h, attribs);
    if (s == EGL_NO_SURFACE) native_window_api_disconnect(window, NATIVE_WINDOW_API_EGL);
    return s;
}

struct Bindings {   // GL state the copy changes
    GLint draw = 0, read = 0, renderbuffer = 0, packBuffer = 0, packAlign = 4, packRow = 0, packSkipRows = 0, packSkipPixels = 0;
    GLboolean scissor = GL_FALSE;
    bool es3;
    explicit Bindings(bool es3) : es3(es3) {
        scissor = glIsEnabled(GL_SCISSOR_TEST);
        glGetIntegerv(GL_PACK_ALIGNMENT, &packAlign);
        glGetIntegerv(es3 ? GL_DRAW_FRAMEBUFFER_BINDING : GL_FRAMEBUFFER_BINDING, &draw);
        if (!es3) return;
        glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &read);
        glGetIntegerv(GL_RENDERBUFFER_BINDING, &renderbuffer);
        glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &packBuffer);
        glGetIntegerv(GL_PACK_ROW_LENGTH, &packRow);
        glGetIntegerv(GL_PACK_SKIP_ROWS, &packSkipRows);
        glGetIntegerv(GL_PACK_SKIP_PIXELS, &packSkipPixels);
    }
    ~Bindings() {
        if (scissor) glEnable(GL_SCISSOR_TEST);
        glPixelStorei(GL_PACK_ALIGNMENT, packAlign);
        if (!es3) {
            glBindFramebuffer(GL_FRAMEBUFFER, draw);
            return;
        }
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
        glBindRenderbuffer(GL_RENDERBUFFER, renderbuffer);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, packBuffer);
        glPixelStorei(GL_PACK_ROW_LENGTH, packRow);
        glPixelStorei(GL_PACK_SKIP_ROWS, packSkipRows);
        glPixelStorei(GL_PACK_SKIP_PIXELS, packSkipPixels);
    }
};

// a fence of what GL was told so far: the GPU's, -1: done
int gl_fence(EGLDisplay dpy) {
    if (extension(dpy, "EGL_ANDROID_native_fence_sync")) {
        EGLSyncKHR sync = eglCreateSyncKHR(dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, nullptr);
        if (sync != EGL_NO_SYNC_KHR) {
            glFlush();
            int fd = eglDupNativeFenceFDANDROID(dpy, sync);
            eglDestroySyncKHR(dpy, sync);
            if (fd >= 0) return fd;
        }
    }
    glFinish();
    return -1;
}
// framebuffer 0 (bottom row first) into the dmabuf (top row first); the GPU's fence, -1: done
int blit(Surf* o, ANativeWindowBuffer* b) {
    EGLImage& image = o->images[b];
    if (!image) {
        image = eglCreateImage(o->dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, b, nullptr);
        b->common.incRef(&b->common);
    }
    GLuint fb[2], rb[2];
    glGenFramebuffers(2, fb);
    glGenRenderbuffers(2, rb);
    GLuint from = 0;
    if (o->samples > 0) {   // a multisampled framebuffer is resolved unflipped and unscaled first
        glBindRenderbuffer(GL_RENDERBUFFER, rb[1]);
        glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, o->width, o->height);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fb[1]);
        glFramebufferRenderbuffer(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, rb[1]);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
        glBlitFramebuffer(0, 0, o->width, o->height, 0, 0, o->width, o->height, GL_COLOR_BUFFER_BIT, GL_NEAREST);
        from = fb[1];
    }
    glBindRenderbuffer(GL_RENDERBUFFER, rb[0]);
    glEGLImageTargetRenderbufferStorageOES(GL_RENDERBUFFER, image);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fb[0]);
    glFramebufferRenderbuffer(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, rb[0]);
    glBindFramebuffer(GL_READ_FRAMEBUFFER, from);
    bool same = o->width == b->width && o->height == b->height;
    glBlitFramebuffer(0, 0, o->width, o->height, 0, b->height, b->width, 0, GL_COLOR_BUFFER_BIT, same ? GL_NEAREST : GL_LINEAR);
    glDeleteFramebuffers(2, fb);
    glDeleteRenderbuffers(2, rb);
    return gl_fence(o->dpy);
}

// framebuffer 0 into the pixels of a buffer (a consumer that reads with the CPU; GLES without framebuffer blits; sRGB, which a blit decodes)
void read_pixels(Surf* o, ANativeWindowBuffer* b, bool es3) {
    glBindFramebuffer(es3 ? GL_READ_FRAMEBUFFER : GL_FRAMEBUFFER, 0);
    glPixelStorei(GL_PACK_ALIGNMENT, 4);
    if (es3) {
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        glPixelStorei(GL_PACK_ROW_LENGTH, 0);
        glPixelStorei(GL_PACK_SKIP_ROWS, 0);
        glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
    }
    int w = o->width < b->width ? o->width : b->width, h = o->height < b->height ? o->height : b->height;
    std::vector<uint32_t> rows(static_cast<size_t>(w) * h);
    glReadPixels(0, o->height - h, w, h, GL_RGBA, GL_UNSIGNED_BYTE, rows.data());
    static auto lock = reinterpret_cast<int (*)(ANativeWindowBuffer*, uint64_t, void**)>(runtime("ahl_buffer_lock"));
    static auto unlock = reinterpret_cast<void (*)(ANativeWindowBuffer*)>(runtime("ahl_buffer_unlock"));
    void* px = nullptr;
    if (!lock || lock(b, GRALLOC_USAGE_SW_WRITE_OFTEN, &px) != 0) return;
    for (int y = 0; y < h; y++)
        memcpy(static_cast<uint32_t*>(px) + static_cast<size_t>(y) * b->stride, &rows[static_cast<size_t>(h - 1 - y) * w], w * 4ull);
    unlock(b);
}

// the size the consumer (or the producer, native_window_set_buffers_dimensions) wants for the next frame. Mesa keeps its back
// buffer over wl_egl_window_resize until a swap, so where Mesa does not swap a smaller picture is in the corner of the
// framebuffer and a larger one takes a swap (interval 0: nothing is waited for)
void update_size(Surf* o) {
    if (o != sDraw || !o->window || !o->fresh) return;
    int w = o->width, h = o->height;
    next_size(o->window, &w, &h);
    if (w <= 0 || h <= 0 || (w == o->width && h == o->height)) return;
    o->width = w;
    o->height = h;
    auto resize = wlegl<void (*)(void*, int, int, int, int)>("wl_egl_window_resize");
    if (o->direct) return resize(o->eglWindow, w, h, 0, 0);
    if (w <= o->bufferWidth && h <= o->bufferHeight) return;
    if (w > o->bufferWidth) o->bufferWidth = w;
    if (h > o->bufferHeight) o->bufferHeight = h;
    resize(o->eglWindow, o->bufferWidth, o->bufferHeight, 0, 0);
    static auto swap = reinterpret_cast<decltype(&eglSwapBuffers)>(ahl_gl_sym("eglSwapBuffers"));
    swap(o->dpy, o->surface);
}

// a frame in memory (no GPU) into a buffer of the queue
EGLBoolean queue_memory(Surf* o, ahl_srv_buffer* f) {
    ANativeWindow* w = o->window;
    native_window_set_buffers_dimensions(w, static_cast<int>(f->planes.width), static_cast<int>(f->planes.height));
    ANativeWindowBuffer* b = nullptr;
    int fence = -1;
    const int e = w->dequeueBuffer(w, &b, &fence);
    native_window_set_buffers_dimensions(w, 0, 0);
    if (e != 0) return EGL_FALSE;
    if (fence >= 0) close(fence);   // (the CPU's, or none)
    static auto lock = reinterpret_cast<int (*)(ANativeWindowBuffer*, uint64_t, void**)>(runtime("ahl_buffer_lock"));
    static auto unlock = reinterpret_cast<void (*)(ANativeWindowBuffer*)>(runtime("ahl_buffer_unlock"));
    void* px = nullptr;
    if (f->data && lock && lock(b, GRALLOC_USAGE_SW_WRITE_OFTEN, &px) == 0) {
        for (int y = 0; y < b->height && y < static_cast<int>(f->planes.height); y++)
            memcpy(static_cast<uint32_t*>(px) + static_cast<size_t>(y) * static_cast<size_t>(b->stride), static_cast<char*>(f->data) + size_t{f->planes.pitch[0]} * static_cast<size_t>(y),
                   static_cast<size_t>(std::min(b->width, static_cast<int>(f->planes.width))) * 4);
        unlock(b);
    }
    return w->queueBuffer(w, b, -1) == 0;
}

// the back buffer that was just drawn, through the queue
EGLBoolean swap_direct(Surf* o) {
    REAL(eglSwapBuffers);
    Device& d = Device::get();
    const Producer* p = Producer::get();
    if (!real(o->dpy, o->surface)) return EGL_FALSE;
    ahl_srv_buffer* f = d.take(o->flow->srv, 2000);
    o->fresh = true;
    if (!f) return fail(EGL_BAD_SURFACE);
    EGLBoolean ok = EGL_FALSE;
    if (f->planes.fd < 0) {
        ok = queue_memory(o, f);
        d.giveBack(f);
    } else {
        if (!f->user) {
            f->user = p->make(&f->planes);
            f->destroy = [](void* b) { if (b) Producer::get()->unref(static_cast<ANativeWindowBuffer*>(b)); };
        }
        auto* b = static_cast<ANativeWindowBuffer*>(f->user);
        const ahl_buffer* w = b ? ahl_buffer_of(b->handle) : nullptr;
        if (w) {
            std::lock_guard<std::mutex> l(sFlowMu);
            o->flow->out[w->id] = f;
        }
        ok = w && p->queue(o->flow->producer, b, gl_fence(o->dpy)) == 0;
        if (!ok) {
            std::lock_guard<std::mutex> l(sFlowMu);
            if (!w || o->flow->out.erase(w->id)) d.giveBack(f);
        }
    }
    update_size(o);
    return ok ? EGL_TRUE : fail(EGL_BAD_NATIVE_WINDOW);
}

EGLBoolean swap(Surf* o) {
    ANativeWindow* w = o->window;
    if (!w) return EGL_TRUE;   // a pbuffer: no effect
    if (o != sDraw) return fail(EGL_BAD_SURFACE);
    if (o->direct) return swap_direct(o);
    ANativeWindowBuffer* b = nullptr;
    int fence = -1;
    if (w->dequeueBuffer(w, &b, &fence) != 0) return fail(EGL_BAD_NATIVE_WINDOW);
    if (fence >= 0) {
        pollfd p = {fence, POLLIN, 0};
        poll(&p, 1, 3000);
        close(fence);
    }
    for (auto i = o->images.begin(); i != o->images.end();) {   // buffers of an earlier size
        ANativeWindowBuffer* old = i->first;
        if (old->width == b->width && old->height == b->height) { ++i; continue; }
        eglDestroyImage(o->dpy, i->second);
        old->common.decRef(&old->common);
        i = o->images.erase(i);
    }
    {
        const char* version = reinterpret_cast<const char*>(glGetString(GL_VERSION));
        bool es3 = version && strncmp(version, "OpenGL ES ", 10) == 0 && version[10] >= '3';
        Bindings saved(es3);
        glDisable(GL_SCISSOR_TEST);
        fence = -1;
        const ahl_buffer* buffer = ahl_buffer_of(b->handle);
        if (es3 && buffer && buffer->dmabuf && !o->srgb) fence = blit(o, b);
        else read_pixels(o, b, es3);
    }
    if (w->queueBuffer(w, b, fence) != 0) return fail(EGL_BAD_NATIVE_WINDOW);
    o->fresh = true;
    update_size(o);
    return EGL_TRUE;
}
bool emulates_pbuffers() { return ahl_egl_display() != nullptr; }

// EGL_NATIVE_BUFFER_ANDROID as a dmabuf import; with EGL_PROTECTED_CONTENT_EXT: there are no such buffers
template <typename T> bool dmabuf_attribs(EGLClientBuffer buffer, const T* in, T out[]) {
    auto* b = reinterpret_cast<ANativeWindowBuffer*>(buffer);
    if (!b || b->common.magic != ANDROID_NATIVE_BUFFER_MAGIC) return false;
    const ahl_buffer* w = ahl_buffer_of(b->handle);
    if (!w || !w->dmabuf || !w->fourcc) return false;
    auto put = [&out](T a, T v) { *out++ = a; *out++ = v; };
    for (; in && *in != EGL_NONE; in += 2)
        if (*in == EGL_PROTECTED_CONTENT_EXT && in[1] == EGL_TRUE) return false;
    put(EGL_WIDTH, static_cast<T>(w->width));
    put(EGL_HEIGHT, static_cast<T>(w->height));
    put(EGL_LINUX_DRM_FOURCC_EXT, static_cast<T>(w->fourcc));
    static constexpr T kPlane[3][5] = {
            {EGL_DMA_BUF_PLANE0_FD_EXT, EGL_DMA_BUF_PLANE0_OFFSET_EXT, EGL_DMA_BUF_PLANE0_PITCH_EXT, EGL_DMA_BUF_PLANE0_MODIFIER_LO_EXT, EGL_DMA_BUF_PLANE0_MODIFIER_HI_EXT},
            {EGL_DMA_BUF_PLANE1_FD_EXT, EGL_DMA_BUF_PLANE1_OFFSET_EXT, EGL_DMA_BUF_PLANE1_PITCH_EXT, EGL_DMA_BUF_PLANE1_MODIFIER_LO_EXT, EGL_DMA_BUF_PLANE1_MODIFIER_HI_EXT},
            {EGL_DMA_BUF_PLANE2_FD_EXT, EGL_DMA_BUF_PLANE2_OFFSET_EXT, EGL_DMA_BUF_PLANE2_PITCH_EXT, EGL_DMA_BUF_PLANE2_MODIFIER_LO_EXT, EGL_DMA_BUF_PLANE2_MODIFIER_HI_EXT}};
    for (uint32_t i = 0; i < w->planes; i++) {
        put(kPlane[i][0], ahl_buffer_fd(b->handle));
        put(kPlane[i][1], static_cast<T>(w->offset[i]));
        put(kPlane[i][2], static_cast<T>(w->pitch[i]));
        put(kPlane[i][3], static_cast<T>(w->modifier & 0xffffffff));
        put(kPlane[i][4], static_cast<T>(w->modifier >> 32));
    }
    uint8_t full = 0;
    const uint8_t matrix = ahl_buffer_yuv(w, ahl_buffer_dataspace(b->handle), &full);
    if (matrix) {
        put(EGL_YUV_COLOR_SPACE_HINT_EXT, matrix == 1 ? EGL_ITU_REC601_EXT : matrix == 2 ? EGL_ITU_REC709_EXT : EGL_ITU_REC2020_EXT);
        put(EGL_SAMPLE_RANGE_HINT_EXT, full ? EGL_YUV_FULL_RANGE_EXT : EGL_YUV_NARROW_RANGE_EXT);
    }
    *out = EGL_NONE;
    return true;
}
} // namespace

extern "C" {
EGLint eglGetError(void) {
    REAL(eglGetError);
    EGLint e = sError;
    sError = EGL_SUCCESS;
    return e != EGL_SUCCESS ? e : real();
}
EGLSurface eglCreateWindowSurface(EGLDisplay dpy, EGLConfig config, EGLNativeWindowType win, const EGLint* attribs) {
    REAL(eglCreateWindowSurface);
    ANativeWindow* w = window_of(reinterpret_cast<void*>(win));
    return w ? create_window(dpy, config, w, attribs) : real(dpy, config, win, attribs);
}
EGLSurface eglCreatePlatformWindowSurface(EGLDisplay dpy, EGLConfig config, void* win, const EGLAttrib* attribs) {
    REAL(eglCreatePlatformWindowSurface);
    ANativeWindow* w = window_of(win);
    if (!w) return real(dpy, config, win, attribs);
    std::vector<EGLint> a;
    for (; attribs && *attribs != EGL_NONE; attribs += 2) a.insert(a.end(), {static_cast<EGLint>(attribs[0]), static_cast<EGLint>(attribs[1])});
    a.push_back(EGL_NONE);
    return create_window(dpy, config, w, a.data());
}
EGLSurface eglCreatePlatformWindowSurfaceEXT(EGLDisplay dpy, EGLConfig config, void* win, const EGLint* attribs) {
    REAL(eglCreatePlatformWindowSurfaceEXT);
    ANativeWindow* w = window_of(win);
    return w ? create_window(dpy, config, w, attribs) : real(dpy, config, win, attribs);
}
EGLSurface eglCreatePbufferSurface(EGLDisplay dpy, EGLConfig config, const EGLint* attribs) {
    REAL(eglCreatePbufferSurface);
    if (!emulates_pbuffers()) return real(dpy, config, attribs);
    EGLint w = 0, h = 0;
    for (const EGLint* a = attribs; a && *a != EGL_NONE; a += 2) {
        if (*a == EGL_WIDTH) w = a[1];
        if (*a == EGL_HEIGHT) h = a[1];
    }
    return create_surf(dpy, config, nullptr, false, w, h, nullptr);
}
EGLBoolean eglChooseConfig(EGLDisplay dpy, const EGLint* attribs, EGLConfig* configs, EGLint size, EGLint* num) {
    REAL(eglChooseConfig);
    std::vector<EGLint> a;
    for (; attribs && *attribs != EGL_NONE; attribs += 2) {
        if (attribs[0] == EGL_RECORDABLE_ANDROID) {   // encoders take the buffers of every config
            if (attribs[1] == EGL_FALSE) return *num = 0, EGL_TRUE;
            continue;
        }
        a.push_back(attribs[0]);
        bool pbuffer = attribs[0] == EGL_SURFACE_TYPE && attribs[1] != EGL_DONT_CARE && (attribs[1] & EGL_PBUFFER_BIT) && emulates_pbuffers();
        a.push_back(pbuffer ? (attribs[1] & ~EGL_PBUFFER_BIT) | EGL_WINDOW_BIT : attribs[1]);
    }
    a.push_back(EGL_NONE);
    return real(dpy, a.data(), configs, size, num);
}
EGLBoolean eglGetConfigAttrib(EGLDisplay dpy, EGLConfig config, EGLint attribute, EGLint* value) {
    REAL(eglGetConfigAttrib);
    if (attribute == EGL_RECORDABLE_ANDROID) return *value = EGL_TRUE, EGL_TRUE;
    EGLBoolean r = real(dpy, config, attribute, value);
    if (r && attribute == EGL_SURFACE_TYPE && (*value & EGL_WINDOW_BIT) && emulates_pbuffers()) *value |= EGL_PBUFFER_BIT;
    if (r && attribute == EGL_NATIVE_VISUAL_ID) {   // Android's: HAL_PIXEL_FORMAT_*
        EGLint red = 0, alpha = 0, type = 0;
        real(dpy, config, EGL_RED_SIZE, &red);
        real(dpy, config, EGL_ALPHA_SIZE, &alpha);
        real(dpy, config, EGL_COLOR_COMPONENT_TYPE_EXT, &type);
        *value = type == EGL_COLOR_COMPONENT_TYPE_FLOAT_EXT ? HAL_PIXEL_FORMAT_RGBA_FP16 : red == 10 ? HAL_PIXEL_FORMAT_RGBA_1010102
                : red == 5 ? HAL_PIXEL_FORMAT_RGB_565 : alpha ? HAL_PIXEL_FORMAT_RGBA_8888 : HAL_PIXEL_FORMAT_RGBX_8888;
    }
    return r;
}
// as Android's libEGL: a hint for it, which drivers refuse
EGLContext eglCreateContext(EGLDisplay dpy, EGLConfig config, EGLContext share, const EGLint* attribs) {
    REAL(eglCreateContext);
    std::vector<EGLint> a;
    for (; attribs && *attribs != EGL_NONE; attribs += 2)
        if (*attribs != EGL_TELEMETRY_HINT_ANDROID) a.insert(a.end(), {attribs[0], attribs[1]});
    a.push_back(EGL_NONE);
    return real(dpy, config, share, a.data());
}
EGLBoolean eglDestroySurface(EGLDisplay dpy, EGLSurface surface) {
    REAL(eglDestroySurface);
    Surf* o;
    {
        std::lock_guard<std::mutex> l(sMu);
        auto i = sSurfs.find(static_cast<Surf*>(surface));
        o = i == sSurfs.end() ? nullptr : *i;
        if (o) {
            sSurfs.erase(i);
            o->destroyed = true;
            if (o->current) return EGL_TRUE;
        }
    }
    if (!o) return real(dpy, surface);
    free_surf(o);
    return EGL_TRUE;
}
EGLBoolean eglMakeCurrent(EGLDisplay dpy, EGLSurface draw, EGLSurface read, EGLContext ctx) {
    REAL(eglMakeCurrent);
    Surf *d = find(draw), *r = find(read);
    if (!real(dpy, d ? d->surface : draw, r ? r->surface : read, ctx)) return EGL_FALSE;
    set_current(d, r);
    if (d) {
        static auto interval = reinterpret_cast<decltype(&eglSwapInterval)>(ahl_gl_sym("eglSwapInterval"));
        interval(dpy, 0);   // the queue has the pace
        update_size(d);
    }
    return EGL_TRUE;
}
EGLBoolean eglReleaseThread(void) {
    REAL(eglReleaseThread);
    EGLBoolean r = real();
    set_current(nullptr, nullptr);
    return r;
}
EGLSurface eglGetCurrentSurface(EGLint which) {
    REAL(eglGetCurrentSurface);
    Surf* o = which == EGL_READ ? sRead : sDraw;
    return o ? o : real(which);
}
EGLBoolean eglSurfaceAttrib(EGLDisplay dpy, EGLSurface surface, EGLint attribute, EGLint value) {
    REAL(eglSurfaceAttrib);
    return real(dpy, real_of(surface), attribute, value);
}
EGLBoolean eglQuerySurface(EGLDisplay dpy, EGLSurface surface, EGLint attribute, EGLint* value) {
    REAL(eglQuerySurface);
    Surf* o = find(surface);
    if (o && (attribute == EGL_WIDTH || attribute == EGL_HEIGHT)) {
        update_size(o);   // as a driver that dequeues the next buffer here
        if (o == sDraw) o->fresh = false;
        *value = attribute == EGL_WIDTH ? o->width : o->height;
        return EGL_TRUE;
    }
    return real(dpy, o ? o->surface : surface, attribute, value);
}
EGLBoolean eglBindTexImage(EGLDisplay dpy, EGLSurface surface, EGLint buffer) {
    REAL(eglBindTexImage);
    return real(dpy, real_of(surface), buffer);
}
EGLBoolean eglReleaseTexImage(EGLDisplay dpy, EGLSurface surface, EGLint buffer) {
    REAL(eglReleaseTexImage);
    return real(dpy, real_of(surface), buffer);
}
// the queue's (Surface::setSwapInterval)
EGLBoolean eglSwapInterval(EGLDisplay dpy, EGLint interval) {
    REAL(eglSwapInterval);
    if (!sDraw) return real(dpy, interval);
    if (sDraw->window) sDraw->window->setSwapInterval(sDraw->window, interval < 0 ? 0 : interval);
    return EGL_TRUE;
}
EGLBoolean eglSwapBuffers(EGLDisplay dpy, EGLSurface surface) {
    REAL(eglSwapBuffers);
    Surf* o = find(surface);
    return o ? swap(o) : real(dpy, surface);
}
// as Android's libEGL: the damage goes with the buffer
EGLBoolean eglSwapBuffersWithDamageKHR(EGLDisplay dpy, EGLSurface surface, const EGLint* rects, EGLint n) {
    REAL(eglSwapBuffersWithDamageKHR);
    Surf* o = find(surface);
    if (!o) return real(dpy, surface, rects, n);
    if (o->window && n > 0) {
        std::vector<android_native_rect_t> r;
        for (EGLint i = 0; i < n; i++, rects += 4) r.push_back({rects[0], rects[1] + rects[3], rects[0] + rects[2], rects[1]});
        native_window_set_surface_damage(o->window, r.data(), r.size());
    }
    return swap(o);
}
EGLBoolean eglSwapBuffersWithDamageEXT(EGLDisplay dpy, EGLSurface surface, const EGLint* rects, EGLint n) {
    return eglSwapBuffersWithDamageKHR(dpy, surface, rects, n);
}
// EGL_KHR_partial_update (drivers that have it: Mesa on Intel): a hint, once per frame
EGLBoolean eglSetDamageRegionKHR(EGLDisplay dpy, EGLSurface surface, EGLint* rects, EGLint n) {
    REAL(eglSetDamageRegionKHR);
    Surf* o = find(surface);
    if (o && !o->direct) return EGL_TRUE;   // Mesa sees no frames of it and would refuse the second one (EGL_BAD_ACCESS)
    return real(dpy, o ? o->surface : surface, rects, n);
}
// EGL_ANDROID_presentation_time: the timestamp of the buffers
EGLBoolean eglPresentationTimeANDROID(EGLDisplay, EGLSurface surface, EGLnsecsANDROID time) {
    Surf* o = find(surface);
    if (o && o->window) native_window_set_buffers_timestamp(o->window, time);
    return EGL_TRUE;
}
EGLClientBuffer eglGetNativeClientBufferANDROID(const AHardwareBuffer* buffer) {
    static auto of = reinterpret_cast<ANativeWindowBuffer* (*)(const AHardwareBuffer*)>(runtime("ahl_native_buffer"));
    return buffer && of ? reinterpret_cast<EGLClientBuffer>(of(buffer)) : (fail(EGL_BAD_PARAMETER), nullptr);
}
EGLImage eglCreateImage(EGLDisplay dpy, EGLContext ctx, EGLenum target, EGLClientBuffer buffer, const EGLAttrib* attribs) {
    REAL(eglCreateImage);
    if (target != EGL_NATIVE_BUFFER_ANDROID) return real(dpy, ctx, target, buffer, attribs);
    EGLAttrib a[48];
    if (!dmabuf_attribs(buffer, attribs, a)) return fail(EGL_BAD_PARAMETER), EGL_NO_IMAGE;
    return real(dpy, EGL_NO_CONTEXT, EGL_LINUX_DMA_BUF_EXT, nullptr, a);
}
EGLImageKHR eglCreateImageKHR(EGLDisplay dpy, EGLContext ctx, EGLenum target, EGLClientBuffer buffer, const EGLint* attribs) {
    REAL(eglCreateImageKHR);
    if (target != EGL_NATIVE_BUFFER_ANDROID) return real(dpy, ctx, target, buffer, attribs);
    EGLint a[48];
    if (!dmabuf_attribs(buffer, attribs, a)) return fail(EGL_BAD_PARAMETER), EGL_NO_IMAGE_KHR;
    return real(dpy, EGL_NO_CONTEXT, EGL_LINUX_DMA_BUF_EXT, nullptr, a);
}
const char* eglQueryString(EGLDisplay dpy, EGLint name) {
    REAL(eglQueryString);
    const char* s = real(dpy, name);
    if (!s || name != EGL_EXTENSIONS || dpy == EGL_NO_DISPLAY) return s;
    static std::mutex mu;
    static std::map<EGLDisplay, std::string> all;
    std::lock_guard<std::mutex> l(mu);
    std::string& e = all[dpy];
    if (e.empty())
        e = std::string(s) + " EGL_ANDROID_image_native_buffer EGL_ANDROID_get_native_client_buffer EGL_ANDROID_presentation_time" +
                (strstr(s, "EGL_KHR_swap_buffers_with_damage") ? "" : " EGL_KHR_swap_buffers_with_damage");
    return e.c_str();
}
// the functions above, not Mesa's
__eglMustCastToProperFunctionPointerType eglGetProcAddress(const char* name) {
    REAL(eglGetProcAddress);
#define OWN(f) {#f, reinterpret_cast<__eglMustCastToProperFunctionPointerType>(f)}
    static const struct { const char* name; __eglMustCastToProperFunctionPointerType f; } own[] = {
        OWN(eglGetDisplay), OWN(eglGetPlatformDisplay), OWN(eglInitialize), OWN(eglTerminate), OWN(eglGetError), OWN(eglCreateWindowSurface),
        OWN(eglCreatePlatformWindowSurface), OWN(eglCreatePlatformWindowSurfaceEXT), OWN(eglCreatePbufferSurface), OWN(eglCreateContext),
        OWN(eglChooseConfig), OWN(eglGetConfigAttrib), OWN(eglDestroySurface), OWN(eglMakeCurrent), OWN(eglReleaseThread), OWN(eglGetCurrentSurface), OWN(eglSurfaceAttrib), OWN(eglBindTexImage), OWN(eglReleaseTexImage),
        OWN(eglQuerySurface), OWN(eglSwapInterval), OWN(eglSwapBuffers), OWN(eglSwapBuffersWithDamageKHR), OWN(eglSwapBuffersWithDamageEXT),
        OWN(eglSetDamageRegionKHR), OWN(eglPresentationTimeANDROID), OWN(eglGetNativeClientBufferANDROID), OWN(eglCreateImage), OWN(eglCreateImageKHR),
        OWN(eglQueryString), OWN(eglGetProcAddress),
    };
#undef OWN
    for (auto& o : own)
        if (name && !strcmp(name, o.name)) return o.f;
    return real(name);
}
}

void* ahl_gbm_device() { return Device::get().gbm; }
static void* ahl_egl_display() { return Device::get().display(); }
void eglBeginFrame(EGLDisplay, EGLSurface) {}   // hwui (C++ linkage in its header)
namespace android {   // private/EGL/display.h: the tests' count of initialisations
EGLint egl_get_init_count(EGLDisplay dpy) {
    std::lock_guard<std::mutex> l(sInitMu);
    auto i = sInitCount.find(dpy);
    return i == sInitCount.end() ? 0 : i->second;
}
}

// Android's libGLESv1_CM has these for the GL10 JNI (GLImpl): the pointer calls with the buffer's remaining count,
// which only debug builds check (opengl/libs/GLES_CM/gl.cpp: they forward to the plain calls)
extern "C" {
void glColorPointer(GLint, GLenum, GLsizei, const void*);
void glNormalPointer(GLenum, GLsizei, const void*);
void glTexCoordPointer(GLint, GLenum, GLsizei, const void*);
void glVertexPointer(GLint, GLenum, GLsizei, const void*);
void glPointSizePointerOES(GLenum, GLsizei, const void*);
void glMatrixIndexPointerOES(GLint, GLenum, GLsizei, const void*);
void glWeightPointerOES(GLint, GLenum, GLsizei, const void*);
void glColorPointerBounds(GLint size, GLenum type, GLsizei stride, const GLvoid* ptr, GLsizei) { glColorPointer(size, type, stride, ptr); }
void glNormalPointerBounds(GLenum type, GLsizei stride, const GLvoid* ptr, GLsizei) { glNormalPointer(type, stride, ptr); }
void glTexCoordPointerBounds(GLint size, GLenum type, GLsizei stride, const GLvoid* ptr, GLsizei) { glTexCoordPointer(size, type, stride, ptr); }
void glVertexPointerBounds(GLint size, GLenum type, GLsizei stride, const GLvoid* ptr, GLsizei) { glVertexPointer(size, type, stride, ptr); }
void glPointSizePointerOESBounds(GLenum type, GLsizei stride, const GLvoid* ptr, GLsizei) { glPointSizePointerOES(type, stride, ptr); }
void glMatrixIndexPointerOESBounds(GLint size, GLenum type, GLsizei stride, const GLvoid* ptr, GLsizei) { glMatrixIndexPointerOES(size, type, stride, ptr); }
void glWeightPointerOESBounds(GLint size, GLenum type, GLsizei stride, const GLvoid* ptr, GLsizei) { glWeightPointerOES(size, type, stride, ptr); }
}
