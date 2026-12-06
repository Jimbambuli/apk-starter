package io.github.jimbambuli.ahl.surf;

import android.app.Service;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.hardware.HardwareBuffer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.Parcel;
import android.os.Process;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.SurfaceControlViewHost;

/**
 * Draws on what it is given: a Surface (Canvas, GL) or a SurfaceControl; in io.github.jimbambuli.ahl.surf as a second process of the app, in
 * io.github.jimbambuli.ahl.surf2 as another app, which also tries what a holder of a layer must not.
 */
public final class Draw extends Service {
    static final int CANVAS = 1, GL = 2, LAYER = 3, ATTACK = 4, EMBED = 5, VANISH = 6, RECOLOR = 7, EVENTS = 8;
    android.view.View embedded;   // EMBED's view
    final StringBuilder events = new StringBuilder();   // what EMBED's view got, until EVENTS takes it
    void event(String e) { synchronized (events) { events.append(' ').append(e); } }
    SurfaceControl kept;
    SurfaceControlViewHost host;

    @Override public IBinder onBind(Intent i) {
        HandlerThread t = new HandlerThread("draw");
        t.start();
        return new Messenger(new Handler(t.getLooper()) {
            @Override public void handleMessage(Message m) {
                Bundle d = m.getData();
                d.setClassLoader(Draw.class.getClassLoader());
                Bundle r = new Bundle();
                String s;
                try { s = run(m.what, d, r); } catch (Throwable e) { s = "FAILED " + e; android.util.Log.e("surf", "draw", e); }
                r.putString("result", s);
                Message a = Message.obtain(null, m.what);
                a.setData(r);
                try { m.replyTo.send(a); } catch (android.os.RemoteException e) { }
            }
        }).getBinder();
    }

    String run(int what, Bundle d, Bundle out) throws Exception {
        Surface s = d.getParcelable("surface");
        SurfaceControl sc = d.getParcelable("layer");
        switch (what) {
            case CANVAS: {
                for (int i = 0; i < 3; i++) {
                    Canvas c = s.lockCanvas(null);
                    c.drawColor(d.getInt("color"));
                    s.unlockCanvasAndPost(c);
                }
                return "pid " + Process.myPid() + " uid " + Process.myUid();
            }
            case GL: return gl(s, d.getInt("color"), d.getInt("frames"));
            case LAYER: {
                new SurfaceControl.Transaction().setBuffer(sc, buffer(64, 64, d.getInt("color"))).apply();
                kept = sc;
                return "uid " + Process.myUid();
            }
            case EMBED: {   // views of this process in the window of the other
                final Object[] got = new Object[1];
                new Handler(getMainLooper()).post(() -> {
                    try {
                        host = new SurfaceControlViewHost(this, getSystemService(android.hardware.display.DisplayManager.class).getDisplay(0), (IBinder) d.getBinder("token"));
                        android.view.View v = new android.view.View(this);
                        v.setBackgroundColor(d.getInt("color"));
                        v.setFocusable(true); v.setFocusableInTouchMode(true);
                        v.setOnTouchListener((x, e) -> { event(android.view.MotionEvent.actionToString(e.getActionMasked())); return true; });
                        v.setOnKeyListener((x, code, e) -> { event("key " + code + (e.getAction() == android.view.KeyEvent.ACTION_DOWN ? " down" : " up")); return true; });
                        v.getViewTreeObserver().addOnWindowFocusChangeListener(has -> event("focus " + has));
                        host.setView(v, 100, 60);
                        v.requestFocus();   // its keys, once its window has the focus
                        embedded = v;
                        synchronized (got) { got[0] = host.getSurfacePackage(); got.notify(); }
                    } catch (Throwable e) { android.util.Log.e("surf", "embed", e); synchronized (got) { got[0] = e; got.notify(); } }
                });
                synchronized (got) { if (got[0] == null) got.wait(5000); }
                if (!(got[0] instanceof SurfaceControlViewHost.SurfacePackage)) return "FAILED " + got[0];
                out.putParcelable("package", (SurfaceControlViewHost.SurfacePackage) got[0]);
                return "ok";
            }
            case RECOLOR: {   // the embedded view draws anew (its next frame joins the SurfaceSyncGroup of the host's process)
                int color = d.getInt("color");
                new Handler(getMainLooper()).post(() -> embedded.setBackgroundColor(color));
                return "ok";
            }
            case EVENTS: synchronized (events) { String e = events.toString().trim(); events.setLength(0); return e; }
            case ATTACK: return attack(sc);
            case VANISH: Process.killProcess(Process.myPid());
        }
        return "?";
    }

    static HardwareBuffer buffer(int w, int h, int color) {
        android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
        b.eraseColor(color);
        return b.copy(android.graphics.Bitmap.Config.HARDWARE, false).getHardwareBuffer();
    }

    /** GL textures with a colour, and gone again. */
    static void textures(int n, int size) {
        EGLDisplay d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        EGL14.eglInitialize(d, v, 0, v, 1);
        EGLConfig[] c = new EGLConfig[1];
        EGL14.eglChooseConfig(d, new int[] {EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE}, 0, c, 0, 1, v, 0);
        EGLContext x = EGL14.eglCreateContext(d, c[0], EGL14.EGL_NO_CONTEXT, new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, x);
        java.nio.ByteBuffer px = java.nio.ByteBuffer.allocateDirect(size * size * 4);
        while (px.hasRemaining()) px.put((byte) 0x5a);
        px.position(0);
        int[] t = new int[n];
        GLES20.glGenTextures(n, t, 0);
        for (int i = 0; i < n; i++) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[i]);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, size, size, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px);
        }
        GLES20.glFinish();
        GLES20.glDeleteTextures(n, t, 0);
        GLES20.glFinish();
        EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroyContext(d, x);
    }

    static String gl(Surface s, int color, int frames) {
        EGLDisplay d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2], n = new int[1];
        if (!EGL14.eglInitialize(d, v, 0, v, 1)) return "FAILED initialize";
        EGLConfig[] c = new EGLConfig[1];
        EGL14.eglChooseConfig(d, new int[] {EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_RED_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE}, 0, c, 0, 1, n, 0);
        EGLContext x = EGL14.eglCreateContext(d, c[0], EGL14.EGL_NO_CONTEXT, new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        EGLSurface e = EGL14.eglCreateWindowSurface(d, c[0], s, new int[] {EGL14.EGL_NONE}, 0);
        if (e == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(d, e, e, x)) return "FAILED surface " + EGL14.eglGetError();
        int[] w = new int[1], h = new int[1];
        int ok = 0;
        for (int i = 0; i < frames; i++) {
            EGL14.eglQuerySurface(d, e, EGL14.EGL_WIDTH, w, 0);
            EGL14.eglQuerySurface(d, e, EGL14.EGL_HEIGHT, h, 0);
            GLES20.glViewport(0, 0, w[0], h[0]);
            GLES20.glClearColor(Color.red(color) / 255f, Color.green(color) / 255f, Color.blue(color) / 255f, 1);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            if (EGL14.eglSwapBuffers(d, e)) ok++;
        }
        EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);   // the surface stays: its last frame is looked at
        return "frames " + ok + " of " + frames + " " + w[0] + "x" + h[0];
    }

    /** The binder of a layer out of its parcel. */
    static IBinder handle(SurfaceControl sc) {
        Parcel p = Parcel.obtain();
        sc.writeToParcel(p, 0);
        IBinder found = null;
        for (int at = 0; at < p.dataSize() && found == null; at += 4) {
            p.setDataPosition(at);
            try {
                IBinder b = p.readStrongBinder();
                if (b != null && "android.Layer.LayerHandle".equals(b.getInterfaceDescriptor())) found = b;
            } catch (Throwable e) { }
        }
        p.recycle();
        return found;
    }
    interface Fill { void in(Parcel p) throws Exception; }
    static String call(IBinder b, int code, Fill f) {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken("android.Layer.LayerHandle");
            f.in(d);
            return b.transact(code, d, r, 0) ? "done" : "refused";
        } catch (Throwable e) { return e.getClass().getSimpleName(); } finally { d.recycle(); r.recycle(); }
    }

    /** What another app tries with a layer it was given to draw on. */
    String attack(SurfaceControl sc) throws Exception {
        StringBuilder o = new StringBuilder("uid " + Process.myUid());
        IBinder h = handle(sc);
        o.append(" handle=").append(h != null);
        if (h == null) return o.toString();
        int first = IBinder.FIRST_CALL_TRANSACTION;
        // a picture of it (first + 4): LayerCaptureArgs, as far as it is read
        o.append(" capture=").append(call(h, first + 4, p -> { p.writeInt(8); p.writeInt(0); p.writeStrongBinder(new android.os.Binder()); }));
        // it as a layer of this process (first + 3)
        o.append(" adopt=").append(call(h, first + 3, p -> p.writeStrongBinder(new android.os.Binder())));
        // a transaction that is none (first + 1), and one that says it has many layers
        o.append(" garbage=").append(call(h, first + 1, p -> { for (int i = 0; i < 64; i++) p.writeInt(i * 0x01010101); }));
        o.append(" many=").append(call(h, first + 1, p -> { for (int i = 0; i < 64; i++) p.writeInt(0x7fffffff); }));
        // below a layer of this process, by the API: it must stay where it is
        SurfaceControl mine = new SurfaceControl.Builder().setName("mine").build();
        new SurfaceControl.Transaction().reparent(sc, mine).apply();
        // the compositor of the other app, or one of all apps
        Object sm = Class.forName("android.os.ServiceManager").getMethod("checkService", String.class).invoke(null, "SurfaceFlinger");
        o.append(" service=").append(sm != null);
        Thread.sleep(500);
        return o.toString();
    }
}
