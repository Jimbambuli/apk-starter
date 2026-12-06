package ahl;

import android.app.ActivityManager;
import android.app.IApplicationThread;
import android.app.ReceiverInfo;
import android.content.Context;
import android.content.IIntentReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.CompatibilityInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Broadcasts, as ActivityManagerService.broadcastIntentLocked + BroadcastQueue: registered receivers
 * (registerReceiverWithFeature, IApplicationThread.scheduleRegisteredReceiver) and manifest receivers
 * (PackageManager receivers, scheduleReceiverList in the receiver's process, started on demand), permission checks
 * both ways, RECEIVER_EXPORTED/NOT_EXPORTED, protected broadcasts, the implicit-broadcast limit for manifest receivers
 * (targetSdk >= 26), ordered delivery with results (finishReceiver, resultTo) and sticky broadcasts. Not built:
 * delivery groups/deferral, ANR timeouts (a receiver that never finishes is passed over after 10 s), background states.
 */
final class BroadcastQueue {
    /** ReceiverList: the receivers registered with one IIntentReceiver. */
    static final class Rl {
        IIntentReceiver receiver; IApplicationThread app; int uid, pid; String pkg;
        final List<Bf> filters = new ArrayList<>();
    }
    /** BroadcastFilter. */
    static final class Bf {
        Rl rl; IntentFilter filter; String requiredPermission; boolean exported;
    }
    /** BroadcastRecord. */
    static final class Br {
        Intent intent; String resolvedType, callerPackage; int callingUid, callingPid, userId;
        boolean ordered, sticky; /* the sticky state for a new receiver */ int maxManifestSdk; String[] requiredPermissions, excludedPermissions, excludedPackages;
        IIntentReceiver resultTo; IApplicationThread callerApp;
        int resultCode; String resultData; Bundle resultExtras; boolean aborted;
        final List<Object> receivers = new ArrayList<>();   // Bf or ResolveInfo, in delivery order
        int next;
        IBinder waitingFor; long deadline;   // receiver (IIntentReceiver or app thread) whose finishReceiver is awaited
    }

    static final Object LOCK = new Object();
    static final Map<IBinder, Rl> REGISTERED = new HashMap<>();
    static final Map<String, List<Intent>> STICKY = new HashMap<>();   // action -> sticky intents (user 0)
    static final List<Br> ACTIVE = new ArrayList<>();   // records waiting for a finishReceiver
    static final java.util.concurrent.ScheduledExecutorService Q =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "broadcast"));
    static final long TIMEOUT_MS = 10000;

    /** `am wait-for-broadcast-barrier`: what was enqueued before has been dispatched; idle: also no ordered broadcast
     *  waits for a receiver any more (`wait-for-broadcast-idle`). */
    static void barrier(boolean idle) throws Exception {
        Q.submit(() -> { }).get();
        for (int i = 0; idle && i < 600; i++) {
            synchronized (LOCK) { if (ACTIVE.isEmpty()) break; }
            Thread.sleep(100);
            Q.submit(() -> { }).get();
        }
    }

    /** AMS.registerReceiverWithFeature: returns the first matching sticky intent (and delivers all of them). */
    static Intent register(IApplicationThread caller, String callerPackage, IIntentReceiver receiver, IntentFilter filter,
            String permission, int flags, int uid, int pid) {
        Pm.Pkg k = Am.pm.forUid(uid);
        if (k == null || !k.name.equals(callerPackage)) {
            if (uid >= Process.FIRST_APPLICATION_UID) throw new SecurityException("Given caller package " + callerPackage + " is not running in process " + pid);
        }
        boolean exported = (flags & Context.RECEIVER_EXPORTED) != 0, notExported = (flags & Context.RECEIVER_NOT_EXPORTED) != 0;
        if (exported && notExported) throw new IllegalArgumentException("Receiver can't specify both RECEIVER_EXPORTED and RECEIVER_NOT_EXPORTED flag");
        boolean onlyProtected = true;
        for (int i = 0; i < filter.countActions(); i++) if (!Am.pm.protectedBroadcasts.contains(filter.getAction(i))) onlyProtected = false;
        // AMS: since U a receiver for non-system broadcasts must say whether it is exported (not a query of sticky ones)
        if (receiver != null && !exported && !notExported && !onlyProtected && k != null && k.p.applicationInfo.targetSdkVersion >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            throw new SecurityException(callerPackage + ": One of RECEIVER_EXPORTED or RECEIVER_NOT_EXPORTED should be specified when a receiver isn't being registered exclusively for system broadcasts");
        if (!notExported) exported = true;
        for (int i = 0; i < filter.countActions(); i++) Broker.receiver(filter.getAction(i), uid);   // the module that sends it (sticky state first)
        List<Intent> sticky = new ArrayList<>();
        synchronized (LOCK) {
            if (filter.hasAction(Intent.ACTION_BATTERY_CHANGED)) STICKY.put(Intent.ACTION_BATTERY_CHANGED, new ArrayList<>(List.of(Services.BatteryProperties.changed())));
            for (int i = 0; i < filter.countActions(); i++)
                for (Intent in : STICKY.getOrDefault(filter.getAction(i), List.of()))
                    if (matches(filter, in, null) && !sticky.contains(in)) sticky.add(in);
            if (receiver == null) return sticky.isEmpty() ? null : sticky.get(0);
            Rl rl = REGISTERED.get(receiver.asBinder());
            if (rl == null) {
                rl = new Rl(); rl.receiver = receiver; rl.app = caller; rl.uid = uid; rl.pid = pid; rl.pkg = callerPackage;
                REGISTERED.put(receiver.asBinder(), rl);
            }
            Bf bf = new Bf(); bf.rl = rl; bf.filter = filter; bf.requiredPermission = permission; bf.exported = exported;
            rl.filters.add(bf);
            Broker.who("activity.registerReceiver");
            for (Intent in : sticky) {   // as AMS: each sticky intent to this receiver, unordered
                Br r = new Br(); r.intent = in; r.sticky = true; r.callingUid = Process.SYSTEM_UID; r.receivers.add(bf);
                Q.execute(() -> dispatch(r));
            }
        }
        return sticky.isEmpty() ? null : sticky.get(0);
    }

    static void unregister(IIntentReceiver receiver) {
        synchronized (LOCK) {
            Rl rl = REGISTERED.remove(receiver.asBinder());
            if (rl == null) return;
            for (Br r : ACTIVE) if (r.waitingFor == receiver.asBinder()) { r.waitingFor = null; Q.execute(() -> dispatch(r)); }
        }
    }

    /** Life: one of the process' receivers runs. */
    static boolean receiving(Am.Start s) {
        synchronized (LOCK) {
            for (Br r : ACTIVE) {
                Rl rl = r.waitingFor == null ? null : REGISTERED.get(r.waitingFor);
                if (r.waitingFor == s.thread || rl != null && rl.app.asBinder() == s.thread) return true;
            }
            return false;
        }
    }
    /** An ended process receives nothing any more; what waited for it goes on. */
    static void processDied(Am.Start s) {
        synchronized (LOCK) {
            for (Rl rl : new ArrayList<>(REGISTERED.values())) if (rl.pid == s.pid) unregister(rl.receiver);
            for (Br r : ACTIVE) if (s.thread != null && r.waitingFor == s.thread) { r.waitingFor = null; Q.execute(() -> dispatch(r)); }
        }
    }

    /** A broadcast of the system; maxManifestSdk: BroadcastOptions.setMaxManifestReceiverApiLevel. */
    static void system(Intent intent, boolean sticky, int maxManifestSdk) { system(intent, sticky, maxManifestSdk, null, null); }
    static void system(Intent intent, boolean sticky, int maxManifestSdk, String[] permissions, String[] excludedPackages) {
        long id = android.os.Binder.clearCallingIdentity();
        try {
            broadcast(null, intent, null, null, 0, null, null, permissions, null, excludedPackages, false, sticky, Process.SYSTEM_UID, Process.myPid(), 0, maxManifestSdk);
        } finally { android.os.Binder.restoreCallingIdentity(id); }
    }
    static void unsticky(String action) { synchronized (LOCK) { STICKY.remove(action); } }

    static java.util.Set<Integer> startedAtBoot;   // uids whose packages ran before this broker: others, also those installed since, have not seen a boot yet
    private static boolean booted;
    /** Once more in this boot of the machine (another framework.jar). */
    static void bootAgain() { try { java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get("/data/system/boot_id")); } catch (java.io.IOException e) { D.log("broker: boot id: " + e); } }
    /** ActivityManagerService.finishBooting (at the first idle activity) / UserController: LOCKED_BOOT_COMPLETED and
     *  BOOT_COMPLETED, once per boot of the machine (not of the broker). */
    static synchronized void bootCompleted() {
        if (booted) return;
        booted = true;
        Q.execute(() -> {
            try {
                java.nio.file.Path last = java.nio.file.Paths.get("/data/system/boot_id");
                byte[] id = java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("/proc/sys/kernel/random/boot_id"));
                if (java.nio.file.Files.exists(last) && java.util.Arrays.equals(id, java.nio.file.Files.readAllBytes(last))) return;
                java.nio.file.Files.createDirectories(last.getParent());
                java.nio.file.Files.write(last, id);
            } catch (java.io.IOException e) { D.log("broker: boot id: " + e); return; }
            for (String a : new String[] {Intent.ACTION_LOCKED_BOOT_COMPLETED, Intent.ACTION_BOOT_COMPLETED})
                system(new Intent(a).putExtra(Intent.EXTRA_USER_HANDLE, 0).addFlags(Intent.FLAG_RECEIVER_NO_ABORT | Intent.FLAG_RECEIVER_OFFLOAD | Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND),
                        false, Integer.MAX_VALUE, new String[] {android.Manifest.permission.RECEIVE_BOOT_COMPLETED},
                        Am.pm.byName.values().stream().filter(k -> !startedAtBoot.contains(k.uid)).map(k -> k.name).toArray(String[]::new));
        });
    }

    static int broadcast(IApplicationThread caller, Intent intent, String type, IIntentReceiver resultTo, int resultCode,
            String resultData, Bundle extras, String[] requiredPermissions, String[] excludedPermissions,
            String[] excludedPackages, boolean ordered, boolean sticky, int uid, int pid, int userId) {
        return broadcast(caller, intent, type, resultTo, resultCode, resultData, extras, requiredPermissions, excludedPermissions,
                excludedPackages, ordered, sticky, uid, pid, userId, Integer.MAX_VALUE);
    }
    /** The broker's own process as the sender (its ActivityThread, a local binder no app can hand in), even while it
     *  serves an app's call: as the system's process record in AMS. */
    static boolean fromBroker(IApplicationThread caller) {
        android.app.ActivityThread t = android.app.ActivityThread.currentActivityThread();
        return caller != null && t != null && caller.asBinder() == ((IApplicationThread) t.getApplicationThread()).asBinder();
    }
    /** AMS.broadcastIntentLocked: ActivityManager.BROADCAST_SUCCESS or throws as AMS. */
    static int broadcast(IApplicationThread caller, Intent intent, String type, IIntentReceiver resultTo, int resultCode,
            String resultData, Bundle extras, String[] requiredPermissions, String[] excludedPermissions,
            String[] excludedPackages, boolean ordered, boolean sticky, int uid, int pid, int userId, int maxManifestSdk) {
        intent = new Intent(intent).addFlags(Intent.FLAG_EXCLUDE_STOPPED_PACKAGES);   // "by default broadcasts do not go to stopped apps"
        Pm.Pkg k = Am.pm.forUid(uid);
        boolean system = uid == Process.SYSTEM_UID || uid == Process.ROOT_UID || uid == Process.PHONE_UID || uid == Process.myUid()
                || fromBroker(caller);   // AMS: a caller process that is persistent (system_server's own services, e.g. AccountManagerService within an app's call)
        String action = intent.getAction();
        if (Intent.ACTION_MEDIA_SCANNER_FINISHED.equals(action) && k != null && k.priv && Pm.hostsAuthority(k, android.provider.MediaStore.AUTHORITY)) Services.Storage.scanned();
        if (!system && action != null && Am.pm.protectedBroadcasts.contains(action))
            throw new SecurityException("Permission Denial: not allowed to send broadcast " + action + " from pid=" + pid + ", uid=" + uid);
        if (sticky) {
            if (Am.checkComponentPermission(android.Manifest.permission.BROADCAST_STICKY, pid, uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Permission Denial: broadcastIntent() requesting a sticky broadcast from pid=" + pid
                        + ", uid=" + uid + " requires " + android.Manifest.permission.BROADCAST_STICKY);
            if (requiredPermissions != null && requiredPermissions.length > 0)
                throw new SecurityException("Can't broadcast sticky intent " + intent + " and enforce permissions " + java.util.Arrays.toString(requiredPermissions));
            if (intent.getComponent() != null) throw new SecurityException("Sticky broadcasts can't target a specific component");
            synchronized (LOCK) {
                List<Intent> l = STICKY.computeIfAbsent(action, a -> new ArrayList<>());
                l.removeIf(intent::filterEquals);
                l.add(new Intent(intent));
            }
        }
        Br r = new Br();
        r.intent = intent; r.resolvedType = type; r.callerPackage = k != null ? k.name : null; r.callingUid = uid; r.callingPid = pid;
        r.userId = userId; r.ordered = ordered; r.maxManifestSdk = maxManifestSdk; r.requiredPermissions = requiredPermissions;
        r.excludedPermissions = excludedPermissions; r.excludedPackages = excludedPackages; r.resultTo = resultTo; r.callerApp = caller;
        r.resultCode = resultCode; r.resultData = resultData; r.resultExtras = extras;
        // registered receivers (by priority), then manifest receivers (by priority); AMS merges both by priority for
        // ordered broadcasts
        synchronized (LOCK) {
            if (intent.getComponent() == null) {
                List<Bf> reg = new ArrayList<>();
                for (Rl rl : REGISTERED.values()) for (Bf bf : rl.filters)
                    if (matches(bf.filter, intent, type)) reg.add(bf);
                reg.sort((a, b) -> b.filter.getPriority() - a.filter.getPriority());
                r.receivers.addAll(reg);
            }
        }
        if ((intent.getFlags() & Intent.FLAG_RECEIVER_REGISTERED_ONLY) == 0)
            for (ResolveInfo ri : Am.pm.queryReceivers(intent, type, PackageManager.GET_SHARED_LIBRARY_FILES, userId)) {
                Pm.Pkg t = Am.pm.byName.get(ri.activityInfo.packageName);
                if (intent.getComponent() != null || !intent.isExcludingStopped() || t != null && t.started) r.receivers.add(ri);
            }
        D.log("broker: broadcast " + intent + (ordered ? " ordered" : "") + (sticky ? " sticky" : "") + " from uid " + uid + " -> "
                + r.receivers.size() + " candidate receiver(s)");
        Q.execute(() -> dispatch(r));
        return ActivityManager.BROADCAST_SUCCESS;
    }

    static boolean matches(IntentFilter f, Intent in, String type) {
        return f.match(in.getAction(), type != null ? type : in.getType(), in.getScheme(), in.getData(), in.getCategories(), "ahl") >= 0;
    }

    /** BroadcastQueue skip checks: receiver permission, required/excluded permissions of the broadcast, exported. */
    static boolean skip(Br r, Object o) {
        if (o instanceof Bf) {
            Bf bf = (Bf) o;
            if (!bf.exported && bf.rl.uid != r.callingUid && r.callingUid != Process.SYSTEM_UID) return true;
            if (bf.requiredPermission != null && Am.checkComponentPermission(bf.requiredPermission, r.callingPid, r.callingUid, 0, -1, true)
                    != PackageManager.PERMISSION_GRANTED) return true;
            return !receiverHolds(r, bf.rl.uid, bf.rl.pkg);
        }
        ActivityInfo ai = ((ResolveInfo) o).activityInfo;
        if (Am.checkComponentPermission(ai.permission, r.callingPid, r.callingUid, 0, ai.applicationInfo.uid, ai.exported)
                != PackageManager.PERMISSION_GRANTED) return true;
        if (ai.applicationInfo.targetSdkVersion > r.maxManifestSdk) return true;
        // BroadcastQueue: implicit broadcasts do not start manifest receivers of apps targeting O or later
        Intent in = r.intent;
        if (in.getComponent() == null && in.getPackage() == null && (in.getFlags() & Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND) == 0
                && ai.applicationInfo.targetSdkVersion >= Build.VERSION_CODES.O) return true;
        return !receiverHolds(r, ai.applicationInfo.uid, ai.packageName);
    }

    /** The app op of a required permission (BroadcastQueue.noteOpForManifestReceiver). */
    private static boolean opAllowed(String p, int uid, String pkg) {
        int op = android.app.AppOpsManager.permissionToOpCode(p);
        return op == android.app.AppOpsManager.OP_NONE || !android.os.UserHandle.isApp(uid) || Broker.appOps.checkOperation(op, uid, pkg) == android.app.AppOpsManager.MODE_ALLOWED;
    }

    static boolean receiverHolds(Br r, int uid, String pkg) {
        if (r.requiredPermissions != null) for (String p : r.requiredPermissions)
            if (Am.checkComponentPermission(p, -1, uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED || !opAllowed(p, uid, pkg)) return false;
        if (r.excludedPermissions != null) for (String p : r.excludedPermissions)
            if (Am.checkComponentPermission(p, -1, uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED) return false;
        if (r.excludedPackages != null) for (String p : r.excludedPackages) if (p.equals(pkg)) return false;
        return true;
    }

    /** Delivers from r.next on (queue thread): unordered registered receivers at once, the others one at a time. */
    static void dispatch(Br r) {
        synchronized (LOCK) {
            if (r.waitingFor != null) return;
            while (r.next < r.receivers.size() && !r.aborted) {
                Object o = r.receivers.get(r.next++);
                if (skip(r, o)) continue;
                try {
                    if (o instanceof Bf) {
                        Bf bf = (Bf) o;
                        if (!REGISTERED.containsKey(bf.rl.receiver.asBinder())) continue;   // unregistered meanwhile
                        Intent in = new Intent(r.intent);
                        bf.rl.app.scheduleRegisteredReceiver(bf.rl.receiver, in, r.resultCode, r.resultData, r.resultExtras,
                                r.ordered, r.sticky, !r.ordered, r.userId, ActivityManager.PROCESS_STATE_RECEIVER, r.callingUid, r.callerPackage);
                        if (r.ordered) { await(r, bf.rl.receiver.asBinder()); return; }
                    } else {
                        ActivityInfo ai = ((ResolveInfo) o).activityInfo;
                        Pm.Pkg pkg = Am.pm.byName.get(ai.packageName);
                        String proc = ai.processName != null ? ai.processName : ai.packageName;
                        ReceiverInfo ri = new ReceiverInfo();
                        ri.intent = new Intent(r.intent).setComponent(new android.content.ComponentName(ai.packageName, ai.name));
                        ri.data = r.resultData; ri.extras = r.resultExtras; ri.resultCode = r.resultCode; ri.assumeDelivered = false;
                        ri.sendingUser = r.userId; ri.processState = ActivityManager.PROCESS_STATE_RECEIVER; ri.sendingUid = r.callingUid;
                        ri.sendingPackage = r.callerPackage; ri.registered = false; ri.ordered = r.ordered; ri.sticky = r.sticky;
                        ri.activityInfo = ai; ri.compatInfo = CompatibilityInfo.DEFAULT_COMPATIBILITY_INFO; ri.sync = r.ordered;
                        r.waitingFor = PENDING_PROC; r.deadline = SystemClock.uptimeMillis() + TIMEOUT_MS;
                        if (!ACTIVE.contains(r)) ACTIVE.add(r);
                        scheduleTimeout(r);
                        D.log("broker: broadcast " + r.intent.getAction() + " -> manifest receiver " + ai.name);
                        Am.withProcess(pkg, proc, t -> {
                            synchronized (LOCK) { if (r.waitingFor == PENDING_PROC) r.waitingFor = t.asBinder(); }   // finishReceiver(app thread)
                            t.scheduleReceiverList(List.of(ri));
                        });
                        return;
                    }
                } catch (RemoteException e) {
                    D.log("broker: broadcast delivery failed: " + e);
                }
            }
            ACTIVE.remove(r);
            Life.changed();
            if (r.resultTo != null && r.callerApp != null) {   // final result to the sender (sendOrderedBroadcast)
                try {
                    r.callerApp.scheduleRegisteredReceiver(r.resultTo, new Intent(r.intent), r.resultCode, r.resultData, r.resultExtras,
                            false, false, true, r.userId, ActivityManager.PROCESS_STATE_RECEIVER, r.callingUid, r.callerPackage);
                } catch (RemoteException e) { D.log("broker: broadcast result: " + e); }
            } else if (r.resultTo != null) {   // a sender without an app process (the shell's `am broadcast`): to its receiver directly, as performReceiveLocked
                try {
                    r.resultTo.performReceive(new Intent(r.intent), r.resultCode, r.resultData, r.resultExtras, false, false, r.userId);
                } catch (RemoteException e) { D.log("broker: broadcast result: " + e); }
            }
        }
    }
    static final IBinder PENDING_PROC = new android.os.Binder();   // waiting for the receiver's process to attach

    static void await(Br r, IBinder who) {
        r.waitingFor = who; r.deadline = SystemClock.uptimeMillis() + TIMEOUT_MS;
        if (!ACTIVE.contains(r)) ACTIVE.add(r);
        scheduleTimeout(r);
    }

    static void scheduleTimeout(Br r) {
        long d = r.deadline;
        Q.schedule(() -> {
            synchronized (LOCK) {
                if (r.waitingFor == null || r.deadline != d) return;
                D.log("broker: broadcast " + r.intent.getAction() + ": receiver did not finish in " + TIMEOUT_MS + " ms, next");
                r.waitingFor = null;
            }
            dispatch(r);
        }, TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** AMS.finishReceiver: who is the IIntentReceiver (registered) or the app thread (manifest receiver). */
    static void finish(IBinder who, int resultCode, String resultData, Bundle resultExtras, boolean abort, int flags) {
        Br found = null;
        synchronized (LOCK) {
            for (Br r : ACTIVE) if (r.waitingFor == who) { found = r; break; }
            if (found == null) return;
            if (found.ordered) {
                found.resultCode = resultCode; found.resultData = resultData; found.resultExtras = resultExtras;
                if (abort && (found.intent.getFlags() & Intent.FLAG_RECEIVER_NO_ABORT) == 0) found.aborted = true;
            }
            found.waitingFor = null;
        }
        Br r = found;
        Q.execute(() -> dispatch(r));
    }
}
