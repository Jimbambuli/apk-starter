package ahl;

import android.os.Binder;
import android.os.IBinder;
import android.os.PermissionEnforcer;
import android.os.Process;
import android.os.UserHandle;
import com.android.server.location.AhlLocation;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The broker (Vermittler): unchanged AOSP AIDL interfaces (Stub classes of framework.jar) behind its own
 * ServiceManager. One RPC binder socket per installed app uid (bound into that app's sandbox only) plus one for the
 * shell (uid 2000); libbinder gives every call the caller's identity, so Binder.getCallingUid/Pid and
 * clearCallingIdentity behave as with kernel binder.
 */
final class Broker {
    static final Map<String, IBinder> SERVICES = new ConcurrentHashMap<>();
    /**
     * Modules: services made when they are first looked up (or an event of theirs is wanted, EVENTS). A module is one AIDL
     * stub class and one line here; its constructor opens nothing (no library, thread, process, D-Bus) and looks up no
     * other service; what it opens on use it closes after its last user (ON_PROCESS_DIED); other modules only through
     * service(). A supplier that gives null: the desktop does not have it, "no such service".
     */
    static final Map<String, java.util.function.Supplier<IBinder>> LAZY = new ConcurrentHashMap<>();
    /** A module whose binder every app takes when it starts, without calling it (bindApplication: TrafficStats.init takes
     *  netstats): it stands for the module and makes it on the first call. */
    static final class OnCall extends Binder {
        private final String name;
        private final java.util.function.Supplier<IBinder> make;
        private IBinder made;
        OnCall(String name, String descriptor, java.util.function.Supplier<IBinder> make) { super(descriptor); this.name = name; this.make = make; }
        private synchronized IBinder made() {
            if (made == null) { made = make.get(); D.log("broker: service " + name + " created"); }
            return made;
        }
        @Override protected boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
            return made().transact(code, d, r, f);
        }
    }
    static IBinder service(String n) {
        IBinder b = SERVICES.get(n);
        java.util.function.Supplier<IBinder> s = b == null ? LAZY.get(n) : null;
        if (s == null) return b;
        long id = Binder.clearCallingIdentity();
        try {
            synchronized (s) {
                b = SERVICES.get(n);
                if (b != null || LAZY.get(n) != s) return b;   // made, or failed, meanwhile
                try { b = s.get(); }
                catch (Throwable e) { D.log("broker: no service " + n + ": " + android.util.Log.getStackTraceString(e)); LAZY.remove(n); }
                if (b != null) { SERVICES.put(n, b); D.log("broker: service " + n + " created"); }
                return b;
            }
        } finally { Binder.restoreCallingIdentity(id); }
    }
    /** Module hook: a process of uid ended (last: no other of that uid is left). */
    interface Died { void processDied(int uid, int pid, boolean last); }
    static final List<Died> ON_PROCESS_DIED = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** What may still come without any app running (alarms, jobs ...): the broker stays while one says so (Life). A module
     *  calls Life.changed() when its answer changes. */
    static final List<java.util.function.BooleanSupplier> PENDING = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Broadcasts a module sends: the module is made when a receiver for one of them is registered, or declared in the
     *  manifest of a package (up to maxTarget, holding permission) that was started once, and hears of it. */
    static final class Event {
        final String service, permission; final int maxTarget;
        Event(String service, String permission, int maxTarget) { this.service = service; this.permission = permission; this.maxTarget = maxTarget; }
    }
    interface Receives { void receiver(String action, int uid); }
    static final Map<String, Event> EVENTS = new HashMap<>();
    static void receiver(String action, int uid) {
        Event e = EVENTS.get(action);
        IBinder b = e == null ? null : service(e.service);
        if (b instanceof Receives) ((Receives) b).receiver(action, uid);
    }
    /** The manifest receivers of a package for EVENTS (at start, and when a package is first started). */
    static void manifestReceivers(Pm.Pkg k) {
        if (!k.started) return;
        for (Map.Entry<String, Event> e : EVENTS.entrySet()) if (declares(k, e)) receiver(e.getKey(), k.uid);
    }
    private static boolean declares(Pm.Pkg k, Map.Entry<String, Event> e) {
        if (k.p.applicationInfo.targetSdkVersion > e.getValue().maxTarget || e.getValue().permission != null && !k.granted.contains(e.getValue().permission)) return false;
        for (android.content.pm.PackageParser.Activity a : k.p.receivers) for (android.content.pm.PackageParser.ActivityIntentInfo i : a.intents) if (i.hasAction(e.getKey())) return true;
        return false;
    }
    /** A manifest receiver of the uid's package waits for events of the service. */
    static boolean declares(int uid, String service) {
        Pm.Pkg k = pm.forUid(uid);
        if (k != null && k.started) for (Map.Entry<String, Event> e : EVENTS.entrySet()) if (e.getValue().service.equals(service) && declares(k, e)) return true;
        return false;
    }
    static final Set<String> SEEN = ConcurrentHashMap.newKeySet();
    static final PermissionEnforcer ENF = new PermissionEnforcer() {};
    static Pm pm;
    static RuntimePermissions rt;
    static Keystore keystore;
    static AppOps appOps;

    /** Logs the first call of each kind per caller uid, and every new serving thread. */
    static void who(String what) {
        int uid = Binder.getCallingUid();
        if (SEEN.add(what + "/" + uid)) D.log("broker: " + what + " from uid " + uid + " pid " + Binder.getCallingPid());
        Thread t = Thread.currentThread();
        if (SEEN.add("thread/" + t.getId())) D.log("broker: serving thread " + t.getId() + " " + t.getName() + " (first call " + what + " uid " + uid + ")");
    }

    /** Called for AIDL methods this broker does not implement (AbstractMethodError): logged once, caller gets an exception. */
    static RuntimeException unimplemented(Binder stub, int code) {
        String n;
        try { n = (String) stub.getClass().getMethod("getTransactionName", int.class).invoke(stub, code); }
        catch (ReflectiveOperationException e) { n = String.valueOf(code); }
        String what = stub.getClass().getSuperclass().getEnclosingClass().getSimpleName() + "." + n;
        if (SEEN.add("unimpl/" + what)) D.log("broker: UNIMPLEMENTED " + what);
        return new UnsupportedOperationException("ahl broker: " + what + " not implemented");
    }

    static final class Sm extends android.os.IServiceManager.Stub {
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw unimplemented(this, code); }
        }
        /** Services whose SELinux type is only a system_api_service (system/sepolicy service.te, service_contexts): servicemanager
         *  lets the system's domains and privileged/platform apps find them (priv_app.te, platform_app.te: system_api_service
         *  find), not untrusted_app. Of these the broker serves overlay (an app's OverlayManager then works on its own
         *  self-targeting overlays, OverlayManager.commit with no service). */
        static final Set<String> SYSTEM_API = Set.of("overlay");
        static final List<String> APP_HALS = List.of("android.hardware.media.c2.IComponentStore/", "android.hardware.graphics.allocator.IAllocator/",
                "mapper/");
        /** servicemanager's Access::canFind for the calling uid */
        static boolean canFind(String n) {
            int uid = Binder.getCallingUid();
            // the Codec2 stores, the graphics allocator and its mapper: for apps too, not for isolated processes (system/sepolicy
            // technical_debt.cil: hal_codec2_client and hal_graphics_allocator_client are appdomain without isolated_app, and
            // hal_graphics_allocator.te lets the allocator's clients find the mapper; an app's MediaCodec runs CCodec in its own
            // process, which allocates and maps its buffers)
            for (String h : APP_HALS) if (n.startsWith(h)) return !Process.isIsolated(uid);
            // HAL instances: for the system, not for apps (on a device the SELinux check of servicemanager)
            if (Hals.declared(n)) return UserHandle.getAppId(uid) < Process.FIRST_APPLICATION_UID;
            if (!SYSTEM_API.contains(n)) return true;
            if (UserHandle.getAppId(uid) < Process.FIRST_APPLICATION_UID) return true;
            Pm.Pkg k = pm.forUid(uid);
            return k != null && k.priv;
        }
        public IBinder getService(String n) { who("servicemanager.getService"); return canFind(n) ? serviceOrStart(n) : null; }
        /** a declared HAL instance not added yet: its process starts (servicemanager's tryStartService), null meanwhile */
        static IBinder serviceOrStart(String n) {
            IBinder b = service(n);
            if (b == null && Hals.declared(n)) Hals.start(n);
            else if (b == null) Hals.startLazy(n);   // a lazy native service (artd)
            return b;
        }
        public IBinder checkService(String n) { return getService(n); }
        public android.os.Service getService2(String n) {
            who("servicemanager.getService2");
            IBinder b = canFind(n) ? serviceOrStart(n) : null;
            if (b == null && SEEN.add("nosvc/" + n)) D.log("broker: no service " + n);
            android.os.ServiceWithMetadata w = new android.os.ServiceWithMetadata();
            w.service = b; // null = not found, as servicemanager answers
            return android.os.Service.serviceWithMetadata(w);
        }
        public android.os.Service checkService2(String n) { return getService2(n); }
        public void addService(String n, IBinder b, boolean iso, int prio) {
            java.util.Map<String, IBinder> published = SystemServices.PUBLISHED.get();   // a system service the broker starts (in-process)
            if (published != null) { published.put(n, b); return; }
            if (Hals.add(n, b)) { Rpc.serviceAdded(n, b); return; }   // a HAL process' declared instance
            // on the device-ART path the system services of this process (SystemServices.boot) and the system's native
            // processes (uid 1000, and the native services' own uids: keystore2) add theirs, as on a device (servicemanager:
            // the SELinux contexts of system_server and the native services)
            if (System.getenv("AHL_DEVICE_ART") != null && (Binder.getCallingPid() == Process.myPid() || Binder.getCallingUid() == Process.SYSTEM_UID
                    || Hals.nativeUid(Binder.getCallingUid()))) {
                SERVICES.put(n, b);
                // servicemanager's binderDied: a dead process' service is not handed out any more (its next process adds it again)
                if (Binder.getCallingPid() != Process.myPid()) {
                    try { b.linkToDeath(() -> { if (SERVICES.remove(n, b)) D.log("broker: service " + n + " died"); }, 0); }
                    catch (android.os.RemoteException e) { SERVICES.remove(n, b); return; }
                }
                Rpc.serviceAdded(n, b); Hals.notifyAdded(n, b); return;
            }
            throw new SecurityException("addService not allowed for uid " + Binder.getCallingUid()); // servicemanager: SELinux denies apps
        }
        /** a lazy service (LazyServiceRegistrar: ART's artd) registers its client callback; the broker never reports "no
         *  clients", so the service stays as long as the broker */
        public void registerClientCallback(String n, IBinder b, android.os.IClientCallback c) { mayFind(n); Objects.requireNonNull(c, "Null callback"); }
        public String[] listServices(int prio) { Set<String> s = new TreeSet<>(SERVICES.keySet()); s.addAll(LAZY.keySet()); s.removeIf(n -> !canFind(n)); return s.toArray(new String[0]); }
        // as servicemanager (ServiceManager.cpp): what the caller may not find is refused (there: SELinux), a null callback too
        private static void mayFind(String n) { if (!canFind(n)) throw new SecurityException("SELinux"); }
        /** the VINTF manifests: the device's and the framework's fragments (Hals) and the CAS HAL's APEX fragment (base_vendor.mk's com.android.hardware.cas) */
        public boolean isDeclared(String n) { mayFind(n); return Hals.declaredAnywhere(n) || Cas.NAME.equals(n); }
        public String[] getDeclaredInstances(String iface) {
            List<String> r = new ArrayList<>(Hals.declaredInstances(iface));
            if (Cas.NAME.startsWith(iface + "/")) r.add(Cas.NAME.substring(iface.length() + 1));
            return r.stream().filter(i -> canFind(iface + "/" + i)).toArray(String[]::new);
        }
        /** only the CAS HAL comes from an APEX; no instance is reached over a network (no accessor) */
        public String updatableViaApex(String n) { mayFind(n); return Cas.NAME.equals(n) ? Cas.APEX : null; }
        public String[] getUpdatableNames(String apex) { return Cas.APEX.equals(apex) && canFind(Cas.NAME) ? new String[] {Cas.NAME} : new String[0]; }
        public android.os.ConnectionInfo getConnectionInfo(String n) { mayFind(n); return null; }
        public void registerForNotifications(String n, android.os.IServiceCallback c) {
            mayFind(n); Objects.requireNonNull(c, "Null callback"); Hals.registerForNotifications(n, c);
        }
        public void unregisterForNotifications(String n, android.os.IServiceCallback c) {
            mayFind(n); Objects.requireNonNull(c, "Null callback"); Hals.unregisterForNotifications(n, c);
        }
        /** the services the caller may find, with the pid that serves them: this process, or the HAL process that added it */
        public android.os.ServiceDebugInfo[] getServiceDebugInfo() {
            List<android.os.ServiceDebugInfo> r = new ArrayList<>();
            for (String n : listServices(0)) {
                android.os.ServiceDebugInfo i = new android.os.ServiceDebugInfo();
                i.name = n; i.debugPid = Hals.pid(n, Process.myPid()); r.add(i);
            }
            return r.toArray(new android.os.ServiceDebugInfo[0]);
        }
    }

    static final class Perm extends android.permission.IPermissionManager.Stub {
        final RuntimePermissions rt;
        Perm(RuntimePermissions rt) { super(ENF); this.rt = rt; }
        /** PermissionManagerService.checkAutoRevokeAccess: WHITELIST_AUTO_REVOKE_PERMISSIONS or the installer of record;
         *  null for an unknown package */
        private static Pm.Pkg autoRevokeAccess(String pkg) {
            java.util.Objects.requireNonNull(pkg);
            Pm.Pkg k = pm.byName.get(pkg), me = pm.forUid(Binder.getCallingUid());
            boolean installer = k != null && me != null && me.name.equals(k.installer);
            if (!installer && context.checkCallingOrSelfPermission(android.Manifest.permission.WHITELIST_AUTO_REVOKE_PERMISSIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Caller must either hold " + android.Manifest.permission.WHITELIST_AUTO_REVOKE_PERMISSIONS + " or be the installer on record");
            return k == null || k.p == null ? null : k;
        }
        /** the exemption from auto revoke is the app op AUTO_REVOKE_PERMISSIONS_IF_UNUSED set to ignored */
        public boolean isAutoRevokeExempted(String pkg, int userId) {
            Pm.Pkg k = autoRevokeAccess(pkg);
            if (k == null) return false;
            long id = Binder.clearCallingIdentity();
            try { return ((AppOps) service("appops")).checkOperation(android.app.AppOpsManager.OP_AUTO_REVOKE_PERMISSIONS_IF_UNUSED, UserHandle.getUid(userId, k.uid), pkg) == android.app.AppOpsManager.MODE_IGNORED; }
            finally { Binder.restoreCallingIdentity(id); }
        }
        /** setAutoRevokeExemptedInternal: not over the user's choice (AUTO_REVOKE_MANAGED_BY_INSTALLER no longer allowed) */
        public boolean setAutoRevokeExempted(String pkg, boolean exempted, int userId) {
            Pm.Pkg k = autoRevokeAccess(pkg);
            if (k == null) return false;
            AppOps a = (AppOps) service("appops");
            int uid = UserHandle.getUid(userId, k.uid);
            long id = Binder.clearCallingIdentity();
            try {
                if (a.checkOperation(android.app.AppOpsManager.OP_AUTO_REVOKE_MANAGED_BY_INSTALLER, uid, pkg) != android.app.AppOpsManager.MODE_ALLOWED) return false;
                a.setMode(android.app.AppOpsManager.OP_AUTO_REVOKE_PERMISSIONS_IF_UNUSED, uid, pkg, exempted ? android.app.AppOpsManager.MODE_IGNORED : android.app.AppOpsManager.MODE_ALLOWED);
                return true;
            } finally { Binder.restoreCallingIdentity(id); }
        }
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw unimplemented(this, code); }
        }
        /** PermissionService.getPermissionRequestState: granted; else requestable if it is a runtime permission the calling
         *  package requested (no permission flags here: nothing is user- or policy-fixed). */
        public int getPermissionRequestState(String pkg, String p, int deviceId) {
            who("permissionmgr.getPermissionRequestState");
            Objects.requireNonNull(p); Objects.requireNonNull(pkg);
            int uid = Binder.getCallingUid();
            if (checkUidPermission(uid, p, deviceId) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                return android.content.Context.PERMISSION_REQUEST_STATE_GRANTED;
            Pm.Pkg k = pm.byName.get(pkg);
            android.content.pm.PermissionInfo i = pm.permissionInfo(p, 0);
            if (k == null || k.uid != uid || i == null || i.getProtection() != android.content.pm.PermissionInfo.PROTECTION_DANGEROUS
                    || !k.p.requestedPermissions.contains(p))
                return android.content.Context.PERMISSION_REQUEST_STATE_UNREQUESTABLE;
            return android.content.Context.PERMISSION_REQUEST_STATE_REQUESTABLE;
        }
        /** PermissionManagerService.AttributionSourceRegistry: the attribution sources an app registered for itself (ContextImpl
         *  for a context with a next source), each with the chain before it that was registered too; isolated uids are not resolved */
        private final WeakHashMap<IBinder, android.content.AttributionSource> attributions = new WeakHashMap<>();
        public IBinder registerAttributionSource(android.content.AttributionSourceState state) {
            IBinder token = new Binder();
            android.content.AttributionSource source = new android.content.AttributionSource(state).withToken(token);
            int callingUid = Binder.getCallingUid(), sourceUid = source.getUid();
            if (sourceUid != callingUid && checkUidPermission(callingUid, android.Manifest.permission.UPDATE_APP_OPS_STATS, android.content.Context.DEVICE_ID_DEFAULT)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("Cannot register attribution source for uid:" + sourceUid + " from uid:" + callingUid);
            Pm.Pkg k = source.getPackageName() == null ? null : pm.byName.get(source.getPackageName());
            if (k == null || k.uid != sourceUid) throw new SecurityException("Cannot register attribution source for package:" + source.getPackageName() + " from uid:" + callingUid);
            android.content.AttributionSource next = source.getNext();
            if (next != null && next.getNext() != null && !isRegistered(next)) throw new SecurityException("Cannot register forged attribution source:" + source);
            synchronized (attributions) { attributions.put(token, source.withDefaultToken()); }
            return token;
        }
        public boolean isRegisteredAttributionSource(android.content.AttributionSourceState state) { return isRegistered(new android.content.AttributionSource(state)); }
        private boolean isRegistered(android.content.AttributionSource source) {
            synchronized (attributions) {
                android.content.AttributionSource cached = attributions.get(source.getToken());
                return cached != null && cached.equalsExceptToken(source);
            }
        }
        public int checkUidPermission(int uid, String p, int deviceId) {
            who("permissionmgr.checkUidPermission");
            if (UserHandle.getAppId(uid) == Process.SHELL_UID || Instrument.Delegate.forUid(uid, p))   // AccessCheckDelegate.checkUidPermission
                return Pm.shellHolds(p) ? android.content.pm.PackageManager.PERMISSION_GRANTED : android.content.pm.PackageManager.PERMISSION_DENIED;
            Pm.Pkg k = pm.forUid(uid);
            return k != null && pm.holds(k, p) ? android.content.pm.PackageManager.PERMISSION_GRANTED
                    : android.content.pm.PackageManager.PERMISSION_DENIED;
        }
        /** SystemConfig split permissions (permission added for old targetSdk, etc/permissions/platform.xml): Bluetooth's. */
        public java.util.List<android.content.pm.permission.SplitPermissionInfoParcelable> getSplitPermissions() {
            java.util.List<android.content.pm.permission.SplitPermissionInfoParcelable> l = new ArrayList<>();
            for (String old : new String[] {android.Manifest.permission.BLUETOOTH, android.Manifest.permission.BLUETOOTH_ADMIN})
                l.add(new android.content.pm.permission.SplitPermissionInfoParcelable(old, List.of(Bluetooth.SCAN, Bluetooth.CONNECT, Bluetooth.ADVERTISE), android.os.Build.VERSION_CODES.S));
            return l;
        }
        public android.content.pm.PermissionInfo getPermissionInfo(String name, String opPkg, int flags) {
            who("permissionmgr.getPermissionInfo");
            return pm.permissionInfo(name, flags);
        }
        /** PermissionService.addPermission/removePermission: dynamic permissions in the caller's <permission-tree> (Pm) */
        public boolean addPermission(android.content.pm.PermissionInfo info, boolean async) {
            try { return pm.addPermission(info); } catch (java.io.IOException e) { throw new IllegalStateException(e); }
        }
        public void removePermission(String name) {
            try { pm.removePermission(name); } catch (java.io.IOException e) { throw new IllegalStateException(e); }
        }
        public android.content.pm.PermissionGroupInfo getPermissionGroupInfo(String name, int flags) {
            who("permissionmgr.getPermissionGroupInfo");
            return pm.permissionGroupInfo(name, flags);
        }
        /** PermissionService.isPermissionRevokedByPolicy: not granted and fixed by policy (POLICY_FIXED); never set here,
         *  no device policy */
        public boolean isPermissionRevokedByPolicy(String pkg, String p, String dev, int userId) {
            if (userId != android.os.UserHandle.getCallingUserId() && Am.checkComponentPermission(android.Manifest.permission.INTERACT_ACROSS_USERS_FULL,
                    android.os.Binder.getCallingPid(), android.os.Binder.getCallingUid(), 0, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("isPermissionRevokedByPolicy: Neither user " + android.os.Binder.getCallingUid() + " nor current process has android.permission.INTERACT_ACROSS_USERS_FULL.");
            if (pm.byName.get(pkg) == null || checkPermission(pkg, p, dev, userId) == android.content.pm.PackageManager.PERMISSION_GRANTED) return false;
            return (rt.getFlags(pkg, p, userId) & android.content.pm.PackageManager.FLAG_PERMISSION_POLICY_FIXED) != 0;
        }
        public int checkPermission(String pkg, String p, String dev, int userId) {
            who("permissionmgr.checkPermission");
            Pm.Pkg k = pm.byName.get(pkg);
            return k == null ? android.content.pm.PackageManager.PERMISSION_DENIED : checkUidPermission(k.uid, p, 0);
        }
        public android.content.pm.ParceledListSlice<android.content.pm.PermissionInfo> queryPermissionsByGroup(String g, int flags) {
            who("permissionmgr.queryPermissionsByGroup"); return new android.content.pm.ParceledListSlice<>(pm.permissionsByGroup(g, flags));
        }
        public android.content.pm.ParceledListSlice<android.content.pm.PermissionGroupInfo> getAllPermissionGroups(int flags) {
            return new android.content.pm.ParceledListSlice<>(pm.allPermissionGroups(flags));
        }
        public void grantRuntimePermission(String pkg, String p, String dev, int userId) { who("permissionmgr.grantRuntimePermission"); rt.setGranted(pkg, p, true, userId); }
        public void revokeRuntimePermission(String pkg, String p, String dev, int userId, String reason) { who("permissionmgr.revokeRuntimePermission"); rt.setGranted(pkg, p, false, userId); }
        public int getPermissionFlags(String pkg, String p, String dev, int userId) { who("permissionmgr.getPermissionFlags"); return rt.getFlags(pkg, p, userId); }
        public void updatePermissionFlags(String pkg, String p, int mask, int values, boolean adjustPolicy, String dev, int userId) {
            who("permissionmgr.updatePermissionFlags"); rt.updateFlags(pkg, p, mask, values, userId);
        }
        public void updatePermissionFlagsForAllApps(int mask, int values, int userId) { rt.updateFlagsForAllApps(mask, values, userId); }
        /** Installers allowlist all restricted permissions, unless they say otherwise (SessionParams). */
        public List<String> getAllowlistedRestrictedPermissions(String pkg, int flags, int userId) {
            Pm.Pkg k = pm.byName.get(pkg);
            List<String> l = new ArrayList<>();
            if (k != null) for (String p : k.p.requestedPermissions) {
                android.content.pm.PermissionInfo i = pm.permissionInfo(p, 0);
                if (i != null && i.isRestricted()) l.add(p);
            }
            return l;
        }
        public boolean addAllowlistedRestrictedPermission(String pkg, String p, int flags, int userId) { return getAllowlistedRestrictedPermissions(pkg, flags, userId).contains(p); }
        /** The role controller takes the SMS app's restricted permissions off the system allowlist when another app becomes
         *  the default (Permissions.revokeAsUser): the installer's allowlist above still has them, nothing changes. */
        public boolean removeAllowlistedRestrictedPermission(String pkg, String p, int flags, int userId) { return false; }
        public boolean shouldShowRequestPermissionRationale(String pkg, String p, int deviceId, int userId) { return rt.shouldShowRationale(pkg, p, userId); }
        public void addOnPermissionsChangeListener(android.permission.IOnPermissionsChangeListener l) { rt.addListener(l); }
        public void removeOnPermissionsChangeListener(android.permission.IOnPermissionsChangeListener l) { rt.removeListener(l); }
    }

    /**
     * PermissionChecker ("permission_checker", PermissionManagerService.PermissionCheckerService): every attribution of
     * the chain, but the data source itself, must hold the permission (checkComponentPermission: root/system uids have all). No app ops service: every
     * op is in its default mode (allowed), so a held runtime permission is GRANTED, never SOFT_DENIED. An app op permission (MEDIA_ROUTING_CONTROL,
     * MANAGE_EXTERNAL_STORAGE ...) as checkAppOpPermission: the mode of its op decides, the permission only in MODE_DEFAULT.
     */
    static final class PermChecker extends android.permission.IPermissionChecker.Stub {
        public int checkPermission(String p, android.content.AttributionSourceState s, String msg, boolean forDataDelivery,
                boolean startDataDelivery, boolean fromDatasource, int attributedOp) {
            who("permission_checker.checkPermission");
            Objects.requireNonNull(p); Objects.requireNonNull(s);
            android.content.pm.PermissionInfo i = pm.permissionInfo(p, 0);
            if (i != null && i.isAppOp()) return checkAppOpPermission(p, new android.content.AttributionSource(s), fromDatasource);
            for (android.content.AttributionSource a = new android.content.AttributionSource(s), first = a; a != null; a = a.getNext())
                if (!(fromDatasource && a == first) && Am.checkComponentPermission(p, -1, a.getUid(), 0, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                    return PERMISSION_HARD_DENIED;
            return PERMISSION_GRANTED;
        }
        /** PermissionCheckerService.checkAppOpPermission: each attribution of the chain, but the data source itself, by the mode of the
         *  permission's op (of an app; other uids: allowed), in MODE_DEFAULT by the permission */
        private static int checkAppOpPermission(String p, android.content.AttributionSource first, boolean fromDatasource) {
            int op = android.app.AppOpsManager.permissionToOpCode(p);
            if (op < 0) return PERMISSION_HARD_DENIED;
            for (android.content.AttributionSource a = first; a != null; a = a.getNext()) {
                if (fromDatasource && a == first) continue;
                int m = UserHandle.isApp(a.getUid()) ? appOps.checkOperation(op, a.getUid(), a.getPackageName()) : android.app.AppOpsManager.MODE_ALLOWED;
                if (m == android.app.AppOpsManager.MODE_IGNORED || m == android.app.AppOpsManager.MODE_ERRORED) return PERMISSION_HARD_DENIED;
                if (m == android.app.AppOpsManager.MODE_DEFAULT && Am.checkComponentPermission(p, -1, a.getUid(), 0, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                    return PERMISSION_HARD_DENIED;
            }
            return PERMISSION_GRANTED;
        }
        /** PermissionCheckerService.checkOp: the app ops of those a source acts for (of itself, if it acts for none). */
        public int checkOp(int op, android.content.AttributionSourceState s, String msg, boolean forDataDelivery, boolean startDataDelivery) {
            android.content.AttributionSource a = new android.content.AttributionSource(s);
            do {
                if (a.getNext() != null) a = a.getNext();
                int m = UserHandle.isApp(a.getUid()) ? appOps.checkOperation(op, a.getUid(), a.getPackageName()) : android.app.AppOpsManager.MODE_ALLOWED;
                if (m == android.app.AppOpsManager.MODE_ERRORED) return PERMISSION_HARD_DENIED;
                if (m == android.app.AppOpsManager.MODE_IGNORED) return PERMISSION_SOFT_DENIED;
            } while (a.getNext() != null);
            return PERMISSION_GRANTED;
        }
        public void finishDataDelivery(int op, android.content.AttributionSourceState s, boolean fromDatasource) {}
    }

    /** UserManager ("user"): one user (0), the desktop user, always running and unlocked, no restrictions. */
    static final class Users extends android.os.IUserManager.Stub {
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw unimplemented(this, code); }
        }
        public boolean isUserUnlocked(int u) { return u == 0; }
        public boolean isUserUnlockingOrUnlocked(int u) { return u == 0; }
        public boolean isUserRunning(int u) { return u == 0; }
        /** UserManagerService.checkQueryOrCreateUsersPermission */
        static void queryOrCreate(String what) {
            int pid = Binder.getCallingPid(), uid = Binder.getCallingUid();
            for (String p : new String[] {android.Manifest.permission.MANAGE_USERS, android.Manifest.permission.CREATE_USERS, android.Manifest.permission.QUERY_USERS})
                if (UserHandle.getAppId(uid) == Process.SYSTEM_UID || uid == Process.ROOT_UID
                        || Am.checkComponentPermission(p, pid, uid, 0, -1, true) == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
            throw new SecurityException("You either need MANAGE_USERS, CREATE_USERS, or QUERY_USERS permission to: " + what);
        }
        public boolean isUserOfType(int u, String type) { queryOrCreate("check user type"); return u == 0 && type != null && type.equals(getUserInfo(0).userType); }
        /** one desktop user, no device with several: none can be added (no user, no profile) */
        public int getRemainingCreatableUserCount(String type) { queryOrCreate("get the remaining number of users that can be added."); return 0; }
        public int getRemainingCreatableProfileCount(String type, int u) {
            queryOrCreate("get the remaining number of profiles that can be added to the given user.");
            return 0;
        }
        /** no other user was ever in the foreground */
        public int getPreviousUserToEnterForeground() { queryOrCreate("get previous user"); return UserHandle.USER_NULL; }
        /** No profiles of any kind (one desktop user): UserManagerService.canAddPrivateProfile answers false then. */
        public boolean canAddPrivateProfile(int u) { return false; }
        /**
         * `dumpsys user` (UserManagerService.dump, its lines that tools parse, e.g. bedstead's AdbUserParser): user 0 as the
         * one user, no switchable users, not headless; the user types are AOSP's own (UserTypeFactory, unchanged). DUMP.
         */
        @Override protected void dump(java.io.FileDescriptor fd, java.io.PrintWriter pw, String[] args) {
            Windows.enforceDump();
            android.content.pm.UserInfo u = getUserInfo(0);
            pw.println("Current user: 0");
            pw.println();
            pw.println("Users:");
            pw.println("  " + u + " serialNo=" + u.serialNumber + " isPrimary=" + u.isPrimary());
            pw.println("    Type: " + u.userType);
            pw.println("    Flags: " + u.flags + " (" + android.content.pm.UserInfo.flagsToString(u.flags) + ")");
            pw.println("    State: RUNNING_UNLOCKED");
            pw.println("    Created: <unknown>");
            pw.println("    Last logged in: <unknown>");
            pw.println("    Last logged in fingerprint: " + android.os.Build.FINGERPRINT);
            pw.println("    Start time: <unknown>");
            pw.println("    Unlock time: <unknown>");
            pw.println("    Last entered foreground: <unknown>");
            pw.println("    Has profile owner: false");
            pw.println("    Restrictions:");
            synchronized (restrictions) {
                if (restrictions.isEmpty()) pw.println("      none");
                for (String r : restrictions) pw.println("      " + r);
            }
            pw.println("    Device policy restrictions:");
            pw.println("      null");
            pw.println("    Effective restrictions:");
            synchronized (restrictions) {
                if (restrictions.isEmpty()) pw.println("      none");
                for (String r : restrictions) pw.println("      " + r);
            }
            pw.println();
            pw.println("Device properties:");
            pw.println("  Started users state: [0=RUNNING_UNLOCKED]");
            pw.println("  Cached user IDs: [0]");
            pw.println();
            pw.println("  Supports switchable users: false");
            pw.println("  Max switchable users: 1");
            pw.println("  All guests ephemeral: false");
            pw.println("  Force ephemeral users: false");
            pw.println("  Is headless-system mode: false");
            pw.println("  Is main user permanent admin: false");
            pw.println("Can add private profile: false");
            pw.println();
            android.util.ArrayMap<String, com.android.server.pm.UserTypeDetails> types = com.android.server.pm.UserTypeFactory.getUserTypes();
            pw.println("User types (" + types.size() + " types):");
            for (int i = 0; i < types.size(); i++) {
                pw.println("    " + types.keyAt(i) + ": ");
                types.valueAt(i).dump(pw, "        ");
            }
            pw.println();
        }
        public android.content.pm.UserInfo getUserInfo(int u) {
            return u != 0 ? null : new android.content.pm.UserInfo(0, "Owner", null,
                    android.content.pm.UserInfo.FLAG_ADMIN | android.content.pm.UserInfo.FLAG_PRIMARY | android.content.pm.UserInfo.FLAG_FULL
                    | android.content.pm.UserInfo.FLAG_MAIN,   // the desktop user is the main user (no headless system user)
                    android.os.UserManager.USER_TYPE_FULL_SYSTEM);
        }
        public android.content.pm.UserInfo getProfileParent(int u) { return null; }
        /** UserManagerService.isSameProfileGroup: no profiles, every user is its own group */
        public boolean isSameProfileGroup(int u, int other) { return u == other; }
        // restrictions: none by default; holders of MANAGE_USERS set them (UserManagerService.setUserRestriction), for the broker's lifetime
        final java.util.Set<String> restrictions = java.util.concurrent.ConcurrentHashMap.newKeySet();
        public boolean hasUserRestriction(String key, int u) { return u == 0 && restrictions.contains(key); }
        /** UserManagerService.hasBaseUserRestriction: those set for the user (no device owner adds others here) */
        public boolean hasBaseUserRestriction(String key, int u) { return hasUserRestriction(key, u); }
        /** the one user: the system user is the primary one */
        public android.content.pm.UserInfo getPrimaryUser() { return getUserInfo(0); }
        public android.os.Bundle getUserRestrictions(int u) { android.os.Bundle b = new android.os.Bundle(); if (u == 0) for (String r : restrictions) b.putBoolean(r, true); return b; }
        // application restrictions (device policy / managed configurations): none set
        public android.os.Bundle getApplicationRestrictions(String pkg) { return new android.os.Bundle(); }
        public android.os.Bundle getApplicationRestrictionsForUser(String pkg, int u) { return new android.os.Bundle(); }
        public boolean isDemoUser(int u) { return false; }
        public int getUserSerialNumber(int u) { return u == 0 ? 0 : -1; }
        public String getProfileType(int u) { return ""; }   // user 0 is not a profile (UserManagerService: "" then)
        /** user 0 is a full system user: the default properties of its type (UserTypeFactory) */
        public android.content.pm.UserProperties getUserPropertiesCopy(int u) { return new android.content.pm.UserProperties.Builder().build(); }
        public boolean isQuietModeEnabled(int u) { return false; }   // only profiles have a quiet mode
        public boolean isRestricted(int u) { return false; }   // user 0 is a full user, not a restricted profile
        // UserManagerService queries of the one user: serial 0, not headless, foreground, visible, admin, main, no badge
        public int getUserHandle(int serial) { return serial == 0 ? 0 : -1; }
        public boolean isHeadlessSystemUserMode() { return false; }
        public boolean isUserForeground(int u) { return u == 0; }
        public boolean isUserVisible(int u) { return u == 0; }
        public boolean isAdminUser(int u) { return u == 0; }
        public boolean isMainUser(int u) { return u == 0; }
        public int getMainUserId() { return 0; }
        public boolean hasBadge(int u) { return false; }
        /** UserManagerService's checks: system, root, or one of the permissions */
        private static boolean holds(String... perms) {
            int uid = Binder.getCallingUid(), app = UserHandle.getAppId(uid);
            if (app == Process.SYSTEM_UID || uid == Process.ROOT_UID) return true;
            for (String p : perms) if (Am.checkComponentPermission(p, Binder.getCallingPid(), uid, 0, -1, true) == android.content.pm.PackageManager.PERMISSION_GRANTED) return true;
            return false;
        }
        private static final String MANAGE = android.Manifest.permission.MANAGE_USERS, CREATE = android.Manifest.permission.CREATE_USERS,
                QUERY = android.Manifest.permission.QUERY_USERS;
        public java.util.List<android.content.pm.UserInfo> getUsers(boolean excludeDying) {
            if (!holds(MANAGE, CREATE)) throw new SecurityException("You either need MANAGE_USERS or CREATE_USERS permission to: query users");
            return getProfiles(0, false);
        }
        public String getUserName() {
            if (!holds(MANAGE, CREATE, QUERY, android.Manifest.permission.GET_ACCOUNTS_PRIVILEGED))
                throw new SecurityException("You need MANAGE_USERS, CREATE_USERS, QUERY_USERS, or GET_ACCOUNTS_PRIVILEGED permissions to: get user name");
            return getUserInfo(0).name;
        }
        public boolean isForegroundUserAdmin() { return true; }   // user 0, the foreground one, is admin
        public long getUserCreationTime(int u) {
            if (u != UserHandle.getCallingUserId() || getUserInfo(u) == null)
                throw new SecurityException("userId can only be the calling user or a profile associated with this user");
            return getUserInfo(u).creationTime;
        }
        /** UserManagerService.getUserStartRealtime/getUserUnlockRealtime of the caller's user: user 0 starts and unlocks
         *  with the broker (the device's boot) */
        static final long STARTED = android.os.SystemClock.elapsedRealtime();
        public long getUserStartRealtime() { return UserHandle.getCallingUserId() == 0 ? STARTED : 0; }
        public long getUserUnlockRealtime() { return UserHandle.getCallingUserId() == 0 ? STARTED : 0; }
        public int getMainDisplayIdAssignedToUser() { return android.view.Display.DEFAULT_DISPLAY; }   // UserVisibilityMediator: the main user's
        // badges: only profiles have them (UserTypeDetails.hasBadge), user 0 none: Resources.ID_NULL
        public int getUserBadgeResId(int u) { return android.content.res.Resources.ID_NULL; }
        public int getUserIconBadgeResId(int u) { return android.content.res.Resources.ID_NULL; }
        public int getUserBadgeColorResId(int u) { return android.content.res.Resources.ID_NULL; }
        public int getUserBadgeDarkColorResId(int u) { return android.content.res.Resources.ID_NULL; }
        public int getUserBadgeLabelResId(int u) { return android.content.res.Resources.ID_NULL; }
        public void setUserRestriction(String key, boolean value, int u) {
            if (!holds(MANAGE)) throw new SecurityException("You need MANAGE_USERS permission to: setUserRestriction");
            if (u != 0 || key == null) return;   // userExists (the list of valid keys, UserRestrictionsUtils, is in services.jar)
            if (value) restrictions.add(key); else restrictions.remove(key);
        }
        /** ensureCanModifyQuietMode, then: user 0 is no profile */
        public boolean requestQuietModeEnabled(String pkg, boolean enable, int u, android.content.IntentSender target, int flags) {
            java.util.Objects.requireNonNull(pkg);
            if (enable && target != null) throw new IllegalArgumentException("target should only be specified when we are disabling quiet mode.");
            boolean dontAsk = (flags & android.os.UserManager.QUIET_MODE_DISABLE_DONT_ASK_CREDENTIAL) != 0;
            if (dontAsk && (flags & android.os.UserManager.QUIET_MODE_DISABLE_ONLY_IF_CREDENTIAL_NOT_REQUIRED) != 0) throw new IllegalArgumentException("invalid flags: " + flags);
            Pm.Pkg k = pm.forUid(Binder.getCallingUid());
            if (!holds(MANAGE)) {
                if (k != null && !k.name.equals(pkg)) throw new SecurityException("Specified package " + pkg + " does not match the calling uid " + Binder.getCallingUid());
                if (target != null) throw new SecurityException("MANAGE_USERS permission is required to start intent after disabling quiet mode.");
                if (dontAsk) throw new SecurityException("MANAGE_USERS permission is required to disable quiet mode without credentials.");
                if (u != 0) throw new SecurityException("MANAGE_USERS permission is required to modify quiet mode for a different profile group.");
                if (!holds(android.Manifest.permission.MODIFY_QUIET_MODE))   // no launcher is the system's default here
                    throw new SecurityException("Can't modify quiet mode, caller is neither foreground default launcher nor has MANAGE_USERS/MODIFY_QUIET_MODE permission");
            }
            throw new IllegalArgumentException("User " + u + " is not a profile");
        }
        /** one user without profiles: a user's profile group is itself */
        public int[] getProfileIds(int u, boolean enabledOnly) { return u == 0 ? new int[] {0} : new int[0]; }
        public int[] getProfileIdsExcludingHidden(int u, boolean enabledOnly) { return getProfileIds(u, enabledOnly); }   // no hidden profiles
        public java.util.List<android.content.pm.UserInfo> getProfiles(int u, boolean enabledOnly) {
            java.util.List<android.content.pm.UserInfo> l = new java.util.ArrayList<>();
            if (u == 0) l.add(getUserInfo(0));
            return l;
        }
    }

    static Sm sm; static String sockDir;
    /** The shell's socket where its client sees it (box.sh am: its /data), so that a client can wait for it (D.await). */
    static final String SHELL = System.getenv("AHL_RUN") + "/shell/broker.sock";
    static android.content.Context context;   // the system's
    /** what services of services.jar ask of PackageManagerInternal (AhlAccounts.Pmi) */
    static final com.android.server.accounts.AhlAccounts.Host PMI = new com.android.server.accounts.AhlAccounts.Host() {
        public boolean hasSignatureCapability(int a, int b, int cap) { return pm.checkUidSignatures(a, b) == android.content.pm.PackageManager.SIGNATURE_MATCH; }
        public int getPackageUid(String p, long flags, int user) { return pm.getPackageUid(p, flags, user); }
        public boolean filterAppAccess(String p, int uid, int user) { return pm.byName.get(p) == null; }
        public java.util.List<android.content.pm.ApplicationInfo> getInstalledApplications(long flags, int user) { return pm.getInstalledApplications(flags, user).getList(); }
        public int checkUidSignatures(int a, int b) { return pm.checkUidSignatures(a, b); }
        public android.content.ComponentName getHomeActivities(java.util.List<android.content.pm.ResolveInfo> out) { return pm.getHomeActivities(out); }
    };
    /** The socket of an app's uid (its zygote's sandbox), listening when this returns. */
    static void serveUid(int uid) throws java.io.IOException { serveAt(sockDir + "/" + uid + ".sock", uid, uid); }
    static void stopUid(int uid) { Rpc.stop(sockDir + "/" + uid + ".sock"); }

    /** A socket for the uid (an isolated one: in its app's zygote directory, ahl.Zygote), listening when this returns;
     *  sandbox: the app uid of its zygote, 0 for none (Rpc.serve). */
    static void serveAt(String path, int uid, int sandbox) throws java.io.IOException {
        Rpc.stop(path);
        Files.deleteIfExists(Paths.get(path));   // left by a broker that was killed
        if (!Rpc.serve(path, sm, uid, sandbox)) throw new java.io.IOException("cannot listen on " + path);
    }

    /** system_server's Application (ActivityThread.attach(system)): ActivityThread.currentApplication for system code here. */
    static void initialApplication(android.content.Context ctx) throws ReflectiveOperationException {
        android.app.Application a = new android.app.Application();
        java.lang.reflect.Method m = android.app.Application.class.getDeclaredMethod("attach", android.content.Context.class);
        m.setAccessible(true); m.invoke(a, ctx);
        java.lang.reflect.Field f = Class.forName("android.app.ActivityThread").getDeclaredField("mInitialApplication");
        f.setAccessible(true); f.set(android.app.ActivityThread.currentActivityThread(), a);
        // its Instrumentation, which makes the applications of packages in the system process (Am.inSystemProcess: Telecom)
        android.app.Instrumentation in = new android.app.Instrumentation();
        m = android.app.Instrumentation.class.getDeclaredMethod("basicInit", Class.forName("android.app.ActivityThread"));
        m.setAccessible(true); m.invoke(in, android.app.ActivityThread.currentActivityThread());
        f = Class.forName("android.app.ActivityThread").getDeclaredField("mInstrumentation");
        f.setAccessible(true); f.set(android.app.ActivityThread.currentActivityThread(), in);
        // and the system package's (LoadedApk.makeApplicationInner keeps it): getApplicationContext() of the system context, as in system_server
        f = Class.forName("android.app.ContextImpl").getDeclaredField("mPackageInfo"); f.setAccessible(true);
        Object apk = f.get(ctx);
        f = Class.forName("android.app.LoadedApk").getDeclaredField("mApplication"); f.setAccessible(true); f.set(apk, a);
    }

    /** The device-ART broker (AHL draft 7.1 §4, model L): AOSP's system services unchanged, started in SystemServer's order
     *  (data/system-services.txt, SystemServices.boot) with this process' service manager; then the shell's socket. The
     *  services themselves are found by the lookups of this process too (no local stand-ins: AMS hands the binders it looks
     *  up to every app, getCommonServicesLocked). */
    static void runSystemServices(String sockDir, long t0) throws Throwable {
        sm = new Sm(); Broker.sockDir = sockDir;
        SERVICES.put("apexservice", new ApexService("/apex/apex-info-list.xml"));
        // an app thread's priority the kernel refuses (its setpriority, jni/ahlprio.c, asks here): libahl_d_prio's ahl_raise
        // keeps it without effect (draft 7.2 §5); without the service HandlerThread.run throws in the app
        LAZY.put("ahl.thread_priority", Priority::new);
        // the starter's settings of an app, behind the provider of the system package AhlAppConfig
        LAZY.put("ahl.app_config", AppConfig.Service::new);
        D.setServiceManager(sm);
        Rpc.setServiceManager(sm);   // and for its native code (InProcessServiceManager: no Parcel within the process)
        SystemServices.boot(System.getenv("AHL_B") + "/system-services.txt");
        serveAt(sockDir + "/shell.sock", Process.SHELL_UID, 0);
        Files.deleteIfExists(Paths.get(SHELL));
        Files.createLink(Paths.get(SHELL), Paths.get(sockDir + "/shell.sock"));
        D.log("broker: serving " + sockDir + " broker pid " + Process.myPid() + " uid " + Process.myUid() + " rss_kb=" + D.rssKb()
                + " ready " + D.ms(t0) + " ms");
        AppLogs.start();
        PackageEvents.start(SystemServices.ctx);
        DeviceLife.start();
        // SystemServer's main looper. A named deviation: an exception there is logged and the looper goes on (system_server
        // would end). AlarmManagerService's fallback without the kernel's alarm timers (timerfd *_ALARM needs CAP_WAKE_ALARM,
        // which a desktop sandbox does not have) throws there (AlarmManagerService.java:4682, probe P6e f30)
        for (;;) try {
            android.os.Looper.loop();
            throw new IllegalStateException("main looper ended");
        } catch (RuntimeException e) { D.log("broker: main looper: " + android.util.Log.getStackTraceString(e)); }
    }

    /** usage: broker REGISTRY SOCKDIR  (REGISTRY seen as /data/app; SOCKDIR gets UID.sock per app and shell.sock) */
    static void run(String reg, String sockDir, long t0) throws Throwable {
        if (System.getenv("AHL_DEVICE_ART") != null) { runSystemServices(sockDir, t0); return; }
        // no nonces are published to the apps (app_jni.c: an empty store), so system services have nothing to invalidate
        android.app.PropertyInvalidatedCache.disableForTestMode();
        // ActivityThread.initializeMainlineModules (SystemServer.run), its telephony part: TelephonyManager of system services finds "phone"
        android.telephony.TelephonyFrameworkInitializer.setTelephonyServiceManager(new android.os.TelephonyServiceManager());
        // ... and its media part: MediaSessionManager of system services finds "media_session" (Telecom's HeadsetMediaButton);
        // the module's initializer (updatable-media) is not on the broker's compile classpath
        android.media.MediaFrameworkPlatformInitializer.setMediaServiceManager(new android.media.MediaServiceManager());
        Class.forName("android.media.MediaFrameworkInitializer").getMethod("setMediaServiceManager", android.media.MediaServiceManager.class)
                .invoke(null, new android.media.MediaServiceManager());
        // ... and its statsd part: StatsManager of system services finds "statsmanager"
        android.os.StatsFrameworkInitializer.setStatsServiceManager(new android.os.StatsServiceManager());
        pm = new Pm(); Am.pm = pm;
        sm = new Sm(); Broker.sockDir = sockDir;
        HostHardware.PROBE.start();
        SERVICES.put("activity", new Am.Ams());
        SERVICES.put("activity_task", new Am.Atm());
        rt = new RuntimePermissions(pm);
        SERVICES.put("permissionmgr", new Perm(rt));
        SERVICES.put("permission_checker", new PermChecker());
        LAZY.put("role", Roles::new);                // RoleManager: the SMS and HOME roles (see Roles)
        LAZY.put("ecm_enhanced_confirmation", Services.Ecm::new);
        LAZY.put("device_policy", Services.DevicePolicy::new);
        LAZY.put("supervision", Services.Supervision::new);   // asked when roles are granted (see Roles)
        SERVICES.put("package", pm);
        SERVICES.put("package_native", new PmNative(pm));   // native code's package manager (PackageManagerService registers both)
        SERVICES.put("user", new Users());
        SERVICES.put("content", new Content());
        LAZY.put("audio", Audio::new);
        LAZY.put(Cas.NAME, Cas::service);         // the CAS HAL (MediaCas)
        LAZY.put("statusbar", StatusBar::new);
        LAZY.put("accessibility", Accessibility::service);   // the apps' accessibility services, a test's UiAutomation (A11yConnection)
        LAZY.put("sensitive_content_protection_service", SensitiveContent::start);   // AOSP's SensitiveContentProtectionManagerService
        LAZY.put("uimode", Services.UiMode::new);
        LAZY.put("textservices", Services.TextServices::new);
        LAZY.put("voiceinteraction", VoiceInteraction::new);   // no voice interaction service runs: no assistant role holder
        LAZY.put("media_metrics", Services.MediaMetrics::new);
        LAZY.put("midi", Midi::start);
        SERVICES.put("mount", new Services.Storage());
        SERVICES.put("uri_grants", new UriGrants());
        LAZY.put("overlay", Services.Overlays::new);
        SERVICES.put("appops", appOps = new AppOps());
        LAZY.put("shortcut", Shortcuts::start);         // AOSP's ShortcutService
        SERVICES.put("notification", new Services.Notifications());
        SERVICES.put("alarm", new Scheduling.Alarms());
        for (String a : TimeEvents.ACTIONS) EVENTS.put(a, new Event("alarm", null, a.equals(android.content.Intent.ACTION_TIME_TICK) ? 0   // registered only
                : a.equals(android.content.Intent.ACTION_DATE_CHANGED) ? android.os.Build.VERSION_CODES.N_MR1 : Integer.MAX_VALUE));   // implicit; the others include the background
        SERVICES.put("jobscheduler", new Jobs());
        LAZY.put("appwidget", AppWidgets::start);   // AOSP's AppWidgetService (FEATURE_APP_WIDGETS)
        LAZY.put("search", Services.Search::new);
        LAZY.put("settings", SettingsStore.Service::new);   // the shell's `settings` (SettingsService)
        LAZY.put("device_config", SettingsStore.ConfigService::new);   // the shell's `device_config` (DeviceConfigService)
        LAZY.put("input", Input::start);
        LAZY.put("input_method", InputMethods::start);   // AOSP's InputMethodManagerService (FEATURE_INPUT_METHODS)
        SERVICES.put("window", new Windows());            // the shell's window list (apps have their own "window")
        LAZY.put("webviewupdate", Services.WebViewUpdate::new);
        LAZY.put("power", Services.Power::new);
        for (String a : Screen.ACTIONS) EVENTS.put(a, new Event("power", null, a.equals(android.content.Intent.ACTION_USER_PRESENT) ? android.os.Build.VERSION_CODES.N_MR1 : 0));
        LAZY.put("deviceidle", Services.DeviceIdle::new);
        LAZY.put("netpolicy", Services.NetPolicy::new);   // listeners only (DownloadProvider)
        LAZY.put("domain_verification", Services.DomainVerification::new);
        LAZY.put("thermalservice", Services.Thermal::new);
        LAZY.put("lights", () -> SystemServices.start(() -> new com.android.server.lights.LightsService(context), "lights"));   // AOSP's LightsService on the light HAL (Hals)
        LAZY.put("safety_center", Services.SafetyCenter::new);
        LAZY.put("batteryproperties", Services.BatteryProperties::new);
        for (String a : Battery.ACTIONS) EVENTS.put(a, new Event("batteryproperties", null, a.equals(android.content.Intent.ACTION_BATTERY_CHANGED) ? 0 : android.os.Build.VERSION_CODES.N_MR1));   // manifest receivers: before O only (implicit broadcasts)
        LAZY.put("batterystats", Services.BatteryStats::new);
        LAZY.put("devicestoragemonitor", StorageMonitor::new);
        for (String a : StorageMonitor.ACTIONS) EVENTS.put(a, new Event("devicestoragemonitor", null, Integer.MAX_VALUE));
        LAZY.put("device_identifiers", Services.DeviceIdentifiers::new);   // Build.getSerial
        LAZY.put("connectivity", Connectivity::new);
        SERVICES.put("netstats", new OnCall("netstats", "android.net.INetworkStatsService", NetStats::new));
        LAZY.put("servicediscovery", Nsd::start);
        LAZY.put("pac_proxy", PacProxy::new);
        LAZY.put("network_management", NetworkManagement::new);   // StrictMode's cleartext policy, kept as before netd
        LAZY.put("vpn_management", Vpns::new);   // VpnService.prepare: no VPN for apps (a user without a VPN)
        LAZY.put("usb", Usb::new);
        EVENTS.put(android.net.ConnectivityManager.CONNECTIVITY_ACTION, new Event("connectivity", null, android.os.Build.VERSION_CODES.M));   // setMaxManifestReceiverApiLevel
        LAZY.put("platform_compat", Services.Compat::new);
        LAZY.put("ahl.thread_priority", Priority::new);   // raising a thread priority of an app (jni/ahlprio.c)
        LAZY.put("media.camera", Camera.Service::new);
        LAZY.put("media_projection", () -> ScreenCapture.service(context));   // its consent is the desktop's ScreenCast dialog
        LAZY.put("usagestats", Usage::new);
        LAZY.put("storagestats", StorageStatsService::new);
        LAZY.put("statsmanager", Stats::new);   // StatsManagerService without statsd: pullers kept, never pulled
        LAZY.put("blob_store", () -> SystemServices.start(() -> new com.android.server.blob.BlobStoreManagerService(context), "blob_store"));   // in /data/system/blobstore
        LAZY.put("locale", () -> SystemServices.start(() -> new com.android.server.locales.LocaleManagerService(context), "locale"));   // apps' own languages
        LAZY.put("grammatical_inflection", () -> SystemServices.start(() -> new com.android.server.grammaticalinflection.GrammaticalInflectionService(context), "grammatical_inflection"));
        LAZY.put("game", () -> SystemServices.start(() -> new com.android.server.app.GameManagerService.Lifecycle(context), "game"));   // game modes, their scale and frame rate
        LAZY.put("dropbox", () -> SystemServices.start(() -> new com.android.server.DropBoxManagerService(context), "dropbox"));   // in /data/system/dropbox
        LAZY.put("file_integrity", () -> SystemServices.start(() -> new com.android.server.security.FileIntegrityService(context), "file_integrity"));   // no fs-verity setup (installd)
        LAZY.put("crossprofileapps", () -> SystemServices.start(() -> new com.android.server.pm.CrossProfileAppsService(context), "crossprofileapps"));   // one user, no profiles
        LAZY.put("sensor_privacy", SensorPrivacy::new);
        // SystemServer's AutofillManagerService (FEATURE_AUTOFILL), CredentialManagerService (FEATURE_CREDENTIALS) and
        // SelectionToolbarManagerService (not TV, not watch): unchanged; autofill services and credential providers are apps
        LAZY.put("autofill", () -> SystemServices.start(() -> new com.android.server.autofill.AutofillManagerService(SystemWindows.ready(SystemServices.onMain(context))), "autofill"));   // its dropdown and dialogs: SystemWindows
        LAZY.put("credential", () -> SystemServices.start(() -> new com.android.server.credentials.CredentialManagerService(SystemServices.onMain(context)), "credential"));
        LAZY.put("selection_toolbar", () -> SystemServices.start(() -> new com.android.server.selectiontoolbar.SelectionToolbarManagerService(SystemServices.onMain(context)), "selection_toolbar"));
        LAZY.put("restrictions", () -> SystemServices.start(() -> new com.android.server.restrictions.RestrictionsManagerService(context), "restrictions"));   // no profile owner
        // SystemServer's CompanionDeviceManagerService (FEATURE_COMPANION_DEVICE_SETUP), unchanged; its dialogs are the
        // CompanionDeviceManager app's
        LAZY.put("companiondevice", () -> SystemServices.start(() -> new com.android.server.companion.CompanionDeviceManagerService(SystemServices.onMain(context)), "companiondevice"));
        // SystemServer's VirtualDeviceManagerService (config_enableVirtualDeviceManager) is not made: at its start it registers a
        // strong auth tracker with LockSettingsService (flag device_aware_display_power), and the broker has no "lock_settings"
        LAZY.put("slice", () -> SystemServices.start(() -> new com.android.server.slice.SliceManagerService.Lifecycle(context), "slice"));
        LAZY.put("hardware_properties", () -> SystemServices.binder(() -> new com.android.server.HardwarePropertiesManagerService(context)));   // no thermal HAL
        LAZY.put("security_state", () -> SystemServices.binder(() -> new com.android.server.SecurityStateManagerService(context)));   // kernel: VintfRuntimeInfo
        LAZY.put("media_router", () -> SystemServices.binder(() -> {   // routes of the device and of MediaRoute2ProviderServices
            com.android.server.media.MediaRouterService r = new com.android.server.media.MediaRouterService(SystemServices.onMain(context));
            try { r.systemRunning(); } catch (android.os.RemoteException e) { throw e.rethrowAsRuntimeException(); }
            return r;
        }));
        LAZY.put("media_session", MediaSessions::new);
        LAZY.put("sensorservice", Sensors::service);
        LAZY.put("vibrator_manager", Vibrations.Manager::new);
        LAZY.put("wifi", Wifi::new);
        for (String a : Wifi.ACTIONS) EVENTS.put(a, new Event("wifi", null, 0));   // not for manifest receivers alone
        LAZY.put(Bluetooth.SERVICE, () -> HostHardware.bluez() ? new Bluetooth() : null);
        Bluetooth.Events.put(EVENTS);
        LAZY.put("auth", Biometrics.Auth::new);
        LAZY.put("fingerprint", () -> HostHardware.fingerprint() ? new Biometrics.Fingerprints() : null);
        LAZY.put("nfc", () -> HostHardware.nfc() ? new Nfc() : null);
        for (String n : new String[] {"phone", "isub", "iphonesubinfo", "isms", "carrier_config", "telephony.registry", "imms", "ions", "telephony_ims"}) LAZY.put(n, () -> Telephony.service(n));
        for (String a : new String[] {android.provider.Telephony.Sms.Intents.SMS_RECEIVED_ACTION, android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION}) EVENTS.put(a, new Event("isms", android.Manifest.permission.RECEIVE_SMS, Integer.MAX_VALUE));
        LAZY.put("telecom", TelecomLoader::service);   // AOSP's Telecom (TelecomLoader)
        ActiveServices.IN_BROKER.put(Pstn.SERVICE, Telephony::pstn);   // the phone package's TelephonyConnectionService
        LAZY.put("trust", Biometrics.Trust::new);
        LAZY.put("location", () -> {   // LocalServices for ServiceWatcher; published before the wait for the providers' apps
            IBinder b = SystemServices.binder(() -> AhlLocation.start(android.app.ActivityThread.currentApplication(), new DesktopLocation()));
            SERVICES.put("location", b);
            AhlLocation.awaitAppProviders();
            return b;
        });
        // AccountManager: AOSP's AccountManagerService (AhlAccounts), on first use
        LAZY.put("account", () -> com.android.server.accounts.AhlAccounts.start(new Midi.Ctx(context), PMI));
        LAZY.put("launcherapps", Launcher::new);
        SERVICES.put(Keystore.NAME, keystore = new Keystore());   // keystore2 with a software KeyMint (AndroidKeyStore of apps)
        D.setServiceManager(Local.wrap(sm)); // inside the broker the same lookups resolve locally (queryLocalInterface)
        Rpc.setServiceManager(sm);   // and those of its native code (ServiceManager.waitForService)
        android.content.Context ctx = D.systemContext();
        initialApplication(context = ctx);
        D.log("broker: system context " + ctx + ", init " + D.ms(t0) + " ms");
        pm.load(reg);
        rt.load();
        pm.installs.applyStaged();   // as the boot applies staged sessions
        Pm.Pkg first = pm.byName.get(String.valueOf(System.getenv("AHL_START")));   // what the command that started this broker starts
        if (first != null) Zygote.expect(first);
        pm.preferred.load();
        Am.settings = SettingsStore.create(ctx);
        Am.initSharedMemory();
        boolean boot = Schedule.restore();
        Dexopt.start();
        BroadcastQueue.startedAtBoot = pm.byName.values().stream().filter(k -> k.started).map(k -> k.uid).collect(java.util.stream.Collectors.toSet());
        Am.localesChanged(Am.config().getLocales());   // the desktop's language changed since the last run
        serveAt(sockDir + "/shell.sock", Process.SHELL_UID, 0);   // the apps': with their zygotes
        Files.deleteIfExists(Paths.get(SHELL));
        Files.createLink(Paths.get(SHELL), Paths.get(sockDir + "/shell.sock"));
        D.log("broker: serving " + sockDir + " broker pid " + Process.myPid() + " uid " + Process.myUid() + " rss_kb=" + D.rssKb()
                + " ready " + D.ms(t0) + " ms");
        for (Pm.Pkg k : pm.byName.values()) manifestReceivers(k);
        Telephony.startCalls();   // with a modem that makes calls: the persistent phone process and Telecom
        if (boot) BroadcastQueue.bootCompleted();
        Roles.maybeGrantDefaultRoles();   // RoleService.onUserStarting
        PENDING.add(AppConfig::background);
        Autostart.start();
        Pm.collectGarbage();
        Life.changed();
        android.os.Looper.loop();   // the main thread's looper, as SystemServer.run ends (services post to it: MediaProjectionManagerService's callbacks)
        throw new IllegalStateException("main looper ended");
    }
}
