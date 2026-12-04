package probe;

import android.hardware.display.DisplayManager;
import android.hardware.display.DisplayManagerGlobal;
import android.hardware.display.IVirtualDisplayCallback;
import android.hardware.display.VirtualDisplayConfig;
import android.os.IBinder;
import android.view.Display;
import android.view.DisplayInfo;
import android.view.Surface;
import android.view.SurfaceControl;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Virtual displays of this process (DisplayManager.createVirtualDisplay) for its own windows (Presentation): DisplayManagerService and
 * VirtualDisplayAdapter for private displays. Their windows are layers below the display's, which the composer draws into the Surface.
 * A MediaProjection's display mirrors the desktop's screen cast (ScreenCast) instead. Not here: other apps' windows.
 */
final class VirtualDisplays {
    static final class VDisplay {
        int id, width, height, dpi, flags; String name, pkg; Surface surface;
        IVirtualDisplayCallback callback;
        SurfaceControl root;
        WindowLayer.Task task;
        ScreenCast cast;   // a MediaProjection's
    }
    private static final Map<Integer, VDisplay> ALL = new ConcurrentHashMap<>();
    private static int next = 2;   // 1 is never an id of DisplayManagerService's either

    static VDisplay of(int id) { return ALL.get(id); }
    private static VDisplay of(Object callback) {
        IBinder b = ((IVirtualDisplayCallback) callback).asBinder();
        for (VDisplay d : ALL.values()) if (d.callback.asBinder() == b) return d;
        return null;
    }

    /** IDisplayManager; NONE: not about a virtual display. */
    static Object answer(String method, Object[] a) throws android.os.RemoteException {
        switch (method) {
            case "getDisplayInfo": { VDisplay d = of((int) (Integer) a[0]); return d != null ? info(d) : A3.NONE; }
            case "getDisplayIds": {
                int[] ids = new int[ALL.size() + 1]; int n = 1;
                for (int id : new java.util.TreeSet<>(ALL.keySet())) ids[n++] = id;
                return ids;
            }
            case "createVirtualDisplay": return create((VirtualDisplayConfig) a[0], (IVirtualDisplayCallback) a[1], (android.media.projection.IMediaProjection) a[2], (String) a[3]);
            case "resizeVirtualDisplay": {
                VDisplay d = of(a[0]);
                if (d == null) return null;
                d.width = (Integer) a[1]; d.height = (Integer) a[2]; d.dpi = (Integer) a[3];
                WindowLayer.main.post(() -> { size(d); WindowLayer.resizeOne(d.task); });
                draw(d);
                event(d, DisplayManagerGlobal.EVENT_DISPLAY_BASIC_CHANGED);
                return null;
            }
            case "setVirtualDisplaySurface": {
                VDisplay d = of(a[0]);
                if (d == null) return null;
                boolean had = d.surface != null;
                d.surface = copy((Surface) a[1]);
                draw(d);
                if (had != (d.surface != null)) {
                    if (d.surface != null) d.callback.onResumed(); else d.callback.onPaused();
                    event(d, DisplayManagerGlobal.EVENT_DISPLAY_STATE_CHANGED);
                }
                return null;
            }
            case "releaseVirtualDisplay": {
                VDisplay d = of(a[0]);
                if (d == null) return null;
                ALL.remove(d.id);
                if (d.cast != null) d.cast.close(); else Gpu.nVirtual(d.root.mNativeObject, null, 0, 0);
                d.root.release();
                d.callback.onStopped();
                event(d, DisplayManagerGlobal.EVENT_DISPLAY_REMOVED);
                return null;
            }
        }
        return A3.NONE;
    }

    /** DisplayManagerService.createVirtualDisplayInternal for an app without the permissions of the system. */
    private static synchronized int create(VirtualDisplayConfig c, IVirtualDisplayCallback cb, android.media.projection.IMediaProjection projection, String pkg) throws android.os.RemoteException {
        int flags = c.getFlags();
        if (cb == null) throw new IllegalArgumentException("appToken must not be null");
        if (c.getSurface() != null && c.getSurface().isSingleBuffered()) throw new IllegalArgumentException("Surface can't be single-buffered");
        if ((flags & DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC) != 0) {
            flags |= DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR;
            if ((flags & DisplayManager.VIRTUAL_DISPLAY_FLAG_CAN_SHOW_WITH_INSECURE_KEYGUARD) != 0) throw new IllegalArgumentException("Public display must not be marked as SHOW_WHEN_LOCKED_INSECURE");
        }
        if ((flags & DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY) != 0) flags &= ~DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR;
        if ((flags & (DisplayManager.VIRTUAL_DISPLAY_FLAG_TRUSTED | DisplayManager.VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS | DisplayManager.VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED)) != 0)
            throw new SecurityException("Requires ADD_TRUSTED_DISPLAY permission to create a trusted virtual display.");
        ScreenCast cast = null;
        int id = next;
        if (projection != null) {   // its checks (they throw), flags, recording session and stream are the system's
            cast = ScreenCast.open(projection, flags, id, c.getDisplayIdToMirror());
            if (cast == null) return Display.INVALID_DISPLAY;
            flags = cast.flags;
        } else if ((flags & DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR) != 0)
            throw new SecurityException("Requires CAPTURE_VIDEO_OUTPUT or CAPTURE_SECURE_VIDEO_OUTPUT permission, or an appropriate MediaProjection token in order to create a screen sharing virtual display.");
        if (projection == null && (flags & DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE) != 0) throw new SecurityException("Requires CAPTURE_SECURE_VIDEO_OUTPUT or an appropriate MediaProjection token to create a secure virtual display.");
        VDisplay d = new VDisplay();
        d.id = id; next++; d.cast = cast; d.name = c.getName(); d.pkg = pkg; d.width = c.getWidth(); d.height = c.getHeight(); d.dpi = c.getDensityDpi(); d.flags = flags;
        d.surface = copy(c.getSurface()); d.callback = cb;
        d.root = new SurfaceControl.Builder().setName("virtual display " + d.id).setContainerLayer().setCallsite("wegc").build();
        new SurfaceControl.Transaction().show(d.root).apply();
        d.task = new WindowLayer.Task(-d.id, null);
        d.task.display = d;
        size(d);
        ALL.put(d.id, d);
        if (cast == null) Gpu.load();
        draw(d);
        A3.log("virtual display " + d.id + " " + d.name + " " + d.width + "x" + d.height + " " + d.dpi + " dpi");
        event(d, DisplayManagerGlobal.EVENT_DISPLAY_ADDED);
        return d.id;
    }
    private static Surface copy(Surface s) {   // the app may release its own
        if (s == null) return null;
        android.os.Parcel p = android.os.Parcel.obtain();
        try { s.writeToParcel(p, 0); p.setDataPosition(0); return Surface.CREATOR.createFromParcel(p); }
        finally { p.recycle(); }
    }
    private static void size(VDisplay d) { d.task.scale120 = 120; d.task.lw = d.width; d.task.lh = d.height; }
    private static void draw(VDisplay d) { if (d.cast != null) d.cast.target(d.surface, d.width, d.height); else Gpu.nVirtual(d.root.mNativeObject, d.surface, d.width, d.height); }
    private static void event(VDisplay d, int e) {
        for (android.hardware.display.IDisplayManagerCallback c : WindowLayer.displayCallbacks)
            try { c.onDisplayEvent(d.id, e); } catch (android.os.RemoteException x) { WindowLayer.displayCallbacks.remove(c); }
    }

    private static DisplayInfo info(VDisplay d) {
        DisplayInfo i = A3.displayInfo();
        i.displayId = i.layerStack = d.id;
        i.type = Display.TYPE_VIRTUAL;
        i.name = d.name; i.uniqueId = "virtual:" + d.pkg + "," + android.os.Process.myUid() + "," + d.name + ",0";
        i.ownerUid = android.os.Process.myUid(); i.ownerPackageName = d.pkg;
        i.flags = ((d.flags & DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC) == 0 ? Display.FLAG_PRIVATE : 0) | ((d.flags & DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION) != 0 ? Display.FLAG_PRESENTATION : 0);
        i.state = d.surface != null ? Display.STATE_ON : Display.STATE_OFF;
        i.rotation = Surface.ROTATION_0;
        i.logicalWidth = i.appWidth = i.largestNominalAppWidth = i.smallestNominalAppWidth = d.width;
        i.logicalHeight = i.appHeight = i.largestNominalAppHeight = i.smallestNominalAppHeight = d.height;
        i.logicalDensityDpi = d.dpi; i.physicalXDpi = i.physicalYDpi = d.dpi;
        i.renderFrameRate = 60;
        i.supportedModes = new Display.Mode[] {new Display.Mode(1, d.width, d.height, 60)};
        return i;
    }

    /** The window's layer in the display's, at its frame; later ones are over it. */
    static void place(WindowLayer.Wnd w) {
        if (w.sc == null) return;
        android.graphics.Rect in = w.attrs.surfaceInsets;
        new SurfaceControl.Transaction().reparent(w.sc, w.task.display.root).setPosition(w.sc, w.frame.left - in.left, w.frame.top - in.top)
                .setLayer(w.sc, w.task.stack.indexOf(w)).setAlpha(w.sc, 1).show(w.sc).apply();
    }
    static void hide(SurfaceControl sc) { new SurfaceControl.Transaction().reparent(sc, null).apply(); }
}
