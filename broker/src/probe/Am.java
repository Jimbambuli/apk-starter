package probe;

import android.app.ActivityManager;
import android.app.IApplicationThread;
import android.app.servertransaction.ClientTransaction;
import android.app.servertransaction.LaunchActivityItem;
import android.app.servertransaction.ResumeActivityItem;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfoList;
import android.content.pm.ResolveInfo;
import android.content.res.CompatibilityInfo;
import android.content.res.Configuration;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import java.io.File;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ActivityManager ("activity"), ActivityTaskManager ("activity_task") and the activity client controller, minimal:
 * startActivity resolves through Pm, starts a new app process (one sandbox per app, no zygote) running the unchanged
 * ActivityThread.main; attachApplication identifies it by caller pid/uid + start sequence (as ActivityManagerService)
 * and sends bindApplication + a ClientTransaction (LaunchActivityItem, ResumeActivityItem). No window: step 3.
 */
final class Am {
    static final class Start {
        long seq, t0; int callingUid; Pm.Pkg pkg; ActivityInfo ai; Intent intent; String callingPackage;
    }
    static final AtomicLong SEQ = new AtomicLong(1);
    static final Map<Long, Start> PENDING = new ConcurrentHashMap<>();
    static final Map<IBinder, Start> TOKENS = new ConcurrentHashMap<>();
    /** Running app processes by process name (ProcessList: one process per name and uid; activities reuse it). */
    static final Map<String, IApplicationThread> PROCS = new ConcurrentHashMap<>();
    static Pm pm;
    static boolean useAms = true;
    static SettingsStore settings;
    static final Acc ACC = new Acc();
    static java.io.FileDescriptor sharedMemoryFd;

    /** As ActivityManagerService at start: ApplicationSharedMemory with the system features cache, read-only fd for apps. */
    static void initSharedMemory() throws java.io.IOException {
        com.android.internal.os.ApplicationSharedMemory shm = com.android.internal.os.ApplicationSharedMemory.create();
        com.android.internal.os.ApplicationSharedMemory.setInstance(shm);
        android.content.pm.SystemFeaturesCache c = new android.content.pm.SystemFeaturesCache(new android.util.ArrayMap<>()); // no features
        android.content.pm.SystemFeaturesCache.setInstance(c);
        shm.writeSystemFeaturesCache(c.getSdkFeatureVersions());
        sharedMemoryFd = shm.getReadOnlyFileDescriptor();
    }

    static int checkComponentPermission(String p, int pid, int uid, int deviceId, int owningUid, boolean exported) {
        if (useAms) return com.android.server.am.ActivityManagerService.checkComponentPermission(p, pid, uid, deviceId, owningUid, exported);
        return ActivityManager.checkComponentPermission(p, uid, deviceId, owningUid, exported);
    }

    static Configuration config() {
        Configuration c = new Configuration();
        c.setToDefaults();
        c.densityDpi = 320; c.screenWidthDp = c.smallestScreenWidthDp = 420; c.screenHeightDp = 760;
        c.orientation = Configuration.ORIENTATION_PORTRAIT; c.touchscreen = Configuration.TOUCHSCREEN_FINGER;
        c.screenLayout = Configuration.SCREENLAYOUT_SIZE_NORMAL | Configuration.SCREENLAYOUT_LONG_YES | Configuration.SCREENLAYOUT_LAYOUTDIR_LTR;
        c.uiMode = Configuration.UI_MODE_TYPE_NORMAL | Configuration.UI_MODE_NIGHT_NO;
        c.setLocales(android.os.LocaleList.forLanguageTags("en-US"));
        android.graphics.Rect b = new android.graphics.Rect(0, 0, 840, 1520);
        c.windowConfiguration.setBounds(b); c.windowConfiguration.setAppBounds(b); c.windowConfiguration.setMaxBounds(b);
        return c;
    }

    /** As CoreSettingsObserver: per-device bundles keyed by device id (deviceAwareSettingsOverride); no settings set. */
    static Bundle coreSettings() {
        Bundle b = new Bundle();
        b.putBundle(String.valueOf(android.content.Context.DEVICE_ID_DEFAULT), new Bundle());
        return b;
    }

    static final class Ams extends android.app.IActivityManager.Stub {
        Ams() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public int checkPermission(String p, int pid, int uid) { return checkPermissionForDevice(p, pid, uid, 0); }
        public int checkPermissionForDevice(String p, int pid, int uid, int deviceId) {
            Broker.who("activity.checkPermissionForDevice");
            if (p == null) return PackageManager.PERMISSION_DENIED; // as ActivityManagerService.checkPermissionForDevice
            return checkComponentPermission(p, pid, uid, deviceId, -1, true);
        }
        /** As ActivityManagerService.attachApplication: caller identity, then clearCallingIdentity for the work. */
        public void attachApplication(IApplicationThread thread, long seq) throws RemoteException {
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            long id = Binder.clearCallingIdentity();
            try {
                Start s = PENDING.get(seq);
                D.log("broker: attachApplication seq " + seq + " from pid " + pid + " uid " + uid + " (cleared: uid "
                        + Binder.getCallingUid() + " pid " + Binder.getCallingPid() + ")");
                if (s == null || s.pkg.uid != uid) throw new SecurityException("attachApplication: no start " + seq + " for uid " + uid);
                PENDING.remove(seq);
                D.log("broker: process " + s.pkg.name + " attached " + D.ms(s.t0) + " ms after startActivity");
                Configuration cfg = config();
                thread.bindApplication(s.pkg.name, pm.getApplicationInfo(s.pkg.name, PackageManager.GET_SHARED_LIBRARY_FILES, 0),
                        null, null, false, ProviderInfoList.fromList(new ArrayList<>()), null, null, null, null, null,
                        0, false, false, false, false, cfg, CompatibilityInfo.DEFAULT_COMPATIBILITY_INFO, null, coreSettings(),
                        Build.UNKNOWN, null, null, new long[0], new long[0], false, null, sharedMemoryFd,
                        SystemClock.elapsedRealtime(), SystemClock.uptimeMillis());
                PROCS.put(procName(s.ai), thread);
                launch(thread, s);
            } finally {
                Binder.restoreCallingIdentity(id);
            }
        }
        /** System providers: settings (SettingsStore). Others (media ...): null, as AMS answers for an unknown authority. */
        public android.app.ContentProviderHolder getContentProvider(IApplicationThread caller, String pkg, String name, int userId, boolean stable) {
            String auth = name.substring(name.indexOf('@') + 1);   // "USER@authority" form
            if (auth.equals(SettingsStore.AUTH) && settings != null) { Broker.who("activity.getContentProvider settings"); return settings.holder(); }
            if (Broker.SEEN.add("provider/" + name)) D.log("broker: no content provider " + name + " (uid " + Binder.getCallingUid() + ")");
            return null;
        }
        public void finishAttachApplication(long seq, long ts) { Broker.who("activity.finishAttachApplication"); }
        /** Crash/WTF reports of app processes (AMS: dropbox + dialog): logged with the caller identity. */
        public void handleApplicationCrash(IBinder app, android.app.ApplicationErrorReport.ParcelableCrashInfo c) {
            D.log("broker: CRASH reported by uid " + Binder.getCallingUid() + " pid " + Binder.getCallingPid() + ": "
                    + c.exceptionClassName + ": " + c.exceptionMessage + " at " + c.throwClassName + "." + c.throwMethodName + ":" + c.throwLineNumber);
        }
        public boolean handleApplicationWtf(IBinder app, String tag, boolean system, android.app.ApplicationErrorReport.ParcelableCrashInfo c, int pid) {
            Broker.who("activity.handleApplicationWtf");
            return false; // not fatal, as AMS for non-system callers without the wtf setting
        }
    }

    /** Process name of a component (android:process, default the package name, as ProcessList). */
    static String procName(ActivityInfo ai) { return ai.processName != null ? ai.processName : ai.packageName; }

    /** LaunchActivityItem + ResumeActivityItem for a new activity record in a running process. */
    static void launch(IApplicationThread thread, Start s) throws RemoteException {
        IBinder token = new Binder();
        TOKENS.put(token, s);
        ClientTransaction t = new ClientTransaction(thread);
        t.addTransactionItem(new LaunchActivityItem(token, s.intent, 0, s.ai, config(), new Configuration(), 0, s.callingPackage,
                null, ActivityManager.PROCESS_STATE_TOP, null, null, null, null, null, true, null, new Binder(), ACC,
                new Binder(), false, null, new Binder(), new android.window.ActivityWindowInfo(), 0));
        t.addTransactionItem(new ResumeActivityItem(token, true, false));
        thread.scheduleTransaction(t);
    }

    static final class Atm extends android.app.IActivityTaskManager.Stub {
        Atm() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public android.app.IActivityClientController getActivityClientController() { return ACC; }
        public int startActivity(IApplicationThread caller, String callingPackage, String featureId, Intent intent,
                String resolvedType, IBinder resultTo, String resultWho, int requestCode, int flags,
                android.app.ProfilerInfo profilerInfo, Bundle options) {
            long t0 = System.nanoTime();
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            Broker.who("activity_task.startActivity");
            long id = Binder.clearCallingIdentity();
            try {
                ResolveInfo ri = pm.resolveIntent(intent, resolvedType, PackageManager.MATCH_DEFAULT_ONLY, 0);
                if (ri == null && intent.getComponent() != null) ri = pm.resolveIntent(intent, resolvedType, 0, 0);
                if (ri == null) return ActivityManager.START_INTENT_NOT_RESOLVED;
                ActivityInfo ai = ri.activityInfo;
                // ActivityTaskSupervisor.checkStartAnyActivityPermission: exported + android:permission of the activity
                if (checkComponentPermission(ai.permission, pid, uid, 0, ai.applicationInfo.uid, ai.exported) != PackageManager.PERMISSION_GRANTED) {
                    D.log("broker: startActivity " + ai.name + " denied for uid " + uid);
                    return ActivityManager.START_PERMISSION_DENIED;
                }
                Start s = new Start();
                s.seq = SEQ.getAndIncrement(); s.t0 = t0; s.pkg = pm.byName.get(ai.packageName); s.ai = ai;
                s.intent = new Intent(intent).setComponent(new ComponentName(ai.packageName, ai.name));
                s.callingPackage = callingPackage; s.callingUid = uid;
                IApplicationThread running = PROCS.get(procName(ai));
                if (running != null) {
                    try {
                        launch(running, s);
                        D.log("broker: startActivity " + s.intent.getComponent().flattenToShortString() + " from uid " + uid + " pid " + pid
                                + " -> running process " + ai.processName + " (" + D.ms(t0) + " ms)");
                        return ActivityManager.START_SUCCESS;
                    } catch (RemoteException e) { PROCS.remove(procName(ai)); }   // process gone: start a new one
                }
                PENDING.put(s.seq, s);
                startProcess(s);
                D.log("broker: startActivity " + s.intent.getComponent().flattenToShortString() + " from uid " + uid + " pid " + pid
                        + " -> process seq " + s.seq + " (" + D.ms(t0) + " ms)");
                return ActivityManager.START_SUCCESS;
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            } finally {
                Binder.restoreCallingIdentity(id);
            }
        }
    }

    /** New app process: own sandbox with the app's uid, its socket and data dir (broker/box.sh app). */
    static void startProcess(Start s) throws java.io.IOException {
        String run = System.getenv("WEGC_RUN");
        ProcessBuilder pb = new ProcessBuilder("/bin/bash", System.getenv("WEGC_B") + "/box.sh", "app", s.pkg.name,
                String.valueOf(s.pkg.uid), String.valueOf(s.seq));
        pb.redirectErrorStream(true).redirectOutput(new File(run + "/apps/" + s.pkg.name + ".log"));
        pb.start();
    }

    static final class Acc extends android.app.IActivityClientController.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        void report(String what, IBinder token) {
            Start s = TOKENS.get(token);
            D.log("broker: " + what + " " + (s == null ? "?" : s.ai.name + " " + D.ms(s.t0) + " ms after startActivity")
                    + " from uid " + Binder.getCallingUid() + " pid " + Binder.getCallingPid());
        }
        public void activityIdle(IBinder token, Configuration c, boolean stop) { report("activityIdle", token); }
        public void activityResumed(IBinder token, boolean splash) { report("activityResumed", token); }
        public void activityTopResumedStateLost(IBinder token) { report("activityTopResumedStateLost", token); }
        public void activityPaused(IBinder token) { report("activityPaused", token); }
        public void activityStopped(IBinder token, Bundle b, android.os.PersistableBundle p, android.app.HandoffActivityData h, CharSequence d) { report("activityStopped", token); }
        public void reportSizeConfigurations(IBinder token, android.window.SizeConfigurationBuckets b) {}
        public boolean willActivityBeVisible(IBinder token) { return true; }
        // one task per started activity, all on display 0 (window placement: step 3 / the desktop)
        public boolean isTopOfTask(IBinder token) { return true; }
        public int getDisplayId(IBinder token) { return android.view.Display.DEFAULT_DISPLAY; }
        public int getTaskForActivity(IBinder token, boolean onlyRoot) { Start s = TOKENS.get(token); return s == null ? -1 : (int) s.seq; }
        public String getCallingPackage(IBinder token) { Start s = TOKENS.get(token); return s == null ? null : s.callingPackage; }
        public int getLaunchedFromUid(IBinder token) { Start s = TOKENS.get(token); return s == null ? -1 : s.callingUid; }
        public void setTaskDescription(IBinder token, android.app.ActivityManager.TaskDescription td) {}
    }
}
