package com.android.server.accounts;

import android.content.Context;
import android.os.IBinder;
import com.android.server.LocalServices;
import android.content.pm.PackageManagerInternal;

/**
 * AccountManager's service: AOSP's AccountManagerService (services.jar) unchanged, started as its Lifecycle does for
 * user 0 (onStart, onUserUnlocking). Its AccountAuthenticatorCache (RegisteredServicesCache) finds the authenticators
 * of installed apps (android.accounts.AccountAuthenticator services and their XML), its databases keep the accounts
 * with their visibility (/data/system_de/0, /data/system_ce/0 of the broker), its sessions bind to the authenticator
 * services of the apps. In this package for the package-private Injector and onUnlockUser.
 * What it asks of PackageManagerInternal comes from the broker's package manager (Host).
 */
public final class AhlAccounts {
    private AhlAccounts() {}

    /** The package manager's answers AccountManagerService needs (PackageManagerInternal). */
    public interface Host {
        /** PackageManagerInternal.hasSignatureCapability: the signers of uid a are those of uid b or a past one of them. */
        boolean hasSignatureCapability(int a, int b, int capability);
        int getPackageUid(String pkg, long flags, int userId);
        /** true: the caller does not see the package (package visibility) */
        boolean filterAppAccess(String pkg, int callingUid, int userId);
        /** PackageManagerInternal.getInstalledApplications: every installed package (no visibility filtering here) */
        java.util.List<android.content.pm.ApplicationInfo> getInstalledApplications(long flags, int userId);
        /** PackageManager.checkUidSignatures (one user: the same for all users) */
        int checkUidSignatures(int a, int b);
        /** PackageManagerService.getHomeActivitiesAsUser: every home screen into out, the default one (null: none) */
        android.content.ComponentName getHomeActivities(java.util.List<android.content.pm.ResolveInfo> out);
    }

    /**
     * PackageManagerInternal of this process with only what AccountManagerService, ShortcutService and InputMethodManagerService call. Compiled against the class's
     * stub (broker/stubs): the other abstract methods of services.jar's class stay unimplemented here (a call to one of
     * them would be an AbstractMethodError, as for any class compiled before a method was added).
     */
    static final class Pmi extends PackageManagerInternal {
        final Host h;
        Pmi(Host h) { this.h = h; }
        @Override public boolean hasSignatureCapability(int a, int b, int capability) { return h.hasSignatureCapability(a, b, capability); }
        @Override public int getPackageUid(String pkg, long flags, int userId) { return h.getPackageUid(pkg, flags, userId); }
        /** PackageManagerService.isSameApp (no SDK sandbox here) */
        @Override public boolean isSameApp(String pkg, int callingUid, int userId) { return isSameApp(pkg, 0, callingUid, userId); }
        @Override public boolean isSameApp(String pkg, long flags, int callingUid, int userId) {
            return pkg != null && android.os.UserHandle.isSameApp(h.getPackageUid(pkg, flags, userId), callingUid);
        }
        @Override public boolean filterAppAccess(String pkg, int callingUid, int userId, boolean filterUninstalled) { return h.filterAppAccess(pkg, callingUid, userId); }
        @Override public java.util.List<android.content.pm.ApplicationInfo> getInstalledApplications(long flags, int userId, int callingUid) { return h.getInstalledApplications(flags, userId); }
        /** no instant apps here (PackageManagerService installs none) */
        @Override public boolean isInstantApp(String pkg, int userId) { return false; }
        @Override public int checkUidSignaturesForAllUsers(int a, int b) { return h.checkUidSignatures(a, b); }
        @Override public android.content.ComponentName getHomeActivitiesAsUser(java.util.List<android.content.pm.ResolveInfo> out, int userId) { return h.getHomeActivities(out); }
        @Override public android.content.ComponentName getDefaultHomeActivity(int userId) { return h.getHomeActivities(new java.util.ArrayList<>()); }
        /** no package visibility filtering here (getInstalledApplications): every package already sees the other */
        @Override public void grantImplicitAccess(int userId, android.content.Intent intent, int recipientAppId, int visibleUid, boolean direct) { }
    }

    /** PackageManagerInternal of this process (Pmi), for the other services of services.jar too (ahl.SystemServices) */
    public static synchronized void packageManagerInternal(Host h) {
        if (LocalServices.getService(PackageManagerInternal.class) == null) LocalServices.addService(PackageManagerInternal.class, new Pmi(h));
    }

    public static IBinder start(Context c, Host h) {
        packageManagerInternal(h);
        // the user's system directories, which UserDataPreparer makes on a device (the databases live there)
        android.os.Environment.getDataSystemDeDirectory(0).mkdirs();
        android.os.Environment.getDataSystemCeDirectory(0).mkdirs();
        AccountManagerService s = new AccountManagerService(new AccountManagerService.Injector(c));
        s.onUnlockUser(0);
        return s;
    }
}
