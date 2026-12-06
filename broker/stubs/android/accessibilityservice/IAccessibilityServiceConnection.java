package android.accessibilityservice;
/** Compile-time stub: the methods an accessibility service's connection answers (ahl.A11yConnection). */
public interface IAccessibilityServiceConnection extends android.os.IInterface {
    void setServiceInfo(AccessibilityServiceInfo info) throws android.os.RemoteException;
    AccessibilityServiceInfo getServiceInfo() throws android.os.RemoteException;
    String[] findAccessibilityNodeInfoByAccessibilityId(int accessibilityWindowId, long accessibilityNodeId, int interactionId,
            android.view.accessibility.IAccessibilityInteractionConnectionCallback callback, int flags, long threadId, android.os.Bundle arguments) throws android.os.RemoteException;
    String[] findAccessibilityNodeInfosByText(int accessibilityWindowId, long accessibilityNodeId, String text, int interactionId,
            android.view.accessibility.IAccessibilityInteractionConnectionCallback callback, long threadId) throws android.os.RemoteException;
    String[] findAccessibilityNodeInfosByViewId(int accessibilityWindowId, long accessibilityNodeId, String viewId, int interactionId,
            android.view.accessibility.IAccessibilityInteractionConnectionCallback callback, long threadId) throws android.os.RemoteException;
    String[] findFocus(int accessibilityWindowId, long accessibilityNodeId, int focusType, int interactionId,
            android.view.accessibility.IAccessibilityInteractionConnectionCallback callback, long threadId) throws android.os.RemoteException;
    String[] focusSearch(int accessibilityWindowId, long accessibilityNodeId, int direction, int interactionId,
            android.view.accessibility.IAccessibilityInteractionConnectionCallback callback, long threadId) throws android.os.RemoteException;
    boolean performAccessibilityAction(int accessibilityWindowId, long accessibilityNodeId, int action, android.os.Bundle arguments, int interactionId,
            android.view.accessibility.IAccessibilityInteractionConnectionCallback callback, long threadId) throws android.os.RemoteException;
    android.view.accessibility.AccessibilityWindowInfo getWindow(int windowId) throws android.os.RemoteException;
    android.view.accessibility.AccessibilityWindowInfo.WindowListSparseArray getWindows() throws android.os.RemoteException;
    void setAttributionTag(String attributionTag) throws android.os.RemoteException;
    boolean performGlobalAction(int action) throws android.os.RemoteException;
    java.util.List<android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction> getSystemActions() throws android.os.RemoteException;
    void disableSelf() throws android.os.RemoteException;
    void setOnKeyEventResult(boolean handled, int sequence) throws android.os.RemoteException;
    boolean setSoftKeyboardShowMode(int showMode) throws android.os.RemoteException;
    int getSoftKeyboardShowMode() throws android.os.RemoteException;
    void setSoftKeyboardCallbackEnabled(boolean enabled) throws android.os.RemoteException;
    boolean isAccessibilityButtonAvailable() throws android.os.RemoteException;
    void sendGesture(int sequence, android.content.pm.ParceledListSlice gestureSteps) throws android.os.RemoteException;
    void dispatchGesture(int sequence, android.content.pm.ParceledListSlice gestureSteps, int displayId) throws android.os.RemoteException;
    boolean isFingerprintGestureDetectionAvailable() throws android.os.RemoteException;
    android.os.IBinder getOverlayWindowToken(int displayid) throws android.os.RemoteException;
    int getWindowIdForLeashToken(android.os.IBinder token) throws android.os.RemoteException;
    void setFocusAppearance(int strokeWidth, int color) throws android.os.RemoteException;
    void setCacheEnabled(boolean enabled) throws android.os.RemoteException;
    void setAnimationScale(float scale) throws android.os.RemoteException;
    void setInstalledAndEnabledServices(java.util.List<AccessibilityServiceInfo> infos) throws android.os.RemoteException;
    java.util.List<AccessibilityServiceInfo> getInstalledAndEnabledServices() throws android.os.RemoteException;
    boolean switchToInputMethod(String imeId) throws android.os.RemoteException;
    int setInputMethodEnabled(String imeId, boolean enabled) throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IAccessibilityServiceConnection {
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
