package probe;

import android.os.IBinder;
import android.os.Parcel;

/**
 * The window layer's windows in the broker's window list (broker/src/probe/Windows: "window" for the shell, as
 * WindowManagerService knows every window): each IWindow with its title and whether it is visible, removed with it.
 * RAISE, given with each window: the broker brings an activity's window to the front, with the desktop's token for it (Am.reuse).
 * SIZE: the desktop gave the activity's window this size (kept for the next start, AppConfig).
 * The shell's `cmd window dump-visible-window-views` then asks the windows themselves (IWindow.executeCommand).
 */
final class BrokerWindows {
    static final int ADD = IBinder.FIRST_CALL_TRANSACTION, REMOVE = IBinder.FIRST_CALL_TRANSACTION + 1, SIZE = IBinder.FIRST_CALL_TRANSACTION + 2;   // as Windows.java
    static IBinder broker;
    static final android.os.Binder RAISE = new android.os.Binder() {
        @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) throws android.os.RemoteException {
            if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, d, r, f);
            IBinder activity = d.readStrongBinder();
            String token = d.readString();
            WindowLayer.main.post(() -> {
                WindowLayer.Task t = WindowLayer.taskByToken.get(activity);
                if (t != null && t.root != null) { A3.log("WIN " + t.root.id + " to the front" + (token != null ? " (token)" : "")); Win.nActivate(t.root.id, token); }
            });
            return true;
        }
    };

    /** probe.D, after the broker connection: its "window" service. */
    static synchronized void connected(IBinder b) { broker = b; }

    static synchronized void size(IBinder activity, int w, int h) {
        if (broker == null || activity == null) return;
        Parcel p = Parcel.obtain(broker);
        try { p.writeStrongBinder(activity); p.writeInt(w); p.writeInt(h); broker.transact(SIZE, p, null, IBinder.FLAG_ONEWAY); }
        catch (android.os.RemoteException e) { A3.log("WIN broker: " + e); }
        finally { p.recycle(); }
    }
    static synchronized void report(WindowLayer.Wnd w, boolean removed) {
        if (broker == null) return;
        Parcel p = Parcel.obtain(broker);   // RPC binder: a parcel made for that binder
        try {
            p.writeStrongBinder(w.client.asBinder());
            if (!removed) { p.writeString(String.valueOf(w.attrs.getTitle())); p.writeInt(w.visible ? 1 : 0); p.writeStrongBinder(RAISE); }
            broker.transact(removed ? REMOVE : ADD, p, null, IBinder.FLAG_ONEWAY);
        } catch (android.os.RemoteException e) { A3.log("WIN broker: " + e); }
        finally { p.recycle(); }
    }
}
