package android.content.pm;
/** Compile-time stub of services.jar's PackageManagerInternal: the methods the broker implements (AhlAccounts), and what it
 *  calls of the unchanged PackageManager's on the device-ART path (not abstract here: AhlAccounts does not implement it). */
public abstract class PackageManagerInternal {
    public abstract int getPackageUid(String packageName, long flags, int userId);
    public abstract boolean isSameApp(String packageName, int callingUid, int userId);
    public abstract boolean isSameApp(String packageName, long flags, int callingUid, int userId);
    public abstract boolean filterAppAccess(String packageName, int callingUid, int userId, boolean filterUninstalled);
    public abstract boolean hasSignatureCapability(int serverUid, int clientUid, int capability);
    public abstract java.util.List<ApplicationInfo> getInstalledApplications(long flags, int userId, int callingUid);
    public abstract boolean isInstantApp(String packageName, int userId);
    public abstract int checkUidSignaturesForAllUsers(int uid1, int uid2);
    public abstract android.content.ComponentName getDefaultHomeActivity(int userId);
    public abstract void grantImplicitAccess(int userId, android.content.Intent intent, int recipientAppId, int visibleUid, boolean direct);
    public abstract android.content.ComponentName getHomeActivitiesAsUser(java.util.List<ResolveInfo> allHomeCandidates, int userId);
    public com.android.server.pm.pkg.AndroidPackage getPackage(String packageName) { throw new UnsupportedOperationException(); }
}
