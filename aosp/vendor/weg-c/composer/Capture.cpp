// ScreenCapture of layers of this process, for itself and for the shell's UiAutomation (screenshots of tests): drawn with GLES
// into a buffer, as SurfaceFlinger's RenderEngine does.
#define LOG_TAG "wegc_composer"
#define EGL_EGLEXT_PROTOTYPES
#define GL_GLEXT_PROTOTYPES
#include "Capture.h"

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <log/log.h>
#include <ui/GraphicBuffer.h>

namespace android::wegc {
namespace {

GLuint program(const char* sampler) {
    const std::string fs = std::string("#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 uv; uniform ") + sampler +
            " t; uniform vec4 color; uniform float alpha; uniform float opaque; uniform float textured;\n"
            "void main() { vec4 c = textured > 0.5 ? texture2D(t, uv) : color; if (opaque > 0.5) c.a = 1.0; gl_FragColor = c * alpha; }";
    const char* vs = "attribute vec2 p, q; varying vec2 uv; void main() { uv = q; gl_Position = vec4(p, 0.0, 1.0); }";
    GLuint r = glCreateProgram();
    for (auto [type, text] : {std::pair<GLenum, const char*>{GL_VERTEX_SHADER, vs}, {GL_FRAGMENT_SHADER, fs.c_str()}}) {
        GLuint s = glCreateShader(type);
        glShaderSource(s, 1, &text, nullptr);
        glCompileShader(s);
        glAttachShader(r, s);
        glDeleteShader(s);
    }
    glBindAttribLocation(r, 0, "p");
    glBindAttribLocation(r, 1, "q");
    glLinkProgram(r);
    return r;
}

// the position of a corner of the picture in a buffer with this transform (HAL_TRANSFORM_*)
void transformed(uint32_t t, float& u, float& v) {
    if (t & 4) {   // ROT_90: after the flips
        const float x = u;
        u = v;
        v = 1 - x;
    }
    if (t & 1) u = 1 - u;
    if (t & 2) v = 1 - v;
}

} // namespace

sp<GraphicBuffer> drawLayers(const std::vector<Drawn>& layers, int32_t width, int32_t height) {
    EGLDisplay dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (dpy == EGL_NO_DISPLAY || !eglInitialize(dpy, nullptr, nullptr)) return nullptr;
    sp<GraphicBuffer> out = sp<GraphicBuffer>::make(static_cast<uint32_t>(width), static_cast<uint32_t>(height), PIXEL_FORMAT_RGBA_8888, 1u,
                                                   uint64_t{GRALLOC_USAGE_SW_READ_OFTEN | GRALLOC_USAGE_SW_WRITE_OFTEN | GRALLOC_USAGE_HW_TEXTURE |
                                                            GRALLOC_USAGE_HW_RENDER}, "capture");
    const EGLint ca[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_SURFACE_TYPE, EGL_DONT_CARE, EGL_RED_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
    const EGLint cx[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
    EGLConfig config;
    EGLint n = 0;
    EGLContext ctx = EGL_NO_CONTEXT;
    if (out->initCheck() == OK && eglChooseConfig(dpy, ca, &config, 1, &n) && n > 0) ctx = eglCreateContext(dpy, config, EGL_NO_CONTEXT, cx);
    bool ok = ctx != EGL_NO_CONTEXT && eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, ctx);
    if (ok) {
        GLuint fb, target, texture;
        glGenTextures(1, &target);
        glBindTexture(GL_TEXTURE_2D, target);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        glGenFramebuffers(1, &fb);
        glBindFramebuffer(GL_FRAMEBUFFER, fb);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, target, 0);
        glViewport(0, 0, width, height);
        glClearColor(0, 0, 0, 0);
        glClear(GL_COLOR_BUFFER_BIT);
        glEnable(GL_BLEND);
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        glEnable(GL_SCISSOR_TEST);
        const GLuint external = program("samplerExternalOES"), plain = program("sampler2D");
        for (const Drawn& d : layers) {
            if (d.fence && d.fence->isValid()) d.fence->wait(3000);
            EGLImageKHR image = EGL_NO_IMAGE_KHR;
            GLenum kind = GL_TEXTURE_EXTERNAL_OES;
            glGenTextures(1, &texture);
            if (d.buffer) {
                const EGLint ia[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
                image = eglCreateImageKHR(dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, d.buffer->getNativeBuffer(), ia);
                void* px = nullptr;
                if (image != EGL_NO_IMAGE_KHR) {
                    glBindTexture(kind, texture);
                    glEGLImageTargetTexture2DOES(kind, image);
                } else if (bytesPerPixel(d.buffer->getPixelFormat()) == 4 && d.buffer->lock(GRALLOC_USAGE_SW_READ_OFTEN, &px) == OK) {
                    kind = GL_TEXTURE_2D;
                    glBindTexture(kind, texture);
                    std::vector<uint32_t> rows(size_t{d.buffer->getWidth()} * d.buffer->getHeight());
                    for (uint32_t y = 0; y < d.buffer->getHeight(); y++)
                        memcpy(&rows[size_t{y} * d.buffer->getWidth()], static_cast<uint32_t*>(px) + size_t{y} * d.buffer->getStride(), size_t{d.buffer->getWidth()} * 4);
                    d.buffer->unlock();
                    glTexImage2D(kind, 0, GL_RGBA, static_cast<GLsizei>(d.buffer->getWidth()), static_cast<GLsizei>(d.buffer->getHeight()), 0, GL_RGBA, GL_UNSIGNED_BYTE, rows.data());
                } else {
                    glDeleteTextures(1, &texture);
                    continue;
                }
                glTexParameteri(kind, GL_TEXTURE_MIN_FILTER, d.filter ? GL_LINEAR : GL_NEAREST);
                glTexParameteri(kind, GL_TEXTURE_MAG_FILTER, d.filter ? GL_LINEAR : GL_NEAREST);
                glTexParameteri(kind, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTexParameteri(kind, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            }
            const GLuint p = kind == GL_TEXTURE_2D ? plain : external;
            glUseProgram(p);
            glUniform1i(glGetUniformLocation(p, "t"), 0);
            glUniform4f(glGetUniformLocation(p, "color"), d.r, d.g, d.b, 1);
            glUniform1f(glGetUniformLocation(p, "alpha"), d.alpha);
            glUniform1f(glGetUniformLocation(p, "opaque"), d.opaque ? 1 : 0);
            glUniform1f(glGetUniformLocation(p, "textured"), d.buffer ? 1 : 0);
            const int32_t x0 = std::max(0, static_cast<int32_t>(std::lround(d.clip.left))), y0 = std::max(0, static_cast<int32_t>(std::lround(d.clip.top)));
            const int32_t x1 = std::min(width, static_cast<int32_t>(std::lround(d.clip.right))), y1 = std::min(height, static_cast<int32_t>(std::lround(d.clip.bottom)));
            if (x1 > x0 && y1 > y0) {
                glScissor(x0, y0, x1 - x0, y1 - y0);   // row 0 of the framebuffer is the first of the picture
                GLfloat v[16];
                for (int i = 0; i < 4; i++) {
                    float fx = static_cast<float>(i & 1), fy = static_cast<float>(i >> 1);
                    const vec2 pos = d.corner[i];
                    v[i * 4] = pos.x * 2 / static_cast<float>(width) - 1;
                    v[i * 4 + 1] = pos.y * 2 / static_cast<float>(height) - 1;
                    transformed(d.transform, fx, fy);
                    v[i * 4 + 2] = d.source.left + (d.source.right - d.source.left) * fx;
                    v[i * 4 + 3] = d.source.top + (d.source.bottom - d.source.top) * fy;
                }
                glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 16, v);
                glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 16, v + 2);
                glEnableVertexAttribArray(0);
                glEnableVertexAttribArray(1);
                glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            }
            glFinish();
            if (image != EGL_NO_IMAGE_KHR) eglDestroyImageKHR(dpy, image);
            glDeleteTextures(1, &texture);
        }
        std::vector<uint32_t> rows(static_cast<size_t>(width) * static_cast<size_t>(height));
        glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, rows.data());
        void* px = nullptr;
        ok = out->lock(GRALLOC_USAGE_SW_WRITE_OFTEN, &px) == OK;
        for (int32_t y = 0; ok && y < height; y++)
            memcpy(static_cast<uint32_t*>(px) + size_t{out->getStride()} * static_cast<size_t>(y), &rows[static_cast<size_t>(width) * static_cast<size_t>(y)], static_cast<size_t>(width) * 4);
        if (ok) out->unlock();
        glDeleteProgram(external);
        glDeleteProgram(plain);
        glDeleteFramebuffers(1, &fb);
        glDeleteTextures(1, &target);
        eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    }
    if (ctx != EGL_NO_CONTEXT) eglDestroyContext(dpy, ctx);
    eglTerminate(dpy);
    eglReleaseThread();
    return ok ? out : nullptr;
}

} // namespace android::wegc
