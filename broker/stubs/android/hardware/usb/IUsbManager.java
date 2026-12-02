package android.hardware.usb;
public interface IUsbManager extends android.os.IInterface {
    void getDeviceList(android.os.Bundle devices) throws android.os.RemoteException;
    android.os.ParcelFileDescriptor openDevice(String deviceName, String packageName) throws android.os.RemoteException;
    UsbAccessory getCurrentAccessory() throws android.os.RemoteException;
    boolean hasDevicePermission(UsbDevice device, String packageName) throws android.os.RemoteException;
    boolean hasDevicePermissionWithIdentity(UsbDevice device, String packageName, int pid, int uid) throws android.os.RemoteException;
    boolean hasAccessoryPermission(UsbAccessory accessory) throws android.os.RemoteException;
    boolean hasAccessoryPermissionWithIdentity(UsbAccessory accessory, int pid, int uid) throws android.os.RemoteException;
    void requestDevicePermission(UsbDevice device, String packageName, android.app.PendingIntent pi) throws android.os.RemoteException;
    void requestAccessoryPermission(UsbAccessory accessory, String packageName, android.app.PendingIntent pi) throws android.os.RemoteException;
    boolean isFunctionEnabled(String function) throws android.os.RemoteException;
    long getCurrentFunctions() throws android.os.RemoteException;
    java.util.List<ParcelableUsbPort> getPorts() throws android.os.RemoteException;
    UsbPortStatus getPortStatus(String portId) throws android.os.RemoteException;
    void resetUsbPort(String portId, int operationId, IUsbOperationInternal callback) throws android.os.RemoteException;
    boolean enableUsbData(String portId, boolean enable, int operationId, IUsbOperationInternal callback) throws android.os.RemoteException;
    void enableUsbDataWhileDocked(String portId, int operationId, IUsbOperationInternal callback) throws android.os.RemoteException;
    void enableLimitPowerTransfer(String portId, boolean limit, int operationId, IUsbOperationInternal callback) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IUsbManager {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
