package ahl;

import android.os.Binder;
import android.os.IBinder;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The sensitive content protection ("sensitive_content_protection_service"): AOSP's SensitiveContentProtectionManagerService,
 * unchanged, initialised as at PHASE_BOOT_COMPLETED. Apps tell it which of their windows show sensitive content
 * (View.setContentSensitivity, password fields; ViewRootImpl); while an app's MediaProjection runs it blocks those apps
 * from the capture (AhlSensitiveContent, the window manager's part). A projection only starts through the broker's
 * MediaProjectionManagerService (ScreenCapture), which is made on first use: the AOSP service, which follows the projections
 * from its start on, is made with it, and until then this binder keeps what the windows reported (its checks as
 * SensitiveContentProtectionManagerServiceBinder's: the caller's package, a window that is there) and hands it over.
 * The captured content is the desktop's ScreenCast stream, which the compositor composes: a blocked window cannot be
 * blacked out in it (no window positions on Wayland), so a block is only logged. A screen share of the desktop itself
 * (xdg-desktop-portal ScreenCast of another client) is not visible to a client.
 */
final class SensitiveContent extends android.view.ISensitiveContentProtectionManager.Stub {
    private static final SensitiveContent SERVICE = new SensitiveContent();
    private static volatile com.android.server.wm.AhlSensitiveContent wm;
    private com.android.server.SensitiveContentProtectionManagerService aosp;   // null until a projection can start
    private java.lang.reflect.Method set;
    private final Map<IBinder, Object[]> shown = new LinkedHashMap<>();   // window -> {package, uid} until then

    static IBinder start() { return SERVICE; }
    /** Windows: a window of an app went away (OnWindowRemovedListener). */
    static void windowRemoved(IBinder token) {
        synchronized (SERVICE) { SERVICE.shown.remove(token); }
        com.android.server.wm.AhlSensitiveContent w = wm; if (w != null) w.windowRemoved(token);
    }

    @Override public void setSensitiveContentProtection(IBinder window, String pkg, boolean showing) {
        int uid = Binder.getCallingUid();
        long id = Binder.clearCallingIdentity();
        try {
            if (Broker.context.getPackageManager().getPackageUidAsUser(pkg, 0, android.os.UserHandle.getUserId(uid)) != uid)
                throw new SecurityException("Specified calling package [" + pkg + "] does not match the calling uid " + uid);
            if (showing && name(window) == null) { D.log("broker: sensitive content: window token is not known, package " + pkg); return; }
            synchronized (this) {
                if (aosp == null) { if (showing) shown.put(window, new Object[] {pkg, uid}); else shown.remove(window); return; }
            }
            set.invoke(aosp, window, pkg, uid, showing);
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            throw new SecurityException("Specified calling package [" + pkg + "] does not match the calling uid " + uid);
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
        finally { Binder.restoreCallingIdentity(id); }
    }
    private static String name(IBinder window) { String t = Windows.title(window); D.log("broker: sensitive content in window " + t); return t; }

    /** ScreenCapture: media_projection is there, a projection can start; the service from now on, with what was shown. */
    static void projections(android.content.Context ctx) {
        SystemServices.binder(() -> {
            try {
                Class<?> c = com.android.server.SensitiveContentProtectionManagerService.class;
                com.android.server.SensitiveContentProtectionManagerService s = new com.android.server.SensitiveContentProtectionManagerService(SystemServices.onMain(ctx));
                wm = new com.android.server.wm.AhlSensitiveContent(new com.android.server.wm.AhlSensitiveContent.Host() {
                    public String windowName(IBinder token) { return Windows.title(token); }
                    public void blocked(com.android.server.wm.SensitiveContentPackages p) { D.log("broker: sensitive content: blocked from screen capture " + p); }
                });
                java.lang.reflect.Method exempt = c.getDeclaredMethod("getExemptedPackages");
                exempt.setAccessible(true);
                java.lang.reflect.Method init = c.getDeclaredMethod("init", android.media.projection.MediaProjectionManager.class,
                        com.android.server.wm.WindowManagerInternal.class, android.content.pm.PackageManagerInternal.class, android.app.role.RoleManager.class, android.util.ArraySet.class);
                init.setAccessible(true);
                init.invoke(s, ctx.getSystemService(android.media.projection.MediaProjectionManager.class), wm,
                        com.android.server.LocalServices.getService(android.content.pm.PackageManagerInternal.class),
                        ctx.getSystemService(android.app.role.RoleManager.class), exempt.invoke(s));
                java.lang.reflect.Method m = c.getDeclaredMethod("setSensitiveContentProtection", IBinder.class, String.class, int.class, boolean.class);
                m.setAccessible(true);
                synchronized (SERVICE) {
                    for (Map.Entry<IBinder, Object[]> e : SERVICE.shown.entrySet()) m.invoke(s, e.getKey(), e.getValue()[0], e.getValue()[1], true);
                    SERVICE.shown.clear();
                    SERVICE.set = m; SERVICE.aosp = s;
                }
                return null;
            } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
        });
    }
}
