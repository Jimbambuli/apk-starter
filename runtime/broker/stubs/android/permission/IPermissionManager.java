package android.permission;
import android.os.*;
public interface IPermissionManager extends IInterface {
    int checkUidPermission(int uid, String permissionName, int deviceId) throws RemoteException;
    int checkPermission(String packageName, String permissionName, String persistentDeviceId, int userId) throws RemoteException;
    java.util.List<android.content.pm.permission.SplitPermissionInfoParcelable> getSplitPermissions() throws RemoteException;
    android.content.pm.PermissionInfo getPermissionInfo(String permissionName, String packageName, int flags) throws RemoteException;
    android.content.pm.PermissionGroupInfo getPermissionGroupInfo(String groupName, int flags) throws RemoteException;
    void grantRuntimePermission(String packageName, String permissionName, String persistentDeviceId, int userId) throws RemoteException;
    void revokeRuntimePermission(String packageName, String permissionName, String persistentDeviceId, int userId, String reason) throws RemoteException;
    int getPermissionFlags(String packageName, String permissionName, String persistentDeviceId, int userId) throws RemoteException;
    void updatePermissionFlags(String packageName, String permissionName, int flagMask, int flagValues, boolean checkAdjustPolicyFlagPermission,
            String persistentDeviceId, int userId) throws RemoteException;
    void updatePermissionFlagsForAllApps(int flagMask, int flagValues, int userId) throws RemoteException;
    boolean shouldShowRequestPermissionRationale(String packageName, String permissionName, int deviceId, int userId) throws RemoteException;
    void addOnPermissionsChangeListener(android.permission.IOnPermissionsChangeListener listener) throws RemoteException;
    void removeOnPermissionsChangeListener(android.permission.IOnPermissionsChangeListener listener) throws RemoteException;
    android.content.pm.ParceledListSlice queryPermissionsByGroup(String groupName, int flags) throws RemoteException;
    android.content.pm.ParceledListSlice getAllPermissionGroups(int flags) throws RemoteException;
    abstract class Stub extends Binder implements IPermissionManager {
        public Stub(PermissionEnforcer e) {}
        public IBinder asBinder() { return this; }
    }
}
