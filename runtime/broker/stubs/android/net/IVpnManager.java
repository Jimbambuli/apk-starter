package android.net;
public interface IVpnManager extends android.os.IInterface {
    boolean prepareVpn(String oldPackage, String newPackage, int userId) throws android.os.RemoteException;
    boolean isCallerCurrentAlwaysOnVpnApp() throws android.os.RemoteException;
    boolean isCallerCurrentAlwaysOnVpnLockdownApp() throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IVpnManager {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
