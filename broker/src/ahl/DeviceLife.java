package ahl;

import android.app.ActivityManager;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.ServiceManager;
import android.os.SystemClock;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How long the device-ART broker lives (Entscheid 8.12.2026). AOSP's services run unchanged and keep their own state; the
 * broker only asks them, through their own interfaces, whether anything is left to do, as long as a device would stay on for
 * it. Work is: an app process in ActivityManagerService (persistent system apps aside: the system's own), a foreground
 * service, an app's pending alarm (AlarmManagerService keeps them in memory only: they end with it, as at a reboot) and an
 * app's registered job (JobScheduler). After IDLE_MS without work the broker ends, unless a command holds cmd.lock; the
 * starter's "background" (AppConfig) keeps it always. App processes end as AMS ends them (ProcessList).
 * What has to come back after the world's end (the session's or the machine's) makes the autostart entry (Autostart):
 * "background", an app's persisted job (JobStore), an alarm or job of an app that receives BOOT_COMPLETED (it sets them again).
 * A new version waits (AHL_RUN/update, apk-starter): then only processes and foreground services keep this broker, and the
 * next one takes over at once (a boot for the apps).
 */
final class DeviceLife {
    static final long IDLE_MS = 30000, POLL_MS = 5000;
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "broker life");
        t.setDaemon(true);
        return t;
    });
    private static long quietSince;
    private static String lastReason;
    // the last survey (check, on TIMER): why the broker stays for the user ("" none), for scheduled work, the autostart entry
    private static String user, scheduled;
    private static boolean boot;

    /** After the boot: asks every POLL_MS. */
    static void start() {
        TIMER.scheduleWithFixedDelay(DeviceLife::check, POLL_MS, POLL_MS, TimeUnit.MILLISECONDS);
    }

    private static void check() {
        String reason;
        boolean update = new java.io.File(System.getenv("AHL_RUN") + "/update").exists();
        try {
            survey();
            reason = !user.isEmpty() || update ? user : scheduled;
            Autostart.set(boot, AppConfig.background(), false);
        } catch (Throwable e) {
            reason = "no answer: " + e;   // stays: better a broker too many than an app's work lost
        }
        if (update && reason.isEmpty()) reason = end(true);
        String said = (reason.isEmpty() ? "nothing to do" : "stays, " + reason) + (boot ? "; with the session" : "");
        if (!said.equals(lastReason)) D.log("broker: " + said);
        lastReason = said;
        long now = SystemClock.elapsedRealtime();
        if (!reason.isEmpty()) { quietSince = 0; return; }
        if (quietSince == 0) quietSince = now;
        if (now - quietSince >= IDLE_MS) end(false);
    }

    /** Why the broker stays: user, scheduled; boot: the autostart entry stands. An app process is work while AMS ranks it
     *  above cached (ActivityManager importance: visible, a service, a receiver ...) or while the app has a task (a window,
     *  also one in the background). A cached process without a task is no work: AMS keeps it in case, and on a device lmkd ends
     *  it when memory is needed. The home app (the starter app) runs as long as the system does, as a device's launcher:
     *  its process is work only while it has a task of its own, not the home task. So does every package of the system's
     *  partitions (system): the system binds and starts them itself (ExtServices, PermissionController, MediaProvider, the
     *  boot receivers of the modules), on a device they run whether or not an app does. */
    private static void survey() throws Exception {
        user = ""; scheduled = ""; boot = AppConfig.background();
        if (boot) scheduled = "background";
        com.android.server.am.ActivityManagerService ams = SystemServices.ams;
        android.content.pm.ResolveInfo h = SystemServices.ctx.getPackageManager().resolveActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0);
        String home = h == null || h.activityInfo == null ? null : h.activityInfo.packageName;
        java.util.Set<String> tasks = new java.util.HashSet<>();
        for (ActivityManager.RunningTaskInfo t : ams.getTasks(Integer.MAX_VALUE))
            if (t.baseActivity != null && t.configuration.windowConfiguration.getActivityType() != android.app.WindowConfiguration.ACTIVITY_TYPE_HOME) tasks.add(t.baseActivity.getPackageName());
        Map<String, Boolean> system = new HashMap<>();
        for (ActivityManager.RunningAppProcessInfo p : ams.getRunningAppProcesses()) {
            if ((p.flags & android.app.RunningAppProcessInfo.FLAG_PERSISTENT) != 0 || p.pkgList == null) continue;
            java.util.List<String> pkgs = java.util.Arrays.asList(p.pkgList);
            boolean task = false, own = true;
            for (String n : pkgs) { task |= tasks.contains(n); own &= system(n, system); }
            if (!task && (own || pkgs.contains(home) || p.importance >= ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED)) continue;
            user = "app process " + p.processName + " pid " + p.pid + (task ? " (a task)" : " (importance " + p.importance + ")");
            break;
        }
        if (user.isEmpty()) for (ActivityManager.RunningServiceInfo s : ams.getServices(Integer.MAX_VALUE, 0))
            if (s.foreground && (s.flags & ActivityManager.RunningServiceInfo.FLAG_PERSISTENT_PROCESS) == 0) { user = "foreground service " + s.service.flattenToShortString(); break; }
        alarms(dumpBytes("alarm", "--proto"), system);
        jobs(dumpBytes("jobscheduler", "--proto"), system);
    }

    /** scheduled work of PKG (null: not known whose); boot: it comes back after the world's end */
    private static void scheduled(String what, String pkg, boolean back) {
        if (scheduled.isEmpty()) scheduled = what;
        if (back || pkg != null && receivesBoot(pkg)) boot = true;
    }

    /** The package gets BOOT_COMPLETED (ActivityManager: RECEIVE_BOOT_COMPLETED and a receiver; a stopped package has no alarm or job) */
    private static boolean receivesBoot(String pkg) {
        PackageManager pm = SystemServices.ctx.getPackageManager();
        return pm.checkPermission(android.Manifest.permission.RECEIVE_BOOT_COMPLETED, pkg) == PackageManager.PERMISSION_GRANTED
                && !pm.queryBroadcastReceivers(new Intent(Intent.ACTION_BOOT_COMPLETED).setPackage(pkg), PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE).isEmpty();
    }

    /** the system itself: "android", a package of the system's uid (SettingsProvider) or one whose code is on the system's
     *  partitions (not an update of it under /data/app; the packages of the system zygote's shared sandbox); they run as
     *  long as the system does, their alarms and jobs are the device's own */
    private static boolean system(String pkg, Map<String, Boolean> known) {
        return known.computeIfAbsent(pkg, p -> {
            try {
                ApplicationInfo a = SystemServices.ctx.getPackageManager().getApplicationInfo(p, PackageManager.MATCH_ANY_USER);
                return (a.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) == ApplicationInfo.FLAG_SYSTEM
                        || a.uid == android.os.Process.SYSTEM_UID;
            } catch (PackageManager.NameNotFoundException e) { return true; }   // gone: its alarms and jobs with it
        });
    }

    /** The pending alarms of apps (alarmmanagerservice.proto: AlarmManagerServiceDumpProto.pending_alarms, AlarmProto): their
     *  package, as their PendingIntent's record names it (PendingIntentRecord.toString). An alarm with a listener ends with its process (AlarmManagerService removes it when the
     *  listener dies), which counts already. */
    private static void alarms(byte[] b, Map<String, Boolean> system) {
        Proto top = new Proto(b, 0, b.length);
        while (top.next()) {
            if (top.field != 42 || top.wire != 2) { top.skip(); continue; }
            Proto a = top.message();
            long in = 0; String target = null;
            while (a.next()) {
                if (a.field == 3 && a.wire == 0) in = a.varint();   // time_until_when_elapsed_ms (int64)
                else if (a.field == 9 && a.wire == 2) {             // operation (PendingIntentProto)
                    Proto o = a.message();
                    while (o.next()) if (o.field == 1 && o.wire == 2) target = o.string(); else o.skip();
                } else a.skip();
            }
            if (target == null) continue;
            Matcher m = RECORD.matcher(target);
            String pkg = m.find() ? m.group(1) : null;
            if (pkg == null || !system(pkg, system)) scheduled("alarm of " + (pkg == null ? target : pkg) + " in " + in / 1000 + " s", pkg, false);
        }
    }
    private static final Pattern RECORD = Pattern.compile("^PendingIntentRecord\\{[0-9a-f]+ ([^ /}]+)");

    /** The registered jobs of apps (jobscheduler.proto: JobSchedulerServiceDumpProto.registered_jobs, JobStatusDumpProto): their
     *  package; a persisted one (job_info.is_persisted) comes back from JobStore after the world's end. */
    private static void jobs(byte[] b, Map<String, Boolean> system) {
        Proto top = new Proto(b, 0, b.length);
        while (top.next()) {
            if (top.field != 3 || top.wire != 2) { top.skip(); continue; }   // registered_jobs (RegisteredJob)
            Proto job = top.message();
            String pkg = null; boolean persisted = false;
            while (job.next()) {
                if (job.field == 2 && job.wire == 2) {   // dump (JobStatusDumpProto)
                    Proto d = job.message();
                    while (d.next()) {
                        if (d.field == 5 && d.wire == 2) pkg = d.string();   // source_package_name
                        else if (d.field == 6 && d.wire == 2) {              // job_info (JobInfo)
                            Proto i = d.message();
                            while (i.next()) if (i.field == 5 && i.wire == 0) persisted = i.varint() != 0; else i.skip();   // is_persisted
                        } else d.skip();
                    }
                } else job.skip();
            }
            if (pkg != null && !system(pkg, system)) scheduled("job of " + pkg + (persisted ? " (persisted)" : ""), pkg, persisted);
        }
    }

    /** The service's dump (dumpsys NAME ARGS) */
    private static byte[] dumpBytes(String name, String... args) throws Exception {
        IBinder b = ServiceManager.getService(name);
        if (b == null) return new byte[0];
        FileDescriptor fd = android.system.Os.memfd_create("dump", 1);   // MFD_CLOEXEC
        try {
            b.dump(fd, args);
            android.system.Os.lseek(fd, 0, android.system.OsConstants.SEEK_SET);
            return new FileInputStream(fd).readAllBytes();
        } finally { android.system.Os.close(fd); }
    }

    /** Nothing left to do: a command that holds cmd.lock (box.sh am) keeps the broker; checked again at the next poll ("" ended,
     *  else why not). update: a new version takes over (apk-starter), the autostart entry stays for it; else it goes. */
    private static String end(boolean update) {
        int l = nLock(System.getenv("AHL_RUN") + "/cmd.lock");
        if (l < 0) return update ? "a command runs, the new version waits" : "";
        D.log("broker: " + (update ? "a new version takes over, ends" : "nothing to do for " + IDLE_MS / 1000 + " s, ends"));
        if (!update) Autostart.set(false, false, true);
        halt();
        return "";
    }
    /** the broker ends at once: its sockets for commands and the desktop bridge gone first; device-world.sh ends the rest */
    static void halt() {
        String bridge = Broker.sockDir + "/desktop.sock";   // the desktop bridge's (DesktopBridge), beside the shell's
        Rpc.stop(bridge);
        new java.io.File(bridge).delete();
        new java.io.File(Broker.SHELL).delete();
        Rpc.stop(Broker.sockDir + "/shell.sock");
        Runtime.getRuntime().halt(0);
    }
    /** flock(LOCK_EX | LOCK_NB) on the file: its descriptor, or -1 (jni/lock_device.c) */
    private static native int nLock(String path);

    /** protobuf's wire format, as far as reading the dump goes */
    private static final class Proto {
        private final byte[] b;
        private int p;
        private final int end;
        int field, wire;
        Proto(byte[] b, int from, int to) { this.b = b; p = from; end = to; }
        boolean next() {
            if (p >= end) return false;
            long k = varint();
            field = (int) (k >>> 3); wire = (int) (k & 7);
            return true;
        }
        long varint() {
            long v = 0;
            for (int s = 0; p < end; s += 7) { byte x = b[p++]; v |= (long) (x & 0x7f) << s; if (x >= 0) break; }
            return v;
        }
        static long zigzag(long v) { return (v >>> 1) ^ -(v & 1); }
        Proto message() { int n = (int) varint(); Proto m = new Proto(b, p, p + n); p += n; return m; }
        String string() { int n = (int) varint(); String s = new String(b, p, n, java.nio.charset.StandardCharsets.UTF_8); p += n; return s; }
        void skip() {
            switch (wire) {
                case 0: varint(); break;
                case 1: p += 8; break;
                case 2: { int n = (int) varint(); p += n; break; }   // not p += varint(): p would be read before varint moves it
                case 5: p += 4; break;
                default: p = end;   // groups: not in these dumps
            }
        }
    }
}
