package android.app;
import android.content.Intent;
import android.os.*;
public interface IActivityTaskManager extends IInterface {
    int startActivity(IApplicationThread caller, String callingPackage, String callingFeatureId, Intent intent,
            String resolvedType, IBinder resultTo, String resultWho, int requestCode, int flags, ProfilerInfo profilerInfo,
            Bundle options) throws RemoteException;
    IActivityClientController getActivityClientController() throws RemoteException;
    WaitResult startActivityAndWait(IApplicationThread caller, String callingPackage, String callingFeatureId, Intent intent,
            String resolvedType, IBinder resultTo, String resultWho, int requestCode, int flags, ProfilerInfo profilerInfo,
            Bundle options, int userId) throws RemoteException;
    abstract class Stub extends Binder implements IActivityTaskManager {
        public Stub(PermissionEnforcer e) {}
        public IBinder asBinder() { return this; }
        public static IActivityTaskManager asInterface(IBinder b) { return null; }
    }
}
