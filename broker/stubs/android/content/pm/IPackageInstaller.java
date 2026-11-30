package android.content.pm;
import android.content.IntentSender;
import android.os.*;
public interface IPackageInstaller extends IInterface {
    int createSession(PackageInstaller.SessionParams params, String installerPackageName, String installerAttributionTag, int userId) throws RemoteException;
    void abandonSession(int sessionId) throws RemoteException;
    IPackageInstallerSession openSession(int sessionId) throws RemoteException;
    PackageInstaller.SessionInfo getSessionInfo(int sessionId) throws RemoteException;
    ParceledListSlice getAllSessions(int userId) throws RemoteException;
    ParceledListSlice getMySessions(String installerPackageName, int userId) throws RemoteException;
    void registerCallback(IPackageInstallerCallback callback, int userId) throws RemoteException;
    void unregisterCallback(IPackageInstallerCallback callback) throws RemoteException;
    void uninstall(VersionedPackage versionedPackage, String callerPackageName, int flags, IntentSender statusReceiver, int userId) throws RemoteException;
    void setPermissionsResult(int sessionId, boolean accepted) throws RemoteException;
    abstract class Stub extends Binder implements IPackageInstaller {
        public Stub(PermissionEnforcer e) {}
        public IBinder asBinder() { return this; }
    }
}
