package android.hardware.fingerprint;
import android.hardware.biometrics.*;
import android.os.IBinder;
import java.util.List;
public interface IFingerprintService extends android.os.IInterface {
    long authenticate(IBinder token, long operationId, IFingerprintServiceReceiver r, FingerprintAuthenticateOptions o) throws android.os.RemoteException;
    void cancelAuthentication(IBinder token, String pkg, String tag, long requestId) throws android.os.RemoteException;
    boolean isHardwareDetectedDeprecated(String pkg, String tag) throws android.os.RemoteException;
    boolean hasEnrolledFingerprintsDeprecated(int userId, String pkg, String tag) throws android.os.RemoteException;
    List<Fingerprint> getEnrolledFingerprints(int userId, String pkg, String tag) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IFingerprintService {
        public Stub() {}
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
