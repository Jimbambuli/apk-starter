package android.os;
public interface IStatsManagerService extends IInterface {
    void registerPullAtomCallback(int atomTag, long coolDownMillis, long timeoutMillis, int[] additiveFields, IPullAtomCallback pullerCallback) throws RemoteException;
    void unregisterPullAtomCallback(int atomTag) throws RemoteException;
    abstract class Stub extends Binder implements IStatsManagerService {
        public Stub() {}
        public IBinder asBinder() { return this; }
    }
}
