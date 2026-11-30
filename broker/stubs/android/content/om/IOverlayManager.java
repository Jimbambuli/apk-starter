package android.content.om;
public interface IOverlayManager extends android.os.IInterface {
    java.util.List<OverlayInfo> getOverlayInfosForTarget(String targetPackageName, int userId) throws android.os.RemoteException;
    OverlayInfo getOverlayInfo(String packageName, int userId) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IOverlayManager {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
