package android.os;
public interface IUserManager extends IInterface {
    boolean isUserUnlocked(int userId) throws RemoteException;
    boolean isUserUnlockingOrUnlocked(int userId) throws RemoteException;
    boolean isUserRunning(int userId) throws RemoteException;
    android.content.pm.UserInfo getUserInfo(int userId) throws RemoteException;
    android.content.pm.UserInfo getProfileParent(int userId) throws RemoteException;
    boolean hasUserRestriction(String key, int userId) throws RemoteException;
    Bundle getUserRestrictions(int userId) throws RemoteException;
    boolean isDemoUser(int userId) throws RemoteException;
    int getUserSerialNumber(int userId) throws RemoteException;
    String getProfileType(int userId) throws RemoteException;
    int[] getProfileIds(int userId, boolean enabledOnly) throws RemoteException;
    boolean isQuietModeEnabled(int userId) throws RemoteException;
    boolean isRestricted(int userId) throws RemoteException;
    android.content.pm.UserProperties getUserPropertiesCopy(int userId) throws RemoteException;
    java.util.List<android.content.pm.UserInfo> getProfiles(int userId, boolean enabledOnly) throws RemoteException;
    abstract class Stub extends Binder implements IUserManager {
        public Stub() {}
        public IBinder asBinder() { return this; }
    }
    boolean isSameProfileGroup(int userId, int otherUserId) throws android.os.RemoteException;
    boolean hasBaseUserRestriction(String restrictionKey, int userId) throws android.os.RemoteException;
    android.content.pm.UserInfo getPrimaryUser() throws android.os.RemoteException;
}
