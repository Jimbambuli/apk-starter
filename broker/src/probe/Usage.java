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
 *  app usage observers and limits (AppTimeLimitController, below);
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
    /** UsageStatsService.queryEventsWithFilter: as queryEvents (no events are kept) after its checks */
    public android.app.usage.UsageEvents queryEventsWithFilter(android.app.usage.UsageEventsQuery q, String pkg) {
        java.util.Objects.requireNonNull(q); java.util.Objects.requireNonNull(pkg);
        if (!access(pkg)) return null;
        int user = q.getUserId() == android.os.UserHandle.USER_NULL ? android.os.UserHandle.getCallingUserId() : q.getUserId();
        if (user != android.os.UserHandle.getCallingUserId() && Am.checkComponentPermission(android.Manifest.permission.INTERACT_ACROSS_USERS_FULL,
                android.os.Binder.getCallingPid(), android.os.Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("No permission to query usage stats for user " + user);
        return null;
    }
    @Override public boolean isAppStandbyEnabled() { return false; }
    @Override public boolean isAppInactive(String pkg, int user, String caller) { return false; }
    @Override public void reportChooserSelection(String pkg, int user, String type, String[] annotations, String action) {}
    @Override public int getAppStandbyBucket(String pkg, String caller, int user) { return UsageStatsManager.STANDBY_BUCKET_ACTIVE; }
    @Override public void reportUserInteraction(String pkg, int user) {}
    @Override public void reportUserInteractionWithBundle(String pkg, int user, android.os.PersistableBundle b) {}
    // ---- app usage observers and limits: AOSP's AppTimeLimitController (services.jar) unchanged, fed with the
    // foreground time of packages as UsageStatsService does (UsageLog.event: an activity resumed/paused), its callbacks
    // send the PendingIntent with the extras of UsageStatsService (EXTRA_OBSERVER_ID, EXTRA_TIME_LIMIT, EXTRA_TIME_USED)
    static volatile com.android.server.usage.AppTimeLimitController limits;
    static com.android.server.usage.AppTimeLimitController limits() {
        if (limits == null) synchronized (Usage.class) {
            if (limits == null) {
                android.os.HandlerThread t = new android.os.HandlerThread("usage limits");
                t.start();
                limits = new com.android.server.usage.AppTimeLimitController(Broker.context, new com.android.server.usage.AppTimeLimitController.TimeLimitCallbackListener() {
                    @Override public void onLimitReached(int id, int user, long limit, long used, android.app.PendingIntent pi) {
                        if (pi == null) return;
                        android.content.Intent i = new android.content.Intent();
                        i.putExtra(UsageStatsManager.EXTRA_OBSERVER_ID, id);
                        i.putExtra(UsageStatsManager.EXTRA_TIME_LIMIT, limit);
                        i.putExtra(UsageStatsManager.EXTRA_TIME_USED, used);
                        try { pi.send(Broker.context, 0, i); } catch (android.app.PendingIntent.CanceledException e) { D.log("broker: usage limit: " + e); }
                    }
                    @Override public void onSessionEnd(int id, int user, long used, android.app.PendingIntent pi) {
                        if (pi == null) return;
                        android.content.Intent i = new android.content.Intent();
                        i.putExtra(UsageStatsManager.EXTRA_OBSERVER_ID, id);
                        i.putExtra(UsageStatsManager.EXTRA_TIME_USED, used);
                        try { pi.send(Broker.context, 0, i); } catch (android.app.PendingIntent.CanceledException e) { D.log("broker: usage session: " + e); }
                    }
                }, t.getLooper());
            }
        }
        return limits;
    }
    /** UsageLog.event: a package's activity came to the foreground or left it */
    static void used(String pkg, boolean start) {
        com.android.server.usage.AppTimeLimitController l = limits;
        if (l == null) return;   // nobody observes yet
        try { if (start) l.noteUsageStart(pkg, 0); else l.noteUsageStop(pkg, 0); }
        catch (IllegalArgumentException e) { D.log("broker: usage " + (start ? "start" : "stop") + " " + pkg + ": " + e.getMessage()); }
    }
    static boolean holds(String p) {
        return Am.checkComponentPermission(p, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) == PackageManager.PERMISSION_GRANTED;
    }
    static void observer() { if (!holds(android.Manifest.permission.OBSERVE_APP_USAGE)) throw new SecurityException("Caller doesn't have OBSERVE_APP_USAGE permission"); }
    /** no supervision app here: SUSPEND_APPS and OBSERVE_APP_USAGE */
    static void limiter() {
        if (!holds(android.Manifest.permission.SUSPEND_APPS) || !holds(android.Manifest.permission.OBSERVE_APP_USAGE))
            throw new SecurityException("Caller must be the active supervision app or it must have both SUSPEND_APPS and OBSERVE_APP_USAGE permissions");
    }
    @Override public void registerAppUsageObserver(int id, String[] pkgs, long limit, android.app.PendingIntent pi, String caller) {
        observer();
        if (pkgs == null || pkgs.length == 0) throw new IllegalArgumentException("Must specify at least one package");
        if (pi == null) throw new NullPointerException("callbackIntent can't be null");
        int uid = Binder.getCallingUid(); long t = Binder.clearCallingIdentity();
        try { limits().addAppUsageObserver(uid, id, pkgs, limit, pi, 0); } finally { Binder.restoreCallingIdentity(t); }
    }
    @Override public void unregisterAppUsageObserver(int id, String caller) {
        observer();
        int uid = Binder.getCallingUid(); long t = Binder.clearCallingIdentity();
        try { limits().removeAppUsageObserver(uid, id, 0); } finally { Binder.restoreCallingIdentity(t); }
    }
    @Override public void registerUsageSessionObserver(int id, String[] observed, long limit, long threshold, android.app.PendingIntent reached,
            android.app.PendingIntent ended, String caller) {
        observer();
        if (observed == null || observed.length == 0) throw new IllegalArgumentException("Must specify at least one observed entity");
        if (reached == null) throw new NullPointerException("limitReachedCallbackIntent can't be null");
        int uid = Binder.getCallingUid(); long t = Binder.clearCallingIdentity();
        try { limits().addUsageSessionObserver(uid, id, observed, limit, threshold, reached, ended, 0); } finally { Binder.restoreCallingIdentity(t); }
    }
    @Override public void unregisterUsageSessionObserver(int id, String caller) {
        observer();
        int uid = Binder.getCallingUid(); long t = Binder.clearCallingIdentity();
        try { limits().removeUsageSessionObserver(uid, id, 0); } finally { Binder.restoreCallingIdentity(t); }
    }
    @Override public void registerAppUsageLimitObserver(int id, String[] pkgs, long limit, long used, android.app.PendingIntent pi, String caller) {
        limiter();
        if (pkgs == null || pkgs.length == 0) throw new IllegalArgumentException("Must specify at least one package");
        if (pi == null && used < limit) throw new NullPointerException("callbackIntent can't be null");
        int uid = Binder.getCallingUid(); long t = Binder.clearCallingIdentity();
        try { limits().addAppUsageLimitObserver(uid, id, pkgs, limit, used, pi, 0); } finally { Binder.restoreCallingIdentity(t); }
    }
    @Override public void unregisterAppUsageLimitObserver(int id, String caller) {
        limiter();
        int uid = Binder.getCallingUid(); long t = Binder.clearCallingIdentity();
        try { limits().removeAppUsageLimitObserver(uid, id, 0); } finally { Binder.restoreCallingIdentity(t); }
    }
}
