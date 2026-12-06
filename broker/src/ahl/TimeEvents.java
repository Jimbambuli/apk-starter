package ahl;

import android.content.Intent;
import android.os.SystemClock;

/**
 * AlarmManagerService's clock broadcasts: ACTION_TIME_TICK at every full minute (registered receivers only), ACTION_DATE_CHANGED
 * at local midnight, ACTION_TIME_CHANGED when the wall clock was set (its RTC timerfd is cancelled, Clock, as the kernel
 * tells AlarmManagerService; sent only for a jump of more than a second, as there) and ACTION_TIMEZONE_CHANGED when the
 * desktop's time zone changes (systemd-timedated's Timezone; every process updates its default zone first, as AMS does
 * with UPDATE_TIME_ZONE). Started by the first receiver of one of them (Broker.EVENTS on the alarm service).
 */
final class TimeEvents {
    static final String[] ACTIONS = {Intent.ACTION_TIME_TICK, Intent.ACTION_TIME_CHANGED, Intent.ACTION_DATE_CHANGED, Intent.ACTION_TIMEZONE_CHANGED};
    private static final String TIMEDATED = "org.freedesktop.timedate1", PATH = "/org/freedesktop/timedate1";
    private static boolean started, ticking;
    private static Clock.Timer midnight, nextTick;
    private static long lastRtc, lastElapsed;   // mLastTimeChangeClockTime, mLastTimeChangeRealtime
    private static Dbus bus;

    /** A receiver for action: the clock broadcasts from now on (TIME_TICK once one wants it). */
    static synchronized void start(String action) {
        if (Intent.ACTION_TIME_TICK.equals(action) && !ticking) { ticking = true; tick(); }
        if (started) return;
        started = true;
        lastRtc = System.currentTimeMillis(); lastElapsed = SystemClock.elapsedRealtime();
        Clock.onSet = TimeEvents::clockSet;
        scheduleDateChanged();
        try {
            bus = Dbus.system();
            bus.subscribe(TIMEDATED, PATH, Dbus.PROPS, "PropertiesChanged", (p, i, m, a) -> { if (a[1] instanceof java.util.Map) zone(((java.util.Map<?, ?>) a[1]).get("Timezone")); });
        } catch (Dbus.Error e) { D.log("broker: time zone: " + e.getMessage()); }
    }

    private static synchronized void tick() {
        if (nextTick != null) nextTick.cancel();
        long now = System.currentTimeMillis();
        nextTick = Clock.at(true, now - now % 60000 + 60000, () -> {
            send(new Intent(Intent.ACTION_TIME_TICK).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY | Intent.FLAG_RECEIVER_FOREGROUND
                    | Intent.FLAG_RECEIVER_VISIBLE_TO_INSTANT_APPS));
            tick();
        });
    }

    /** ClockReceiver.scheduleDateChangedEvent: at the next local midnight. */
    private static synchronized void scheduleDateChanged() {
        if (midnight != null) midnight.cancel();
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(System.currentTimeMillis());
        c.set(java.util.Calendar.HOUR_OF_DAY, 0); c.set(java.util.Calendar.MINUTE, 0); c.set(java.util.Calendar.SECOND, 0); c.set(java.util.Calendar.MILLISECOND, 0);
        c.add(java.util.Calendar.DAY_OF_MONTH, 1);
        midnight = Clock.at(true, c.getTimeInMillis(), () -> {
            send(new Intent(Intent.ACTION_DATE_CHANGED).addFlags(Intent.FLAG_RECEIVER_REPLACE_PENDING | Intent.FLAG_RECEIVER_VISIBLE_TO_INSTANT_APPS
                    | Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT));
            scheduleDateChanged();
        });
    }

    /** AlarmThread after TIME_CHANGED_MASK: a jump of the wall clock against elapsed time of more than a second. */
    private static void clockSet() {
        long rtc = System.currentTimeMillis(), elapsed = SystemClock.elapsedRealtime();
        synchronized (TimeEvents.class) {
            long expected = lastRtc + (elapsed - lastElapsed);
            if (Math.abs(rtc - expected) <= 1000) return;
            lastRtc = rtc; lastElapsed = elapsed;
        }
        D.log("broker: wall clock set");
        scheduleDateChanged();
        synchronized (TimeEvents.class) { if (ticking) tick(); }   // the next full minute of the new time
        send(new Intent(Intent.ACTION_TIME_CHANGED).addFlags(Intent.FLAG_RECEIVER_REPLACE_PENDING | Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT
                | Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND | Intent.FLAG_RECEIVER_VISIBLE_TO_INSTANT_APPS));
    }

    /** timedated's properties changed: a new time zone (AlarmManagerService.setTimeZoneImpl). */
    private static void zone(Object v) {
        if (!(v instanceof String) || ((String) v).isEmpty() || v.equals(Am.timeZone)) return;
        String z = (String) v;
        Am.timeZone = z;
        D.log("broker: time zone " + z);
        Am.timeZoneChanged();
        scheduleDateChanged();
        send(new Intent(Intent.ACTION_TIMEZONE_CHANGED).addFlags(Intent.FLAG_RECEIVER_REPLACE_PENDING | Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND
                | Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT | Intent.FLAG_RECEIVER_VISIBLE_TO_INSTANT_APPS).putExtra(Intent.EXTRA_TIMEZONE, z));
    }

    private static void send(Intent i) { BroadcastQueue.system(i, false, Integer.MAX_VALUE); }
}
