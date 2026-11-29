package probe;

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
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** AlarmManager ("alarm") and JobScheduler ("jobscheduler") of the broker. */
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
     * doze and wake-ups are not modelled (the desktop does not suspend the broker); exact alarms need USE_EXACT_ALARM or a
     * requested SCHEDULE_EXACT_ALARM (its app op is taken as allowed).
     */
    static final class Alarms extends android.app.IAlarmManager.Stub {
        static final class Alarm {
            String pkg; int type; long when, interval; PendingIntent op; android.app.IAlarmListener listener;
            AlarmManager.AlarmClockInfo clock; ScheduledFuture<?> f; int count;
        }
        final List<Alarm> alarms = new ArrayList<>();
        Alarms() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        boolean exactAllowed(Pm.Pkg k) {
            return k != null && (k.granted.contains(android.Manifest.permission.USE_EXACT_ALARM)
                    || k.p.requestedPermissions.contains(android.Manifest.permission.SCHEDULE_EXACT_ALARM));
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
                a.pkg = pkg; a.type = type; a.when = when; a.interval = interval; a.op = op; a.listener = listener; a.clock = clock;
                alarms.add(a);
                arm(a);
                D.log("broker: alarm of " + pkg + " type " + type + " in " + (a.when - now(type)) + " ms" + (interval > 0 ? " every " + interval + " ms" : ""));
            }
        }
        static long now(int type) {
            return type == AlarmManager.RTC || type == AlarmManager.RTC_WAKEUP ? System.currentTimeMillis() : SystemClock.elapsedRealtime();
        }
        void arm(Alarm a) { a.f = TIMER.schedule(() -> fire(a), Math.max(0, a.when - now(a.type)), TimeUnit.MILLISECONDS); }
        void fire(Alarm a) {
            synchronized (this) {
                if (!alarms.contains(a)) return;
                if (a.interval > 0) { a.when += a.interval * Math.max(1, (now(a.type) - a.when) / a.interval + 1); arm(a); }
                else alarms.remove(a);
            }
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
            alarms.removeIf(a -> { boolean m = same(a, op, l); if (m) a.f.cancel(false); return m; });
        }
        public synchronized void removeAll(String pkg) {
            own(pkg);
            alarms.removeIf(a -> { boolean m = a.pkg.equals(pkg); if (m) a.f.cancel(false); return m; });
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
     * JobScheduler (JobSchedulerService.scheduleAsPackage checks): jobs are validated (the job service exists in the app
     * and requires BIND_JOB_SERVICE) and kept per uid and namespace. Running them (binding the JobService when
     * constraints are met) is not built: they stay pending.
     */
    static final class Jobs extends android.app.job.IJobScheduler.Stub {
        final Map<String, android.app.job.JobInfo> jobs = new HashMap<>();   // uid|namespace|id
        Jobs() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        static String key(String ns, int id) { return Binder.getCallingUid() + "|" + ns + "|" + id; }
        public int schedule(String ns, android.app.job.JobInfo job) {
            int uid = Binder.getCallingUid();
            Pm.Pkg k = Broker.pm.forUid(uid);
            android.content.ComponentName cn = job.getService();
            android.content.pm.ServiceInfo si = k == null || !cn.getPackageName().equals(k.name) ? null : Broker.pm.getServiceInfo(cn, 0, 0);
            if (si == null) throw new IllegalArgumentException("Tried to schedule job for non-existent component: " + cn);
            if (!android.Manifest.permission.BIND_JOB_SERVICE.equals(si.permission))
                throw new IllegalArgumentException("Scheduled service " + cn + " does not require android.permission.BIND_JOB_SERVICE permission");
            synchronized (this) { jobs.put(key(ns, job.getId()), job); }
            D.log("broker: job " + job.getId() + " of " + k.name + " scheduled (" + cn.getShortClassName() + "; not run: job execution not built)");
            return android.app.job.JobScheduler.RESULT_SUCCESS;
        }
        public int enqueue(String ns, android.app.job.JobInfo job, android.app.job.JobWorkItem work) { return schedule(ns, job); }
        public synchronized void cancel(String ns, int id) { jobs.remove(key(ns, id)); }
        public synchronized void cancelAll() { String p = Binder.getCallingUid() + "|"; jobs.keySet().removeIf(x -> x.startsWith(p)); }
        public synchronized void cancelAllInNamespace(String ns) { String p = Binder.getCallingUid() + "|" + ns + "|"; jobs.keySet().removeIf(x -> x.startsWith(p)); }
        public synchronized Map<String, android.content.pm.ParceledListSlice<android.app.job.JobInfo>> getAllPendingJobs() {
            Map<String, List<android.app.job.JobInfo>> m = new HashMap<>();
            String p = Binder.getCallingUid() + "|";
            for (Map.Entry<String, android.app.job.JobInfo> e : jobs.entrySet()) if (e.getKey().startsWith(p)) {
                String ns = e.getKey().split("\\|", -1)[1];
                m.computeIfAbsent(ns.equals("null") ? null : ns, x -> new ArrayList<>()).add(e.getValue());
            }
            Map<String, android.content.pm.ParceledListSlice<android.app.job.JobInfo>> out = new HashMap<>();
            for (Map.Entry<String, List<android.app.job.JobInfo>> e : m.entrySet()) out.put(e.getKey(), new android.content.pm.ParceledListSlice<>(e.getValue()));
            return out;
        }
        public synchronized android.content.pm.ParceledListSlice<android.app.job.JobInfo> getAllPendingJobsInNamespace(String ns) {
            List<android.app.job.JobInfo> l = new ArrayList<>();
            String p = Binder.getCallingUid() + "|" + ns + "|";
            for (Map.Entry<String, android.app.job.JobInfo> e : jobs.entrySet()) if (e.getKey().startsWith(p)) l.add(e.getValue());
            return new android.content.pm.ParceledListSlice<>(l);
        }
        public synchronized android.app.job.JobInfo getPendingJob(String ns, int id) { return jobs.get(key(ns, id)); }
        public int getPendingJobReason(String ns, int id) { return android.app.job.JobScheduler.PENDING_JOB_REASON_UNDEFINED; }
        public List<android.app.job.JobInfo> getStartedJobs() { return new ArrayList<>(); }
        public boolean canRunUserInitiatedJobs(String pkg) { return false; }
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
    }
}
