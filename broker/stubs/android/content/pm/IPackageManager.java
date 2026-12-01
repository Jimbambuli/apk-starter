package android.content.pm;
import android.content.ComponentName;
import android.content.Intent;
import android.os.*;
public interface IPackageManager extends IInterface {
    PackageInfo getPackageInfo(String packageName, long flags, int userId) throws RemoteException;
    int getPackageUid(String packageName, long flags, int userId) throws RemoteException;
    ApplicationInfo getApplicationInfo(String packageName, long flags, int userId) throws RemoteException;
    ActivityInfo getActivityInfo(ComponentName className, long flags, int userId) throws RemoteException;
    ActivityInfo getReceiverInfo(ComponentName className, long flags, int userId) throws RemoteException;
    android.content.pm.ServiceInfo getServiceInfo(ComponentName className, long flags, int userId) throws RemoteException;
    android.content.pm.ProviderInfo getProviderInfo(ComponentName className, long flags, int userId) throws RemoteException;
    String[] getPackagesForUid(int uid) throws RemoteException;
    String getNameForUid(int uid) throws RemoteException;
    ResolveInfo resolveIntent(Intent intent, String resolvedType, long flags, int userId) throws RemoteException;
    ParceledListSlice queryIntentActivities(Intent intent, String resolvedType, long flags, int userId) throws RemoteException;
    void notifyDexLoad(String loadingPackageName, java.util.Map<String, String> classLoaderContextMap, String loaderIsa) throws RemoteException;
    int getComponentEnabledSetting(ComponentName componentName, int userId) throws RemoteException;
    void setComponentEnabledSetting(ComponentName componentName, int newState, int flags, int userId, String callingPackage) throws RemoteException;
    ParceledListSlice queryIntentReceivers(Intent intent, String resolvedType, long flags, int userId) throws RemoteException;
    ResolveInfo resolveService(Intent intent, String resolvedType, long flags, int userId) throws RemoteException;
    ParceledListSlice queryIntentServices(Intent intent, String resolvedType, long flags, int userId) throws RemoteException;
    ParceledListSlice queryIntentContentProviders(Intent intent, String resolvedType, long flags, int userId) throws RemoteException;
    boolean hasSystemFeature(String name, int version) throws RemoteException;
    void notifyPackageUse(String packageName, int reason) throws RemoteException;
    int checkPermission(String permName, String pkgName, int userId) throws RemoteException;
    String getSdkSandboxPackageName() throws RemoteException;
    InstrumentationInfo getInstrumentationInfoAsUser(android.content.ComponentName className, int flags, int userId) throws android.os.RemoteException;
    abstract class Stub extends Binder implements IPackageManager {
        public Stub(PermissionEnforcer e) {}
        public IBinder asBinder() { return this; }
    }
}
