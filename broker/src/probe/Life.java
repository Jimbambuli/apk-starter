package probe;

import android.os.SystemClock;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * How long processes live. An app's process without work (Android's cached process, which may be killed at any time) ends
 * after IDLE_MS: no activity, no visible window, no started service, nothing it hosts is used by a process that has work (services bound,
 * providers), no receiver running. A process that only ran for a binding of the system (the PermissionController for the
 * default roles, its jobs; receivers aside) ends as soon as that is gone: only what is needed stays in memory. The broker ends BROKER_MS after the last app process, unless something may still come
 * (Broker.PENDING). Whatever may change an answer calls changed(). What stands when it ends otherwise, the next broker
 * takes over (Schedule).
 */
final class Life {
    static final long IDLE_MS = 30000, BROKER_MS = 10000;
    private static final Object LOCK = new Object();
    private static java.util.concurrent.ScheduledFuture<?> next;
    private static long emptySince;   // on Zygote.IDLE, as all of check()
    private static volatile boolean leaving;

    /** flock(LOCK_EX | LOCK_NB) on the file: its descriptor, or -1 */
    static native int nLock(String path);

    static void changed() { schedule(0); }
    private static void schedule(long ms) {
        synchronized (LOCK) {
            if (next != null && next.getDelay(TimeUnit.MILLISECONDS) <= ms && !next.isDone()) return;
            if (next != null) next.cancel(false);
            next = Zygote.IDLE.schedule(Life::check, ms, TimeUnit.MILLISECONDS);
        }
    }

    /** The processes with work: those with something of their own to do, and what they use of others. */
    static Set<Am.Start> busy() {
        Set<Am.Start> b = new HashSet<>(), all = new HashSet<>(Am.ATTACHED.values());
        for (Am.Start s : all) {
            if (Am.hasActivity(s) || Windows.shown(s.pid) || ActiveServices.started(s) || Instrument.runs(s)) { s.user = true; b.add(s); }
            else if (ActiveServices.boundBySystem(s)) { s.system = true; b.add(s); }
            else if (BroadcastQueue.receiving(s)) b.add(s);   // the system's broadcasts (BOOT_COMPLETED) make it no app the user started
        }
        for (int n = -1; n != b.size(); ) {
            n = b.size();
            for (Am.Start s : all) if (!b.contains(s) && (ActiveServices.used(s, b) || Am.providerUsed(s, b))) { s.user = true; b.add(s); }
        }
        return b;
    }

    /** The shell's shutdown: now, with all apps. */
    static void shutdown() {
        Zygote.IDLE.schedule(() -> {
            D.log("broker: shut down");
            Schedule.save();
            for (Zygote.Z z : Zygote.BY_UID.values()) {   // their processes end with the broker
                for (Am.Start s : z.children.values()) if (s.codePkg != null) Rpc.stop(Zygote.dir(z.uid) + "/iso/" + s.uid + ".sock");
                Zygote.gone(z);
            }
            halt();
        }, 100, TimeUnit.MILLISECONDS);   // the caller has its answer
    }
    /** For a newer version: as soon as no app has work, whatever may still come, without waiting. */
    static void leave() {
        if (!busy().isEmpty() || !Am.PENDING.isEmpty() || !Am.STARTING.isEmpty()) throw new IllegalStateException("apps are running");
        leaving = true;
        changed();
    }

    private static void check() {
        synchronized (LOCK) { next = null; }
        long now = SystemClock.uptimeMillis(), wait = Long.MAX_VALUE;
        Set<Am.Start> busy = busy();
        ((Jobs) Broker.SERVICES.get("jobscheduler")).batchesChanged();
        for (Am.Start s : Am.ATTACHED.values()) {
            if (busy.contains(s) || s.codePkg != null) { s.idleSince = 0; continue; }   // isolated: ended with their service
            if (s.idleSince == 0) s.idleSince = now;
            long left = leaving || s.system && !s.user ? 0 : s.idleSince + IDLE_MS - now;   // only ran for the system: at once
            if (left <= 0) Am.endIdle(s); else wait = Math.min(wait, left);
        }
        if (!empty()) emptySince = 0;
        else {
            if (emptySince == 0) emptySince = now;
            long left = leaving ? 0 : emptySince + BROKER_MS - now;
            if (left <= 0) { end(); left = 1000; }
            wait = Math.min(wait, left);
        }
        if (wait != Long.MAX_VALUE) schedule(Math.max(wait, 1));
    }

    static boolean empty() {
        if (!Am.ATTACHED.isEmpty() || !Am.PENDING.isEmpty() || !Am.STARTING.isEmpty() || !Zygote.BY_UID.isEmpty()) return false;
        if (!leaving) for (java.util.function.BooleanSupplier p : Broker.PENDING) if (p.getAsBoolean()) return false;
        return true;
    }

    /** Nothing left to do: a command (apk-starter, box.sh am) holds cmd.lock shared; one that comes now waits until the
     *  broker is gone and starts a new one. */
    private static void end() {
        int l = nLock(System.getenv("WEGC_RUN") + "/cmd.lock");
        if (l < 0) return;   // again in a second
        if (!empty()) { Zygote.nClose(l); return; }
        Autostart.ending();
        Schedule.save();
        D.log("broker: nothing to do, ends");
        halt();
    }
    private static void halt() {
        new java.io.File(Broker.SHELL).delete();
        Rpc.stop(Broker.sockDir + "/shell.sock");
        Runtime.getRuntime().halt(0);
    }
}
