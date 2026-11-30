package android.media.session;
import android.content.ComponentName;
import android.os.RemoteException;
import android.view.KeyEvent;
public interface ISessionManager extends android.os.IInterface {
    ISession createSession(String packageName, ISessionCallback sessionCb, String tag, android.os.Bundle sessionInfo, int userId) throws RemoteException;
    java.util.List<MediaSession.Token> getSessions(ComponentName compName, int userId) throws RemoteException;
    MediaSession.Token getMediaKeyEventSession(String packageName) throws RemoteException;
    String getMediaKeyEventSessionPackageName(String packageName) throws RemoteException;
    void dispatchMediaKeyEvent(String packageName, boolean asSystemService, KeyEvent keyEvent, boolean needWakeLock) throws RemoteException;
    boolean dispatchMediaKeyEventToSessionAsSystemService(String packageName, KeyEvent keyEvent, MediaSession.Token sessionToken) throws RemoteException;
    void dispatchVolumeKeyEvent(String packageName, String opPackageName, boolean asSystemService, KeyEvent keyEvent, int stream, boolean musicOnly) throws RemoteException;
    void dispatchAdjustVolume(String packageName, String opPackageName, int suggestedStream, int delta, int flags) throws RemoteException;
    void addSessionsListener(IActiveSessionsListener listener, ComponentName compName, int userId) throws RemoteException;
    void removeSessionsListener(IActiveSessionsListener listener) throws RemoteException;
    boolean isGlobalPriorityActive() throws RemoteException;
    boolean isTrusted(String controllerPackageName, int controllerPid, int controllerUid) throws RemoteException;
    abstract class Stub extends android.os.Binder implements ISessionManager {
        public android.os.IBinder asBinder() { return this; }
    }
}
