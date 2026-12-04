package probe;

import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;

/**
 * The mirror of a MediaProjection's virtual display (ContentRecorder's place): the desktop's ScreenCast stream, over the
 * PipeWire connection the broker's media_projection hands out for it, drawn into the display's Surface as ContentRecorder
 * places the recorded content: the whole picture scaled to fit, centered, black around (libwegc_camera, screencast.c).
 */
final class ScreenCast {
    static final int VIRTUAL_DISPLAY = IBinder.LAST_CALL_TRANSACTION - 9;   // as the broker's probe.ScreenCapture
    private static native long nOpen(int fd, int node);
    private static native void nTarget(long h, android.view.Surface s, int w, int hh);
    private static native void nClose(long h);

    int flags;
    private long h;

    /** DisplayManagerService's projection checks, session and stream for display displayId (the broker's, as the system's):
     *  SecurityException as there; null: no recording (the display is released) */
    static ScreenCast open(android.media.projection.IMediaProjection p, int flags, int displayId, int mirror) throws android.os.RemoteException {
        IBinder b = android.os.ServiceManager.getService("media_projection");
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken("android.media.projection.IMediaProjectionManager");
            d.writeStrongBinder(p.asBinder()); d.writeInt(flags); d.writeInt(displayId); d.writeInt(mirror);
            b.transact(VIRTUAL_DISPLAY, d, r, 0);
            r.readException();
            if (r.readInt() == 0) return null;
            ScreenCast c = new ScreenCast();
            c.flags = r.readInt();
            int node = r.readInt();
            ParcelFileDescriptor fd = r.readTypedObject(ParcelFileDescriptor.CREATOR);
            if (fd != null) {
                try { java.lang.reflect.Method m = Class.forName("probe.D").getDeclaredMethod("camera"); m.setAccessible(true); m.invoke(null); }   // libwegc_camera, once per process
                catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
                c.h = nOpen(fd.detachFd(), node);
            }   // null: the user reviews a reused consent first
            A3.log("screen cast to display " + displayId + ", node " + node + (fd == null ? ", waiting" : ""));
            return c;
        } finally { d.recycle(); r.recycle(); }
    }
    /** where frames go now (null: nowhere), at the display's size */
    void target(android.view.Surface s, int w, int hh) { if (h != 0) nTarget(h, s, w, hh); }
    void close() { if (h != 0) nClose(h); h = 0; }
}
