package android.bluetooth;
public interface IBluetoothA2dp extends android.os.IInterface {
    boolean connect(BluetoothDevice device, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    boolean disconnect(BluetoothDevice device, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    java.util.List<BluetoothDevice> getConnectedDevices(android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    java.util.List<BluetoothDevice> getDevicesMatchingConnectionStates(int[] states, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    int getConnectionState(BluetoothDevice device, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    boolean setActiveDevice(BluetoothDevice device, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    BluetoothDevice getActiveDevice(android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    boolean isA2dpPlaying(BluetoothDevice device, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    java.util.List<BluetoothCodecType> getSupportedCodecTypes() throws android.os.RemoteException;
    BluetoothCodecStatus getCodecStatus(BluetoothDevice device, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IBluetoothA2dp {
        public android.os.IBinder asBinder() { return this; }
    }
}
