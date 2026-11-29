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
        long seq, t0; int callingUid, pid; Pm.Pkg pkg; ActivityInfo ai; Intent intent; String callingPackage;
        String proc;   // process name (of the activity, or of the provider a process is started for: ai == null)
    }
    /** Published content providers by authority (ActivityManagerService: ProviderMap of ContentProviderRecords). */
    static final Map<String, android.app.ContentProviderHolder> PUBLISHED = new ConcurrentHashMap<>();
    static final java.util.Set<String> STARTING = ConcurrentHashMap.newKeySet();   // processes started, not yet attached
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
                if (s == null || s.pkg.uid != uid || s.pid != pid) throw new SecurityException("attachApplication: no start " + seq + " for uid " + uid + " pid " + pid);
                PENDING.remove(seq);
                D.log("broker: process " + s.pkg.name + " attached " + D.ms(s.t0) + " ms after startActivity");
                Configuration cfg = config();
                // as AMS.attachApplicationLocked: the providers of this process are installed by bindApplication
                java.util.List<android.content.pm.ProviderInfo> providers = pm.providersFor(s.pkg, s.proc);
                thread.bindApplication(s.proc, pm.getApplicationInfo(s.pkg.name, PackageManager.GET_SHARED_LIBRARY_FILES, 0),
                        null, null, false, ProviderInfoList.fromList(providers), null, null, null, null, null,
                        0, false, false, false, false, cfg, CompatibilityInfo.DEFAULT_COMPATIBILITY_INFO, null, coreSettings(),
                        Build.UNKNOWN, null, null, new long[0], new long[0], false, null, sharedMemoryFd,
                        SystemClock.elapsedRealtime(), SystemClock.uptimeMillis());
                PROCS.put(s.proc, thread); STARTING.remove(s.proc);
                if (s.ai != null) launch(thread, s);
            } finally {
                Binder.restoreCallingIdentity(id);
            }
        }
        /**
         * As ContentProviderHelper.getContentProviderImpl: settings (SettingsStore, in the broker); providers of installed
         * apps: permission check (checkContentProviderPermission), the published provider, or its process is started and
         * the caller waits for publishContentProviders (CONTENT_PROVIDER_WAIT_TIMEOUT 20 s). Unknown authority: null.
         */
        public android.app.ContentProviderHolder getContentProvider(IApplicationThread caller, String pkg, String name, int userId, boolean stable) {
            String auth = name.substring(name.indexOf('@') + 1);   // "USER@authority" form
            if (auth.equals(SettingsStore.AUTH) && settings != null) { Broker.who("activity.getContentProvider settings"); return settings.holder(); }
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            long id = Binder.clearCallingIdentity();
            try {
                android.content.pm.ProviderInfo pi = pm.resolveContentProvider(auth, PackageManager.GET_URI_PERMISSION_PATTERNS, userId);
                if (pi == null) {
                    if (Broker.SEEN.add("provider/" + name)) D.log("broker: no content provider " + name + " (uid " + uid + ")");
                    return null;
                }
                int owner = pi.applicationInfo.uid;
                if (checkComponentPermission(pi.readPermission, pid, uid, 0, owner, pi.exported) != PackageManager.PERMISSION_GRANTED
                        && checkComponentPermission(pi.writePermission, pid, uid, 0, owner, pi.exported) != PackageManager.PERMISSION_GRANTED) {
                    String who = " from " + pkg + " (pid=" + pid + ", uid=" + uid + ")";
                    throw new SecurityException("Permission Denial: opening provider " + pi.name + who
                            + (pi.exported ? " requires " + pi.readPermission + " or " + pi.writePermission : " that is not exported from UID " + owner));
                }
                android.app.ContentProviderHolder h = published(pi);
                if (h == null) { D.log("broker: provider " + auth + " not published in time"); return null; }
                android.app.ContentProviderHolder r = new android.app.ContentProviderHolder(pi);
                r.provider = h.provider; r.connection = new Binder();
                D.log("broker: getContentProvider " + auth + " for uid " + uid + " -> " + pi.packageName);
                return r;
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            } finally {
                Binder.restoreCallingIdentity(id);
            }
        }
        /** The published holder of a provider: its process is started if needed, waiting up to CONTENT_PROVIDER_WAIT_TIMEOUT. */
        static android.app.ContentProviderHolder published(android.content.pm.ProviderInfo pi) throws java.io.IOException {
            String auth = pi.authority.split(";")[0];
            android.app.ContentProviderHolder h = PUBLISHED.get(auth);
            if (h != null) return h;
            String proc = pi.processName != null ? pi.processName : pi.packageName;
            synchronized (PROCS) {
                if (!PROCS.containsKey(proc) && !STARTING.contains(proc)) {
                    Start s = new Start();
                    s.seq = SEQ.getAndIncrement(); s.t0 = System.nanoTime(); s.pkg = pm.byName.get(pi.packageName); s.proc = proc;
                    PENDING.put(s.seq, s); STARTING.add(proc);
                    startProcess(s);
                    D.log("broker: provider " + auth + " -> process " + proc + " seq " + s.seq);
                }
            }
            long end = SystemClock.uptimeMillis() + 20000;
            synchronized (PUBLISHED) {
                while ((h = PUBLISHED.get(auth)) == null && SystemClock.uptimeMillis() < end)
                    try { PUBLISHED.wait(end - SystemClock.uptimeMillis()); } catch (InterruptedException e) { break; }
            }
            return h;
        }
        /** As ContentProviderHelper.getMimeTypeFilterAsync for callers without GET_ANY_PROVIDER_TYPE: getTypeAnonymous of the
         *  provider (the broker can call it); unknown authority or provider gone: empty result. */
        public void getMimeTypeFilterAsync(android.net.Uri uri, int userId, android.os.RemoteCallback cb) {
            Broker.who("activity.getMimeTypeFilterAsync");
            long id = Binder.clearCallingIdentity();
            try {
                String auth = uri.getAuthority();
                android.app.ContentProviderHolder h = null;
                if (SettingsStore.AUTH.equals(auth) && settings != null) h = settings.holder();
                else {
                    android.content.pm.ProviderInfo pi = auth == null ? null : pm.resolveContentProvider(auth, 0, userId);
                    if (pi != null) h = published(pi);
                }
                if (h == null) { cb.sendResult(Bundle.EMPTY); return; }
                h.provider.getTypeAnonymousAsync(uri, new android.os.RemoteCallback(cb::sendResult));   // the broker's own callback, as AOSP
            } catch (java.io.IOException | RemoteException e) {
                D.log("broker: getMimeTypeFilterAsync " + uri + ": " + e);
                cb.sendResult(Bundle.EMPTY);
            } finally {
                Binder.restoreCallingIdentity(id);
            }
        }
        /** As ContentProviderHelper.publishContentProviders: providers installed by an app process (bindApplication). */
        public void publishContentProviders(IApplicationThread caller, java.util.List<android.app.ContentProviderHolder> providers) {
            Broker.who("activity.publishContentProviders");
            if (providers == null) return;
            synchronized (PUBLISHED) {
                for (android.app.ContentProviderHolder h : providers) {
                    if (h == null || h.info == null || h.provider == null) continue;
                    for (String a : h.info.authority.split(";")) PUBLISHED.put(a, h);
                    D.log("broker: published provider " + h.info.authority + " (" + h.info.name + ") from uid " + Binder.getCallingUid());
                }
                PUBLISHED.notifyAll();
            }
        }
        // provider reference counts (process lifetime): the broker does not stop provider processes
        public boolean refContentProvider(IBinder connection, int stable, int unstable) { return true; }
        public void removeContentProvider(IBinder connection, boolean stable) {}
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
                s.callingPackage = callingPackage; s.callingUid = uid; s.proc = procName(ai);
                IApplicationThread running = PROCS.get(s.proc);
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

    /** Pids of app processes: each app has its own pid namespace (it does not see the host's processes) in which it is
     *  this process (unique, as Android pids are). Never the broker's own pid (checkComponentPermission: MY_PID). */
    static final java.util.concurrent.atomic.AtomicInteger NEXT_PID = new java.util.concurrent.atomic.AtomicInteger(4000);
    static int nextPid() {
        int p;
        while ((p = NEXT_PID.getAndIncrement()) == android.os.Process.myPid()) {}
        return p;
    }

    /** New app process: own sandbox with the app's uid, its socket and data dir, own pid namespace (broker/box.sh app). */
    static void startProcess(Start s) throws java.io.IOException {
        String run = System.getenv("WEGC_RUN");
        s.pid = nextPid();
        ProcessBuilder pb = new ProcessBuilder("/bin/bash", System.getenv("WEGC_B") + "/box.sh", "app", s.pkg.name,
                String.valueOf(s.pkg.uid), String.valueOf(s.seq), String.valueOf(s.pid));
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
        public void activityDestroyed(IBinder token) { report("activityDestroyed", token); }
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
        /** As ActivityRecord.finishIfPossible: the activity is destroyed (the client cycles through pause and stop).
         *  Results to the caller (startActivityForResult) and the task stack are not built. */
        public boolean finishActivity(IBinder token, int code, Intent data, int finishTask) {
            Start s = TOKENS.get(token);
            if (s == null) return false;
            IApplicationThread t = PROCS.get(s.proc);
            if (t == null) return false;
            report("finishActivity", token);
            TOKENS.remove(token);
            ClientTransaction ct = new ClientTransaction(t);
            ct.addTransactionItem(new android.app.servertransaction.DestroyActivityItem(token, true));
            try { t.scheduleTransaction(ct); } catch (RemoteException e) { return false; }
            return true;
        }
    }
}
