package android.app;
import android.os.*;
public interface IUiAutomationConnection extends IInterface {
    void connect(android.accessibilityservice.IAccessibilityServiceClient client, int flags) throws RemoteException;
    void disconnect() throws RemoteException;
    boolean injectInputEvent(android.view.InputEvent event, boolean sync, boolean waitForAnimations) throws RemoteException;
    void injectInputEventToInputFilter(android.view.InputEvent event) throws RemoteException;
    void syncInputTransactions(boolean waitForAnimations) throws RemoteException;
    void executeShellCommand(String command, ParcelFileDescriptor sink, ParcelFileDescriptor source) throws RemoteException;
    void executeShellCommandWithStderr(String command, ParcelFileDescriptor sink, ParcelFileDescriptor source, ParcelFileDescriptor stderrSink) throws RemoteException;
    void adoptShellPermissionIdentity(int uid, String[] permissions) throws RemoteException;
    void dropShellPermissionIdentity() throws RemoteException;
    java.util.List<String> getAdoptedShellPermissions() throws RemoteException;
    void shutdown() throws RemoteException;
    void grantRuntimePermission(String packageName, String permission, int userId) throws RemoteException;
    void revokeRuntimePermission(String packageName, String permission, int userId) throws RemoteException;
    abstract class Stub extends Binder implements IUiAutomationConnection {
        public IBinder asBinder() { return this; }
    }
}
