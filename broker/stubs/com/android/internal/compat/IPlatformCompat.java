package com.android.internal.compat;
public interface IPlatformCompat extends android.os.IInterface {
    boolean isChangeEnabled(long changeId, android.content.pm.ApplicationInfo appInfo) throws android.os.RemoteException;
    boolean isChangeEnabledByUid(long changeId, int uid) throws android.os.RemoteException;
    void reportChangeByUid(long changeId, int uid) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IPlatformCompat {
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
