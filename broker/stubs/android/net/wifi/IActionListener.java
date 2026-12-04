package android.net.wifi;
public interface IActionListener extends android.os.IInterface {
    void onSuccess() throws android.os.RemoteException;
    void onFailure(int reason) throws android.os.RemoteException;
}
