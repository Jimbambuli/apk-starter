package android.bluetooth;
public interface IBluetoothHeadset extends android.os.IInterface {
    java.util.List<BluetoothDevice> getConnectedDevices(android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    java.util.List<BluetoothDevice> getDevicesMatchingConnectionStates(int[] states, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    int getConnectionState(BluetoothDevice device, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    boolean startVoiceRecognition(BluetoothDevice device, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    boolean stopVoiceRecognition(BluetoothDevice device, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    boolean isAudioConnected(BluetoothDevice device, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    boolean sendVendorSpecificResultCode(BluetoothDevice device, String command, String arg, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    boolean connect(BluetoothDevice device, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    boolean disconnect(BluetoothDevice device, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    int getAudioState(BluetoothDevice device, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    BluetoothDevice getActiveDevice(android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    boolean isNoiseReductionSupported(BluetoothDevice device, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    boolean isVoiceRecognitionSupported(BluetoothDevice device, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IBluetoothHeadset {
        public android.os.IBinder asBinder() { return this; }
    }
}
