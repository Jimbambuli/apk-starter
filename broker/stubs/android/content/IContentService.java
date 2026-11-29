package android.content;
public interface IContentService extends android.os.IInterface {
    void unregisterContentObserver(android.database.IContentObserver observer) throws android.os.RemoteException;
    void registerContentObserver(android.net.Uri uri, boolean notifyForDescendants, android.database.IContentObserver observer,
            int userHandle, int targetSdkVersion) throws android.os.RemoteException;
    void notifyChange(android.net.Uri[] uris, android.database.IContentObserver observer, boolean observerWantsSelfNotifications,
            int flags, int userHandle, int targetSdkVersion, String callingPackage) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IContentService {
        public Stub() {}
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
