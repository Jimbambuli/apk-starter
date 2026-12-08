package ahl;

import android.os.Binder;
import android.os.IBinder;
import android.os.Process;
import android.os.UserHandle;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The broker (Vermittler): the process of AOSP's unchanged system services (SystemServices) and their service manager.
 * One RPC binder socket per app uid (bound into that app's sandbox only, ahl.SystemZygote), one per native service
 * (ahl.Hals) and one for the shell (uid 2000); libbinder gives every call the caller's identity, so
 * Binder.getCallingUid/Pid and clearCallingIdentity behave as with kernel binder.
 */
final class Broker {
    static final Map<String, IBinder> SERVICES = new ConcurrentHashMap<>();
    /** AHL's own services, made when they are first looked up; a supplier that fails: "no such service". */
    static final Map<String, java.util.function.Supplier<IBinder>> LAZY = new ConcurrentHashMap<>();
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
    static final Set<String> SEEN = ConcurrentHashMap.newKeySet();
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
            return privileged(uid);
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
            if (Hals.add(n, b)) { Rpc.serviceAdded(n, b); return; }   // a HAL process' declared instance
            // the system services of this process (SystemServices.boot) and the system's native processes (uid 1000, and the
            // native services' own uids: keystore2) add theirs, as on a device (servicemanager: the SELinux contexts of
            // system_server and the native services)
            if (Binder.getCallingPid() == Process.myPid() || Binder.getCallingUid() == Process.SYSTEM_UID || Hals.nativeUid(Binder.getCallingUid())) {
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
        /** the VINTF manifests: the device's and the framework's fragments (Hals) */
        public boolean isDeclared(String n) { mayFind(n); return Hals.declaredAnywhere(n); }
        public String[] getDeclaredInstances(String iface) {
            List<String> r = new ArrayList<>(Hals.declaredInstances(iface));
            return r.stream().filter(i -> canFind(iface + "/" + i)).toArray(String[]::new);
        }
        /** no HAL instance comes from an updatable APEX; none is reached over a network (no accessor) */
        public String updatableViaApex(String n) { mayFind(n); return null; }
        public String[] getUpdatableNames(String apex) { return new String[0]; }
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

    /** A privileged or platform-signed app (priv_app.te, platform_app.te), as the PackageManager has the uid's packages. */
    static boolean privileged(int uid) {
        long id = Binder.clearCallingIdentity();
        try {
            android.content.pm.PackageManager pm = SystemServices.ctx.getPackageManager();
            String[] names = pm.getPackagesForUid(uid);
            if (names == null) return false;
            for (String n : names) {
                android.content.pm.ApplicationInfo ai = pm.getApplicationInfo(n, 0);
                if (ai.isPrivilegedApp() || ai.isSignedWithPlatformKey()) return true;
            }
        } catch (android.content.pm.PackageManager.NameNotFoundException e) { /* removed meanwhile */ }
        finally { Binder.restoreCallingIdentity(id); }
        return false;
    }

    static Sm sm; static String sockDir;
    /** The shell's socket where its client sees it (box.sh am: its /data), so that a client can wait for it (D.await). */
    static final String SHELL = System.getenv("AHL_RUN") + "/shell/broker.sock";
    /** The socket of an app's uid (its zygote's sandbox), listening when this returns. */
    static void serveUid(int uid) throws java.io.IOException { serveAt(sockDir + "/" + uid + ".sock", uid, uid); }
    static void stopUid(int uid) { Rpc.stop(sockDir + "/" + uid + ".sock"); }

    /** A socket for the uid (an isolated one: in its app's zygote directory, ahl.SystemZygote), listening when this returns;
     *  sandbox: the app uid of its zygote, 0 for none (Rpc.serve). */
    static void serveAt(String path, int uid, int sandbox) throws java.io.IOException {
        Rpc.stop(path);
        Files.deleteIfExists(Paths.get(path));   // left by a broker that was killed
        if (!Rpc.serve(path, sm, uid, sandbox)) throw new java.io.IOException("cannot listen on " + path);
    }

    /** usage: broker SOCKDIR (SOCKDIR gets UID.sock per app and shell.sock). AHL draft 7.2 §4, model L: AOSP's system
     *  services unchanged, started in SystemServer's order
     *  (data/system-services.txt, SystemServices.boot) with this process' service manager; then the shell's socket. The
     *  services themselves are found by the lookups of this process too (no local stand-ins: AMS hands the binders it looks
     *  up to every app, getCommonServicesLocked). */
    static void run(String sockDir, long t0) throws Throwable {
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
        try { AppEnds.start(SystemServices.ctx); } catch (android.os.RemoteException e) { D.log("broker: app ends: " + e); }
        DeviceLife.start();
        // SystemServer's main looper. A named deviation: an exception there is logged and the looper goes on (system_server
        // would end). AlarmManagerService's fallback without the kernel's alarm timers (timerfd *_ALARM needs CAP_WAKE_ALARM,
        // which a desktop sandbox does not have) throws there (AlarmManagerService.java:4682, probe P6e f30)
        for (;;) try {
            android.os.Looper.loop();
            throw new IllegalStateException("main looper ended");
        } catch (RuntimeException e) { D.log("broker: main looper: " + android.util.Log.getStackTraceString(e)); }
    }

}
