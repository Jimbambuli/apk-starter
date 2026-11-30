package android.os;
public interface IVibratorManagerService extends IInterface {
    int[] getVibratorIds() throws RemoteException;
    int getCapabilities() throws RemoteException;
    VibratorInfo getVibratorInfo(int vibratorId) throws RemoteException;
    boolean isVibrating(int vibratorId) throws RemoteException;
    boolean registerVibratorStateListener(int vibratorId, IVibratorStateListener listener) throws RemoteException;
    boolean unregisterVibratorStateListener(int vibratorId, IVibratorStateListener listener) throws RemoteException;
    void vibrate(int uid, int deviceId, String opPkg, CombinedVibration vibration, VibrationAttributes attributes, String reason, IBinder token) throws RemoteException;
    void cancelVibrate(int usageFilter, IBinder token) throws RemoteException;
    void performHapticFeedback(int uid, int deviceId, String opPkg, int constant, int usage, String reason, int flags, int privFlags) throws RemoteException;
    void performHapticFeedbackForInputDevice(int uid, int deviceId, String opPkg, int constant, int inputDeviceId, int inputSource, String reason, int flags,
            int privFlags) throws RemoteException;
    abstract class Stub extends Binder implements IVibratorManagerService {
        public Stub(PermissionEnforcer e) {}
        public IBinder asBinder() { return this; }
    }
}
