package android.app;
/** Compile-time stub of framework.jar's ActivityManagerInternal: the part the broker implements (probe.SystemServices). */
public abstract class ActivityManagerInternal {
    public abstract int handleIncomingUser(int callingPid, int callingUid, int userId, boolean allowAll, int allowMode, String name, String callerPackage);
    public abstract boolean isAppForeground(int uid);
    public abstract void logFgsApiBegin(int apiType, int uid, int pid);
    public abstract void logFgsApiEnd(int apiType, int uid, int pid);
}
