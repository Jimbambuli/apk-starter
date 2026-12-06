package android.app;
public interface INotificationManager extends android.os.IInterface {
    void cancelAllNotifications(String pkg, int userId) throws android.os.RemoteException;
    boolean enqueueTextToast(String pkg, android.os.IBinder token, CharSequence text, int duration, boolean isUiContext, int displayId, android.app.ITransientNotificationCallback callback) throws android.os.RemoteException;
    boolean enqueueToast(String pkg, android.os.IBinder token, android.app.ITransientNotification callback, int duration, boolean isUiContext, int displayId) throws android.os.RemoteException;
    void cancelToast(String pkg, android.os.IBinder token) throws android.os.RemoteException;
    void finishToken(String pkg, android.os.IBinder token) throws android.os.RemoteException;
    void enqueueNotificationWithTag(String pkg, String opPkg, String tag, int id, Notification notification, int userId) throws android.os.RemoteException;
    void cancelNotificationWithTag(String pkg, String opPkg, String tag, int id, int userId) throws android.os.RemoteException;
    boolean areNotificationsEnabledForPackage(String pkg, int uid) throws android.os.RemoteException;
    boolean areNotificationsEnabled(String pkg) throws android.os.RemoteException;
    boolean areBubblesAllowed(String pkg) throws android.os.RemoteException;
    int getBubblePreferenceForPackage(String pkg, int uid) throws android.os.RemoteException;
    void createNotificationChannelGroups(String pkg, android.content.pm.ParceledListSlice channelGroupList) throws android.os.RemoteException;
    void createNotificationChannels(String pkg, android.content.pm.ParceledListSlice channelsList) throws android.os.RemoteException;
    NotificationChannel getNotificationChannel(String callingPkg, int userId, String pkg, String channelId) throws android.os.RemoteException;
    void deleteNotificationChannel(String pkg, String channelId) throws android.os.RemoteException;
    android.content.pm.ParceledListSlice getNotificationChannels(String callingPkg, String targetPkg, int userId) throws android.os.RemoteException;
    void deleteNotificationChannelGroup(String pkg, String channelGroupId) throws android.os.RemoteException;
    NotificationChannelGroup getNotificationChannelGroup(String pkg, String channelGroupId) throws android.os.RemoteException;
    android.content.pm.ParceledListSlice getNotificationChannelGroups(String pkg) throws android.os.RemoteException;
    void silenceNotificationSound() throws android.os.RemoteException;
    int getZenMode() throws android.os.RemoteException;
    boolean isNotificationPolicyAccessGranted(String pkg) throws android.os.RemoteException;
    android.content.pm.ParceledListSlice getAppActiveNotifications(String callingPkg, int userId) throws android.os.RemoteException;
    boolean canNotifyAsPackage(String callingPkg, String targetPkg, int userId) throws android.os.RemoteException;
    void registerListener(android.service.notification.INotificationListener listener, android.content.ComponentName component, int userid) throws android.os.RemoteException;
    void unregisterListener(android.service.notification.INotificationListener listener, int userid) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements INotificationManager {
        public Stub() {}
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
