package android.content.pm;
import android.os.*;
public interface IPackageManager extends IInterface {
    PackageInfo getPackageInfo(String packageName, long flags, int userId) throws RemoteException;
    abstract class Stub extends Binder implements IPackageManager {
        public Stub(PermissionEnforcer e) {}
        public IBinder asBinder() { return this; }
    }
}
