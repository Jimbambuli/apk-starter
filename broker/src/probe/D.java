package probe;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;

/**
 * Probe d: broker process and app process, both host ART + unchanged framework.jar (+ services.jar in the broker),
 * connected by RPC binder over a Unix socket. usage: D broker SOCKET CONFIG | D app SOCKET LOOPS
 */
public final class D {
    static void log(String s) { System.err.println("D " + s); }

    static long rssKb() {
        try {
            for (String l : Files.readAllLines(Paths.get("/proc/self/status")))
                if (l.startsWith("VmRSS:")) return Long.parseLong(l.replaceAll("[^0-9]", ""));
        } catch (java.io.IOException e) { }
        return -1;
    }

    /** Called from libprobe_d_rt before AndroidRuntime::onStarted (as probe a2): build.prop into system properties. */
    static void setSystemProperties() throws ReflectiveOperationException {
        java.lang.reflect.Method set = Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class);
        try {
            for (String l : Files.readAllLines(Paths.get("/system/build.prop"))) {
                int e = l.indexOf('=');
                if (!l.startsWith("#") && e > 0) set.invoke(null, l.substring(0, e), l.substring(e + 1));
            }
        } catch (java.io.IOException e) { throw new RuntimeException(e); }
    }

    static void setServiceManager(Object sm) throws ReflectiveOperationException {
        java.lang.reflect.Field f = Class.forName("android.os.ServiceManager").getDeclaredField("sServiceManager");
        f.setAccessible(true); f.set(null, sm);
    }

    /** JNI registration as in probe a2, then the system context of the unchanged framework (no system_server). */
    static void init() throws Throwable {
        String[] jni = System.getProperty("core_native_classes").split(",");
        for (String n : jni) try { Class.forName(n, false, D.class.getClassLoader()); } catch (Throwable e) { log("LOAD " + n + ": " + e); }
        System.loadLibrary("android_runtime");
        System.loadLibrary("probe_d_rt");
        for (String n : jni) try { Class.forName(n, true, D.class.getClassLoader()); } catch (Throwable e) { log("INIT " + n + ": " + e); }
        Looper.prepareMainLooper();
    }

    static Context systemContext() throws Throwable {
        Class<?> atc = Class.forName("android.app.ActivityThread");
        java.lang.reflect.Constructor<?> k = atc.getDeclaredConstructor(); k.setAccessible(true);
        Object at = k.newInstance();
        java.lang.reflect.Field cur = atc.getDeclaredField("sCurrentActivityThread"); cur.setAccessible(true); cur.set(null, at);
        java.lang.reflect.Method csc = Class.forName("android.app.ContextImpl").getDeclaredMethod("createSystemContext", atc);
        csc.setAccessible(true);
        return (Context) csc.invoke(null, at);
    }

    public static void main(String[] a) throws Throwable {
        long t0 = System.nanoTime();
        String role = a[0], sock = a[1];
        if (role.equals("broker")) {
            // broker needs its ServiceManager before the system context (ContextImpl looks up services lazily)
            init();
            Broker.run(sock, a[2], t0);
            return;
        }
        int loops = Integer.parseInt(a[2]);
        // app: JNI + system context, then every ServiceManager lookup of the framework goes to the broker
        init();
        long tc = System.nanoTime();
        IBinder root = Rpc.connect(sock);
        log("app: connected in " + (System.nanoTime() - tc) / 1000 + " us, root=" + root + " descriptor=" + root.getInterfaceDescriptor());
        setServiceManager(Local.wrap(android.os.IServiceManager.Stub.asInterface(root)));
        Context c = systemContext();
        log("app: Process.myUid=" + Process.myUid() + " myPid=" + Process.myPid() + " package context=" + c.getPackageName());

        // 1. normal Java API: Context.checkSelfPermission (ContextImpl -> PermissionManager -> IActivityManager)
        for (String p : new String[] {"android.permission.CAMERA", "android.permission.RECORD_AUDIO", "android.permission.READ_CONTACTS"}) {
            int r = c.checkSelfPermission(p);
            log("app: checkSelfPermission(" + p + ") = " + (r == PackageManager.PERMISSION_GRANTED ? "GRANTED" : r == PackageManager.PERMISSION_DENIED ? "DENIED" : r));
        }
        // 2. normal Java API: PackageManager.getPackageInfo (ApplicationPackageManager -> IPackageManager)
        PackageManager pm = c.getPackageManager();
        PackageInfo pi = pm.getPackageInfo("org.example.probe", PackageManager.GET_PERMISSIONS);
        log("app: getPackageInfo -> " + pi.packageName + " v" + pi.getLongVersionCode() + " uid=" + pi.applicationInfo.uid
                + " requested=" + Arrays.toString(pi.requestedPermissions) + " flags=" + Arrays.toString(pi.requestedPermissionsFlags));
        try {
            pm.getPackageInfo("org.example.missing", 0);
            log("app: getPackageInfo(missing) returned (unexpected)");
        } catch (PackageManager.NameNotFoundException e) { log("app: getPackageInfo(missing) -> NameNotFoundException " + e.getMessage()); }

        // 3. latency: direct AIDL call (no client cache) and the cached Java API
        android.app.IActivityManager am = android.app.ActivityManager.getService();
        long[] t = new long[loops];
        for (int i = 0; i < loops; i++) {
            long s = System.nanoTime();
            am.checkPermissionForDevice("android.permission.CAMERA", Process.myPid(), Process.myUid(), 0);
            t[i] = System.nanoTime() - s;
        }
        Arrays.sort(t);
        log("app: IActivityManager.checkPermissionForDevice x" + loops + " median " + t[loops / 2] / 1000.0 + " us p90 "
                + t[loops * 9 / 10] / 1000.0 + " us p99 " + t[loops * 99 / 100] / 1000.0 + " us min " + t[0] / 1000.0 + " us");
        for (int i = 0; i < loops; i++) {
            long s = System.nanoTime();
            pm.getPackageInfo("org.example.probe", PackageManager.GET_PERMISSIONS);
            t[i] = System.nanoTime() - s;
        }
        Arrays.sort(t);
        log("app: PackageManager.getPackageInfo x" + loops + " median " + t[loops / 2] / 1000.0 + " us p99 " + t[loops * 99 / 100] / 1000.0 + " us");
        for (int i = 0; i < loops; i++) {
            long s = System.nanoTime();
            c.checkSelfPermission("android.permission.CAMERA");
            t[i] = System.nanoTime() - s;
        }
        Arrays.sort(t);
        log("app: Context.checkSelfPermission x" + loops + " median " + t[loops / 2] / 1000.0 + " us p99 " + t[loops * 99 / 100] / 1000.0 + " us");
        log("app: done, rss_kb=" + rssKb() + " total " + (System.nanoTime() - t0) / 1000000 + " ms");
    }
}
