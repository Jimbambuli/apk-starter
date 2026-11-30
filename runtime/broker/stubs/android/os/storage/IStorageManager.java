package android.os.storage;
public interface IStorageManager extends android.os.IInterface {
    StorageVolume[] getVolumeList(int userId, String callingPackage, int flags) throws android.os.RemoteException;
    void mkdirs(String callingPkg, String path) throws android.os.RemoteException;
    VolumeInfo[] getVolumes(int flags) throws android.os.RemoteException;
    void registerListener(IStorageEventListener listener) throws android.os.RemoteException;
    void unregisterListener(IStorageEventListener listener) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IStorageManager {
        public Stub() {}
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
