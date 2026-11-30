package android.hardware.biometrics;
import android.hardware.fingerprint.*;
import android.os.IBinder;
public interface IAuthService extends android.os.IInterface {
    int canAuthenticate(String pkg, int userId, int authenticators) throws android.os.RemoteException;
    long authenticate(IBinder token, long sessionId, int userId, IBiometricServiceReceiver receiver, String pkg, PromptInfo p) throws android.os.RemoteException;
    void cancelAuthentication(IBinder token, String pkg, long requestId) throws android.os.RemoteException;
    long getLastAuthenticationTime(int userId, int authenticators) throws android.os.RemoteException;
    boolean hasEnrolledBiometrics(int userId, String pkg) throws android.os.RemoteException;
    CharSequence getButtonLabel(int userId, String pkg, int authenticators) throws android.os.RemoteException;
    CharSequence getPromptMessage(int userId, String pkg, int authenticators) throws android.os.RemoteException;
    CharSequence getSettingName(int userId, String pkg, int authenticators) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IAuthService {
        public Stub() {}
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
