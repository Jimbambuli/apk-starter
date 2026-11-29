package probe;

import android.os.Parcel;
import android.os.RemoteException;

/**
 * StatusBarManagerService ("statusbar"), first method only. The desktop has no Android status bar or quick settings,
 * so a tile's listening request has no receiver (accepted, logged). Caller checks of the real service: not rebuilt.
 */
final class StatusBar extends com.android.internal.statusbar.IStatusBarService.Stub {
    // IStatusBarService has no @EnforcePermission methods: its Stub has only the plain constructor
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    public void requestTileServiceListeningState(android.content.ComponentName cn, int user) {
        Broker.who("statusbar.requestTileServiceListeningState");
        D.log("broker: tile listening request " + cn.flattenToShortString() + " (no quick settings on the desktop)");
    }
}
