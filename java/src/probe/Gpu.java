package probe;

/** Step 2: Surface for hwui's GPU pipeline on the host (libwegc_gpu: wl_egl_window of libwlwin's wl_surface of window id). */
public final class Gpu {
    static native long nCreate(int id, int w, int h);

    public static android.view.Surface surface(int id, int w, int h) throws ReflectiveOperationException {
        System.loadLibrary("wegc_gpu");
        long p = nCreate(id, w, h);
        if (p == 0) throw new IllegalStateException("no EGL window");
        // the constructor android_view_Surface_createFromIGraphicBufferProducer uses (takes over our reference)
        java.lang.reflect.Constructor<android.view.Surface> k = android.view.Surface.class.getDeclaredConstructor(long.class);
        k.setAccessible(true);
        return k.newInstance(p);
    }
}
