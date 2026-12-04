package android.accessibilityservice;
/** Compile-time stub: the methods the shell's UiAutomation connection answers (probe.Instrument.A11y). */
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
    abstract class Stub extends android.os.Binder implements IAccessibilityServiceConnection {
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
