package android.net;
public interface INetworkPolicyManager extends android.os.IInterface {
    void registerListener(INetworkPolicyListener listener) throws android.os.RemoteException;
    void unregisterListener(INetworkPolicyListener listener) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements INetworkPolicyManager {
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
