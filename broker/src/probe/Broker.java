package probe;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.PermissionEnforcer;
import android.os.Process;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The broker (Vermittler): hosts unchanged AOSP AIDL interfaces (Stub classes of framework.jar) and answers from a
 * small config. Permission decision path as in system_server: IActivityManager.checkPermissionForDevice ->
 * ActivityManagerService.checkComponentPermission (static, unchanged services.jar code if present) ->
 * ActivityManager.checkComponentPermission (framework.jar) -> IPermissionManager.checkUidPermission (here: config).
 */
final class Broker {
    /** config line: app PACKAGE UID VERSIONCODE PERM=granted|denied ... */
    static final class App {
        String pkg; int uid; long version;
        final LinkedHashMap<String, Boolean> perms = new LinkedHashMap<>();
    }
    static final Map<String, App> BY_PKG = new HashMap<>();
    static final Map<Integer, App> BY_UID = new HashMap<>();
    static final Map<String, IBinder> SERVICES = new ConcurrentHashMap<>();
    static volatile boolean useAms = true;
    static final Set<String> SEEN = Collections.synchronizedSet(new HashSet<>());

    static void load(String path) throws java.io.IOException {
        for (String l : Files.readAllLines(Paths.get(path))) {
            String[] f = l.trim().split("\\s+");
            if (f.length < 4 || !f[0].equals("app")) continue;
            App a = new App(); a.pkg = f[1]; a.uid = Integer.parseInt(f[2]); a.version = Long.parseLong(f[3]);
            for (int i = 4; i < f.length; i++) { String[] p = f[i].split("="); a.perms.put(p[0], p[1].equals("granted")); }
            BY_PKG.put(a.pkg, a); BY_UID.put(a.uid, a);
        }
    }

    /**
     * Logs the first call of each kind. NOT Binder.getCallingUid(): under RPC binder libbinder aborts there by design
     * (IPCThreadState: "getCallingUid does not make sense" in RPC context; identity via per-session root objects).
     */
    static void caller(String what) {
        if (SEEN.add(what)) D.log("broker " + what + " (broker pid " + Process.myPid() + " uid " + Process.myUid()
                + ") thread=" + Thread.currentThread().getName());
    }

    static final PermissionEnforcer ENF = new PermissionEnforcer() {};

    static final class Sm extends android.os.IServiceManager.Stub {
        public IBinder getService(String n) { caller("servicemanager.getService(" + n + ")"); return SERVICES.get(n); }
        public IBinder checkService(String n) { return getService(n); }
        public android.os.Service getService2(String n) {
            caller("servicemanager.getService2(" + n + ")");
            IBinder b = SERVICES.get(n);
            if (b == null) D.log("broker: no service " + n);
            android.os.ServiceWithMetadata w = new android.os.ServiceWithMetadata();
            w.service = b; // null = not found, as servicemanager answers
            return android.os.Service.serviceWithMetadata(w);
        }
        public android.os.Service checkService2(String n) { return getService2(n); }
        public void addService(String n, IBinder b, boolean iso, int prio) { throw new SecurityException("addService not allowed for apps"); }
        public String[] listServices(int prio) { return SERVICES.keySet().toArray(new String[0]); }
        public boolean isDeclared(String n) { return false; }
    }

    static final class Ams extends android.app.IActivityManager.Stub {
        Ams() { super(ENF); }
        public int checkPermission(String p, int pid, int uid) { return checkPermissionForDevice(p, pid, uid, 0); }
        public int checkPermissionForDevice(String p, int pid, int uid, int deviceId) {
            caller("activity.checkPermissionForDevice");
            if (p == null) return PackageManager.PERMISSION_DENIED; // as ActivityManagerService.checkPermissionForDevice
            if (useAms) return com.android.server.am.ActivityManagerService.checkComponentPermission(p, pid, uid, deviceId, -1, true);
            return android.app.ActivityManager.checkComponentPermission(p, uid, deviceId, -1, true);
        }
    }

    static final class Perm extends android.permission.IPermissionManager.Stub {
        Perm() { super(ENF); }
        public int checkUidPermission(int uid, String p, int deviceId) {
            caller("permissionmgr.checkUidPermission");
            App a = BY_UID.get(uid);
            boolean g = a != null && Boolean.TRUE.equals(a.perms.get(p));
            return g ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
        }
        public int checkPermission(String pkg, String p, String dev, int userId) {
            App a = BY_PKG.get(pkg);
            return a == null ? PackageManager.PERMISSION_DENIED : checkUidPermission(a.uid, p, 0);
        }
    }

    static final class Pm extends android.content.pm.IPackageManager.Stub {
        Pm() { super(ENF); }
        public PackageInfo getPackageInfo(String pkg, long flags, int userId) {
            caller("package.getPackageInfo");
            App a = BY_PKG.get(pkg);
            if (a == null) return null; // AOSP: null -> ApplicationPackageManager throws NameNotFoundException
            PackageInfo pi = new PackageInfo();
            pi.packageName = a.pkg; pi.setLongVersionCode(a.version); pi.versionName = String.valueOf(a.version);
            ApplicationInfo ai = new ApplicationInfo();
            ai.packageName = a.pkg; ai.uid = a.uid; ai.enabled = true; pi.applicationInfo = ai;
            if ((flags & PackageManager.GET_PERMISSIONS) != 0) {
                pi.requestedPermissions = a.perms.keySet().toArray(new String[0]);
                pi.requestedPermissionsFlags = new int[pi.requestedPermissions.length];
                for (int i = 0; i < pi.requestedPermissions.length; i++)
                    pi.requestedPermissionsFlags[i] = PackageInfo.REQUESTED_PERMISSION_GRANTED * (a.perms.get(pi.requestedPermissions[i]) ? 1 : 0);
            }
            return pi;
        }
    }

    /** Diagnostic: can an unchanged services.jar service be constructed and asked in-process (no RPC thread)? */
    static void tryAppOps(android.content.Context ctx) {
        long t = System.nanoTime();
        try {
            Class<?> k = Class.forName("com.android.server.appop.AppOpsService");
            java.lang.reflect.Constructor<?> c = k.getDeclaredConstructor(java.io.File.class, android.os.Handler.class, android.content.Context.class);
            c.setAccessible(true);
            android.os.HandlerThread ht = new android.os.HandlerThread("appops"); ht.start();
            String d = System.getenv("ANDROID_DATA");
            Object svc = c.newInstance(new java.io.File(d, "appops_accesses.xml"), new android.os.Handler(ht.getLooper()), ctx);
            D.log("broker: AppOpsService constructed in " + (System.nanoTime() - t) / 1000000 + " ms: " + svc);
            java.lang.reflect.Method m = k.getMethod("checkOperation", int.class, int.class, String.class);
            D.log("broker: AppOpsService.checkOperation(OP_CAMERA, 10123, org.example.probe) = " + m.invoke(svc, android.app.AppOpsManager.OP_CAMERA, 10123, "org.example.probe"));
        } catch (Throwable e) {
            Throwable r = e; while ((r instanceof java.lang.reflect.InvocationTargetException || r instanceof ExceptionInInitializerError) && r.getCause() != null) r = r.getCause();
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < Math.min(6, r.getStackTrace().length); i++) b.append("\n    at ").append(r.getStackTrace()[i]);
            D.log("broker: AppOpsService failed after " + (System.nanoTime() - t) / 1000000 + " ms: " + r + b);
        }
    }

    static void run(String sock, String conf, long t0) throws Throwable {
        load(conf);
        D.log("broker: config " + BY_PKG.keySet());
        Sm sm = new Sm();
        SERVICES.put("activity", new Ams());
        SERVICES.put("permissionmgr", new Perm());
        SERVICES.put("package", new Pm());
        D.setServiceManager(Local.wrap(sm)); // inside the broker the same lookups resolve locally (queryLocalInterface)
        android.content.Context ctx = D.systemContext();
        D.log("broker: system context " + ctx + ", init " + (System.nanoTime() - t0) / 1000000 + " ms");
        tryAppOps(ctx);
        try {
            Class.forName("com.android.server.am.ActivityManagerService");
            D.log("broker: services.jar ActivityManagerService loaded and initialized");
        } catch (Throwable e) {
            useAms = false;
            D.log("broker: ActivityManagerService not usable (" + e + (e.getCause() != null ? " / " + e.getCause() : "") + "), using ActivityManager.checkComponentPermission");
        }
        Files.deleteIfExists(Paths.get(sock));
        D.log("broker: serving " + sock + " rss_kb=" + D.rssKb());
        Rpc.serve(sock, sm, 4);
    }
}
