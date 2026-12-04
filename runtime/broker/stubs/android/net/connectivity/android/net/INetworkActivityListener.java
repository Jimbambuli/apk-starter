package android.net.connectivity.android.net;
// framework-connectivity's INetworkActivityListener as the module's jarjar renamed it (registerNetworkActivityListener's argument)
public interface INetworkActivityListener extends android.os.IInterface {
    void onNetworkActive() throws android.os.RemoteException;
}
