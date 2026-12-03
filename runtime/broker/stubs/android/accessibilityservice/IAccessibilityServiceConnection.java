package android.accessibilityservice;
/** Compile-time stub: the methods the shell's UiAutomation connection answers (probe.Instrument.A11y). */
public interface IAccessibilityServiceConnection extends android.os.IInterface {
    void setServiceInfo(AccessibilityServiceInfo info) throws android.os.RemoteException;
    AccessibilityServiceInfo getServiceInfo() throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IAccessibilityServiceConnection {
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
