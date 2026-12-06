package com.android.server.wm;
/** Compile-time stub of services.jar's WindowManagerInternal: the parts the broker implements (AhlContentRecording,
 *  AhlGlobalActions, AhlSensitiveContent); each implements its own part, so the stub's methods are not abstract (the stub
 *  is not in the dex). */
public abstract class WindowManagerInternal {
    public interface OnWindowRemovedListener { void onWindowRemoved(android.os.IBinder token); }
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
