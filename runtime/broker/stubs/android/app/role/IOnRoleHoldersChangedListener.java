package android.app.role;
public interface IOnRoleHoldersChangedListener extends android.os.IInterface {
    void onRoleHoldersChanged(String roleName, int userId) throws android.os.RemoteException;
}
