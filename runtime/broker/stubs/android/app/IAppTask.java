package android.app;
public interface IAppTask extends android.os.IInterface {
    void finishAndRemoveTask() throws android.os.RemoteException;
    ActivityManager.RecentTaskInfo getTaskInfo() throws android.os.RemoteException;
    void moveToFront(IApplicationThread appThread, String callingPackage) throws android.os.RemoteException;
    void setExcludeFromRecents(boolean exclude) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IAppTask {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
