package io.github.jimbambuli.ahl.textest;

import android.opengl.*;
import android.view.Surface;

import java.nio.*;

/** An EGL context with a window (any Surface) or a pbuffer, the test pattern, and a GL_TEXTURE_EXTERNAL_OES quad. */
final class Gl {
    final EGLDisplay dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
    final EGLConfig cfg;
    final EGLContext ctx;
    final EGLSurface surf;
    private int oes;

    Gl(Object window, int w, int h, int samples) {
        int[] v = new int[2], n = new int[1];
        must(EGL14.eglInitialize(dpy, v, 0, v, 1), "eglInitialize");
        EGLConfig[] c = new EGLConfig[1];
        must(EGL14.eglChooseConfig(dpy, new int[] {EGL14.EGL_SURFACE_TYPE, window != null ? EGL14.EGL_WINDOW_BIT : EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_SAMPLES, samples, EGL14.EGL_NONE}, 0, c, 0, 1, n, 0) && n[0] > 0, "eglChooseConfig");
        cfg = c[0];
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        surf = window != null ? EGL14.eglCreateWindowSurface(dpy, cfg, window, new int[] {EGL14.EGL_NONE}, 0)
                : EGL14.eglCreatePbufferSurface(dpy, cfg, new int[] {EGL14.EGL_WIDTH, w, EGL14.EGL_HEIGHT, h, EGL14.EGL_NONE}, 0);
        must(surf != EGL14.EGL_NO_SURFACE, "surface");
        current();
    }
    static void must(boolean ok, String what) {
        if (!ok) throw new IllegalStateException(what + " 0x" + Integer.toHexString(EGL14.eglGetError()));
    }
    void current() { must(EGL14.eglMakeCurrent(dpy, surf, surf, ctx), "eglMakeCurrent"); }
    int query(int what) { int[] v = new int[1]; EGL14.eglQuerySurface(dpy, surf, what, v, 0); return v[0]; }
    boolean swap() { return EGL14.eglSwapBuffers(dpy, surf); }
    void release() {
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(dpy, surf);
        EGL14.eglDestroyContext(dpy, ctx);
        EGL14.eglReleaseThread();
        EGL14.eglTerminate(dpy);
    }

    /** four quadrants as seen on the screen: red, green / blue, white (with state a copy must leave alone) */
    void pattern() {
        int w = query(EGL14.EGL_WIDTH), h = query(EGL14.EGL_HEIGHT);
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
        float[][] c = {{1, 0, 0}, {0, 1, 0}, {0, 0, 1}, {1, 1, 1}};
        for (int i = 0; i < 4; i++) {
            GLES20.glScissor(i % 2 * w / 2, i < 2 ? h / 2 : 0, w / 2, h / 2);
            GLES20.glClearColor(c[i][0], c[i][1], c[i][2], 1);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        }
        GLES20.glScissor(0, 0, 1, 1);
    }

    int genTexture() {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        return t[0];
    }
    /** draws the external texture as the SurfaceTexture's matrix says, upright */
    void drawOes(int tex, float[] m) {
        if (oes == 0) {
            oes = GLES20.glCreateProgram();
            String[] s = {"attribute vec2 a; uniform mat4 m; varying vec2 p; void main(){ p = (m * vec4(a * 0.5 + 0.5, 0.0, 1.0)).xy; gl_Position = vec4(a, 0.0, 1.0); }",
                    "#extension GL_OES_EGL_image_external : require\nprecision mediump float; uniform samplerExternalOES t; varying vec2 p; void main(){ gl_FragColor = texture2D(t, p); }"};
            for (int i = 0; i < 2; i++) {
                int sh = GLES20.glCreateShader(i == 0 ? GLES20.GL_VERTEX_SHADER : GLES20.GL_FRAGMENT_SHADER);
                GLES20.glShaderSource(sh, s[i]);
                GLES20.glCompileShader(sh);
                GLES20.glAttachShader(oes, sh);
            }
            GLES20.glBindAttribLocation(oes, 0, "a");
            GLES20.glLinkProgram(oes);
        }
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        GLES20.glViewport(0, 0, query(EGL14.EGL_WIDTH), query(EGL14.EGL_HEIGHT));
        GLES20.glUseProgram(oes);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(oes, "m"), 1, false, m, 0);
        FloatBuffer q = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
        q.put(new float[] {-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
        GLES20.glEnableVertexAttribArray(0);
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, q);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }
    /** the colours of the surface's four quadrants as seen on the screen */
    String read() {
        int w = query(EGL14.EGL_WIDTH), h = query(EGL14.EGL_HEIGHT);
        StringBuilder s = new StringBuilder();
        ByteBuffer b = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder());
        for (int i = 0; i < 4; i++) {
            GLES20.glReadPixels(w * (1 + i % 2 * 2) / 4, h * (i < 2 ? 3 : 1) / 4, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, b);
            s.append(Main.name((b.get(0) & 255) << 16 | (b.get(1) & 255) << 8 | (b.get(2) & 255)));
        }
        return s.toString();
    }
}
