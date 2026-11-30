package android.os;
public interface IThermalService extends android.os.IInterface {
    boolean registerThermalEventListener(IThermalEventListener listener) throws RemoteException;
    boolean unregisterThermalEventListener(IThermalEventListener listener) throws RemoteException;
    Temperature[] getCurrentTemperatures() throws RemoteException;
    boolean registerThermalStatusListener(IThermalStatusListener listener) throws RemoteException;
    boolean unregisterThermalStatusListener(IThermalStatusListener listener) throws RemoteException;
    int getCurrentThermalStatus() throws RemoteException;
    float getThermalHeadroom(int forecastSeconds) throws RemoteException;
    float[] getThermalHeadroomThresholds() throws RemoteException;
    abstract class Stub extends android.os.Binder implements IThermalService {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
