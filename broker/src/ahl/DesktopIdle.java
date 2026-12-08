package ahl;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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
 * The machine's sleep counts as well: systemd-logind's PrepareForSleep (true before suspend or hibernation, false after it)
 * puts the display to sleep first, under a delay inhibitor of logind, and wakes it after, unless the session is still away
 * (locked) then.
 * The other direction: while PowerManagerService keeps Android's display on (a screen wake lock, a window with
 * FLAG_KEEP_SCREEN_ON through WindowManager's, "stay awake"; its screen timeout policy SCREEN_TIMEOUT_KEEP_DISPLAY_ON), the
 * desktop does not go idle either: an inhibitor of the desktop's idle through xdg-desktop-portal's Inhibit (in Flatpak, and
 * natively where the desktop has no org.freedesktop.ScreenSaver, as GNOME) or org.freedesktop.ScreenSaver.Inhibit (natively),
 * ended when the policy is SCREEN_TIMEOUT_ACTIVE again.
 */
final class DesktopIdle {
    static final String LOGIN = "org.freedesktop.login1", LOGIN_PATH = "/org/freedesktop/login1", SAVER = "org.freedesktop.ScreenSaver",
            SAVER_PATH = "/org/freedesktop/ScreenSaver", INHIBIT = "org.freedesktop.portal.Inhibit", NAME = "APK Starter",
            REASON = "An Android app keeps the display on";
    static final int INHIBIT_IDLE = 8;   // the portal's flag: idle

    private final PowerManager power;
    private boolean idle, locked, saver, sleeping;   // the sources' last values
    private boolean asleep;                          // what was asked of PowerManagerService last
    private ParcelFileDescriptor sleepDelay;         // logind's delay inhibitor of the machine's sleep
    private Dbus sessionBus;                         // for the inhibitor of the desktop's idle
    private Object inhibitor;                        // the portal's request (its path) or the screen saver's cookie
    /** the calls of the inhibitor in order, off PowerManagerService's threads (a call may take its time) */
    private final ThreadPoolExecutor inhibits = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>());

    private DesktopIdle(Context ctx) {
        power = ctx.getSystemService(PowerManager.class);
        inhibits.allowCoreThreadTimeOut(true);
    }

    static void start(Context ctx) {
        DesktopIdle d = new DesktopIdle(ctx);
        d.logind();
        d.screenSaver();
        d.keepAwake();
    }

    private void logind() {
        Dbus bus;
        try { bus = Dbus.system(); } catch (Dbus.Error e) { D.log("broker: desktop idle: no system bus: " + e.getMessage()); return; }
        // the machine's sleep: the display goes to sleep before it, then logind may go on (the delay inhibitor is closed)
        bus.subscribe(LOGIN, LOGIN_PATH, LOGIN + ".Manager", "PrepareForSleep", (p, i, m, a) -> {
            boolean before = (Boolean) a[0];
            if (!before) sleepDelay(bus);
            update(null, null, null, before, "machine sleep");
            if (before) closeSleepDelay();
        });
        sleepDelay(bus);
        String session;
        try {
            session = (String) ((Object[]) bus.get(LOGIN, "/org/freedesktop/login1/user/self", LOGIN + ".User", "Display"))[1];   // (so)
        } catch (Dbus.Error | RuntimeException e) { D.log("broker: desktop idle: no logind session: " + e.getMessage()); return; }
        if (session.equals("/")) { D.log("broker: desktop idle: no logind display session"); return; }
        // subscribed before the first read: a change in between is not lost
        bus.subscribe(LOGIN, session, Dbus.PROPS, "PropertiesChanged", (p, i, m, a) -> {
            if (!(LOGIN + ".Session").equals(a[0])) return;
            Map<?, ?> ch = (Map<?, ?>) a[1];
            if (ch.containsKey("IdleHint") || ch.containsKey("LockedHint")) update(ch.get("IdleHint"), ch.get("LockedHint"), null, null, "logind");
        });
        try {
            Map<String, Object> s = bus.getAll(LOGIN, session, LOGIN + ".Session");
            update(s.get("IdleHint"), s.get("LockedHint"), null, null, "logind " + session);
        } catch (Dbus.Error e) { D.log("broker: desktop idle: logind session " + session + ": " + e.getMessage()); }
    }

    private synchronized void sleepDelay(Dbus bus) {
        if (sleepDelay != null) return;
        try {
            Object fd = bus.call(LOGIN, LOGIN_PATH, LOGIN + ".Manager", "Inhibit", "ssss", "sleep", NAME, "Android's display goes to sleep first", "delay")[0];
            sleepDelay = ParcelFileDescriptor.adoptFd(((Number) fd).intValue());
        } catch (Dbus.Error | RuntimeException e) { D.log("broker: desktop idle: no delay inhibitor of the machine's sleep: " + e.getMessage()); }
    }
    private synchronized void closeSleepDelay() {
        if (sleepDelay == null) return;
        try { sleepDelay.close(); } catch (java.io.IOException e) { D.log("broker: desktop idle: delay inhibitor: " + e); }
        sleepDelay = null;
    }

    private void screenSaver() {
        Dbus bus;
        try { bus = Dbus.session(); } catch (Dbus.Error e) { D.log("broker: desktop idle: no session bus: " + e.getMessage()); return; }
        sessionBus = bus;
        bus.subscribe(SAVER, null, SAVER, "ActiveChanged", (p, i, m, a) -> update(null, null, a[0], null, "screen saver"));
        // its owner may come later (the desktop's locker) or go: read again then
        bus.watch(SAVER, false, present -> {
            Object active = false;
            if (present) try { active = bus.call(SAVER, SAVER_PATH, SAVER, "GetActive", "")[0]; }
                catch (Dbus.Error e) { D.log("broker: desktop idle: screen saver: " + e.getMessage()); }
            update(null, null, active, null, present ? "screen saver" : "no screen saver");
        });
    }

    /** PowerManagerService's screen timeout policy of the default display: called with the current one, then on each change */
    private void keepAwake() {
        if (sessionBus == null) return;
        power.addScreenTimeoutPolicyListener(Display.DEFAULT_DISPLAY, inhibits, policy -> inhibit(policy == PowerManager.SCREEN_TIMEOUT_KEEP_DISPLAY_ON));
    }

    /** on the executor inhibits */
    private void inhibit(boolean on) {
        if (on == (inhibitor != null)) return;
        try {
            if (on) {
                if (!Dbus.FLATPAK && (Boolean) sessionBus.call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "NameHasOwner", "s", SAVER)[0])
                    inhibitor = ((Number) sessionBus.call(SAVER, SAVER_PATH, SAVER, "Inhibit", "ss", NAME, REASON)[0]).longValue();
                else {
                    Map<String, Object> o = new HashMap<>();
                    o.put("reason", REASON);
                    inhibitor = sessionBus.call(Portal.NAME, Portal.PATH, INHIBIT, "Inhibit", "sua{sv}", "", INHIBIT_IDLE, o)[0];
                }
            } else {
                if (inhibitor instanceof String) sessionBus.call(Portal.NAME, (String) inhibitor, "org.freedesktop.portal.Request", "Close", "");
                else sessionBus.call(SAVER, SAVER_PATH, SAVER, "UnInhibit", "u", inhibitor);
                inhibitor = null;
            }
            D.log("broker: desktop idle: Android keeps its display " + (on ? "on: the desktop's idle inhibited (" + (inhibitor instanceof String ? "portal" : "screen saver") + ")" : "no longer on: the desktop's idle inhibitor ended"));
        } catch (Dbus.Error | RuntimeException e) {
            D.log("broker: desktop idle: the desktop's idle inhibitor" + (on ? "" : " (end)") + ": " + e.getMessage());
            if (!on) inhibitor = null;   // its connection's end ends it
        }
    }

    /** null: unchanged */
    private synchronized void update(Object idleHint, Object lockedHint, Object saverActive, Object machineSleep, String from) {
        if (idleHint instanceof Boolean) idle = (Boolean) idleHint;
        if (lockedHint instanceof Boolean) locked = (Boolean) lockedHint;
        if (saverActive instanceof Boolean) saver = (Boolean) saverActive;
        if (machineSleep instanceof Boolean) sleeping = (Boolean) machineSleep;
        boolean away = idle || locked || saver || sleeping;
        String state = "idle=" + idle + " locked=" + locked + " screensaver=" + saver + " sleep=" + sleeping;
        if (away == asleep) { D.log("broker: desktop idle: " + from + ": " + state); return; }
        asleep = away;
        D.log("broker: desktop idle: " + from + ": " + state + ": display " + (away ? "to sleep" : "awake"));
        if (away) power.goToSleep(SystemClock.uptimeMillis(), PowerManager.GO_TO_SLEEP_REASON_APPLICATION, PowerManager.GO_TO_SLEEP_FLAG_NO_DOZE);
        else power.wakeUp(SystemClock.uptimeMillis(), PowerManager.WAKE_REASON_APPLICATION, "ahl: desktop session active");
    }
}
