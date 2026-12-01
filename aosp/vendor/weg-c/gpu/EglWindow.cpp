// probe.Gpu.nCreate(id, w, h): native object of an android.view.Surface for hwui's SkiaOpenGLPipeline on the host.
// The window is a host android::Surface (what android_view_Surface casts mNativeObject to) whose perform() hands out a
// wl_egl_window of libwlwin's wl_surface (HWUI_HOST_PERFORM_GET_EGL_WINDOW); hwui's EGLDisplay is set to libwlwin's
// wl_display, so Mesa renders into its own dmabufs and commits them on that surface (no CPU copy).
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <dlfcn.h>
#include <errno.h>
#include <utils/Timers.h> // nsecs_t for the host gui/Surface.h
#include <gui/Surface.h>
#include <jni.h>
#include <stdio.h>

#include "renderthread/HostEgl.h"

using namespace android;

namespace {
struct wl_display;
struct wl_surface;
struct wl_egl_window;

class EglWindow : public Surface {
public:
    EglWindow(wl_egl_window* w, int32_t width, int32_t height, void (*resize)(wl_egl_window*, int, int, int, int),
              void (*destroy)(wl_egl_window*))
          : Surface(nullptr), mWin(w), mW(width), mH(height), mResize(resize), mDestroy(destroy) {}
    ~EglWindow() { if (mDestroy) mDestroy(mWin); }
    // window layer: new buffer size (device pixels); Mesa allocates buffers of that size from the next frame on
    void resize(int32_t width, int32_t height) { mW = width; mH = height; if (mResize) mResize(mWin, width, height, 0, 0); }
    int query(int what, int* value) const override {
        switch (what) {
            case NATIVE_WINDOW_WIDTH: case NATIVE_WINDOW_DEFAULT_WIDTH: *value = mW; return 0;
            case NATIVE_WINDOW_HEIGHT: case NATIVE_WINDOW_DEFAULT_HEIGHT: *value = mH; return 0;
            case NATIVE_WINDOW_FORMAT: *value = HAL_PIXEL_FORMAT_RGBA_8888; return 0;
            case NATIVE_WINDOW_MIN_UNDEQUEUED_BUFFERS: case NATIVE_WINDOW_IS_VALID: *value = 1; return 0;
            default: *value = 0; return 0;
        }
    }
protected:
    int perform(int operation, va_list args) override {
        if (operation == HWUI_HOST_PERFORM_GET_EGL_WINDOW) {
            *va_arg(args, void**) = mWin;
            return 0;
        }
        if (operation == NATIVE_WINDOW_LOCK || operation == NATIVE_WINDOW_UNLOCK_AND_POST) return -ENOSYS; // no buffers of its own
        return 0; // buffer count, usage, dataspace ...: Mesa owns the buffers
    }
private:
    wl_egl_window* mWin;
    int32_t mW, mH;
    void (*mResize)(wl_egl_window*, int, int, int, int);
    void (*mDestroy)(wl_egl_window*);
};

template <typename T> T sym(void* lib, const char* name) {
    void* p = lib ? dlsym(lib, name) : nullptr;
    if (!p) fprintf(stderr, "wegc_gpu: %s missing\n", name);
    return reinterpret_cast<T>(p);
}

jlong nCreate(JNIEnv*, jclass, jint id, jint w, jint h) {
    void* wlwin = dlopen("libwlwin.so", RTLD_NOW | RTLD_NOLOAD);
    void* wlegl = dlopen("libwayland-egl.so.1", RTLD_NOW);
    auto display = sym<wl_display* (*)()>(wlwin, "wlwin_display");
    auto surface = sym<wl_surface* (*)(int32_t)>(wlwin, "wlwin_surface");
    auto create = sym<wl_egl_window* (*)(wl_surface*, int, int)>(wlegl, "wl_egl_window_create");
    if (!display || !surface || !create || !display() || !surface(id)) return 0;
    hwui_host_set_egl_display(EGL_PLATFORM_WAYLAND_KHR, display());
    auto resize = sym<void (*)(wl_egl_window*, int, int, int, int)>(wlegl, "wl_egl_window_resize");
    auto destroy = sym<void (*)(wl_egl_window*)>(wlegl, "wl_egl_window_destroy");
    sp<EglWindow> win = sp<EglWindow>::make(create(surface(id), w, h), w, h, resize, destroy);
    win->incStrong(nullptr); // the reference of the Java Surface (released by Surface.nativeRelease)
    return reinterpret_cast<jlong>(static_cast<Surface*>(win.get()));
}
void nResize(JNIEnv*, jclass, jlong p, jint w, jint h) {
    static_cast<EglWindow*>(reinterpret_cast<Surface*>(p))->resize(w, h);
}
} // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    const JNINativeMethod m[] = {{"nCreate", "(III)J", (void*)nCreate}, {"nResize", "(JII)V", (void*)nResize}};
    jclass c = env->FindClass("probe/Gpu");
    if (!c || env->RegisterNatives(c, m, 2) != 0) return JNI_ERR;
    return JNI_VERSION_1_6;
}
