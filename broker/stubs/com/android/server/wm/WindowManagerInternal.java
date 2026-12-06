package com.android.server.wm;
/** Compile-time stub of services.jar's WindowManagerInternal: the parts the broker implements (AhlWindowManager,
 *  AhlGlobalActions, AhlSensitiveContent); each implements its own part, so the stub's methods are not abstract (the stub
 *  is not in the dex). */
public abstract class WindowManagerInternal {
    public interface OnWindowRemovedListener { void onWindowRemoved(android.os.IBinder token); }
    public interface OnImeRequestedChangedListener {
        void onImeRequestedChanged(android.os.IBinder windowToken, boolean imeVisible, android.view.inputmethod.ImeTracker.Token statsToken);
    }
    public @interface ImeClientFocusResult { int HAS_IME_FOCUS = 0; int NOT_IME_TARGET_WINDOW = -1; int DISPLAY_ID_MISMATCH = -2; int INVALID_DISPLAY_ID = -3; }
    public static class ImeTargetInfo {
        public ImeTargetInfo(String focusedWindowName, String requestWindowName, String imeLayeringTargetName, String imeInputTargetName,
                String imeControlTargetName, String imeSurfaceParentName) { throw new AbstractMethodError(); }
    }
    public void addWindowToken(android.os.IBinder token, int type, int displayId, android.os.Bundle options) { throw new AbstractMethodError(); }
    public void removeWindowToken(android.os.IBinder token, boolean removeWindows, boolean animateExit, int displayId) { throw new AbstractMethodError(); }
    public int getDisplayIdForWindow(android.os.IBinder windowToken) { throw new AbstractMethodError(); }
    public android.view.SurfaceControl getHandwritingSurfaceForDisplay(int displayId) { throw new AbstractMethodError(); }
    public int getInputMethodWindowVisibleHeight(int displayId) { throw new AbstractMethodError(); }
    public int getTopFocusedDisplayId() { throw new AbstractMethodError(); }
    public int hasInputMethodClientFocus(android.os.IBinder windowToken, int uid, int pid, int displayId) { throw new AbstractMethodError(); }
    public boolean isKeyguardLocked() { throw new AbstractMethodError(); }
    public boolean isKeyguardSecure(int userId) { throw new AbstractMethodError(); }
    public boolean isKeyguardShowingAndNotOccluded() { throw new AbstractMethodError(); }
    public boolean isPointInsideWindow(android.os.IBinder windowToken, int displayId, float displayX, float displayY) { throw new AbstractMethodError(); }
    public ImeTargetInfo onToggleImeRequested(boolean show, android.os.IBinder focusedToken, android.os.IBinder requestToken, int displayId) { throw new AbstractMethodError(); }
    public boolean showImeScreenshot(android.os.IBinder imeTarget, int displayId) { throw new AbstractMethodError(); }
    public boolean removeImeScreenshot(int displayId) { throw new AbstractMethodError(); }
    public void setDismissImeOnBackKeyPressed(boolean dismissImeOnBackKeyPressed) { throw new AbstractMethodError(); }
    public void setOnImeRequestedChangedListener(OnImeRequestedChangedListener listener) { throw new AbstractMethodError(); }
    public boolean shouldRestoreImeVisibility(android.os.IBinder imeTargetWindowToken) { throw new AbstractMethodError(); }
    public void updateImeTargetWindow(android.os.IBinder windowToken) { throw new AbstractMethodError(); }
    public int getDisplayImePolicy(int displayId) { throw new AbstractMethodError(); }
    public boolean hasNavigationBar(int displayId) { throw new AbstractMethodError(); }
    public boolean setContentRecordingSession(android.view.ContentRecordingSession incomingSession) { throw new AbstractMethodError(); }
    public void showGlobalActions() { throw new AbstractMethodError(); }
    public void lockNow() { throw new AbstractMethodError(); }
    public String getWindowName(android.os.IBinder binder) { throw new AbstractMethodError(); }
    public void setBlockScreenCaptureForAppsSessionId(long sessionId) { throw new AbstractMethodError(); }
    public void addBlockScreenCaptureForApps(android.util.ArraySet<com.android.server.wm.SensitiveContentPackages.PackageInfo> packageInfos) { throw new AbstractMethodError(); }
    public void removeBlockScreenCaptureForApps(android.util.ArraySet<com.android.server.wm.SensitiveContentPackages.PackageInfo> packageInfos) { throw new AbstractMethodError(); }
    public void clearBlockedApps() { throw new AbstractMethodError(); }
    public void registerOnWindowRemovedListener(OnWindowRemovedListener listener) { throw new AbstractMethodError(); }
    public void unregisterOnWindowRemovedListener(OnWindowRemovedListener listener) { throw new AbstractMethodError(); }
}
