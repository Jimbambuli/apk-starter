package android.safetycenter;
public interface ISafetyCenterManager extends android.os.IInterface {
    boolean isSafetyCenterEnabled() throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements ISafetyCenterManager {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
