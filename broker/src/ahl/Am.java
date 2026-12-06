package ahl;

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
 * startActivity resolves through Pm, starts a new app process (forked from the app's own zygote, ahl.Zygote) running the unchanged
 * ActivityThread.main; attachApplication identifies it by caller pid/uid + start sequence (as ActivityManagerService)
 * and sends bindApplication + a ClientTransaction (LaunchActivityItem, ResumeActivityItem). No window: step 3.
 */
final class Am {
    static final class Start {
        long seq, t0; int callingUid, pid; Pm.Pkg pkg; ActivityInfo ai; Intent intent; String callingPackage;
        int innerPid;   // its pid in the app's own pid namespace (the zygote's fork); pid: as this process sees it, from its attach on
        android.content.LocusId locusId;   // Activity.setLocusContext (ActivityRecord.mLocusId)
        String proc;   // process name (of the activity, or of the provider a process is started for: ai == null)
        int uid;       // the process' uid: the package's, or an isolated uid (Process.FIRST_ISOLATED_UID..)
        // isolated service process: the service's ApplicationInfo (caller's package for external services), the package
        // with the code, the process name for bindApplication (proc is then a unique key)
        android.content.pm.ApplicationInfo appInfo; String codePkg, procName, preload;   // preload: ZygotePreload class (useAppZygote)
        Instrument instrument; // bound with it (Instrument), or null
        Zygote.Z zygote;       // the app's zygote it is forked from (null: not asked yet)
        IBinder thread;        // the application thread of its process (an activity's too)
        long idleSince;        // without work since (Life), 0: has work
        boolean system, user;  // had work only for a binding of the system / of its own, for apps or for a provider (Life)
        volatile boolean killed;   // not wanted any more (Zygote.kill)
        Integer orientation;   // setRequestedOrientation; null: the manifest's (ActivityInfo.screenOrientation)
        Boolean occludes;      // ActivityRecord.mOccludesParent (occludes): null until asked, then the manifest's theme, then setTranslucent
        int[] size;            // logical size the desktop gave its toplevel last (Windows SIZE), maximized too
        IBinder resultTo; String resultWho; int requestCode = -1;   // startActivityForResult: where the result goes
        IBinder taskParent;   // activity of another process this one was started over in the same task (no NEW_TASK)
        Start below;          // activity it is over in its task
        String affinity;      // of its task
        final java.util.Set<IBinder> captureObservers = new java.util.HashSet<>();   // registerScreenCaptureObserver
        Caller caller;        // who started it, for Activity.getInitialCaller (ActivityCallerState)
        Bundle savedState; android.os.PersistableBundle persistentState;   // what it saved when it stopped last
        volatile boolean released;   // releaseActivityInstance destroyed its instance; launched anew when uncovered
        java.util.List<android.app.ResultInfo> pendingResults;   // results that came while released
        Boolean immersive;    // setImmersive; null: the manifest's (FLAG_IMMERSIVE)
        boolean handoff, handoffFullTask, dockBigOverlays;   // setHandoffEnabled, setShouldDockBigOverlays: only kept
        String wlHandle;      // xdg-foreign handle of this activity's toplevel (its window layer exports it)
        volatile boolean paused;   // activityPaused was the last word (not before its first resume)
        volatile boolean stopped;  // activityStopped since its last resume (ActivityRecord.State STOPPED)
        IBinder token;        // its activity token, once launched
        Intent taskIntent;    // the intent that started its task
        Tasks.Task task;      // its task (Tasks)
        volatile boolean finishing;   // finishIfPossible asked (Tasks.finish), it is going
        volatile boolean hidden;      // covered in its task: paused and stopped by the broker (Tasks.settle)
        boolean resumedBefore;
        long resumedAt;       // activityResumed (uptime ms), 0 while paused: "dumpsys activity top" takes the newest
        volatile boolean died; // its process ended (processDied): the record is gone, as ActivityRecord after appDied
        android.os.Debug.MemoryInfo lastMemInfo; long lastMemInfoTime;   // getProcessMemoryInfo's last sample (ProcessProfileRecord)
        /** Work for the process once attached (services, broadcasts), in order (attachApplicationLocked). */
        final java.util.List<ProcAction> onAttach = new java.util.ArrayList<>();
    }
    interface ProcAction { void run(IApplicationThread t) throws RemoteException; }
    /** Published content providers by authority (ActivityManagerService: ProviderMap of ContentProviderRecords). */
    static final Map<String, android.app.ContentProviderHolder> PUBLISHED = new ConcurrentHashMap<>();
    /** Who published them (application thread), and who uses them (ContentProviderConnection). */
    static final Map<String, IBinder> PUBLISHER = new ConcurrentHashMap<>();
    static final class ProviderUse extends Binder {
        final int pid; final String auth; int stable, unstable;
        ProviderUse(int pid, String auth, boolean stable) { this.pid = pid; this.auth = auth; if (stable) this.stable = 1; else unstable = 1; }
    }
    static final java.util.Set<ProviderUse> PROVIDER_USES = ConcurrentHashMap.newKeySet();
    static boolean hasActivity(Start s) { return TOKENS.values().stream().anyMatch(x -> x.thread == s.thread); }
    static boolean providerUsed(Start s, java.util.Set<Start> by) {
        return PROVIDER_USES.stream().anyMatch(u -> PUBLISHER.get(u.auth) == s.thread && by.stream().anyMatch(x -> x.pid == u.pid));
    }
    static final Map<String, Start> STARTING = new ConcurrentHashMap<>();   // processes started, not yet attached
    static final AtomicLong SEQ = new AtomicLong(1);
    static final Map<Long, Start> PENDING = new ConcurrentHashMap<>();
    static final Map<IBinder, Start> TOKENS = new ConcurrentHashMap<>();
    /** Running app processes by process name (ProcessList: one process per name and uid; activities reuse it). */
    static final Map<String, IApplicationThread> PROCS = new ConcurrentHashMap<>();
    static final Map<Integer, String> PROC_OF_PID = new ConcurrentHashMap<>();   // attached processes by pid
    static final Map<Integer, Start> ATTACHED = new ConcurrentHashMap<>();       // their start records (uid, process name)
    /** Crashes reported by app processes (handleApplicationCrash) by uid: the latest, for its desktop notification. */
    static final Map<Integer, android.app.ApplicationErrorReport.ParcelableCrashInfo> CRASHED = new ConcurrentHashMap<>();
    static Pm pm;
    static SettingsStore settings;
    static final Acc ACC = new Acc();
    static java.io.FileDescriptor sharedMemoryFd;
    /** Compat changes off for an app (bindApplication's disabled list): those PlatformCompat has off for its target SDK
     *  (Services.Compat), and for every app text toasts in the system (Toast.CHANGE_TEXT_TOASTS_IN_THE_SYSTEM), which
     *  need SystemUI, which the desktop does not have: apps show their toasts themselves (Toast.TN,
     *  ITransientNotification) in their own window, as before Android 11. */
    static long[] disabledCompatChanges(String pkg, int targetSdk) {
        return java.util.stream.LongStream.concat(java.util.stream.LongStream.of(147798919L),
                java.util.Arrays.stream(Services.Compat.disabled(pkg, targetSdk))).distinct().sorted().toArray();
    }

    /** As ActivityManagerService at start: ApplicationSharedMemory with the system features cache, read-only fd for apps. */
    static void initSharedMemory() throws java.io.IOException {
        com.android.internal.os.ApplicationSharedMemory shm = com.android.internal.os.ApplicationSharedMemory.create();
        com.android.internal.os.ApplicationSharedMemory.setInstance(shm);
        android.content.pm.SystemFeaturesCache c = new android.content.pm.SystemFeaturesCache(pm.systemFeatures());
        android.content.pm.SystemFeaturesCache.setInstance(c);
        shm.writeSystemFeaturesCache(c.getSdkFeatureVersions());
        sharedMemoryFd = shm.getReadOnlyFileDescriptor();
    }

    /** ActivityManagerService.checkComponentPermission without its denied permissions of a process (installd's
     *  --denied-permissions, only with instrumentation: none here), so that class and what it loads are not needed. */
    static int checkComponentPermission(String p, int pid, int uid, int deviceId, int owningUid, boolean exported) {
        if (pid == android.os.Process.myPid()) return PackageManager.PERMISSION_GRANTED;   // MY_PID
        return ActivityManager.checkComponentPermission(p, uid, deviceId, owningUid, exported);
    }

    /** The global configuration changed (the desktop's look, DesktopLook): every process gets it as ATMS.updateConfigurationLocked
     *  sends it (WindowProcessController.onConfigurationChanged: ConfigurationChangeItem); its window layer brings its
     *  activities along (ahl.WindowLayer.globalChanged: relaunch or onConfigurationChanged, as ensureActivityConfiguration). */
    static volatile int assetsSeq;   // Configuration.assetsSeq: 0 (undefined) until the overlays first change

    /** The framework's overlays changed (DesktopAccent): every running process gets its package's ApplicationInfo with the
     *  new overlay paths, as ProcessList.updateApplicationInfoLOSP sends it with updateFrameworkRes (scheduleApplicationInfoChanged). */
    static void applicationInfoChanged() {
        int n = 0;
        for (Start s : new ArrayList<>(ATTACHED.values())) {
            IApplicationThread t = PROCS.get(s.proc);
            if (t == null || s.pkg == null) continue;
            android.content.pm.ApplicationInfo ai = s.appInfo != null ? s.appInfo : pm.getApplicationInfo(s.pkg.name, PackageManager.GET_SHARED_LIBRARY_FILES, 0);
            if (s.appInfo != null) ai.overlayPaths = Pm.overlayPaths(pm.byName.get(ai.packageName));
            try { t.scheduleApplicationInfoChanged(ai); n++; } catch (RemoteException e) { }   // gone: its death is handled elsewhere
        }
        D.log("broker: application info with the overlays to " + n + " processes");
    }

    static void configurationChanged() { configurationChanged(false); }

    /** An app's own configuration changed (AhlPackageConfigs: its languages, its grammatical gender): its processes get
     *  theirs, as ATMS's PackageConfigurationUpdater.commit does (WindowProcessController.applyAppSpecificConfig). */
    static void packageConfigurationChanged(String pkg) {
        int n = 0;
        for (Start s : new ArrayList<>(ATTACHED.values())) {
            IApplicationThread t = PROCS.get(s.proc);
            if (t == null || s.pkg == null || !s.pkg.name.equals(pkg)) continue;
            ClientTransaction ct = new ClientTransaction(t);
            Configuration c = config(pkg);
            ct.addTransactionItem(new android.app.servertransaction.ConfigurationChangeItem(c, android.content.Context.DEVICE_ID_DEFAULT));
            try { t.scheduleTransaction(ct); n++; } catch (RemoteException e) { }   // gone: its death is handled elsewhere
        }
        D.log("broker: configuration of " + pkg + " to " + n + " processes");
    }
    /** the configuration of pkg's processes: the global one with the app's own (AhlPackageConfigs) */
    static Configuration config(String pkg) {
        Configuration c = config();
        com.android.server.wm.AhlPackageConfigs.apply(pkg, c);
        return c;
    }
    /** ... with assets: a new assets sequence first (ATMS.updateAssetConfiguration: CONFIG_ASSETS_PATHS). */
    static void configurationChanged(boolean assets) {
        if (assets) assetsSeq++;
        Configuration c = config();
        java.util.List<IApplicationThread> all;
        synchronized (PROCS) { all = new ArrayList<>(PROCS.values()); }
        Map<IApplicationThread, String> pkgs = new java.util.HashMap<>();
        for (Start s : ATTACHED.values()) { IApplicationThread t = s.pkg == null ? null : PROCS.get(s.proc); if (t != null) pkgs.put(t, s.pkg.name); }
        for (IApplicationThread t : all) {
            ClientTransaction ct = new ClientTransaction(t);
            Configuration pc = new Configuration(c);
            com.android.server.wm.AhlPackageConfigs.apply(pkgs.get(t), pc);
            ct.addTransactionItem(new android.app.servertransaction.ConfigurationChangeItem(pc, android.content.Context.DEVICE_ID_DEFAULT));
            try { t.scheduleTransaction(ct); } catch (RemoteException e) { }   // gone: its death is handled elsewhere
        }
        D.log("broker: configuration to " + all.size() + " processes: uiMode 0x" + Integer.toHexString(c.uiMode) + " fontScale " + c.fontScale);
        // AMS.updateGlobalConfigurationLocked: the change to registered receivers, a new locale list to all
        BroadcastQueue.system(new Intent(Intent.ACTION_CONFIGURATION_CHANGED).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY
                | Intent.FLAG_RECEIVER_REPLACE_PENDING | Intent.FLAG_RECEIVER_FOREGROUND | Intent.FLAG_RECEIVER_VISIBLE_TO_INSTANT_APPS), false, Integer.MAX_VALUE);
        localesChanged(c.getLocales());
    }

    /** The system locales as last told to apps (/data/system/locales: also across broker runs, as persist.sys.locale). */
    private static final java.nio.file.Path LOCALES = java.nio.file.Paths.get("/data/system/locales");
    /** ACTION_LOCALE_CHANGED when the system locales differ from those apps last heard of: changed while the broker runs
     *  (updatePersistentConfiguration), or the desktop's language changed since its last run (checked at its start). */
    static synchronized void localesChanged(android.os.LocaleList now) {
        String tags = now.toLanguageTags(), was = null;
        try {
            if (java.nio.file.Files.exists(LOCALES)) was = java.nio.file.Files.readString(LOCALES);
            if (tags.equals(was)) return;
            java.nio.file.Files.createDirectories(LOCALES.getParent());
            java.nio.file.Files.writeString(LOCALES, tags);
        } catch (java.io.IOException e) { D.log("broker: locales: " + e); }
        if (was == null) return;   // the first start: nothing changed
        D.log("broker: locales " + was + " -> " + tags);
        BroadcastQueue.system(new Intent(Intent.ACTION_LOCALE_CHANGED).addFlags(Intent.FLAG_RECEIVER_OFFLOAD_FOREGROUND
                | Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND | Intent.FLAG_RECEIVER_VISIBLE_TO_INSTANT_APPS), false, Integer.MAX_VALUE);
    }

    /** The process-global configuration (bindApplication, LaunchActivityItem): the display, as WMS has it. With a desktop
     *  that is the output the app's Wayland connection reports (WlFocus.display, read along by the proxy before the app
     *  attaches): density 160 * scale, as the window layer's display stand-in (ahl.A3.displayInfo); without one a
     *  phone-sized stand-in. */
    static Configuration config() {
        Configuration c = new Configuration();
        c.setToDefaults();
        int[] d = WlFocus.display;
        int pw = 840, ph = 1520, dpi = 320;
        if (d != null) { pw = d[0]; ph = d[1]; dpi = WlFocus.outputScale > 0 ? Math.round(160 * WlFocus.outputScale / 120f) : 160 * d[2]; }
        c.densityDpi = dpi; c.screenWidthDp = Math.round(pw * 160f / dpi); c.screenHeightDp = Math.round(ph * 160f / dpi);
        c.smallestScreenWidthDp = Math.min(c.screenWidthDp, c.screenHeightDp);
        c.orientation = pw > ph ? Configuration.ORIENTATION_LANDSCAPE : Configuration.ORIENTATION_PORTRAIT;
        c.touchscreen = Configuration.TOUCHSCREEN_FINGER;
        c.screenLayout = Configuration.reduceScreenLayout(Configuration.SCREENLAYOUT_SIZE_XLARGE | Configuration.SCREENLAYOUT_LONG_YES,
                Math.max(c.screenWidthDp, c.screenHeightDp), c.smallestScreenWidthDp) | Configuration.SCREENLAYOUT_LAYOUTDIR_LTR;
        c.uiMode = Configuration.UI_MODE_TYPE_NORMAL | (Services.UiMode.night() ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        c.fontScale = DesktopLook.fontScale();   // Settings.System.FONT_SCALE
        c.assetsSeq = assetsSeq;
        android.os.LocaleList set = systemLocales;
        c.setLocales(set != null ? set : desktopLocales());
        c.setGrammaticalGender(Configuration.GRAMMATICAL_GENDER_NOT_SPECIFIED);   // the system's (ATMS: mergedFinalSystemGrammaticalGender): none set
        android.graphics.Rect b = new android.graphics.Rect(0, 0, pw, ph);
        c.windowConfiguration.setBounds(b); c.windowConfiguration.setAppBounds(b); c.windowConfiguration.setMaxBounds(b);
        return c;
    }

    /** The system locales set through updatePersistentConfiguration (LocaleManager.setSystemLocales, the Settings' language
     *  list); null: the desktop's. Kept while the broker runs (Android keeps them in persist.sys.locale): the desktop's
     *  languages are the user's setting here, a test or a settings app changes them for this session only. */
    static volatile android.os.LocaleList systemLocales;
    /**
     * The desktop's languages as the system locale list (Android: persist.sys.locale / the Settings' language list): the
     * POSIX locale of messages (LC_ALL, LC_MESSAGES, LANG; de_CH.UTF-8 -> de-CH), preceded by GNU LANGUAGE's list
     * (de_CH:de:en) when one is set; C/POSIX or nothing: en-US.
     */
    static android.os.LocaleList desktopLocales() {
        String v = null;
        for (String n : new String[] {"LC_ALL", "LC_MESSAGES", "LANG"}) { String e = System.getenv(n); if (e != null && !e.isEmpty()) { v = e; break; } }
        java.util.List<String> tags = new java.util.ArrayList<>();
        String base = posixTag(v);
        String lang = System.getenv("LANGUAGE");
        if (base != null && lang != null) for (String l : lang.split(":")) { String t = posixTag(l); if (t != null && !tags.contains(t)) tags.add(t); }
        if (base != null && !tags.contains(base)) tags.add(base);
        if (tags.isEmpty()) tags.add("en-US");
        return android.os.LocaleList.forLanguageTags(String.join(",", tags));
    }
    static String posixTag(String v) {
        if (v == null) return null;
        v = v.replaceAll("[.@].*", "");
        if (v.isEmpty() || v.equals("C") || v.equals("POSIX")) return null;
        return v.replace('_', '-');
    }

    /** The override configuration of a new activity, as WMS gives an activity in a new freeform task: the task the app's
     *  window layer opens (ahl.WindowLayer.taskConfig of a new Task: AppConfig.size, else 480x640, at the scale the desktop
     *  will give the window). Resources are chosen with it before onCreate inflates the views. */
    static Configuration taskConfig(String pkg) { return taskConfig(AppConfig.size(pkg)); }
    static Configuration taskConfig(int[] size) {
        int s = WlFocus.scale120(); if (s <= 0) s = 120;
        int pw = Math.round((size != null ? size[0] : 480) * s / 120f), ph = Math.round((size != null ? size[1] : 640) * s / 120f), d = Math.round(160 * s / 120f);
        Configuration c = new Configuration();
        c.unset();
        android.graphics.Rect b = new android.graphics.Rect(0, 0, pw, ph);
        c.windowConfiguration.setBounds(b); c.windowConfiguration.setAppBounds(b); c.windowConfiguration.setMaxBounds(b);
        c.windowConfiguration.setWindowingMode(android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM);
        c.windowConfiguration.setRotation(android.view.Surface.ROTATION_0);
        c.densityDpi = d; c.screenWidthDp = Math.round(pw * 160f / d); c.screenHeightDp = Math.round(ph * 160f / d);
        c.smallestScreenWidthDp = Math.min(c.screenWidthDp, c.screenHeightDp);
        c.orientation = pw > ph ? Configuration.ORIENTATION_LANDSCAPE : Configuration.ORIENTATION_PORTRAIT;
        c.screenLayout = Configuration.reduceScreenLayout(Configuration.SCREENLAYOUT_SIZE_XLARGE | Configuration.SCREENLAYOUT_LONG_YES,
                Math.max(c.screenWidthDp, c.screenHeightDp), c.smallestScreenWidthDp) | Configuration.SCREENLAYOUT_LAYOUTDIR_LTR | Configuration.SCREENLAYOUT_ROUND_NO;
        return c;
    }

    /** The desktop's time zone as persist.sys.timezone (D.setSystemProperties at start); changed by TimeEvents. */
    static volatile String timeZone = D.desktopTimeZone();
    /** AMS UPDATE_TIME_ZONE: every process takes the new zone (its core settings first: D.app's time zone supplier reads
     *  "ahl_time_zone" there, the process' own persist.sys.timezone is the one of its start). */
    static void timeZoneChanged() {
        android.os.SystemProperties.set("persist.sys.timezone", timeZone);
        java.util.TimeZone.setDefault(null);
        for (Start s : new ArrayList<>(ATTACHED.values())) {
            IApplicationThread t = s.pkg == null ? null : PROCS.get(s.proc);
            if (t == null) continue;
            try { t.setCoreSettings(coreSettings(s.pkg.name)); t.updateTimeZone(); } catch (RemoteException e) { }   // gone: its death is handled elsewhere
        }
    }

    /** As CoreSettingsObserver: per-device bundles keyed by device id (deviceAwareSettingsOverride); only settings of ours. */
    static Bundle coreSettings(String pkg) {
        Bundle b = new Bundle(), d = new Bundle();
        int[] size = AppConfig.size(pkg);   // for its window layer: the size of a new task, the mouse as a touchscreen
        if (size != null) { d.putInt("ahl_task_w", size[0]); d.putInt("ahl_task_h", size[1]); }
        if (AppConfig.get(pkg, "mouse") != null) d.putInt("ahl_mouse_touch", 1);
        String bar = AppConfig.get(pkg, "bar");   // its window bar (A3): 1 our header with Back, 2 the desktop's frame only, 3 + navigation bar
        d.putInt("ahl_bar", bar == null || bar.equals("back") ? 1 : bar.equals("system") ? 2 : 3);   // none chosen: with Back, as 0.9.5
        String buttons = DesktopLook.buttonLayout();   // the order of our header's window buttons (9d)
        if (buttons != null) d.putString("ahl_button_layout", buttons);
        HeaderLook.put(d);   // "with Back" in the desktop's style (W2b); nothing given: WMShell's header
        d.putString("ahl_time_zone", timeZone);   // the desktop's, also after a change (D.app)
        b.putBundle(String.valueOf(android.content.Context.DEVICE_ID_DEFAULT), d);
        return b;
    }

    static final class Ams extends android.app.IActivityManager.Stub {
        Ams() { super(Broker.ENF); }
        /** ATMS.getConfiguration: the global configuration (the desktop's locales and display, config()) */
        public Configuration getConfiguration() { return config(); }
        /** AMS.updatePersistentConfiguration(WithAttribution): CHANGE_CONFIGURATION and WRITE_SETTINGS; ATMS.updateConfigurationLocked
         *  with persistent: of what is persistent the locales (the system's languages, systemLocales), the change then to every
         *  process as any global one (configurationChanged). Font scale and the rest follow the desktop (DesktopLook). */
        public void updatePersistentConfiguration(Configuration values) { updatePersistentConfigurationWithAttribution(values, null, null); }
        public void updatePersistentConfigurationWithAttribution(Configuration values, String callingPackage, String tag) {
            for (String perm : new String[] {android.Manifest.permission.CHANGE_CONFIGURATION, android.Manifest.permission.WRITE_SETTINGS})
                if (checkComponentPermission(perm, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                    throw new SecurityException("Permission Denial: updatePersistentConfiguration() from pid=" + Binder.getCallingPid()
                            + ", uid=" + Binder.getCallingUid() + " requires " + perm);
            if (values == null) throw new NullPointerException("Configuration must not be null");
            android.os.LocaleList l = values.getLocales();
            if (l.isEmpty() || l.equals(config().getLocales())) return;
            systemLocales = l;
            D.log("broker: system locales " + l.toLanguageTags() + " (updatePersistentConfiguration)");
            configurationChanged();
        }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public int checkPermission(String p, int pid, int uid) { return checkPermissionForDevice(p, pid, uid, 0); }
        /** dumpsys activity top (ActivityTaskManagerService.dumpActivity): the resumed activity's own dump from its
         *  process (IApplicationThread.dumpActivity: Activity.dump, its view hierarchy), with the header lines of AMS. */
        @Override protected void dump(java.io.FileDescriptor fd, java.io.PrintWriter pw, String[] args) {
            Windows.enforceDump();
            if (args.length == 0 || !args[0].equals("top")) { pw.println("ACTIVITY MANAGER (here only: dumpsys activity top)"); return; }
            IBinder top = null; Start s = null;
            for (Map.Entry<IBinder, Start> e : TOKENS.entrySet())
                if (e.getValue().resumedAt > 0 && (s == null || e.getValue().resumedAt > s.resumedAt)) { top = e.getKey(); s = e.getValue(); }
            if (s == null) { pw.println("no resumed activity"); return; }
            pw.println("TASK " + s.pkg.name + " id=" + s.seq + " userId=0");
            pw.println("  ACTIVITY " + s.ai.packageName + "/" + s.ai.name + " " + Integer.toHexString(System.identityHashCode(top)) + " pid=" + pid(s));
            pw.flush();
            IApplicationThread t = PROCS.get(s.proc);
            if (t == null) { pw.println("    (no process)"); return; }
            try (com.android.internal.os.TransferPipe tp = new com.android.internal.os.TransferPipe()) {
                t.dumpActivity(tp.getWriteFd(), top, "    ", java.util.Arrays.copyOfRange(args, 1, args.length));
                tp.go(fd, 10000);
            } catch (java.io.IOException | RemoteException e) { pw.println("    Failure while dumping the activity: " + e); }
        }
        /** no creator tokens here (intents nested in extras start with the rights of whoever starts them) */
        public IBinder refreshIntentCreatorToken(Intent intent) { return null; }
        /** UserController.handleIncomingUser with one user */
        public int handleIncomingUser(int pid, int uid, int userId, boolean allowAll, boolean requireFull, String name, String pkg) {
            return userId == android.os.UserHandle.USER_CURRENT || userId == android.os.UserHandle.USER_CURRENT_OR_SELF ? 0 : userId;
        }
        public int getCurrentUserId() { return 0; }   // one user
        /** UserController.registerUserSwitchObserver (INTERACT_ACROSS_USERS_FULL): with one user there is never a switch to tell
         *  the observers of, so none is kept */
        public void registerUserSwitchObserver(android.app.IUserSwitchObserver o, String name) {
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            if (checkComponentPermission(android.Manifest.permission.INTERACT_ACROSS_USERS_FULL, pid, uid, 0, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Permission Denial: registerUserSwitchObserver() from pid=" + pid + ", uid=" + uid + " requires "
                        + android.Manifest.permission.INTERACT_ACROSS_USERS_FULL);
        }
        public void unregisterUserSwitchObserver(android.app.IUserSwitchObserver o) { }
        /** AMS.getPackageProcessState (PACKAGE_USAGE_STATS): the lowest state of the package's processes; every running process
         *  is TOP here (UidObservers), PROCESS_STATE_NONEXISTENT without one */
        public int getPackageProcessState(String pkg, String callingPackage) {
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            if (checkComponentPermission(android.Manifest.permission.PACKAGE_USAGE_STATS, pid, uid, 0, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Permission Denial: getPackageProcessState() from pid=" + pid + ", uid=" + uid + " requires "
                        + android.Manifest.permission.PACKAGE_USAGE_STATS);
            for (Start s : ATTACHED.values()) if (s.pkg != null && s.pkg.name.equals(pkg)) return android.app.ActivityManager.PROCESS_STATE_TOP;
            return android.app.ActivityManager.PROCESS_STATE_NONEXISTENT;
        }
        /** UserController.setStopUserOnSwitch: kept; with one user there is never a switch it would act on */
        volatile int stopUserOnSwitch = android.app.ActivityManager.STOP_USER_ON_SWITCH_DEFAULT;
        public void setStopUserOnSwitch(int value) {
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            if (checkComponentPermission(android.Manifest.permission.MANAGE_USERS, pid, uid, 0, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    && checkComponentPermission(android.Manifest.permission.INTERACT_ACROSS_USERS, pid, uid, 0, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("You either need MANAGE_USERS or INTERACT_ACROSS_USERS permission to call setStopUserOnSwitch()");
            stopUserOnSwitch = value;
        }
        @Override public void onShellCommand(java.io.FileDescriptor in, java.io.FileDescriptor out, java.io.FileDescriptor err, String[] a,
                android.os.ShellCallback cb, android.os.ResultReceiver rr) {
            new AmShell(this).run(this, in, out, err, a, cb, rr);
        }
        /** ActivityManagerService.clearApplicationUserData: an app its own data (ActivityManager.clearApplicationUserData), others' with
         *  CLEAR_APP_USER_DATA. keepState (Uri grants, alarms, jobs, notifications stay) is for instant apps: not here. */
        public boolean clearApplicationUserData(String pkg, boolean keepState, android.content.pm.IPackageDataObserver observer, int userId) throws RemoteException {
            int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
            RuntimePermissions.user(handleIncomingUser(pid, uid, userId, false, true, "clearApplicationUserData", null));
            Pm.Pkg k = pkg == null ? null : pm.byName.get(pkg);
            if ((k == null || k.uid != uid) && checkComponentPermission(android.Manifest.permission.CLEAR_APP_USER_DATA, pid, uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("PID " + pid + " does not have permission " + android.Manifest.permission.CLEAR_APP_USER_DATA + " to clear data of package " + pkg);
            if (k == null) {   // AOSP: as if it had been cleared, the observer hears of it
                if (observer != null) observer.onRemoveCompleted(pkg, false);
                return false;
            }
            pm.installs.clearData(k, observer);
            return true;
        }
        /** Uri grants (UriGrants): what ContentProvider.enforceReadPermission asks after the provider's own permissions. */
        public int checkUriPermission(android.net.Uri uri, int pid, int uid, int mode, int userId, IBinder callerToken) {
            Broker.who("activity.checkUriPermission");
            return UriGrants.check(uri, uid, mode);
        }
        /** UriGrantsManagerService.checkContentUriPermissionFull: the uid's own access to the provider counts too. */
        public int checkContentUriPermissionFull(android.net.Uri uri, int pid, int uid, int mode, int userId) {
            if (uid < 0) return PackageManager.PERMISSION_DENIED;   // Process.INVALID_UID: no access, whatever the Uri
            int app = android.os.UserHandle.getAppId(uid);
            if (app == android.os.Process.ROOT_UID || app == android.os.Process.SYSTEM_UID) return PackageManager.PERMISSION_GRANTED;
            if (uri == null || !android.content.ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) || (mode & UriGrants.RW) == 0)
                throw new IllegalArgumentException("The supplied URI '" + uri + "' is not a content URI or the supplied mode flags '" + mode + "' are not access mode flags.");
            android.content.pm.ProviderInfo pi = pm.resolveContentProvider(uri.getAuthority(), 0, 0);
            if (pi == null) return PackageManager.PERMISSION_DENIED;
            return UriGrants.hasAccess(pi, uri, uid, mode) ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
        }
        /** Context.grantUriPermission: as an Intent with the Uri and the flags to targetPkg (AMS.grantUriPermission). */
        public void grantUriPermission(IApplicationThread caller, String targetPkg, android.net.Uri uri, int mode, int userId) {
            int uid = Binder.getCallingUid();
            if (android.os.Process.isIsolated(uid)) throw new SecurityException("Isolated process not allowed to call grantUriPermission");
            if (targetPkg == null) throw new IllegalArgumentException("null target");
            if (uri == null) throw new IllegalArgumentException("null uri");
            if ((mode & ~(UriGrants.RW | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)) != 0)
                throw new IllegalArgumentException("Invalid mode flags: 0x" + Integer.toHexString(mode));
            Pm.Pkg k = pm.byName.get(targetPkg);
            if (k == null) { D.log("broker: grantUriPermission: no package " + targetPkg); return; }
            Intent i = new Intent(); i.setData(uri); i.setFlags(mode);
            UriGrants.grantFromIntent(uid, i, k.uid, targetPkg);
        }
        /** Context.revokeUriPermission (UriGrantsManagerService.revokeUriPermission). */
        public void revokeUriPermission(IApplicationThread caller, String targetPkg, android.net.Uri uri, int mode, int userId) {
            int uid = Binder.getCallingUid();
            if (android.os.Process.isIsolated(uid)) throw new SecurityException("Isolated process not allowed to call revokeUriPermission");
            if (uri == null) throw new IllegalArgumentException("null uri");
            if ((mode & UriGrants.RW) == 0) return;
            UriGrants.revoke(uid, targetPkg, uri, mode);
        }
        /** ActivityManager.killBackgroundProcesses: KILL_BACKGROUND_PROCESSES; desktop apps are never cached in the background
         *  (getRunningAppProcesses: foreground), so there is none to end. */
        public void killBackgroundProcesses(String pkg, int userId) {
            int uid = Binder.getCallingUid();
            if (checkComponentPermission(android.Manifest.permission.KILL_BACKGROUND_PROCESSES, Binder.getCallingPid(), uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Permission Denial: killBackgroundProcesses() from pid=" + Binder.getCallingPid() + ", uid=" + uid
                        + " requires " + android.Manifest.permission.KILL_BACKGROUND_PROCESSES);
        }
        /** ActivityManager.getRunningServices: since O only the caller's own services (ActiveServices.getRunningServiceInfoLocked). */
        public java.util.List<ActivityManager.RunningServiceInfo> getServices(int max, int flags) {
            return ActiveServices.running(Binder.getCallingUid(), max);
        }
        /** BroadcastReceiver.peekService: the binder of a service already bound with that intent, else null. */
        public IBinder peekService(Intent service, String type, String pkg) {
            return ActiveServices.peek(service, type, Binder.getCallingUid(), Binder.getCallingPid());
        }
        /** Service.getForegroundServiceType. */
        public int getForegroundServiceType(android.content.ComponentName cn, IBinder token) {
            return token instanceof ActiveServices.Sr ? ((ActiveServices.Sr) token).fgsType : android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE;
        }
        /** The client intent of a binding by the system (Intent.EXTRA_CLIENT_INTENT); the system binds no services with one here. */
        public android.app.PendingIntent getRunningServiceControlPanel(android.content.ComponentName cn) { return null; }
        public int[] checkUriPermissions(java.util.List<android.net.Uri> uris, int pid, int uid, int mode, int userId, IBinder callerToken) {
            int[] r = new int[uris.size()];
            for (int i = 0; i < r.length; i++) r[i] = UriGrants.check(uris.get(i), uid, mode);
            return r;
        }
        public int checkPermissionForDevice(String p, int pid, int uid, int deviceId) {
            Broker.who("activity.checkPermissionForDevice");
            if (p == null) return PackageManager.PERMISSION_DENIED; // as ActivityManagerService.checkPermissionForDevice
            return checkComponentPermission(p, pid, uid, deviceId, -1, true);
        }
        public boolean startInstrumentation(android.content.ComponentName c, String profile, int flags, android.os.Bundle args, android.app.IInstrumentationWatcher w,
                android.app.IUiAutomationConnection ui, int user, String abi) { return Instrument.start(c, args != null ? args : new android.os.Bundle(), w, ui); }
        public void finishInstrumentation(IApplicationThread t, int code, android.os.Bundle results) { Instrument.finish(t, code, results); }
        public void addInstrumentationResults(IApplicationThread t, android.os.Bundle results) {}
        /** ActivityManagerService.killUid: for holders of KILL_UID (the role controller ends the old holder of a role whose
         *  permissions it revoked, Role.killAppAsUser): the processes of the uid end; the package is not stopped. */
        public void killUid(int appId, int userId, String reason) {
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            if (checkComponentPermission("android.permission.KILL_UID", pid, uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Permission Denial: killUid() from pid=" + pid + ", uid=" + uid + " requires android.permission.KILL_UID");
            long id = Binder.clearCallingIdentity();
            try { Pm.Pkg k = pm.byUid.get(appId); if (k != null) forceStop(k.name, "killUid from uid " + uid + ": " + reason); } finally { Binder.restoreCallingIdentity(id); }
        }
        /** ActivityManagerService.forceStopPackage: for holders of FORCE_STOP_PACKAGES. */
        public void forceStopPackage(String pkg, int userId) {
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            if (checkComponentPermission(android.Manifest.permission.FORCE_STOP_PACKAGES, pid, uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Permission Denial: forceStopPackage() from pid=" + pid + ", uid=" + uid
                        + " requires " + android.Manifest.permission.FORCE_STOP_PACKAGES);
            long id = Binder.clearCallingIdentity();
            try { if (pm.byName.containsKey(pkg)) forceStop(pkg, "from uid " + uid); } finally { Binder.restoreCallingIdentity(id); }
        }
        public void startDelegateShellPermissionIdentity(int uid, String[] p) { Instrument.Delegate.start(uid, p); }
        public void stopDelegateShellPermissionIdentity() { Instrument.Delegate.stop(); }
        public java.util.List<String> getDelegatedShellPermissions() { return Instrument.Delegate.names(); }
        /** As ActivityManagerService.attachApplication: caller identity, then clearCallingIdentity for the work. */
        public void attachApplication(IApplicationThread thread, long seq) throws RemoteException {
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            long id = Binder.clearCallingIdentity();
            try {
                Start s = PENDING.get(seq);
                if (s != null && s.uid == uid && s.pid == 0 && s.innerPid == Rpc.innerPid(pid)) s.pid = pid;   // the process the zygote forked
                D.log("broker: attachApplication seq " + seq + " from pid " + pid + " uid " + uid + " (cleared: uid "
                        + Binder.getCallingUid() + " pid " + Binder.getCallingPid() + ")");
                if (s == null || s.uid != uid || s.pid != pid) throw new SecurityException("attachApplication: no start " + seq + " for uid " + uid + " pid " + pid);
                if (s.codePkg != null) new File(Zygote.dir(s.zygote.uid) + "/iso/" + uid + ".sock").delete();   // connected: no one else
                PENDING.remove(seq);
                D.log("broker: process " + s.pkg.name + " attached " + D.ms(s.t0) + " ms after startActivity");
                Configuration cfg = config(s.pkg.name);
                // as AMS.attachApplicationLocked: the providers of this process are installed by bindApplication
                java.util.List<android.content.pm.ProviderInfo> providers = s.appInfo != null ? new ArrayList<>() : pm.providersFor(s.pkg, s.proc);
                android.content.pm.ApplicationInfo app = s.appInfo != null ? s.appInfo : pm.getApplicationInfo(s.pkg.name, PackageManager.GET_SHARED_LIBRARY_FILES, 0);
                thread.bindApplication(s.procName != null ? s.procName : s.proc, app,
                        null, null, false, ProviderInfoList.fromList(providers), s.instrument != null ? s.instrument.name : null, null,
                        s.instrument != null ? s.instrument.args : null, s.instrument != null ? s.instrument.watcher : null, s.instrument != null ? s.instrument.ui : null,
                        0, false, false, false, false, cfg, com.android.server.wm.AhlPackageConfigs.compatibilityInfo(app, cfg), null, coreSettings(s.pkg.name),
                        Build.UNKNOWN, null, null, disabledCompatChanges(app.packageName, app.targetSdkVersion), new long[0], false, FontMap.get(), sharedMemoryFd,
                        SystemClock.elapsedRealtime(), SystemClock.uptimeMillis());
                java.util.List<ProcAction> work;
                s.thread = thread.asBinder();
                if (s.instrument != null) Instrument.bound(s);
                synchronized (PROCS) { PROCS.put(s.proc, thread); PROC_OF_PID.put(s.pid, s.proc); ATTACHED.put(s.pid, s); STARTING.remove(s.proc); work = new ArrayList<>(s.onAttach); }
                UidObservers.attached(s.uid);
                if (s.ai != null) launch(thread, s);
                for (ProcAction a : work) {
                    try { a.run(thread); } catch (RuntimeException e) { D.log("broker: after attach of " + s.proc + ": " + e); }
                }
                Life.changed();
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
            if (auth.equals(AppConfig.AUTH)) return AppConfig.provider();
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
                        && checkComponentPermission(pi.writePermission, pid, uid, 0, owner, pi.exported) != PackageManager.PERMISSION_GRANTED
                        && !UriGrants.hasAuthorityGrant(uid, auth)) {   // as checkAuthorityGrants: a Uri grant opens the provider
                    String who = " from " + pkg + " (pid=" + pid + ", uid=" + uid + ")";
                    throw new SecurityException("Permission Denial: opening provider " + pi.name + who
                            + (pi.exported ? " requires " + pi.readPermission + " or " + pi.writePermission : " that is not exported from UID " + owner));
                }
                if (caller != null && canRunHere(pi, pid, uid)) {
                    // ContentProviderRecord.newHolder(null, true) without provider: the caller instantiates its own instance
                    android.app.ContentProviderHolder own = new android.app.ContentProviderHolder(pi);
                    own.mLocal = true;
                    return own;
                }
                android.app.ContentProviderHolder h = published(pi);
                if (h != null && android.provider.MediaStore.AUTHORITY.equals(auth)) { Services.Storage.mountedOnce(); Services.Storage.awaitMountScan(uid, pi.packageName); }   // its volume scan
                if (h == null) { D.log("broker: provider " + auth + " not published in time"); return null; }
                android.app.ContentProviderHolder r = new android.app.ContentProviderHolder(pi);
                r.provider = h.provider;
                ProviderUse u = new ProviderUse(pid, pi.authority.split(";")[0], stable);   // another process: its host stays meanwhile
                if (caller != null) PROVIDER_USES.add(u);
                r.connection = u;
                D.log("broker: getContentProvider " + auth + " for uid " + uid + " -> " + pi.packageName);
                return r;
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            } finally {
                Binder.restoreCallingIdentity(id);
            }
        }
        /** ContentProviderRecord.canRunHere: the provider runs in the caller's process (or is multiprocess), same uid. */
        static boolean canRunHere(android.content.pm.ProviderInfo pi, int pid, int uid) {
            String callerProc = PROC_OF_PID.get(pid);   // the caller's process record (pids are the broker's, unique)
            return callerProc != null && pi.applicationInfo.uid == uid
                    && (pi.multiprocess || callerProc.equals(pi.processName != null ? pi.processName : pi.packageName));
        }
        /** As AMS.unstableProviderDied: a client saw a provider die; holders whose binder is dead are dropped, so the next
         *  getContentProvider starts the provider's process again. */
        public void unstableProviderDied(IBinder connection) {
            PUBLISHED.entrySet().removeIf(e -> {
                boolean dead = e.getValue().provider == null || !e.getValue().provider.asBinder().isBinderAlive();
                if (dead) D.log("broker: provider " + e.getKey() + " died");
                return dead;
            });
        }
        /** The published holder of a provider: its process is started if needed, waiting up to CONTENT_PROVIDER_WAIT_TIMEOUT. */
        static android.app.ContentProviderHolder published(android.content.pm.ProviderInfo pi) throws java.io.IOException {
            String auth = pi.authority.split(";")[0];
            if (OtherFiles.AUTH.equals(auth)) return OtherFiles.holder(pi);   // in the broker, as the system's own providers
            android.app.ContentProviderHolder h = PUBLISHED.get(auth);
            if (h != null) return h;
            String proc = pi.processName != null ? pi.processName : pi.packageName;
            synchronized (PROCS) {
                if (!PROCS.containsKey(proc) && !STARTING.containsKey(proc)) {
                    Start s = newProcess(pm.byName.get(pi.packageName), proc);
                    s.user = true;   // for its content (the media provider for a volume too): the idle time of an app (Life)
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
                    for (String a : h.info.authority.split(";")) { PUBLISHER.put(a, caller.asBinder()); PUBLISHED.put(a, h); }
                    D.log("broker: published provider " + h.info.authority + " (" + h.info.name + ") from uid " + Binder.getCallingUid());
                }
                PUBLISHED.notifyAll();
            }
        }
        // provider reference counts (Life)
        public boolean refContentProvider(IBinder connection, int stable, int unstable) {
            if (connection instanceof ProviderUse) synchronized (connection) { ((ProviderUse) connection).stable += stable; ((ProviderUse) connection).unstable += unstable; }
            return true;
        }
        public void removeContentProvider(IBinder connection, boolean stable) {
            if (!(connection instanceof ProviderUse)) return;
            ProviderUse u = (ProviderUse) connection;
            synchronized (u) {
                if (stable) u.stable--; else u.unstable--;
                if (u.stable > 0 || u.unstable > 0) return;
            }
            PROVIDER_USES.remove(u);
            Life.changed();
        }
        public void finishAttachApplication(long seq, long ts) { Broker.who("activity.finishAttachApplication"); }
        /** Crash/WTF reports of app processes (AMS: dropbox + dialog): logged with the caller identity. */
        public void handleApplicationCrash(IBinder app, android.app.ApplicationErrorReport.ParcelableCrashInfo c) {
            D.log("broker: CRASH reported by uid " + Binder.getCallingUid() + " pid " + Binder.getCallingPid() + ": "
                    + c.exceptionClassName + ": " + c.exceptionMessage + " at " + c.throwClassName + "." + c.throwMethodName + ":" + c.throwLineNumber);
            if (c != null) CRASHED.put(Binder.getCallingUid(), c);   // shown when the process has ended (processDied)
            // AppErrors.crashApplicationInner: the activity controller (`am monitor`) hears of it first; the process ends anyway
            android.app.IActivityController ctl = controller;
            if (ctl != null && c != null) {
                Start s = null;
                for (Start x : ATTACHED.values()) if (x.thread == app) s = x;
                long id = Binder.clearCallingIdentity();
                try {
                    ctl.appCrashed(s != null ? s.proc : String.valueOf(Binder.getCallingUid()), Binder.getCallingPid(), c.exceptionClassName,
                            c.exceptionMessage, System.currentTimeMillis(), c.stackTrace);
                } catch (RemoteException e) { controller = null; }
                finally { Binder.restoreCallingIdentity(id); }
            }
        }
        /** The activity controller of AMS (`am monitor`, SET_ACTIVITY_WATCHER): told of crashes (there are no ANRs here). */
        volatile android.app.IActivityController controller;
        public void setActivityController(android.app.IActivityController c, boolean monkey) {
            if (checkComponentPermission(android.Manifest.permission.SET_ACTIVITY_WATCHER, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Permission Denial: setActivityController() from pid=" + Binder.getCallingPid() + ", uid=" + Binder.getCallingUid()
                        + " requires " + android.Manifest.permission.SET_ACTIVITY_WATCHER);
            controller = c;
        }
        public boolean handleApplicationWtf(IBinder app, String tag, boolean system, android.app.ApplicationErrorReport.ParcelableCrashInfo c, int pid) {
            Broker.who("activity.handleApplicationWtf");
            return false; // not fatal, as AMS for non-system callers without the wtf setting
        }

        // scheduling hints of AMS (render thread boost, compiler reports): nothing to do on the desktop
        public void setRenderThread(int tid) {}
        public void reportOptimizationInfo(IBinder token, String compilerFilter, String reason) {}

        /** No process exit records are kept (AppExitInfoTracker): an empty list. */
        public android.content.pm.ParceledListSlice<android.app.ApplicationExitInfo> getHistoricalProcessExitReasons(String pkg, int pid, int max, int userId) {
            return new android.content.pm.ParceledListSlice<>(new ArrayList<>());
        }

        // services (ActiveServices)
        public android.content.ComponentName startService(IApplicationThread caller, Intent service, String type, boolean fg,
                String callingPackage, String featureId, int userId) {
            int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
            long id = Binder.clearCallingIdentity();
            try { return ActiveServices.startService(service, type, callingPackage, uid, pid); } finally { Binder.restoreCallingIdentity(id); }
        }
        public int stopService(IApplicationThread caller, Intent service, String type, int userId) {
            int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
            long id = Binder.clearCallingIdentity();
            try { return ActiveServices.stopService(service, type, uid, pid); } finally { Binder.restoreCallingIdentity(id); }
        }
        public boolean stopServiceToken(android.content.ComponentName cn, IBinder token, int startId) {
            return ActiveServices.stopServiceToken(cn, token, startId);
        }
        public int bindService(IApplicationThread caller, IBinder token, Intent service, String type, android.app.IServiceConnection conn,
                long flags, String callingPackage, int userId) {
            return bindServiceInstance(caller, token, service, type, conn, flags, null, callingPackage, userId);
        }
        public int bindServiceInstance(IApplicationThread caller, IBinder token, Intent service, String type,
                android.app.IServiceConnection conn, long flags, String instanceName, String callingPackage, int userId) {
            int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
            long id = Binder.clearCallingIdentity();
            try { return ActiveServices.bind(service, type, conn, flags, instanceName, callingPackage, uid, pid); } finally { Binder.restoreCallingIdentity(id); }
        }
        public boolean unbindService(android.app.IServiceConnection conn) {
            long id = Binder.clearCallingIdentity();
            try { return ActiveServices.unbind(conn); } finally { Binder.restoreCallingIdentity(id); }
        }
        public void publishService(IBinder token, IBinder bindToken, IBinder service) {
            long id = Binder.clearCallingIdentity();
            try { ActiveServices.publish(token, bindToken, service); } finally { Binder.restoreCallingIdentity(id); }
        }
        public void unbindFinished(IBinder token, IBinder bindToken) {}
        /** AMS keeps it to kill the app when that package changes (no package updates while the broker runs). */
        public void addPackageDependency(String packageName) {}
        /** Kept by AMS for ApplicationExitInfo (getHistoricalProcessExitReasons is empty here); size limit as AMS. */
        public void setProcessStateSummary(byte[] state) {
            if (state != null && state.length > 128) throw new IllegalArgumentException("Data size is too large");
        }
        /** ActivityManagerService.getMyMemoryState: desktop apps are in the foreground (no memory trimming). The pid as the
         *  caller knows itself (Process.myPid(), its sandbox's pid namespace). */
        public void getMyMemoryState(ActivityManager.RunningAppProcessInfo o) {
            o.pid = Rpc.innerPid(Binder.getCallingPid()); o.uid = Binder.getCallingUid(); o.lastTrimLevel = 0;
            o.importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND; o.importanceReasonCode = 0;
            o.processState = ActivityManager.PROCESS_STATE_TOP;
        }
        /** Uid observers (UidObservers): addOnUidImportanceListener, NsdService. */
        public void registerUidObserver(android.app.IUidObserver o, int which, int cutpoint, String pkg) { UidObservers.register(o, which, cutpoint, null); }
        public IBinder registerUidObserverForUids(android.app.IUidObserver o, int which, int cutpoint, String pkg, int[] uids) { return UidObservers.register(o, which, cutpoint, uids); }
        public void unregisterUidObserver(android.app.IUidObserver o) { UidObservers.unregister(o); }
        public void addUidToObserver(IBinder token, String pkg, int uid) { UidObservers.uid(token, uid, true); }
        public void removeUidFromObserver(IBinder token, String pkg, int uid) { UidObservers.uid(token, uid, false); }
        /** ActivityManagerService.isUserAMonkey: as an instrumentation's UiAutomation set it (setRunAsMonkey); there is no
         *  activity controller (IActivityController) here */
        public boolean isUserAMonkey() { return userIsMonkey; }
        private volatile boolean userIsMonkey;
        public void setUserIsMonkey(boolean monkey) {
            int pid = Binder.getCallingPid();
            Start s = ATTACHED.get(pid);
            if (s == null) throw new SecurityException("Unknown process: " + pid);
            if (s.instrument == null || s.instrument.ui == null)
                throw new SecurityException("Only an instrumentation process with a UiAutomation can call setUserIsMonkey");
            userIsMonkey = monkey;
        }
        /** ProcessList.getMemoryInfo: the kernel's figures (Process natives: /proc/meminfo) and the thresholds of the
         *  OOM levels as ProcessList.updateOomLevels computes them for a 64-bit device with more than 700 MB (the top
         *  values mOomMinFreeHigh, cached levels raised; no minfree overlay configured): FOREGROUND 72 MB, VISIBLE 90 MB,
         *  SERVICE/HOME/CACHED_MIN (adj <= 900) 216 MB. */
        public void getMemoryInfo(ActivityManager.MemoryInfo o) {
            final long kb = 1024, foreground = 73728 * kb, visible = 92160 * kb, cachedMin = 147456 * 3 / 2 * kb;
            o.advertisedMem = android.os.Process.getAdvertisedMem();
            o.availMem = android.os.Process.getMemAvailable();
            o.freeMem = android.os.Process.getMemFree();
            o.totalMem = android.os.Process.getTotalMemory();
            o.threshold = cachedMin;   // getMemLevel(HOME_APP_ADJ)
            o.lowMemory = o.availMem < cachedMin;   // homeAppMem + (cachedAppMem - homeAppMem) / 2, both the same level
            o.hiddenAppThreshold = cachedMin; o.secondaryServerThreshold = cachedMin;
            o.visibleAppThreshold = visible; o.foregroundAppThreshold = foreground;
        }
        /** ActivityManagerService.getProcessMemoryInfo for a caller without REAL_GET_TASKS (apps): the figures of its own
         *  uid's processes from the kernel (Debug.getMemoryInfo: /proc smaps_rollup), at most one sample per process in
         *  MEMORY_INFO_THROTTLE_TIME (5 min) unless the caller runs an instrumentation; empty for every other pid. A pid is
         *  the caller's (its pid namespace: the one of its uid), read here as this process sees it (Start.pid). */
        public android.os.Debug.MemoryInfo[] getProcessMemoryInfo(int[] pids) {
            int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
            if (android.os.Process.isIsolated(uid)) throw new SecurityException("Isolated process not allowed to call getProcessMemoryInfo");
            boolean instrumented = false;
            for (Start s : ATTACHED.values()) if (s.uid == uid && s.pid == pid && !s.died) instrumented = s.instrument != null;
            long lastNow = android.os.SystemClock.uptimeMillis() - 5 * 60 * 1000;
            android.os.Debug.MemoryInfo[] infos = new android.os.Debug.MemoryInfo[pids.length];
            for (int i = pids.length - 1; i >= 0; i--) {
                android.os.Debug.MemoryInfo mi = infos[i] = new android.os.Debug.MemoryInfo();
                Start proc = null;
                for (Start s : ATTACHED.values()) if (s.uid == uid && s.innerPid == pids[i] && !s.died) proc = s;
                if (proc == null) continue;   // not one of the caller's: not allowed to see other uids
                synchronized (proc) {
                    if (proc.lastMemInfoTime >= lastNow && proc.lastMemInfo != null && !instrumented) { mi.set(proc.lastMemInfo); continue; }
                }
                android.os.Debug.MemoryInfo memInfo = new android.os.Debug.MemoryInfo();
                android.os.Debug.getMemoryInfo(proc.pid, memInfo);
                mi.set(memInfo);
                synchronized (proc) { proc.lastMemInfo = memInfo; proc.lastMemInfoTime = android.os.SystemClock.uptimeMillis(); }
            }
            return infos;
        }
        /** ActivityManagerService.getRunningAppProcesses for a caller without GET_TASKS-like rights: its own uid's
         *  running processes, each in the foreground as getMyMemoryState says (desktop apps are not trimmed), with
         *  the pids they have in its sandbox's pid namespace (Process.myPid() there; killProcess of one of them). */
        public java.util.List<ActivityManager.RunningAppProcessInfo> getRunningAppProcesses() {
            int uid = Binder.getCallingUid();
            if (android.os.Process.isIsolated(uid)) throw new SecurityException("Isolated process not allowed to call getRunningAppProcesses");
            java.util.List<ActivityManager.RunningAppProcessInfo> l = null;
            for (Start s : ATTACHED.values()) {
                if (s.uid != uid || s.died) continue;
                ActivityManager.RunningAppProcessInfo i = new ActivityManager.RunningAppProcessInfo(s.procName != null ? s.procName : s.proc,
                        s.innerPid, new String[] {s.pkg.name});
                i.uid = s.uid; i.lastTrimLevel = 0; i.importanceReasonCode = 0;
                i.importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
                i.processState = ActivityManager.PROCESS_STATE_TOP;
                if (l == null) l = new ArrayList<>();
                l.add(i);
            }
            return l;   // null when none, as ProcessList.getRunningAppProcessesLOSP
        }
        /** No start records are kept (AppStartInfoTracker): no history, and a completion listener is never called
         *  (AOSP: "completion of startup is not guaranteed"). */
        public android.content.pm.ParceledListSlice<android.app.ApplicationStartInfo> getHistoricalProcessStartReasons(String pkg, int max, int userId) {
            return new android.content.pm.ParceledListSlice<>(new ArrayList<>());
        }
        public void addApplicationStartInfoCompleteListener(android.app.IApplicationStartInfoCompleteListener l, int userId) {}
        /** AMS.addStartInfoTimestamp: an app's own timestamp for its start record (AppStartInfoTracker.addTimestampToStart),
         *  for its own user only; none is kept */
        public void addStartInfoTimestamp(int key, long timestampNs, int userId) {
            if (userId == android.os.UserHandle.USER_ALL || userId == android.os.UserHandle.USER_CURRENT) throw new IllegalArgumentException("Unsupported userId");
            Atm.ownUser(userId, "addStartInfoTimestamp");
        }
        /** the first frame's times for the start record (AppStartInfoTracker.addTimestampToStart): none is kept */
        public void reportStartInfoViewTimestamps(long renderThreadDrawStartTimeNs, long framePresentedTimeNs) {}
        public void removeApplicationStartInfoCompleteListener(android.app.IApplicationStartInfoCompleteListener l, int userId) {}
        /** ProcessList.getProcessesInErrorState: a crashing process ends at once here and none is "not responding": null. */
        public java.util.List<ActivityManager.ProcessErrorStateInfo> getProcessesInErrorState() { return null; }
        /** AMS.isBackgroundRestricted: of the caller's own package only; restricted unless its RUN_ANY_IN_BACKGROUND app op
         *  is allowed (the default; `cmd appops set PKG RUN_ANY_IN_BACKGROUND ignore` restricts it, as there) */
        public boolean isBackgroundRestricted(String pkg) {
            int uid = Binder.getCallingUid();
            Pm.Pkg k = pm.byName.get(pkg);
            if (k == null || k.uid != uid) throw new IllegalArgumentException("Uid " + uid + " cannot query restriction state for package " + pkg);
            if (Broker.appOps == null) return false;
            long id = Binder.clearCallingIdentity();
            try { return Broker.appOps.checkOperation(android.app.AppOpsManager.OP_RUN_ANY_IN_BACKGROUND, uid, pkg) != android.app.AppOpsManager.MODE_ALLOWED; }
            finally { Binder.restoreCallingIdentity(id); }
        }
        /** One user (0), always running. */
        public boolean isUserRunning(int userId, int flags) { return userId == 0; }
        /** Report of a transaction to a frozen process (AMS logs it); no process is frozen here. */
        public void frozenBinderTransactionDetected(int debugPid, int code, int flags, int err) {
            D.log("broker: frozenBinderTransactionDetected pid " + debugPid + " code " + code + " flags " + flags + " " + err);
        }
        public void serviceDoneExecuting(IBinder token, int type, int startId, int res) {}
        public void updateServiceGroup(android.app.IServiceConnection conn, int group, int importance) {}
        /** ActivityManagerService.updateServiceBindings (only with the aconfig flag enable_batch_update_bindings, as there):
         *  every connection must be bound; unbind ends it (unbindService), otherwise only the binding flags change, which
         *  rank the service's process for the OOM killer (nothing ranks processes here, as updateServiceGroup). */
        public void updateServiceBindings(java.util.List<android.app.BindUpdateInfo> updates) {
            boolean on;   // the generated flag code of the framework (not on the broker's compile class path, as in Pm)
            try { on = (Boolean) Class.forName("android.content.flags.Flags").getMethod("enableUpdateServiceBindings").invoke(null); }
            catch (ReflectiveOperationException e) { on = false; }
            if (!on)
                throw new UnsupportedOperationException("aconfig flag android.content.flags.enable_batch_update_bindings not enabled");
            long id = Binder.clearCallingIdentity();
            try {
                for (android.app.BindUpdateInfo u : updates) {
                    boolean bound;
                    synchronized (ActiveServices.LOCK) { bound = ActiveServices.CONNS.containsKey(u.connection); }
                    if (!bound) throw new IllegalArgumentException("Could not find connection for " + u.connection);
                    if (u.unbind) ActiveServices.unbind(android.app.IServiceConnection.Stub.asInterface(u.connection));
                }
            } finally { Binder.restoreCallingIdentity(id); }
        }
        public void setServiceForeground(android.content.ComponentName cn, IBinder token, int id, android.app.Notification n, int flags, int fgsType) {
            if (n != null && token instanceof ActiveServices.Sr) {   // foreground service: its notification is shown (ServiceRecord.postNotification)
                ActiveServices.Sr r = (ActiveServices.Sr) token;
                Services.Notifications.post(r.pkg.name, r.pkg.uid, null, id, n);
            }
            if (token instanceof ActiveServices.Sr) {
                ActiveServices.Sr r = (ActiveServices.Sr) token;
                if (r.foreground && id == 0) LAST_ACTIVE.put(r.pkg.uid, SystemClock.elapsedRealtime());
                r.foreground = id != 0;
                r.fgsType = id == 0 ? 0 : fgsType == android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST ? r.si.getForegroundServiceType() : fgsType;
                int pid = 0, types = 0;   // the process's types now (ProcessServiceRecord.updateHasForegroundServices)
                for (Start x : ATTACHED.values()) if (r.app != null && x.thread == r.app.asBinder()) pid = x.pid;
                synchronized (ActiveServices.LOCK) { for (ActiveServices.Sr o : ActiveServices.SERVICES.values()) if (o.foreground && o.app == r.app) types |= o.fgsType; }
                SystemServices.Ami.foregroundServicesChanged(pid, r.pkg.uid, types);
            }
        }

        // broadcasts (BroadcastQueue)
        public Intent registerReceiverWithFeature(IApplicationThread caller, String callerPackage, String featureId, String receiverId,
                android.content.IIntentReceiver receiver, android.content.IntentFilter filter, String permission, int userId, int flags) {
            int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
            // UserController.handleIncomingUser(ALLOW_FULL_ONLY): another or every user only with INTERACT_ACROSS_USERS_FULL
            if (userId != 0 && userId != android.os.UserHandle.USER_CURRENT && userId != android.os.UserHandle.USER_CURRENT_OR_SELF
                    && checkComponentPermission(android.Manifest.permission.INTERACT_ACROSS_USERS_FULL, pid, uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Permission Denial: registerReceiver asks to run as user " + userId + " but is calling from uid " + uid
                        + "; this requires " + android.Manifest.permission.INTERACT_ACROSS_USERS_FULL);
            long id = Binder.clearCallingIdentity();
            try { return BroadcastQueue.register(caller, callerPackage, receiver, filter, permission, flags, uid, pid); }
            finally { Binder.restoreCallingIdentity(id); }
        }
        public Intent registerReceiver(IApplicationThread caller, String callerPackage, android.content.IIntentReceiver receiver,
                android.content.IntentFilter filter, String permission, int userId, int flags) {
            return registerReceiverWithFeature(caller, callerPackage, null, null, receiver, filter, permission, userId, flags);
        }
        public void unregisterReceiver(android.content.IIntentReceiver receiver) { BroadcastQueue.unregister(receiver); }
        /** AMS keeps it for `am` to watch strict mode violations (StrictMode with penaltyLog of system apps); none watches here */
        public void registerStrictModeCallback(android.os.IBinder callback) {}
        /** AMS: a strict mode violation the app reports (penaltyDropBox of system apps on a debuggable build): into the
         *  broker's log (no DropBox here), once per uid and violation kind */
        public void handleApplicationStrictModeViolation(android.os.IBinder app, int penaltyMask, android.os.StrictMode.ViolationInfo info) {
            String what = info == null ? "?" : info.getViolationClass() == null ? "?" : info.getViolationClass().getName();
            if (Broker.SEEN.add("strictmode/" + android.os.Binder.getCallingUid() + "/" + what))
                D.log("broker: strict mode violation of uid " + android.os.Binder.getCallingUid() + ": " + what + " (" + (info == null ? "" : info.getViolationDetails()) + ")");
        }
        public int broadcastIntentWithFeature(IApplicationThread caller, String featureId, Intent intent, String type,
                android.content.IIntentReceiver resultTo, int resultCode, String resultData, Bundle extras, String[] requiredPermissions,
                String[] excludedPermissions, String[] excludedPackages, int appOp, Bundle options, boolean serialized, boolean sticky, int userId) {
            int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
            long id = Binder.clearCallingIdentity();
            try {
                return BroadcastQueue.broadcast(caller, intent, type, resultTo, resultCode, resultData, extras, requiredPermissions,
                        excludedPermissions, excludedPackages, serialized, sticky, uid, pid, userId);
            } finally { Binder.restoreCallingIdentity(id); }
        }
        public int broadcastIntent(IApplicationThread caller, Intent intent, String type, android.content.IIntentReceiver resultTo,
                int resultCode, String resultData, Bundle extras, String[] requiredPermissions, int appOp, Bundle options,
                boolean serialized, boolean sticky, int userId) {
            return broadcastIntentWithFeature(caller, null, intent, type, resultTo, resultCode, resultData, extras, requiredPermissions,
                    null, null, appOp, options, serialized, sticky, userId);
        }
        public void unbroadcastIntent(IApplicationThread caller, Intent intent, int userId) {
            synchronized (BroadcastQueue.LOCK) {
                java.util.List<Intent> l = BroadcastQueue.STICKY.get(intent.getAction());
                if (l != null) l.removeIf(intent::filterEquals);
            }
        }
        public void finishReceiver(IBinder who, int resultCode, String resultData, Bundle extras, boolean abort, int flags) {
            BroadcastQueue.finish(who, resultCode, resultData, extras, abort, flags);
        }

        // PendingIntents (PendingIntentController)
        public android.content.IIntentSender getIntentSenderWithFeature(int type, String pkg, String featureId, IBinder token,
                String who, int requestCode, Intent[] intents, String[] types, int flags, Bundle options, int userId) {
            // AMS.getIntentSenderWithFeatureAsApp: the user through handleIncomingUser (USER_CURRENT: the current one, as the
            // system makes them, e.g. CompanionDeviceManagerService's association dialog)
            userId = handleIncomingUser(Binder.getCallingPid(), Binder.getCallingUid(), userId, type == ActivityManager.INTENT_SENDER_BROADCAST, false, "getIntentSender", null);
            return PendingIntents.get(type, pkg, token, who, requestCode, intents, types, flags, options, userId, Binder.getCallingUid());
        }
        public android.content.IIntentSender getIntentSender(int type, String pkg, IBinder token, String who, int requestCode,
                Intent[] intents, String[] types, int flags, Bundle options, int userId) {
            return getIntentSenderWithFeature(type, pkg, null, token, who, requestCode, intents, types, flags, options, userId);
        }
        public int sendIntentSender(IApplicationThread caller, android.content.IIntentSender target, IBinder allowlistToken, int code,
                Intent intent, String resolvedType, android.content.IIntentReceiver finishedReceiver, String requiredPermission, Bundle options) {
            PendingIntents.Pir r = PendingIntents.pir(target);
            if (r == null) throw new IllegalArgumentException("not a PendingIntent of this system: " + target);
            return r.sendInner(code, intent, resolvedType, finishedReceiver, requiredPermission, options);
        }
        public void cancelIntentSender(android.content.IIntentSender sender) {
            PendingIntents.Pir r = PendingIntents.pir(sender);
            if (r == null) return;
            int uid = Binder.getCallingUid();
            if (android.os.UserHandle.getAppId(uid) != android.os.UserHandle.getAppId(r.uid) && uid != android.os.Process.SYSTEM_UID)
                throw new SecurityException("Permission Denial: cancelIntentSender() from pid=" + Binder.getCallingPid() + ", uid=" + uid
                        + " is not allowed to cancel package " + r.key.pkg);
            PendingIntents.cancel(r);
        }
        /** AMS.getIntentForIntentSender: GET_INTENT_SENDER_INTENT (signature|privileged), then a copy of its first intent */
        public Intent getIntentForIntentSender(android.content.IIntentSender sender) {
            enforce(android.Manifest.permission.GET_INTENT_SENDER_INTENT, "getIntentForIntentSender()");
            PendingIntents.Pir r = PendingIntents.pir(sender);
            return r == null || r.key.intent == null ? null : new Intent(r.key.intent);
        }
        /** AMS.setActivityLocusContext: the package must be the caller's; the locus goes to the activity (ATMS.setLocusId).
         *  UsageStatsService.reportLocusUpdate has no counterpart: ahl.Usage keeps no event log. */
        public void setActivityLocusContext(android.content.ComponentName activity, android.content.LocusId locusId, IBinder appToken) {
            int uid = Binder.getCallingUid();
            Pm.Pkg k = pm.byName.get(activity.getPackageName());
            if (k == null || k.uid != uid)   // (AOSP's message, as it reads)
                throw new SecurityException("Calling uid " + uid + " cannot set locusIdfor package " + activity.getPackageName());
            Start s = TOKENS.get(appToken);
            if (s != null && s.uid == uid) s.locusId = locusId;
        }
        /** AMS.waitForNetworkStateUpdate: returns at once when there is nothing to wait for. Here no uid's network waits for a
         *  process state change (no NetworkPolicyManager uid rules), so no process is sent a procStateSeq (setNetworkBlockSeq). */
        public void waitForNetworkStateUpdate(long procStateSeq) {}
        /** AMS.isVrModePackageEnabled: enforceSystemHasVrFeature first; no FEATURE_VR_MODE_HIGH_PERFORMANCE here */
        public boolean isVrModePackageEnabled(android.content.ComponentName pkg) { throw new UnsupportedOperationException("VR mode not supported on this device!"); }
        public ActivityManager.PendingIntentInfo getInfoForIntentSender(android.content.IIntentSender sender) {
            PendingIntents.Pir r = PendingIntents.pir(sender);
            return r == null ? new ActivityManager.PendingIntentInfo(null, -1, false, ActivityManager.INTENT_SENDER_UNKNOWN)
                    : new ActivityManager.PendingIntentInfo(r.key.pkg, r.uid, (r.key.flags & android.app.PendingIntent.FLAG_IMMUTABLE) != 0, r.key.type);
        }
        public boolean registerIntentSenderCancelListenerEx(android.content.IIntentSender sender, com.android.internal.os.IResultReceiver l) {
            PendingIntents.Pir r = PendingIntents.pir(sender);
            if (r == null) return false;
            synchronized (PendingIntents.RECORDS) { if (r.canceled) return false; r.cancelListeners.add(l); return true; }
        }
        public void unregisterIntentSenderCancelListener(android.content.IIntentSender sender, com.android.internal.os.IResultReceiver l) {
            PendingIntents.Pir r = PendingIntents.pir(sender);
            if (r != null) synchronized (PendingIntents.RECORDS) { r.cancelListeners.removeIf(x -> x.asBinder() == l.asBinder()); }
        }
        public boolean isIntentSenderAnActivity(android.content.IIntentSender sender) {
            PendingIntents.Pir r = PendingIntents.pir(sender);
            return r != null && r.key.type == ActivityManager.INTENT_SENDER_ACTIVITY;
        }
        /** ActivityManagerService.getTagForIntentSenderLocked: the prefix, then the intent's action or short component (PendingIntent.getTag) */
        public String getTagForIntentSender(android.content.IIntentSender sender, String prefix) {
            PendingIntents.Pir r = PendingIntents.pir(sender);
            if (r == null || r.key.intent == null) return null;
            StringBuilder b = new StringBuilder(128);
            if (prefix != null) b.append(prefix);
            if (r.key.intent.getAction() != null) b.append(r.key.intent.getAction());
            else if (r.key.intent.getComponent() != null) r.key.intent.getComponent().appendShortString(b);
            else b.append("?");
            return b.toString();
        }
        public boolean isIntentSenderTargetedToPackage(android.content.IIntentSender sender) {
            PendingIntents.Pir r = PendingIntents.pir(sender);
            if (r == null || r.key.allIntents == null) return false;
            for (Intent in : r.key.allIntents) if (in.getPackage() == null && in.getComponent() == null) return false;
            return true;
        }
    }

    /** The tasks (Tasks), each by its top activity, the front one first. */
    static java.util.List<Start> tasks() {
        java.util.List<Start> l = new java.util.ArrayList<>();
        for (Tasks.Task t : Tasks.ordered()) { Start s = Tasks.top(t); if (s != null && s.token != null) l.add(s); }
        return l;
    }
    /** ActivityRecord: of ACTIVITY_TYPE_HOME when started with a home intent (isHomeIntent), else of the standard type */
    /** ATMS.enforceTaskPermission: MANAGE_ACTIVITY_TASKS */
    static void enforceTasks(String what) {
        if (checkComponentPermission(android.Manifest.permission.MANAGE_ACTIVITY_TASKS, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("Permission Denial: " + what + "() from pid=" + Binder.getCallingPid()
                    + ", uid=" + Binder.getCallingUid() + " requires " + android.Manifest.permission.MANAGE_ACTIVITY_TASKS);
    }
    /** ActivityManagerInternal.enforceCallingPermission */
    static void enforce(String permission, String what) {
        if (checkComponentPermission(permission, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("Permission Denial: " + what + " from pid=" + Binder.getCallingPid() + ", uid=" + Binder.getCallingUid() + " requires " + permission);
    }
    static boolean isHome(Start s) {
        Intent i = s.intent;
        return i != null && Intent.ACTION_MAIN.equals(i.getAction()) && i.hasCategory(Intent.CATEGORY_HOME)
                && i.getCategories().size() == 1 && i.getData() == null && i.getType() == null;
    }
    /** the task's token (Task.mRemoteToken), the same while it lives */
    static final Map<Start, android.window.WindowContainerToken> TASK_TOKENS = new java.util.WeakHashMap<>();
    static Start task(int id) { for (Start s : tasks()) if (s.task.id == id) return s; return null; }
    /** Task.fillTaskInfo for the task with this top activity, on display 0 */
    static <T extends android.app.TaskInfo> T taskInfo(Start s, T t, boolean stripExtras) {
        Tasks.Task k = s.task;
        Start root = Tasks.root(k);
        Intent base = k.intent != null ? k.intent : s.intent;
        t.taskId = k.id; t.userId = k.userId; t.effectiveUid = k.effectiveUid;
        t.baseIntent = base == null ? new Intent() : stripExtras ? base.cloneFilter() : new Intent(base);
        t.baseActivity = root != null ? new ComponentName(root.ai.packageName, root.ai.name) : null;
        t.topActivity = new ComponentName(s.ai.packageName, s.ai.name); t.realActivity = k.realActivity; t.origActivity = k.origActivity;
        t.topActivityInfo = s.ai;
        int n = 0; synchronized (Tasks.LOCK) { for (Start x : k.acts) if (Tasks.live(x)) n++; }
        t.numActivities = n; t.isRunning = true; t.isVisible = t.isVisibleRequested = !s.paused; t.isFocused = !s.paused;
        t.displayId = android.view.Display.DEFAULT_DISPLAY; t.lastActiveTime = s.resumedAt;
        t.taskDescription = new ActivityManager.TaskDescription();
        synchronized (TASK_TOKENS) { t.token = TASK_TOKENS.computeIfAbsent(s, x -> new android.window.WindowContainerToken(new android.window.IWindowContainerToken.Stub() {})); }
        return t;
    }
    /** AppTaskImpl: a task handed out by getAppTasks, for the uid that asked */
    static final class AppTask extends android.app.IAppTask.Stub {
        final int taskId, callingUid;
        AppTask(int taskId, int callingUid) { this.taskId = taskId; this.callingUid = callingUid; }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        void checkCaller() {
            int uid = Binder.getCallingUid();
            if (uid != callingUid && uid != android.os.Process.SYSTEM_UID && uid != android.os.Process.ROOT_UID)
                throw new SecurityException("Caller " + callingUid + " does not match caller of getAppTasks(): " + uid);
        }
        Start found() {
            Start s = task(taskId);
            if (s == null) throw new IllegalArgumentException("Unable to find task ID " + taskId);
            return s;
        }
        public ActivityManager.RecentTaskInfo getTaskInfo() {
            checkCaller();
            ActivityManager.RecentTaskInfo t = taskInfo(found(), new ActivityManager.RecentTaskInfo(), false);
            t.id = t.persistentId = t.taskId;
            return t;
        }
        /** removeTaskById: its activity finishes */
        public void finishAndRemoveTask() {
            checkCaller();
            Start s = found();
            long id = Binder.clearCallingIdentity();
            try { Tasks.clearTask(s.task); }
            finally { Binder.restoreCallingIdentity(id); }
        }
        /** startActivityFromRecents: the task's window to the front (no background start limits here) */
        public void moveToFront(IApplicationThread appThread, String callingPackage) {
            checkCaller();
            Atm.ownPackage(callingPackage);
            Start s = found();
            toFront(s, null);
        }
        /** ATMS.startActivityInTask (AppTaskImpl.startActivity): a start into this task, from the caller's process */
        public int startActivity(IBinder whoThread, String callingPackage, String featureId, Intent intent, String resolvedType, Bundle options) {
            checkCaller();
            Atm.ownPackage(callingPackage);
            Start s = found();
            long id = Binder.clearCallingIdentity();
            try { return startActivityAs(callingUid, Binder.getCallingPid(), callingPackage, intent, resolvedType, null, null, -1, null, null, null, s.task); }
            finally { Binder.restoreCallingIdentity(id); }
        }
        /** Task: the flag on the base intent; there is no recents screen that reads it */
        public void setExcludeFromRecents(boolean exclude) {
            checkCaller();
            Start s = found();
            Intent base = s.taskIntent != null ? s.taskIntent : s.intent;
            if (base == null) return;
            if (exclude) base.addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS); else base.removeFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
        }
    }

    /** Task.moveTaskToFront: the task in front, its top activity resumed if it was covered, its window raised */
    static void toFront(Start top, String activation) {
        Tasks.toFront(top.task);
        Tasks.settle(top.task);
        Windows.raise(pid(top), top.token, activation);
    }

    /** Starts the process proc of pkg (caller holds PROCS): ProcessList.startProcessLocked without an activity. */
    static Start newProcess(Pm.Pkg pkg, String proc) throws java.io.IOException { return newProcess(pkg, proc, null); }
    static Start newProcess(Pm.Pkg pkg, String proc, Instrument instrument) throws java.io.IOException {
        Start s = new Start();
        s.instrument = instrument;
        s.seq = SEQ.getAndIncrement(); s.t0 = System.nanoTime(); s.pkg = pkg; s.proc = proc; s.uid = pkg.uid;
        PENDING.put(s.seq, s); STARTING.put(proc, s);
        startProcess(s);
        return s;
    }

    /**
     * A component of a package of android.uid.system in the process "system" (Telecom's TelecomService): it runs in
     * system_server, here the broker, whose ActivityThread creates and binds it (AMS: the system ProcessRecord).
     */
    static boolean inSystemProcess(Pm.Pkg pkg, String proc) {
        return pkg != null && pkg.uid == android.os.Process.SYSTEM_UID && "system".equals(proc);
    }

    /**
     * Runs a with the thread of process proc of pkg: at once if it runs, else after its attachApplication (the process is
     * started if needed), as ActiveServices.bringUpServiceLocked / BroadcastQueue do with ProcessRecords.
     */
    static void withProcess(Pm.Pkg pkg, String proc, ProcAction a) {
        if (inSystemProcess(pkg, proc)) {
            // its data directories in the broker's /data, as installd makes them for a package (createAppData)
            try { for (String d : new String[] {pkg.p.applicationInfo.credentialProtectedDataDir, pkg.p.applicationInfo.deviceProtectedDataDir}) java.nio.file.Files.createDirectories(java.nio.file.Paths.get(d)); }
            catch (java.io.IOException e) { D.log("broker: " + pkg.name + ": " + e); }
            try { a.run(android.app.ActivityThread.currentActivityThread().getApplicationThread()); }
            catch (RemoteException e) { throw new IllegalStateException(e); }   // in-process: not thrown
            return;
        }
        IApplicationThread t;
        synchronized (PROCS) {
            t = PROCS.get(proc);
            if (t == null) {
                Start s = STARTING.get(proc);
                try { if (s == null) s = newProcess(pkg, proc); } catch (java.io.IOException e) { throw new IllegalStateException(e); }
                s.onAttach.add(a);
                return;
            }
        }
        for (Start x : ATTACHED.values()) if (x.thread == t.asBinder()) x.idleSince = 0;   // before its next look (Life)
        try { a.run(t); } catch (RemoteException e) {
            D.log("broker: process " + proc + " gone (" + e + "), starting it again");
            synchronized (PROCS) { PROCS.remove(proc, t); PROC_OF_PID.values().remove(proc); }
            withProcess(pkg, proc, a);
        }
    }

    /** Isolated uids (Process.FIRST_ISOLATED_UID.., ProcessList.IsolatedUidRange) and their owners (PMS isolated owner). */
    static final java.util.concurrent.atomic.AtomicInteger NEXT_ISOLATED = new java.util.concurrent.atomic.AtomicInteger(android.os.Process.FIRST_ISOLATED_UID);
    static final Map<Integer, Integer> ISOLATED_OWNER = new ConcurrentHashMap<>();
    static String isolatedKey(ActiveServices.Sr r) { return r.proc + "#isolated@" + Integer.toHexString(System.identityHashCode(r)); }

    /**
     * withProcess for an android:isolatedProcess service: its own new process (ProcessList.startProcessLocked isolated):
     * isolated uid, no data directories, the code of the defining package, bound under the service's ApplicationInfo.
     */
    static void withIsolatedProcess(ActiveServices.Sr r, ProcAction a) {
        String key = isolatedKey(r);
        IApplicationThread t;
        synchronized (PROCS) {
            t = PROCS.get(key);
            if (t == null) {
                Start s = STARTING.get(key);
                if (s == null) {
                    s = new Start();
                    s.seq = SEQ.getAndIncrement(); s.t0 = System.nanoTime(); s.pkg = r.pkg; s.proc = key; s.procName = r.proc;
                    s.uid = NEXT_ISOLATED.getAndIncrement(); s.appInfo = r.si.applicationInfo; s.codePkg = r.si.packageName;
                    if ((r.si.flags & android.content.pm.ServiceInfo.FLAG_USE_APP_ZYGOTE) != 0) s.preload = r.si.applicationInfo.zygotePreloadName;
                    ISOLATED_OWNER.put(s.uid, r.si.applicationInfo.uid);
                    PENDING.put(s.seq, s); STARTING.put(key, s);
                    startProcess(s);
                    D.log("broker: isolated process " + r.proc + " uid " + s.uid + " for " + r.name.flattenToShortString()
                            + " (code " + s.codePkg + ", seq " + s.seq + ")");
                }
                s.onAttach.add(a);
                return;
            }
        }
        try { a.run(t); } catch (RemoteException e) { D.log("broker: isolated process " + key + " gone: " + e); }
    }

    /** A process without work ends (Life): from here on it is not handed out any more; work that came just before counts. */
    static void endIdle(Start s) {
        synchronized (PROCS) {
            IApplicationThread t = PROCS.get(s.proc);
            if (t == null || t.asBinder() != s.thread) return;   // on its way
            PROCS.remove(s.proc);
        }
        if (Life.busy().contains(s)) synchronized (PROCS) {
            if (!PROCS.containsKey(s.proc) && !STARTING.containsKey(s.proc)) { PROCS.put(s.proc, IApplicationThread.Stub.asInterface(s.thread)); s.idleSince = 0; return; }
        }
        D.log("broker: process " + s.proc + " pid " + s.pid + " has no work");
        Zygote.kill(s);
    }

    /** The isolated process of a service that was brought down ends (AOSP: ProcessList kills it when it hosts nothing). */
    static void endIsolatedProcess(ActiveServices.Sr r) {
        String key = isolatedKey(r);
        Start s = null;
        synchronized (PROCS) {
            PROCS.remove(key); STARTING.remove(key);
            for (Start x : STARTED.values()) if (x.proc.equals(key)) s = x;
            if (s != null) STARTED.remove(s.seq);
        }
        if (s != null) { Zygote.kill(s); D.log("broker: isolated process " + r.proc + " uid " + s.uid + " ended"); }
    }
    static final Map<Long, Start> STARTED = new ConcurrentHashMap<>();   // isolated processes (to end them)
    /** The zygotes started for a package; all its processes end with them (forceStop). */
    static final Map<String, java.util.List<Process>> OF_PACKAGE = new ConcurrentHashMap<>();

    /**
     * ActivityManagerService.forceStopPackage (uninstall, update): the package's processes end, the broker forgets them
     * and their activities; its windows go with the processes.
     */
    static void forceStop(String pkg, String reason) {
        java.util.List<Process> l;
        synchronized (PROCS) {
            l = OF_PACKAGE.remove(pkg);
            java.util.function.Predicate<Start> of = x -> x.pkg != null && x.pkg.name.equals(pkg);
            for (Start x : ATTACHED.values()) if (of.test(x)) x.killed = true;
            STARTING.values().removeIf(of); PENDING.values().removeIf(of); TOKENS.values().removeIf(of); STARTED.values().removeIf(of);
            java.util.Set<String> procs = new java.util.HashSet<>();
            Pm.Pkg k = pm.byName.get(pkg);
            for (String n : PROCS.keySet()) if (n.equals(pkg) || n.startsWith(pkg + ":") || n.startsWith(pkg + "#")) procs.add(n);
            if (k != null) for (android.content.pm.PackageParser.Activity a : k.p.activities) procs.add(procName(a.info));
            for (String n : procs) PROCS.remove(n);
            PROC_OF_PID.values().removeAll(procs);
        }
        int n = 0;
        if (l != null) for (Process p : l) if (p.isAlive()) { p.destroyForcibly(); n++; }
        ActiveServices.forceStopPackage(pkg);
        D.log("broker: force stop " + pkg + " (" + reason + "): " + n + " process(es) ended");
    }

    /** forceStop, and its processes are gone (its data can be removed). */
    static void stopAndWait(Pm.Pkg k, String reason) {
        forceStop(k.name, reason);
        for (int i = 0; i < 500 && Zygote.BY_UID.containsKey(k.uid); i++) SystemClock.sleep(10);
    }

    /** ActivityManagerService.killUid: the uid's processes end. */
    static void killUid(int uid, String reason) {
        for (Start s : ATTACHED.values()) if (s.uid == uid) { D.log("broker: kill " + s.proc + " pid " + s.pid + " (" + reason + ")"); Zygote.kill(s); }
    }

    /** Process name of a component (android:process, default the package name, as ProcessList). */
    static String procName(ActivityInfo ai) { return ai.processName != null ? ai.processName : ai.packageName; }

    /** The size a new activity starts with: one over an activity of its process in its task is shown in that one's toplevel
     *  (ahl.WindowLayer.hostOf), so it gets that task's bounds, as an activity in an existing task does (maximized too); any
     *  other one those of a new task (AppConfig). */
    static int[] hostSize(Start s) {
        Start b = s.below;
        if (b != null && b.thread == s.thread) {
            while (b != null && b.size == null && b.thread == s.thread) b = b.below;   // the one below may itself be in another's toplevel
            if (b != null && b.size != null && b.thread == s.thread) return b.size;
        }
        return AppConfig.size(s.pkg.name);
    }
    /** ActivityRecord: mOccludesParent from the manifest's theme (neither translucent nor floating), until setTranslucent. */
    static boolean occludes(Start s) {
        if (s.occludes != null) return s.occludes;
        boolean o = true;
        try {
            android.content.res.Resources.Theme th = D.systemContext().createPackageContext(s.pkg.name, 0).getResources().newTheme();
            th.applyStyle(s.ai.getThemeResource(), true);
            android.content.res.TypedArray ta = th.obtainStyledAttributes(com.android.internal.R.styleable.Window);
            o = !ActivityInfo.isTranslucentOrFloating(ta);
            ta.recycle();
        } catch (Throwable e) { D.log("broker: theme of " + s.ai.name + ": " + e); }   // D.systemContext throws Throwable
        return s.occludes = o;
    }

    /** LaunchActivityItem + ResumeActivityItem for a new activity record in a running process. */
    /** The pid of the process an activity runs in (ActivityRecord.app): its start's if it began that process, otherwise the
     *  attached process with its thread (an activity launched in a running process has no pid of its own). */
    static int pid(Start s) {
        if (s.pid > 0) return s.pid;
        for (Start x : ATTACHED.values()) if (s.thread != null && x.thread == s.thread) return x.pid;
        return 0;
    }

    static void launch(IApplicationThread thread, Start s) throws RemoteException {
        IBinder token = new Binder();
        s.thread = thread.asBinder();
        s.token = token;
        TOKENS.put(token, s);
        s.caller = new Caller(s.intent, s.callingUid);
        schedule(thread, s);
    }
    /** LaunchActivityItem and ResumeActivityItem of the record (ActivityTaskSupervisor.realStartActivityLocked): new, or
     *  again after releaseActivityInstance with the state it saved and the results that came meanwhile */
    static void schedule(IApplicationThread thread, Start s) throws RemoteException {
        IBinder token = s.token;
        java.util.List<android.app.ResultInfo> results = s.pendingResults;
        s.pendingResults = null;
        ClientTransaction t = new ClientTransaction(thread);
        // the process' configuration follows its top activity, the one launched now (WindowProcessController,
        // ActivityTaskSupervisor.realStartActivityLocked: prepareConfigurationForLaunchingActivity)
        Configuration over = WlFocus.display != null ? taskConfig(hostSize(s)) : new Configuration(), proc = config(s.pkg.name);
        if (s.ai != null && s.ai.applicationInfo != null && s.appInfo == null) s.ai.applicationInfo.overlayPaths = Pm.overlayPaths(s.pkg);   // the overlays now (ATMS.updateActivityApplicationInfo)
        proc.updateFrom(over);
        t.addTransactionItem(new LaunchActivityItem(token, s.intent, 0, s.ai, proc, over, 0, s.callingPackage,
                null, ActivityManager.PROCESS_STATE_TOP, s.savedState, s.persistentState, results, null, null, true, null, new Binder(), ACC,
                new Binder(), false, null, s.caller.token, new android.window.ActivityWindowInfo(), 0));
        t.addTransactionItem(new ResumeActivityItem(token, true, false));
        thread.scheduleTransaction(t);
        Tasks.settle(s.task);   // what it covers in its task stops
    }

    static final class Atm extends android.app.IActivityTaskManager.Stub {
        Atm() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public android.app.IActivityClientController getActivityClientController() { return ACC; }
        // ---- assist data for the autofill service (ActivityTaskManagerService.enqueueAssistContext, reportAssistContextExtras)
        /** a request: its token (PendingAssistExtras) goes to the activity's process and comes back with the data */
        static final class PendingAssist extends Binder {
            final Start activity; final android.app.IAssistDataReceiver receiver; final Bundle receiverExtras;
            PendingAssist(Start activity, android.app.IAssistDataReceiver receiver, Bundle receiverExtras) {
                this.activity = activity; this.receiver = receiver; this.receiverExtras = receiverExtras;
            }
        }
        private static final Map<IBinder, PendingAssist> ASSIST = new ConcurrentHashMap<>();
        /** ASSIST_CONTEXT_AUTOFILL: the activity's process builds its AssistStructure (ActivityThread.handleRequestAssistContextExtras)
         *  and reports it; without an answer in PENDING_AUTOFILL_ASSIST_STRUCTURE_TIMEOUT (2 s) the request is dropped, as there */
        public boolean requestAutofillData(android.app.IAssistDataReceiver receiver, Bundle receiverExtras, IBinder activityToken, int flags) throws RemoteException {
            Start s = TOKENS.get(activityToken);
            if (s == null || s.thread == null) return false;
            PendingAssist p = new PendingAssist(s, receiver, receiverExtras);
            ASSIST.put(p, p);
            IApplicationThread.Stub.asInterface(s.thread).requestAssistContextExtras(activityToken, p, android.app.ActivityManager.ASSIST_CONTEXT_AUTOFILL, 0, flags);
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> ASSIST.remove(p), 2000);
            return true;
        }
        /** the activity's answer: the structure with its task and component, to the receiver as ATMS bundles it */
        public void reportAssistContextExtras(IBinder assistToken, Bundle extras, android.app.assist.AssistStructure structure,
                android.app.assist.AssistContent content, android.net.Uri referrer) throws RemoteException {
            PendingAssist p = ASSIST.remove(assistToken);
            if (p == null) return;   // too late, or not a request of this broker
            Bundle data = new Bundle();
            if (extras != null) data.putBundle(Intent.EXTRA_ASSIST_CONTEXT, extras);
            if (referrer != null) data.putParcelable(Intent.EXTRA_REFERRER, referrer);
            if (structure != null && p.activity.task != null) {
                structure.setTaskId(p.activity.task.id);
                structure.setActivityComponent(p.activity.ai.getComponentName());
            }
            Bundle b = new Bundle();   // the keys of ActivityTaskManagerInternal.ASSIST_* (VoiceInteractionSession.KEY_*)
            if (p.activity.task != null) b.putInt("taskId", p.activity.task.id);   // ActivityTaskManagerInternal.ASSIST_TASK_ID
            b.putBundle("data", data);
            b.putParcelable("structure", structure);
            b.putParcelable("content", content);
            b.putBundle("receiverExtras", p.receiverExtras);
            p.receiver.onHandleAssistData(b);
        }
        /** ATMS.clearLaunchParamsForPackages (MANAGE_ACTIVITY_TASKS): LaunchParamsPersister.removeRecordForPackage, here the
         *  size the desktop gave a window of the package last (AppConfig.sized) */
        public void clearLaunchParamsForPackages(java.util.List<String> pkgs) {
            enforceTasks("clearLaunchParamsForPackages");
            for (String p : pkgs) AppConfig.put(p, "size", null);
        }
        public android.window.IWindowOrganizerController getWindowOrganizerController() { return WindowOrganizers.CONTROLLER; }
        /** ATMS.removeRootTasksWithActivityTypes (MANAGE_ACTIVITY_TASKS): the activities here are of the standard type or
         *  home (isHome; no recents or assistant tasks); undefined counts as standard. */
        public void removeRootTasksWithActivityTypes(int[] types) {
            enforceTasks("removeRootTasksWithActivityTypes");
            boolean standard = false, home = false;
            for (int t : types) {
                if (t == android.app.WindowConfiguration.ACTIVITY_TYPE_STANDARD || t == android.app.WindowConfiguration.ACTIVITY_TYPE_UNDEFINED) standard = true;
                if (t == android.app.WindowConfiguration.ACTIVITY_TYPE_HOME) home = true;
            }
            if (!standard && !home) return;
            long id = Binder.clearCallingIdentity();
            try {
                for (Map.Entry<IBinder, Start> e : new ArrayList<>(TOKENS.entrySet()))
                    if (isHome(e.getValue()) ? home : standard) ACC.finishActivity(e.getKey(), android.app.Activity.RESULT_CANCELED, null, 0);
            }
            finally { Binder.restoreCallingIdentity(id); }
        }
        /** StrictMode of system apps (initVmDefaults) reports background activity starts it is told about; ATMS has no
         *  background launch restrictions here, so nothing to report */
        public boolean registerBackgroundActivityStartCallback(IBinder callback) { return true; }
        public void unregisterBackgroundActivityStartCallback(IBinder callback) {}
        /** ATMS.getAppTasks (RecentTasks.getAppTasksList): an IAppTask for each task of the caller's uid and package */
        public java.util.List<android.os.IBinder> getAppTasks(String pkg) {
            ownPackage(pkg);
            int uid = Binder.getCallingUid();
            java.util.List<android.os.IBinder> l = new java.util.ArrayList<>();
            for (Start s : tasks()) if (s.uid == uid && s.ai != null && s.ai.packageName.equals(pkg)) l.add(new AppTask(s.task.id, uid));
            return l;
        }
        /** ATMS.getTasks (RunningTasks): without GET_TASKS (privileged) a caller sees only its own tasks; the most recent first */
        public java.util.List<ActivityManager.RunningTaskInfo> getTasks(int maxNum, boolean filterOnlyVisibleRecents, boolean keepIntentExtra, int displayId) {
            int uid = Binder.getCallingUid();
            boolean allowed = checkComponentPermission(android.Manifest.permission.GET_TASKS, Binder.getCallingPid(), uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED;
            java.util.List<ActivityManager.RunningTaskInfo> l = new java.util.ArrayList<>();
            for (Start s : tasks()) {
                if (l.size() >= maxNum) break;
                if (!allowed && s.uid != uid) continue;
                if (displayId != android.view.Display.INVALID_DISPLAY && displayId != android.view.Display.DEFAULT_DISPLAY) continue;
                ActivityManager.RunningTaskInfo t = taskInfo(s, new ActivityManager.RunningTaskInfo(), !keepIntentExtra);
                t.id = t.taskId;
                l.add(t);
            }
            return l;
        }
        /** ATMS.getRecentTasks (RecentTasks.getRecentTasksImpl): without GET_TASKS a caller sees only its own; excluded from
         *  recents (excludeFromRecents, FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) only with RECENT_WITH_EXCLUDED, except the newest
         *  (isInVisibleRange). The recents here are the living tasks: a finished task is not kept. */
        public android.content.pm.ParceledListSlice<ActivityManager.RecentTaskInfo> getRecentTasks(int maxNum, int flags, int userId) {
            int uid = Binder.getCallingUid();
            boolean allowed = checkComponentPermission(android.Manifest.permission.GET_TASKS, Binder.getCallingPid(), uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED;
            boolean withExcluded = (flags & ActivityManager.RECENT_WITH_EXCLUDED) != 0;
            java.util.List<ActivityManager.RecentTaskInfo> l = new java.util.ArrayList<>();
            int i = 0;
            for (Start s : tasks()) {
                boolean excluded = s.ai != null && (s.ai.flags & ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS) != 0
                        || s.intent != null && (s.intent.getFlags() & Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) != 0;
                if (excluded && !withExcluded && i > 0) { i++; continue; }
                i++;
                if (l.size() >= maxNum) break;
                if (!allowed && s.uid != uid) continue;
                ActivityManager.RecentTaskInfo t = taskInfo(s, new ActivityManager.RecentTaskInfo(), true);
                t.id = t.persistentId = t.taskId;
                l.add(t);
            }
            return new android.content.pm.ParceledListSlice<>(l);
        }
        public int startActivity(IApplicationThread caller, String callingPackage, String featureId, Intent intent,
                String resolvedType, IBinder resultTo, String resultWho, int requestCode, int flags,
                android.app.ProfilerInfo profilerInfo, Bundle options) {
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            Broker.who("activity_task.startActivity");
            long id = Binder.clearCallingIdentity();
            try {
                // startActivityForResult: only into an activity of the caller (ActivityStarter: resultTo must be the
                // caller's record; a result is sent when requestCode >= 0)
                Start from = resultTo == null ? null : TOKENS.get(resultTo);
                if (from != null && from.uid != uid) from = null;
                return startActivityAs(uid, pid, callingPackage, intent, resolvedType, from != null && requestCode >= 0 ? resultTo : null, resultWho, requestCode,
                        from != null ? resultTo : null);
            } finally {
                Binder.restoreCallingIdentity(id);
            }
        }
        /** UserController.handleIncomingUser with one user: another user only with INTERACT_ACROSS_USERS(_FULL), and there is none */
        static void ownUser(int userId, String what) {
            if (userId == 0 || userId == android.os.UserHandle.USER_CURRENT || userId == android.os.UserHandle.USER_CURRENT_OR_SELF
                    || userId == android.os.UserHandle.getCallingUserId()) return;
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            for (String p : new String[] {android.Manifest.permission.INTERACT_ACROSS_USERS_FULL, android.Manifest.permission.INTERACT_ACROSS_USERS})
                if (checkComponentPermission(p, pid, uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED) throw new IllegalArgumentException("Invalid user " + userId);
            throw new SecurityException("Permission Denial: " + what + " asks to run as user " + userId + " but is calling from uid " + uid
                    + "; this requires android.permission.INTERACT_ACROSS_USERS_FULL");
        }
        static void ownPackage(String pkg) {   // assertPackageMatchesCallingUid
            Pm.Pkg k = pm.forUid(Binder.getCallingUid());
            if (pkg != null && k != null && !Broker.pm.ofUid(Binder.getCallingUid(), pkg)) throw new SecurityException("Package " + pkg + " does not belong to " + Binder.getCallingUid());
        }
        public int startActivityAsUser(IApplicationThread caller, String callingPackage, String featureId, Intent intent, String resolvedType, IBinder resultTo,
                String resultWho, int requestCode, int flags, android.app.ProfilerInfo profilerInfo, Bundle options, int userId) {
            ownUser(userId, "startActivityAsUser");
            return startActivity(caller, callingPackage, featureId, intent, resolvedType, resultTo, resultWho, requestCode, flags, profilerInfo, options);
        }
        /** ActivityStartController.startActivities: one after the other, the last on top; the first that fails ends it */
        public int startActivities(IApplicationThread caller, String callingPackage, String featureId, Intent[] intents, String[] resolvedTypes,
                IBinder resultTo, Bundle options, int userId) {
            ownPackage(callingPackage);
            ownUser(userId, "startActivities");
            if (intents == null) throw new NullPointerException("intents is null");
            if (resolvedTypes == null) throw new NullPointerException("resolvedTypes is null");
            if (intents.length != resolvedTypes.length) throw new IllegalArgumentException("intents are length different than resolvedTypes");
            int r = ActivityManager.START_SUCCESS;
            for (int i = 0; i < intents.length && r >= 0; i++) {
                if (intents[i] != null && intents[i].hasFileDescriptors()) throw new IllegalArgumentException("File descriptors passed in Intent");
                r = startActivity(caller, callingPackage, featureId, intents[i], resolvedTypes[i], i == 0 ? resultTo : null, null, -1, 0, null, null);
            }
            return r;
        }
        /** ATMS.startActivityIntentSender (startIntentSender[ForResult]): the PendingIntent sends, the result to the caller's activity */
        public int startActivityIntentSender(IApplicationThread caller, android.content.IIntentSender target, IBinder allowlistToken, Intent fillIn,
                String resolvedType, IBinder resultTo, String resultWho, int requestCode, int flagsMask, int flagsValues, Bundle options) {
            if (fillIn != null && fillIn.hasFileDescriptors()) throw new IllegalArgumentException("File descriptors passed in Intent");
            PendingIntents.Pir r = PendingIntents.pir(target);
            if (r == null) throw new IllegalArgumentException("Bad PendingIntent object");
            Start from = resultTo == null ? null : TOKENS.get(resultTo);
            if (from != null && from.uid != Binder.getCallingUid()) from = null;
            return r.sendInner(0, fillIn, resolvedType, null, null, options, flagsMask, flagsValues, from != null && requestCode >= 0 ? resultTo : null, resultWho, requestCode);
        }
        /** ATMS.getDeviceConfigurationInfo from the global configuration and the GLES version */
        public android.content.pm.ConfigurationInfo getDeviceConfigurationInfo() {
            Configuration c = config();
            android.content.pm.ConfigurationInfo i = new android.content.pm.ConfigurationInfo();
            i.reqTouchScreen = c.touchscreen; i.reqKeyboardType = c.keyboard; i.reqNavigation = c.navigation;
            if (c.navigation == Configuration.NAVIGATION_DPAD || c.navigation == Configuration.NAVIGATION_TRACKBALL) i.reqInputFeatures |= android.content.pm.ConfigurationInfo.INPUT_FEATURE_FIVE_WAY_NAV;
            if (c.keyboard != Configuration.KEYBOARD_UNDEFINED && c.keyboard != Configuration.KEYBOARD_NOKEYS) i.reqInputFeatures |= android.content.pm.ConfigurationInfo.INPUT_FEATURE_HARD_KEYBOARD;
            i.reqGlEsVersion = android.os.SystemProperties.getInt("ro.opengles.version", android.content.pm.FeatureInfo.GL_ES_VERSION_UNDEFINED);
            return i;
        }
        public int getLockTaskModeState() { return ActivityManager.LOCK_TASK_MODE_NONE; }   // nothing pins a task here
        /** ATMS: the thumbnail size of the configuration (recent tasks are the desktop's, the size is still the device's) */
        public android.graphics.Point getAppTaskThumbnailSize() {
            android.content.res.Resources r = android.content.res.Resources.getSystem();
            return new android.graphics.Point(r.getDimensionPixelSize(com.android.internal.R.dimen.thumbnail_width), r.getDimensionPixelSize(com.android.internal.R.dimen.thumbnail_height));
        }
        /** ATMS.registerScreenCaptureObserver (Activity.registerScreenCaptureCallback): kept per activity as ActivityRecord
         *  does. AOSP tells them when the system UI takes a screenshot (WMS.notifyScreenshotListeners); screenshots here are
         *  the desktop's, which tells no one, so they are kept and not called. */
        public void registerScreenCaptureObserver(IBinder token, android.app.IScreenCaptureObserver observer) {
            enforce(android.Manifest.permission.DETECT_SCREEN_CAPTURE, "registerScreenCaptureObserver");
            Start s = TOKENS.get(token);
            if (s != null) synchronized (s.captureObservers) { s.captureObservers.add(observer.asBinder()); }
        }
        public void unregisterScreenCaptureObserver(IBinder token, android.app.IScreenCaptureObserver observer) {
            enforce(android.Manifest.permission.DETECT_SCREEN_CAPTURE, "unregisterScreenCaptureObserver");
            Start s = TOKENS.get(token);
            if (s != null) synchronized (s.captureObservers) { s.captureObservers.remove(observer.asBinder()); }
        }
        /** no voice interaction session here */
        public String getVoiceInteractorPackageName(IBinder interactor) { return null; }
        /** enforceSystemHasVrFeature: no FEATURE_VR_MODE_HIGH_PERFORMANCE here */
        public void setVrThread(int tid) { throw new UnsupportedOperationException("VR mode not supported on this device!"); }
        /** one display (DEFAULT_DISPLAY), which takes any activity that resolves */
        public boolean isActivityStartAllowedOnDisplay(int displayId, Intent intent, String resolvedType, int userId) {
            ownUser(userId, "isActivityStartAllowedOnDisplay");
            long id = Binder.clearCallingIdentity();
            try { return displayId == android.view.Display.DEFAULT_DISPLAY && pm.resolveIntent(intent, resolvedType, 0, 0) != null; }
            finally { Binder.restoreCallingIdentity(id); }
        }
        public boolean isTaskMoveAllowedOnDisplay(int displayId) {
            if (displayId != android.view.Display.DEFAULT_DISPLAY) throw new IllegalArgumentException("There is no display with ID = " + displayId);
            return false;   // the desktop moves windows, not the app (DisplayContent.isTaskMoveAllowedOnDisplay: desktop windowing off)
        }
        /** ATMS.getTaskDescriptionIcon: only files of the user's recent images; none are kept here */
        public android.graphics.Bitmap getTaskDescriptionIcon(String path, int userId) {
            ownUser(userId, "getTaskDescriptionIcon");
            java.io.File legit = new java.io.File("/data/system_ce/" + userId + "/recent_images", new java.io.File(path).getName());
            if (!legit.getPath().equals(path) || !path.contains("_activity_icon_"))
                throw new IllegalArgumentException("Bad file path: " + path + " passed for userId " + userId);
            return null;
        }
        /** ATMS.moveTaskToFront needs REORDER_TASKS; the tasks are the desktop's windows, which raises them itself */
        public void moveTaskToFront(IApplicationThread t, String callingPackage, int taskId, int flags, Bundle options) {
            ownPackage(callingPackage);
            if (checkComponentPermission(android.Manifest.permission.REORDER_TASKS, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Permission Denial: moveTaskToFront() from pid=" + Binder.getCallingPid() + ", uid=" + Binder.getCallingUid()
                        + " requires android.permission.REORDER_TASKS");
            Start s = task(taskId);
            if (s != null) toFront(s, null);
        }
        /** ATMS.startActivityAsCaller (the choosers): as the one who started the calling activity. */
        public int startActivityAsCaller(IApplicationThread caller, String callingPackage, Intent intent, String resolvedType, IBinder resultTo, String resultWho,
                int requestCode, int flags, android.app.ProfilerInfo profilerInfo, Bundle options, boolean ignoreTargetSecurity, int userId) {
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            Start from = resultTo == null ? null : TOKENS.get(resultTo);
            if (from == null || from.uid != uid) throw new SecurityException("Called without a process token");
            if (checkComponentPermission(android.Manifest.permission.START_ACTIVITY_AS_CALLER, pid, uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("uid " + uid + " does not have android.permission.START_ACTIVITY_AS_CALLER");
            long id = Binder.clearCallingIdentity();
            try {
                return startActivityAs(from.callingUid, -1, from.callingPackage, intent, resolvedType, requestCode >= 0 ? resultTo : null, resultWho, requestCode, resultTo);
            } finally { Binder.restoreCallingIdentity(id); }
        }
        /**
         * ActivityTaskManagerService.startActivityAndWait (am start -W), shell only here: the start, then waiting as
         * ActivityTaskSupervisor.waitActivityVisibleOrLaunched until the activity is resumed (AOSP: drawn; LAUNCH_STATE_COLD
         * with a new process, else WARM) or its record is cleaned up because the process ended (LAUNCH_STATE_UNKNOWN, no
         * time). AOSP waits without limit; here at most 30 s, then timeout.
         */
        public android.app.WaitResult startActivityAndWait(IApplicationThread caller, String callingPackage, String featureId, Intent intent,
                String resolvedType, IBinder resultTo, String resultWho, int requestCode, int flags, android.app.ProfilerInfo profilerInfo,
                Bundle options, int userId) {
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            if (android.os.UserHandle.getAppId(uid) != android.os.Process.SHELL_UID) throw new SecurityException("startActivityAndWait: shell only");
            android.app.WaitResult w = new android.app.WaitResult();
            Start[] st = new Start[2];
            long t0 = SystemClock.uptimeMillis(), id = Binder.clearCallingIdentity();
            try { w.result = startActivityAs(uid, pid, callingPackage, intent, resolvedType, null, null, -1, null, st, options == null ? null : options.getString(ACTIVATION)); }
            finally { Binder.restoreCallingIdentity(id); }
            if (w.result < ActivityManager.START_SUCCESS || st[0] == null) return w;
            // AOSP's WaitInfo also matches activities the started one launches (its LaunchingState: trampolines)
            Start shown = null;
            for (long end = t0 + 30000; SystemClock.uptimeMillis() < end; ) {
                if (st[0].resumedAt > 0) shown = st[0];
                else for (Start x : TOKENS.values()) if (x.uid == st[0].uid && x.resumedAt >= t0) shown = x;
                if (shown != null || st[0].died) break;
                try { Thread.sleep(50); } catch (InterruptedException e) { break; }
            }
            w.who = (shown != null ? shown : st[0]).intent.getComponent();
            if (shown != null) {
                w.launchState = st[1] != null ? android.app.WaitResult.LAUNCH_STATE_COLD : android.app.WaitResult.LAUNCH_STATE_WARM;
                w.totalTime = Math.max(0, shown.resumedAt - t0);
            } else if (st[0].died) {
                w.launchState = android.app.WaitResult.LAUNCH_STATE_UNKNOWN; w.totalTime = android.app.WaitResult.INVALID_DELAY;
            } else w.timeout = true;
            return w;
        }
    }

    /** ActivityStarter for caller uid/pid (an app, or the creator of a PendingIntent): resolve, permission, launch. */
    static int startActivityAs(int uid, int pid, String callingPackage, Intent intent, String resolvedType) {
        return startActivityAs(uid, pid, callingPackage, intent, resolvedType, null, null, -1, null);
    }
    /** ActivityTaskManagerInternal.startActivitiesAsPackage: the intents as the package's uid, one after the other (the last on
     *  top); the first that fails ends it */
    static int startActivitiesAs(int uid, String pkg, String featureId, Intent[] intents, String[] resolvedTypes) {
        int r = ActivityManager.START_SUCCESS;
        for (int i = 0; i < intents.length && r >= 0; i++) r = startActivityAs(uid, -1, pkg, intents[i], resolvedTypes[i]);
        return r;
    }
    static int startActivityAs(int uid, int pid, String callingPackage, Intent intent, String resolvedType, IBinder resultTo, String resultWho, int requestCode,
            IBinder source) {
        return startActivityAs(uid, pid, callingPackage, intent, resolvedType, resultTo, resultWho, requestCode, source, null, null);
    }
    /** The options of a start by the command line: the desktop's activation token (XDG_ACTIVATION_TOKEN) for its window. */
    static final String ACTIVATION = "ahl.activation";
    static Start newest(java.util.function.Predicate<Start> p) {
        Start n = null;
        for (Start x : TOKENS.values()) if (!x.died && p.test(x) && (n == null || x.resumedAt > n.resumedAt)) n = x;
        if (n == null) for (Start x : PENDING.values()) if (x.ai != null && p.test(x)) n = x;   // its process starts
        return n;
    }
    /** The activity itself, also if an alias of it was started (ActivityRecord.mActivityComponent). */
    static String activity(ActivityInfo a) { return a.targetActivity != null ? a.targetActivity : a.name; }
    static boolean same(ActivityInfo a, ActivityInfo b) { return a.packageName.equals(b.packageName) && activity(a).equals(activity(b)); }
    /** An activity is gone: it leaves its task, the one now on top is uncovered (Tasks.settle). */
    static void gone(Start s) {
        Tasks.Task t = s.task;
        Tasks.remove(s);
        Tasks.settle(t);
    }

    /** ActivityStarter.deliverNewIntent: NewIntentItem (resumed if it is), its task's window to the front */
    static void deliver(Start there, Intent full, String callingPackage, int uid, String activation) {
        UriGrants.grantFromIntent(uid, full, there.uid, there.pkg.name);
        withProcess(there.pkg, there.proc, t -> {
            if (full != null) {
                ClientTransaction ct = new ClientTransaction(t);
                java.util.List<com.android.internal.content.ReferrerIntent> l = new ArrayList<>();
                l.add(new com.android.internal.content.ReferrerIntent(full, callingPackage));
                ct.addTransactionItem(new android.app.servertransaction.NewIntentItem(there.token, l, !there.hidden));
                t.scheduleTransaction(ct);
            }
            Windows.raise(pid(there), there.token, activation);
        });
    }
    /** ActivityStarter.sendNewTaskResultRequestIfNeeded and the other cancelled results: RESULT_CANCELED to the caller now */
    static void cancelResult(IBinder resultTo, String resultWho, int requestCode) {
        AppWidgets.resultSent(resultTo, resultWho, requestCode);
        Start to = resultTo == null ? null : TOKENS.get(resultTo);
        IApplicationThread t = to == null ? null : PROCS.get(to.proc);
        if (t == null) return;
        ClientTransaction ct = new ClientTransaction(t);
        java.util.List<android.app.ResultInfo> r = new java.util.ArrayList<>();
        r.add(new android.app.ResultInfo(resultWho, requestCode, android.app.Activity.RESULT_CANCELED, null));
        ct.addTransactionItem(new android.app.servertransaction.ActivityResultItem(resultTo, r));
        try { t.scheduleTransaction(ct); D.log("broker: result cancelled to " + to.ai.name + " (request " + requestCode + ")"); }
        catch (RemoteException e) { D.log("broker: result not delivered: " + e); }
    }

    /** started (if not null): [0] the activity record (a new one, or the one that was there), [1] non-null if it starts a new process */
    static int startActivityAs(int uid, int pid, String callingPackage, Intent intent, String resolvedType, IBinder resultTo, String resultWho, int requestCode,
            IBinder source, Start[] started, String activation) {
        return startActivityAs(uid, pid, callingPackage, intent, resolvedType, resultTo, resultWho, requestCode, source, started, activation, null);
    }
    /**
     * ActivityStarter.startActivityInner (inTask: IAppTask.startActivity). The launch flags from the launch mode and the
     * document mode (setInitialState, computeLaunchingTaskFlags), the task to reuse (resolveReusableTask: findTask, for
     * singleInstance findActivity) or the target task (computeTargetTask), then in it what the flags ask (recycleTask,
     * complyActivityFlags: CLEAR_TASK, CLEAR_TOP, singleTask/singleInstance, REORDER_TO_FRONT, the task's own root),
     * deliverToCurrentTopIfNeeded (singleTop), and else the new activity on top of the target task or in a new task.
     */
    static int startActivityAs(int uid, int pid, String callingPackage, Intent intent, String resolvedType, IBinder resultTo, String resultWho, int requestCode,
            IBinder source, Start[] started, String activation, Tasks.Task inTask) {
        long t0 = System.nanoTime();
        // SystemUI's MediaProjectionPermissionActivity: the desktop's screen cast dialog (ScreenCapture)
        if (ScreenCapture.consent(uid, callingPackage, intent, resultTo, resultWho, requestCode)) return ActivityManager.START_SUCCESS;
        // the system's AppWidgetConfigActivityProxy (package android): a widget's configuration activity for its host (AppWidgets)
        if (AppWidgets.configProxy(uid, intent, resultTo, resultWho, requestCode)) return ActivityManager.START_SUCCESS;
        ResolveInfo ri = pm.resolveIntent(intent, resolvedType, PackageManager.MATCH_DEFAULT_ONLY, 0);
        if (ri == null && intent.getComponent() != null) ri = pm.resolveIntent(intent, resolvedType, 0, 0);
        if (ri == null) return ActivityManager.START_INTENT_NOT_RESOLVED;
        ActivityInfo ai = ri.activityInfo;
        // ActivityTaskSupervisor.checkStartAnyActivityPermission: exported + android:permission of the activity
        if (checkComponentPermission(ai.permission, pid, uid, 0, ai.applicationInfo.uid, ai.exported) != PackageManager.PERMISSION_GRANTED) {
            D.log("broker: startActivity " + ai.name + " denied for uid " + uid);
            return ActivityManager.START_PERMISSION_DENIED;
        }
        // ActivityTaskSupervisor.getActionRestrictionForCallingPackage, its CALL entry (Telecom's UserCallActivity has no
        // permission of its own): a caller that asks for CALL_PHONE and does not hold it may not start a call
        if (Intent.ACTION_CALL.equals(intent.getAction())) {
            Pm.Pkg k = callingPackage != null ? pm.byName.get(callingPackage) : pm.forUid(uid);
            if (k != null && k.p != null && k.p.requestedPermissions.contains(android.Manifest.permission.CALL_PHONE)
                    && checkComponentPermission(android.Manifest.permission.CALL_PHONE, pid, uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED) {
                D.log("broker: startActivity " + intent + " denied for uid " + uid + ": revoked permission " + android.Manifest.permission.CALL_PHONE);
                return ActivityManager.START_PERMISSION_DENIED;
            }
        }
        if (DesktopOpen.target(ai)) {   // the desktop's own programs: no activity here
            UriGrants.grantFromIntent(uid, intent, ai.applicationInfo.uid, ai.packageName);
            D.log("broker: startActivity " + intent + " from uid " + uid + " -> the desktop");
            DesktopOpen.start(ai, intent, resolvedType, uid);
            return ActivityManager.START_SUCCESS;
        }
        Intent full = new Intent(intent).setComponent(new ComponentName(ai.packageName, ai.name));
        Start src = source == null ? null : TOKENS.get(source);
        if (src != null && !Tasks.live(src)) src = null;
        Start s = new Start();
        s.seq = SEQ.getAndIncrement(); s.t0 = t0; s.pkg = pm.byName.get(ai.packageName); s.ai = ai; s.uid = s.pkg.uid;
        s.callingPackage = callingPackage; s.callingUid = uid; s.proc = procName(ai);
        s.resultTo = resultTo; s.resultWho = resultWho; s.requestCode = requestCode;
        if (src != null && (intent.getFlags() & Intent.FLAG_ACTIVITY_FORWARD_RESULT) != 0 && s.resultTo == null) {   // the source's result goes to its caller from here
            s.resultTo = src.resultTo; s.resultWho = src.resultWho; s.requestCode = src.requestCode;
            src.resultTo = null;
        }
        int mode = ai.launchMode, userId = android.os.UserHandle.getUserId(s.uid);
        boolean singleInstance = mode == ActivityInfo.LAUNCH_SINGLE_INSTANCE, singleTask = mode == ActivityInfo.LAUNCH_SINGLE_TASK,
                perTask = mode == ActivityInfo.LAUNCH_SINGLE_INSTANCE_PER_TASK;
        // setInitialState
        int f = full.getFlags();
        if ((f & Intent.FLAG_ACTIVITY_NEW_DOCUMENT) != 0 && (singleInstance || singleTask)) f &= ~(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        else if (ai.documentLaunchMode == ActivityInfo.DOCUMENT_LAUNCH_INTO_EXISTING || ai.documentLaunchMode == ActivityInfo.DOCUMENT_LAUNCH_ALWAYS) f |= Intent.FLAG_ACTIVITY_NEW_DOCUMENT;
        else if (ai.documentLaunchMode == ActivityInfo.DOCUMENT_LAUNCH_NEVER && (!perTask || (f & Intent.FLAG_ACTIVITY_NEW_DOCUMENT) != 0))
            f &= ~(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        if (perTask) f |= Intent.FLAG_ACTIVITY_NEW_TASK;
        if (s.resultTo != null && (f & Intent.FLAG_ACTIVITY_NEW_TASK) != 0) {   // sendNewTaskResultRequestIfNeeded
            cancelResult(s.resultTo, s.resultWho, s.requestCode);
            s.resultTo = null;
        }
        if ((f & Intent.FLAG_ACTIVITY_NEW_DOCUMENT) != 0 && s.resultTo == null) f |= Intent.FLAG_ACTIVITY_NEW_TASK;
        if ((f & Intent.FLAG_ACTIVITY_NEW_TASK) != 0 && ai.documentLaunchMode == ActivityInfo.DOCUMENT_LAUNCH_ALWAYS) f |= Intent.FLAG_ACTIVITY_MULTIPLE_TASK;
        // computeLaunchingTaskFlags
        boolean adding = false;
        if (inTask != null && src == null) {
            if (Tasks.root(inTask) == null) {
                int of = Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK | Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_RETAIN_IN_RECENTS;
                f = (f & ~of) | (inTask.intent.getFlags() & of);
                adding = true;
            } else adding = (f & Intent.FLAG_ACTIVITY_NEW_TASK) == 0;
        } else {
            inTask = null;
            if (src == null) f |= Intent.FLAG_ACTIVITY_NEW_TASK;
            else if (src.ai.launchMode == ActivityInfo.LAUNCH_SINGLE_INSTANCE || singleInstance || singleTask) f |= Intent.FLAG_ACTIVITY_NEW_TASK;
        }
        full.setFlags(f);
        s.intent = full;
        // resolveReusableTask
        Tasks.Task reused = null;
        boolean existing = ((f & Intent.FLAG_ACTIVITY_NEW_TASK) != 0 && (f & Intent.FLAG_ACTIVITY_MULTIPLE_TASK) == 0) || singleInstance || singleTask;
        if (existing && inTask == null && s.resultTo == null) {
            if (singleInstance) { Start a = Tasks.findActivity(ai, userId); reused = a == null ? null : a.task; }
            else reused = Tasks.findTask(ai, full, userId);
            if (reused != null && perTask && !Tasks.component(Tasks.root(reused)).equals(Tasks.component(s))) reused = null;
        }
        // computeTargetTask
        Tasks.Task target = reused;
        if (target == null) {
            if (s.resultTo == null && inTask == null && !adding && (f & Intent.FLAG_ACTIVITY_NEW_TASK) != 0) target = null;
            else if (src != null) target = src.task;
            else if (inTask != null) target = inTask;
        }
        Start targetTop = target == null ? null : Tasks.top(target);
        if (targetTop != null && singleInstance && src != null && target == src.task) {   // into its source's task (for a result)
            Start a = Tasks.findActivity(ai, userId);
            if (a != null && a.task != target) Tasks.finish(java.util.List.of(a), "redundant singleInstance");
        }
        if (targetTop != null) {
            // recycleTask
            boolean movedToFront = !Tasks.isFront(target);
            Tasks.toFront(target);
            Start movedToTop = null;
            // complyActivityFlags
            Start reusedTop = reused != null ? Tasks.top(reused) : null;
            boolean resetTask = reusedTop != null && (f & Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED) != 0;
            Start delivered = null;
            if ((f & (Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK)) == (Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK)) {
                Tasks.clearTask(target);
                target.intent = null;   // setIntent(mStartActivity) once it is added
                adding = true;
            } else if ((f & Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0 || Tasks.intoExisting(f) || singleInstance || singleTask || perTask) {
                int[] n = new int[1];
                Start x = Tasks.clearTop(target, ai, f, n);
                if (x != null && !x.finishing) {
                    if (n[0] > 0) movedToTop = x;
                    if (Tasks.isRoot(x)) Tasks.setIntent(target, s);
                    delivered = x;
                } else adding = true;
            } else if (!adding && (f & Intent.FLAG_ACTIVITY_REORDER_TO_FRONT) != 0) {
                Start x = Tasks.inHistory(target, ai);
                if (x != null) {
                    if (Tasks.moveToTop(x)) movedToTop = x;
                    delivered = x;
                } else adding = true;
            } else if (Tasks.component(s).equals(target.realActivity)) {
                if (target == inTask) { /* nothing */ }
                else if (((f & Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0 || mode == ActivityInfo.LAUNCH_SINGLE_TOP)
                        && Tasks.component(targetTop).equals(Tasks.component(s)) && s.resultTo == null) {
                    if (Tasks.isRoot(targetTop)) Tasks.setIntent(target, s);
                    delivered = targetTop;
                } else if (!target.sameIntentFilter(s)) adding = true;
                else if (reusedTop == null) adding = true;
            } else if (!resetTask) adding = true;
            if (!adding) {
                Start top = movedToTop != null ? movedToTop : Tasks.top(target);
                if (delivered != null) deliver(delivered, full, callingPackage, uid, activation);
                else if (top != null) deliver(top, null, callingPackage, uid, activation);
                Tasks.settle(target);
                if (started != null) started[0] = top;
                D.log("broker: startActivity " + intent + " from uid " + uid + " -> task " + target.id + (delivered != null ? ", new intent to " + delivered.ai.name : ", to the front"));
                return movedToFront ? ActivityManager.START_TASK_TO_FRONT : ActivityManager.START_DELIVERED_TO_TOP;
            }
        } else adding = true;
        // deliverToCurrentTopIfNeeded
        java.util.List<Tasks.Task> order = Tasks.ordered();
        Start front = order.isEmpty() ? null : Tasks.top(order.get(0));
        if (front != null && front.token != null && Tasks.component(front).equals(Tasks.component(s)) && front.uid == s.uid
                && ((f & Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0 || mode == ActivityInfo.LAUNCH_SINGLE_TOP)) {
            if (s.resultTo != null) cancelResult(s.resultTo, s.resultWho, s.requestCode);
            deliver(front, full, callingPackage, uid, activation);
            if (started != null) started[0] = front;
            D.log("broker: startActivity " + intent + " from uid " + uid + " -> " + front.ai.name + " is on top, new intent");
            return ActivityManager.START_DELIVERED_TO_TOP;
        }
        boolean newTask = target == null;
        if (target == null) target = Tasks.create(s);
        else if (target.intent == null) Tasks.setIntent(target, s);
        Start under = Tasks.top(target);
        Tasks.add(target, s);
        Tasks.toFront(target);
        s.taskIntent = target.intent;
        // in the task of an activity of another process: on the desktop its toplevel is a child of that one's (WindowLayer:
        // xdg-foreign), as Android shows it over that one in its task
        if (under != null && under.token != null && !under.proc.equals(s.proc)) s.taskParent = under.token;
        UriGrants.grantFromIntent(uid, intent, s.uid, s.pkg.name);   // ActivityStarter: the intent's Uri grants to the target
        if (started != null) started[0] = s;
        String where;
        synchronized (PROCS) {
            if (PROCS.containsKey(s.proc) || STARTING.containsKey(s.proc)) where = "process " + s.proc;
            else {   // a new process with this activity (attachApplication launches it)
                PENDING.put(s.seq, s); STARTING.put(s.proc, s);
                startProcess(s);
                where = "new process seq " + s.seq;
                if (started != null) started[1] = s;
                s = null;
            }
        }
        if (s != null) { Start st = s; withProcess(st.pkg, st.proc, t -> launch(t, st)); }
        D.log("broker: startActivity " + intent + " from uid " + uid + " pid " + pid + " -> " + where + ", task " + target.id + (newTask ? " (new)" : "") + " (" + D.ms(t0) + " ms)");
        return ActivityManager.START_SUCCESS;
    }

    /** Starts app processes: the parent-death signal of an app sandbox (box.sh) refers to the thread that forked it. */
    static final java.util.concurrent.ExecutorService LAUNCHER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "process-launcher"));

    /** New app process, forked from the app's zygote (ahl.Zygote). Its pid in the app's own pid namespace (it does not see
     *  the host's processes) is known once it is forked; its pid as this process sees it, which callers' Binder.getCallingPid()
     *  is (unique as Android pids are, never the broker's own: checkComponentPermission MY_PID), once it attaches. */
    static void startProcess(Start s) {
        if (s.codePkg != null) STARTED.put(s.seq, s);
        else if (AppConfig.get(s.pkg.name, "debug") != null) Recording.started(s.pkg);
        Zygote.fork(s, s.codePkg != null ? s.pkg.name + "." + s.uid : s.pkg.name);   // isolated: own log next to the app's
        if (!s.pkg.started) Zygote.IDLE.execute(() -> pm.started(s.pkg));
    }

    /**
     * As ActivityManagerService.appDiedLocked/handleAppDiedLocked: the process is forgotten (process record, its activity
     * records, providers it published), so the next start begins a new process. After a crash (handleApplicationCrash)
     * the user is told as by AppErrors' dialog "APP has stopped" - here as a desktop notification (no SystemUI).
     */
    static void processDied(Start s, int exitCode) {
        java.util.List<Start> gone = new ArrayList<>();
        synchronized (PROCS) {
            if (ATTACHED.remove(s.pid, s)) {
                PROC_OF_PID.remove(s.pid);
                if (ATTACHED.values().stream().noneMatch(x -> x.proc.equals(s.proc))) PROCS.remove(s.proc);   // not a newer one of that name
            }
            STARTING.remove(s.proc, s); PENDING.remove(s.seq);
            TOKENS.values().removeIf(x -> { boolean m = x == s || (s.thread != null && x.thread == s.thread); if (m) gone.add(x); return m; });
        }
        for (Start x : gone) gone(x);
        for (Start x : gone) { if (!x.died && x.resumedAt > 0) UsageLog.event(x, false); x.died = true; }
        s.died = true;
        if (s.thread != null) PUBLISHER.entrySet().removeIf(e -> { boolean m = e.getValue() == s.thread; if (m) PUBLISHED.remove(e.getKey()); return m; });
        if (s.pid > 0) {
            PROVIDER_USES.removeIf(u -> u.pid == s.pid);
            if (s.instrument != null) Instrument.died(s);
            BroadcastQueue.processDied(s);
            ActiveServices.processDied(s);
            boolean last = ATTACHED.values().stream().noneMatch(x -> x.uid == s.uid);
            if (last) UidObservers.gone(s.uid);
            for (Broker.Died d : Broker.ON_PROCESS_DIED) try { d.processDied(s.uid, s.pid, last); } catch (RuntimeException e) { D.log("broker: " + android.util.Log.getStackTraceString(e)); }
        }
        Life.changed();
        android.app.ApplicationErrorReport.ParcelableCrashInfo c = CRASHED.remove(s.uid);
        D.log("broker: process " + s.proc + " pid " + s.pid + " uid " + s.uid + " ended (exit " + exitCode + ")"
                + (c != null ? " after a crash" : "") + ", " + gone.size() + " activity record(s) removed");
        if (s.codePkg == null && (c != null || !s.killed && exitCode != 0 && !gone.isEmpty())) ended(s.pkg, exitCode, c);
    }
    static final Map<Integer, Long> LAST_ACTIVE = new ConcurrentHashMap<>();
    /** One of the uid's activities is resumed or on its way there. */
    /** OomAdjuster: a process with an instrumentation is in the foreground state with all capabilities. */
    static boolean uidInstrumented(int uid) { return ATTACHED.values().stream().anyMatch(s -> s.uid == uid && !s.died && s.instrument != null); }
    static boolean uidResumed(int uid) { return TOKENS.values().stream().anyMatch(s -> s.uid == uid && !s.died && !s.paused); }
    /** UidRecord not idle (ActivityManagerConstants.BACKGROUND_SETTLE_TIME after the foreground): a resumed activity or a
     *  foreground service, now or within the last minute. */
    static boolean uidActive(int uid) {
        Long t = LAST_ACTIVE.get(uid);
        return uidResumed(uid) || ActiveServices.foreground(uid) || uidInstrumented(uid) || (t != null && SystemClock.elapsedRealtime() - t < backgroundSettleTime());
    }
    /** OomAdjuster's PROCESS_CAPABILITY_FOREGROUND_CAMERA/_MICROPHONE as AppOpsUidStateTracker sees them: a visible activity or a
     *  foreground service (any: no service types here), now or within TOP_STATE_SETTLE_TIME/FG_SERVICE_STATE_SETTLE_TIME. */
    static boolean uidForeground(int uid) {
        Long t = LAST_ACTIVE.get(uid);
        return uidResumed(uid) || Windows.shownByUid(uid) || ActiveServices.foreground(uid) || uidInstrumented(uid) || (t != null && SystemClock.elapsedRealtime() - t < 5000);
    }
    /** The developer settings' activity_manager_constants, as ActivityManagerConstants reads it. */
    static long backgroundSettleTime() {
        String c = settings != null ? settings.global("activity_manager_constants") : null;
        for (String kv : c != null ? c.split(",") : new String[0])
            if (kv.startsWith("background_settle_time=")) try { return Long.parseLong(kv.substring(23).trim()); } catch (NumberFormatException e) { /* default */ }
        return 60 * 1000;
    }
    /** An app ended by itself although it had a window: the starter's window tells it (APP_ENDED), else a notification. */
    static void ended(Pm.Pkg k, int exitCode, android.app.ApplicationErrorReport.ParcelableCrashInfo c) {
        Pm.Pkg st = pm.byName.get(AppConfig.STARTER);
        if (st == null || !uidResumed(st.uid)) { crashNotice(k.name, exitCode, c); return; }
        Intent i = new Intent(AppConfig.STARTER + ".APP_ENDED").setPackage(st.name).putExtra("package", k.name)
                .putExtra("exit_code", c != null ? 10 : exitCode);   // an uncaught exception: RuntimeInit kills it, System.exit(10) is not reached
        if (c == null && exitCode > 128) i.putExtra("signal", exitCode - 128);
        i.putExtra("open_logs", new android.app.PendingIntent(PendingIntents.get(ActivityManager.INTENT_SENDER_ACTIVITY, "android", null, null, 0,
                new Intent[] {new Intent(Intent.ACTION_VIEW, android.net.Uri.fromParts("package", k.name, null)).setComponent(new ComponentName(DesktopOpen.PKG, DesktopOpen.LOGS))},
                null, android.app.PendingIntent.FLAG_IMMUTABLE, null, 0, android.os.Process.SYSTEM_UID)));
        BroadcastQueue.broadcast(null, i, null, null, 0, null, null, null, null, null, false, false, android.os.Process.SYSTEM_UID, android.os.Process.myPid(), 0);
    }
    /** AppErrors' crash dialog text (framework-res aerr_application: "%1$s has stopped") with the exception as body. */
    static void crashNotice(String pkg, int exitCode, android.app.ApplicationErrorReport.ParcelableCrashInfo c) {
        DesktopNotifications.HANDLER.post(() -> {
            try {
                android.content.Context ctx = D.systemContext();
                CharSequence label = ctx.createPackageContext(pkg, 0).getApplicationInfo().loadLabel(ctx.getPackageManager());
                android.app.Notification n = new android.app.Notification.Builder(ctx, "crash")
                        .setContentTitle(ctx.getString(com.android.internal.R.string.aerr_application, label))
                        .setContentText(c == null ? (exitCode > 128 ? "signal " + (exitCode - 128) : "exit code " + exitCode)
                                : c.exceptionClassName + (c.exceptionMessage != null ? ": " + c.exceptionMessage : "")).build();
                DesktopNotifications.show("crash|" + pkg, label.toString(), null, n);
            } catch (Throwable e) { D.log("broker: crash notice for " + pkg + " not shown: " + e); }
        });
    }

    static final class Acc extends android.app.IActivityClientController.Stub {
        /** window layer <-> broker (ahl.WindowLayer.linkTask): an activity's toplevel handle, its task parent's handle */
        static final int TASK_WINDOW_SET = IBinder.LAST_CALL_TRANSACTION, TASK_WINDOW_PARENT = IBinder.LAST_CALL_TRANSACTION - 1,
                TASK_BELOW = IBinder.LAST_CALL_TRANSACTION - 2;   // the activity below in its task, if it is in this process
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            if (code == TASK_WINDOW_SET || code == TASK_WINDOW_PARENT || code == TASK_BELOW) {
                Start s = TOKENS.get(d.readStrongBinder());
                if (s != null && s.uid != Binder.getCallingUid()) s = null;   // only for the caller's own activities
                if (code == TASK_WINDOW_SET) { if (s != null) s.wlHandle = d.readString(); return true; }
                if (code == TASK_BELOW) {
                    Start b = s == null ? null : s.below;
                    r.writeStrongBinder(b != null && b.thread == s.thread ? b.token : null);
                    return true;
                }
                Start p = s == null || s.taskParent == null ? null : TOKENS.get(s.taskParent);
                while (p != null && p.wlHandle == null) p = p.below;   // in the toplevel of the activity below it
                if (r != null) r.writeString(p == null ? null : p.wlHandle);
                return true;
            }
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        /** ActivityClientController.overridePendingTransition: the app's custom activity animation for the next transition;
         *  activities here are desktop windows without transition animations, so there is nothing to apply */
        public void overridePendingTransition(IBinder token, String pkg, int enterAnim, int exitAnim, int backgroundColor) {}
        void report(String what, IBinder token) {
            Start s = TOKENS.get(token);
            D.log("broker: " + what + " " + (s == null ? "?" : s.ai.name + " " + D.ms(s.t0) + " ms after startActivity")
                    + " from uid " + Binder.getCallingUid() + " pid " + Binder.getCallingPid());
        }
        public void activityIdle(IBinder token, Configuration c, boolean stop) { report("activityIdle", token); BroadcastQueue.bootCompleted(); }
        public void activityResumed(IBinder token, boolean splash) { report("activityResumed", token); Start s = TOKENS.get(token); if (s != null) { s.resumedAt = SystemClock.uptimeMillis(); s.paused = s.stopped = false; UsageLog.event(s, true); if (AppConfig.recorded) Recording.resumed(s); if (HostHardware.nfc) Nfc.activity(); } }
        public void activityTopResumedStateLost(IBinder token) { report("activityTopResumedStateLost", token); }
        public void activityPaused(IBinder token) { report("activityPaused", token); Start s = TOKENS.get(token); if (s != null) { UsageLog.event(s, false); s.resumedAt = 0; s.paused = true; LAST_ACTIVE.put(s.uid, SystemClock.elapsedRealtime()); if (HostHardware.nfc) Nfc.activity(); } }
        public void activityDestroyed(IBinder token) { report("activityDestroyed", token); }
        /** Activity.recreate: the app relaunches it itself, activityRelaunched ends it (ActivityRecord.startRelaunching:
         *  only the window manager's count of relaunches in flight, which has no counterpart here) */
        public void activityLocalRelaunch(IBinder token) { report("activityLocalRelaunch", token); }
        public void activityRelaunched(IBinder token) { report("activityRelaunched", token); }
        /** ActivityRecord.activityStopped: stopped, with the state it saved (setSavedState: what a relaunch gets) */
        public void activityStopped(IBinder token, Bundle b, android.os.PersistableBundle p, android.app.HandoffActivityData h, CharSequence d) {
            report("activityStopped", token);
            Start s = TOKENS.get(token);
            if (s != null) { s.stopped = true; s.savedState = b; s.persistentState = p; }
        }
        /** ActivityRecord.isDestroyable, destroyImmediately: an activity that is stopped, covered in its task and has saved its
         *  state is destroyed (not finished); uncovered again it is launched anew with that state (Tasks.lifecycle). */
        public boolean releaseActivityInstance(IBinder token) {
            Start s = TOKENS.get(token);
            if (s == null || s.finishing || s.died || s.released || s.task == null || Tasks.top(s.task) == s || !s.hidden || !s.stopped || s.savedState == null) return false;
            IApplicationThread t = PROCS.get(s.proc);
            if (t == null) return false;
            report("releaseActivityInstance", token);
            s.released = true;
            ClientTransaction ct = new ClientTransaction(t);
            ct.addTransactionItem(new android.app.servertransaction.DestroyActivityItem(token, false));
            try { t.scheduleTransaction(ct); } catch (RemoteException e) { return false; }
            return true;
        }
        public void reportSizeConfigurations(IBinder token, android.window.SizeConfigurationBuckets b) {}
        public boolean willActivityBeVisible(IBinder token) { return true; }
        /** ActivityRecord.isTopOfTask: the top activity of its task (Tasks) */
        public boolean isTopOfTask(IBinder token) { Start s = TOKENS.get(token); return s != null && s.task != null && Tasks.top(s.task) == s; }
        /** ActivityClientController.moveActivityTaskToBack (Activity.moveTaskToBack): every activity here is its task's root
         *  (getTaskForActivity), so nonRoot does not matter; the task goes to the back as the desktop does it: its window is
         *  minimized (Windows.minimize; the window layer stops its activities when the desktop confirms, W1). */
        public boolean moveActivityTaskToBack(IBinder token, boolean nonRoot) {
            Start s = TOKENS.get(token);
            if (s == null || s.uid != Binder.getCallingUid() || s.died) return false;
            if (!nonRoot && !Tasks.isRoot(s)) return false;   // ActivityClientController: only the root moves its task unless nonRoot
            report("moveActivityTaskToBack", token);
            Windows.minimize(pid(s), token);
            return true;
        }
        /** There is no keyguard (the desktop has its own lock screen, where no window of ours is seen): not locked. */
        public void dismissKeyguard(IBinder token, com.android.internal.policy.IKeyguardDismissCallback cb, CharSequence message) throws RemoteException { if (cb != null) cb.onDismissSucceeded(); }
        public int getDisplayId(IBinder token) { return android.view.Display.DEFAULT_DISPLAY; }
        /** Kept per activity as ActivityRecord does; a desktop window is resizable and never rotates, so it only reads back
         *  (as for an activity in a freeform window). */
        public void setRequestedOrientation(IBinder token, int o) { Start s = TOKENS.get(token); if (s != null) s.orientation = o; }
        public int getRequestedOrientation(IBinder token) {
            Start s = TOKENS.get(token);
            if (s != null && s.orientation != null) return s.orientation;
            return s != null && s.ai != null ? s.ai.screenOrientation : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        }
        public int getTaskForActivity(IBinder token, boolean onlyRoot) { Start s = TOKENS.get(token); return s == null || s.task == null || (onlyRoot && !Tasks.isRoot(s)) ? -1 : s.task.id; }
        public String getCallingPackage(IBinder token) { Start s = TOKENS.get(token); return s == null ? null : s.callingPackage; }
        /** activity transitions: none on the desktop (its window manager animates) */
        public void overrideActivityTransition(IBinder token, boolean open, int enter, int exit, int background) {}
        public void clearOverrideActivityTransition(IBinder token, boolean open) {}
        public String getLaunchedFromPackage(IBinder token) { Start s = TOKENS.get(token); return s == null ? null : s.callingPackage; }
        public int getLaunchedFromUid(IBinder token) { Start s = TOKENS.get(token); return s == null ? -1 : s.callingUid; }
        /** the task's icon is its window's icon on the desktop (the app's window layer reads it from the activity) */
        public void setTaskDescription(IBinder token, android.app.ActivityManager.TaskDescription td) {
            Start s = TOKENS.get(token);
            if (s != null && s.uid == Binder.getCallingUid() && !s.died) Windows.icon(pid(s), token);
        }
        /** ActivityClientController.convertFromTranslucent/convertToTranslucent (Activity.setTranslucent): ActivityRecord.setOccludesParent,
         *  true if that changed it. Then the app's window layer shows the activity accordingly (Windows TRANSLUCENT). */
        public boolean convertFromTranslucent(IBinder token) { return occlude(token, true); }
        public boolean convertToTranslucent(IBinder token, Bundle options) { return occlude(token, false); }
        boolean occlude(IBinder token, boolean o) {
            Start s = TOKENS.get(token);
            if (s == null || s.uid != Binder.getCallingUid() || s.died) return false;
            boolean changed = occludes(s) != o;
            s.occludes = o;
            report((o ? "convertFromTranslucent" : "convertToTranslucent") + (changed ? "" : " (no change)"), token);
            if (changed) Windows.translucent(pid(s), token, !o);
            return changed;
        }
        public void setRecentsScreenshotEnabled(IBinder token, boolean enabled) {}   // no recents screen with screenshots
        public void setTurnScreenOn(IBinder token, boolean on) {}                      // nor is its screen
        public void setShowWhenLocked(IBinder token, boolean show) {}                  // the desktop's lock screen is not Android's
        public void reportActivityFullyDrawn(IBinder token, boolean restored) {}       // launch metrics (ActivityMetricsLogger): not kept
        /** As ActivityRecord.finishIfPossible: the activity is destroyed (the client cycles through pause and stop).
         *  Results to the caller (startActivityForResult) and the task stack are not built. */
        /** ActivityRecord.sendResult of a finishing activity started for a result: ActivityResultItem to the activity
         *  that asked (ActivityThread pauses, delivers onActivityResult, resumes it), if it still exists. */
        static void sendResult(Start s, int code, Intent data) {
            if (s.resultTo != null) sendResult(s.resultTo, s.resultWho, s.requestCode, s.uid, s.ai.name, code, data);
        }
        /** the result of from (uid) to the activity resultTo */
        static void sendResult(IBinder resultTo, String resultWho, int requestCode, int uid, String from, int code, Intent data) {
            AppWidgets.resultSent(resultTo, resultWho, requestCode);
            Start to = TOKENS.get(resultTo);
            IApplicationThread t = to == null ? null : PROCS.get(to.proc);
            if (t == null) return;
            ClientTransaction ct = new ClientTransaction(t);
            java.util.List<android.app.ResultInfo> r = new java.util.ArrayList<>();
            UriGrants.grantFromIntent(uid, data, to.uid, to.pkg.name);   // ActivityRecord.sendResult: the result's Uri grants
            r.add(new android.app.ResultInfo(resultWho, requestCode, code, data));
            if (to.released) {   // ActivityRecord.addResultLocked: delivered with its launch
                if (to.pendingResults == null) to.pendingResults = new java.util.ArrayList<>();
                to.pendingResults.addAll(r);
                D.log("broker: result " + code + " of " + from + " to " + to.ai.name + " kept for its relaunch");
                return;
            }
            ct.addTransactionItem(new android.app.servertransaction.ActivityResultItem(resultTo, r));
            try { t.scheduleTransaction(ct); D.log("broker: result " + code + " of " + from + " to " + to.ai.name + " (request " + requestCode + ")"); }
            catch (RemoteException e) { D.log("broker: result not delivered: " + e); }
        }
        public boolean finishActivity(IBinder token, int code, Intent data, int finishTask) {
            Start s = TOKENS.get(token);
            if (s == null) return false;
            IApplicationThread t = PROCS.get(s.proc);
            if (t == null) return false;
            report("finishActivity", token);
            Start gone = TOKENS.remove(token);
            gone(s);
            Life.changed();
            if (gone != null && !gone.paused) LAST_ACTIVE.put(gone.uid, SystemClock.elapsedRealtime());   // finished from the foreground
            ClientTransaction ct = new ClientTransaction(t);
            ct.addTransactionItem(new android.app.servertransaction.DestroyActivityItem(token, true));
            try { t.scheduleTransaction(ct); } catch (RemoteException e) { return false; }
            sendResult(s, code, data);
            return true;
        }

        /** ActivityClientController.onBackPressed (Activity.onBackPressed of a task's root): AOSP moves the task to the
         *  back instead only for a main activity the home screen launched; no process is the home here (the desktop's
         *  launcher starts apps through the shell), so as for any other launch source the activity is asked to finish. */
        public void onBackPressed(IBinder token, android.app.IRequestFinishCallback cb) {
            if (TOKENS.get(token) == null) return;
            try { cb.requestFinish(); } catch (RemoteException e) { D.log("broker: onBackPressed: " + e); }
        }
        /** Task.shouldUpRecreateTaskLocked: another affinity needs a new task; so does the root of a document task unless the
         *  task below it (the next one in front order) has the same affinity. */
        public boolean shouldUpRecreateTask(IBinder token, String destAffinity) {
            Start s = TOKENS.get(token);
            if (s == null) return false;
            Tasks.Task t = s.task;
            if (t == null || t.affinity == null || !t.affinity.equals(destAffinity)) return true;
            if (Tasks.isRoot(s) && t.intent != null && t.intent.isDocument()) {
                java.util.List<Tasks.Task> l = Tasks.ordered();
                int i = l.indexOf(t);
                Tasks.Task below = i >= 0 && i + 1 < l.size() ? l.get(i + 1) : null;
                if (below == null) return true;   // finishing does not return to an app
                return !t.affinity.equals(below.affinity);
            }
            return false;
        }
        /** Task.navigateUpTo: the activities from this one down to its parent finish (the first with the result); the
         *  parent is the nearest activity of destIntent's component below it in the task, else the one right below. A parent
         *  found that way is started again with destIntent from itself and, if that started a new instance, finishes too. */
        public boolean navigateUpTo(IBinder token, Intent destIntent, String resolvedType, int resultCode, Intent resultData) {
            Start s = TOKENS.get(token);
            if (s == null || s.died || s.task == null || s.uid != Binder.getCallingUid()) return false;
            java.util.List<Start> acts;
            synchronized (Tasks.LOCK) { acts = new java.util.ArrayList<>(s.task.acts); }
            int i = acts.indexOf(s);
            Start parent = s.below;
            boolean found = false;
            ComponentName dest = destIntent.getComponent();
            if (i > 0 && dest != null)
                for (int j = i - 1; j >= 0 && !found; j--) {
                    Start x = acts.get(j);
                    if (Tasks.live(x) && x.ai.packageName.equals(dest.getPackageName()) && x.ai.name.equals(dest.getClassName())) { parent = x; found = true; }
                }
            java.util.List<Start> fin = new java.util.ArrayList<>();
            for (int j = i; j >= 0 && acts.get(j) != parent; j--) if (Tasks.live(acts.get(j))) fin.add(acts.get(j));
            for (Start x : fin) x.finishing = true;
            for (Start x : fin) {
                D.log("broker: navigate-up: " + x.ai.name + " finishes");
                if (x.token != null) finishActivity(x.token, resultCode, resultData, 0);
                resultCode = android.app.Activity.RESULT_CANCELED; resultData = null;   // the result goes to the first only
            }
            if (!found) return false;
            long id = Binder.clearCallingIdentity();
            try {
                int rc = startActivityAs(s.uid, -1, s.pkg.name, destIntent, resolvedType, null, null, -1, parent.token);
                if (rc == ActivityManager.START_SUCCESS) Tasks.finish(java.util.List.of(parent), "navigate-top");
                return ActivityManager.isStartResultSuccessful(rc);
            } finally { Binder.restoreCallingIdentity(id); }
        }
        /** ActivityRecord.finishIfSameAffinity from this activity down: they finish until one of another affinity. As there is
         *  no lock task mode here, nothing keeps the last task from finishing. */
        public boolean finishActivityAffinity(IBinder token) {
            Start s = TOKENS.get(token);
            if (s == null || s.task == null) return false;
            java.util.List<Start> acts, fin = new java.util.ArrayList<>();
            synchronized (Tasks.LOCK) { acts = new java.util.ArrayList<>(s.task.acts); }
            for (int j = acts.indexOf(s); j >= 0; j--) {
                Start x = acts.get(j);
                if (!java.util.Objects.equals(x.ai.taskAffinity, s.ai.taskAffinity)) break;
                if (Tasks.live(x)) fin.add(x);
            }
            Tasks.finish(fin, "request-affinity");
            return true;
        }
        /** ActivityRecord.finishIfSubActivity: Activity.finishActivity(requestCode) ends what this one started for that result. */
        public void finishSubActivity(IBinder token, String resultWho, int requestCode) {
            Start s = TOKENS.get(token);
            if (s == null || s.task == null) return;
            java.util.List<Start> fin = new java.util.ArrayList<>();
            synchronized (Tasks.LOCK) {
                for (Start x : s.task.acts)
                    if (Tasks.live(x) && x.resultTo == token && x.requestCode == requestCode && java.util.Objects.equals(x.resultWho, resultWho)) fin.add(x);
            }
            Tasks.finish(fin, "request-sub");
        }
        /** ActivityClientController.getCallingActivity: the component of the activity the result goes to */
        public ComponentName getCallingActivity(IBinder token) {
            Start s = TOKENS.get(token), to = s == null || s.resultTo == null ? null : TOKENS.get(s.resultTo);
            return to == null ? null : to.intent.getComponent();
        }
        /** ActivityRecord.immersive: from the manifest (FLAG_IMMERSIVE) until the app sets it; it only matters for the
         *  system's update lock, which a desktop does not have */
        public boolean isImmersive(IBinder token) {
            Start s = TOKENS.get(token);
            if (s == null) throw new IllegalArgumentException();
            return s.immersive != null ? s.immersive : (s.ai.flags & ActivityInfo.FLAG_IMMERSIVE) != 0;
        }
        public void setImmersive(IBinder token, boolean immersive) {
            Start s = TOKENS.get(token);
            if (s == null) throw new IllegalArgumentException();
            s.immersive = immersive;
        }
        /** Handoff of an activity to another device: kept per activity as ActivityRecord does; nothing hands it off here */
        public void setHandoffEnabled(IBinder token, boolean enabled, boolean allowFullTaskRecreation) {
            Start s = TOKENS.get(token);
            if (s != null) { s.handoff = enabled; s.handoffFullTask = allowFullTaskRecreation; }
        }
        public boolean isHandoffEnabled(IBinder token) { Start s = TOKENS.get(token); return s != null && s.handoff; }
        public boolean isHandoffFullTaskRecreationAllowed(IBinder token) { Start s = TOKENS.get(token); return s != null && s.handoffFullTask; }
        /** Activity.setShouldDockBigOverlays: kept per activity (ActivityRecord); it only matters next to picture-in-picture */
        public void setShouldDockBigOverlays(IBinder token, boolean dock) { Start s = TOKENS.get(token); if (s != null) s.dockBigOverlays = dock; }
        /** ensureValidPictureInPictureActivityParams: the device has no FEATURE_PICTURE_IN_PICTURE (Pm.systemFeatures) */
        public boolean enterPictureInPictureMode(IBinder token, android.app.PictureInPictureParams params) {
            throw new IllegalStateException("enterPictureInPictureMode: Device doesn't support picture-in-picture mode.");
        }
        public void setPictureInPictureParams(IBinder token, android.app.PictureInPictureParams params) {
            throw new IllegalStateException("setPictureInPictureParams: Device doesn't support picture-in-picture mode.");
        }
        /** enforceSystemHasVrFeature: no FEATURE_VR_MODE_HIGH_PERFORMANCE here */
        public int setVrMode(IBinder token, boolean enabled, ComponentName packageName) {
            throw new UnsupportedOperationException("VR mode not supported on this device!");
        }
        /** ATMS.startLockTaskMode for an app no device policy allows: the system UI asks the user to pin the screen. A
         *  desktop has no screen pinning (no system UI that asks), so no lock task mode starts (getLockTaskModeState stays
         *  NONE); stopping one or its escape message then has nothing to act on, as there. */
        public void startLockTaskModeByToken(IBinder token) {}
        public void stopLockTaskModeByToken(IBinder token) {}
        public void showLockTaskEscapeMessage(IBinder token) {}
        /** showAssistFromActivity: only from the visible top activity, then to the active voice interaction service; there
         *  is none (no assistant role holder), so AssistUtils shows no session */
        public boolean showAssistFromActivity(IBinder token, Bundle args) { return false; }
        /** Activity.requestFullscreenMode of a freeform task (ActivityClientController.validateMultiwindowFullscreenRequestLocked,
         *  executeMultiWindowFullscreenRequest): the top activity of its task may take the screen (the desktop's fullscreen
         *  state of its toplevel) and return to its window from there; the result goes back first. */
        public void requestMultiwindowFullscreen(IBinder token, int request, android.os.IRemoteCallback callback) {
            Start s = TOKENS.get(token);
            if (s == null || s.task == null) return;
            boolean enter = request == android.app.Activity.FULLSCREEN_MODE_REQUEST_ENTER;
            int rc = Tasks.top(s.task) != s ? android.app.FullscreenRequestHandler.RESULT_FAILED_NOT_TOP_FOCUSED
                    : enter == s.task.fullscreen ? (enter ? android.app.FullscreenRequestHandler.RESULT_FAILED_ALREADY_FULLY_EXPANDED
                            : android.app.FullscreenRequestHandler.RESULT_FAILED_NOT_IN_FULLSCREEN_WITH_HISTORY)
                    : android.app.FullscreenRequestHandler.RESULT_APPROVED;
            if (callback != null) {
                Bundle b = new Bundle();
                b.putInt(android.app.FullscreenRequestHandler.REMOTE_CALLBACK_RESULT_KEY, rc);
                try { callback.sendResult(b); } catch (RemoteException e) { /* the client went */ }
            }
            if (rc != android.app.FullscreenRequestHandler.RESULT_APPROVED) return;
            s.task.fullscreen = enter;
            report(enter ? "requestFullscreenMode enter" : "requestFullscreenMode exit", token);
            Windows.fullscreen(pid(s), token, enter);
        }
        /** ActivityCallerState: who started the activity (the caller token of its launch, Activity.getInitialCaller), to the
         *  system, the caller itself (ACCESS_SHARED_IDENTITY, apps from 34 on) or before 34 nobody */
        public int getActivityCallerUid(IBinder activityToken, IBinder callerToken) {
            Start s = callerOf(activityToken, callerToken);
            return s == null ? android.os.Process.INVALID_UID : s.callingUid;
        }
        public String getActivityCallerPackage(IBinder activityToken, IBinder callerToken) {
            Start s = callerOf(activityToken, callerToken);
            return s == null ? null : s.callingPackage;
        }
        private Start callerOf(IBinder activityToken, IBinder callerToken) {
            Start s = TOKENS.get(activityToken);
            if (s == null || s.caller == null || s.caller.token != callerToken) return null;
            int uid = Binder.getCallingUid();
            if (android.os.UserHandle.getAppId(uid) == android.os.Process.SYSTEM_UID) return s;
            Pm.Pkg p = pm.forUid(uid);
            boolean shared = p != null && p.p.applicationInfo.targetSdkVersion >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE;
            return shared && s.callingUid == uid ? s : null;
        }
        /** ActivityCallerState.checkContentUriPermission: the caller must have the Uri itself; then whether the activity's
         *  caller could use it when it started the activity (as recorded at its launch) */
        public int checkActivityCallerContentUriPermission(IBinder activityToken, IBinder callerToken, android.net.Uri uri, int modeFlags, int userId) {
            if (!Caller.access(uri, Binder.getCallingUid(), modeFlags))
                throw new SecurityException("You don't have access to the content URI, hence can't check if the caller has access to it: " + uri);
            if (!Intent.isAccessUriMode(modeFlags)) throw new IllegalArgumentException("Mode flags are not access URI mode flags: " + modeFlags);
            Start s = TOKENS.get(activityToken);
            Caller c = s == null ? null : s.caller;
            if (c == null || c.token != callerToken) return PackageManager.PERMISSION_DENIED;
            boolean ok = ((modeFlags & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0 || c.readable.contains(uri))
                    && ((modeFlags & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == 0 || c.writable.contains(uri));
            return ok ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
        }
    }

    /** ActivityCallerState.CallerInfo of an activity's launch: the caller token the activity got (LaunchActivityItem
     *  initialCallerInfoAccessToken) and the content Uris of the intent the caller could read or write then. */
    static final class Caller {
        final IBinder token = new Binder();
        final java.util.Set<android.net.Uri> readable = new java.util.HashSet<>(), writable = new java.util.HashSet<>();
        Caller(Intent intent, int uid) {
            java.util.Set<android.net.Uri> uris = new java.util.LinkedHashSet<>();
            if (intent.getData() != null) uris.add(intent.getData());
            android.content.ClipData c = intent.getClipData();
            if (c != null) for (int i = 0; i < c.getItemCount(); i++) if (c.getItemAt(i).getUri() != null) uris.add(c.getItemAt(i).getUri());
            try {
                if (Intent.ACTION_SEND.equals(intent.getAction())) { android.net.Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri.class); if (u != null) uris.add(u); }
                if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) { java.util.List<android.net.Uri> l = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, android.net.Uri.class); if (l != null) uris.addAll(l); }
            } catch (RuntimeException e) { /* extras of an unknown class: none of them counts */ }
            for (android.net.Uri u : uris) {
                if (!"content".equals(u.getScheme())) continue;
                if (access(u, uid, Intent.FLAG_GRANT_READ_URI_PERMISSION)) readable.add(u);
                if (access(u, uid, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) writable.add(u);
            }
        }
        /** UriGrantsManagerService.checkUriPermission with full access for content Uris: the provider's own rules or a grant */
        static boolean access(android.net.Uri u, int uid, int mode) {
            long id = Binder.clearCallingIdentity();
            try {
                android.content.pm.ProviderInfo pi = u.getAuthority() == null ? null : pm.resolveContentProvider(u.getAuthority(), PackageManager.GET_URI_PERMISSION_PATTERNS, 0);
                return pi != null ? UriGrants.hasAccess(pi, u, uid, mode & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
                        : UriGrants.check(u, uid, mode) == PackageManager.PERMISSION_GRANTED;
            } finally { Binder.restoreCallingIdentity(id); }
        }
    }
}
