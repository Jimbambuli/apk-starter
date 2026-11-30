package probe;

import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The shell's package commands (uid 2000, as `pm`/`am` of PackageManagerShellCommand/ActivityManagerShellCommand), for
 * the command line apk-starter (broker/apk-starter): through the same public APIs as any installer, the broker checks
 * as for every caller (the shell holds INSTALL_PACKAGES and DELETE_PACKAGES).
 *   install SIZE...   the APK parts one after the other on stdin (as `pm install -S SIZE`), one session: base + splits
 *   uninstall PACKAGE | list | start PACKAGE
 * Prints Success / Failure [MESSAGE] as pm does; exit code 0 on success.
 */
final class Shell {
    static void log(String s) { System.out.println(s); System.out.flush(); }

    /** LocalIntentReceiver: the result of a session or uninstall, sent to this process by the broker. */
    static final class Receiver {
        final LinkedBlockingQueue<Intent> q = new LinkedBlockingQueue<>();
        final android.content.IIntentSender.Stub binder = new android.content.IIntentSender.Stub() {
            @Override public void send(int code, Intent intent, String resolvedType, android.os.IBinder allowlistToken,
                    android.content.IIntentReceiver finished, String requiredPermission, android.os.Bundle options) { q.offer(intent); }
        };
        IntentSender sender() { return new IntentSender((android.content.IIntentSender) binder); }
        Intent result() throws InterruptedException {
            Intent i = q.poll(10, TimeUnit.MINUTES);
            if (i == null) throw new IllegalStateException("no answer from the broker");
            return i;
        }
    }

    static int status(Intent r) {
        int st = r.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (st == PackageInstaller.STATUS_SUCCESS) { log("Success"); return 0; }
        log("Failure [" + r.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) + "]");
        return 1;
    }

    static int run(Context c, String[] a) throws Exception {
        PackageManager pm = c.getPackageManager();
        switch (a.length == 0 ? "" : a[0]) {
            case "install": {
                PackageInstaller pi = pm.getPackageInstaller();
                PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                int id = pi.createSession(p);
                Receiver rc = new Receiver();
                try (PackageInstaller.Session s = pi.openSession(id)) {
                    InputStream in = System.in;
                    byte[] buf = new byte[1 << 16];
                    for (int i = 1; i < a.length; i++) {
                        long left = Long.parseLong(a[i]);
                        try (OutputStream o = s.openWrite(i + ".apk", 0, left)) {
                            while (left > 0) {
                                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                                if (n < 0) throw new java.io.EOFException("stdin ended " + left + " bytes early (part " + i + ")");
                                o.write(buf, 0, n); left -= n;
                            }
                            s.fsync(o);
                        }
                    }
                    s.commit(rc.sender());
                }
                return status(rc.result());
            }
            case "uninstall": {
                Receiver rc = new Receiver();
                pm.getPackageInstaller().uninstall(a[1], rc.sender());
                return status(rc.result());
            }
            case "list":
                for (PackageInfo i : pm.getInstalledPackages(0))
                    log(i.packageName + " " + i.versionName + " (" + i.getLongVersionCode() + ") uid " + i.applicationInfo.uid
                            + ((i.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0 ? " system" : ""));
                return 0;
            case "start": {
                Intent launch = pm.getLaunchIntentForPackage(a[1]);
                if (launch == null) { log("Error: no launcher activity in " + a[1]); return 1; }
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                int r = android.app.ActivityTaskManager.getService().startActivity(null, "com.android.shell", null, launch, null, null, null, 0, 0, null, null);
                log(r >= 0 ? "Starting: " + launch.getComponent().flattenToShortString() : "Error: startActivity " + r);
                return r >= 0 ? 0 : 1;
            }
            default:
                log("usage: install SIZE... (APKs on stdin) | uninstall PACKAGE | list | start PACKAGE");
                return 2;
        }
    }
}
