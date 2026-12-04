package android.os;
public interface IPowerManager extends android.os.IInterface {
    void acquireWakeLock(IBinder lock, int flags, String tag, String packageName, WorkSource ws, String historyTag, int displayId,
            IWakeLockCallback callback) throws RemoteException;
    void acquireWakeLockAsync(IBinder lock, int flags, String tag, String packageName, WorkSource ws, String historyTag) throws RemoteException;
    void releaseWakeLock(IBinder lock, int flags) throws RemoteException;
    void releaseWakeLockAsync(IBinder lock, int flags) throws RemoteException;
    void updateWakeLockUidsAsync(IBinder lock, int[] uids) throws RemoteException;
    void updateWakeLockWorkSource(IBinder lock, WorkSource ws, String historyTag) throws RemoteException;
    boolean isWakeLockLevelSupported(int level) throws RemoteException;
    boolean isWakeLockLevelSupportedWithDisplayId(int level, int displayId) throws RemoteException;
    boolean isInteractive() throws RemoteException;
    boolean isDisplayInteractive(int displayId) throws RemoteException;
    boolean isPowerSaveMode() throws RemoteException;
    PowerSaveState getPowerSaveState(int serviceType) throws RemoteException;
    boolean isDeviceIdleMode() throws RemoteException;
    boolean isLightDeviceIdleMode() throws RemoteException;
    void shutdown(boolean confirm, String reason, boolean wait) throws RemoteException;
    class LowPowerStandbyPolicy { }
    class LowPowerStandbyPortDescription { public int protocol; public int portMatcher; public int portNumber; public byte[] localAddress; }
    abstract class Stub extends android.os.Binder implements IPowerManager {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
        public static IPowerManager asInterface(android.os.IBinder obj) { throw new RuntimeException("stub"); }
    }
}
