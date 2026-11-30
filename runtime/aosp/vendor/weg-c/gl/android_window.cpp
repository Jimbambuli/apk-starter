// Android-only parts of Android's libEGL/libGLESv1_CM. EGL entry points that see Android objects: an ANativeWindow (host android::Surface of the window layer, see
// frameworks/base/libs/hwui/platform/host/renderthread/HostEgl.h) becomes its native EGL window (wl_egl_window), and the
// default display is the window layer's Wayland display (libwlwin), so EGL surfaces of apps (GLSurfaceView, EGL14,
// NDK EGL) land on the window layer's wl_surfaces. Everything else passes through to Mesa.
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES/gl.h>
#include <dlfcn.h>
#include <map>
#include <mutex>
#include <system/window.h>

void* wegc_gl_sym(const char* name);

#define HWUI_HOST_PERFORM_GET_EGL_WINDOW 0x57430001   // HostEgl.h

static void* native_of(void* win) {
    auto* w = static_cast<ANativeWindow*>(win);
    void* out = nullptr;
    if (w && w->common.magic == ANDROID_NATIVE_WINDOW_MAGIC && w->perform &&
        w->perform(w, HWUI_HOST_PERFORM_GET_EGL_WINDOW, &out) == 0 && out)
        return out;
    return win;
}

extern "C" {
EGLDisplay eglGetDisplay(EGLNativeDisplayType d) {
    static auto real = reinterpret_cast<EGLDisplay (*)(EGLNativeDisplayType)>(wegc_gl_sym("eglGetDisplay"));
    if (d == EGL_DEFAULT_DISPLAY) {
        void* wlwin = dlopen("libwlwin.so", RTLD_NOW | RTLD_NOLOAD);
        auto display = wlwin ? reinterpret_cast<void* (*)()>(dlsym(wlwin, "wlwin_display")) : nullptr;
        if (display && display()) {
            static auto gpd = reinterpret_cast<EGLDisplay (*)(EGLenum, void*, const EGLAttrib*)>(wegc_gl_sym("eglGetPlatformDisplay"));
            return gpd(EGL_PLATFORM_WAYLAND_KHR, display(), nullptr);
        }
    }
    return real(d);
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
EGLSurface eglCreateWindowSurface(EGLDisplay dpy, EGLConfig config, EGLNativeWindowType win, const EGLint* attribs) {
    static auto real = reinterpret_cast<EGLSurface (*)(EGLDisplay, EGLConfig, EGLNativeWindowType, const EGLint*)>(
            wegc_gl_sym("eglCreateWindowSurface"));
    return real(dpy, config, reinterpret_cast<EGLNativeWindowType>(native_of(reinterpret_cast<void*>(win))), attribs);
}
EGLSurface eglCreatePlatformWindowSurface(EGLDisplay dpy, EGLConfig config, void* win, const EGLAttrib* attribs) {
    static auto real = reinterpret_cast<EGLSurface (*)(EGLDisplay, EGLConfig, void*, const EGLAttrib*)>(
            wegc_gl_sym("eglCreatePlatformWindowSurface"));
    return real(dpy, config, native_of(win), attribs);
}
EGLSurface eglCreatePlatformWindowSurfaceEXT(EGLDisplay dpy, EGLConfig config, void* win, const EGLint* attribs) {
    static auto real = reinterpret_cast<EGLSurface (*)(EGLDisplay, EGLConfig, void*, const EGLint*)>(
            wegc_gl_sym("eglCreatePlatformWindowSurfaceEXT"));
    return real(dpy, config, native_of(win), attribs);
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
