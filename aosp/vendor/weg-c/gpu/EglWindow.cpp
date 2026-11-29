// probe.Gpu.nCreate(id, w, h): native object of an android.view.Surface for hwui's SkiaOpenGLPipeline on the host.
// The window is a host android::Surface (what android_view_Surface casts mNativeObject to) whose perform() hands out a
// wl_egl_window of libwlwin's wl_surface (HWUI_HOST_PERFORM_GET_EGL_WINDOW); hwui's EGLDisplay is set to libwlwin's
// wl_display, so Mesa renders into its own dmabufs and commits them on that surface (no CPU copy).
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <dlfcn.h>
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
    EglWindow(wl_egl_window* w, int32_t width, int32_t height) : Surface(nullptr), mWin(w), mW(width), mH(height) {}
    int query(int what, int* value) const override {
        switch (what) {
            case NATIVE_WINDOW_WIDTH: case NATIVE_WINDOW_DEFAULT_WIDTH: *value = mW; return 0;
            case NATIVE_WINDOW_HEIGHT: case NATIVE_WINDOW_DEFAULT_HEIGHT: *value = mH; return 0;
            case NATIVE_WINDOW_FORMAT: *value = HAL_PIXEL_FORMAT_RGBA_8888; return 0;
            case NATIVE_WINDOW_MIN_UNDEQUEUED_BUFFERS: *value = 1; return 0;
            default: *value = 0; return 0;
        }
    }
protected:
    int perform(int operation, va_list args) override {
        if (operation == HWUI_HOST_PERFORM_GET_EGL_WINDOW) {
            *va_arg(args, void**) = mWin;
            return 0;
        }
        return 0; // buffer count, usage, dataspace ...: Mesa owns the buffers
    }
private:
    wl_egl_window* mWin;
    int32_t mW, mH;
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
    sp<EglWindow> win = sp<EglWindow>::make(create(surface(id), w, h), w, h);
    win->incStrong(nullptr); // the reference of the Java Surface (released by Surface.nativeRelease)
    return reinterpret_cast<jlong>(static_cast<Surface*>(win.get()));
}
} // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    const JNINativeMethod m[] = {{"nCreate", "(III)J", (void*)nCreate}};
    jclass c = env->FindClass("probe/Gpu");
    if (!c || env->RegisterNatives(c, m, 1) != 0) return JNI_ERR;
    return JNI_VERSION_1_6;
}
