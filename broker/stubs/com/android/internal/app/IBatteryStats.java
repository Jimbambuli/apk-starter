package com.android.internal.app;
public interface IBatteryStats extends android.os.IInterface {
    int RESULT_OK = 0;
    int RESULT_RUNTIME_EXCEPTION = 1;
    int RESULT_SECURITY_EXCEPTION = 2;
    String KEY_UID_SNAPSHOTS = "uid_snapshots";
    String KEY_EXCEPTION_MESSAGE = "exception";
    android.os.connectivity.CellularBatteryStats getCellularBatteryStats() throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IBatteryStats {
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
