package io.github.jimbambuli.apkstarter;

import android.app.AppOpsManager;
import android.content.Context;
import android.content.pm.PackageInfo;

import java.util.Arrays;

/** An app's "install unknown apps": the app op REQUEST_INSTALL_PACKAGES, kept by the system as its settings set it
 *  (AppStateInstallAppsBridge, ExternalSourcesDetails). */
final class UnknownSources {
    /** AppOpsManager.OPSTR_REQUEST_INSTALL_PACKAGES (system API) */
    private static final String OP = "android:request_install_packages";

    static boolean allowed(Context c, int uid, String pkg) {
        return c.getSystemService(AppOpsManager.class).unsafeCheckOpNoThrow(OP, uid, pkg) == AppOpsManager.MODE_ALLOWED;
    }

    /** InstallRepository.handleUnknownSources: the op noted for the source app; not decided yet: errored, as the
     *  system's installer sets it. */
    static boolean noteAllowed(Context c, String pkg) {
        int uid;
        try {
            uid = c.getPackageManager().getPackageUid(pkg, 0);
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return false;
        }
        int mode = c.getSystemService(AppOpsManager.class).noteOpNoThrow(OP, uid, pkg, null, "Started package installation activity");
        if (mode == AppOpsManager.MODE_DEFAULT) set(c, uid, pkg, false);
        return mode == AppOpsManager.MODE_ALLOWED;
    }

    /** InstallAppsState.isPotentialAppSource: the app asks for REQUEST_INSTALL_PACKAGES or the user decided already. */
    static boolean potentialSource(Context c, PackageInfo p) {
        return requests(p) || c.getSystemService(AppOpsManager.class).unsafeCheckOpNoThrow(OP, p.applicationInfo.uid,
                p.packageName) != AppOpsManager.MODE_DEFAULT;
    }

    static boolean requests(PackageInfo p) {
        return p.requestedPermissions != null
                && Arrays.asList(p.requestedPermissions).contains("android.permission.REQUEST_INSTALL_PACKAGES");
    }

    /** AppOpsManager.setMode (system API, MANAGE_APP_OPS_MODES): allowed, or errored as the settings do when switched off. */
    static void set(Context c, int uid, String pkg, boolean on) {
        try {
            AppOpsManager.class.getMethod("setMode", String.class, int.class, String.class, int.class)
                    .invoke(c.getSystemService(AppOpsManager.class), OP, uid, pkg,
                            on ? AppOpsManager.MODE_ALLOWED : AppOpsManager.MODE_ERRORED);
        } catch (ReflectiveOperationException e) {
            android.util.Log.e("UnknownSources", pkg, e);
        }
    }

    private UnknownSources() {}
}
