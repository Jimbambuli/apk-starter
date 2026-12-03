package probe;

import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * Thread priority of apps ("wegc.thread_priority", libprobe_d_rt): a niceness below what an app process may set itself
 * (setpriority() of jni/wegcprio.c in every app process) is asked here, for one thread of the calling process. jni/prio.c
 * asks rtkit or the Realtime portal for it, else sets the nearest niceness the kernel allows (the documented exception
 * there). The app has no D-Bus. Transaction 1: tid (in the app's pid namespace), niceness -> 0 or an errno.
 */
final class Priority extends Binder {
    static final String DESCRIPTOR = "wegc.IThreadPriority";
    Priority() { super(DESCRIPTOR); }

    @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, d, r, f);
        d.enforceInterface(DESCRIPTOR);
        int tid = d.readInt(), prio = d.readInt();
        r.writeInt(raise(Binder.getCallingUid(), Binder.getCallingPid(), tid, prio));
        return true;
    }

    static int raise(int uid, int pid, int tid, int prio) {
        long t0 = System.nanoTime();
        int outer = Rpc.outerPid(uid, pid), t = outer == 0 ? 0 : thread(outer, tid);
        String s = t == 0 ? "error no thread " + tid + " in the caller" : Rpc.raise(outer, t, prio);
        D.log("broker: thread priority of uid " + uid + " pid " + pid + " tid " + tid + " to " + prio + ": " + s + " ("
                + (System.nanoTime() - t0) / 1000 + " us)");
        return s == null || s.startsWith("error") ? android.system.OsConstants.EACCES : 0;
    }

    /** The thread of process pid (as seen here) that has tid in the process' own pid namespace (NSpid: last), 0 if none. */
    static int thread(int pid, int tid) {
        java.io.File[] ts = new java.io.File("/proc/" + pid + "/task").listFiles();
        for (java.io.File t : ts == null ? new java.io.File[0] : ts) {
            try {
                for (String l : java.nio.file.Files.readAllLines(new java.io.File(t, "status").toPath())) {
                    if (!l.startsWith("NSpid:")) continue;
                    String[] w = l.trim().split("\\s+");
                    if (Integer.parseInt(w[w.length - 1]) == tid) return Integer.parseInt(t.getName());
                    break;
                }
            } catch (java.io.IOException | RuntimeException e) { /* ended meanwhile */ }
        }
        return 0;
    }
}
