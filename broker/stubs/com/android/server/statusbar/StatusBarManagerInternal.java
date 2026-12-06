package com.android.server.statusbar;
/** Compile-time stub of services.jar's StatusBarManagerInternal: the methods the broker implements (ahl.StatusBar.Internal). */
public interface StatusBarManagerInternal {
    void toggleRecentApps();
    void setImeWindowStatus(int displayId, int vis, int backDisposition, boolean showImeSwitcher);
    void setIcon(String slot, String iconPackage, int iconId, int iconLevel, String contentDescription);
    void setIconVisibility(String slot, boolean visibility);
    void showMediaOutputSwitcher(String targetPackageName, android.os.UserHandle targetUserHandle, android.media.session.MediaSession.Token sessionToken);
}
