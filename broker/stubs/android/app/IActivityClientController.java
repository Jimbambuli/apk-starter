package android.app;
import android.content.res.Configuration;
import android.os.*;
public interface IActivityClientController extends IInterface {
    void activityIdle(IBinder token, Configuration config, boolean stopProfiling) throws RemoteException;
    void activityResumed(IBinder token, boolean handleSplashScreenExit) throws RemoteException;
    void activityTopResumedStateLost(IBinder token) throws RemoteException;
    void activityPaused(IBinder token) throws RemoteException;
    void activityStopped(IBinder token, Bundle state, PersistableBundle persistentState, HandoffActivityData handoff,
            CharSequence description) throws RemoteException;
    void reportSizeConfigurations(IBinder token, android.window.SizeConfigurationBuckets sizeConfigurations) throws RemoteException;
    boolean willActivityBeVisible(IBinder token) throws RemoteException;
    boolean isTopOfTask(IBinder token) throws RemoteException;
    int getDisplayId(IBinder token) throws RemoteException;
    void setRequestedOrientation(IBinder token, int requestedOrientation) throws RemoteException;
    int getRequestedOrientation(IBinder token) throws RemoteException;
    int getTaskForActivity(IBinder token, boolean onlyRoot) throws RemoteException;
    String getCallingPackage(IBinder token) throws RemoteException;
    String getLaunchedFromPackage(IBinder token) throws RemoteException;
    int getLaunchedFromUid(IBinder token) throws RemoteException;
    void setTaskDescription(IBinder token, ActivityManager.TaskDescription td) throws RemoteException;
    void setRecentsScreenshotEnabled(android.os.IBinder token, boolean enabled) throws android.os.RemoteException;
    void activityDestroyed(IBinder token) throws RemoteException;
    void activityRelaunched(IBinder token) throws RemoteException;
    boolean finishActivity(IBinder token, int code, android.content.Intent data, int finishTask) throws RemoteException;
    abstract class Stub extends Binder implements IActivityClientController {
        public Stub() {}
        public IBinder asBinder() { return this; }
    }
}
