package ahl;

import android.content.Intent;
import android.os.BatteryManager;
import java.util.Map;

/**
 * BatteryService with the desktop's power state: UPower's display device (the computer's batteries as one, as the desktop
 * shows them) and its OnBattery for the charger; without UPower or without a battery a device on mains power that has
 * none. Followed while a receiver of its broadcasts is there (Broker.EVENTS, BatteryProperties): every change as
 * processValuesLocked sends it, ACTION_BATTERY_CHANGED (sticky), ACTION_POWER_CONNECTED/DISCONNECTED and
 * ACTION_BATTERY_LOW/OKAY at the default levels (config_lowBatteryWarningLevel 20, config_lowBatteryCloseWarningBump 5).
 */
final class Battery {
    static final String[] ACTIONS = {Intent.ACTION_BATTERY_CHANGED, Intent.ACTION_POWER_CONNECTED, Intent.ACTION_POWER_DISCONNECTED,
            Intent.ACTION_BATTERY_LOW, Intent.ACTION_BATTERY_OKAY};
    private static final String UPOWER = "org.freedesktop.UPower", PATH = "/org/freedesktop/UPower", DISPLAY = PATH + "/devices/DisplayDevice";
    private static final int LOW = 20, CLOSE = LOW + 5;
    private static final int TYPE_BATTERY = 2;   // UPower's device types and states (up-types.h)
    private static final int CHARGING = 1, DISCHARGING = 2, EMPTY = 3, FULLY_CHARGED = 4, PENDING_CHARGE = 5, PENDING_DISCHARGE = 6;

    /** What of HealthInfo the desktop tells. */
    static final class State {
        boolean present; int level = 100, status = BatteryManager.BATTERY_STATUS_UNKNOWN, plugged = BatteryManager.BATTERY_PLUGGED_AC;
        boolean same(State o) { return o != null && present == o.present && level == o.level && status == o.status && plugged == o.plugged; }
    }

    private static Dbus bus;
    private static State last;          // as last broadcast (mLastBroadcast*)
    private static boolean lowSent;     // mSentLowBatteryBroadcast
    private static int sequence;

    private static State read() {
        State s = new State();
        if (bus == null) return s;
        try {
            if (Boolean.TRUE.equals(bus.get(UPOWER, PATH, UPOWER, "OnBattery"))) s.plugged = 0;
            Map<String, Object> d = bus.getAll(UPOWER, DISPLAY, UPOWER + ".Device");
            if (((Number) d.get("Type")).intValue() != TYPE_BATTERY || !Boolean.TRUE.equals(d.get("IsPresent"))) return s;
            s.present = true;
            s.level = (int) Math.round(((Number) d.get("Percentage")).doubleValue());
            switch (((Number) d.get("State")).intValue()) {
                case CHARGING: s.status = BatteryManager.BATTERY_STATUS_CHARGING; break;
                case DISCHARGING: case EMPTY: case PENDING_DISCHARGE: s.status = BatteryManager.BATTERY_STATUS_DISCHARGING; break;
                case FULLY_CHARGED: s.status = BatteryManager.BATTERY_STATUS_FULL; break;
                case PENDING_CHARGE: s.status = BatteryManager.BATTERY_STATUS_NOT_CHARGING; break;
                default: break;
            }
        } catch (Dbus.Error | RuntimeException e) { /* no UPower (or no display device): mains power, no battery */ }
        return s;
    }

    /** Starts following the desktop's power state (once). */
    static void watch() {
        synchronized (Battery.class) {
            if (bus != null) return;
            try { bus = Dbus.system(); } catch (Dbus.Error e) { D.log("broker: battery: " + e.getMessage()); return; }
        }
        bus.subscribe(UPOWER, null, Dbus.PROPS, "PropertiesChanged", (p, i, m, a) -> update());
        bus.watch(UPOWER, false, present -> update());
        update();
    }

    /** ACTION_BATTERY_CHANGED as it is now (the sticky one a new receiver gets). */
    static Intent changed() {
        watch();
        synchronized (Battery.class) {
            if (last == null) last = read();
            return intent(last);
        }
    }

    private static Intent intent(State s) {
        return new Intent(Intent.ACTION_BATTERY_CHANGED).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY | Intent.FLAG_RECEIVER_REPLACE_PENDING)
                .putExtra(BatteryManager.EXTRA_SEQUENCE, sequence)
                .putExtra(BatteryManager.EXTRA_STATUS, s.status).putExtra(BatteryManager.EXTRA_PRESENT, s.present)
                .putExtra(BatteryManager.EXTRA_HEALTH, s.present ? BatteryManager.BATTERY_HEALTH_GOOD : BatteryManager.BATTERY_HEALTH_UNKNOWN)
                .putExtra(BatteryManager.EXTRA_LEVEL, s.level).putExtra(BatteryManager.EXTRA_SCALE, 100)
                .putExtra(BatteryManager.EXTRA_PLUGGED, s.plugged).putExtra(BatteryManager.EXTRA_TECHNOLOGY, "")
                .putExtra(BatteryManager.EXTRA_BATTERY_LOW, lowSent);
    }

    /** BatteryService.processValuesLocked for a new reading; sent outside the lock (BroadcastQueue.register asks changed()). */
    private static void update() {
        java.util.List<Intent> out = new java.util.ArrayList<>();
        synchronized (Battery.class) {
            State s = read(), old = last;
            if (s.same(old)) return;
            last = s;
            sequence++;
            if (old != null) {
                boolean plugged = s.plugged != 0, oldPlugged = old.plugged != 0;
                if (plugged != oldPlugged) out.add(once(plugged ? Intent.ACTION_POWER_CONNECTED : Intent.ACTION_POWER_DISCONNECTED));
                if (!plugged && s.status != BatteryManager.BATTERY_STATUS_UNKNOWN && s.level <= LOW && (oldPlugged || old.level > LOW)) {   // shouldSendBatteryLowLocked
                    lowSent = true;
                    out.add(once(Intent.ACTION_BATTERY_LOW));
                } else if (lowSent && s.level >= CLOSE) {
                    lowSent = false;
                    out.add(once(Intent.ACTION_BATTERY_OKAY));
                }
            }
            D.log("broker: battery level " + s.level + " status " + s.status + " plugged " + s.plugged + (s.present ? "" : " (no battery)"));
            out.add(0, intent(s));
        }
        BroadcastQueue.system(out.get(0), true, Integer.MAX_VALUE);
        for (Intent i : out.subList(1, out.size())) BroadcastQueue.system(i, false, Integer.MAX_VALUE);
    }

    private static Intent once(String action) { return new Intent(action).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT); }
}
