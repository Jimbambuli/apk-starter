package android.location;
public interface ILocationManager extends android.os.IInterface {
    Location getLastLocation(String provider, LastLocationRequest request, String packageName, String attributionTag) throws android.os.RemoteException;
    void registerLocationListener(String provider, LocationRequest request, ILocationListener listener, String packageName, String attributionTag,
            String listenerId) throws android.os.RemoteException;
    void unregisterLocationListener(ILocationListener listener) throws android.os.RemoteException;
    boolean hasProvider(String provider) throws android.os.RemoteException;
    java.util.List<String> getAllProviders() throws android.os.RemoteException;
    java.util.List<String> getProviders(Criteria criteria, boolean enabledOnly) throws android.os.RemoteException;
    String getBestProvider(Criteria criteria, boolean enabledOnly) throws android.os.RemoteException;
    android.location.provider.ProviderProperties getProviderProperties(String provider) throws android.os.RemoteException;
    boolean isProviderEnabledForUser(String provider, int userId) throws android.os.RemoteException;
    boolean isLocationEnabledForUser(int userId) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements ILocationManager {
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
