package android.app;
/** Compile-time stub of framework.jar's ActivityManagerInternal: the part the broker implements (ahl.SystemServices). */
public abstract class ActivityManagerInternal {
    public abstract int handleIncomingUser(int callingPid, int callingUid, int userId, boolean allowAll, int allowMode, String name, String callerPackage);
    public abstract boolean isAppForeground(int uid);
    public abstract int getUidProcessState(int uid);
    public abstract void ensureNotSpecialUser(int userId);
    public abstract int getCurrentUserId();
    public abstract boolean isSystemReady();
    public abstract void logFgsApiBegin(int apiType, int uid, int pid);
    public abstract void logFgsApiEnd(int apiType, int uid, int pid);
    public abstract boolean hasRunningForegroundService(int uid, int foregroundServiceType);
    public abstract void registerProcessObserver(IProcessObserver processObserver);
    public abstract void unregisterProcessObserver(IProcessObserver processObserver);
    public abstract int getTaskIdForActivity(android.os.IBinder token, boolean onlyRoot);
    public abstract void notifyMediaProjectionEvent(int uid, android.os.IBinder projectionToken, int event);
    public abstract boolean startForegroundServiceDelegate(ForegroundServiceDelegationOptions options, android.content.ServiceConnection connection);
    public abstract void stopForegroundServiceDelegate(ForegroundServiceDelegationOptions options);
    public abstract void stopForegroundServiceDelegate(android.content.ServiceConnection connection);
}
