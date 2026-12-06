package ahl;

import android.os.IBinder;
import android.os.Parcel;

/**
 * The window layer's windows in the broker's window list (broker/src/ahl/Windows: "window" for the shell, as
 * WindowManagerService knows every window): each IWindow with its title and whether it is visible, removed with it.
 * OPS, given with each window, for the broker: RAISE brings an activity's window to the front, with the desktop's token
 * for it (Am.reuse); VIEWS writes the window's views as IWindow.executeCommand(DUMP_ENCODED) would, but read on their own
 * thread (as ViewDebug.dumpv2): WebView throws on another.
 * MINIMIZE minimizes an activity's toplevel (Activity.moveTaskToBack, ActivityClientController.moveActivityTaskToBack).
 * ICON gives an activity's toplevel its icon again (Activity.setTaskDescription).
 * TRANSLUCENT: the activity became translucent or opaque (Activity.setTranslucent, ActivityClientController.convertToTranslucent).
 * FULLSCREEN: an activity's toplevel takes the screen or returns to its window (Activity.requestFullscreenMode).
 * SIZE: the desktop gave the activity's window this size (the next start keeps it, AppConfig, unless maximized).
 * DROP: the files of the drop the window layer just read (W10), as the broker read them along (Windows.drop).
 * SYSTEM_WINDOW: a window of the system code in the broker shown over one of this process's windows (SystemPopups).
 */
final class BrokerWindows {
    static final int ADD = IBinder.FIRST_CALL_TRANSACTION, REMOVE = IBinder.FIRST_CALL_TRANSACTION + 1, SIZE = IBinder.FIRST_CALL_TRANSACTION + 2,
            DROP = IBinder.FIRST_CALL_TRANSACTION + 3, SYNC_REGISTER = IBinder.FIRST_CALL_TRANSACTION + 4,
            SYNC_LOOKUP = IBinder.FIRST_CALL_TRANSACTION + 5, SYNC_UNREGISTER = IBinder.FIRST_CALL_TRANSACTION + 6,
            SCREENSHOT = IBinder.FIRST_CALL_TRANSACTION + 7, IME_REQUESTED = IBinder.FIRST_CALL_TRANSACTION + 8;   // as Windows.java
    /** IWindowManager.notifyScreenshotListeners: the broker knows the activities and their screen capture callbacks. */
    static java.util.List<android.content.ComponentName> notifyScreenshotListeners(int displayId) throws android.os.RemoteException {
        if (broker == null) return new java.util.ArrayList<>();
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInt(displayId);
            broker.transact(SCREENSHOT, d, r, 0);
            r.readException();
            return r.createTypedArrayList(android.content.ComponentName.CREATOR);
        } finally { d.recycle(); r.recycle(); }
    }
    static IBinder broker;
    /** WindowLayer.imeRequested: the window asks to show or hide the input method */
    static void imeRequested(IBinder client, boolean visible, android.view.inputmethod.ImeTracker.Token statsToken) {
        if (broker == null) return;
        Parcel d = Parcel.obtain();
        try {
            d.writeStrongBinder(client); d.writeInt(visible ? 1 : 0); d.writeTypedObject(statsToken, 0);
            broker.transact(IME_REQUESTED, d, null, IBinder.FLAG_ONEWAY);
        } catch (android.os.RemoteException e) { A3.log("WIN broker: " + e); }
        finally { d.recycle(); }
    }
    static final int RAISE = IBinder.FIRST_CALL_TRANSACTION, VIEWS = IBinder.FIRST_CALL_TRANSACTION + 1, MINIMIZE = IBinder.FIRST_CALL_TRANSACTION + 2,
            ICON = IBinder.FIRST_CALL_TRANSACTION + 3, TRANSLUCENT = IBinder.FIRST_CALL_TRANSACTION + 4, FRAME_RATE = IBinder.FIRST_CALL_TRANSACTION + 5,
            FULLSCREEN = IBinder.FIRST_CALL_TRANSACTION + 6, SYSTEM_WINDOW = IBinder.FIRST_CALL_TRANSACTION + 7;   // as Windows.java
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
            if (code == FULLSCREEN) { IBinder activity = d.readStrongBinder(); boolean on = d.readString() != null; WindowLayer.main.post(() -> WindowLayer.fullscreen(activity, on)); return true; }
            if (code == SYSTEM_WINDOW) { SystemPopups.transact(d); return true; }
            if (code == FRAME_RATE) { float hz = d.readFloat(); WindowLayer.main.post(() -> WindowLayer.frameRateOverride(hz)); return true; }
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

    /** ahl.D, after the broker connection: its "window" service. */
    static synchronized void connected(IBinder b) { broker = b; }
    /** where the SurfaceSyncGroup of a token is (SyncGroups): registered by its process, looked up by the others */
    static void syncRegister(IBinder token, IBinder host) throws android.os.RemoteException { syncCall(SYNC_REGISTER, token, host); }
    static void syncUnregister(IBinder token) throws android.os.RemoteException { syncCall(SYNC_UNREGISTER, token, null); }
    static IBinder syncLookup(IBinder token) throws android.os.RemoteException { return syncCall(SYNC_LOOKUP, token, null); }
    private static IBinder syncCall(int code, IBinder token, IBinder host) throws android.os.RemoteException {
        IBinder b; synchronized (BrokerWindows.class) { b = broker; }
        if (b == null) return null;   // no broker: no other process's group is found
        android.os.Parcel d = android.os.Parcel.obtain(b), r = android.os.Parcel.obtain();
        try {
            d.writeStrongBinder(token); if (code == SYNC_REGISTER) d.writeStrongBinder(host);
            b.transact(code, d, r, 0);
            return code == SYNC_LOOKUP ? r.readStrongBinder() : null;
        } finally { d.recycle(); r.recycle(); }
    }
    static synchronized Object[] drop() {
        if (broker == null) return new Object[2];
        Parcel p = Parcel.obtain(broker), r = Parcel.obtain(broker);
        try {
            broker.transact(DROP, p, r, 0);
            int n = r.readInt();
            String[] types = new String[n];
            android.net.Uri[] uris = new android.net.Uri[n];
            for (int i = 0; i < n; i++) { uris[i] = android.net.Uri.parse(r.readString()); types[i] = r.readString(); }
            IBinder perms = r.readStrongBinder();
            if (n == 0) return new Object[2];
            android.content.ClipData c = new android.content.ClipData(new android.content.ClipDescription("", types), new android.content.ClipData.Item(uris[0]));
            for (int i = 1; i < n; i++) c.addItem(new android.content.ClipData.Item(uris[i]));
            return new Object[] {c, com.android.internal.view.IDragAndDropPermissions.Stub.asInterface(perms)};
        } catch (android.os.RemoteException e) { A3.log("WIN broker: " + e); return new Object[2]; }
        finally { p.recycle(); r.recycle(); }
    }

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
            if (!removed) {
                p.writeString(String.valueOf(w.attrs.getTitle())); p.writeInt(w.visible ? 1 : 0); p.writeStrongBinder(OPS);
                p.writeInt((w.attrs.flags & android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0 ? 1 : 0);   // can be the focused one (accessibility: the active window)
                // for "dumpsys window --proto" (WindowState: its token, type and flags, the frame it was laid out last)
                p.writeStrongBinder(w.attrs.token); p.writeInt(w.attrs.type); p.writeInt(w.attrs.flags);
                p.writeInt(w.frame.left); p.writeInt(w.frame.top); p.writeInt(w.frame.right); p.writeInt(w.frame.bottom);
            }
            broker.transact(removed ? REMOVE : ADD, p, null, IBinder.FLAG_ONEWAY);
        } catch (android.os.RemoteException e) { A3.log("WIN broker: " + e); }
        finally { p.recycle(); }
    }
}
