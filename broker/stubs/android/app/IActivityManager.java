package android.app;
import android.os.*;
public interface IActivityManager extends IInterface {
    int checkPermission(String permission, int pid, int uid) throws RemoteException;
    int checkPermissionForDevice(String permission, int pid, int uid, int deviceId) throws RemoteException;
    abstract class Stub extends Binder implements IActivityManager {
        public Stub(PermissionEnforcer e) {}
        public IBinder asBinder() { return this; }
        public static IActivityManager asInterface(IBinder b) { return null; }
    }
}
