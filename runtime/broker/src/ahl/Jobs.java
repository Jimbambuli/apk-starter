package ahl;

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
 * Jobs outlive the broker (Schedule). A job of a package that has no window while others have one waits as in
 * maybeQueueReadyJobsForExecutionLocked (batched, at most BATCH_MS), so that no process of it comes between an app's
 * start and its work. The system's own jobs (package "android", services of framework-res' manifest, scheduled by the
 * services of services.jar here) run in the broker, as in system_server. Not built: quotas/standby buckets,
 * expedited/user-initiated priority.
 */
final class Jobs extends android.app.job.IJobScheduler.Stub {
    static final long MAX_RUN_MS = 10 * 60 * 1000, BATCH_MS = 31 * 60 * 1000;   // MAX_NON_ACTIVE_JOB_BATCH_DELAY_MS

    final class Job {
        int uid, id, src; String pkg, ns; JobInfo info;   // src: the uid the job is for (scheduleAsPackage), else uid
        long earliest, latest, backoffs;       // elapsed realtime ms; latest Long.MAX_VALUE: no deadline
        long waits;                            // ready since then, batched
        android.app.Service local;            // a job service of the system, made here
        final List<android.app.job.JobWorkItem> pendingWork = new ArrayList<>(), executingWork = new ArrayList<>();   // JobStatus
        int nextWorkId = 1;
        boolean running; Callback cb; android.app.job.IJobService service; JobParameters params; android.app.IServiceConnection conn; Clock.Timer timer; ScheduledFuture<?> limit;
        String key() { return Jobs.key(uid, ns, id); }
    }
    final Map<String, Job> jobs = new HashMap<>();   // uid|namespace|id

    Jobs() { super(Broker.ENF); Broker.PENDING.add(this::pending); }
    /** The broker stays (and starts with the session) for the jobs of installed apps; the system image's apps' (the
     *  PermissionController's housekeeping once it ran) run while it runs anyway: only what is needed stays in memory. */
    private static boolean holds(Job j) { Pm.Pkg k = Broker.pm.byUid.get(j.uid); return k != null && !k.priv; }
    synchronized boolean pending() { return jobs.values().stream().anyMatch(Jobs::holds); }
    synchronized boolean persisted() { return jobs.values().stream().anyMatch(j -> j.info.isPersisted() && holds(j)); }
    /** Schedule: as JobStore, times on the wall clock; those without setPersisted too (read again only in the same boot). */
    synchronized void save(List<byte[]> out) {
        long d = System.currentTimeMillis() - SystemClock.elapsedRealtime();
        for (Job j : jobs.values()) Schedule.marshal(out, "job " + j.id + " of " + j.pkg, p -> {
            p.writeInt(j.info.isPersisted() ? 1 : 0); p.writeInt(j.uid); p.writeString(j.pkg); p.writeString(j.ns); p.writeInt((int) j.backoffs);
            p.writeLong(j.earliest == 0 ? 0 : j.earliest + d); p.writeLong(j.latest == Long.MAX_VALUE ? j.latest : j.latest + d); 
            if (j.info.isPersisted()) writePersisted(p, j.info); else j.info.writeToParcel(p, 0);
        });
    }
    /** A persisted job's record does not depend on the framework (JobStore: XML); content triggers cannot be persisted. */
    private static void writePersisted(android.os.Parcel p, JobInfo i) {
        java.io.ByteArrayOutputStream x = new java.io.ByteArrayOutputStream();
        try { i.getExtras().writeToStream(x); } catch (java.io.IOException e) { throw new IllegalArgumentException(e); }
        android.net.NetworkRequest n = i.getRequiredNetwork();
        p.writeInt(i.getId()); p.writeString(i.getService().flattenToString()); p.writeByteArray(x.toByteArray());
        p.writeIntArray(n == null ? null : n.getCapabilities()); p.writeIntArray(n == null ? null : n.getTransportTypes());
        p.writeLongArray(new long[] {i.isRequireCharging() ? 1 : 0, i.isRequireBatteryNotLow() ? 1 : 0, i.isRequireDeviceIdle() ? 1 : 0, i.isRequireStorageNotLow() ? 1 : 0,
                i.isPeriodic() ? i.getIntervalMillis() : 0, i.getFlexMillis(), i.getMinLatencyMillis(), i.getMaxExecutionDelayMillis(), 
                i.getInitialBackoffMillis() == JobInfo.DEFAULT_INITIAL_BACKOFF_MILLIS && i.getBackoffPolicy() == JobInfo.DEFAULT_BACKOFF_POLICY ? 0 : i.getInitialBackoffMillis(), i.getBackoffPolicy(),
                i.getPriority(), i.isPrefetch() ? 1 : 0, i.isExpedited() ? 1 : 0, i.getEstimatedNetworkDownloadBytes(), i.getEstimatedNetworkUploadBytes()});
    }
    private static JobInfo readPersisted(android.os.Parcel p) {
        JobInfo.Builder b = new JobInfo.Builder(p.readInt(), ComponentName.unflattenFromString(p.readString())).setPersisted(true);
        try { b.setExtras(android.os.PersistableBundle.readFromStream(new java.io.ByteArrayInputStream(p.createByteArray()))); } catch (java.io.IOException e) { throw new IllegalArgumentException(e); }
        int[] caps = p.createIntArray(), transports = p.createIntArray();
        long[] v = p.createLongArray();
        if (caps != null) {
            android.net.NetworkRequest.Builder n = new android.net.NetworkRequest.Builder().clearCapabilities();
            for (int c : caps) n.addCapability(c);
            for (int t : transports) n.addTransportType(t);
            b.setRequiredNetwork(n.build()).setEstimatedNetworkBytes(v[13], v[14]);
        }
        b.setRequiresCharging(v[0] != 0).setRequiresBatteryNotLow(v[1] != 0).setRequiresDeviceIdle(v[2] != 0).setRequiresStorageNotLow(v[3] != 0).setPrefetch(v[11] != 0).setExpedited(v[12] != 0).setPriority((int) v[10]);
        if (v[4] != 0) b.setPeriodic(v[4], v[5]);
        else { if (v[6] != 0) b.setMinimumLatency(v[6]); if (v[7] != 0) b.setOverrideDeadline(v[7]); }
        if (v[8] != 0) b.setBackoffCriteria(v[8], (int) v[9]);
        return b.build();
    }
    void restore(android.os.Parcel p, boolean sameBoot) {
        Job j = new Job();
        boolean persisted = p.readInt() != 0;
        if (!persisted && !sameBoot) return;
        long d = System.currentTimeMillis() - SystemClock.elapsedRealtime();
        j.uid = j.src = p.readInt(); j.pkg = p.readString(); j.ns = p.readString(); j.backoffs = p.readInt(); j.earliest = p.readLong(); j.latest = p.readLong();
        j.info = persisted ? readPersisted(p) : JobInfo.CREATOR.createFromParcel(p); j.id = j.info.getId();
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

    public int schedule(String ns, JobInfo job) { return schedule(ns, job, Binder.getCallingUid()); }
    int schedule(String ns, JobInfo job, int src) {
        int uid = Binder.getCallingUid();
        boolean system = uid == android.os.Process.myUid() || android.os.UserHandle.getAppId(uid) == android.os.Process.SYSTEM_UID;
        Pm.Pkg k = system ? null : Broker.pm.forUid(uid);
        String pkg = system ? "android" : k == null ? null : k.name;
        ComponentName cn = job.getService();
        android.content.pm.ServiceInfo si = pkg == null || !cn.getPackageName().equals(pkg) ? null : Broker.pm.getServiceInfo(cn, 0, 0);
        if (si == null) throw new IllegalArgumentException("Tried to schedule job for non-existent component: " + cn);
        if (!android.Manifest.permission.BIND_JOB_SERVICE.equals(si.permission))
            throw new IllegalArgumentException("Scheduled service " + cn + " does not require android.permission.BIND_JOB_SERVICE permission");
        synchronized (this) {
            Job old = jobs.get(key(uid, ns, job.getId()));
            if (old != null) stop(old, "replaced");
            Job j = new Job();
            j.uid = uid; j.src = src; j.id = job.getId(); j.pkg = pkg; j.ns = ns; j.info = job;
            long now = SystemClock.elapsedRealtime();
            if (job.isPeriodic()) {   // JobStatus: first window [now + period - flex, now + period]
                j.latest = now + job.getIntervalMillis();
                j.earliest = j.latest - job.getFlexMillis();
            } else {
                j.earliest = job.getMinLatencyMillis() > 0 ? now + job.getMinLatencyMillis() : 0;
                j.latest = job.getMaxExecutionDelayMillis() > 0 ? now + job.getMaxExecutionDelayMillis() : Long.MAX_VALUE;
            }
            jobs.put(j.key(), j);
            D.log("broker: job " + j.id + " of " + pkg + " scheduled (" + cn.getShortClassName() + ", delay " + Math.max(0, j.earliest - now)
                    + " ms, network " + (job.getRequiredNetwork() != null) + (job.isPeriodic() ? ", every " + job.getIntervalMillis() + " ms" : "") + ")");
            check(j);
        }
        Schedule.changed();
        return JobScheduler.RESULT_SUCCESS;
    }
    /** As JobSchedulerService.scheduleAsPackage with work: added to the job of that id if its JobInfo is the same (also
     *  while it runs: dequeueWork hands it out), else a new job replacing it, with the work (JobStatus.enqueueWorkLocked;
     *  Uri grants of the work's intent: not built). */
    public int enqueue(String ns, JobInfo job, android.app.job.JobWorkItem work) {
        if (work == null) throw new NullPointerException("work is null");
        synchronized (this) {
            Job old = jobs.get(key(Binder.getCallingUid(), ns, job.getId()));
            if (old != null && old.info.equals(job)) { enqueueWork(old, work); return JobScheduler.RESULT_SUCCESS; }
            int r = schedule(ns, job);
            enqueueWork(jobs.get(key(Binder.getCallingUid(), ns, job.getId())), work);
            return r;
        }
    }
    static void enqueueWork(Job j, android.app.job.JobWorkItem work) { work.setWorkId(j.nextWorkId++); j.pendingWork.add(work); }
    /** JobSchedulerService.scheduleAsPackage: only with UPDATE_DEVICE_STATS (DownloadProvider for the app of a download); the
     *  job is the caller's; it is for the other package (JobStatus.sourceUid): batched as that one's (its window), quotas not modelled. */
    public int scheduleAsPackage(String ns, JobInfo job, String pkg, int userId, String tag) {
        if (pkg == null) throw new NullPointerException("Must specify a package for scheduleAsPackage()");
        if (Am.checkComponentPermission(android.Manifest.permission.UPDATE_DEVICE_STATS, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("Caller uid " + Binder.getCallingUid() + " cannot schedule job on behalf of another package");
        Pm.Pkg k = Broker.pm.byName.get(pkg);   // JobStatus.createFromJobInfo: an unknown source package is the caller's own
        return schedule(ns, job, k != null ? k.uid : Binder.getCallingUid());
    }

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
        boolean ready = now >= j.earliest && constraintsMet(j);
        if (!ready) j.waits = 0;
        else if (j.waits == 0) j.waits = now;
        if (deadline && now >= j.earliest || ready && (now >= j.waits + BATCH_MS || !batched(j))) { j.waits = 0; start(j, deadline); return; }
        if (ready && j.waits == now) D.log("broker: job " + j.id + " of " + j.pkg + " waits for a batch (no window of its app, others have one)");
        if (j.timer != null) j.timer.cancel();
        long next = now < j.earliest ? j.earliest : ready ? Math.min(j.latest, j.waits + BATCH_MS) : j.latest;
        if (next != Long.MAX_VALUE) j.timer = Clock.at(false, next, () -> check(j));
    }
    private boolean batched(Job j) {
        if (j.info.isExpedited() || j.info.isUserInitiated()) return false;
        // ConnectivityController.isNetworkInStateForJobRunLocked: a network job is not held back while jobs run on the network
        if (j.info.getRequiredNetwork() != null && jobs.values().stream().anyMatch(o -> o.running && o.info.getRequiredNetwork() != null)) return false;
        boolean others = false;
        for (Am.Start s : Am.ATTACHED.values()) if (Am.hasActivity(s) || Windows.shown(s.pid)) { if (s.uid == j.src) return false; others = true; }
        return others;
    }
    /** A process ended, an activity or window went (Life). */
    synchronized void batchesChanged() { for (Job j : jobs.values()) if (j.waits != 0) Scheduling.TIMER.execute(() -> check(j)); }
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
            // JobServiceContext.onServiceConnected runs on the scheduler's handler, not in the caller: here the publishService
            // of the app's process (ActiveServices.LOCK held) or a bind under this lock; startJob from there waited for that
            // process while its next scheduleAsPackage waited for the lock (two downloads at once, the second never started)
            public void connected(ComponentName name, IBinder service, android.app.IBinderSession session, boolean dead) {
                if (service != null) Scheduling.TIMER.execute(() -> run(service));
            }
            void run(IBinder service) {
                try {
                    synchronized (Jobs.this) { if (!j.running || j.conn != this) return; j.service = android.app.job.IJobService.Stub.asInterface(service); j.params = p; }
                    D.log("broker: job " + j.id + " of " + j.pkg + " starting" + (net != null ? " on network " + net : ""));
                    j.service.startJob(p);
                } catch (RemoteException e) { D.log("broker: job " + j.id + " startJob: " + e); finished(j, false); }
            }
        };
        if ("android".equals(j.pkg)) { startHere(j); return; }
        long t = Binder.clearCallingIdentity();
        try {
            int r = ActiveServices.bind(new Intent().setComponent(j.info.getService()), null, j.conn,
                    Context.BIND_AUTO_CREATE | Context.BIND_NOT_FOREGROUND, null, "android", android.os.Process.SYSTEM_UID, android.os.Process.myPid());
            if (r != 1) { D.log("broker: job " + j.id + " of " + j.pkg + ": bind failed (" + r + ")"); j.running = false; return; }
        } finally { Binder.restoreCallingIdentity(t); }
        j.limit = Scheduling.TIMER.schedule(() -> stop(j, "timeout"), MAX_RUN_MS, TimeUnit.MILLISECONDS);
    }
    /** A job service of the system: made, created and bound in this process (ActivityThread.handleCreateService/handleBindService
     *  of system_server's own services). */
    private void startHere(Job j) {
        ComponentName cn = j.info.getService();
        try {
            android.app.Service s = (android.app.Service) Class.forName(cn.getClassName()).getDeclaredConstructor().newInstance();
            s.attach(Broker.context, null, cn.getClassName(), null, android.app.ActivityThread.currentApplication(), null);
            s.onCreate();
            j.local = s;
            j.conn.connected(cn, s.onBind(new Intent().setComponent(cn)), null, false);
        } catch (ReflectiveOperationException | RemoteException | RuntimeException e) {
            D.log("broker: job " + j.id + " of " + j.pkg + ": " + e); j.running = false; return;
        }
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
        if (j.local != null) { j.local.onUnbind(new Intent().setComponent(j.info.getService())); j.local.onDestroy(); j.local = null; }
        else ActiveServices.unbind(j.conn);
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
        } else if (!j.pendingWork.isEmpty()) {   // JobServiceContext.doDequeueWork: remaining work is picked up when it starts again
            j.executingWork.clear();
            check(j);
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
        /** its JobParameters were collected while it ran (JobServiceContext.doHandleAbandonedJob: only marked, for traces) */
        public void handleAbandonedJob(int jobId) { own(); D.log("broker: job " + jobId + " of " + j.pkg + " abandoned"); }
        /** JobServiceContext.doDequeueWork, JobStatus.dequeueWorkLocked: the next work item; none left and none executing
         *  finishes the job ("last work dequeued") */
        public android.app.job.JobWorkItem dequeueWork(int jobId) {
            own();
            synchronized (Jobs.this) {
                if (!j.running) return null;
                if (j.pendingWork.isEmpty()) {
                    if (j.executingWork.isEmpty()) { D.log("broker: job " + jobId + " of " + j.pkg + " finished (last work dequeued)"); finished(j, false); }
                    return null;
                }
                android.app.job.JobWorkItem w = j.pendingWork.remove(0);
                j.executingWork.add(w);
                w.bumpDeliveryCount();
                return w;
            }
        }
        /** JobStatus.completeWorkLocked */
        public boolean completeWork(int jobId, int workId) {
            own();
            synchronized (Jobs.this) { return j.executingWork.removeIf(w -> w.getWorkId() == workId); }
        }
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
