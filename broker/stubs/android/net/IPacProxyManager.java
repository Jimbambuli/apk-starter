package android.net;
public interface IPacProxyManager extends android.os.IInterface {
    void addListener(IPacProxyInstalledListener listener) throws android.os.RemoteException;
    void removeListener(IPacProxyInstalledListener listener) throws android.os.RemoteException;
    void setCurrentProxyScriptUrl(ProxyInfo proxyInfo) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IPacProxyManager {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
