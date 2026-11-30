package android.app;
public interface ISearchManager extends android.os.IInterface {
    SearchableInfo getSearchableInfo(android.content.ComponentName launchActivity) throws android.os.RemoteException;
    java.util.List<SearchableInfo> getSearchablesInGlobalSearch() throws android.os.RemoteException;
    java.util.List<android.content.pm.ResolveInfo> getGlobalSearchActivities() throws android.os.RemoteException;
    android.content.ComponentName getGlobalSearchActivity() throws android.os.RemoteException;
    android.content.ComponentName getWebSearchActivity() throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements ISearchManager {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
