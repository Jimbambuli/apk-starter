package android.net.connectivity.android.net;
// framework-connectivity's ITestNetworkManager as the module's jarjar renamed it (TestNetworkService's side)
public interface ITestNetworkManager extends android.os.IInterface {
    android.net.TestNetworkInterface createInterface(boolean isTun, boolean hasCarrier, boolean bringUp, boolean disableIpv6ProvisioningDelay,
            android.net.LinkAddress[] addrs, String iface) throws android.os.RemoteException;
    void setCarrierEnabled(android.net.TestNetworkInterface iface, boolean enabled) throws android.os.RemoteException;
    void setupTestNetwork(String iface, android.net.LinkProperties lp, boolean isMetered, int[] administratorUids, android.os.IBinder binder) throws android.os.RemoteException;
    void teardownTestNetwork(int netId) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements ITestNetworkManager {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
