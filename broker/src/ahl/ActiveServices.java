package ahl;

import android.app.ActivityManager;
import android.app.IServiceConnection;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ParceledListSlice;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.res.CompatibilityInfo;
import android.os.Binder;
import android.os.IBinder;
import android.os.RemoteException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Services of apps, as ActiveServices (AMS): ServiceRecord per component (+ instance name), started and/or bound; the
 * service's process is started on demand (Am.withProcess); scheduleCreateService / scheduleServiceArgs /
 * scheduleBindService / scheduleUnbindService / scheduleStopService; published binders go to every connection (binders
 * of another app are forwarded by the broker's libbinder). Not built: foreground-service types and timeouts, ANRs,
 * restarts after a crash (START_STICKY), background start restrictions (desktop apps count as foreground).
 */
final class ActiveServices {
    /** ServiceRecord: the token the app uses for this service. */
    static final class Sr extends Binder {
        ComponentName name; ServiceInfo si; Pm.Pkg pkg; String proc, instance;
        boolean isolated;   // android:isolatedProcess: its own process with an isolated uid (Am.isolatedProcess)
        android.app.IApplicationThread app;
        boolean created, startRequested, delayedStop, foreground;
        int fgsType;          // of startForeground (ServiceRecord.foregroundServiceType)
        long activeSince = android.os.SystemClock.elapsedRealtime(), lastActivity = activeSince;
        int lastStartId;
        final List<android.app.ServiceStartArgs> pendingStarts = new ArrayList<>();
        final Map<Intent.FilterComparison, Bind> bindings = new HashMap<>();
        @Override public String toString() { return "ServiceRecord{" + name.flattenToShortString() + "}"; }
    }
    /** IntentBindRecord (its bind token): one per distinct bind intent; the binder the service returned from onBind. */
    static final class Bind extends Binder {
        Intent intent; IBinder binder; boolean requested, received;
        final List<Conn> conns = new ArrayList<>();
    }
    static boolean foreground(int uid) {
        synchronized (LOCK) { return SERVICES.values().stream().anyMatch(r -> r.foreground && r.pkg.uid == uid); }
    }
    /** ConnectionRecord. */
    static final class Conn {
        IServiceConnection conn; Sr sr; Bind b; long flags; int uid, pid;
    }

    /** Life: a started service runs in the process. */
    static boolean started(Am.Start s) {
        synchronized (LOCK) {
            for (Sr r : SERVICES.values()) if (in(r, s) && r.startRequested) return true;
            return false;
        }
    }
    /** Life: the system is bound to a service in the process (a job, the role controller). */
    static boolean boundBySystem(Am.Start s) {
        synchronized (LOCK) {
            for (Sr r : SERVICES.values()) if (in(r, s) && r.bindings.values().stream().anyMatch(b -> b.conns.stream().anyMatch(c -> c.pid == android.os.Process.myPid()))) return true;
            return false;
        }
    }
    /** Life: one of these processes is bound to a service in the process. */
    static boolean used(Am.Start s, java.util.Set<Am.Start> by) {
        synchronized (LOCK) {
            for (Sr r : SERVICES.values()) if (in(r, s)) for (Bind b : r.bindings.values()) for (Conn c : b.conns) for (Am.Start x : by) if (x.pid == c.pid) return true;
            return false;
        }
    }
    static boolean in(Sr r, Am.Start s) { return r.app != null && r.app.asBinder() == s.thread; }

    /** killServicesLocked: the bindings of an ended process are gone, its services too (they are not restarted here). */
    static void processDied(Am.Start s) {
        synchronized (LOCK) {
            for (Sr r : new ArrayList<>(SERVICES.values())) {
                if (in(r, s)) {
                    r.app = null; r.created = r.startRequested = false;
                    for (Bind b : r.bindings.values()) { b.requested = b.received = false; b.binder = null; }
                }
                boolean mine = false;
                for (Bind b : r.bindings.values()) mine |= b.conns.removeIf(c -> c.pid == s.pid);
                if (mine || r.app == null && !r.created) bringDownIfNeeded(r);
            }
            CONNS.values().removeIf(l -> { l.removeIf(c -> c.pid == s.pid); return l.isEmpty(); });
        }
    }

    static final Object LOCK = new Object();
    static final Map<String, Sr> SERVICES = new HashMap<>();          // component (+ "/" instance) -> record
    static final Map<IBinder, List<Conn>> CONNS = new HashMap<>();     // IServiceConnection binder -> its records
    static final java.util.concurrent.atomic.AtomicLong BIND_SEQ = new java.util.concurrent.atomic.AtomicLong();

    /**
     * ActiveServices.retrieveServiceLocked: resolve (explicit intents; implicit ones as PackageManager.resolveService),
     * permission check (android:permission, exported). Returns null if not found; throws SecurityException-type result
     * through denied[0].
     */
    static ServiceInfo resolve(Intent intent, String type, int uid, int pid, String[] denied) {
        ResolveInfo ri = Am.pm.resolveService(intent, type, PackageManager.GET_SHARED_LIBRARY_FILES, 0);
        if (ri == null) return null;
        ServiceInfo si = ri.serviceInfo;
        if (Am.checkComponentPermission(si.permission, pid, uid, 0, si.applicationInfo.uid, si.exported) != PackageManager.PERMISSION_GRANTED) {
            denied[0] = si.exported ? si.permission : "not exported from uid " + si.applicationInfo.uid;
            D.log("broker: Permission Denial: Accessing service " + si.name + " from pid=" + pid + ", uid=" + uid + " requires " + denied[0]);
            return null;
        }
        return si;
    }

    /** ActiveServices.getRunningServiceInfoLocked for an app (since O): its own services, as makeRunningServiceInfoLocked. */
    static List<android.app.ActivityManager.RunningServiceInfo> running(int uid, int max) {
        List<android.app.ActivityManager.RunningServiceInfo> l = new ArrayList<>();
        synchronized (LOCK) {
            for (Sr r : SERVICES.values()) {
                if (l.size() >= max) break;
                if (r.pkg == null || r.pkg.uid != uid || !(r.created || r.startRequested)) continue;
                android.app.ActivityManager.RunningServiceInfo i = new android.app.ActivityManager.RunningServiceInfo();
                i.service = r.name; i.uid = r.pkg.uid; i.process = r.proc; i.foreground = r.foreground; i.started = r.startRequested;
                i.activeSince = r.activeSince; i.lastActivityTime = r.lastActivity;
                for (Bind b : r.bindings.values()) i.clientCount += b.conns.size();
                for (Am.Start s : Am.ATTACHED.values()) if (r.app != null && s.thread == r.app.asBinder()) i.pid = s.innerPid;   // as the app sees it
                if (r.foreground) i.flags |= android.app.ActivityManager.RunningServiceInfo.FLAG_FOREGROUND;
                if (r.startRequested) i.flags |= android.app.ActivityManager.RunningServiceInfo.FLAG_STARTED;
                l.add(i);
            }
        }
        return l;
    }
    /** ActiveServices.peekServiceLocked: the binder of the binding for that intent, if the service is bound. */
    static IBinder peek(Intent intent, String type, int uid, int pid) {
        String[] denied = new String[1];
        ServiceInfo si = resolve(intent, type, uid, pid, denied);
        if (si == null && denied[0] != null)
            throw new SecurityException("Permission Denial: Accessing service from pid=" + pid + ", uid=" + uid + " requires " + denied[0]);
        if (si == null) return null;
        synchronized (LOCK) {
            Sr r = SERVICES.get(new ComponentName(si.applicationInfo.packageName, si.name).flattenToString());
            Bind b = r == null ? null : r.bindings.get(new Intent.FilterComparison(intent));
            return b == null ? null : b.binder;
        }
    }

    /** Key and name as ActiveServices: the package of the ApplicationInfo (the caller's for an external service). */
    static Sr record(ServiceInfo si, String instance) {
        ComponentName cn = new ComponentName(si.applicationInfo.packageName, si.name);
        String key = cn.flattenToString() + (instance != null ? "/" + instance : "");
        Sr r = SERVICES.get(key);
        if (r == null) {
            r = new Sr(); r.name = cn; r.si = si; r.instance = instance; r.pkg = Am.pm.byName.get(si.applicationInfo.packageName);
            r.proc = si.processName != null ? si.processName : si.packageName;
            r.isolated = (si.flags & ServiceInfo.FLAG_ISOLATED_PROCESS) != 0;
            SERVICES.put(key, r);
        }
        return r;
    }

    /**
     * ActiveServices.retrieveServiceLocked for android:externalService: bound with BIND_EXTERNAL_SERVICE(_LONG), exported,
     * isolated; the service then runs under the calling package's application (package name and uid of the caller,
     * code of the defining package). Throws SecurityException as AOSP.
     */
    static ServiceInfo external(ServiceInfo si, long flags, String callingPackage, int uid) {
        boolean bindExternal = (flags & Integer.toUnsignedLong(Context.BIND_EXTERNAL_SERVICE)) != 0
                || (flags & Context.BIND_EXTERNAL_SERVICE_LONG) != 0;
        String className = si.name;
        if ((si.flags & ServiceInfo.FLAG_EXTERNAL_SERVICE) == 0) {
            if (bindExternal) throw new SecurityException("BIND_EXTERNAL_SERVICE failed, " + new ComponentName(si.packageName, className) + " is not an externalService");
            return si;
        }
        if (!bindExternal) throw new SecurityException("BIND_EXTERNAL_SERVICE required for " + new ComponentName(si.packageName, className));
        if (!si.exported) throw new SecurityException("BIND_EXTERNAL_SERVICE failed, " + className + " is not exported");
        if ((si.flags & ServiceInfo.FLAG_ISOLATED_PROCESS) == 0)
            throw new SecurityException("BIND_EXTERNAL_SERVICE failed, " + className + " is not an isolatedProcess");
        Pm.Pkg caller = callingPackage == null ? null : Am.pm.byName.get(callingPackage);
        if (caller == null || caller.uid != android.os.UserHandle.getAppId(uid))
            throw new SecurityException("BIND_EXTERNAL_SERVICE failed, calling package not owned by calling UID ");
        android.content.pm.ApplicationInfo a = Am.pm.getApplicationInfo(callingPackage, 0, 0);
        si = new ServiceInfo(si);
        si.applicationInfo = new android.content.pm.ApplicationInfo(si.applicationInfo);
        si.applicationInfo.packageName = a.packageName;
        si.applicationInfo.uid = a.uid;
        return si;
    }

    /** ActiveServices.startServiceLocked: ComponentName, null if not found, "!" + permission if denied. */
    static ComponentName startService(Intent service, String type, String callingPackage, int uid, int pid) {
        String[] denied = new String[1];
        ServiceInfo si = resolve(service, type, uid, pid, denied);
        if (si == null) return denied[0] != null ? new ComponentName("!", denied[0]) : null;
        synchronized (LOCK) {
            Sr r = record(si, null);
            r.startRequested = true; r.delayedStop = false;
            r.pendingStarts.add(new android.app.ServiceStartArgs(false, ++r.lastStartId, 0, new Intent(service)));
            D.log("broker: startService " + r.name.flattenToShortString() + " startId " + r.lastStartId + " from uid " + uid);
            bringUp(r);
            return r.name;
        }
    }

    /**
     * Services of packages of the system image that the broker itself implements: their binder instead of a process
     * (the phone process's TelephonyConnectionService is ahl.Pstn, which drives the modem). Bound only, never started.
     */
    static final Map<ComponentName, java.util.function.Supplier<IBinder>> IN_BROKER = new java.util.concurrent.ConcurrentHashMap<>();

    /** ActiveServices.bringUpServiceLocked: in the service's process create it, deliver bind requests and start args. */
    static void bringUp(Sr r) {
        java.util.function.Supplier<IBinder> own = IN_BROKER.get(r.name);
        if (own != null) {   // created: its binder goes to the connections at once (publishServiceLocked)
            IBinder binder = own.get();
            r.created = binder != null;
            if (binder != null) for (Bind b : r.bindings.values()) if (!b.received && !b.conns.isEmpty()) publish(r, b, binder);
            return;
        }
        Am.ProcAction up = t -> {
            synchronized (LOCK) {
                if (r.app != null && r.app.asBinder() != t.asBinder()) r.created = false;   // process restarted
                r.app = t;
                if (!r.created) {
                    t.scheduleCreateService(r, r.si, CompatibilityInfo.DEFAULT_COMPATIBILITY_INFO, ActivityManager.PROCESS_STATE_SERVICE);
                    r.created = true;
                }
                for (Bind b : r.bindings.values()) requestBind(r, b, false);
                if (!r.pendingStarts.isEmpty()) {
                    List<android.app.ServiceStartArgs> l = new ArrayList<>(r.pendingStarts);
                    r.pendingStarts.clear();
                    t.scheduleServiceArgs(r, new ParceledListSlice<>(l));
                }
            }
        };
        // isolated: one process per service record (AOSP: a new isolated process at each bring-up)
        if (r.isolated) Am.withIsolatedProcess(r, up);
        else Am.withProcess(r.pkg, r.proc, up);
    }

    static void requestBind(Sr r, Bind b, boolean rebind) throws RemoteException {
        if (r.app == null || !r.created || (b.requested && !rebind) || b.conns.isEmpty()) return;
        r.app.scheduleBindService(r, b, b.intent, rebind, ActivityManager.PROCESS_STATE_SERVICE, BIND_SEQ.incrementAndGet());
        b.requested = true;
    }

    /** ActiveServices.bindServiceLocked: 1 bound, 0 not found, -1 permission denied (ContextImpl throws). */
    static int bind(Intent service, String type, IServiceConnection conn, long flags, String instance, String callingPackage, int uid, int pid) {
        boolean system = uid == android.os.Process.SYSTEM_UID;   // the caller's ApplicationInfo.uid
        if ((flags & Context.BIND_ALLOW_FREEZE) != 0 && !system)
            throw new SecurityException("Non-system caller (pid=" + pid + ") set BIND_ALLOW_FREEZE when binding service " + service);
        if ((flags & Context.BIND_SIMULATE_ALLOW_FREEZE) != 0 && !system)
            throw new SecurityException("Non-system caller (pid=" + pid + ") set BIND_SIMULATE_ALLOW_FREEZE when binding service " + service);
        String[] denied = new String[1];
        ServiceInfo si = resolve(service, type, uid, pid, denied);
        if (si == null) return denied[0] != null ? -1 : 0;
        si = external(si, flags, callingPackage, uid);
        synchronized (LOCK) {
            Sr r = record(si, instance);
            Intent.FilterComparison fc = new Intent.FilterComparison(new Intent(service));
            Bind b = r.bindings.get(fc);
            if (b == null) { b = new Bind(); b.intent = fc.getIntent(); r.bindings.put(fc, b); }
            Conn c = new Conn(); c.conn = conn; c.sr = r; c.b = b; c.flags = flags; c.uid = uid; c.pid = pid;
            b.conns.add(c);
            CONNS.computeIfAbsent(conn.asBinder(), k -> new ArrayList<>()).add(c);
            D.log("broker: bindService " + r.name.flattenToShortString() + " from uid " + uid + " flags 0x" + Long.toHexString(flags));
            if (b.received) {   // already published: connected at once
                try { conn.connected(r.name, b.binder, null, false); } catch (RemoteException e) { D.log("broker: connected: " + e); }
            } else if ((flags & Context.BIND_AUTO_CREATE) != 0) bringUp(r);
            else if (r.created) {
                try { requestBind(r, b, false); } catch (RemoteException e) { D.log("broker: requestBind: " + e); }
            }
            return 1;
        }
    }

    /** ActiveServices.publishServiceLocked: the binder from onBind goes to every connection of that intent. */
    static void publish(IBinder token, IBinder bindToken, IBinder service) {
        synchronized (LOCK) {
            if (!(token instanceof Sr) || !(bindToken instanceof Bind)) throw new IllegalArgumentException("Invalid service token");
            Sr r = (Sr) token; Bind b = (Bind) bindToken;
            b.binder = service; b.received = true;
            D.log("broker: publishService " + r.name.flattenToShortString() + " -> " + b.conns.size() + " connection(s)");
            for (Conn c : b.conns) {
                try { c.conn.connected(r.name, service, null, false); } catch (RemoteException e) { D.log("broker: connected: " + e); }
            }
        }
    }

    /** ActiveServices.unbindServiceLocked. */
    static boolean unbind(IServiceConnection conn) {
        synchronized (LOCK) {
            List<Conn> l = CONNS.remove(conn.asBinder());
            if (l == null) return false;
            for (Conn c : l) {
                c.b.conns.remove(c);
                if (c.b.conns.isEmpty() && c.b.received && c.sr.app != null) {
                    try { c.sr.app.scheduleUnbindService(c.sr, c.b, c.b.intent); } catch (RemoteException e) { /* gone */ }
                    c.b.requested = c.b.received = false; c.b.binder = null;
                }
                bringDownIfNeeded(c.sr);
            }
            return true;
        }
    }

    /** ActiveServices.stopServiceLocked: 1 stopped (or will be once unbound), 0 not running, -1 denied. */
    static int stopService(Intent service, String type, int uid, int pid) {
        String[] denied = new String[1];
        ServiceInfo si = resolve(service, type, uid, pid, denied);
        if (si == null) return denied[0] != null ? -1 : 0;
        synchronized (LOCK) {
            Sr r = SERVICES.get(new ComponentName(si.packageName, si.name).flattenToString());
            if (r == null) return 0;
            r.startRequested = false;
            bringDownIfNeeded(r);
            return 1;
        }
    }

    /** ActiveServices.stopServiceTokenLocked (Service.stopSelf(startId)). */
    static boolean stopServiceToken(ComponentName cn, IBinder token, int startId) {
        synchronized (LOCK) {
            if (!(token instanceof Sr)) return false;
            Sr r = (Sr) token;
            if (startId >= 0 && startId != r.lastStartId) return false;
            r.startRequested = false;
            bringDownIfNeeded(r);
            return true;
        }
    }

    /** ActiveServices.bringDownServiceIfNeededLocked: kept while started or bound with BIND_AUTO_CREATE. */
    static void bringDownIfNeeded(Sr r) {
        if (r.startRequested) return;
        for (Bind b : r.bindings.values()) for (Conn c : b.conns) if ((c.flags & Context.BIND_AUTO_CREATE) != 0) return;
        bringDown(r);
    }

    /**
     * ActiveServices.bringDownDisabledPackageServicesLocked (force stop): the package's services go away with all their
     * connections, which learn that the service died; a later bind starts a new service record that the old connections
     * are not part of. The package's processes are already ending, so the services are not unbound or stopped in them.
     */
    static void forceStopPackage(String pkg) {
        synchronized (LOCK) {
            for (Sr r : new ArrayList<>(SERVICES.values())) {
                if (!r.name.getPackageName().equals(pkg)) continue;
                r.app = null; r.created = false;
                bringDown(r);
            }
        }
    }

    /** ActiveServices.bringDownServiceLocked: connections learn the service is gone, the service is unbound and destroyed. */
    static void bringDown(Sr r) {
        for (Bind b : r.bindings.values()) {
            for (Conn c : b.conns) {
                try { c.conn.connected(r.name, null, null, true); } catch (RemoteException e) { /* gone */ }
            }
            if (b.received && r.app != null) {
                try { r.app.scheduleUnbindService(r, b, b.intent); } catch (RemoteException e) { /* gone */ }
            }
        }
        if (r.created && r.app != null) {
            try { r.app.scheduleStopService(r); } catch (RemoteException e) { /* gone */ }
        }
        SERVICES.values().remove(r);
        for (Bind b : r.bindings.values()) for (Conn c : b.conns) {
            List<Conn> l = CONNS.get(c.conn.asBinder());
            if (l != null) { l.remove(c); if (l.isEmpty()) CONNS.remove(c.conn.asBinder()); }
        }
        r.created = false;
        D.log("broker: service " + r.name.flattenToShortString() + " stopped");
        Life.changed();
        if (r.isolated) Am.endIsolatedProcess(r);   // AOSP: an isolated process without services is killed
    }
}
