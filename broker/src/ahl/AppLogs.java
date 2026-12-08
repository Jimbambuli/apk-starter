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
 * the app buffers with the uid of each line (`-v threadtime -v uid`), and each line of an app uid goes to the file of the
 * package the unchanged PackageManager has for that uid (the first of a shared uid). The user reads it there, and the
 * starter's open_logs and recordings take it from there, as on the host-ART path.
 */
final class AppLogs {
    /** threadtime with uid: DATE TIME UID PID TID PRIO TAG: MESSAGE (logprint.cpp; UID is numeric for app uids) */
    private static final Pattern LINE = Pattern.compile("^(\\S+ \\S+) +(\\d+) (.*)$");

    static void start() {
        Thread t = new Thread(AppLogs::follow, "app logs");
        t.setDaemon(true);
        t.start();
    }

    private static void follow() {
        ProcessBuilder pb = new ProcessBuilder("/system/bin/logcat", "-b", "main,system,crash", "-v", "threadtime", "-v", "uid");
        pb.environment().clear();
        pb.environment().put("PATH", "/system/bin");
        pb.redirectError(ProcessBuilder.Redirect.to(new java.io.File("/dev/null")));   // no Redirect.DISCARD on Android
        android.content.pm.PackageManager pm = SystemServices.ctx.getPackageManager();
        Map<Integer, String> names = new HashMap<>();
        Map<String, OutputStream> files = new HashMap<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(pb.start().getInputStream(), StandardCharsets.UTF_8))) {
            for (String l; (l = r.readLine()) != null; ) {
                Matcher m = LINE.matcher(l);
                if (!m.matches()) continue;
                int uid = Integer.parseInt(m.group(2));
                if (android.os.UserHandle.getAppId(uid) < android.os.Process.FIRST_APPLICATION_UID
                        || android.os.UserHandle.getAppId(uid) > android.os.Process.LAST_APPLICATION_UID) continue;
                String pkg = names.computeIfAbsent(uid, u -> { String[] p = pm.getPackagesForUid(u); return p == null || p.length == 0 ? null : p[0]; });
                if (pkg == null) { names.remove(uid); continue; }   // asked again: installed later
                OutputStream o = files.get(pkg);
                try {
                    if (o == null) files.put(pkg, o = new FileOutputStream(Zygote.log(pkg), true));
                    o.write((m.group(1) + " " + m.group(3) + "\n").getBytes(StandardCharsets.UTF_8));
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
