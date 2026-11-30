package android.accounts;
public interface IAccountManager extends android.os.IInterface {
    AuthenticatorDescription[] getAuthenticatorTypes(int userId) throws android.os.RemoteException;
    Account[] getAccountsForPackage(String packageName, int uid, String opPackageName) throws android.os.RemoteException;
    Account[] getAccountsByTypeForPackage(String type, String packageName, String opPackageName) throws android.os.RemoteException;
    Account[] getAccountsAsUser(String accountType, int userId, String opPackageName) throws android.os.RemoteException;
    void getAccountsByFeatures(IAccountManagerResponse response, String accountType, String[] features, String opPackageName)
            throws android.os.RemoteException;
    java.util.Map getAccountsAndVisibilityForPackage(String packageName, String accountType) throws android.os.RemoteException;
    void registerAccountListener(String[] accountTypes, String opPackageName) throws android.os.RemoteException;
    void unregisterAccountListener(String[] accountTypes, String opPackageName) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IAccountManager {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
