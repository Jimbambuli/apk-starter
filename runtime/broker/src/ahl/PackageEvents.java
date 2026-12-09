package ahl;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;

/**
 * What the desktop side does when the unchanged PackageManager installs or removes an app, as a launcher
 * does it on a device: a receiver of PACKAGE_ADDED and PACKAGE_REMOVED (all users) writes or removes the app's desktop entry
 * (DesktopEntries) and logs the installation with its installer (getInstallSourceInfo). On its own thread: the entry's icon
 * is drawn there.
 */
final class PackageEvents extends BroadcastReceiver {
    private static android.os.Handler handler;

    static void start(Context sys) {
        android.os.HandlerThread t = new android.os.HandlerThread("package events");
        t.start();
        handler = t.getThreadHandler();
        IntentFilter f = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
        f.addAction(Intent.ACTION_PACKAGE_REMOVED);
        f.addDataScheme("package");
        sys.registerReceiverAsUser(new PackageEvents(), android.os.UserHandle.ALL, f, null, handler);
        handler.post(() -> DesktopEntries.missing(sys));
    }

    /** on the receiver's thread, e.g. AppConfig's menu */
    static void run(Runnable r) {
        java.util.concurrent.FutureTask<Void> t = new java.util.concurrent.FutureTask<>(r, null);
        handler.post(t);
        try { t.get(); }
        catch (InterruptedException | java.util.concurrent.ExecutionException e) { D.log("broker: " + e); }
    }

    @Override public void onReceive(Context c, Intent i) {
        String pkg = i.getData() == null ? null : i.getData().getSchemeSpecificPart();
        if (pkg == null) return;
        boolean replacing = i.getBooleanExtra(Intent.EXTRA_REPLACING, false);
        Context sys = SystemServices.ctx;
        if (Intent.ACTION_PACKAGE_REMOVED.equals(i.getAction())) {
            if (!replacing) DesktopEntries.removed(pkg);
            return;
        }
        PackageManager pm = sys.getPackageManager();
        String by = null;
        long version = -1;
        try {
            by = pm.getInstallSourceInfo(pkg).getInstallingPackageName();
            version = pm.getPackageInfo(pkg, 0).getLongVersionCode();
        } catch (PackageManager.NameNotFoundException e) { /* removed meanwhile */ }
        D.log("broker: installed " + pkg + " uid " + i.getIntExtra(Intent.EXTRA_UID, -1) + " versionCode " + version + " by " + by
                + (replacing ? " (update)" : ""));
        DesktopEntries.installed(pkg, sys);
    }
}
