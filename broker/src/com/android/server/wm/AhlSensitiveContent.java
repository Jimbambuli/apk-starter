package com.android.server.wm;

import android.os.IBinder;
import android.util.ArraySet;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * What SensitiveContentProtectionManagerService asks of WindowManagerService: the names of the windows (an app's window
 * token is known only while the window is there), their removal, and the apps whose windows with sensitive content are
 * to be kept out of a screen capture while one runs (SensitiveContentPackages, as WMS keeps them). Host: the broker's
 * windows, and what follows from a block.
 */
public final class AhlSensitiveContent extends WindowManagerInternal {
    public interface Host {
        String windowName(IBinder token);
        void blocked(SensitiveContentPackages packages);
    }
    private final Host host;
    private final SensitiveContentPackages packages = new SensitiveContentPackages();
    private final List<OnWindowRemovedListener> removed = new CopyOnWriteArrayList<>();
    public AhlSensitiveContent(Host host) { this.host = host; }

    /** the broker's window of that token went away */
    public void windowRemoved(IBinder token) { for (OnWindowRemovedListener l : removed) l.onWindowRemoved(token); }
    public synchronized boolean blocked(String pkg, int uid, IBinder token) { return packages.shouldBlockScreenCaptureForApp(pkg, uid, token); }

    @Override public String getWindowName(IBinder binder) { return host.windowName(binder); }
    @Override public void setBlockScreenCaptureForAppsSessionId(long sessionId) {}   // WMS's logging of the projection session
    @Override public void addBlockScreenCaptureForApps(ArraySet<SensitiveContentPackages.PackageInfo> p) {
        synchronized (this) { if (!packages.addBlockScreenCaptureForApps(p)) return; }
        host.blocked(packages);
    }
    @Override public void removeBlockScreenCaptureForApps(ArraySet<SensitiveContentPackages.PackageInfo> p) {
        synchronized (this) { if (!packages.removeBlockScreenCaptureForApps(p)) return; }
        host.blocked(packages);
    }
    @Override public void clearBlockedApps() {
        synchronized (this) { if (!packages.clearBlockedApps()) return; }
        host.blocked(packages);
    }
    @Override public void registerOnWindowRemovedListener(OnWindowRemovedListener l) { removed.add(l); }
    @Override public void unregisterOnWindowRemovedListener(OnWindowRemovedListener l) { removed.remove(l); }
}
