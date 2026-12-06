package com.android.server.wm;

import android.os.IBinder;
import android.view.ContentRecordingSession;
import android.view.inputmethod.ImeTracker;

/**
 * The broker's WindowManagerInternal (LocalServices) for the AOSP services it hosts. The windows themselves are the app
 * processes' (their window layers, each a Wayland client); Host is what the broker knows of them.
 * <p>MediaProjectionManagerService: ContentRecordingController takes the session of a projection's virtual display and
 * mirrors its content there. Here the content is the desktop's ScreenCast stream that the app process draws into the
 * display (Recording, ahl.ScreenCapture); false as WM's when nobody can record it.
 * <p>InputMethodManagerService: the input method's window token, the focused window of a client and the client's request
 * to show or hide the input method (InsetsController, IWindowSession.updateRequestedVisibleTypes), which WM's
 * ImeInsetsSourceProvider hands to the OnImeRequestedChangedListener. One display, no keyguard, no IME screenshots.
 */
public final class AhlWindowManager extends WindowManagerInternal {
    public interface Recording { boolean record(ContentRecordingSession session); }
    public static volatile Recording recording;
    /** What the broker knows of the app processes' windows (ahl.Windows). */
    public interface Host {
        /** the window's title, null if no window has this client token */
        String windowName(IBinder windowToken);
        /** the window of this client token belongs to uid and is shown */
        boolean shown(IBinder windowToken, int uid);
    }
    private final Host host;
    private volatile OnImeRequestedChangedListener imeRequested;
    public AhlWindowManager(Host host) { this.host = host; }

    @Override public boolean setContentRecordingSession(ContentRecordingSession incomingSession) {
        Recording r = recording;
        return r != null && r.record(incomingSession);
    }

    /** a client asked to show or hide the input method (its window's requested visible types changed) */
    public void imeRequested(IBinder windowToken, boolean visible, ImeTracker.Token statsToken) {
        OnImeRequestedChangedListener l = imeRequested;
        if (l != null) l.onImeRequestedChanged(windowToken, visible, statsToken);
    }

    @Override public void setOnImeRequestedChangedListener(OnImeRequestedChangedListener listener) { imeRequested = listener; }
    /** the input method's process adds its window with the token (InputMethodService.attachToken); its window layer
     *  makes it a window of its own, so there is nothing to keep here */
    @Override public void addWindowToken(IBinder token, int type, int displayId, android.os.Bundle options) { }
    @Override public void removeWindowToken(IBinder token, boolean removeWindows, boolean animateExit, int displayId) { }
    @Override public int hasInputMethodClientFocus(IBinder windowToken, int uid, int pid, int displayId) {
        if (displayId != android.view.Display.DEFAULT_DISPLAY) return ImeClientFocusResult.DISPLAY_ID_MISMATCH;
        // the window layer of the client's process asks for its focused window only (InputMethodManager on window focus)
        return host.shown(windowToken, uid) ? ImeClientFocusResult.HAS_IME_FOCUS : ImeClientFocusResult.NOT_IME_TARGET_WINDOW;
    }
    @Override public int getDisplayIdForWindow(IBinder windowToken) {
        return host.windowName(windowToken) != null ? android.view.Display.DEFAULT_DISPLAY : android.view.Display.INVALID_DISPLAY;
    }
    @Override public int getTopFocusedDisplayId() { return android.view.Display.DEFAULT_DISPLAY; }
    @Override public String getWindowName(IBinder binder) { String n = host.windowName(binder); return n != null ? n : "null"; }
    @Override public void updateImeTargetWindow(IBinder windowToken) { }
    @Override public void setDismissImeOnBackKeyPressed(boolean dismissImeOnBackKeyPressed) { }
    /** the input method's window is a desktop window of its own, it covers none of the app's */
    @Override public int getInputMethodWindowVisibleHeight(int displayId) { return 0; }
    @Override public boolean shouldRestoreImeVisibility(IBinder imeTargetWindowToken) { return false; }
    @Override public int getDisplayImePolicy(int displayId) { return android.view.WindowManager.DISPLAY_IME_POLICY_LOCAL; }
    @Override public boolean hasNavigationBar(int displayId) { return false; }
    /** the desktop session locks the screen, not a keyguard of this system */
    @Override public boolean isKeyguardLocked() { return false; }
    @Override public boolean isKeyguardSecure(int userId) { return false; }
    @Override public boolean isKeyguardShowingAndNotOccluded() { return false; }
    @Override public boolean showImeScreenshot(IBinder imeTarget, int displayId) { return false; }
    @Override public boolean removeImeScreenshot(int displayId) { return false; }
    @Override public ImeTargetInfo onToggleImeRequested(boolean show, IBinder focusedToken, IBinder requestToken, int displayId) {
        return new ImeTargetInfo(getWindowName(focusedToken), getWindowName(requestToken), "null", "null", "null", "null");
    }
    /** handwriting: no stylus handwriting surface (HandwritingModeController is not started without stylus support) */
    @Override public android.view.SurfaceControl getHandwritingSurfaceForDisplay(int displayId) { return null; }
    @Override public boolean isPointInsideWindow(IBinder windowToken, int displayId, float displayX, float displayY) { return false; }
}
