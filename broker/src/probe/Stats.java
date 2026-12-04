package probe;

import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * StatsManagerService ("statsmanager", StatsD module) on a device whose statsd is not running: it keeps the pullers the
 * services register (REGISTER_STATS_PULL_ATOM) to hand them to statsd once it is up, which never happens here, so
 * nothing is ever pulled. Its other calls need statsd itself (configurations, data): not built.
 */
final class Stats extends android.os.IStatsManagerService.Stub {
    /** (uid, atom) -> callback, as StatsManagerService.mPullers */
    final java.util.Map<Long, android.os.IPullAtomCallback> pullers = new java.util.HashMap<>();
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    static void enforce() {
        if (Am.checkComponentPermission(android.Manifest.permission.REGISTER_STATS_PULL_ATOM, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("Need REGISTER_STATS_PULL_ATOM permission.");
    }
    static long key(int atom) { return ((long) Binder.getCallingUid() << 32) | (atom & 0xffffffffL); }
    @Override public void registerPullAtomCallback(int atom, long coolDown, long timeout, int[] additive, android.os.IPullAtomCallback cb) {
        enforce();
        if (cb == null) { D.log("broker: stats: Puller callback is null for atom " + atom); return; }
        synchronized (pullers) { pullers.put(key(atom), cb); }   // statsd is not up: kept
    }
    @Override public void unregisterPullAtomCallback(int atom) {
        enforce();
        synchronized (pullers) { pullers.remove(key(atom)); }
    }
}
