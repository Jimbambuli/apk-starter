package com.android.internal.app;
public interface IAppOpsService extends android.os.IInterface {
    int checkPackage(int uid, String packageName) throws android.os.RemoteException;
    int checkOperation(int code, int uid, String packageName) throws android.os.RemoteException;
    int checkOperationRaw(int code, int uid, String packageName, String attributionTag) throws android.os.RemoteException;
    int checkOperationRawForDevice(int code, int uid, String packageName, String attributionTag, int virtualDeviceId) throws android.os.RemoteException;
    int checkOperationForDevice(int code, int uid, String packageName, String attributionTag, int virtualDeviceId) throws android.os.RemoteException;
    int checkAudioOperation(int code, int usage, int uid, String packageName) throws android.os.RemoteException;
    android.app.SyncNotedAppOp noteOperation(int code, int uid, String packageName, String attributionTag, boolean shouldCollectAsyncNotedOp,
            String message, boolean shouldCollectMessage) throws android.os.RemoteException;
    android.app.SyncNotedAppOp noteOperationForDevice(int code, int uid, String packageName, String attributionTag, int virtualDeviceId,
            boolean shouldCollectAsyncNotedOp, String message, boolean shouldCollectMessage) throws android.os.RemoteException;
    android.app.SyncNotedAppOp startOperation(android.os.IBinder clientId, int code, int uid, String packageName, String attributionTag,
            boolean startIfModeDefault, boolean shouldCollectAsyncNotedOp, String message, boolean shouldCollectMessage, int attributionFlags,
            int attributionChainId) throws android.os.RemoteException;
    android.app.SyncNotedAppOp startOperationForDevice(android.os.IBinder clientId, int code, int uid, String packageName, String attributionTag,
            int virtualDeviceId, boolean startIfModeDefault, boolean shouldCollectAsyncNotedOp, String message, boolean shouldCollectMessage,
            int attributionFlags, int attributionChainId) throws android.os.RemoteException;
    void finishOperation(android.os.IBinder clientId, int code, int uid, String packageName, String attributionTag) throws android.os.RemoteException;
    void finishOperationForDevice(android.os.IBinder clientId, int code, int uid, String packageName, String attributionTag, int virtualDeviceId)
            throws android.os.RemoteException;
    int permissionToOpCode(String permission) throws android.os.RemoteException;
    boolean shouldCollectNotes(int opCode) throws android.os.RemoteException;
    void setUidMode(int code, int uid, int mode) throws android.os.RemoteException;
    void setMode(int code, int uid, String packageName, int mode) throws android.os.RemoteException;
    void resetAllModes(int reqUserId, String reqPackageName) throws android.os.RemoteException;
    java.util.List<String> getPackagesWithNonDefaultUidMode(int op, int mode, int userId) throws android.os.RemoteException;
    java.util.List<android.app.AppOpsManager.PackageOps> getPackagesForOps(int[] ops) throws android.os.RemoteException;
    java.util.List<android.app.AppOpsManager.PackageOps> getOpsForPackage(int uid, String packageName, int[] ops) throws android.os.RemoteException;
    java.util.List<android.app.AppOpsManager.PackageOps> getUidOps(int uid, int[] ops) throws android.os.RemoteException;
    void startWatchingMode(int op, String packageName, com.android.internal.app.IAppOpsCallback callback) throws android.os.RemoteException;
    void startWatchingModeWithFlags(int op, String packageName, int flags, com.android.internal.app.IAppOpsCallback callback) throws android.os.RemoteException;
    void stopWatchingMode(com.android.internal.app.IAppOpsCallback callback) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IAppOpsService {
        public Stub() {}
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
