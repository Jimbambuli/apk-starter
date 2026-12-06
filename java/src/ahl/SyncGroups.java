package ahl;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.window.AddToSurfaceSyncGroupResult;
import android.window.ISurfaceSyncGroup;
import android.window.ISurfaceSyncGroupCompletedListener;
import android.window.ITransactionReadyCallback;
import android.window.SurfaceSyncGroup;
import java.util.HashMap;
import java.util.Map;

/**
 * SurfaceSyncGroups across processes (IWindowManager.addToSurfaceSyncGroup, markSurfaceSyncGroupReady), as
 * WindowManagerService's SurfaceSyncGroupController keeps them: a group by the token of the SurfaceSyncGroup that took in
 * another process, which the processes' transactions join and which applies them when all are ready. AOSP keeps that
 * group in system_server, where every transaction can be applied; here transactions are applied in the app's processes
 * (the composer forwards what is for another process's layers), so the group lives in the process that set it up and
 * the broker only says where it is (BrokerWindows SYNC_*): another process joins it through JOIN.
 */
final class SyncGroups {
    private SyncGroups() {}

    private static final Map<IBinder, SurfaceSyncGroup> GROUPS = new HashMap<>();
    private static final int JOIN = IBinder.FIRST_CALL_TRANSACTION;

    /** JOIN (token, merge) -> found, its ISurfaceSyncGroup, the ITransactionReadyCallback for the caller's transaction */
    private static final Binder HOST = new Binder() {
        @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            if (code != JOIN) return super.onTransact(code, d, r, f);
            SurfaceSyncGroup g;
            synchronized (GROUPS) { g = GROUPS.get(d.readStrongBinder()); }
            ITransactionReadyCallback cb = g == null ? null : g.createTransactionReadyCallback(d.readInt() != 0);
            r.writeInt(cb != null ? 1 : 0);
            if (cb != null) { r.writeStrongBinder(g.mISurfaceSyncGroup.asBinder()); r.writeStrongBinder(cb.asBinder()); }
            return true;
        }
    };

    /** SurfaceSyncGroupController.addToSyncGroup: a token of this process gets its group here (made by the first call), one of
     *  another process joins that process's group; false if there is none (or it is ready already) */
    static boolean add(IBinder token, boolean merge, ISurfaceSyncGroupCompletedListener listener, AddToSurfaceSyncGroupResult out) throws RemoteException {
        if (!(token instanceof Binder)) {   // a token of another process
            IBinder host = BrokerWindows.syncLookup(token);
            if (host == null) return false;
            Parcel d = Parcel.obtain(host), r = Parcel.obtain();
            try {
                d.writeStrongBinder(token); d.writeInt(merge ? 1 : 0);
                host.transact(JOIN, d, r, 0);
                if (r.readInt() == 0) return false;
                out.mParentSyncGroup = ISurfaceSyncGroup.Stub.asInterface(r.readStrongBinder());
                out.mTransactionReadyCallback = ITransactionReadyCallback.Stub.asInterface(r.readStrongBinder());
                return true;
            } finally { d.recycle(); r.recycle(); }
        }
        SurfaceSyncGroup g;
        boolean made = false;
        synchronized (GROUPS) {
            g = GROUPS.get(token);
            if (g == null) {
                g = new SurfaceSyncGroup("SurfaceSyncGroupController-" + token.hashCode());
                if (listener != null)
                    g.addSyncCompleteCallback(Runnable::run, () -> {
                        try { listener.onSurfaceSyncGroupComplete(); } catch (RemoteException e) { /* gone */ }
                    });
                GROUPS.put(token, g);
                made = true;
            }
        }
        if (made) BrokerWindows.syncRegister(token, HOST);
        ITransactionReadyCallback cb = g.createTransactionReadyCallback(merge);
        if (cb == null) return false;
        out.mParentSyncGroup = g.mISurfaceSyncGroup;
        out.mTransactionReadyCallback = cb;
        return true;
    }

    /** SurfaceSyncGroupController.markSyncGroupReady: only the process that set the group up */
    static void markReady(IBinder token) throws RemoteException {
        SurfaceSyncGroup g;
        synchronized (GROUPS) { g = GROUPS.remove(token); }
        if (g == null) {
            if (token instanceof Binder) throw new IllegalArgumentException("SurfaceSyncGroup Token has not been set up or has already been marked as ready");
            throw new IllegalArgumentException("Only process that created the SurfaceSyncGroup can call markSyncGroupReady");
        }
        BrokerWindows.syncUnregister(token);
        g.markSyncReady();
    }
}
