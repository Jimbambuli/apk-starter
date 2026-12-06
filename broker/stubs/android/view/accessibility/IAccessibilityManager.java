package android.view.accessibility;
/** Compile-time stub: the methods the broker's accessibility service answers (ahl.Accessibility). */
public interface IAccessibilityManager extends android.os.IInterface {
    void interrupt(int userId) throws android.os.RemoteException;
    void sendAccessibilityEvent(AccessibilityEvent uiEvent, int userId) throws android.os.RemoteException;
    long addClient(IAccessibilityManagerClient client, int userId) throws android.os.RemoteException;
    boolean removeClient(IAccessibilityManagerClient client, int userId) throws android.os.RemoteException;
    android.content.pm.ParceledListSlice<android.accessibilityservice.AccessibilityServiceInfo> getInstalledAccessibilityServiceList(int userId) throws android.os.RemoteException;
    java.util.List<android.accessibilityservice.AccessibilityServiceInfo> getEnabledAccessibilityServiceList(int feedbackType, int userId) throws android.os.RemoteException;
    int addAccessibilityInteractionConnection(android.view.IWindow windowToken, android.os.IBinder leashToken, IAccessibilityInteractionConnection connection, String packageName, int userId) throws android.os.RemoteException;
    void removeAccessibilityInteractionConnection(android.view.IWindow windowToken) throws android.os.RemoteException;
    java.util.List<String> getAccessibilityShortcutTargets(int shortcutType, int userId) throws android.os.RemoteException;
    long getRecommendedTimeoutMillis() throws android.os.RemoteException;
    void associateEmbeddedHierarchy(android.os.IBinder host, android.os.IBinder embedded) throws android.os.RemoteException;
    void disassociateEmbeddedHierarchy(android.os.IBinder token) throws android.os.RemoteException;
    int getFocusStrokeWidth() throws android.os.RemoteException;
    int getFocusColor() throws android.os.RemoteException;
    boolean isSystemAudioCaptioningUiEnabled(int userId) throws android.os.RemoteException;
    void registerUiTestAutomationService(android.os.IBinder owner, android.accessibilityservice.IAccessibilityServiceClient client, android.accessibilityservice.AccessibilityServiceInfo info, int userId, int flags) throws android.os.RemoteException;
    void unregisterUiTestAutomationService(android.accessibilityservice.IAccessibilityServiceClient client) throws android.os.RemoteException;
    void setAccessibilityWindowAttributes(int displayId, int windowId, int userId, AccessibilityWindowAttributes attributes) throws android.os.RemoteException;
    void registerSystemAction(android.app.RemoteAction action, int actionId) throws android.os.RemoteException;
    void unregisterSystemAction(int actionId) throws android.os.RemoteException;
    void setSystemAudioCaptioningEnabled(boolean isEnabled, int userId) throws android.os.RemoteException;
    void setSystemAudioCaptioningUiEnabled(boolean isEnabled, int userId) throws android.os.RemoteException;
    boolean isAudioDescriptionByDefaultEnabled() throws android.os.RemoteException;
    void injectInputEventToInputFilter(android.view.InputEvent event) throws android.os.RemoteException;
    android.os.IBinder getWindowToken(int windowId, int userId) throws android.os.RemoteException;
    int getAccessibilityWindowId(android.os.IBinder windowToken) throws android.os.RemoteException;
    void performAccessibilityShortcut(int displayId, int shortcutType, String targetName) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IAccessibilityManager {
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
        public static IAccessibilityManager asInterface(android.os.IBinder b) { return null; }
    }
}
