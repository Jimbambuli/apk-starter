package android.content.pm;
public interface IShortcutService extends android.os.IInterface {
    boolean setDynamicShortcuts(String packageName, ParceledListSlice shortcutInfoList, int userId) throws android.os.RemoteException;
    boolean addDynamicShortcuts(String packageName, ParceledListSlice shortcutInfoList, int userId) throws android.os.RemoteException;
    void removeDynamicShortcuts(String packageName, java.util.List<String> shortcutIds, int userId) throws android.os.RemoteException;
    void removeAllDynamicShortcuts(String packageName, int userId) throws android.os.RemoteException;
    boolean updateShortcuts(String packageName, ParceledListSlice shortcuts, int userId) throws android.os.RemoteException;
    boolean requestPinShortcut(String packageName, ShortcutInfo shortcut, android.content.IntentSender resultIntent, int userId) throws android.os.RemoteException;
    int getMaxShortcutCountPerActivity(String packageName, int userId) throws android.os.RemoteException;
    int getRemainingCallCount(String packageName, int userId) throws android.os.RemoteException;
    long getRateLimitResetTime(String packageName, int userId) throws android.os.RemoteException;
    int getIconMaxDimensions(String packageName, int userId) throws android.os.RemoteException;
    void reportShortcutUsed(String packageName, String shortcutId, int userId) throws android.os.RemoteException;
    boolean isRequestPinItemSupported(int user, int requestType) throws android.os.RemoteException;
    void removeLongLivedShortcuts(String packageName, java.util.List<String> shortcutIds, int userId) throws android.os.RemoteException;
    ParceledListSlice getShortcuts(String packageName, int matchFlags, int userId) throws android.os.RemoteException;
    void pushDynamicShortcut(String packageName, ShortcutInfo shortcut, int userId) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IShortcutService {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
