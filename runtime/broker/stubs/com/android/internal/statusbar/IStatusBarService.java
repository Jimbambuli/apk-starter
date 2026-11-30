package com.android.internal.statusbar;
public interface IStatusBarService extends android.os.IInterface {
    void requestTileServiceListeningState(android.content.ComponentName componentName, int userId) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IStatusBarService {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
