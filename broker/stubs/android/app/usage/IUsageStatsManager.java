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
    void registerAppUsageObserver(int observerId, String[] packages, long timeLimitMs, android.app.PendingIntent callbackIntent, String callingPackage) throws RemoteException;
    void unregisterAppUsageObserver(int observerId, String callingPackage) throws RemoteException;
    void registerUsageSessionObserver(int sessionObserverId, String[] observed, long timeLimitMs, long sessionThresholdTimeMs, android.app.PendingIntent limitReachedCallbackIntent, android.app.PendingIntent sessionEndCallbackIntent, String callingPackage) throws RemoteException;
    void unregisterUsageSessionObserver(int sessionObserverId, String callingPackage) throws RemoteException;
    void registerAppUsageLimitObserver(int observerId, String[] packages, long timeLimitMs, long timeUsedMs, android.app.PendingIntent callbackIntent, String callingPackage) throws RemoteException;
    void unregisterAppUsageLimitObserver(int observerId, String callingPackage) throws RemoteException;
    abstract class Stub extends android.os.Binder implements IUsageStatsManager {
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
