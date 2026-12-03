package android.app;
import android.os.*;
public interface IActivityManager extends IInterface {
    int checkPermission(String permission, int pid, int uid) throws RemoteException;
    int handleIncomingUser(int callingPid, int callingUid, int userId, boolean allowAll, boolean requireFull, String name, String callerPackage) throws RemoteException;
    int getCurrentUserId() throws RemoteException;
    boolean clearApplicationUserData(String packageName, boolean keepState, android.content.pm.IPackageDataObserver observer, int userId) throws RemoteException;
    void unstableProviderDied(android.os.IBinder connection) throws RemoteException;
    void frozenBinderTransactionDetected(int debugPid, int code, int flags, int err) throws RemoteException;
    int checkUriPermission(android.net.Uri uri, int pid, int uid, int mode, int userId, android.os.IBinder callerToken) throws RemoteException;
    int[] checkUriPermissions(java.util.List<android.net.Uri> uris, int pid, int uid, int mode, int userId, android.os.IBinder callerToken) throws RemoteException;
    int checkPermissionForDevice(String permission, int pid, int uid, int deviceId) throws RemoteException;
    void attachApplication(IApplicationThread app, long startSeq) throws RemoteException;
    void finishAttachApplication(long startSeq, long timestampApplicationOnCreateNs) throws RemoteException;
    void handleApplicationCrash(IBinder app, ApplicationErrorReport.ParcelableCrashInfo crashInfo) throws RemoteException;
    void setActivityController(android.app.IActivityController watcher, boolean imAMonkey) throws RemoteException;
    boolean handleApplicationWtf(IBinder app, String tag, boolean system, ApplicationErrorReport.ParcelableCrashInfo crashInfo,
            int immediateCallerPid) throws RemoteException;
    void getMimeTypeFilterAsync(android.net.Uri uri, int userId, android.os.RemoteCallback resultCallback) throws android.os.RemoteException;
    void publishContentProviders(IApplicationThread caller, java.util.List<ContentProviderHolder> providers) throws android.os.RemoteException;
    boolean refContentProvider(android.os.IBinder connection, int stableDelta, int unstableDelta) throws android.os.RemoteException;
    void removeContentProvider(android.os.IBinder connection, boolean stable) throws android.os.RemoteException;
    ContentProviderHolder getContentProvider(IApplicationThread caller, String callingPackage, String name, int userId,
            boolean stable) throws RemoteException;
    android.content.ComponentName startService(IApplicationThread caller, android.content.Intent service, String resolvedType,
            boolean requireForeground, String callingPackage, String callingFeatureId, int userId) throws RemoteException;
    int stopService(IApplicationThread caller, android.content.Intent service, String resolvedType, int userId) throws RemoteException;
    boolean stopServiceToken(android.content.ComponentName className, IBinder token, int startId) throws RemoteException;
    int bindService(IApplicationThread caller, IBinder token, android.content.Intent service, String resolvedType,
            IServiceConnection connection, long flags, String callingPackage, int userId) throws RemoteException;
    int bindServiceInstance(IApplicationThread caller, IBinder token, android.content.Intent service, String resolvedType,
            IServiceConnection connection, long flags, String instanceName, String callingPackage, int userId) throws RemoteException;
    boolean unbindService(IServiceConnection connection) throws RemoteException;
    void publishService(IBinder token, IBinder bindToken, IBinder service) throws RemoteException;
    void unbindFinished(IBinder token, IBinder bindToken) throws RemoteException;
    void serviceDoneExecuting(IBinder token, int type, int startId, int res) throws RemoteException;
    void updateServiceGroup(IServiceConnection connection, int group, int importance) throws RemoteException;
    void setServiceForeground(android.content.ComponentName className, IBinder token, int id, Notification notification, int flags,
            int foregroundServiceType) throws RemoteException;
    android.content.Intent registerReceiver(IApplicationThread caller, String callerPackage, android.content.IIntentReceiver receiver,
            android.content.IntentFilter filter, String requiredPermission, int userId, int flags) throws RemoteException;
    android.content.Intent registerReceiverWithFeature(IApplicationThread caller, String callerPackage, String callingFeatureId,
            String receiverId, android.content.IIntentReceiver receiver, android.content.IntentFilter filter, String requiredPermission,
            int userId, int flags) throws RemoteException;
    void unregisterReceiver(android.content.IIntentReceiver receiver) throws RemoteException;
    int broadcastIntent(IApplicationThread caller, android.content.Intent intent, String resolvedType, android.content.IIntentReceiver resultTo,
            int resultCode, String resultData, Bundle map, String[] requiredPermissions, int appOp, Bundle options, boolean serialized,
            boolean sticky, int userId) throws RemoteException;
    int broadcastIntentWithFeature(IApplicationThread caller, String callingFeatureId, android.content.Intent intent, String resolvedType,
            android.content.IIntentReceiver resultTo, int resultCode, String resultData, Bundle map, String[] requiredPermissions,
            String[] excludePermissions, String[] excludePackages, int appOp, Bundle options, boolean serialized, boolean sticky,
            int userId) throws RemoteException;
    void unbroadcastIntent(IApplicationThread caller, android.content.Intent intent, int userId) throws RemoteException;
    void finishReceiver(IBinder who, int resultCode, String resultData, Bundle map, boolean abortBroadcast, int flags) throws RemoteException;
    android.content.IIntentSender getIntentSender(int type, String packageName, IBinder token, String resultWho, int requestCode,
            android.content.Intent[] intents, String[] resolvedTypes, int flags, Bundle options, int userId) throws RemoteException;
    android.content.IIntentSender getIntentSenderWithFeature(int type, String packageName, String featureId, IBinder token,
            String resultWho, int requestCode, android.content.Intent[] intents, String[] resolvedTypes, int flags, Bundle options,
            int userId) throws RemoteException;
    int sendIntentSender(IApplicationThread caller, android.content.IIntentSender target, IBinder allowlistToken, int code,
            android.content.Intent intent, String resolvedType, android.content.IIntentReceiver finishedReceiver, String requiredPermission,
            Bundle options) throws RemoteException;
    void cancelIntentSender(android.content.IIntentSender sender) throws RemoteException;
    ActivityManager.PendingIntentInfo getInfoForIntentSender(android.content.IIntentSender sender) throws RemoteException;
    boolean registerIntentSenderCancelListenerEx(android.content.IIntentSender sender, com.android.internal.os.IResultReceiver receiver) throws RemoteException;
    void unregisterIntentSenderCancelListener(android.content.IIntentSender sender, com.android.internal.os.IResultReceiver receiver) throws RemoteException;
    boolean isIntentSenderAnActivity(android.content.IIntentSender sender) throws RemoteException;
    boolean isIntentSenderTargetedToPackage(android.content.IIntentSender sender) throws RemoteException;
    android.content.pm.ParceledListSlice<ApplicationExitInfo> getHistoricalProcessExitReasons(String packageName, int pid, int maxNum,
            int userId) throws RemoteException;
    void setRenderThread(int tid) throws RemoteException;
    void reportOptimizationInfo(IBinder token, String compilerFilter, String compilationReason) throws RemoteException;
    boolean startInstrumentation(android.content.ComponentName className, String profileFile, int flags, Bundle arguments, IInstrumentationWatcher watcher,
            IUiAutomationConnection connection, int userId, String abiOverride) throws RemoteException;
    void finishInstrumentation(IApplicationThread target, int resultCode, Bundle results) throws RemoteException;
    void addInstrumentationResults(IApplicationThread target, Bundle results) throws RemoteException;
    void startDelegateShellPermissionIdentity(int uid, String[] permissions) throws RemoteException;
    void stopDelegateShellPermissionIdentity() throws RemoteException;
    java.util.List<String> getDelegatedShellPermissions() throws RemoteException;
    abstract class Stub extends Binder implements IActivityManager {
        public Stub(PermissionEnforcer e) {}
        public IBinder asBinder() { return this; }
        public static IActivityManager asInterface(IBinder b) { return null; }
    }
}
