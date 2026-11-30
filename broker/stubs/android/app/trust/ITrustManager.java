package android.app.trust;
public interface ITrustManager extends android.os.IInterface {
    boolean isDeviceLocked(int userId, int deviceId) throws android.os.RemoteException;
    boolean isDeviceSecure(int userId, int deviceId) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements ITrustManager {
        public Stub() {}
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
