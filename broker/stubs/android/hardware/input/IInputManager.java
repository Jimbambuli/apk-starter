package android.hardware.input;
public interface IInputManager extends android.os.IInterface {
    android.view.InputDevice getInputDevice(int deviceId) throws android.os.RemoteException;
    int[] getInputDeviceIds() throws android.os.RemoteException;
    boolean hasKeys(int deviceId, int sourceMask, int[] keyCodes, boolean[] keyExists) throws android.os.RemoteException;
    void registerInputDevicesChangedListener(IInputDevicesChangedListener listener) throws android.os.RemoteException;
    boolean injectInputEvent(android.view.InputEvent ev, int mode) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IInputManager {
        public Stub() {}
        public Stub(android.os.PermissionEnforcer e) {}
        public static IInputManager asInterface(android.os.IBinder b) { return null; }
        public android.os.IBinder asBinder() { return this; }
    }
}
