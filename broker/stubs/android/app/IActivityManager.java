package android.app;
import android.os.*;
public interface IActivityManager extends IInterface {
    int checkPermission(String permission, int pid, int uid) throws RemoteException;
    int checkPermissionForDevice(String permission, int pid, int uid, int deviceId) throws RemoteException;
    void attachApplication(IApplicationThread app, long startSeq) throws RemoteException;
    void finishAttachApplication(long startSeq, long timestampApplicationOnCreateNs) throws RemoteException;
    void handleApplicationCrash(IBinder app, ApplicationErrorReport.ParcelableCrashInfo crashInfo) throws RemoteException;
    boolean handleApplicationWtf(IBinder app, String tag, boolean system, ApplicationErrorReport.ParcelableCrashInfo crashInfo,
            int immediateCallerPid) throws RemoteException;
    ContentProviderHolder getContentProvider(IApplicationThread caller, String callingPackage, String name, int userId,
            boolean stable) throws RemoteException;
    abstract class Stub extends Binder implements IActivityManager {
        public Stub(PermissionEnforcer e) {}
        public IBinder asBinder() { return this; }
        public static IActivityManager asInterface(IBinder b) { return null; }
    }
}
