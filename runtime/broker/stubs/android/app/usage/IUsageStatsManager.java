package android.app.usage;
import android.content.pm.ParceledListSlice;
import android.os.RemoteException;
public interface IUsageStatsManager extends android.os.IInterface {
    ParceledListSlice queryUsageStats(int bucketType, long beginTime, long endTime, String callingPackage, int userId) throws RemoteException;
    ParceledListSlice queryConfigurationStats(int bucketType, long beginTime, long endTime, String callingPackage) throws RemoteException;
    ParceledListSlice queryEventStats(int bucketType, long beginTime, long endTime, String callingPackage) throws RemoteException;
    UsageEvents queryEvents(long beginTime, long endTime, String callingPackage) throws RemoteException;
    UsageEvents queryEventsForPackage(long beginTime, long endTime, String callingPackage) throws RemoteException;
    boolean isAppStandbyEnabled() throws RemoteException;
    boolean isAppInactive(String packageName, int userId, String callingPackage) throws RemoteException;
    void reportChooserSelection(String packageName, int userId, String contentType, String[] annotations, String action) throws RemoteException;
    int getAppStandbyBucket(String packageName, String callingPackage, int userId) throws RemoteException;
    void reportUserInteraction(String packageName, int userId) throws RemoteException;
    void reportUserInteractionWithBundle(String packageName, int userId, android.os.PersistableBundle eventExtras) throws RemoteException;
    abstract class Stub extends android.os.Binder implements IUsageStatsManager {
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
