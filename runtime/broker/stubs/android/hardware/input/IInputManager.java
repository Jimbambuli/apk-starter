package android.hardware.input;
public interface IInputManager extends android.os.IInterface {
    android.view.InputDevice getInputDevice(int deviceId) throws android.os.RemoteException;
    int[] getInputDeviceIds() throws android.os.RemoteException;
    boolean hasKeys(int deviceId, int sourceMask, int[] keyCodes, boolean[] keyExists) throws android.os.RemoteException;
    void registerInputDevicesChangedListener(IInputDevicesChangedListener listener) throws android.os.RemoteException;
    boolean injectInputEvent(android.view.InputEvent ev, int mode) throws android.os.RemoteException;
    boolean injectInputEventToTarget(android.view.InputEvent ev, int mode, int targetUid) throws android.os.RemoteException;
    String getVelocityTrackerStrategy() throws android.os.RemoteException;
    void vibrate(int deviceId, android.os.VibrationEffect effect, android.os.IBinder token) throws android.os.RemoteException;
    void vibrateCombined(int deviceId, android.os.CombinedVibration vibration, android.os.IBinder token) throws android.os.RemoteException;
    void cancelVibrate(int deviceId, android.os.IBinder token) throws android.os.RemoteException;
    int[] getVibratorIds(int deviceId) throws android.os.RemoteException;
    boolean isVibrating(int deviceId) throws android.os.RemoteException;
    boolean registerVibratorStateListener(int deviceId, android.os.IVibratorStateListener listener) throws android.os.RemoteException;
    boolean unregisterVibratorStateListener(int deviceId, android.os.IVibratorStateListener listener) throws android.os.RemoteException;
    IInputDeviceBatteryState getBatteryState(int deviceId) throws android.os.RemoteException;
    void registerBatteryListener(int deviceId, IInputDeviceBatteryListener listener) throws android.os.RemoteException;
    void unregisterBatteryListener(int deviceId, IInputDeviceBatteryListener listener) throws android.os.RemoteException;
    java.util.List<android.hardware.lights.Light> getLights(int deviceId) throws android.os.RemoteException;
    android.hardware.lights.LightState getLightState(int deviceId, int lightId) throws android.os.RemoteException;
    void setLightStates(int deviceId, int[] lightIds, android.hardware.lights.LightState[] states, android.os.IBinder token) throws android.os.RemoteException;
    void openLightSession(int deviceId, String opPkg, android.os.IBinder token) throws android.os.RemoteException;
    void closeLightSession(int deviceId, android.os.IBinder token) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IInputManager {
        public Stub() {}
        public Stub(android.os.PermissionEnforcer e) {}
        public static IInputManager asInterface(android.os.IBinder b) { return null; }
        public android.os.IBinder asBinder() { return this; }
    }
}
