package ahl;

import android.os.IBinder;

/**
 * The sensitive content protection ("sensitive_content_protection_service"): AOSP's SensitiveContentProtectionManagerService,
 * unchanged, made as SystemServer makes it at PHASE_BOOT_COMPLETED. Apps tell it which of their windows show sensitive
 * content (View.setContentSensitivity, password fields; ViewRootImpl); while an app's MediaProjection runs
 * (MediaProjectionManagerService of the broker, ScreenCapture) it blocks those apps from the capture
 * (AhlSensitiveContent, the window manager's part). The captured content is the desktop's ScreenCast stream, which the
 * compositor composes: a blocked window cannot be blacked out in it (no window positions on Wayland), so a block is only
 * logged. A screen share of the desktop itself (xdg-desktop-portal ScreenCast of another client) is not visible to a client.
 */
final class SensitiveContent {
    private static volatile com.android.server.wm.AhlSensitiveContent wm;

    /** Windows: a window of an app went away (OnWindowRemovedListener). */
    static void windowRemoved(IBinder token) { com.android.server.wm.AhlSensitiveContent w = wm; if (w != null) w.windowRemoved(token); }

    static IBinder start() {
        return SystemServices.binder(() -> {
            try {
                Class<?> c = com.android.server.SensitiveContentProtectionManagerService.class;
                com.android.server.SensitiveContentProtectionManagerService s = new com.android.server.SensitiveContentProtectionManagerService(SystemServices.onMain(Broker.context));
                wm = new com.android.server.wm.AhlSensitiveContent(new com.android.server.wm.AhlSensitiveContent.Host() {
                    public String windowName(IBinder token) { String t = Windows.title(token); D.log("broker: sensitive content in window " + t); return t; }
                    public void blocked(com.android.server.wm.SensitiveContentPackages p) { D.log("broker: sensitive content: blocked from screen capture " + p); }
                });
                java.lang.reflect.Method exempt = c.getDeclaredMethod("getExemptedPackages");
                exempt.setAccessible(true);
                java.lang.reflect.Method init = c.getDeclaredMethod("init", android.media.projection.MediaProjectionManager.class,
                        com.android.server.wm.WindowManagerInternal.class, android.content.pm.PackageManagerInternal.class, android.app.role.RoleManager.class, android.util.ArraySet.class);
                init.setAccessible(true);
                init.invoke(s, Broker.context.getSystemService(android.media.projection.MediaProjectionManager.class), wm,
                        com.android.server.LocalServices.getService(android.content.pm.PackageManagerInternal.class),
                        Broker.context.getSystemService(android.app.role.RoleManager.class), exempt.invoke(s));
                java.lang.reflect.Constructor<?> b = Class.forName(c.getName() + "$SensitiveContentProtectionManagerServiceBinder").getDeclaredConstructor(c);
                b.setAccessible(true);
                return (IBinder) b.newInstance(s);
            } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
        });
    }
}
