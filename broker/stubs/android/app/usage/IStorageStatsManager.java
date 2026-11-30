package android.app.usage;
import android.os.RemoteException;
public interface IStorageStatsManager extends android.os.IInterface {
    boolean isQuotaSupported(String volumeUuid, String callingPackage) throws RemoteException;
    boolean isReservedSupported(String volumeUuid, String callingPackage) throws RemoteException;
    long getTotalBytes(String volumeUuid, String callingPackage) throws RemoteException;
    long getFreeBytes(String volumeUuid, String callingPackage) throws RemoteException;
    StorageStats queryStatsForPackage(String volumeUuid, String packageName, int userId, String callingPackage) throws RemoteException;
    StorageStats queryStatsForUid(String volumeUuid, int uid, String callingPackage) throws RemoteException;
    abstract class Stub extends android.os.Binder implements IStorageStatsManager {
        public android.os.IBinder asBinder() { return this; }
    }
}
