package ahl;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.IOnAppsChangedListener;
import android.content.pm.IncrementalStatesInfo;
import android.content.pm.LauncherActivityInfoInternal;
import android.content.pm.PackageManager;
import android.content.pm.ParceledListSlice;
import android.content.pm.ResolveInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.RemoteCallbackList;
import android.os.RemoteException;
import android.os.UserHandle;
import java.util.ArrayList;
import java.util.List;

/**
 * LauncherAppsService ("launcherapps") for one user without profiles: the launcher activities, their packages and their
 * changes come from the package manager with the caller's identity (so its package visibility holds), a launch starts the
 * main activity. Shortcuts: no app is the default launcher here (no home role holder is the system's launcher), so none
 * has the shortcut host permission and the shortcut calls fail as there for such a caller.
 */
final class Launcher extends android.content.pm.ILauncherApps.Stub {
    private final RemoteCallbackList<IOnAppsChangedListener> listeners = new RemoteCallbackList<>();

    Launcher() {
        // package changes as the package monitors hear them (Pm.notifyMonitors)
        Broker.pm.monitors.register(new android.os.IRemoteCallback.Stub() {
            @Override public void sendResult(Bundle b) { changed(b.getParcelable(PackageManager.EXTRA_PACKAGE_MONITOR_CALLBACK_RESULT, Intent.class)); }
        });
    }
    @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    /** verifyCallingPackage, and a user of the caller's profile group (user 0 only) */
    private static void caller(String pkg) {
        Pm.Pkg k = Broker.pm.forUid(Binder.getCallingUid());
        if (k != null && !k.name.equals(pkg)) throw new SecurityException("Calling package name mismatch");
    }
    private static boolean user(UserHandle u) { return u != null && u.getIdentifier() == 0; }
    private static LauncherActivityInfoInternal info(ActivityInfo a) {
        return new LauncherActivityInfoInternal(a, new IncrementalStatesInfo(false, 1f, 0), UserHandle.of(0), false);
    }
    private static Intent main(String pkg) { return new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg); }

    public void addOnAppsChangedListener(String pkg, IOnAppsChangedListener l) { caller(pkg); listeners.register(l, Binder.getCallingUid()); }
    public void removeOnAppsChangedListener(IOnAppsChangedListener l) { listeners.unregister(l); }
    private void changed(Intent i) {
        if (i == null || i.getData() == null) return;
        String pkg = i.getData().getSchemeSpecificPart(), a = i.getAction();
        boolean replacing = i.getBooleanExtra(Intent.EXTRA_REPLACING, false);
        int n = listeners.beginBroadcast();
        try {
            for (int k = 0; k < n; k++) {
                IOnAppsChangedListener l = listeners.getBroadcastItem(k);
                try {   // LauncherAppsService.MyPackageMonitor: a replaced package is changed
                    if (Intent.ACTION_PACKAGE_ADDED.equals(a)) { if (replacing) l.onPackageChanged(UserHandle.of(0), pkg); else l.onPackageAdded(UserHandle.of(0), pkg); }
                    else if (Intent.ACTION_PACKAGE_REMOVED.equals(a)) { if (!replacing) l.onPackageRemoved(UserHandle.of(0), pkg); }
                    else if (Intent.ACTION_PACKAGE_CHANGED.equals(a)) l.onPackageChanged(UserHandle.of(0), pkg);
                } catch (RemoteException e) { /* gone */ }
            }
        } finally { listeners.finishBroadcast(); }
    }

    public ParceledListSlice getLauncherActivities(String callingPkg, String pkg, UserHandle u) {
        caller(callingPkg);
        if (!user(u)) return null;   // canAccessProfile
        Intent i = main(pkg);
        List<LauncherActivityInfoInternal> l = new ArrayList<>();
        for (Object o : Broker.pm.queryIntentActivities(i, null, 0, 0).getList()) l.add(info(((ResolveInfo) o).activityInfo));
        return new ParceledListSlice<>(l);
    }
    public LauncherActivityInfoInternal resolveLauncherActivityInternal(String callingPkg, ComponentName c, UserHandle u) {
        caller(callingPkg);
        if (!user(u)) return null;
        ActivityInfo a = Broker.pm.getActivityInfo(c, 0, 0);
        return a == null ? null : info(a);
    }
    public void startActivityAsUser(android.app.IApplicationThread t, String callingPkg, String featureId, ComponentName c, android.graphics.Rect bounds,
            Bundle opts, UserHandle u) {
        caller(callingPkg);
        if (!user(u)) throw new SecurityException("Cannot start activity for a user the caller cannot access");
        // LauncherAppsService.startActivityAsUser: only an exported launcher activity of the component's package
        boolean launcher = false;
        for (Object o : Broker.pm.queryIntentActivities(main(c.getPackageName()), null, 0, 0).getList()) {
            ActivityInfo a = ((ResolveInfo) o).activityInfo;
            launcher |= a.name.equals(c.getClassName()) && a.exported;
        }
        if (!launcher) throw new SecurityException("Attempt to launch activity without  category Intent.CATEGORY_LAUNCHER " + c);
        Intent i = main(null).setComponent(c).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        i.setSourceBounds(bounds);
        Pm.Pkg k = Broker.pm.forUid(Binder.getCallingUid());
        long id = Binder.clearCallingIdentity();
        int uid = k != null ? k.uid : android.os.Process.SYSTEM_UID;
        try { Am.startActivityAs(uid, -1, callingPkg, i, null); } finally { Binder.restoreCallingIdentity(id); }
    }
    public boolean isPackageEnabled(String callingPkg, String pkg, UserHandle u) {
        caller(callingPkg);
        if (!user(u)) return false;
        ApplicationInfo a = Broker.pm.getApplicationInfo(pkg, 0, 0);
        return a != null && a.enabled;
    }
    public boolean isActivityEnabled(String callingPkg, ComponentName c, UserHandle u) {
        caller(callingPkg);
        return user(u) && Broker.pm.getActivityInfo(c, 0, 0) != null;
    }
    public ApplicationInfo getApplicationInfo(String callingPkg, String pkg, int flags, UserHandle u) {
        caller(callingPkg);
        return user(u) ? Broker.pm.getApplicationInfo(pkg, flags, 0) : null;
    }
    public Bundle getSuspendedPackageLauncherExtras(String pkg, UserHandle u) { return null; }   // nothing is suspended here
    public boolean shouldHideFromSuggestions(String pkg, UserHandle u) { return false; }
    public List<UserHandle> getUserProfiles() { return List.of(UserHandle.of(0)); }
    /** UserManagerService.getLauncherUserInfo for the one user (the full system user, serial 0; no private profile, so
     *  its configuration bundle is empty); another user is not of the caller's profile group: null, as there. */
    public android.content.pm.LauncherUserInfo getLauncherUserInfo(UserHandle u) {
        if (!user(u)) return null;
        return new android.content.pm.LauncherUserInfo.Builder(android.os.UserManager.USER_TYPE_FULL_SYSTEM, 0, new Bundle()).build();
    }
    /** As LauncherAppsService: the caller's uid modes of the two archive app ops (the icon overlay of archived apps, the
     *  confirmation before an unarchival), set with the system's identity. */
    public void setArchiveCompatibilityOptions(boolean iconOverlay, boolean unarchivalConfirmation) {
        int uid = Binder.getCallingUid();
        long id = Binder.clearCallingIdentity();
        try {
            Broker.appOps.setUidMode(android.app.AppOpsManager.OP_ARCHIVE_ICON_OVERLAY, uid, iconOverlay ? android.app.AppOpsManager.MODE_ALLOWED : android.app.AppOpsManager.MODE_IGNORED);
            Broker.appOps.setUidMode(android.app.AppOpsManager.OP_UNARCHIVAL_CONFIRMATION, uid, unarchivalConfirmation ? android.app.AppOpsManager.MODE_ALLOWED : android.app.AppOpsManager.MODE_IGNORED);
        } finally { Binder.restoreCallingIdentity(id); }
    }

    /** LauncherAppsService.getPreInstalledSystemPackages: the system image's packages the user may have (all for the one full
     *  user, UserSystemPackageInstaller without an allowlist); another user is not of the caller's profile group: none */
    public List<String> getPreInstalledSystemPackages(UserHandle u) {
        java.util.ArrayList<String> l = new java.util.ArrayList<>();
        if (!user(u)) return l;
        for (Pm.Pkg k : Broker.pm.byName.values())
            if (k.p != null && (k.p.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0) l.add(k.name);
        return l;
    }
    /** LauncherAppsService.getAppMarketActivityIntent: the app's page at its installer (ACTION_SHOW_APP_INFO, if the installer
     *  has that activity), else the app market (CATEGORY_APP_MARKET); a one-shot activity PendingIntent of the system */
    public android.content.IntentSender getAppMarketActivityIntent(String callingPkg, String pkg, UserHandle u) {
        caller(callingPkg);
        if (!user(u)) return null;
        long id = Binder.clearCallingIdentity();
        try {
            Intent i = null;
            String installer = pkg == null ? null : Broker.pm.byName.containsKey(pkg) ? Broker.pm.getInstallerPackageName(pkg) : null;
            if (installer != null && Broker.pm.byName.containsKey(installer)) {
                i = new Intent(Intent.ACTION_SHOW_APP_INFO).setPackage(installer).putExtra(Intent.EXTRA_PACKAGE_NAME, pkg)
                        .putExtra(Intent.EXTRA_CALLING_PACKAGE, callingPkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (Broker.pm.resolveIntent(i, null, PackageManager.MATCH_ALL, 0) == null) i = null;
            }
            if (i == null) i = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MARKET).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            return new android.content.IntentSender(PendingIntents.get(android.app.ActivityManager.INTENT_SENDER_ACTIVITY, "android", null, null, 0,
                    new Intent[] {i}, new String[] {null}, android.app.PendingIntent.FLAG_ONE_SHOT | android.app.PendingIntent.FLAG_IMMUTABLE
                    | android.app.PendingIntent.FLAG_CANCEL_CURRENT, null, 0, android.os.Process.SYSTEM_UID));
        } finally { Binder.restoreCallingIdentity(id); }
    }

    /** LauncherAppsService: no private space here (and no system activity for its settings), so null */
    public android.content.IntentSender getPrivateSpaceSettingsIntent() { return null; }
    /** LauncherAppsService.getShortcutConfigActivities: the package's ACTION_CREATE_SHORTCUT activities */
    public ParceledListSlice getShortcutConfigActivities(String callingPkg, String pkg, UserHandle u) {
        if (!user(u)) return null;
        List<LauncherActivityInfoInternal> l = new ArrayList<>();
        for (Object o : Broker.pm.queryIntentActivities(new Intent(Intent.ACTION_CREATE_SHORTCUT).setPackage(pkg), null, 0, 0).getList())
            l.add(info(((ResolveInfo) o).activityInfo));
        return new ParceledListSlice<>(l);
    }
    /** LauncherAppsService.ensureShortcutPermission: shortcut host only (see below) */
    public android.content.IntentSender getShortcutConfigActivityIntent(String callingPkg, ComponentName c, UserHandle u) { caller(callingPkg); throw noHost(); }
    /** LauncherAppsService.showAppDetailsAsUser: the settings' app details for the package, started for the caller */
    public void showAppDetailsAsUser(android.app.IApplicationThread t, String callingPkg, String featureId, ComponentName c, android.graphics.Rect bounds,
            Bundle opts, UserHandle u) {
        if (!user(u)) return;
        Pm.Pkg target = Broker.pm.byName.get(c.getPackageName());
        Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", c.getPackageName(), null))
                .putExtra("uId", target != null ? target.uid : -1).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        i.setSourceBounds(bounds);
        Am.startActivityAs(Binder.getCallingUid(), Binder.getCallingPid(), callingPkg, i, null);
    }

    // shortcuts: ShortcutService.hasShortcutHostPermission is the default launcher's only (see above)
    public boolean hasShortcutHostPermission(String callingPkg) { caller(callingPkg); return false; }
    private static SecurityException noHost() { return new SecurityException("Caller can't access shortcut information"); }
    public ParceledListSlice getShortcuts(String callingPkg, android.content.pm.ShortcutQueryWrapper q, UserHandle u) { caller(callingPkg); throw noHost(); }
    public android.app.PendingIntent getShortcutIntent(String callingPkg, String pkg, String id, Bundle opts, UserHandle u) {
        java.util.Objects.requireNonNull(callingPkg); java.util.Objects.requireNonNull(pkg); java.util.Objects.requireNonNull(id); java.util.Objects.requireNonNull(u);
        caller(callingPkg); throw noHost();
    }

    // installer sessions as a launcher sees them (one user, no hidden profile, every package visible here)
    public ParceledListSlice getAllSessions(String callingPkg) {
        caller(callingPkg);
        long id = Binder.clearCallingIdentity();
        try { return Broker.pm.installs.getAllSessions(0); } finally { Binder.restoreCallingIdentity(id); }
    }
    public void registerPackageInstallerCallback(String callingPkg, android.content.pm.IPackageInstallerCallback cb) {
        caller(callingPkg);
        Broker.pm.installs.registerCallback(cb, 0);
    }
    /** LauncherAppsService.startSessionDetailsActivityAsUser: the app store's page of the session's app (market://details) */
    public void startSessionDetailsActivityAsUser(android.app.IApplicationThread t, String callingPkg, String featureId,
            android.content.pm.PackageInstaller.SessionInfo info, android.graphics.Rect bounds, Bundle opts, UserHandle u) {
        if (!user(u)) return;
        Intent i = new Intent(Intent.ACTION_VIEW)
                .setData(new android.net.Uri.Builder().scheme("market").authority("details").appendQueryParameter("id", info.appPackageName).build())
                .putExtra(Intent.EXTRA_REFERRER, new android.net.Uri.Builder().scheme("android-app").authority(callingPkg).build())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        i.setSourceBounds(bounds);
        Am.startActivityAs(Binder.getCallingUid(), Binder.getCallingPid(), callingPkg, i, null);
    }
    public void pinShortcuts(String callingPkg, String pkg, List<String> ids, UserHandle u) { caller(callingPkg); throw noHost(); }
    public boolean startShortcut(String callingPkg, String pkg, String featureId, String id, android.graphics.Rect bounds, Bundle opts, int userId) {
        caller(callingPkg); throw noHost();
    }
    public int getShortcutIconResId(String callingPkg, String pkg, String id, int userId) { caller(callingPkg); throw noHost(); }
    public android.os.ParcelFileDescriptor getShortcutIconFd(String callingPkg, String pkg, String id, int userId) { caller(callingPkg); throw noHost(); }
    public String getShortcutIconUri(String callingPkg, String pkg, String id, int userId) { caller(callingPkg); throw noHost(); }
}
