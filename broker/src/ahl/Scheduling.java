package ahl;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.RemoteException;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** AlarmManager ("alarm") and AppWidgetService ("appwidget") of the broker (JobScheduler: Jobs). */
final class Scheduling {
    static final java.util.concurrent.ScheduledExecutorService TIMER =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "alarm"));

    /** The caller's package (NotificationManagerService-style check): apps may only act for themselves. */
    static Pm.Pkg own(String pkg) {
        int uid = Binder.getCallingUid();
        Pm.Pkg k = Broker.pm.byName.get(pkg);
        if (android.os.UserHandle.getAppId(uid) >= android.os.Process.FIRST_APPLICATION_UID && (k == null || android.os.UserHandle.getAppId(uid) != k.uid))
            throw new SecurityException("Package " + pkg + " does not belong to " + uid);
        return k;
    }

    /**
     * AlarmManagerService: alarms fire their PendingIntent (as its creator, EXTRA_ALARM_COUNT) or IAlarmListener at the
     * trigger time (RTC: wall clock, ELAPSED: since boot), repeating ones again after their interval. Batching/windows,
     * doze and wake-ups are not modelled (an alarm due while the desktop was suspended fires when it resumes, Clock); exact alarms need USE_EXACT_ALARM or a
     * requested SCHEDULE_EXACT_ALARM (its app op is taken as allowed).
     */
    static final class Alarms extends android.app.IAlarmManager.Stub implements Broker.Receives {
        /** A receiver of the clock broadcasts (TimeEvents). */
        public void receiver(String action, int uid) { TimeEvents.start(action); }
        static final class Alarm {
            String pkg; int type; long when, interval; PendingIntent op; android.app.IAlarmListener listener;
            AlarmManager.AlarmClockInfo clock; Clock.Timer f; int count, pid;   // pid: the listener's process
        }
        final List<Alarm> alarms = new ArrayList<>();
        Alarms() {
            super(Broker.ENF);
            Broker.PENDING.add(() -> { synchronized (this) { return alarms.stream().anyMatch(a -> Broker.pm.byName.containsKey(a.pkg)); } });
            // AlarmManagerService.mListenerDeathRecipient
            Broker.ON_PROCESS_DIED.add((uid, pid, last) -> { synchronized (this) { alarms.removeIf(a -> { boolean m = a.listener != null && a.pid == pid; if (m) a.f.cancel(); return m; }); } });
        }
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        /** ... or isExemptFromExactAlarmPermissionNoLock: a core uid or a package of the system's power save allowlist
         *  (SystemConfig allow-in-power-save, e.g. the calendar provider) */
        boolean exactAllowed(Pm.Pkg k) {
            return k != null && (k.granted.contains(android.Manifest.permission.USE_EXACT_ALARM)
                    || k.p.requestedPermissions.contains(android.Manifest.permission.SCHEDULE_EXACT_ALARM)
                    || android.os.UserHandle.isCore(k.uid) || com.android.server.SystemConfig.getInstance().getAllowInPowerSave().contains(k.name));
        }
        public void set(String pkg, int type, long when, long window, long interval, int flags, PendingIntent op,
                android.app.IAlarmListener listener, String tag, android.os.WorkSource ws, AlarmManager.AlarmClockInfo clock) {
            Pm.Pkg k = own(pkg);
            if ((op == null) == (listener == null)) throw new IllegalArgumentException("Alarm must have exactly one of operation or listener");
            if ((window == AlarmManager.WINDOW_EXACT || clock != null) && !exactAllowed(k) && k != null)
                throw new SecurityException("Caller " + pkg + " needs to hold " + android.Manifest.permission.SCHEDULE_EXACT_ALARM + " or "
                        + android.Manifest.permission.USE_EXACT_ALARM + " to set exact alarms.");
            synchronized (this) {
                remove(op, listener);
                Alarm a = new Alarm();
                a.pkg = pkg; a.type = type; a.when = when; a.interval = interval; a.op = op; a.listener = listener; a.clock = clock; a.pid = Binder.getCallingPid();
                alarms.add(a);
                arm(a);
                Schedule.changed();
                D.log("broker: alarm of " + pkg + " type " + type + " in " + (a.when - now(type)) + " ms" + (interval > 0 ? " every " + interval + " ms" : ""));
            }
        }
        /** Packages whose alarms are not a listener's (those end with their process). */
        synchronized void packages(java.util.Set<String> out) { for (Alarm a : alarms) if (a.op != null) out.add(a.pkg); }
        /** Schedule: the alarms with a PendingIntent, each in a parcel of its own (one that cannot be marshalled is left out). */
        synchronized void save(List<byte[]> out) {
            for (Alarm a : alarms) {
                PendingIntents.Pir r = a.op == null ? null : PendingIntents.pir(a.op.getTarget());
                if (r == null || r.key.activity != null) continue;
                Schedule.marshal(out, "alarm of " + a.pkg, p -> {
                    p.writeString(a.pkg); p.writeInt(a.type); p.writeLong(a.when); p.writeLong(a.interval); p.writeLong(a.clock == null ? -1 : a.clock.getTriggerTime());
                    PendingIntents.Key k = r.key;
                    p.writeInt(k.type); p.writeString(k.pkg); p.writeString(k.who); p.writeInt(k.requestCode); p.writeTypedArray(k.allIntents, 0);
                    p.writeStringArray(k.allResolvedTypes); p.writeInt(k.flags); p.writeInt(r.uid);
                });
            }
        }
        void restore(android.os.Parcel p) {
            Alarm a = new Alarm();
            a.pkg = p.readString(); a.type = p.readInt(); a.when = p.readLong(); a.interval = p.readLong();
            long clock = p.readLong();
            if (clock >= 0) a.clock = new AlarmManager.AlarmClockInfo(clock, null);
            int type = p.readInt(); String pkg = p.readString(), who = p.readString(); int code = p.readInt();
            Intent[] in = p.createTypedArray(Intent.CREATOR); String[] types = p.createStringArray(); int flags = p.readInt(), uid = p.readInt();
            Pm.Pkg k = Broker.pm.byName.get(a.pkg), c = Broker.pm.byName.get(pkg);
            if (k == null || !k.started || c == null || c.uid != uid) return;   // removed or stopped meanwhile
            a.op = new PendingIntent(PendingIntents.get(type, pkg, null, who, code, in, types, flags, null, 0, uid));
            synchronized (this) { alarms.add(a); arm(a); }
            D.log("broker: alarm of " + a.pkg + " taken over, in " + (a.when - now(a.type)) + " ms");
        }
        static long now(int type) {
            return rtc(type) ? System.currentTimeMillis() : SystemClock.elapsedRealtime();
        }
        void arm(Alarm a) { a.f = Clock.at(rtc(a.type), a.when, () -> fire(a)); }
        static boolean rtc(int type) { return type == AlarmManager.RTC || type == AlarmManager.RTC_WAKEUP; }
        void fire(Alarm a) {
            synchronized (this) {
                if (!alarms.contains(a)) return;
                if (a.interval > 0) { a.when += a.interval * Math.max(1, (now(a.type) - a.when) / a.interval + 1); arm(a); }
                else alarms.remove(a);
            }
            Schedule.changed();
            if (a.interval <= 0) Life.changed();
            try {
                if (a.op != null) {
                    PendingIntents.Pir r = PendingIntents.pir(a.op.getTarget());
                    if (r != null) r.sendInner(0, new Intent().putExtra(Intent.EXTRA_ALARM_COUNT, 1), null, null, null, null);
                } else a.listener.doAlarm(new android.app.IAlarmCompleteListener.Stub() { public void alarmComplete(android.os.IBinder who) {} });
            } catch (RemoteException | RuntimeException e) { D.log("broker: alarm of " + a.pkg + ": " + e); }
        }
        boolean same(Alarm a, PendingIntent op, android.app.IAlarmListener l) {
            return op != null ? a.op != null && a.op.getTarget().asBinder() == op.getTarget().asBinder()
                    : l != null && a.listener != null && a.listener.asBinder() == l.asBinder();
        }
        public synchronized void remove(PendingIntent op, android.app.IAlarmListener l) {
            alarms.removeIf(a -> { boolean m = same(a, op, l); if (m) a.f.cancel(); return m; });
            Schedule.changed();
            Life.changed();
        }
        public void removeAll(String pkg) { own(pkg); forget(pkg); }
        synchronized void forget(String pkg) {
            alarms.removeIf(a -> { boolean m = a.pkg.equals(pkg); if (m) a.f.cancel(); return m; });
            Schedule.changed();
            Life.changed();
        }
        public synchronized AlarmManager.AlarmClockInfo getNextAlarmClock(int userId) {
            AlarmManager.AlarmClockInfo n = null;
            for (Alarm a : alarms) if (a.clock != null && (n == null || a.clock.getTriggerTime() < n.getTriggerTime())) n = a.clock;
            return n;
        }
        public boolean canScheduleExactAlarms(String pkg) { return exactAllowed(own(pkg)); }
        public boolean hasScheduleExactAlarm(String pkg, int userId) {
            Pm.Pkg k = Broker.pm.byName.get(pkg);
            return k != null && k.p.requestedPermissions.contains(android.Manifest.permission.SCHEDULE_EXACT_ALARM);
        }
        public long getNextWakeFromIdleTime() { return Long.MAX_VALUE; }
        public int getConfigVersion() { return 0; }
        public boolean setTime(long millis) { throw new SecurityException("setTime: neither user " + Binder.getCallingUid() + " nor current process has android.permission.SET_TIME."); }
        public void setTimeZone(String z) { throw new SecurityException("setTimeZone: neither user " + Binder.getCallingUid() + " nor current process has android.permission.SET_TIME_ZONE."); }
    }

    /**
     * AppWidgetService without a widget host: the desktop places no widgets, so every provider has no widget ids and
     * updates for unknown ids are ignored (as AppWidgetServiceImpl does for ids that are not the caller's).
     */
    static final class Widgets extends com.android.internal.appwidget.IAppWidgetService.Stub {
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public int[] getAppWidgetIds(android.content.ComponentName provider) { Broker.who("appwidget.getAppWidgetIds"); return new int[0]; }
        public int[] getAppWidgetIdsForHost(String pkg, int hostId) { return new int[0]; }
        public void updateAppWidgetIds(String pkg, int[] ids, android.widget.RemoteViews v) {}
        public void partiallyUpdateAppWidgetIds(String pkg, int[] ids, android.widget.RemoteViews v) {}
        public void updateAppWidgetProvider(android.content.ComponentName provider, android.widget.RemoteViews v) {}
        public void notifyAppWidgetViewDataChanged(String pkg, int[] ids, int viewId) {}
        public android.os.Bundle getAppWidgetOptions(String pkg, int id) { return android.os.Bundle.EMPTY; }
        public android.content.pm.ParceledListSlice getInstalledProvidersForProfile(int cat, int profile, String pkg) {
            return new android.content.pm.ParceledListSlice<>(new ArrayList<android.appwidget.AppWidgetProviderInfo>());
        }
        public android.appwidget.AppWidgetProviderInfo getAppWidgetInfo(String pkg, int id) { return null; }
        public boolean isRequestPinAppWidgetSupported() { return false; }
        /** AppWidgetServiceImpl.computeMaximumWidgetBitmapMemory: 1.5 screens of 4 bytes per pixel (the display stand-in of
         *  Am.config, the desktop's output). */
        public int getMaxBitmapMemory() {
            android.graphics.Rect b = Am.config().windowConfiguration.getBounds();
            return 6 * b.width() * b.height();
        }
        /** No widget providers are bound here (no host), so there is no provider state to keep. */
        public void notifyProviderInheritance(android.content.ComponentName[] names) {}
    }
}
