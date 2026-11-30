package android.os;
public interface IBatteryPropertiesRegistrar extends IInterface {
    int getProperty(int id, BatteryProperty prop) throws RemoteException;
    void scheduleUpdate() throws RemoteException;
    abstract class Stub extends Binder implements IBatteryPropertiesRegistrar {
        public Stub() {}
        public IBinder asBinder() { return this; }
    }
}
