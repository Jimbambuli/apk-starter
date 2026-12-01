// Android-only parts of Android's libEGL/libGLESv1_CM. EGL entry points that see Android objects: an ANativeWindow (host android::Surface of the window layer, see
// frameworks/base/libs/hwui/platform/host/renderthread/HostEgl.h) becomes its native EGL window (wl_egl_window), and the
// default display is the window layer's Wayland display (libwlwin), so EGL surfaces of apps (GLSurfaceView, EGL14,
// NDK EGL) land on the window layer's wl_surfaces. Everything else passes through to Mesa, except:
//   the ANativeWindow of a BufferQueue (SurfaceTexture, ImageReader) as EGL window, and pbuffers (Mesa's Wayland platform
//   has none): a wl_egl_window on a wl_surface without a role, so nothing is shown; eglSwapBuffers copies framebuffer 0
//   into a buffer of the queue (Mesa swaps only to make the framebuffer larger)
//   EGL_NATIVE_BUFFER_ANDROID: the dmabuf in the buffer's handle (vendor/weg-c/gralloc)
#define EGL_EGLEXT_PROTOTYPES
#define GL_GLEXT_PROTOTYPES
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <GLES/gl.h>
#include <cutils/native_handle.h>
#include <dlfcn.h>
#include <hardware/gralloc.h>
#include <poll.h>
#include <string.h>
#include <unistd.h>
#include <atomic>
#include <map>
#include <mutex>
#include <string>
#include <vector>
#include <system/window.h>

#include "wegc_gralloc.h"

void* wegc_gl_sym(const char* name);
#define REAL(name) static auto real = reinterpret_cast<decltype(&name)>(wegc_gl_sym(#name))

#define HWUI_HOST_PERFORM_GET_EGL_WINDOW 0x57430001   // HostEgl.h

static void* wlwin(const char* name) {
    void* lib = dlopen("libwlwin.so", RTLD_NOW | RTLD_NOLOAD);
    return lib ? dlsym(lib, name) : nullptr;
}
static void* wlwin_display() {
    auto display = reinterpret_cast<void* (*)()>(wlwin("wlwin_display"));
    return display ? display() : nullptr;
}

// of the host libandroid_runtime (vendor/weg-c/gpu), which has the buffers
static void* runtime(const char* name) {
    void* lib = dlopen("libandroid_runtime.so", RTLD_NOW | RTLD_NOLOAD);
    return lib ? dlsym(lib, name) : nullptr;
}

static ANativeWindow* window_of(void* win) {
    auto* w = static_cast<ANativeWindow*>(win);
    return w && w->common.magic == ANDROID_NATIVE_WINDOW_MAGIC && w->perform ? w : nullptr;
}
static void* native_of(void* win) {
    void* out = nullptr;
    ANativeWindow* w = window_of(win);
    return w && w->perform(w, HWUI_HOST_PERFORM_GET_EGL_WINDOW, &out) == 0 && out ? out : win;
}

extern "C" {
EGLDisplay eglGetDisplay(EGLNativeDisplayType d) {
    static auto real = reinterpret_cast<EGLDisplay (*)(EGLNativeDisplayType)>(wegc_gl_sym("eglGetDisplay"));
    if (d == EGL_DEFAULT_DISPLAY) {
        if (void* display = wlwin_display()) {
            static auto gpd = reinterpret_cast<EGLDisplay (*)(EGLenum, void*, const EGLAttrib*)>(wegc_gl_sym("eglGetPlatformDisplay"));
            return gpd(EGL_PLATFORM_WAYLAND_KHR, display, nullptr);
        }
    }
    return real(d);
}
EGLDisplay eglGetPlatformDisplay(EGLenum platform, void* native, const EGLAttrib* attribs) {
    static auto real = reinterpret_cast<decltype(&eglGetPlatformDisplay)>(wegc_gl_sym("eglGetPlatformDisplay"));
    if (platform != EGL_PLATFORM_ANDROID_KHR) return real(platform, native, attribs);
    return eglGetDisplay(static_cast<EGLNativeDisplayType>(native));
}
// As Android's libEGL (egl_display_t): eglInitialize/eglTerminate are reference counted per display. hwui and an app's
// GLSurfaceView share the window layer's display; Mesa would terminate it for both on the app's eglTerminate (hwui then
// aborts with EGL_NOT_INITIALIZED).
static std::mutex sInitMu;
static std::map<EGLDisplay, int> sInitCount;
EGLBoolean eglInitialize(EGLDisplay dpy, EGLint* major, EGLint* minor) {
    static auto real = reinterpret_cast<EGLBoolean (*)(EGLDisplay, EGLint*, EGLint*)>(wegc_gl_sym("eglInitialize"));
    EGLBoolean r = real(dpy, major, minor);
    if (r) { std::lock_guard<std::mutex> l(sInitMu); sInitCount[dpy]++; }
    return r;
}
EGLBoolean eglTerminate(EGLDisplay dpy) {
    static auto real = reinterpret_cast<EGLBoolean (*)(EGLDisplay)>(wegc_gl_sym("eglTerminate"));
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

struct Offscreen {   // EGL surface without a window: BufferQueue producer, or pbuffer (window null)
    ANativeWindow* window = nullptr;
    EGLDisplay dpy = EGL_NO_DISPLAY;
    void* wlSurface = nullptr;
    void* eglWindow = nullptr;
    EGLSurface surface = EGL_NO_SURFACE;
    EGLint width = 0, height = 0, bufferWidth = 0, bufferHeight = 0, samples = 0;
    std::map<ANativeWindowBuffer*, EGLImage> images;   // of the queue's dmabufs
    int current = 0;   // threads it is current on
    bool srgb = false;   // EGL_GL_COLORSPACE: its framebuffer is sRGB encoded, so are the buffers
    bool destroyed = false;
};
// EGL surfaces of wl_surfaces: the vsync (libwlwin) wants to know of their frames
struct WlEglWindow {   // wayland-egl-backend.h, version 3
    const intptr_t version;
    int width, height, dx, dy, attached_width, attached_height;
    void* driver_private;
    void (*resize_callback)(WlEglWindow*, void*);
    void (*destroy_window_callback)(void*);
    void* surface;
};
struct Shown { void* surface; ANativeWindow* window = nullptr; EGLint interval = 1; };
std::mutex sShownMu;
std::map<EGLSurface, Shown> sShown;
// Before a frame: the swap interval. Mesa's is 0 (it would wait for the compositor's frame callback, which a hidden window does
// not get, while Android's queue always takes the frames): libwlwin waits for it, for a while.
void pace(EGLSurface surface) {
    static auto wait = reinterpret_cast<void (*)(void*, int32_t)>(wlwin("wegc_vsync_pace"));
    Shown x;
    {
        std::lock_guard<std::mutex> l(sShownMu);
        auto i = sShown.find(surface);
        if (i == sShown.end()) return;
        x = i->second;
    }
    if (wait && x.interval > 0) wait(x.surface, x.interval);
}
EGLBoolean drawn(EGLBoolean swapped, EGLSurface surface) {
    static auto tell = reinterpret_cast<void (*)(void*)>(wlwin("wegc_vsync_drawn"));
    std::lock_guard<std::mutex> l(sShownMu);   // until told: eglDestroySurface, then the wl_surface, go after that
    auto i = sShown.find(surface);
    if (swapped && tell && i != sShown.end()) tell(i->second.surface);
    return swapped;
}

std::mutex sOffMu;
std::map<EGLSurface, Offscreen*> sOff;
std::atomic<int> sOffCount{0};
thread_local Offscreen* sCurrent = nullptr;

Offscreen* find(EGLSurface s) {
    if (sOffCount.load(std::memory_order_relaxed) == 0) return nullptr;
    std::lock_guard<std::mutex> l(sOffMu);
    auto i = sOff.find(s);
    return i == sOff.end() ? nullptr : i->second;
}

template <typename T> T wlegl(const char* name) {
    static void* lib = dlopen("libwayland-egl.so.1", RTLD_NOW);
    return lib ? reinterpret_cast<T>(dlsym(lib, name)) : nullptr;
}

void free_images(Offscreen* o) {
    for (auto& [buffer, image] : o->images) {
        eglDestroyImage(o->dpy, image);
        buffer->common.decRef(&buffer->common);
    }
    o->images.clear();
}
void free_offscreen(Offscreen* o) {
    free_images(o);
    if (o->window) {
        native_window_api_disconnect(o->window, NATIVE_WINDOW_API_EGL);
        o->window->common.decRef(&o->window->common);
    }
    wlegl<void (*)(void*)>("wl_egl_window_destroy")(o->eglWindow);
    reinterpret_cast<void (*)(void*)>(wlwin("wlwin_offscreen_destroy"))(o->wlSurface);
    delete o;
    sOffCount--;
}
// the thread's current offscreen surface; a destroyed one is freed when it is current nowhere any more
void set_current(Offscreen* o) {
    if (o == sCurrent) return;
    Offscreen* old = sCurrent;
    sCurrent = o;
    std::lock_guard<std::mutex> l(sOffMu);
    if (o) o->current++;
    if (old && --old->current == 0 && old->destroyed) free_offscreen(old);
}

bool extension(EGLDisplay dpy, const char* name) {
    const char* e = eglQueryString(dpy, EGL_EXTENSIONS);
    return e && strstr(e, name);
}

// the size of the next buffer: the producer's (native_window_set_buffers_dimensions) or the consumer's
void next_size(ANativeWindow* window, EGLint* w, EGLint* h) {
    static auto size = reinterpret_cast<void (*)(ANativeWindow*, int*, int*)>(runtime("wegc_window_size"));
    if (size) size(window, w, h);
}
EGLSurface create_offscreen(EGLDisplay dpy, EGLConfig config, ANativeWindow* window, EGLint width, EGLint height,
                            const EGLint* attribs) {
    auto surface = reinterpret_cast<void* (*)()>(wlwin("wlwin_offscreen_surface"));
    auto create = wlegl<void* (*)(void*, int, int)>("wl_egl_window_create");
    if (!surface || !create) return fail(EGL_BAD_NATIVE_WINDOW), EGL_NO_SURFACE;
    auto* o = new Offscreen{.window = window, .dpy = dpy, .width = width > 0 ? width : 1, .height = height > 0 ? height : 1};
    o->wlSurface = surface();
    o->eglWindow = create(o->wlSurface, o->width, o->height);
    static auto real = reinterpret_cast<decltype(&eglCreateWindowSurface)>(wegc_gl_sym("eglCreateWindowSurface"));
    EGLSurface s = real(dpy, config, reinterpret_cast<EGLNativeWindowType>(o->eglWindow), attribs);
    std::lock_guard<std::mutex> l(sOffMu);
    sOffCount++;
    if (s == EGL_NO_SURFACE) {
        o->window = nullptr;
        free_offscreen(o);
        return s;
    }
    if (window) window->common.incRef(&window->common);
    eglGetConfigAttrib(dpy, config, EGL_SAMPLES, &o->samples);
    o->surface = s;
    for (const EGLint* a = attribs; a && *a != EGL_NONE; a += 2) o->srgb |= a[0] == EGL_GL_COLORSPACE_KHR && a[1] == EGL_GL_COLORSPACE_SRGB_KHR;
    if (window && o->srgb) native_window_set_buffers_data_space(window, HAL_DATASPACE_V0_SRGB);   // as Android's libEGL
    o->bufferWidth = o->width;
    o->bufferHeight = o->height;
    sOff[s] = o;
    return s;
}
// Android's libEGL: the window of a BufferQueue; a released SurfaceTexture is no valid window
EGLSurface create_producer(EGLDisplay dpy, EGLConfig config, ANativeWindow* window, const EGLint* attribs) {
    if (native_window_api_connect(window, NATIVE_WINDOW_API_EGL) != 0) return fail(EGL_BAD_NATIVE_WINDOW), EGL_NO_SURFACE;
    // as Android's libEGL: the format of the config; a consumer that reads with the CPU gets memory, not the GPU's
    EGLint alpha = 0;
    eglGetConfigAttrib(dpy, config, EGL_ALPHA_SIZE, &alpha);
    native_window_set_buffers_format(window, alpha > 0 ? HAL_PIXEL_FORMAT_RGBA_8888 : HAL_PIXEL_FORMAT_RGBX_8888);
    uint64_t usage = 0;
    native_window_get_consumer_usage(window, &usage);
    native_window_set_usage(window, usage & GRALLOC_USAGE_SW_READ_MASK ? GRALLOC_USAGE_SW_WRITE_OFTEN : GRALLOC_USAGE_HW_RENDER | GRALLOC_USAGE_HW_TEXTURE);
    int w = 0, h = 0;
    next_size(window, &w, &h);
    EGLSurface s = create_offscreen(dpy, config, window, w, h, attribs);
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

// framebuffer 0 (bottom row first) into the dmabuf (top row first); the GPU's fence, -1: done
int blit(Offscreen* o, ANativeWindowBuffer* b) {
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
    if (extension(o->dpy, "EGL_ANDROID_native_fence_sync")) {
        EGLSyncKHR sync = eglCreateSyncKHR(o->dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, nullptr);
        if (sync != EGL_NO_SYNC_KHR) {
            glFlush();
            int fd = eglDupNativeFenceFDANDROID(o->dpy, sync);
            eglDestroySyncKHR(o->dpy, sync);
            if (fd >= 0) return fd;
        }
    }
    glFinish();
    return -1;
}

// framebuffer 0 into the pixels of a buffer (a consumer that reads with the CPU; GLES without framebuffer blits; sRGB, which a blit decodes)
void read_pixels(Offscreen* o, ANativeWindowBuffer* b, bool es3) {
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
    static auto lock = reinterpret_cast<int (*)(ANativeWindowBuffer*, uint64_t, void**)>(runtime("wegc_buffer_lock"));
    static auto unlock = reinterpret_cast<void (*)(ANativeWindowBuffer*)>(runtime("wegc_buffer_unlock"));
    void* px = nullptr;
    if (!lock || lock(b, GRALLOC_USAGE_SW_WRITE_OFTEN, &px) != 0) return;
    for (int y = 0; y < h; y++)
        memcpy(static_cast<uint32_t*>(px) + static_cast<size_t>(y) * b->stride, &rows[static_cast<size_t>(h - 1 - y) * w], w * 4ull);
    unlock(b);
}

// the size the consumer (or the producer, native_window_set_buffers_dimensions) wants for the next buffer. Mesa keeps its
// back buffer over wl_egl_window_resize until a swap, so a smaller picture is in the corner of the framebuffer and a
// larger one takes a swap (interval 0: no frame callback ever comes)
void update_size(Offscreen* o) {
    if (o != sCurrent || !o->window) return;
    int w = o->width, h = o->height;
    next_size(o->window, &w, &h);
    if (w <= 0 || h <= 0) return;
    o->width = w;
    o->height = h;
    if (w <= o->bufferWidth && h <= o->bufferHeight) return;
    if (w > o->bufferWidth) o->bufferWidth = w;
    if (h > o->bufferHeight) o->bufferHeight = h;
    wlegl<void (*)(void*, int, int, int, int)>("wl_egl_window_resize")(o->eglWindow, o->bufferWidth, o->bufferHeight, 0, 0);
    static auto interval = reinterpret_cast<decltype(&eglSwapInterval)>(wegc_gl_sym("eglSwapInterval"));
    static auto swap = reinterpret_cast<decltype(&eglSwapBuffers)>(wegc_gl_sym("eglSwapBuffers"));
    interval(o->dpy, 0);
    swap(o->dpy, o->surface);
}

EGLBoolean swap(Offscreen* o) {
    ANativeWindow* w = o->window;
    if (!w) return EGL_TRUE;   // a pbuffer: no effect
    if (o != sCurrent) return fail(EGL_BAD_SURFACE);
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
        const wegc_buffer* buffer = wegc_buffer_of(b->handle);
        if (es3 && buffer && buffer->dmabuf && !o->srgb) fence = blit(o, b);
        else read_pixels(o, b, es3);
    }
    if (w->queueBuffer(w, b, fence) != 0) return fail(EGL_BAD_NATIVE_WINDOW);
    update_size(o);
    return EGL_TRUE;
}
bool emulates_pbuffers() { return wlwin_display() != nullptr; }

// EGL_NATIVE_BUFFER_ANDROID as a dmabuf import; with EGL_PROTECTED_CONTENT_EXT: there are no such buffers
template <typename T> bool dmabuf_attribs(EGLClientBuffer buffer, const T* in, T out[]) {
    auto* b = reinterpret_cast<ANativeWindowBuffer*>(buffer);
    if (!b || b->common.magic != ANDROID_NATIVE_BUFFER_MAGIC) return false;
    const wegc_buffer* w = wegc_buffer_of(b->handle);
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
        put(kPlane[i][0], wegc_buffer_fd(b->handle));
        put(kPlane[i][1], static_cast<T>(w->offset[i]));
        put(kPlane[i][2], static_cast<T>(w->pitch[i]));
        put(kPlane[i][3], 0);   // linear
        put(kPlane[i][4], 0);
    }
    *out = EGL_NONE;
    return true;
}
} // namespace

// the window layer's wl_egl_window: as Android's libEGL, the window is connected to one API and one surface
template <typename F> static EGLSurface create_shown(void* win, void* eglWindow, F real) {
    ANativeWindow* w = window_of(win);
    if (w && native_window_api_connect(w, NATIVE_WINDOW_API_EGL) != 0) return fail(EGL_BAD_ALLOC), EGL_NO_SURFACE;
    EGLSurface surface = real();
    if (surface == EGL_NO_SURFACE) {
        if (w) native_window_api_disconnect(w, NATIVE_WINDOW_API_EGL);
        return surface;
    }
    if (w) w->common.incRef(&w->common);
    std::lock_guard<std::mutex> l(sShownMu);
    sShown[surface] = {static_cast<WlEglWindow*>(eglWindow)->surface, w};
    return surface;
}
extern "C" {
EGLint eglGetError(void) {
    REAL(eglGetError);
    EGLint e = sError;
    sError = EGL_SUCCESS;
    return e != EGL_SUCCESS ? e : real();
}
EGLSurface eglCreateWindowSurface(EGLDisplay dpy, EGLConfig config, EGLNativeWindowType win, const EGLint* attribs) {
    REAL(eglCreateWindowSurface);
    void* w = reinterpret_cast<void*>(win);
    void* native = native_of(w);
    if (native == w && window_of(w)) return create_producer(dpy, config, window_of(w), attribs);
    return create_shown(w, native, [&] { return real(dpy, config, reinterpret_cast<EGLNativeWindowType>(native), attribs); });
}
EGLSurface eglCreatePlatformWindowSurface(EGLDisplay dpy, EGLConfig config, void* win, const EGLAttrib* attribs) {
    REAL(eglCreatePlatformWindowSurface);
    void* native = native_of(win);
    if (native == win && window_of(win)) return create_producer(dpy, config, window_of(win), nullptr);
    return create_shown(win, native, [&] { return real(dpy, config, native, attribs); });
}
EGLSurface eglCreatePlatformWindowSurfaceEXT(EGLDisplay dpy, EGLConfig config, void* win, const EGLint* attribs) {
    REAL(eglCreatePlatformWindowSurfaceEXT);
    void* native = native_of(win);
    if (native == win && window_of(win)) return create_producer(dpy, config, window_of(win), attribs);
    return create_shown(win, native, [&] { return real(dpy, config, native, attribs); });
}
EGLSurface eglCreatePbufferSurface(EGLDisplay dpy, EGLConfig config, const EGLint* attribs) {
    REAL(eglCreatePbufferSurface);
    if (!emulates_pbuffers()) return real(dpy, config, attribs);
    EGLint w = 0, h = 0;
    for (const EGLint* a = attribs; a && *a != EGL_NONE; a += 2) {
        if (*a == EGL_WIDTH) w = a[1];
        if (*a == EGL_HEIGHT) h = a[1];
    }
    return create_offscreen(dpy, config, nullptr, w, h, nullptr);
}
EGLBoolean eglChooseConfig(EGLDisplay dpy, const EGLint* attribs, EGLConfig* configs, EGLint size, EGLint* num) {
    REAL(eglChooseConfig);
    std::vector<EGLint> a;
    for (; attribs && *attribs != EGL_NONE; attribs += 2) {
        a.push_back(attribs[0]);
        bool pbuffer = attribs[0] == EGL_SURFACE_TYPE && attribs[1] != EGL_DONT_CARE && (attribs[1] & EGL_PBUFFER_BIT) && emulates_pbuffers();
        a.push_back(pbuffer ? (attribs[1] & ~EGL_PBUFFER_BIT) | EGL_WINDOW_BIT : attribs[1]);
    }
    a.push_back(EGL_NONE);
    return real(dpy, a.data(), configs, size, num);
}
EGLBoolean eglGetConfigAttrib(EGLDisplay dpy, EGLConfig config, EGLint attribute, EGLint* value) {
    REAL(eglGetConfigAttrib);
    EGLBoolean r = real(dpy, config, attribute, value);
    if (r && attribute == EGL_SURFACE_TYPE && (*value & EGL_WINDOW_BIT) && emulates_pbuffers()) *value |= EGL_PBUFFER_BIT;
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
    ANativeWindow* window = nullptr;
    {
        std::lock_guard<std::mutex> l(sShownMu);
        auto i = sShown.find(surface);
        if (i != sShown.end()) {
            window = i->second.window;
            sShown.erase(i);
        }
    }
    Offscreen* o = find(surface);
    if (o) {
        std::lock_guard<std::mutex> l(sOffMu);
        sOff.erase(surface);
    }
    EGLBoolean r = real(dpy, surface);
    if (o) {
        std::lock_guard<std::mutex> l(sOffMu);
        o->destroyed = true;
        if (o->current == 0) free_offscreen(o);
    }
    if (window) {
        native_window_api_disconnect(window, NATIVE_WINDOW_API_EGL);
        window->common.decRef(&window->common);
    }
    return r;
}
EGLBoolean eglMakeCurrent(EGLDisplay dpy, EGLSurface draw, EGLSurface read, EGLContext ctx) {
    REAL(eglMakeCurrent);
    EGLBoolean r = real(dpy, draw, read, ctx);
    if (r) {
        Offscreen* o = find(draw);
        set_current(o);
        if (o) update_size(o);
        static auto interval = reinterpret_cast<decltype(&eglSwapInterval)>(wegc_gl_sym("eglSwapInterval"));
        bool window;
        { std::lock_guard<std::mutex> l(sShownMu); window = sShown.count(draw) > 0; }
        if (window) interval(dpy, 0);   // pace()
    }
    return r;
}
EGLBoolean eglReleaseThread(void) {
    REAL(eglReleaseThread);
    EGLBoolean r = real();
    set_current(nullptr);
    return r;
}
EGLBoolean eglQuerySurface(EGLDisplay dpy, EGLSurface surface, EGLint attribute, EGLint* value) {
    REAL(eglQuerySurface);
    if (attribute == EGL_WIDTH || attribute == EGL_HEIGHT)
        if (Offscreen* o = find(surface)) {
            update_size(o);   // as a driver that dequeues the next buffer here
            *value = attribute == EGL_WIDTH ? o->width : o->height;
            return EGL_TRUE;
        }
    return real(dpy, surface, attribute, value);
}
// a BufferQueue's producer waits for free buffers only
EGLBoolean eglSwapInterval(EGLDisplay dpy, EGLint interval) {
    REAL(eglSwapInterval);
    if (sCurrent) return EGL_TRUE;
    static auto current = reinterpret_cast<decltype(&eglGetCurrentSurface)>(wegc_gl_sym("eglGetCurrentSurface"));
    std::lock_guard<std::mutex> l(sShownMu);
    auto i = sShown.find(current(EGL_DRAW));
    if (i == sShown.end()) return real(dpy, interval);
    i->second.interval = interval < 0 ? 0 : interval;
    return EGL_TRUE;
}
EGLBoolean eglSwapBuffers(EGLDisplay dpy, EGLSurface surface) {
    REAL(eglSwapBuffers);
    if (Offscreen* o = find(surface)) return swap(o);
    pace(surface);
    return drawn(real(dpy, surface), surface);
}
EGLBoolean eglSwapBuffersWithDamageKHR(EGLDisplay dpy, EGLSurface surface, const EGLint* rects, EGLint n) {
    REAL(eglSwapBuffersWithDamageKHR);
    if (Offscreen* o = find(surface)) return swap(o);
    pace(surface);
    return drawn(real(dpy, surface, rects, n), surface);
}
EGLBoolean eglSwapBuffersWithDamageEXT(EGLDisplay dpy, EGLSurface surface, const EGLint* rects, EGLint n) {
    REAL(eglSwapBuffersWithDamageEXT);
    if (Offscreen* o = find(surface)) return swap(o);
    pace(surface);
    return drawn(real(dpy, surface, rects, n), surface);
}
// EGL_KHR_partial_update (drivers that have it: Mesa on Intel): a hint, once per frame; Mesa sees no frames of a BufferQueue's
// producer and would refuse the second one (EGL_BAD_ACCESS)
EGLBoolean eglSetDamageRegionKHR(EGLDisplay dpy, EGLSurface surface, EGLint* rects, EGLint n) {
    REAL(eglSetDamageRegionKHR);
    return find(surface) ? EGL_TRUE : real(dpy, surface, rects, n);
}
// EGL_ANDROID_presentation_time: the timestamp of the buffers; a window of the compositor has none
EGLBoolean eglPresentationTimeANDROID(EGLDisplay, EGLSurface surface, EGLnsecsANDROID time) {
    Offscreen* o = find(surface);
    if (o && o->window) native_window_set_buffers_timestamp(o->window, time);
    return EGL_TRUE;
}
EGLClientBuffer eglGetNativeClientBufferANDROID(const AHardwareBuffer* buffer) {
    static auto of = reinterpret_cast<ANativeWindowBuffer* (*)(const AHardwareBuffer*)>(runtime("wegc_native_buffer"));
    return buffer && of ? reinterpret_cast<EGLClientBuffer>(of(buffer)) : (fail(EGL_BAD_PARAMETER), nullptr);
}
EGLImage eglCreateImage(EGLDisplay dpy, EGLContext ctx, EGLenum target, EGLClientBuffer buffer, const EGLAttrib* attribs) {
    REAL(eglCreateImage);
    if (target != EGL_NATIVE_BUFFER_ANDROID) return real(dpy, ctx, target, buffer, attribs);
    EGLAttrib a[40];
    if (!dmabuf_attribs(buffer, attribs, a)) return fail(EGL_BAD_PARAMETER), EGL_NO_IMAGE;
    return real(dpy, EGL_NO_CONTEXT, EGL_LINUX_DMA_BUF_EXT, nullptr, a);
}
EGLImageKHR eglCreateImageKHR(EGLDisplay dpy, EGLContext ctx, EGLenum target, EGLClientBuffer buffer, const EGLint* attribs) {
    REAL(eglCreateImageKHR);
    if (target != EGL_NATIVE_BUFFER_ANDROID) return real(dpy, ctx, target, buffer, attribs);
    EGLint a[40];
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
        e = std::string(s) + " EGL_ANDROID_image_native_buffer EGL_ANDROID_get_native_client_buffer EGL_ANDROID_presentation_time";
    return e.c_str();
}
// the functions above, not Mesa's
__eglMustCastToProperFunctionPointerType eglGetProcAddress(const char* name) {
    REAL(eglGetProcAddress);
#define OWN(f) {#f, reinterpret_cast<__eglMustCastToProperFunctionPointerType>(f)}
    static const struct { const char* name; __eglMustCastToProperFunctionPointerType f; } own[] = {
        OWN(eglGetDisplay), OWN(eglGetPlatformDisplay), OWN(eglInitialize), OWN(eglTerminate), OWN(eglGetError), OWN(eglCreateWindowSurface),
        OWN(eglCreatePlatformWindowSurface), OWN(eglCreatePlatformWindowSurfaceEXT), OWN(eglCreatePbufferSurface), OWN(eglCreateContext),
        OWN(eglChooseConfig), OWN(eglGetConfigAttrib), OWN(eglDestroySurface), OWN(eglMakeCurrent), OWN(eglReleaseThread),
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
