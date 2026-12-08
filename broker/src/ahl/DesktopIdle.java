package ahl;

import android.content.Context;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.Map;

/**
 * Android's display follows the desktop session (AHL draft 7.3 §4 Energie): while the user's session is active, the display
 * stays on; when the desktop goes idle, its screen saver starts or the session is locked, PowerManagerService puts it to
 * sleep (goToSleep), and wakes it up when the session is active again (wakeUp), as a device's power key and its user would.
 * The desktop decides when the user is away: the product's screen-off timeout is the longest one (def_screen_off_timeout,
 * the product's overlay of SettingsProvider), so PowerManagerService's own timeout does not end the display while the user
 * works in another window of the desktop.
 * The session's state comes from freedesktop interfaces only, each that is there counts:
 *  - systemd-logind, the user's display session (org.freedesktop.login1.User "Display" of user/self): IdleHint and
 *    LockedHint, which the desktop's session manager and screen locker set; on the system bus (in Flatpak:
 *    --system-talk-name=org.freedesktop.login1);
 *  - org.freedesktop.ScreenSaver: GetActive and ActiveChanged, the desktop's screen saver or locker; on the session bus (in
 *    Flatpak: --talk-name=org.freedesktop.ScreenSaver).
 * Without either Android's display stays on while the world runs.
 */
final class DesktopIdle {
    static final String LOGIN = "org.freedesktop.login1", SAVER = "org.freedesktop.ScreenSaver", SAVER_PATH = "/org/freedesktop/ScreenSaver";

    private final PowerManager power;
    private boolean idle, locked, saver;   // the sources' last values
    private boolean asleep;                // what was asked of PowerManagerService last

    private DesktopIdle(Context ctx) { power = ctx.getSystemService(PowerManager.class); }

    static void start(Context ctx) {
        DesktopIdle d = new DesktopIdle(ctx);
        d.logind();
        d.screenSaver();
    }

    private void logind() {
        Dbus bus;
        String session;
        try {
            bus = Dbus.system();
            session = (String) ((Object[]) bus.get(LOGIN, "/org/freedesktop/login1/user/self", LOGIN + ".User", "Display"))[1];   // (so)
        } catch (Dbus.Error | RuntimeException e) { D.log("broker: desktop idle: no logind session: " + e.getMessage()); return; }
        if (session.equals("/")) { D.log("broker: desktop idle: no logind display session"); return; }
        // subscribed before the first read: a change in between is not lost
        bus.subscribe(LOGIN, session, Dbus.PROPS, "PropertiesChanged", (p, i, m, a) -> {
            if (!(LOGIN + ".Session").equals(a[0])) return;
            Map<?, ?> ch = (Map<?, ?>) a[1];
            if (ch.containsKey("IdleHint") || ch.containsKey("LockedHint")) update(ch.get("IdleHint"), ch.get("LockedHint"), null, "logind");
        });
        try {
            Map<String, Object> s = bus.getAll(LOGIN, session, LOGIN + ".Session");
            update(s.get("IdleHint"), s.get("LockedHint"), null, "logind " + session);
        } catch (Dbus.Error e) { D.log("broker: desktop idle: logind session " + session + ": " + e.getMessage()); }
    }

    private void screenSaver() {
        Dbus bus;
        try { bus = Dbus.session(); } catch (Dbus.Error e) { D.log("broker: desktop idle: no session bus: " + e.getMessage()); return; }
        bus.subscribe(SAVER, null, SAVER, "ActiveChanged", (p, i, m, a) -> update(null, null, a[0], "screen saver"));
        // its owner may come later (the desktop's locker) or go: read again then
        bus.watch(SAVER, false, present -> {
            Object active = false;
            if (present) try { active = bus.call(SAVER, SAVER_PATH, SAVER, "GetActive", "")[0]; }
                catch (Dbus.Error e) { D.log("broker: desktop idle: screen saver: " + e.getMessage()); }
            update(null, null, active, present ? "screen saver" : "no screen saver");
        });
    }

    /** null: unchanged */
    private synchronized void update(Object idleHint, Object lockedHint, Object saverActive, String from) {
        if (idleHint instanceof Boolean) idle = (Boolean) idleHint;
        if (lockedHint instanceof Boolean) locked = (Boolean) lockedHint;
        if (saverActive instanceof Boolean) saver = (Boolean) saverActive;
        boolean away = idle || locked || saver;
        String state = "idle=" + idle + " locked=" + locked + " screensaver=" + saver;
        if (away == asleep) { D.log("broker: desktop idle: " + from + ": " + state); return; }
        asleep = away;
        D.log("broker: desktop idle: " + from + ": " + state + ": display " + (away ? "to sleep" : "awake"));
        if (away) power.goToSleep(SystemClock.uptimeMillis(), PowerManager.GO_TO_SLEEP_REASON_APPLICATION, PowerManager.GO_TO_SLEEP_FLAG_NO_DOZE);
        else power.wakeUp(SystemClock.uptimeMillis(), PowerManager.WAKE_REASON_APPLICATION, "ahl: desktop session active");
    }
}
