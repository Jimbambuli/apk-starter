package android.net;
public interface IConnectivityManager extends android.os.IInterface {
    Network getActiveNetwork() throws android.os.RemoteException;
    Network getActiveNetworkForUid(int uid, boolean ignoreBlocked) throws android.os.RemoteException;
    NetworkInfo getActiveNetworkInfo() throws android.os.RemoteException;
    NetworkInfo getActiveNetworkInfoForUid(int uid, boolean ignoreBlocked) throws android.os.RemoteException;
    NetworkInfo getNetworkInfo(int networkType) throws android.os.RemoteException;
    NetworkInfo getNetworkInfoForUid(Network network, int uid, boolean ignoreBlocked) throws android.os.RemoteException;
    NetworkInfo[] getAllNetworkInfo() throws android.os.RemoteException;
    Network getNetworkForType(int networkType) throws android.os.RemoteException;
    Network[] getAllNetworks() throws android.os.RemoteException;
    LinkProperties getLinkProperties(Network network) throws android.os.RemoteException;
    NetworkCapabilities getNetworkCapabilities(Network network, String callingPackageName, String callingAttributionTag) throws android.os.RemoteException;
    boolean isActiveNetworkMetered() throws android.os.RemoteException;
    ProxyInfo getGlobalProxy() throws android.os.RemoteException;
    ProxyInfo getProxyForNetwork(Network nework) throws android.os.RemoteException;
    NetworkRequest requestNetwork(int uid, NetworkCapabilities networkCapabilities, int reqType, android.os.Messenger messenger,
            int timeoutSec, android.os.IBinder binder, int legacy, int callbackFlags, String callingPackageName,
            String callingAttributionTag, int declaredMethodsFlag) throws android.os.RemoteException;
    NetworkRequest listenForNetwork(NetworkCapabilities networkCapabilities, android.os.Messenger messenger, android.os.IBinder binder,
            int callbackFlags, String callingPackageName, String callingAttributionTag, int declaredMethodsFlag) throws android.os.RemoteException;
    void releaseNetworkRequest(NetworkRequest networkRequest) throws android.os.RemoteException;
    android.os.IBinder startOrGetTestNetworkService() throws android.os.RemoteException;
    void setRequireVpnForUids(boolean requireVpn, UidRange[] ranges) throws android.os.RemoteException;
    int[] getSupportedKeepalives() throws android.os.RemoteException;
    boolean isDefaultNetworkActive() throws android.os.RemoteException;
    void registerNetworkActivityListener(android.net.connectivity.android.net.INetworkActivityListener l) throws android.os.RemoteException;
    void unregisterNetworkActivityListener(android.net.connectivity.android.net.INetworkActivityListener l) throws android.os.RemoteException;
    android.net.connectivity.android.net.NetworkAndAgentRegistryParcelable registerNetworkAgent(INetworkAgent na, NetworkInfo ni, LinkProperties lp,
            NetworkCapabilities nc, NetworkScore score, android.net.connectivity.android.net.LocalNetworkConfig localNetworkConfig, NetworkAgentConfig config, int factorySerialNumber) throws android.os.RemoteException;
    int getRestrictBackgroundStatusByCaller() throws android.os.RemoteException;
    long getEnabledConnectivityManagerFeatures() throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IConnectivityManager {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
