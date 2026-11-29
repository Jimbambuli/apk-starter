package android.permission;
import android.os.*;
public interface IPermissionManager extends IInterface {
    int checkUidPermission(int uid, String permissionName, int deviceId) throws RemoteException;
    int checkPermission(String packageName, String permissionName, String persistentDeviceId, int userId) throws RemoteException;
    java.util.List<android.content.pm.permission.SplitPermissionInfoParcelable> getSplitPermissions() throws RemoteException;
    abstract class Stub extends Binder implements IPermissionManager {
        public Stub(PermissionEnforcer e) {}
        public IBinder asBinder() { return this; }
    }
}
