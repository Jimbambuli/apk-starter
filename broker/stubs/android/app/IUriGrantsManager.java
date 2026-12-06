package android.app;
public interface IUriGrantsManager extends android.os.IInterface {
    void takePersistableUriPermission(android.net.Uri uri, int modeFlags, String toPackage, int userId) throws android.os.RemoteException;
    void releasePersistableUriPermission(android.net.Uri uri, int modeFlags, String toPackage, int userId) throws android.os.RemoteException;
    void clearGrantedUriPermissions(String packageName, int userId) throws android.os.RemoteException;
    android.content.pm.ParceledListSlice getUriPermissions(String packageName, boolean incoming, boolean persistedOnly) throws android.os.RemoteException;
    void grantUriPermissionFromOwner(android.os.IBinder owner, int fromUid, String targetPkg, android.net.Uri uri, int mode, int sourceUserId, int targetUserId) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IUriGrantsManager {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
