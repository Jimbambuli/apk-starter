package probe;

import android.app.ActivityManager;
import android.app.IUidObserver;
import android.os.Binder;
import android.os.IBinder;
import android.os.RemoteException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * IActivityManager's uid observers (UidObserverController): ActivityManager.addOnUidImportanceListener, and modules such
 * as NsdService. A uid's state is the one getRunningAppProcesses reports: TOP with all capabilities while a process of it
 * runs (desktop apps are not cached or trimmed), gone when its last process ends.
 */
final class UidObservers {
    private static final class Reg {
        final IUidObserver o; final int which, cutpoint; final Set<Integer> uids; final IBinder token = new Binder();
        Reg(IUidObserver o, int which, int cutpoint, int[] uids) {
            this.o = o; this.which = which; this.cutpoint = cutpoint;
            this.uids = uids == null ? null : ConcurrentHashMap.newKeySet();
            if (uids != null) for (int u : uids) this.uids.add(u);
        }
        boolean wants(int uid) { return uids == null || uids.contains(uid); }
    }
    private static final List<Reg> REGS = new CopyOnWriteArrayList<>();
    private static final Set<Integer> RUNNING = ConcurrentHashMap.newKeySet();
    private static int seq;
    private static boolean granted(String p, int uid) { return Am.checkComponentPermission(p, -1, uid, 0, -1, true) == android.content.pm.PackageManager.PERMISSION_GRANTED; }

    /** AMS.registerUidObserverForUids: usage stats access or INTERACT_ACROSS_USERS_FULL. */
    static IBinder register(IUidObserver o, int which, int cutpoint, int[] uids) {
        int uid = Binder.getCallingUid();
        if (!granted(android.Manifest.permission.PACKAGE_USAGE_STATS, uid) && !granted(android.Manifest.permission.INTERACT_ACROSS_USERS_FULL, uid))
            throw new SecurityException("Permission Denial: registerUidObserver from pid=" + Binder.getCallingPid() + ", uid=" + uid
                    + " requires " + android.Manifest.permission.INTERACT_ACROSS_USERS_FULL);
        if (o == null) throw new NullPointerException("observer");
        Reg r = new Reg(o, which, cutpoint, uids);
        REGS.add(r);
        try { o.asBinder().linkToDeath(() -> REGS.remove(r), 0); } catch (RemoteException e) { REGS.remove(r); }
        return r.token;
    }
    static void unregister(IUidObserver o) { if (o != null) REGS.removeIf(r -> r.o.asBinder() == o.asBinder()); }
    static void uid(IBinder token, int uid, boolean add) {
        for (Reg r : REGS) if (r.token == token) {
            if (r.uids == null) throw new IllegalStateException("Observer was not registered with uids");   // UidObserverController
            if (add) r.uids.add(uid); else r.uids.remove(uid);
        }
    }

    /** Am: a process of uid attached (the first one makes the uid TOP). */
    static void attached(int uid) {
        if (!RUNNING.add(uid)) return;
        int s; synchronized (UidObservers.class) { s = ++seq; }
        for (Reg r : REGS) {
            if (!r.wants(uid)) continue;
            try {
                // PROCSTATE with a cutpoint: only a change across it; from "nonexistent" TOP is below any cutpoint above it
                if ((r.which & ActivityManager.UID_OBSERVER_PROCSTATE) != 0 && (r.cutpoint < 0 || ActivityManager.PROCESS_STATE_TOP < r.cutpoint))
                    r.o.onUidStateChanged(uid, ActivityManager.PROCESS_STATE_TOP, s, ActivityManager.PROCESS_CAPABILITY_ALL);
                if ((r.which & ActivityManager.UID_OBSERVER_ACTIVE) != 0) r.o.onUidActive(uid);
            } catch (RemoteException e) { REGS.remove(r); }
        }
    }
    /** Am: the last process of uid ended. */
    static void gone(int uid) {
        if (!RUNNING.remove(uid)) return;
        for (Reg r : REGS) {
            if (!r.wants(uid) || (r.which & ActivityManager.UID_OBSERVER_GONE) == 0) continue;
            try { r.o.onUidGone(uid, false); } catch (RemoteException e) { REGS.remove(r); }
        }
    }
}
