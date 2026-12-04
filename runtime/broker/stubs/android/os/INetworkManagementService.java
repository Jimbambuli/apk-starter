package android.os;
public interface INetworkManagementService extends android.os.IInterface {
    void setUidCleartextNetworkPolicy(int uid, int policy) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements INetworkManagementService {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
