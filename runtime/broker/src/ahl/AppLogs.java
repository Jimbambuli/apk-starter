package ahl;

import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The log of each app as a file of the desktop (AHL_LOG/PACKAGE.log, Zygote.log) on the device-ART path. There an app
 * logs to logd as on a device (RuntimeInit sends System.out and System.err there, too); one logcat of the world follows
 * the app buffers (`-v threadtime`), and each line of an app process goes to the file of its package. The process is
 * told by its pid, as ahl.SystemZygote forked it or ActivityManagerService has it (getRunningAppProcesses): logd knows a writer by its credentials,
 * and an app's sandbox maps its uid only inside, so logd sees the desktop user's uid for every process of the world.
 * The user reads the file there, and the starter's open_logs and recordings take it from there, as on the host-ART path.
 * The lines of this process (system_server's: PackageManagerService, ActivityManagerService ...) go to AHL_LOG/system.log.
 */
final class AppLogs {
    /** threadtime: DATE TIME PID TID PRIO TAG: MESSAGE (logprint.cpp) */
    private static final Pattern LINE = Pattern.compile("^\\S+ \\S+ +(\\d+) .*$");

    /** pid -> package of the processes ahl.SystemZygote had forked, known before their first line (AMS knows a process
     *  only once it attached) */
    private static final Map<Integer, String> FORKED = new java.util.concurrent.ConcurrentHashMap<>();
    static void forked(int pid, String pkg) { FORKED.put(pid, pkg); }

    static void start() {
        Thread t = new Thread(AppLogs::follow, "app logs");
        t.setDaemon(true);
        t.start();
    }

    private static void follow() {
        ProcessBuilder pb = new ProcessBuilder("/system/bin/logcat", "-b", "main,system,crash", "-v", "threadtime");
        pb.environment().clear();
        pb.environment().put("PATH", "/system/bin");
        pb.redirectError(ProcessBuilder.Redirect.to(new java.io.File("/dev/null")));   // no Redirect.DISCARD on Android
        android.app.ActivityManager am = SystemServices.ctx.getSystemService(android.app.ActivityManager.class);
        Map<Integer, String> names = new HashMap<>();   // pid -> package from getRunningAppProcesses; "" for a process of no app
        Map<String, OutputStream> files = new HashMap<>();
        long asked = 0;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(pb.start().getInputStream(), StandardCharsets.UTF_8))) {
            for (String l; (l = r.readLine()) != null; ) {
                Matcher m = LINE.matcher(l);
                if (!m.matches()) continue;
                int pid = Integer.parseInt(m.group(1));
                String pkg = pid == android.os.Process.myPid() ? "system" : FORKED.getOrDefault(pid, names.get(pid));
                long now = android.os.SystemClock.uptimeMillis();
                // a process not seen yet, or not as an app's (it may not have attached yet): asked again, at most once a second
                if (pkg == null || pkg.isEmpty() && now - asked > 1000) {
                    asked = now;
                    java.util.List<android.app.ActivityManager.RunningAppProcessInfo> ps = am.getRunningAppProcesses();
                    if (ps != null) for (android.app.ActivityManager.RunningAppProcessInfo p : ps)
                        if (android.os.UserHandle.getAppId(p.uid) >= android.os.Process.FIRST_APPLICATION_UID && p.pkgList != null && p.pkgList.length > 0)
                            names.put(p.pid, p.pkgList[0]);
                    pkg = names.computeIfAbsent(pid, x -> "");
                }
                if (pkg.isEmpty()) continue;
                OutputStream o = files.get(pkg);
                try {
                    if (o == null) files.put(pkg, o = new FileOutputStream(Zygote.log(pkg), true));
                    o.write((l + "\n").getBytes(StandardCharsets.UTF_8));
                    o.flush();
                } catch (IOException e) {
                    D.log("broker: log of " + pkg + ": " + e);
                    files.remove(pkg);
                }
            }
        } catch (IOException e) { D.log("broker: logcat: " + e); }
        D.log("broker: logcat ended: no app logs as files from now on");
    }
}
