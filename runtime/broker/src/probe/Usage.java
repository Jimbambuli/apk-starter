package probe;

import android.app.AppOpsManager;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.pm.PackageManager;
import android.content.pm.ParceledListSlice;
import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** UsageStatsService ("usagestats"): one UsageStats per package over all its time (UsageLog), for callers with usage access;
 *  no events, every app is in the active bucket. */
final class Usage extends android.app.usage.IUsageStatsManager.Stub {
    Usage() { super(Broker.ENF); }
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    /** UsageStatsService.hasQueryPermission, StorageStatsService.checkStatsPermission: the app op, by default the permission decides. */
    static boolean access(String pkg) {
        int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
        if (uid == android.os.Process.SYSTEM_UID) return true;
        int mode = Broker.appOps.checkOperation(AppOpsManager.OP_GET_USAGE_STATS, uid, pkg);
        return mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_DEFAULT
                && Am.checkComponentPermission(android.Manifest.permission.PACKAGE_USAGE_STATS, pid, uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED;
    }
    @Override public ParceledListSlice queryUsageStats(int bucket, long begin, long end, String caller, int user) {
        if (!access(caller)) return null;
        List<UsageStats> l = new ArrayList<>();
        synchronized (UsageLog.class) {
            for (Map.Entry<String, long[]> e : UsageLog.all().entrySet()) {
                long[] u = e.getValue();
                if (u[1] < begin || u[0] > end) continue;
                UsageStats s = new UsageStats();
                s.mPackageName = e.getKey(); s.mBeginTimeStamp = u[0]; s.mEndTimeStamp = s.mLastTimeUsed = s.mLastTimeVisible = u[1];
                s.mTotalTimeInForeground = s.mTotalTimeVisible = u[2]; s.mLaunchCount = s.mAppLaunchCount = (int) u[3];
                l.add(s);
            }
        }
        return new ParceledListSlice<>(l);
    }
    @Override public ParceledListSlice queryConfigurationStats(int bucket, long begin, long end, String pkg) { return ParceledListSlice.emptyList(); }
    @Override public ParceledListSlice queryEventStats(int bucket, long begin, long end, String pkg) { return ParceledListSlice.emptyList(); }
    @Override public android.app.usage.UsageEvents queryEvents(long begin, long end, String pkg) { return null; }   // UsageStatsManager: empty events
    @Override public android.app.usage.UsageEvents queryEventsForPackage(long begin, long end, String pkg) { return null; }
    @Override public boolean isAppStandbyEnabled() { return false; }
    @Override public boolean isAppInactive(String pkg, int user, String caller) { return false; }
    @Override public void reportChooserSelection(String pkg, int user, String type, String[] annotations, String action) {}
    @Override public int getAppStandbyBucket(String pkg, String caller, int user) { return UsageStatsManager.STANDBY_BUCKET_ACTIVE; }
    @Override public void reportUserInteraction(String pkg, int user) {}
    @Override public void reportUserInteractionWithBundle(String pkg, int user, android.os.PersistableBundle b) {}
}
