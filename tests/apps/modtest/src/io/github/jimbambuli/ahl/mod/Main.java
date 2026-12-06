package io.github.jimbambuli.ahl.mod;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;

/** Broker life cycle test (tests/smoke/modules.sh): extra "url" is the command; results as "MOD ..." lines. */
public class Main extends Activity {
    static int starts;
    static void log(String s) { System.err.println("MOD " + s); }
    static String pkg;
    /** What an app without sound, player or codec has of their libraries: none. */
    static void media() {
        java.util.Set<String> l = new java.util.TreeSet<>();
        try {
            for (String m : java.nio.file.Files.readAllLines(java.nio.file.Paths.get("/proc/self/maps")))
                if (m.matches(".*/lib(av(codec|format|util)|sw(scale|resample)|x26[45]|pulse|ahl_(audio|player|media|camera))[.-].*")) l.add(m.substring(m.lastIndexOf('/') + 1));
        } catch (java.io.IOException e) { l.add(e.toString()); }
        log("media libraries " + l);
        fonts();
    }
    /** The system font map: few fonts open, all there (CJK is opened when it is asked for), nobody writes it. */
    static void fonts() {
        android.graphics.Paint p = new android.graphics.Paint();
        int before = mapped("");
        String g = "";
        for (String c : new String[] {"\u6f22", "\ud83d\ude00", "\u0639", "\u0e01", "a"}) g += p.hasGlyph(c) + " ";
        p.setTypeface(android.graphics.Typeface.SERIF); float serif = p.measureText("Ahl iii");
        p.setTypeface(android.graphics.Typeface.MONOSPACE); float mono = p.measureText("iii") - p.measureText("WWW");
        log("fonts " + (before <= 12 ? "few" : "many " + before) + " glyphs " + g + "serif " + (serif > 0) + " mono " + (mono == 0) + " cjk " + (mapped("CJK") > 0));
        String r = "no map";
        java.io.File[] l = new java.io.File("/proc/self/fd").listFiles();
        for (java.io.File f : l == null ? new java.io.File[0] : l) {
            try { if (!android.system.Os.readlink(f.getPath()).contains("memfd:fontMap")) continue; } catch (android.system.ErrnoException e) { continue; }
            r = "refused";
            try (java.io.RandomAccessFile a = new java.io.RandomAccessFile(f, "rw")) { a.write(1); r = "WRITTEN"; } catch (java.io.IOException e) { }
            try (java.io.RandomAccessFile a = new java.io.RandomAccessFile(f, "rw")) { a.setLength(1); r = "CUT"; } catch (java.io.IOException e) { }
        }
        log("font map " + r);
        try (android.os.SharedMemory m = android.os.SharedMemory.create("mod", 4096)) {   // as any app's
            m.mapReadWrite().put(0, (byte) 7);
            boolean ro = m.setProtect(android.system.OsConstants.PROT_READ);
            try { m.mapReadWrite(); ro = false; } catch (android.system.ErrnoException e) { }
            log("shared memory " + m.getSize() + " " + m.mapReadOnly().get(0) + " read only " + ro);
        } catch (android.system.ErrnoException e) { log("shared memory " + e); }
    }
    static int mapped(String what) {
        java.util.Set<String> l = new java.util.TreeSet<>();
        try { for (String m : java.nio.file.Files.readAllLines(java.nio.file.Paths.get("/proc/self/maps"))) if (m.contains("/system/fonts/") && m.contains(what)) l.add(m.substring(m.lastIndexOf('/'))); }
        catch (java.io.IOException e) { return -1; }
        return l.size();
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        pkg = getPackageName();
        String cmd = getIntent().getStringExtra("url");
        log(pkg + " pid " + Process.myPid() + " start " + ++starts + " cmd " + cmd);
        if (cmd == null) { cmd = ""; new Handler(getMainLooper()).postDelayed(Main::media, 1500); }
        for (String c : cmd.split(",")) switch (c) {
            case "death": death(); break;
            case "bind": bind(new ComponentName("io.github.jimbambuli.ahl.mod2", "io.github.jimbambuli.ahl.mod.Svc"), false); break;
            case "rem": bind(new ComponentName(pkg, "io.github.jimbambuli.ahl.mod.Rem"), false); break;
            case "sm": sm(); break;
            case "net": net(); break;
            case "svc": startService(new Intent().setComponent(new ComponentName(pkg, "io.github.jimbambuli.ahl.mod.Svc"))); break;
            case "alarm": alarm(40000); break;
            case "job": Job.set(this); break;
            case "finish": new Handler().postDelayed(this::finish, 500); break;
            case "prio": case "prio100": new Thread(() -> prio(c.equals("prio") ? 10 : 100), "prio").start(); break;
            case "shell": shell(); break;
            case "launcher": launcher(); break;
            case "pass": pass(); break;
            case "account": account(); break;
            case "usage": usage(); break;
            default: break;
        }
    }

    void bind(ComponentName cn, boolean die) {
        Context app = getApplicationContext();   // outlives the activity
        boolean ok = app.bindService(new Intent().setComponent(cn), new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName n, IBinder s) {
                log("connected " + n.getPackageName());
                if (!die) return;
                try {
                    s.linkToDeath(() -> log("binderDied alive " + s.isBinderAlive()), 0);
                    Parcel d = Parcel.obtain();
                    s.transact(IBinder.FIRST_CALL_TRANSACTION, d, null, IBinder.FLAG_ONEWAY);
                } catch (RemoteException e) { log("death: " + e); }
            }
            @Override public void onServiceDisconnected(ComponentName n) { log("disconnected " + n.getPackageName()); }
        }, BIND_AUTO_CREATE);
        if (!ok) log("not bound " + cn);
    }
    void death() { bind(new ComponentName("io.github.jimbambuli.ahl.mod2", "io.github.jimbambuli.ahl.mod.Svc"), true); }

    /**
     * A binder of process B (this app's :rem service) handed by A (here) to C (io.github.jimbambuli.ahl.mod2's service), all through the
     * broker (RpcForwarder): "during": B ends right after the hand-over, C hears binderDied; "after": B2 (:rem2) is dead (A's own
     * recipient heard it) before C gets the binder, C hears of it at once and linkToDeath says DEAD_OBJECT.
     */
    void pass() {
        Context app = getApplicationContext();
        java.util.concurrent.LinkedBlockingQueue<IBinder> rem = new java.util.concurrent.LinkedBlockingQueue<>(), rem2 = new java.util.concurrent.LinkedBlockingQueue<>(), c = new java.util.concurrent.LinkedBlockingQueue<>();
        ServiceConnection rc2 = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName n, IBinder s) { rem2.offer(s); }
            @Override public void onServiceDisconnected(ComponentName n) { }
        };
        ServiceConnection rc = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName n, IBinder s) { rem.offer(s); }
            @Override public void onServiceDisconnected(ComponentName n) { }
        };
        app.bindService(new Intent().setComponent(new ComponentName(pkg, "io.github.jimbambuli.ahl.mod.Rem")), rc, BIND_AUTO_CREATE);
        app.bindService(new Intent().setComponent(new ComponentName(pkg, "io.github.jimbambuli.ahl.mod.Rem2")), rc2, BIND_AUTO_CREATE);
        app.bindService(new Intent().setComponent(new ComponentName("io.github.jimbambuli.ahl.mod2", "io.github.jimbambuli.ahl.mod.Svc")), new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName n, IBinder s) { c.offer(s); }
            @Override public void onServiceDisconnected(ComponentName n) { }
        }, BIND_AUTO_CREATE);
        new Thread(() -> {
            try {
                IBinder to = c.poll(30, java.util.concurrent.TimeUnit.SECONDS), b = rem.poll(30, java.util.concurrent.TimeUnit.SECONDS);
                if (to == null || b == null) { log("pass: not connected"); return; }
                hand(to, "during", b);
                kill(b);
                // B2 (the :rem2 process), dead before C gets it
                IBinder b2 = rem2.poll(30, java.util.concurrent.TimeUnit.SECONDS);
                if (b2 == null) { log("pass: rem2 not connected"); return; }
                java.util.concurrent.CountDownLatch died = new java.util.concurrent.CountDownLatch(1);
                b2.linkToDeath(died::countDown, 0);
                kill(b2);
                log("pass own binderDied " + died.await(20, java.util.concurrent.TimeUnit.SECONDS));
                hand(to, "after", b2);
                app.unbindService(rc); app.unbindService(rc2);
            } catch (Exception e) { log("pass: " + e); }
        }, "pass").start();
    }
    /** AccountManager (AccountManagerService): this app has no authenticator, so no types and no accounts it may see; the
     *  password of an account of another type is not its to read (SecurityException). Off the main thread: blocking calls. */
    void account() {
        android.accounts.AccountManager am = android.accounts.AccountManager.get(this);
        new Thread(() -> {
            log("account types " + am.getAuthenticatorTypes().length + " accounts " + am.getAccounts().length);
            String r;
            try { am.getPassword(new android.accounts.Account("someone", "org.example.other")); r = "allowed"; }
            catch (SecurityException e) { r = "SecurityException"; }
            catch (RuntimeException e) { r = e.toString(); }
            log("account password " + r);
        }, "account").start();
    }
    /** UsageStatsManager observers and limits (OBSERVE_APP_USAGE, SUSPEND_APPS: not this app's): SecurityException. */
    void usage() {
        android.app.usage.UsageStatsManager u = getSystemService(android.app.usage.UsageStatsManager.class);
        android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(this, 0, new Intent("io.github.jimbambuli.ahl.mod.USAGE").setPackage(pkg),
                android.app.PendingIntent.FLAG_IMMUTABLE);
        String[] p = {"io.github.jimbambuli.ahl.mod2"};
        String r;
        try {
            u.getClass().getMethod("registerAppUsageObserver", int.class, String[].class, long.class, java.util.concurrent.TimeUnit.class, android.app.PendingIntent.class)
                    .invoke(u, 1, p, 60L, java.util.concurrent.TimeUnit.SECONDS, pi);
            r = "allowed";
        } catch (java.lang.reflect.InvocationTargetException e) { r = e.getCause().getClass().getSimpleName(); }
        catch (Exception e) { r = e.toString(); }
        log("usage observer " + r);
        try {
            u.getClass().getMethod("registerAppUsageLimitObserver", int.class, String[].class, java.time.Duration.class, java.time.Duration.class, android.app.PendingIntent.class)
                    .invoke(u, 2, p, java.time.Duration.ofMinutes(1), java.time.Duration.ZERO, pi);
            r = "allowed";
        } catch (java.lang.reflect.InvocationTargetException e) { r = e.getCause().getClass().getSimpleName(); }
        catch (Exception e) { r = e.toString(); }
        log("usage limit " + r);
    }
    static void hand(IBinder to, String tag, IBinder b) throws RemoteException {
        Parcel d = Parcel.obtain(to);
        d.writeString(tag); d.writeStrongBinder(b);
        to.transact(Svc.PASS, d, null, 0);
        d.recycle();
    }
    static void kill(IBinder b) {
        Parcel d = Parcel.obtain(b);
        try { b.transact(IBinder.FIRST_CALL_TRANSACTION, d, null, IBinder.FLAG_ONEWAY); } catch (RemoteException e) { log("pass kill: " + e); }
        d.recycle();
    }

    /** Service manager calls without their arguments: an answer as servicemanager gives it, and the system survives. */
    void sm() {
        try {
            Class<?> c = Class.forName("android.os.ServiceManager");
            java.lang.reflect.Method g = c.getDeclaredMethod("getIServiceManager");
            g.setAccessible(true);
            Object sm = g.invoke(null);
            for (String m : new String[] {"registerForNotifications", "unregisterForNotifications", "getDeclaredInstances", "getConnectionInfo", "getServiceDebugInfo"})
                for (java.lang.reflect.Method x : Class.forName("android.os.IServiceManager").getMethods()) if (x.getName().equals(m)) {
                    try { log("sm " + m + " -> " + x.invoke(sm, new Object[x.getParameterCount()])); }
                    catch (java.lang.reflect.InvocationTargetException e) { log("sm " + m + " -> " + e.getCause().getClass().getSimpleName()); }
                }
            log("sm none " + c.getDeclaredMethod("getService", String.class).invoke(null, "io.github.jimbambuli.ahl.none"));
            String[] l = (String[]) c.getDeclaredMethod("listServices").invoke(null);
            log("sm list " + l.length + " connectivity " + java.util.Arrays.asList(l).contains("connectivity"));
            // package_native, as native code asks it (MediaCodec: handheld?): what PackageManager says, this uid's package
            IBinder pn = (IBinder) c.getDeclaredMethod("getService", String.class).invoke(null, "package_native");
            Object n = Class.forName("android.content.pm.IPackageManagerNative$Stub").getMethod("asInterface", IBinder.class).invoke(null, pn);
            boolean f = (Boolean) n.getClass().getMethod("hasSystemFeature", String.class, int.class).invoke(n, "android.hardware.touchscreen", 0);
            String[] names = (String[]) n.getClass().getMethod("getNamesForUids", int[].class).invoke(n, new int[] {Process.myUid()});
            log("sm package_native feature as PackageManager " + (f == getPackageManager().hasSystemFeature("android.hardware.touchscreen"))
                    + " name " + names[0]);
            // the same service asked for by many threads at once: one object
            java.util.Set<IBinder> s = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
            Thread[] t = new Thread[8];
            for (int i = 0; i < t.length; i++) (t[i] = new Thread(() -> {
                try { s.add((IBinder) c.getDeclaredMethod("checkService", String.class).invoke(null, "usagestats")); } catch (ReflectiveOperationException e) { log("sm " + e); }
            })).start();
            for (Thread x : t) x.join();
            log("sm race objects " + s.size());
        } catch (Exception e) { log("sm: " + e); }
    }

    /** LauncherApps (ahl.Launcher): the launcher activities it may see, its own package enabled, no shortcut host. */
    void launcher() {
        android.content.pm.LauncherApps la = getSystemService(android.content.pm.LauncherApps.class);
        android.os.UserHandle u = Process.myUserHandle();
        java.util.List<android.content.pm.LauncherActivityInfo> l = la.getActivityList(pkg, u);
        log("launcher own " + l.size() + " " + (l.isEmpty() ? "" : l.get(0).getComponentName().getClassName()) + " enabled " + la.isPackageEnabled(pkg, u)
                + " host " + la.hasShortcutHostPermission());
        String r;
        try { la.getShortcuts(new android.content.pm.LauncherApps.ShortcutQuery().setPackage(pkg), u); r = "allowed"; }
        catch (SecurityException e) { r = "SecurityException"; }
        log("launcher shortcuts " + r);
    }
    /** The shell's permissions (ahl.Instrument.Delegate) are only for the shell's instrumentations: an app that asks for
     *  them, and one that force-stops another, gets a SecurityException. */
    static void shell() {
        // a key into its own window: INJECT_EVENTS (of the instrumentation's source) is not this app's
        String ri;
        try {
            Object g = Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null);
            g.getClass().getMethod("injectInputEvent", android.view.InputEvent.class, int.class)
                    .invoke(g, new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_0), 2);
            ri = "allowed";
        } catch (java.lang.reflect.InvocationTargetException e) { ri = e.getCause().getClass().getSimpleName(); }
        catch (Exception e) { ri = e.toString(); }
        log("shell injectInputEvent " + ri);
        // how many users could be added: the users' permissions (MANAGE_USERS, CREATE_USERS, QUERY_USERS), not this app's
        try {
            Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "user");
            Object um = Class.forName("android.os.IUserManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, b);
            um.getClass().getMethod("getRemainingCreatableUserCount", String.class).invoke(um, "android.os.usertype.full.SECONDARY");
            ri = "allowed";
        } catch (java.lang.reflect.InvocationTargetException e) { ri = e.getCause().getClass().getSimpleName(); }
        catch (Exception e) { ri = e.toString(); }
        log("shell users " + ri);
        for (String m : new String[] {"startDelegateShellPermissionIdentity", "forceStopPackage"}) {
            String r;
            try {
                Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
                if (m.startsWith("start")) am.getClass().getMethod(m, int.class, String[].class).invoke(am, Process.myUid(), null);
                else am.getClass().getMethod(m, String.class, int.class).invoke(am, pkg + "2", 0);
                r = "allowed";
            } catch (java.lang.reflect.InvocationTargetException e) { r = e.getCause().getClass().getSimpleName(); }
            catch (Exception e) { r = e.toString(); }
            log("shell " + m + " " + r);
        }
    }
    /**
     * Thread priority (broker/jni/ahlprio.c, ahl.Priority): lowering is the kernel's; raising (asked of the broker:
     * rtkit, else the nearest allowed niceness) succeeds; n raises timed (850 ms apart: below rtkit's rate limit of 25 per
     * 20 s); 50 HandlerThreads at once from a thread with niceness 19 all run; a thread of another process is refused.
     */
    static void prio(int n) {
        int tid = Process.myTid();
        try {
            Process.setThreadPriority(19);
            log("prio lower " + Process.getThreadPriority(tid));
            Process.setThreadPriority(0);
            log("prio raise ok 19 -> " + Process.getThreadPriority(tid));
            long[] t = new long[n];
            java.util.Map<Integer, Integer> got = new java.util.TreeMap<>();
            for (int i = 0; i < n; i++) {
                Process.setThreadPriority(19);
                SystemClock.sleep(850);
                long t0 = System.nanoTime();
                Process.setThreadPriority(-4);
                t[i] = (System.nanoTime() - t0) / 1000;
                got.merge(Process.getThreadPriority(tid), 1, Integer::sum);
            }
            java.util.Arrays.sort(t);
            log("prio timed " + n + " raises 19 -> -4: median " + t[n / 2] + " us min " + t[0] + " us max " + t[n - 1] + " us niceness " + got);
            Process.setThreadPriority(19);
            android.os.HandlerThread[] h = new android.os.HandlerThread[50];
            for (int i = 0; i < h.length; i++) (h[i] = new android.os.HandlerThread("burst" + i)).start();
            java.util.Map<Integer, Integer> burst = new java.util.TreeMap<>();
            int running = 0;
            for (android.os.HandlerThread x : h) {
                if (x.getLooper() != null) running++;
                burst.merge(Process.getThreadPriority(x.getThreadId()), 1, Integer::sum);
                x.quitSafely();
            }
            log("prio burst " + running + " of " + h.length + " running, niceness " + burst);
        } catch (RuntimeException e) { log("prio FAILED " + e); }
        try { Process.setThreadPriority(1, -4); log("prio other process set"); }
        catch (RuntimeException e) { log("prio other process " + e.getClass().getSimpleName()); }
        log("prio done");
    }

    void net() {
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                NetworkInfo n = i.getParcelableExtra(ConnectivityManager.EXTRA_NETWORK_INFO);
                log("net " + (isInitialStickyBroadcast() ? "sticky" : "change") + " type " + i.getIntExtra(ConnectivityManager.EXTRA_NETWORK_TYPE, -1)
                        + " " + (n == null ? null : n.getState()) + " none " + i.getBooleanExtra(ConnectivityManager.EXTRA_NO_CONNECTIVITY, false));
            }
        };
        registerReceiver(r, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
    }

    void alarm(long ms) {
        PendingIntent p = PendingIntent.getBroadcast(this, 1, new Intent(this, Alarm.class), PendingIntent.FLAG_IMMUTABLE);
        getSystemService(AlarmManager.class).setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + ms, p);
        getSystemService(AlarmManager.class).setExact(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + ms + 1000, PendingIntent.getBroadcast(this, 2, new Intent(this, Alarm.class).setAction("rtc"), PendingIntent.FLAG_IMMUTABLE));
        log("alarm set");
    }
    @Override protected void onSaveInstanceState(Bundle b) { super.onSaveInstanceState(b); log("saved"); }
    @Override protected void onDestroy() { log("destroyed"); super.onDestroy(); }
}

