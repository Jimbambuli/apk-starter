package android.app;
public interface IUiModeManager extends android.os.IInterface {
    void addCallback(IUiModeManagerCallback callback, int userId) throws android.os.RemoteException;
    void removeCallback(IUiModeManagerCallback callback, int userId) throws android.os.RemoteException;
    int getCurrentModeType(int displayId) throws android.os.RemoteException;
    void setNightMode(int mode) throws android.os.RemoteException;
    int getNightMode(int displayId) throws android.os.RemoteException;
    void setApplicationNightMode(int mode) throws android.os.RemoteException;
    boolean isUiModeLocked() throws android.os.RemoteException;
    boolean isNightModeLocked() throws android.os.RemoteException;
    int getActiveProjectionTypes() throws android.os.RemoteException;
    java.util.List<String> getProjectingPackages(int projectionType) throws android.os.RemoteException;
    float getContrast(int userId) throws android.os.RemoteException;
    int getForceInvertState(int userId) throws android.os.RemoteException;
    int getForceInvertOverrideState(int userId, String packageName) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IUiModeManager {
        public Stub() {}
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
