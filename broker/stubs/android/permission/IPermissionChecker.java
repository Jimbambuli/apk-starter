package android.permission;
public interface IPermissionChecker extends android.os.IInterface {
    int PERMISSION_GRANTED = 0;
    int PERMISSION_SOFT_DENIED = 1;
    int PERMISSION_HARD_DENIED = 2;
    int checkPermission(String permission, android.content.AttributionSourceState attributionSource, String message,
            boolean forDataDelivery, boolean startDataDelivery, boolean fromDatasource, int attributedOp) throws android.os.RemoteException;
    void finishDataDelivery(int op, android.content.AttributionSourceState attributionSource, boolean fromDatasource) throws android.os.RemoteException;
    int checkOp(int op, android.content.AttributionSourceState attributionSource, String message, boolean forDataDelivery,
            boolean startDataDelivery) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IPermissionChecker {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
