package ahl;

import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The world ends with the desktop session, as a device shuts down: AOSP's ShutdownThread (PowerManager.shutdown, as
 * `apk-starter stop`), then sys.powerctl ends the broker (device-world.sh). Two freedesktop signals tell the session's end:
 *  - systemd-logind's PrepareForShutdown(true) before the machine shuts down or reboots, under a delay inhibitor of logind
 *    ("shutdown", "delay"): logind waits until the world has ended (the broker's end closes the descriptor), at most its
 *    InhibitDelayMaxSec. On the system bus (in Flatpak: --system-talk-name=org.freedesktop.login1).
 *  - In a Flatpak: the end of the session's Flatpak portal (org.freedesktop.portal.Flatpak on the session bus). Every sandbox
 *    of the world but the broker's (HALs, app zygotes, render servers) is a sub-sandbox of the portal (flatpak-spawn) and ends
 *    with it. A desktop that ends its session stops its services first (KDE's plasma-shutdown stops flatpak-portal.service
 *    before it asks logind to reboot); the world cannot go on without its sandboxes. Nor can it shut down as a device then:
 *    ShutdownThread's dialog needs SurfaceFlinger, which is gone (system_server aborts in Choreographer). The broker ends at
 *    once, as a device that loses its power (AOSP's files are written for that: AtomicFile, the settings' and packages' state).
 * Once the session ends the world starts no sandbox (mayStart), as init starts no service while it shuts down: a new
 * flatpak-spawn would start the portal again in a session that ends, and its sandbox would outlive the session (its bwrap
 * kept the user's service manager from ending for 60 s, journal of 9.12.2026).
 */
final class SessionEnd {
    static final String LOGIN = DesktopIdle.LOGIN, LOGIN_PATH = DesktopIdle.LOGIN_PATH, SPAWNER = "org.freedesktop.portal.Flatpak";

    private static final AtomicBoolean ENDED = new AtomicBoolean();
    private static ParcelFileDescriptor delay;   // logind's delay inhibitor of the machine's shutdown, held until the broker ends
    private static Dbus sessionBus;              // the spawner's name is watched on it
    private static volatile boolean spawner;     // the session's Flatpak portal is there (in a Flatpak)

    static void start(android.content.Context ctx) {
        PowerManager power = ctx.getSystemService(PowerManager.class);
        try {
            Dbus bus = Dbus.system();
            bus.subscribe(LOGIN, LOGIN_PATH, LOGIN + ".Manager", "PrepareForShutdown", (p, i, m, a) -> {
                if ((Boolean) a[0]) end(power, "the machine shuts down (logind's PrepareForShutdown)", true);
                else if (!ENDED.get()) delay(bus);   // called off: logind's delay inhibitors were used up
            });
            delay(bus);
        } catch (Dbus.Error e) { D.log("broker: session end: no system bus: " + e.getMessage()); }
        if (!Dbus.FLATPAK) return;
        try {
            sessionBus = Dbus.session();
            sessionBus.watch(SPAWNER, false, present -> {
                boolean was = spawner;
                spawner = present;
                if (was && !present) end(power, "the session's Flatpak portal ended, and every sandbox of the world with it", false);
            });
        } catch (Dbus.Error e) { D.log("broker: session end: no session bus: " + e.getMessage()); }
    }

    private static synchronized void delay(Dbus bus) {
        if (delay != null) return;
        try {
            Object fd = bus.call(LOGIN, LOGIN_PATH, LOGIN + ".Manager", "Inhibit", "ssss", "shutdown", DesktopIdle.NAME, "Android shuts down first", "delay")[0];
            delay = ParcelFileDescriptor.adoptFd(((Number) fd).intValue());
        } catch (Dbus.Error | RuntimeException e) { D.log("broker: session end: no delay inhibitor of the machine's shutdown: " + e.getMessage()); }
    }

    /** once: AOSP's shutdown (asDevice), else the broker's end at once; the delay inhibitor stays open until the broker's
     *  process ends */
    private static void end(PowerManager power, String why, boolean asDevice) {
        if (!ENDED.compareAndSet(false, true)) return;
        D.log("broker: session end: " + why + (asDevice ? ": Android shuts down" : ": the broker ends"));
        if (asDevice) power.shutdown(false, "session end", false); else DeviceLife.halt();
    }

    /** Whether the world may start a sandbox: not once the session ends. In a Flatpak the portal is asked, not only its last
     *  signal: a sandbox that ended with the portal is reaped before the broker hears of the portal's end. */
    static boolean mayStart() {
        if (ENDED.get()) return false;
        if (sessionBus == null || !spawner) return true;   // natively, or before the portal first came (flatpak-spawn starts it)
        try {
            return (Boolean) sessionBus.call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "NameHasOwner", "s", SPAWNER)[0];
        } catch (Dbus.Error e) { return true; }
    }
}
