package android.content.pm;
public interface ILauncherApps extends android.os.IInterface {
    boolean startShortcut(String callingPackage, String packageName, String featureId, String id, android.graphics.Rect sourceBounds,
            android.os.Bundle startActivityOptions, int userId) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements ILauncherApps {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
        public static ILauncherApps asInterface(android.os.IBinder b) { throw new UnsupportedOperationException("stub"); }
    }
}
