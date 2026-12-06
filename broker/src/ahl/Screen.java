package ahl;

import android.content.Intent;

/**
 * Whether the user sees and uses the desktop, as PowerManagerService's interactive state and the keyguard tell apps:
 * the desktop session (systemd-logind: the user's display session) locked or the machine going to sleep is the screen
 * off (Notifier: ACTION_SCREEN_OFF), back and unlocked it is on again (ACTION_SCREEN_ON) and the user present
 * (KeyguardViewMediator: ACTION_USER_PRESENT). The desktop does not tell when only its display blanks; that stays "on".
 * Without logind always interactive. Followed from the first receiver of these broadcasts or question about it.
 */
final class Screen {
    static final String[] ACTIONS = {Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF, Intent.ACTION_USER_PRESENT};
    private static final String LOGIN = "org.freedesktop.login1", PATH = "/org/freedesktop/login1";
    private static Dbus bus;
    private static boolean locked, sleeping, interactive = true;

    /** PowerManager.isInteractive */
    static boolean interactive() {
        watch();
        synchronized (Screen.class) { return interactive; }
    }

    static void watch() {
        String session;
        synchronized (Screen.class) {
            if (bus != null) return;
            try {
                bus = Dbus.system();
                Object[] display = (Object[]) bus.get(LOGIN, PATH + "/user/self", LOGIN + ".User", "Display");   // (so): the graphical session
                session = (String) display[1];
                if (session.equals("/")) throw new Dbus.Error("none", "no display session");
                locked = Boolean.TRUE.equals(bus.get(LOGIN, session, LOGIN + ".Session", "LockedHint"));
                interactive = !locked;
            } catch (Dbus.Error | RuntimeException e) { D.log("broker: screen state: " + e.getMessage()); return; }
        }
        bus.subscribe(LOGIN, session, Dbus.PROPS, "PropertiesChanged", (p, i, m, a) -> {
            Object v = a[1] instanceof java.util.Map ? ((java.util.Map<?, ?>) a[1]).get("LockedHint") : null;
            if (v instanceof Boolean) update((Boolean) v, null);
        });
        bus.subscribe(LOGIN, PATH, LOGIN + ".Manager", "PrepareForSleep", (p, i, m, a) -> update(null, (Boolean) a[0]));
        D.log("broker: screen " + (interactive ? "on" : "off") + " (session " + session + ")");
    }

    private static void update(Boolean lock, Boolean sleep) {
        boolean on;
        synchronized (Screen.class) {
            if (lock != null) locked = lock;
            if (sleep != null) sleeping = sleep;
            on = !locked && !sleeping;
            if (on == interactive) return;
            interactive = on;
        }
        D.log("broker: screen " + (on ? "on" : "off"));
        int f = Intent.FLAG_RECEIVER_REGISTERED_ONLY | Intent.FLAG_RECEIVER_FOREGROUND | Intent.FLAG_RECEIVER_VISIBLE_TO_INSTANT_APPS;
        BroadcastQueue.system(new Intent(on ? Intent.ACTION_SCREEN_ON : Intent.ACTION_SCREEN_OFF).addFlags(f), false, Integer.MAX_VALUE);
        if (on) BroadcastQueue.system(new Intent(Intent.ACTION_USER_PRESENT).addFlags(Intent.FLAG_RECEIVER_REPLACE_PENDING
                | Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT | Intent.FLAG_RECEIVER_VISIBLE_TO_INSTANT_APPS), false, Integer.MAX_VALUE);
    }
}
