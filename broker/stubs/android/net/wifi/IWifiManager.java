package android.net.wifi;
import com.android.wifi.x.com.android.modules.utils.ParceledListSlice;
public interface IWifiManager extends android.os.IInterface {
    boolean isFeatureSupported(int feature) throws android.os.RemoteException;
    ParceledListSlice getConfiguredNetworks(String packageName, String featureId, boolean callerNetworksOnly) throws android.os.RemoteException;
    ParceledListSlice getPrivilegedConfiguredNetworks(String packageName, String featureId, android.os.Bundle extras) throws android.os.RemoteException;
    boolean enableNetwork(int netId, boolean disableOthers, String packageName) throws android.os.RemoteException;
    void connect(WifiConfiguration config, int netId, IActionListener listener, String packageName, android.os.Bundle extras) throws android.os.RemoteException;
    boolean startScan(String packageName, String featureId) throws android.os.RemoteException;
    ParceledListSlice getScanResults(String callingPackage, String callingFeatureId) throws android.os.RemoteException;
    boolean disconnect(String packageName) throws android.os.RemoteException;
    boolean reconnect(String packageName) throws android.os.RemoteException;
    boolean reassociate(String packageName) throws android.os.RemoteException;
    WifiInfo getConnectionInfo(String callingPackage, String callingFeatureId) throws android.os.RemoteException;
    boolean setWifiEnabled(String packageName, boolean enable) throws android.os.RemoteException;
    int getWifiEnabledState() throws android.os.RemoteException;
    void addWifiStateChangedListener(IWifiStateChangedListener listener) throws android.os.RemoteException;
    void removeWifiStateChangedListener(IWifiStateChangedListener listener) throws android.os.RemoteException;
    boolean is24GHzBandSupported() throws android.os.RemoteException;
    boolean is5GHzBandSupported() throws android.os.RemoteException;
    boolean is6GHzBandSupported() throws android.os.RemoteException;
    boolean is60GHzBandSupported() throws android.os.RemoteException;
    boolean isWifiStandardSupported(int standard) throws android.os.RemoteException;
    android.net.DhcpInfo getDhcpInfo(String packageName) throws android.os.RemoteException;
    boolean isScanAlwaysAvailable() throws android.os.RemoteException;
    boolean acquireWifiLock(android.os.IBinder lock, int lockType, String tag, android.os.WorkSource ws, String packageName, android.os.Bundle extras) throws android.os.RemoteException;
    void updateWifiLockWorkSource(android.os.IBinder lock, android.os.WorkSource ws, String packageName, android.os.Bundle extras) throws android.os.RemoteException;
    boolean releaseWifiLock(android.os.IBinder lock) throws android.os.RemoteException;
    void initializeMulticastFiltering() throws android.os.RemoteException;
    boolean isMulticastEnabled() throws android.os.RemoteException;
    void acquireMulticastLock(android.os.IBinder binder, String lockTag, String attributionTag, String packageName) throws android.os.RemoteException;
    void releaseMulticastLock(android.os.IBinder binder, String lockTag) throws android.os.RemoteException;
    int getWifiApEnabledState() throws android.os.RemoteException;
    android.net.Network getCurrentNetwork() throws android.os.RemoteException;
    void registerScanResultsCallback(IScanResultsCallback callback) throws android.os.RemoteException;
    void unregisterScanResultsCallback(IScanResultsCallback callback) throws android.os.RemoteException;
    int calculateSignalLevel(int rssi) throws android.os.RemoteException;
    boolean isScanThrottleEnabled() throws android.os.RemoteException;
    int getVerboseLoggingLevel() throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IWifiManager {
        public android.os.IBinder asBinder() { return this; }
    }
}
