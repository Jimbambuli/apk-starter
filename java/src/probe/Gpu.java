package probe;

/** The window layer's side of the composer (vendor/weg-c/gpu, composer): layers of windows on their wl_surfaces. */
public final class Gpu {
    static final boolean ON = "skiagl".equals(System.getenv("WEGC_HWUI_RENDERER"));   // hwui draws with GL (else SkiaCpuPipeline)
    static boolean loaded;

    static native boolean nBind(long surfaceControl, int id, int scale120);
    static native void nScale(int id, int scale120);
    static native void nUnbind(int id);
    static native long nShown(int id);   // logical width << 32 | height of the last frame, 0: none yet

    /** What is below the layer drawn into the Surface whenever it changes (a virtual display); null: no more. */
    static native boolean nVirtual(long surfaceControl, android.view.Surface target, int width, int height);

    static void load() {
        if (!loaded) { System.loadLibrary("wegc_gpu"); loaded = true; }
    }
    static boolean bind(android.view.SurfaceControl sc, int id, int scale120) {
        load();
        return nBind(sc.mNativeObject, id, scale120);
    }
}
