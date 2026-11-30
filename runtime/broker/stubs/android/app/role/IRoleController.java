package android.app.role;
public interface IRoleController extends android.os.IInterface {
    void onAddRoleHolder(String roleName, String packageName, int flags, android.os.RemoteCallback callback) throws android.os.RemoteException;
    void onRemoveRoleHolder(String roleName, String packageName, int flags, android.os.RemoteCallback callback) throws android.os.RemoteException;
    void onClearRoleHolders(String roleName, int flags, android.os.RemoteCallback callback) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IRoleController {
        public static IRoleController asInterface(android.os.IBinder b) { return null; }
    }
}
