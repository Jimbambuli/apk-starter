package probe;

/**
 * GPU path (WEGC_HWUI_RENDERER=skiagl): Surface for hwui's SkiaOpenGLPipeline on the host. libwegc_gpu wraps a
 * wl_egl_window of the window layer's wl_surface (window id) in a host android::Surface; Mesa renders into its own
 * dmabufs and commits them on that wl_surface.
 */
public final class Gpu {
    static final boolean ON = "skiagl".equals(System.getenv("WEGC_HWUI_RENDERER"));
    static boolean loaded;

    static native long nCreate(int id, int w, int h);
    static native void nResize(long p, int w, int h);

    /** Native window for window id, buffer size w x h (device pixels); 0 if the window has no wl_surface. */
    static long create(int id, int w, int h) {
        if (!loaded) {
            System.loadLibrary("wegc_gpu"); loaded = true;
            // eglSwapInterval 0 (hwui's own switch): with interval 1 Mesa's eglSwapBuffers waits for the Wayland frame
            // callback, which never comes for a hidden surface (popup_done) -> RenderThread and then the UI thread hang
            // (demo: second menu). Frames are paced by Choreographer (vsync from the window layer's frame callbacks).
            try { java.lang.reflect.Method m = android.graphics.HardwareRenderer.class.getDeclaredMethod("disableVsync");
                  m.setAccessible(true); m.invoke(null); }
            catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
        }
        return nCreate(id, w, h);
    }

    static void resize(long p, int w, int h) { nResize(p, w, h); }

    /** Java Surface around the native window (takes over the reference of create). */
    static android.view.Surface surface(long p) throws ReflectiveOperationException {
        // the constructor android_view_Surface_createFromIGraphicBufferProducer uses
        java.lang.reflect.Constructor<android.view.Surface> k = android.view.Surface.class.getDeclaredConstructor(long.class);
        k.setAccessible(true);
        return k.newInstance(p);
    }
}
