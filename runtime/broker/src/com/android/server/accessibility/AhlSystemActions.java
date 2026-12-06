package com.android.server.accessibility;

/**
 * AOSP's SystemActionPerformer (the global actions of accessibility services) as AccessibilityManagerService makes it. Its
 * display callback moves the top focused display in front of proxy displays (virtual devices with an accessibility proxy):
 * there are none here, so it has nothing to do. changed: the registered system actions changed (the services are told).
 * In this package for the package-private interfaces.
 */
public final class AhlSystemActions {
    private AhlSystemActions() {}
    public static SystemActionPerformer create(android.content.Context c, com.android.server.wm.WindowManagerInternal wm, Runnable changed) {
        return new SystemActionPerformer(c, wm, null, changed::run, new SystemActionPerformer.DisplayUpdateCallBack() {
            @Override public void moveNonProxyTopFocusedDisplayToTopIfNeeded() {}
            @Override public int getLastNonProxyTopFocusedDisplayId() { return android.view.Display.DEFAULT_DISPLAY; }   // key events go there
        });
    }
}
