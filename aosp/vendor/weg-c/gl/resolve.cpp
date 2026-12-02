// Resolver of the EGL/GLES shim (gl_shim.cpp): the host libandroid_runtime (hwui + Skia Ganesh GL) links against
// libwegc_gl instead of Android's libEGL/libGLESv2; at run time each entry point is looked up once in the system
// libEGL.so.1 / libGLESv2.so.2 (glvnd/Mesa), extension functions through eglGetProcAddress (glvnd exports core only).
// Mesa stays private to the shim (RTLD_LOCAL): native code of apps finds the names its libEGL.so has in the global scope
// (bionic_translation: dlsym(RTLD_DEFAULT)), and there they must be the shim's, not glvnd's: eglGetDisplay(EGL_DEFAULT_DISPLAY)
// of glvnd gave no display once Java EGL had made Mesa global (EncodeDecodeTest *Ndk).
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>

void* wegc_gl_sym(const char* name) {
    static void* egl = dlopen("libEGL.so.1", RTLD_NOW | RTLD_LOCAL);
    static void* gles = dlopen("libGLESv2.so.2", RTLD_NOW | RTLD_LOCAL);
    static void* gles1 = dlopen("libGLESv1_CM.so.1", RTLD_NOW | RTLD_LOCAL);
    static auto gpa = egl ? reinterpret_cast<void* (*)(const char*)>(dlsym(egl, "eglGetProcAddress")) : nullptr;
    void* p = egl ? dlsym(egl, name) : nullptr;
    if (!p && gles) p = dlsym(gles, name);
    if (!p && gles1) p = dlsym(gles1, name);
    if (!p && gpa) p = gpa(name);
    if (!p) {
        fprintf(stderr, "wegc_gl: %s not found (libEGL.so.1 %s, libGLESv2.so.2 %s)\n", name, egl ? "ok" : dlerror(),
                gles ? "ok" : "missing");
        abort();
    }
    return p;
}
