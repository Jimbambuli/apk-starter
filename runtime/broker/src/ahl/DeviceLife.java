package ahl;

import android.app.ActivityManager;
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
 * broker only asks them, through their own interfaces, whether anything is left to do. Nothing is left when
 * ActivityManagerService has no app process (persistent system apps aside: the system's own), no foreground service runs and
 * no alarm (AlarmManagerService) or job (JobScheduler) of an app falls due within WINDOW_MS. After IDLE_MS of that the broker
 * ends, unless a command holds cmd.lock or the starter keeps it in the background (AppConfig). App processes end
 * as AMS ends them (ProcessList). Alarms and jobs that fall due after the end wait for the next start of the broker.
 */
final class DeviceLife {
    static final long IDLE_MS = 30000, WINDOW_MS = 600000, POLL_MS = 5000;
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "broker life");
        t.setDaemon(true);
        return t;
    });
    private static long quietSince;
    private static String lastReason;

    /** After the boot: asks every POLL_MS. */
    static void start() {
        TIMER.scheduleWithFixedDelay(DeviceLife::check, POLL_MS, POLL_MS, TimeUnit.MILLISECONDS);
    }

    private static void check() {
        String reason;
        try {
            reason = busy();
        } catch (Throwable e) {
            reason = "no answer: " + e;   // stays: better a broker too many than an app's work lost
        }
        if (!reason.equals(lastReason)) D.log("broker: " + (reason.isEmpty() ? "nothing to do" : "stays, " + reason));
        lastReason = reason;
        long now = SystemClock.elapsedRealtime();
        if (!reason.isEmpty()) { quietSince = 0; return; }
        if (quietSince == 0) quietSince = now;
        if (now - quietSince >= IDLE_MS) end();
    }

    /** Why the broker stays, or "" */
    static String busy() throws Exception {
        if (AppConfig.background()) return "background";
        com.android.server.am.ActivityManagerService ams = SystemServices.ams;
        for (ActivityManager.RunningAppProcessInfo p : ams.getRunningAppProcesses())
            if ((p.flags & android.app.RunningAppProcessInfo.FLAG_PERSISTENT) == 0) return "app process " + p.processName + " pid " + p.pid;
        for (ActivityManager.RunningServiceInfo s : ams.getServices(Integer.MAX_VALUE, 0))
            if (s.foreground && (s.flags & ActivityManager.RunningServiceInfo.FLAG_PERSISTENT_PROCESS) == 0) return "foreground service " + s.service.flattenToShortString();
        Map<String, Boolean> system = new HashMap<>();
        String alarm = dueAlarm(dumpBytes("alarm", "--proto"), system);
        if (alarm != null) return "alarm of " + alarm;
        String job = dueJob(dumpBytes("jobscheduler", "--proto"), system);
        return job == null ? "" : "job of " + job;
    }

    /** the system itself ("android") or a persistent system app: they run as long as the system does */
    private static boolean system(String pkg, Map<String, Boolean> known) {
        return known.computeIfAbsent(pkg, p -> {
            try {
                ApplicationInfo a = SystemServices.ctx.getPackageManager().getApplicationInfo(p, PackageManager.MATCH_ANY_USER);
                int both = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_PERSISTENT;
                return (a.flags & both) == both;
            } catch (PackageManager.NameNotFoundException e) { return true; }   // gone: its alarms and jobs with it
        });
    }

    /** A pending alarm of an app within WINDOW_MS (alarmmanagerservice.proto: AlarmManagerServiceDumpProto.pending_alarms,
     *  AlarmProto): its package, as its PendingIntent's record names it (PendingIntentRecord.toString). The text dump is not
     *  used: it asks the kernel's alarm timers (Injector.getNextAlarm), whose native data the fallback without them does not
     *  have (a null dereference in libalarm_jni). An alarm with a listener ends with its process (AlarmManagerService removes
     *  it when the listener dies), which counts already. */
    private static String dueAlarm(byte[] b, Map<String, Boolean> system) {
        Proto top = new Proto(b, 0, b.length);
        while (top.next()) {
            if (top.field != 42 || top.wire != 2) { top.skip(); continue; }
            Proto a = top.message();
            long in = Long.MAX_VALUE; String target = null;
            while (a.next()) {
                if (a.field == 3 && a.wire == 0) in = a.varint();   // time_until_when_elapsed_ms (int64)
                else if (a.field == 9 && a.wire == 2) {             // operation (PendingIntentProto)
                    Proto o = a.message();
                    while (o.next()) if (o.field == 1 && o.wire == 2) target = o.string(); else o.skip();
                } else a.skip();
            }
            if (target == null || in > WINDOW_MS) continue;
            Matcher m = RECORD.matcher(target);
            String pkg = m.find() ? m.group(1) : null;
            if (pkg == null) return target + " in " + in / 1000 + " s";   // whose it is not known: it may be an app's
            if (!system(pkg, system)) return pkg + " in " + in / 1000 + " s";
        }
        return null;
    }
    private static final Pattern RECORD = Pattern.compile("^PendingIntentRecord\\{[0-9a-f]+ ([^ /}]+)");

    /** A registered job of an app that JobScheduler runs now or whose delay or deadline ends within WINDOW_MS: its package. */
    private static String dueJob(byte[] b, Map<String, Boolean> system) {
        Proto top = new Proto(b, 0, b.length);
        while (top.next()) {
            if (top.field != 3 || top.wire != 2) { top.skip(); continue; }   // registered_jobs (RegisteredJob)
            Proto job = top.message();
            String pkg = null; boolean now = false; long earliest = 0, latest = 0;
            while (job.next()) {
                if (job.field == 2 && job.wire == 2) {   // dump (JobStatusDumpProto)
                    Proto d = job.message();
                    while (d.next()) {
                        if (d.field == 5 && d.wire == 2) pkg = d.string();                  // source_package_name
                        else if (d.field == 19 && d.wire == 0) earliest = Proto.zigzag(d.varint());   // time_until_earliest_runtime_ms
                        else if (d.field == 20 && d.wire == 0) latest = Proto.zigzag(d.varint());     // time_until_latest_runtime_ms
                        else d.skip();
                    }
                } else if ((job.field == 10 || job.field == 5 || job.field == 6) && job.wire == 0) {   // ready to be executed, pending, active
                    now |= job.varint() != 0;
                } else job.skip();
            }
            boolean soon = earliest > 0 && earliest <= WINDOW_MS || latest > 0 && latest <= WINDOW_MS;
            if (pkg != null && (now || soon) && !system(pkg, system)) return pkg;
        }
        return null;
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

    /** Nothing left to do: a command that holds cmd.lock (box.sh am) keeps the broker; checked again at the next poll. */
    private static void end() {
        int l = nLock(System.getenv("AHL_RUN") + "/cmd.lock");
        if (l < 0) return;
        D.log("broker: nothing to do for " + IDLE_MS / 1000 + " s, ends");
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
                case 2: p += (int) varint(); break;
                case 5: p += 4; break;
                default: p = end;   // groups: not in these dumps
            }
        }
    }
}
