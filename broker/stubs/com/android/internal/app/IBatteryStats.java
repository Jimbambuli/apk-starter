package com.android.internal.app;
public interface IBatteryStats extends android.os.IInterface {
    abstract class Stub extends android.os.Binder implements IBatteryStats {
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
