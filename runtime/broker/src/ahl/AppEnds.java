package ahl;

import android.app.ApplicationExitInfo;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The end of an app's process, told to the starter app (APP_ENDED: package, exit_code, signal, open_logs), as
 * ActivityManagerService records it (ApplicationExitInfo: the status the app's zygote reported, ahl.SystemZygote). An
 * end the app did not cause (a force stop, a permission revoked, the user's clear) is not told. exit_code as a shell has
 * it: the exit status, 128 + the signal for a signal, 10 for an uncaught exception (RuntimeInit kills the process before
 * its System.exit(10)). open_logs: a PendingIntent of the system that opens the folder of the app's log on the desktop
 * (OpenURI portal, OpenDirectory).
 */
final class AppEnds extends android.app.IProcessObserver.Stub {
    static final String APP_ENDED = AppConfig.STARTER + ".APP_ENDED", OPEN_LOGS = "io.github.jimbambuli.ahl.OPEN_LOGS";
    private static android.os.Handler handler;
    private final Map<Integer, String> pkgs = new ConcurrentHashMap<>();   // pid -> package of a running app process

    static void start(Context sys) throws android.os.RemoteException {
        android.os.HandlerThread t = new android.os.HandlerThread("app ends");
        t.start();
        handler = t.getThreadHandler();
        android.app.ActivityManager.getService().registerProcessObserver(new AppEnds());
        // the PendingIntent's broadcast comes from this uid (the system made it) and stays here (not exported)
        sys.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) { openLogs(i.getStringExtra("package")); }
        }, new IntentFilter(OPEN_LOGS), null, handler, Context.RECEIVER_NOT_EXPORTED);
    }

    @Override public void onProcessStarted(int pid, int processUid, int packageUid, String packageName, String processName) {
        if (android.os.UserHandle.getAppId(processUid) >= android.os.Process.FIRST_APPLICATION_UID && packageName != null) pkgs.put(pid, packageName);
    }
    @Override public void onForegroundActivitiesChanged(int pid, int uid, boolean foreground) { }
    @Override public void onForegroundServicesChanged(int pid, int uid, int serviceTypes) { }

    @Override public void onProcessDied(int pid, int uid) {
        String pkg = pkgs.remove(pid);
        if (pkg == null || pkg.equals(AppConfig.STARTER)) return;
        // ApplicationExitInfo is complete once the zygote's status arrived (AppExitInfoTracker): asked a moment later
        handler.postDelayed(() -> ended(pkg, pid, 0), 300);
    }

    private static void ended(String pkg, int pid, int tries) {
        Context sys = SystemServices.ctx;
        java.util.List<ApplicationExitInfo> l = sys.getSystemService(android.app.ActivityManager.class).getHistoricalProcessExitReasons(pkg, pid, 1);
        ApplicationExitInfo e = l.isEmpty() ? null : l.get(0);
        if ((e == null || e.getReason() == ApplicationExitInfo.REASON_UNKNOWN) && tries < 10) { handler.postDelayed(() -> ended(pkg, pid, tries + 1), 300); return; }
        if (e == null) { D.log("broker: process " + pkg + " pid " + pid + " ended, no exit info"); return; }
        int code, signal = -1;
        switch (e.getReason()) {
            case ApplicationExitInfo.REASON_EXIT_SELF: code = e.getStatus(); if (code == 0) return; break;
            case ApplicationExitInfo.REASON_SIGNALED: case ApplicationExitInfo.REASON_CRASH_NATIVE: signal = e.getStatus(); code = 128 + signal; break;
            case ApplicationExitInfo.REASON_CRASH: code = 10; break;
            default: D.log("broker: process " + pkg + " pid " + pid + " ended: " + e.getReason() + " " + e.getDescription()); return;
        }
        D.log("broker: process " + pkg + " pid " + pid + " ended by itself: exit code " + code + " signal " + signal);
        Intent i = new Intent(APP_ENDED).setPackage(AppConfig.STARTER).putExtra("package", pkg).putExtra("exit_code", code).putExtra("signal", signal)
                .putExtra("open_logs", android.app.PendingIntent.getBroadcast(sys, pkg.hashCode(), new Intent(OPEN_LOGS).setPackage(sys.getPackageName())
                        .putExtra("package", pkg), android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT));
        sys.sendBroadcastAsUser(i, android.os.UserHandle.SYSTEM);
    }

    /** the folder of the app's log, its file selected (OpenURI portal: OpenDirectory with the file) */
    private static void openLogs(String pkg) {
        if (pkg == null) return;
        try (android.os.ParcelFileDescriptor f = android.os.ParcelFileDescriptor.open(D.logFile(pkg), android.os.ParcelFileDescriptor.MODE_READ_ONLY)) {
            Portal.request(Dbus.session(), "org.freedesktop.portal.OpenURI", "OpenDirectory", "sha{sv}", new Object[] {"", f.getFd()}, (r, m) -> { });
        } catch (Exception e) { D.log("broker: the log folder of " + pkg + " not opened: " + e); }
    }
}
