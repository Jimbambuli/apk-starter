package ahl;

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
 * Entry for broker, shell client ("am") and app processes: each host ART + unchanged framework.jar (+ services.jar in
 * the broker) in its own sandbox, connected by RPC binder over Unix sockets (broker/box.sh).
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

    /** Called from libahl_d_rt before AndroidRuntime::onStarted (as libahl_a3_rt does): build.prop into system properties. */
    static void setSystemProperties() throws ReflectiveOperationException {
        java.lang.reflect.Method set = Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class);
        // as the product config of an x86_64 device with Digitalis (digitalis-prebuilts.mk, TARGET_NATIVE_BRIDGE_ABI); 64-bit
        // only: there is no 32-bit runtime here
        boolean nb = new java.io.File("/system/lib64/libberberis_arm64.so").exists();
        java.util.Map<String, String> own = new java.util.LinkedHashMap<>();
        for (String p : new String[] {"ro.product.cpu.abilist", "ro.product.cpu.abilist64", "ro.system.product.cpu.abilist", "ro.system.product.cpu.abilist64"})
            own.put(p, nb ? "x86_64,arm64-v8a" : "x86_64");
        own.put("ro.product.cpu.abilist32", ""); own.put("ro.system.product.cpu.abilist32", "");
        if (nb) { own.put("ro.dalvik.vm.native.bridge", "libberberis_arm64.so"); own.put("ro.dalvik.vm.isa.arm64", "x86_64"); }
        // MediaProvider's database backup (stable URIs) lives in its FUSE daemon, and there is no FUSE here: off, as the
        // device configuration of a device without it (else it waits 20 s for the daemon at each volume attach)
        for (String p : new String[] {"internal_db_backup", "external_volume_backup", "public_db_backup"}) own.put("persist.sys.fuse.backup." + p, "false");
        // the Android version the app sees (Build.VERSION, before its <clinit>; AppConfig "sdk")
        String sdk = System.getenv("AHL_SDK");
        if (sdk != null) {
            own.put("ro.build.version.sdk", sdk);
            for (String p : new String[] {"ro.build.version.release", "ro.build.version.release_or_codename"}) own.put(p, AppConfig.release(Integer.parseInt(sdk)));
        }
        // what the tree is built from (bau: data/build.prop, "KEY=VALUE ..." through apk-starter)
        String built = System.getenv("AHL_BUILD_PROPS");
        if (built != null) for (String kv : built.trim().split("\\s+")) { int e = kv.indexOf('='); if (kv.startsWith("ro.ahl.build.") && e > 0) own.put(kv.substring(0, e), kv.substring(e + 1)); }
        java.util.Map<String, String> bp = new java.util.HashMap<>();
        try {
            for (String l : Files.readAllLines(Paths.get("/system/build.prop"))) {
                int e = l.indexOf('=');
                if (!l.startsWith("#") && e > 0) bp.put(l.substring(0, e), l.substring(e + 1));
                if (!l.startsWith("#") && e > 0 && !own.containsKey(l.substring(0, e))) set.invoke(null, l.substring(0, e), l.substring(e + 1));
            }
        } catch (java.io.IOException e) { throw new RuntimeException(e); }
        // the product's first API level (PRODUCT_SHIPPING_API_LEVEL, Build.VERSION.DEVICE_INITIAL_SDK_INT): this release,
        // the one the product ships with (the build's SDK, not an app's AHL_SDK)
        if (!bp.containsKey("ro.product.first_api_level") && bp.containsKey("ro.build.version.sdk")) set.invoke(null, "ro.product.first_api_level", bp.get("ro.build.version.sdk"));
        if (!bp.containsKey("ro.vendor.api_level")) set.invoke(null, "ro.vendor.api_level", String.valueOf(vendorApiLevel(bp)));
        own.put("persist.sys.timezone", desktopTimeZone());
        for (java.util.Map.Entry<String, String> e : own.entrySet()) set.invoke(null, e.getKey(), e.getValue());
        deviceProperties(set, Class.forName("android.os.SystemProperties").getMethod("get", String.class, String.class));
    }

    /** The desktop's time zone: the zone /etc/localtime links to (systemd-timedated sets it so; a Flatpak links it as the
     *  host has it), else GMT, as libcore without persist.sys.timezone. */
    static String desktopTimeZone() {
        try {
            String l = Files.readSymbolicLink(Paths.get("/etc/localtime")).toString();
            int i = l.indexOf("zoneinfo/");
            if (i >= 0) return l.substring(i + 9);
        } catch (java.io.IOException | UnsupportedOperationException e) { /* no link: a copied zone file has no name */ }
        return "GMT";
    }

    /** What a device's vendor and odm partitions and init add to the system partition's build.prop. There is only the system
     *  partition (Android/mainline/generic of the generic system image): vendor and odm describe the same neutral product,
     *  never a real device. Then init's property_initialize_ro_product_props (ro.product.* from the partitions, default
     *  source order) and property_derive_build_fingerprint. */
    static void deviceProperties(java.lang.reflect.Method set, java.lang.reflect.Method get) throws ReflectiveOperationException {
        String[] keys = {"brand", "device", "manufacturer", "model", "name"};
        for (String part : new String[] {"vendor", "odm"})
            for (String k : keys)
                if (((String) get.invoke(null, "ro.product." + part + "." + k, "")).isEmpty())
                    set.invoke(null, "ro.product." + part + "." + k, get.invoke(null, "ro.product.system." + k, ""));
        for (String k : keys) {
            if (!((String) get.invoke(null, "ro.product." + k, "")).isEmpty()) continue;
            for (String part : new String[] {"product", "odm", "vendor", "system_ext", "system"}) {
                String v = (String) get.invoke(null, "ro.product." + part + "." + k, "");
                if (!v.isEmpty()) { set.invoke(null, "ro.product." + k, v); break; }
            }
        }
        String device = (String) get.invoke(null, "ro.product.device", "");
        if (((String) get.invoke(null, "ro.build.product", "")).isEmpty() && !device.isEmpty()) set.invoke(null, "ro.build.product", device);
        if (((String) get.invoke(null, "ro.build.fingerprint", "")).isEmpty()) {
            String[][] parts = {{"ro.product.brand", "/"}, {"ro.product.name", "/"}, {"ro.product.device", ":"}, {"ro.build.version.release_or_codename", "/"},
                    {"ro.build.id", "/"}, {"ro.build.version.incremental", ":"}, {"ro.build.type", "/"}, {"ro.build.tags", ""}};
            StringBuilder f = new StringBuilder();
            for (String[] p : parts) f.append(get.invoke(null, p[0], "unknown")).append(p[1]);
            set.invoke(null, "ro.build.fingerprint", f.toString());
        }
        // the vendor's device configuration: the GLES version of the GL stack apps get (Mesa, OpenGL ES 3.2), and the
        // baseline density (the displays' own densities follow the desktop scale, WindowLayer)
        if (((String) get.invoke(null, "ro.opengles.version", "")).isEmpty()) set.invoke(null, "ro.opengles.version", String.valueOf(3 << 16 | 2));
        if (((String) get.invoke(null, "ro.sf.lcd_density", "")).isEmpty()) set.invoke(null, "ro.sf.lcd_density", "160");
    }

    /** init's property_initialize_ro_vendor_api_level: the board's level if both are set, else from the product's first
     *  API level (or the build's SDK), as AVendorSupport_getVendorApiLevelOf (from V on 202404 + 100 per SDK level). */
    static int vendorApiLevel(java.util.Map<String, String> bp) {
        int vendor = Integer.MAX_VALUE, first = intProp(bp, "ro.board.first_api_level", -1);
        if (first >= 0) vendor = intProp(bp, "ro.board.api_level", first);
        int product = intProp(bp, "ro.product.first_api_level", -1);
        if (product < 0) product = intProp(bp, "ro.build.version.sdk", -1);
        int v = product < 35 ? product : 202404 + (product - 35) * 100;
        return Math.min(v, vendor);
    }
    private static int intProp(java.util.Map<String, String> bp, String k, int d) {
        try { return bp.containsKey(k) ? Integer.parseInt(bp.get(k).trim()) : d; } catch (NumberFormatException e) { return d; }
    }

    static void setServiceManager(Object sm) throws ReflectiveOperationException {
        java.lang.reflect.Field f = Class.forName("android.os.ServiceManager").getDeclaredField("sServiceManager");
        f.setAccessible(true); f.set(null, sm);
    }

    /** A glibc library of the broker. In the device build's ART (bionic, AHL_DEVICE_ART: the device-ART path, broker/device-world.sh)
     *  it cannot load; each load site names its user (what moves to the desktop bridge, the Wayland bridge or a HAL process). */
    static void hostLib(String lib, String user) {
        if (System.getenv("AHL_DEVICE_ART") != null) {
            log("device ART: glibc lib" + lib + " skipped (" + user + ")");
            throw new UnsatisfiedLinkError("device ART: glibc lib" + lib + " not in the bionic broker");
        }
        System.loadLibrary(lib);
    }

    static long ms(long t0) { return (System.nanoTime() - t0) / 1000000; }

    /** JNI registration as in libahl_a3_rt. The main looper only for broker/shell: ActivityThread.main prepares its own. */
    static boolean inZygote;   // ahl.Zygote
    static void init(boolean mainLooper) throws Throwable {
        if (System.getenv("AHL_DEVICE_ART") != null) {   // app_process64 of the device build has all of libandroid_runtime
            // the native namespace of this class loader, as ZygoteInit.createPathClassLoader makes the system server's (shared,
            // with its class path): libnativeloader links it to the APEX namespaces of the APEX jars on it (their JNI
            // libraries, apex.libraries.config.txt: service-art.jar's libartservice). Made lazily by the first loadLibrary
            // instead, it has no class path and no such links.
            java.lang.reflect.Method ns = Class.forName("com.android.internal.os.ClassLoaderFactory").getDeclaredMethod("createClassloaderNamespace",
                    ClassLoader.class, int.class, String.class, String.class, boolean.class, String.class, String.class);
            ns.setAccessible(true);
            String lp = System.getProperty("java.library.path");
            Class<?> vm = Class.forName("dalvik.system.VMRuntime");
            int sdk = (int) vm.getMethod("getTargetSdkVersion").invoke(vm.getMethod("getRuntime").invoke(null));
            String err = (String) ns.invoke(null, D.class.getClassLoader(), sdk, lp, lp, true,
                    System.getProperty("java.class.path"), null);
            if (err != null) log("broker: class loader namespace: " + err);
            System.loadLibrary("ahl_d_rt");                 // only the RPC binder natives (libahl_d_rt_device)
            System.loadLibrary("ahl_d_zygote");             // natives of Zygote/Clock/Life (jni/zygote.c for bionic, components/device.sh)
            // no preForkInit: RuntimeInit.main of the device app_process ran it (DDM handlers twice: "already registered")
            if (mainLooper) Looper.prepareMainLooper();
            return;
        }
        String[] jni = System.getProperty("core_native_classes").split(",");
        for (String n : jni) try { Class.forName(n, false, D.class.getClassLoader()); } catch (Throwable e) { log("LOAD " + n + ": " + e); }
        System.loadLibrary("android_runtime");
        System.loadLibrary("ahl_d_rt");
        System.loadLibrary("ahl_app");
        System.loadLibrary("ahl_strictjar");   // StrictJarFile: v1 (JAR) signatures of APKs (PackageParser.collectCertificates)
        // NDK pieces of bionic code (WebView provider), before the provider's libraries are loaded (box.sh: AHL_BIONIC)
        if (System.getenv("AHL_BIONIC") != null) System.loadLibrary("wvndk");
        for (String n : jni) {
            // in a zygote not FileObserver: its <clinit> starts the ObserverThread (a zygote forks single-threaded); its
            // processes initialise it on first use
            if (inZygote && n.equals("android.os.FileObserver")) continue;
            try { Class.forName(n, true, D.class.getClassLoader()); } catch (Throwable e) { log("INIT " + n + ": " + e); }
        }
        // as ZygoteInit/RuntimeInit.main before an app or the system server runs: DDM handlers and Android's MIME map
        // (MimeTypeMap; libcore's own minimal one knows no image/png)
        Class.forName("com.android.internal.os.RuntimeInit").getMethod("preForkInit").invoke(null);
        if (mainLooper) Looper.prepareMainLooper();
    }

    /** The broker's socket inside every app/shell sandbox (broker/box.sh). */
    static final String SOCK = "/run/ahl/broker.sock";

    /** The shell client of the command that started the broker (apk-starter): until that one listens, or failed. */
    static void await() throws InterruptedException {
        if (System.getenv("AHL_WAIT") == null) return;
        for (int i = 0; i < 6000 && !new java.io.File(SOCK).exists(); i++) {
            if (new java.io.File("/data/failed").exists()) System.exit(1);
            Thread.sleep(5);
        }
    }

    /** Exit status of a shell command whose broker ended meanwhile (sysexits' EX_UNAVAILABLE; apk-starter). */
    static final int GONE = 69;
    /** An app's threads for the broker's calls into it: as many as kernel binder's thread pool of an app process (ProcessState's
     *  DEFAULT_MAX_BINDER_THREADS), as the device world's processes have them (patch frameworks/native 0007). Every call of the
     *  broker into the app, also a oneway one and a reference count, waits for a free one of them (RpcSession: a connection
     *  per call), where kernel binder queues a oneway call at once: with one, a synchronous call into the app
     *  (IBluetoothHidDeviceCallback, whose handler calls the broker again) holds up every other call into it until it returns. */
    static final int APP_INCOMING_THREADS = 15;
    static android.os.IServiceManager brokerSm;
    static void connect(int incomingThreads) throws Throwable {
        long tc = System.nanoTime();
        IBinder root = Rpc.connect(SOCK, Process.SYSTEM_UID, incomingThreads);
        log("connected in " + (System.nanoTime() - tc) / 1000 + " us, root " + root.getInterfaceDescriptor()
                + ", Process.myUid " + Process.myUid() + " myPid " + Process.myPid());
        brokerSm = android.os.IServiceManager.Stub.asInterface(root);
        setServiceManager(Local.wrap(brokerSm));
    }

    /** The process's system context (ActivityThread.getSystemContext), made once: a second ActivityThread as the current
     *  one would lose the broker's initial application (DeviceConfig, Settings.Config: currentApplication() null). */
    private static Context system;
    static synchronized Context systemContext() throws Throwable {
        if (system == null) system = newSystemContext();
        return system;
    }
    private static Context newSystemContext() throws Throwable {
        Class<?> atc = Class.forName("android.app.ActivityThread");
        java.lang.reflect.Constructor<?> k = atc.getDeclaredConstructor(); k.setAccessible(true);
        Object at = k.newInstance();
        java.lang.reflect.Field cur = atc.getDeclaredField("sCurrentActivityThread"); cur.setAccessible(true); cur.set(null, at);
        java.lang.reflect.Method csc = Class.forName("android.app.ContextImpl").getDeclaredMethod("createSystemContext", atc);
        csc.setAccessible(true);
        return (Context) csc.invoke(null, at);
    }

    static String stats(String what, long[] t) {
        Arrays.sort(t);
        int n = t.length;
        return what + " x" + n + " median " + t[n / 2] / 1000.0 + " us p90 " + t[n * 9 / 10] / 1000.0 + " us p99 "
                + t[n * 99 / 100] / 1000.0 + " us min " + t[0] / 1000.0 + " us";
    }
    interface Call { void run() throws Exception; }
    static void measure(String what, int loops, Call c) throws Exception {
        long[] t = new long[loops];
        for (int i = 0; i < loops; i++) { long s = System.nanoTime(); c.run(); t[i] = System.nanoTime() - s; }
        log("am: " + stats(what, t));
    }

    /** What every app process loads before it connects: in the app's zygote, before the fork, as ZygoteInit.preload. */
    static void appPreload() {
        // AudioSystem's natives, and what loads those of AudioTrack/AudioRecord, MediaPlayer and the codecs on first use (audio_sys.c)
        try { System.loadLibrary("ahl_audiosys"); } catch (Throwable e) { log("app: no audio: " + e); }
        Camera1.install();   // android.hardware.Camera's natives
        // as ZygoteInit.warmUpJcaProviders: the AndroidKeyStore JCA provider (keystore2 = the broker's Keystore)
        android.security.keystore2.AndroidKeyStoreProvider.install();
    }

    /** Sound, player and codec natives (libahl_audio, libahl_player, libahl_media, libahl_stagefright), when an app first uses one (called by audio_sys.c). */
    static void load(String lib) {
        long t = System.nanoTime();
        System.loadLibrary(lib);
        if (lib.equals("ahl_stagefright")) Camera1.install();   // it has MediaProfiles' natives too: the camera's are ours (Profiles)
        log("app: lib" + lib + " on first use (" + (System.nanoTime() - t) / 1000 + " us)");
    }

    private static boolean camera;
    /** Camera stream (libahl_camera), when an app first uses one. */
    static synchronized void camera() {
        if (camera) return;
        camera = true;
        try { System.loadLibrary("ahl_camera"); } catch (Throwable e) { log("app: no camera: " + e); }
    }

    /** A new app process (forked from the app's zygote after appPreload): broker as ServiceManager, then
     *  the unchanged ActivityThread.main (attachApplication ...). */
    static void app(String seq, long t0) throws Throwable {
        if (System.getenv("WAYLAND_DISPLAY") != null) {   // window layer in this process (ahl.dex, box.sh)
            Class<?> ui = Class.forName("ahl.AppUi");
            ui.getMethod("setup").invoke(null);
            Local.uiLocal = ui.getMethod("local", String.class);
        }
        connect(APP_INCOMING_THREADS);
        if (Zygote.seal) Zygote.nSeal();   // an isolated process: from here on confined (before any foreign code)
        Zygote.attachDebugger();
        if (Local.uiLocal != null) {   // window layer: the broker's InputManagerService (game controllers, focus)
            java.lang.reflect.Method bi = Class.forName("ahl.BrokerInput").getDeclaredMethod("connected", IBinder.class);
            bi.setAccessible(true); bi.invoke(null, brokerSm.checkService("input"));
            // ... and its window list (the shell's dumpsys/cmd window): this process's windows are reported there
            java.lang.reflect.Method bw = Class.forName("ahl.BrokerWindows").getDeclaredMethod("connected", IBinder.class);
            bw.setAccessible(true); bw.invoke(null, brokerSm.checkService("window"));
            // ... and its InputMethodManagerService (this process's InputMethodManager goes there, ahl.WlIme)
            java.lang.reflect.Method im = Class.forName("ahl.WlIme").getDeclaredMethod("connected", IBinder.class);
            im.setAccessible(true); im.invoke(null, brokerSm.checkService("input_method"));
        }
        // as RuntimeInit.main/ZygoteInit for every app process: FATAL EXCEPTION logging (pre-handler apps cannot replace),
        // KillApplicationHandler, time zone supplier, java.util.logging to the log, http.agent, socket tagging
        java.lang.reflect.Method ci = Class.forName("com.android.internal.os.RuntimeInit").getDeclaredMethod("commonInit");
        ci.setAccessible(true); ci.invoke(null);
        // ... with the time zone the broker gives in the core settings (it changed since this zygote started: AMS
        // UPDATE_TIME_ZONE, Am.timeZoneChanged), else persist.sys.timezone
        java.lang.reflect.Method zs = android.app.ActivityThread.class.getDeclaredMethod("getStringCoreSetting", String.class, String.class);
        zs.setAccessible(true);
        java.util.function.Supplier<String> zone = () -> {
            android.app.ActivityThread at = android.app.ActivityThread.currentActivityThread();
            try { String z = at == null ? null : (String) zs.invoke(at, "ahl_time_zone", null); if (z != null) return z; }
            catch (ReflectiveOperationException e) { /* not bound yet */ }
            return android.os.SystemProperties.get("persist.sys.timezone");
        };
        Class<?> hooks = Class.forName("dalvik.system.RuntimeHooks");
        hooks.getMethod("clearTimeZoneIdSupplier").invoke(null);   // commonInit's, replaced
        hooks.getMethod("setTimeZoneIdSupplier", java.util.function.Supplier.class).invoke(null, zone);
        // ... and the app's target SDK version (zygote arguments on Android)
        Class<?> vm = Class.forName("dalvik.system.VMRuntime");
        vm.getMethod("setTargetSdkVersion", int.class).invoke(vm.getMethod("getRuntime").invoke(null), Integer.parseInt(System.getenv("AHL_TARGET_SDK")));
        Zygote.preload();
        log("app: ActivityThread.main seq " + seq + " after " + ms(t0) + " ms");
        Class.forName("android.app.ActivityThread").getMethod("main", String[].class).invoke(null, (Object) new String[] {"seq=" + seq});
    }

    /**
     * usage: D broker REGISTRY SOCKDIR | D am PACKAGE LOOPS [headless] (shell, uid 2000) | D am cmd COMMAND... (shell: Shell)
     *        | D fonts FILE (the system font map; FontMap) | D zygote PACKAGE UID (the app's zygote, started by the broker; ahl.Zygote)
     */
    public static void main(String[] a) throws Throwable {
        long t0 = System.nanoTime();
        if (a[0].equals("broker")) {
            // In the device ART the system server's class loader as ZygoteInit makes it for system_server (SYSTEMSERVERCLASSPATH,
            // parent the boot class loader) and the broker in a child of it: the system server jars' odex files of the device
            // build hold exactly this class loader context, ART takes their compiled code only with it (with broker.dex on the
            // same class path the standalone jars' code is rejected, "ClassLoaderContext classpath size mismatch")
            if (System.getenv("AHL_DEVICE_ART") != null && D.class.getClassLoader() == ClassLoader.getSystemClassLoader()) {
                java.lang.reflect.Method m = Class.forName("com.android.internal.os.ZygoteInit").getDeclaredMethod("getOrCreateSystemServerClassLoader");
                m.setAccessible(true);
                ClassLoader broker = new dalvik.system.PathClassLoader(System.getProperty("java.class.path"),
                        System.getProperty("java.library.path"), (ClassLoader) m.invoke(null));
                Thread.currentThread().setContextClassLoader(broker);
                try { broker.loadClass(D.class.getName()).getMethod("main", String[].class).invoke(null, (Object) a); }
                catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
                return;
            }
            // In the device ART (app_process64) RuntimeInit's handler of uncaught exceptions asks the activity manager to
            // kill the process: the broker is the service manager itself, libbinder waits for one forever and the handler
            // holds ActivityManager's singleton, every later caller blocks (a hang, not an end). As system_server, the broker
            // ends: logged, then killed; its sandbox ends with it (device-world.sh)
            if (System.getenv("AHL_DEVICE_ART") != null) Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
                log("broker: FATAL EXCEPTION in thread " + t.getName() + ": " + android.util.Log.getStackTraceString(e));
                android.os.Process.killProcess(android.os.Process.myPid());
                System.exit(10);
            });
            init(true);
            // AudioSystem's natives, as libandroid_runtime registers them in system_server too: AudioService's parcels
            // (AudioFormat, AudioMixerAttributes) and its calls into the audio policy need them
            try { hostLib("ahl_audiosys", "Broker: AudioSystem natives"); } catch (Throwable e) { log("broker: no audio: " + e); }
            Broker.run(a[1], a[2], t0);
            return;
        }
        if (a[0].equals("zygote")) {   // the app's zygote (box.sh zygote): returns in each process forked from it
            String seq = Zygote.main(a[1], Integer.parseInt(a[2]), t0);
            app(seq, System.nanoTime());
            return;
        }
        if (a[0].equals("fonts")) {   // box.sh bootimage
            init(false);
            FontMap.make(a[1]);
            System.exit(0);
        }
        if (a[1].equals("cmd")) {   // the shell's package commands (Shell; the command line apk-starter)
            init(true);
            await();
            int rc = 1;
            try {
                connect(1);   // one thread for the broker's calls back (install/uninstall results)
                if (!a[2].equals("shutdown")) brokerSm.asBinder().linkToDeath(() -> System.exit(GONE), 0);   // it ended while this waits for it
                rc = Shell.run(systemContext(), java.util.Arrays.copyOfRange(a, 2, a.length));
            } catch (Throwable t) {
                t.printStackTrace();
                if (!a[2].equals("shutdown") && (brokerSm == null || !brokerSm.asBinder().pingBinder())) rc = GONE;
            }
            System.exit(rc);
        }
        String pkg = a[1];
        int loops = Integer.parseInt(a[2]);
        init(true);
        connect(0);
        Context c = systemContext();
        PackageManager pm = c.getPackageManager();
        PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS | PackageManager.GET_ACTIVITIES);
        StringBuilder acts = new StringBuilder();
        for (android.content.pm.ActivityInfo ai : pi.activities) acts.append(ai.name).append(ai.exported ? "(exported) " : " ");
        log("am: getPackageInfo " + pi.packageName + " v" + pi.getLongVersionCode() + " uid " + pi.applicationInfo.uid
                + " sourceDir " + pi.applicationInfo.sourceDir + " activities " + acts.toString().trim()
                + " requested " + Arrays.toString(pi.requestedPermissions) + " flags " + Arrays.toString(pi.requestedPermissionsFlags));
        try { pm.getPackageInfo("org.example.missing", 0); log("am: getPackageInfo(missing) returned (unexpected)"); }
        catch (PackageManager.NameNotFoundException e) { log("am: getPackageInfo(missing) -> NameNotFoundException"); }
        android.content.Intent main = new android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER);
        StringBuilder q = new StringBuilder();
        for (android.content.pm.ResolveInfo ri : pm.queryIntentActivities(main, 0)) q.append(ri.activityInfo.packageName).append('/').append(ri.activityInfo.name).append(' ');
        log("am: queryIntentActivities(MAIN/LAUNCHER) -> " + q.toString().trim());
        android.content.Intent launch = pm.getLaunchIntentForPackage(pkg);
        if (a.length > 3 && a[3].equals("headless")) launch.putExtra("io.github.jimbambuli.ahl.headless", true); // test app: no views without a desktop
        String url = System.getenv("AHL_AM_URL");   // as `am start --es url ...` (WebView test app)
        if (url != null) launch.putExtra("url", url);
        String steps = System.getenv("AHL_AM_STEPS");   // test apps: which of their steps
        if (steps != null) launch.putExtra("io.github.jimbambuli.ahl.steps", steps);
        android.content.pm.ResolveInfo ri = pm.resolveActivity(launch, 0);
        log("am: getLaunchIntentForPackage -> " + launch + ", resolveActivity -> " + (ri == null ? null : ri.activityInfo.name));
        for (String p : new String[] {"android.permission.CAMERA", "android.permission.RECORD_AUDIO", "android.permission.INTERNET", "android.permission.READ_CONTACTS"})
            log("am: checkPermission(" + p + ", " + pkg + ") = " + (pm.checkPermission(p, pkg) == PackageManager.PERMISSION_GRANTED ? "GRANTED" : "DENIED")
                    + ", IActivityManager.checkPermission(uid " + pi.applicationInfo.uid + ") = "
                    + (android.app.ActivityManager.getService().checkPermission(p, -1, pi.applicationInfo.uid) == PackageManager.PERMISSION_GRANTED ? "GRANTED" : "DENIED"));

        android.app.IActivityManager am = android.app.ActivityManager.getService();
        int uid = pi.applicationInfo.uid;
        measure("IActivityManager.checkPermission", loops, () -> am.checkPermission("android.permission.CAMERA", -1, uid));
        measure("PackageManager.getPackageInfo(GET_PERMISSIONS)", loops, () -> pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS));
        measure("PackageManager.queryIntentActivities", loops, () -> pm.queryIntentActivities(main, 0));
        // 4 client threads at once: the broker serves them on several RPC threads (setMaxThreads 4)
        Thread[] th = new Thread[4];
        long[][] tt = new long[4][loops];
        long tp = System.nanoTime();
        for (int k = 0; k < 4; k++) {
            final int kk = k;
            th[k] = new Thread(() -> {
                try { for (int i = 0; i < loops; i++) { long s = System.nanoTime(); am.checkPermission("android.permission.CAMERA", -1, uid); tt[kk][i] = System.nanoTime() - s; } }
                catch (Exception e) { log("am: thread " + kk + ": " + e); }
            });
            th[k].start();
        }
        for (Thread t : th) t.join();
        long[] all = new long[4 * loops];
        for (int k = 0; k < 4; k++) System.arraycopy(tt[k], 0, all, k * loops, loops);
        log("am: 4 threads " + stats("IActivityManager.checkPermission", all) + ", wall " + ms(tp) + " ms");

        launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK);   // the tests start it again and again
        long ts = System.nanoTime();
        int r = android.app.ActivityTaskManager.getService().startActivity(null, "com.android.shell", null, launch, null, null, null, 0, 0, null, null);
        log("am: startActivity " + launch.getComponent().flattenToShortString() + " -> " + r + " in " + (System.nanoTime() - ts) / 1000 + " us, wall "
                + System.currentTimeMillis());
        log("am: done, rss_kb=" + rssKb() + " total " + ms(t0) + " ms");
    }
}
