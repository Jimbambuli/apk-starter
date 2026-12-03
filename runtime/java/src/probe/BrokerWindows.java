package probe;

import android.os.IBinder;
import android.os.Parcel;

/**
 * The window layer's windows in the broker's window list (broker/src/probe/Windows: "window" for the shell, as
 * WindowManagerService knows every window): each IWindow with its title and whether it is visible, removed with it.
 * OPS, given with each window, for the broker: RAISE brings an activity's window to the front, with the desktop's token
 * for it (Am.reuse); VIEWS writes the window's views as IWindow.executeCommand(DUMP_ENCODED) would, but read on their own
 * thread (as ViewDebug.dumpv2): WebView throws on another.
 * MINIMIZE minimizes an activity's toplevel (Activity.moveTaskToBack, ActivityClientController.moveActivityTaskToBack).
 * ICON gives an activity's toplevel its icon again (Activity.setTaskDescription).
 * TRANSLUCENT: the activity became translucent or opaque (Activity.setTranslucent, ActivityClientController.convertToTranslucent).
 * SIZE: the desktop gave the activity's window this size (the next start keeps it, AppConfig, unless maximized).
 */
final class BrokerWindows {
    static final int ADD = IBinder.FIRST_CALL_TRANSACTION, REMOVE = IBinder.FIRST_CALL_TRANSACTION + 1, SIZE = IBinder.FIRST_CALL_TRANSACTION + 2;   // as Windows.java
    static IBinder broker;
    static final int RAISE = IBinder.FIRST_CALL_TRANSACTION, VIEWS = IBinder.FIRST_CALL_TRANSACTION + 1, MINIMIZE = IBinder.FIRST_CALL_TRANSACTION + 2,
            ICON = IBinder.FIRST_CALL_TRANSACTION + 3, TRANSLUCENT = IBinder.FIRST_CALL_TRANSACTION + 4;   // as Windows.java
    static final android.os.Binder OPS = new android.os.Binder() {
        @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) throws android.os.RemoteException {
            if (code == VIEWS) {
                IBinder client = d.readStrongBinder();
                android.os.ParcelFileDescriptor out = android.os.ParcelFileDescriptor.CREATOR.createFromParcel(d);
                WindowLayer.main.post(() -> views(client, out));
                return true;
            }
            if (code == MINIMIZE) { IBinder activity = d.readStrongBinder(); WindowLayer.main.post(() -> WindowLayer.minimize(activity)); return true; }
            if (code == ICON) { IBinder activity = d.readStrongBinder(); WindowLayer.main.post(() -> WindowLayer.taskDescription(activity)); return true; }
            if (code == TRANSLUCENT) { IBinder activity = d.readStrongBinder(); boolean through = d.readString() != null; WindowLayer.main.post(() -> WindowLayer.translucent(activity, through)); return true; }
            if (code != RAISE) return super.onTransact(code, d, r, f);
            IBinder activity = d.readStrongBinder();
            String token = d.readString();
            WindowLayer.main.post(() -> {
                WindowLayer.Task t = WindowLayer.taskByToken.get(activity);
                if (t != null && t.topId() != 0) { A3.log("WIN " + t.topId() + " to the front" + (token != null ? " (token)" : "")); Win.nActivate(t.topId(), token); }
            });
            return true;
        }
    };

    private static void views(IBinder client, android.os.ParcelFileDescriptor out) {
        WindowLayer.Wnd w = WindowLayer.byClient.get(client);
        android.view.View v = w != null && w.vri != null ? w.vri.getView() : null;
        if (v == null || !v.post(() -> {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            try {
                java.lang.reflect.Method m = android.view.ViewDebug.class.getDeclaredMethod("dumpEncoded", android.view.View.class, java.io.OutputStream.class);
                m.setAccessible(true); m.invoke(null, v, b);
            } catch (ReflectiveOperationException e) { A3.log("WIN views: " + (e.getCause() != null ? e.getCause() : e)); }
            new Thread(() -> {   // the reader may come later
                try (java.io.OutputStream o = new android.os.ParcelFileDescriptor.AutoCloseOutputStream(out)) { b.writeTo(o); }
                catch (java.io.IOException e) { A3.log("WIN views: " + e); }
            }, "views").start();
        })) try { out.close(); } catch (java.io.IOException e) { }
    }

    /** probe.D, after the broker connection: its "window" service. */
    static synchronized void connected(IBinder b) { broker = b; }

    static synchronized void size(IBinder activity, int w, int h, boolean keep) {
        if (broker == null || activity == null) return;
        Parcel p = Parcel.obtain(broker);
        try { p.writeStrongBinder(activity); p.writeInt(w); p.writeInt(h); p.writeInt(keep ? 1 : 0); broker.transact(SIZE, p, null, IBinder.FLAG_ONEWAY); }
        catch (android.os.RemoteException e) { A3.log("WIN broker: " + e); }
        finally { p.recycle(); }
    }
    static synchronized void report(WindowLayer.Wnd w, boolean removed) {
        if (broker == null) return;
        Parcel p = Parcel.obtain(broker);   // RPC binder: a parcel made for that binder
        try {
            p.writeStrongBinder(w.client.asBinder());
            if (!removed) { p.writeString(String.valueOf(w.attrs.getTitle())); p.writeInt(w.visible ? 1 : 0); p.writeStrongBinder(OPS); }
            broker.transact(removed ? REMOVE : ADD, p, null, IBinder.FLAG_ONEWAY);
        } catch (android.os.RemoteException e) { A3.log("WIN broker: " + e); }
        finally { p.recycle(); }
    }
}
