package com.android.internal.app;
public interface IAppOpsService extends android.os.IInterface {
    int checkPackage(int uid, String packageName) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IAppOpsService {
        public Stub() {}
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
