package probe;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Binder;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * JobScheduler ("jobscheduler") after JobSchedulerService: schedule checks as scheduleAsPackage (the job service exists in
 * the caller's package and requires BIND_JOB_SERVICE); a job becomes ready when its delay has passed and its constraints
 * hold, or its deadline has passed (JobStatus.isReady); then the broker binds the JobService as system (JobServiceContext:
 * BIND_AUTO_CREATE, the process is started on demand), calls startJob with JobParameters (the network for network
 * jobs) and its IJobCallback, and unbinds on jobFinished. Periodic jobs get their next window (interval/flex as
 * JobStatus.getRescheduleJobForPeriodic), reschedule=true backs off (linear/exponential, 30 s initial, 5 h max). The
 * 10-minute execution limit stops a job (stopJob). Constraints from the desktop: network (ConnectivityService of the
 * broker, re-checked on every network change), charging = UPower says not on battery (or no UPower);
 * battery-not-low and storage-not-low count as met; device-idle and content triggers never are (not modelled).
 * Not built: persisted jobs across broker restarts, quotas/standby buckets, expedited/user-initiated priority.
 */
final class Jobs extends android.app.job.IJobScheduler.Stub {
    static final long MAX_RUN_MS = 10 * 60 * 1000;

    final class Job {
        int uid, id; String pkg, ns; JobInfo info;
        long earliest, latest, backoffs;       // elapsed realtime ms; latest Long.MAX_VALUE: no deadline
        boolean running; Callback cb; android.app.job.IJobService service; JobParameters params; android.app.IServiceConnection conn; Clock.Timer timer; ScheduledFuture<?> limit;
        String key() { return Jobs.key(uid, ns, id); }
    }
    final Map<String, Job> jobs = new HashMap<>();   // uid|namespace|id

    Jobs() { super(Broker.ENF); Broker.PENDING.add(this::pending); }
    synchronized boolean pending() { return jobs.values().stream().anyMatch(j -> Broker.pm.byUid.containsKey(j.uid)); }
    synchronized boolean persisted() { return jobs.values().stream().anyMatch(j -> j.info.isPersisted() && Broker.pm.byUid.containsKey(j.uid)); }
    /** Schedule: as JobStore, times on the wall clock; those without setPersisted too (read again only in the same boot). */
    synchronized void save(List<byte[]> out) {
        long d = System.currentTimeMillis() - SystemClock.elapsedRealtime();
        for (Job j : jobs.values()) Schedule.marshal(out, "job " + j.id + " of " + j.pkg, p -> {
            p.writeInt(j.info.isPersisted() ? 1 : 0); p.writeInt(j.uid); p.writeString(j.pkg); p.writeString(j.ns); p.writeInt((int) j.backoffs);
            p.writeLong(j.earliest == 0 ? 0 : j.earliest + d); p.writeLong(j.latest == Long.MAX_VALUE ? j.latest : j.latest + d); j.info.writeToParcel(p, 0);
        });
    }
    void restore(android.os.Parcel p, boolean sameBoot) {
        Job j = new Job();
        if (p.readInt() == 0 && !sameBoot) return;
        long d = System.currentTimeMillis() - SystemClock.elapsedRealtime();
        j.uid = p.readInt(); j.pkg = p.readString(); j.ns = p.readString(); j.backoffs = p.readInt(); j.earliest = p.readLong(); j.latest = p.readLong();
        j.info = JobInfo.CREATOR.createFromParcel(p); j.id = j.info.getId();
        if (j.earliest != 0) j.earliest -= d;
        if (j.latest != Long.MAX_VALUE) j.latest -= d;
        Pm.Pkg k = Broker.pm.byName.get(j.pkg);
        if (k == null || !k.started || k.uid != j.uid) return;
        synchronized (this) { jobs.put(j.key(), j); }
        D.log("broker: job " + j.id + " of " + j.pkg + " taken over");
        Scheduling.TIMER.execute(() -> check(j));
    }
    synchronized void packages(java.util.Set<String> out) { for (Job j : jobs.values()) out.add(j.pkg); }
    @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    static String key(int uid, String ns, int id) { return uid + "|" + ns + "|" + id; }

    public int schedule(String ns, JobInfo job) {
        int uid = Binder.getCallingUid();
        Pm.Pkg k = Broker.pm.forUid(uid);
        ComponentName cn = job.getService();
        android.content.pm.ServiceInfo si = k == null || !cn.getPackageName().equals(k.name) ? null : Broker.pm.getServiceInfo(cn, 0, 0);
        if (si == null) throw new IllegalArgumentException("Tried to schedule job for non-existent component: " + cn);
        if (!android.Manifest.permission.BIND_JOB_SERVICE.equals(si.permission))
            throw new IllegalArgumentException("Scheduled service " + cn + " does not require android.permission.BIND_JOB_SERVICE permission");
        synchronized (this) {
            Job old = jobs.get(key(uid, ns, job.getId()));
            if (old != null) stop(old, "replaced");
            Job j = new Job();
            j.uid = uid; j.id = job.getId(); j.pkg = k.name; j.ns = ns; j.info = job;
            long now = SystemClock.elapsedRealtime();
            if (job.isPeriodic()) {   // JobStatus: first window [now + period - flex, now + period]
                j.latest = now + job.getIntervalMillis();
                j.earliest = j.latest - job.getFlexMillis();
            } else {
                j.earliest = job.getMinLatencyMillis() > 0 ? now + job.getMinLatencyMillis() : 0;
                j.latest = job.getMaxExecutionDelayMillis() > 0 ? now + job.getMaxExecutionDelayMillis() : Long.MAX_VALUE;
            }
            jobs.put(j.key(), j);
            D.log("broker: job " + j.id + " of " + k.name + " scheduled (" + cn.getShortClassName() + ", delay " + Math.max(0, j.earliest - now)
                    + " ms, network " + (job.getRequiredNetwork() != null) + (job.isPeriodic() ? ", every " + job.getIntervalMillis() + " ms" : "") + ")");
            check(j);
        }
        Schedule.changed();
        return JobScheduler.RESULT_SUCCESS;
    }
    public int enqueue(String ns, JobInfo job, android.app.job.JobWorkItem work) { return schedule(ns, job); }   // work items: not queued

    static boolean onBattery() {
        String r = HostNetwork.gdbus("--system", "--dest", "org.freedesktop.UPower", "--object-path", "/org/freedesktop/UPower",
                "--method", "org.freedesktop.DBus.Properties.Get", "org.freedesktop.UPower", "OnBattery");
        return r != null && r.contains("true");
    }
    /** The network a job may run on (JobStatus network constraint), null: unmet. */
    static Network network(JobInfo info) {
        android.net.NetworkRequest req = info.getRequiredNetwork();
        Connectivity c = Connectivity.service();
        c.use("jobs");
        Connectivity.Snap s = c.cur;
        if (s.net == null) return null;
        return req == null || req.canBeSatisfiedBy(s.caps) ? s.net : null;
    }
    /** Jobs changed: the broker may end without any, the network is followed while one needs it. */
    void changed() {
        Schedule.changed();
        Life.changed();
        for (Job j : jobs.values()) if (j.info.getRequiredNetwork() != null) return;
        Connectivity c = (Connectivity) Broker.SERVICES.get("connectivity");
        if (c != null) Scheduling.TIMER.execute(() -> { synchronized (this) { for (Job j : jobs.values()) if (j.info.getRequiredNetwork() != null) return; c.done("jobs"); } });
    }
    boolean constraintsMet(Job j) {
        JobInfo i = j.info;
        if (i.getRequiredNetwork() != null && network(i) == null) return false;
        if (i.isRequireCharging() && onBattery()) return false;
        if (i.isRequireDeviceIdle()) return false;
        if (i.getTriggerContentUris() != null) return false;
        return true;
    }
    /** JobStatus.isReady, then run; otherwise a timer for the next time change (delay over or deadline). */
    synchronized void check(Job j) {
        if (j.running || jobs.get(j.key()) != j) return;
        long now = SystemClock.elapsedRealtime();
        boolean deadline = now >= j.latest && !j.info.isPeriodic();
        if (now >= j.earliest && (constraintsMet(j) || deadline)) { start(j, deadline); return; }
        if (j.timer != null) j.timer.cancel();
        long next = now < j.earliest ? j.earliest : j.latest;
        if (next != Long.MAX_VALUE) j.timer = Clock.at(false, next, () -> check(j));
    }
    /** Network change (Connectivity): jobs waiting for a network are checked again. */
    synchronized void networkChanged() {
        for (Job j : new ArrayList<>(jobs.values())) if (j.info.getRequiredNetwork() != null) check(j);
    }

    /** JobServiceContext.executeRunnableJob: bind as system, then startJob when connected. */
    void start(Job j, boolean deadline) {
        j.running = true;
        j.cb = new Callback(j);
        final Network net = j.info.getRequiredNetwork() != null ? network(j.info) : null;
        final JobParameters p = new JobParameters(j.cb, j.ns, j.id, j.info.getExtras(), j.info.getTransientExtras(), j.info.getClipData(),
                j.info.getClipGrantFlags(), deadline, j.info.isExpedited(), j.info.isUserInitiated(), null, null, net);
        j.conn = new android.app.IServiceConnection.Stub() {
            public void connected(ComponentName name, IBinder service, android.app.IBinderSession session, boolean dead) {
                if (service == null) return;
                try {
                    D.log("broker: job " + j.id + " of " + j.pkg + " starting" + (net != null ? " on network " + net : ""));
                    synchronized (Jobs.this) { j.service = android.app.job.IJobService.Stub.asInterface(service); j.params = p; }
                    j.service.startJob(p);
                } catch (RemoteException e) { D.log("broker: job " + j.id + " startJob: " + e); finished(j, false); }
            }
        };
        long t = Binder.clearCallingIdentity();
        try {
            int r = ActiveServices.bind(new Intent().setComponent(j.info.getService()), null, j.conn,
                    Context.BIND_AUTO_CREATE | Context.BIND_NOT_FOREGROUND, null, "android", android.os.Process.SYSTEM_UID, android.os.Process.myPid());
            if (r != 1) { D.log("broker: job " + j.id + " of " + j.pkg + ": bind failed (" + r + ")"); j.running = false; return; }
        } finally { Binder.restoreCallingIdentity(t); }
        j.limit = Scheduling.TIMER.schedule(() -> stop(j, "timeout"), MAX_RUN_MS, TimeUnit.MILLISECONDS);
    }
    /** stopJob (cancel, replaced, timeout); the app answers with acknowledgeStopMessage. */
    synchronized void stop(Job j, String why) {
        if (!j.running) return;
        D.log("broker: job " + j.id + " of " + j.pkg + " stopped (" + why + ")");
        if (j.service != null) try { j.service.stopJob(j.params); } catch (RemoteException e) { /* gone */ }
        finished(j, false);
    }
    /** End of a run: unbind; periodic jobs get their next window, reschedule=true a backoff; otherwise the job is done. */
    synchronized void finished(Job j, boolean reschedule) {
        if (!j.running) return;
        j.running = false;
        if (j.limit != null) j.limit.cancel(false);
        ActiveServices.unbind(j.conn);
        if (jobs.get(j.key()) != j) return;
        long now = SystemClock.elapsedRealtime();
        if (reschedule) {   // JobSchedulerService.getRescheduleJobForFailureLocked
            j.backoffs++;
            long b = j.info.getInitialBackoffMillis();
            long delay = j.info.getBackoffPolicy() == JobInfo.BACKOFF_POLICY_LINEAR ? b * j.backoffs : b << Math.min(30, j.backoffs - 1);
            j.earliest = now + Math.min(delay, JobInfo.MAX_BACKOFF_DELAY_MILLIS);
            D.log("broker: job " + j.id + " of " + j.pkg + " rescheduled in " + (j.earliest - now) + " ms");
            check(j);
            Schedule.changed();
        } else if (j.info.isPeriodic()) {   // getRescheduleJobForPeriodic
            j.backoffs = 0;
            j.latest = Math.max(now, j.latest) + j.info.getIntervalMillis();
            j.earliest = j.latest - j.info.getFlexMillis();
            check(j);
            Schedule.changed();
        } else { jobs.remove(j.key()); changed(); }
    }

    /** IJobCallback of one run (JobServiceContext.JobCallback): only the job's own uid may answer. */
    final class Callback extends android.app.job.IJobCallback.Stub {
        final Job j;
        Callback(Job j) { this.j = j; }
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        void own() { if (Binder.getCallingUid() != j.uid) throw new SecurityException("uid " + Binder.getCallingUid() + " is not the job's"); }
        public void acknowledgeStartMessage(int jobId, boolean ongoing) {
            own();
            if (!ongoing) { D.log("broker: job " + jobId + " of " + j.pkg + " done in onStartJob"); finished(j, false); }
        }
        public void acknowledgeStopMessage(int jobId, boolean reschedule) { own(); }
        public android.app.job.JobWorkItem dequeueWork(int jobId) { own(); return null; }
        public boolean completeWork(int jobId, int workId) { own(); return false; }
        public void jobFinished(int jobId, boolean reschedule) {
            own();
            D.log("broker: job " + jobId + " of " + j.pkg + " finished" + (reschedule ? " (reschedule)" : ""));
            finished(j, reschedule);
        }
    }

    public synchronized void cancel(String ns, int id) {
        Job j = jobs.remove(key(Binder.getCallingUid(), ns, id));
        if (j != null) { if (j.timer != null) j.timer.cancel(); stop(j, "cancelled"); changed(); }
    }
    public synchronized void cancelAll() { cancelWhere(Binder.getCallingUid() + "|"); }
    public synchronized void cancelAllInNamespace(String ns) { cancelWhere(Binder.getCallingUid() + "|" + ns + "|"); }
    void cancelWhere(String prefix) {
        for (Job j : new ArrayList<>(jobs.values())) if (j.key().startsWith(prefix)) {
            jobs.remove(j.key()); if (j.timer != null) j.timer.cancel(); stop(j, "cancelled");
        }
        changed();
    }
    public synchronized Map<String, android.content.pm.ParceledListSlice<JobInfo>> getAllPendingJobs() {
        Map<String, List<JobInfo>> m = new HashMap<>();
        int uid = Binder.getCallingUid();
        for (Job j : jobs.values()) if (j.uid == uid) m.computeIfAbsent(j.ns, x -> new ArrayList<>()).add(j.info);
        Map<String, android.content.pm.ParceledListSlice<JobInfo>> out = new HashMap<>();
        for (Map.Entry<String, List<JobInfo>> e : m.entrySet()) out.put(e.getKey(), new android.content.pm.ParceledListSlice<>(e.getValue()));
        return out;
    }
    public synchronized android.content.pm.ParceledListSlice<JobInfo> getAllPendingJobsInNamespace(String ns) {
        List<JobInfo> l = new ArrayList<>();
        int uid = Binder.getCallingUid();
        for (Job j : jobs.values()) if (j.uid == uid && java.util.Objects.equals(j.ns, ns)) l.add(j.info);
        return new android.content.pm.ParceledListSlice<>(l);
    }
    public synchronized JobInfo getPendingJob(String ns, int id) { Job j = jobs.get(key(Binder.getCallingUid(), ns, id)); return j == null ? null : j.info; }
    public synchronized int getPendingJobReason(String ns, int id) {
        Job j = jobs.get(key(Binder.getCallingUid(), ns, id));
        if (j == null) return JobScheduler.PENDING_JOB_REASON_INVALID_JOB_ID;
        if (j.running) return JobScheduler.PENDING_JOB_REASON_EXECUTING;
        if (SystemClock.elapsedRealtime() < j.earliest) return JobScheduler.PENDING_JOB_REASON_CONSTRAINT_MINIMUM_LATENCY;
        if (j.info.getRequiredNetwork() != null && network(j.info) == null) return JobScheduler.PENDING_JOB_REASON_CONSTRAINT_CONNECTIVITY;
        if (j.info.isRequireDeviceIdle()) return JobScheduler.PENDING_JOB_REASON_CONSTRAINT_DEVICE_IDLE;
        if (j.info.isRequireCharging()) return JobScheduler.PENDING_JOB_REASON_CONSTRAINT_CHARGING;
        return JobScheduler.PENDING_JOB_REASON_UNDEFINED;
    }
    public synchronized List<JobInfo> getStartedJobs() {
        List<JobInfo> l = new ArrayList<>();
        for (Job j : jobs.values()) if (j.running && j.uid == Binder.getCallingUid()) l.add(j.info);
        return l;
    }
    public boolean canRunUserInitiatedJobs(String pkg) { return false; }
}
