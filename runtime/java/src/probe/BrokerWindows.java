package probe;

import android.os.IBinder;
import android.os.Parcel;

/**
 * The window layer's windows in the broker's window list (broker/src/probe/Windows: "window" for the shell, as
 * WindowManagerService knows every window): each IWindow with its title and whether it is visible, removed with it.
 * The shell's `cmd window dump-visible-window-views` then asks the windows themselves (IWindow.executeCommand).
 */
final class BrokerWindows {
    static final int ADD = IBinder.FIRST_CALL_TRANSACTION, REMOVE = IBinder.FIRST_CALL_TRANSACTION + 1;   // as Windows.java
    static IBinder broker;

    /** probe.D, after the broker connection: its "window" service. */
    static synchronized void connected(IBinder b) { broker = b; }

    static synchronized void report(WindowLayer.Wnd w, boolean removed) {
        if (broker == null) return;
        Parcel p = Parcel.obtain(broker);   // RPC binder: a parcel made for that binder
        try {
            p.writeStrongBinder(w.client.asBinder());
            if (!removed) { p.writeString(String.valueOf(w.attrs.getTitle())); p.writeInt(w.visible ? 1 : 0); }
            broker.transact(removed ? REMOVE : ADD, p, null, IBinder.FLAG_ONEWAY);
        } catch (android.os.RemoteException e) { A3.log("WIN broker: " + e); }
        finally { p.recycle(); }
    }
}
