package android.os;
public interface IServiceManager extends IInterface {
    IBinder getService(String name) throws RemoteException;
    Service getService2(String name) throws RemoteException;
    IBinder checkService(String name) throws RemoteException;
    Service checkService2(String name) throws RemoteException;
    void addService(String name, IBinder service, boolean allowIsolated, int dumpPriority) throws RemoteException;
    String[] listServices(int dumpPriority) throws RemoteException;
    boolean isDeclared(String name) throws RemoteException;
    abstract class Stub extends Binder implements IServiceManager {
        public Stub() {}
        public static IServiceManager asInterface(IBinder b) { return null; }
        public IBinder asBinder() { return this; }
    }
}
