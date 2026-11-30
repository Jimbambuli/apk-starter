package android.content.pm;
import android.content.IntentSender;
import android.os.*;
public interface IPackageInstallerSession extends IInterface {
    void setClientProgress(float progress) throws RemoteException;
    void addClientProgress(float progress) throws RemoteException;
    String[] getNames() throws RemoteException;
    ParcelFileDescriptor openWrite(String name, long offsetBytes, long lengthBytes) throws RemoteException;
    void write(String name, long offsetBytes, long lengthBytes, ParcelFileDescriptor fd) throws RemoteException;
    void close() throws RemoteException;
    void commit(IntentSender statusReceiver, boolean forTransferred) throws RemoteException;
    void abandon() throws RemoteException;
    void seal() throws RemoteException;
    java.util.List<String> fetchPackageNames() throws RemoteException;
    boolean isMultiPackage() throws RemoteException;
    int[] getChildSessionIds() throws RemoteException;
    int getParentSessionId() throws RemoteException;
    boolean isStaged() throws RemoteException;
    int getInstallFlags() throws RemoteException;
    abstract class Stub extends Binder implements IPackageInstallerSession {
        public Stub(PermissionEnforcer e) {}
        public IBinder asBinder() { return this; }
    }
}
