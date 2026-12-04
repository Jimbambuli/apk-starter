package com.android.server.pm;

import android.content.Context;
import android.content.pm.ArchivedActivityParcel;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import java.util.List;

/** PackageArchiver's part of PMS.getArchivedPackage for an installed (not archived) package: its launcher activities with
 *  title and icon (createArchivedActivities, here in its package). */
public final class WegcArchive {
    private WegcArchive() { }

    /** as getArchivedPackageInternal: IllegalArgumentException when the package has no main activity */
    public static ArchivedActivityParcel[] activities(Context c, String pkg, android.os.UserHandle user) {
        try {   // getLauncherActivityInfos: LauncherApps of the system, with its identity
            List<LauncherActivityInfo> infos = android.os.Binder.withCleanCallingIdentity(() -> c.getSystemService(LauncherApps.class).getActivityList(pkg, user));
            if (infos.isEmpty()) throw new android.content.pm.PackageManager.NameNotFoundException("The app " + pkg + " does not have a main activity.");
            return PackageArchiver.createArchivedActivities(infos, c.getSystemService(android.app.ActivityManager.class).getLauncherLargeIconSize());
        } catch (Exception e) {
            throw new IllegalArgumentException("Package does not have a main activity", e);
        }
    }
}
