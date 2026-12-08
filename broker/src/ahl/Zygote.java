package ahl;

import java.io.File;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The zygote of one app (box.sh zygote) and the broker's side of it. Each app gets its own zygote, never one shared by
 * apps: ART, the framework and our natives are started once in the app's sandbox, and every process of that app is
 * forked from it, as from Android's app zygote (ZygoteInit with the framework loaded): the main and :remote processes
 * and isolated processes (WebView renderers, bindIsolatedService), which get their own isolated uid in the fork and are
 * confined inside the app's sandbox (natives in jni/zygote.c, jni/seal.h). One way, natively (bwrap) and in a Flatpak
 * (portal sub-sandbox). The fork protocol is ART's ZygoteHooks, as AOSP's Zygote.forkAndSpecialize uses it.
 *
 * Control socket (SOCK_SEQPACKET; the zygote's fd 6, connected by jni/spawn.c), the broker its only peer:
 *   broker -> zygote  "fork SEQ app|isolated ISOUID CODEPKG WAYLAND PRELOAD" + the process' log file, an isolated process' broker socket (SCM_RIGHTS)
 *                     "go" / "no": answer to "pid" (no: a process of this zygote that has not yet ended had that pid; the zygote forks again)
 *                     "kill PID", "quit"
 *   zygote -> broker  "pid SEQ PID": forked, waits for the answer
 *                     "exit PID CODE" (PID 0: the fork was refused)
 * The zygote itself never talks binder; it ends with the broker's connection (and the app's processes with it), and a
 * while after its last process (as ProcessList KILL_APP_ZYGOTE).
 */
final class Zygote {
    static native int nListen(String path);
    static native int nAccept(int fd);
    static native boolean nSend(int fd, String msg, int sendFd, int sendFd2);
    static native String nRecv(int fd, int[] fdOut);
    static native void nClose(int fd);
    static native void nNullStdin();
    static native int nPoll(int fd, int ms);
    static native long nReap();
    static native void nKill(int pid);
    static native String nCheckFds(int[] allowed);
    static native int nOpenPath(String path);
    static native int nPipe(int[] out);
    static native void nWrite(int fd);
    static native int nFork(int wait, int waitW, int isoUid, int sockFd, String codePkg, boolean debug, int[] closeFds);
    static native void nSeal();
    static native boolean nLandlock();
    static native void nNotDumpable();
    static native void nChild(int logFd, String wayland);

    static final boolean FP = new File("/.flatpak-info").exists();
    static boolean seal;   // a forked isolated process: nSeal once connected
    static String preload; // ZygotePreload class of a forked process (android:useAppZygote)
    static String appPkg;  // the package of this zygote (its children)

    // ---- the zygote ----

    /** D zygote PACKAGE UID: init as every app process, then fork on the broker's commands; returns the start sequence in a
     *  forked child. */
    static String main(String pkg, int uid, long t0) throws Throwable {
        D.inZygote = true; appPkg = pkg;
        D.init(false);
        D.appPreload();
        nNullStdin();
        boolean debug = pkg.equals(System.getenv("AHL_JDWP"));
        nNotDumpable();   // its fds (the app's broker socket, the control connection) are not its children's
        Class<?> hooks = Class.forName("dalvik.system.ZygoteHooks");
        java.lang.reflect.Method preFork = hooks.getMethod("preFork"), postForkCommon = hooks.getMethod("postForkCommon"),
                postForkChild = hooks.getMethod("postForkChild", int.class, boolean.class, boolean.class, String.class);
        D.log("zygote: " + pkg + " uid " + uid + " pid " + android.os.Process.myPid() + " ready after " + D.ms(t0) + " ms, rss_kb=" + D.rssKb());
        int c = 6;
        int[] got = new int[2];
        java.util.Set<Integer> children = new java.util.HashSet<>();
        while (true) {
            int ready = nPoll(c, 200);
            for (long x; (x = nReap()) != -1; ) {
                int p = (int) (x >> 32);
                if (children.remove(p)) nSend(c, "exit " + p + " " + (int) x, -1, -1);
            }
            if (ready == 0) continue;
            String cmd = nRecv(c, got);
            if (cmd == null || cmd.equals("quit")) { D.log("zygote: " + (cmd == null ? "the broker is gone" : "ends")); System.exit(0); }
            String[] w = cmd.split(" ");
            if (w[0].equals("kill")) {
                int p = Integer.parseInt(w[1]);
                if (children.contains(p)) nKill(p);
                continue;
            }
            boolean isolated = w[2].equals("isolated");
            preFork.invoke(null);
            // an isolated process is confined by Landlock (its own uid does not separate it from its app): none without it
            String bad = isolated && !nLandlock() ? NO_LANDLOCK : nCheckFds(new int[] {c, got[0], got[1], 5});   // 5: the app's broker socket (O_PATH)
            int child = bad != null ? -1 : fork(c, w[1], isolated ? Integer.parseInt(w[3]) : 0, got[1], w[4], debug);
            if (child == 0) {
                long tc = System.nanoTime();
                seal = isolated;
                if (!w[6].equals("-")) preload = w[6];
                nChild(got[0], isolated || w[5].equals("-") ? null : w[5]);
                long tn = System.nanoTime();
                // as Zygote.forkAndSpecialize: the runtime's post-fork part; "arm64": the native bridge is initialised for
                // apps' bionic code (nbshim; on Android the zygote passes the app's ABI when it needs the bridge)
                // debug: Zygote.DEBUG_ENABLE_JDWP | DEBUG_JAVA_DEBUGGABLE
                postForkChild.invoke(null, debug && !isolated ? 1 | 1 << 8 : 0, false, false, System.getenv("AHL_BIO") != null ? "arm64" : null);
                postForkCommon.invoke(null);   // in parent and child, as Zygote.forkAndSpecialize: the daemons start again
                D.log("zygote: process seq " + w[1] + " pid " + android.os.Process.myPid() + " uid " + android.os.Process.myUid()
                        + (isolated ? " (isolated, code " + w[4] + ")" : "") + " forked, set up in " + D.ms(tc) + " ms (runtime "
                        + D.ms(tn) + " ms)");
                return w[1];
            }
            postForkCommon.invoke(null);
            nClose(got[0]); nClose(got[1]);
            if (child < 0) {
                D.log("zygote: fork of seq " + w[1] + " refused" + (bad != null ? ": " + bad : ""));
                nSend(c, bad == NO_LANDLOCK ? "exit 0 -2" : "exit 0 -1", -1, -1);
            } else children.add(child);
        }
    }

    static final String NO_LANDLOCK = "this kernel has no Landlock, isolated processes are not started (named deviation: a WebView has no renderer)";

    /** Fork, tell the broker the pid, and let the child go when the broker knows it. */
    static int fork(int c, String seq, int isoUid, int sockFd, String codePkg, boolean debug) {
        for (int i = 0; i < 200; i++) {
            int[] p = new int[2];
            if (nPipe(p) != 0) return -1;
            int child = nFork(p[0], p[1], isoUid, sockFd, codePkg, debug, new int[] {c});
            if (child == 0) return 0;
            nClose(p[0]);
            String r = null;
            if (child > 0 && nSend(c, "pid " + seq + " " + child, -1, -1)) r = nRecv(c, new int[2]);   // the broker's next message is the answer
            if ("go".equals(r)) nWrite(p[1]);
            nClose(p[1]);   // without "go" the child ends
            if (!"no".equals(r)) return "go".equals(r) ? child : -1;
        }
        return -1;
    }

    /** android:useAppZygote: as AppZygoteInit, but in the process itself (its app's code never runs in the zygote, from
     *  which the app's other processes come, too); not shared between the processes of such services. */
    static void preload() throws android.os.RemoteException {
        if (preload == null) return;
        try { doPreload(); } catch (ReflectiveOperationException e) { D.log("app: preload " + preload + ": " + e); }
    }
    private static void doPreload() throws ReflectiveOperationException, android.os.RemoteException {
        android.content.pm.ApplicationInfo ai = android.app.AppGlobals.getPackageManager().getApplicationInfo(appPkg, 0, 0);
        java.lang.reflect.Constructor<?> k = null;
        for (java.lang.reflect.Constructor<?> x : Class.forName("android.app.LoadedApk").getDeclaredConstructors()) if (x.getParameterCount() == 7) k = x;
        k.setAccessible(true);
        java.lang.reflect.Method gl = k.getDeclaringClass().getMethod("getClassLoader");
        ClassLoader cl = (ClassLoader) gl.invoke(k.newInstance(null, ai, null, null, false, true, false));
        ((android.app.ZygotePreload) Class.forName(preload, true, cl).getConstructor().newInstance()).doPreload(ai);
    }

    /** In a child forked for the debugged package (AHL_JDWP=PACKAGE): its first process waits here for a Java debugger
     *  (jdb -attach 127.0.0.1:AHL_JDWP_PORT, default 8700), as after "am set-debug-app -w"; the port is then taken. */
    static void attachDebugger() {
        if (seal || !appPkg.equals(System.getenv("AHL_JDWP"))) return;
        String port = System.getenv("AHL_JDWP_PORT");
        try { android.os.Debug.attachJvmtiAgent("libjdwp.so", "transport=dt_socket,server=y,suspend=n,address=127.0.0.1:" + (port == null ? "8700" : port), null); }
        catch (java.io.IOException e) { D.log("app: no debugger: " + e); return; }
        android.os.Debug.waitForDebugger();
    }

    // ---- the broker's side ----

    static final class Z {
        final long[] pulse = {0};   // its socket to the sound server (Pulse)
        int uid, fd = -1; String pkg, sdk; Process process;
        int starting;   // processes asked for, not forked yet (with BY_UID)
        /** its commands in order, after it is ready (not on Am.LAUNCHER: starting another app's zygote must not wait) */
        final java.util.concurrent.ExecutorService cmd = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "zygote-cmd"); t.setDaemon(true); return t; });
        final Map<Integer, Am.Start> children = new ConcurrentHashMap<>();
        final java.util.concurrent.LinkedBlockingQueue<Integer> forked = new java.util.concurrent.LinkedBlockingQueue<>();   // pids of new processes (-1: refused)
        final Map<Integer, long[]> wl = new ConcurrentHashMap<>();
    }
    static final Map<Integer, Z> BY_UID = new ConcurrentHashMap<>();

    static String dir(int uid) { return System.getenv("AHL_RUN") + "/zyg/" + uid; }

    /** The zygote of the package, started on the first process of the app (on Am.LAUNCHER; ready: z.cmd). */
    static Z of(Pm.Pkg pkg) throws java.io.IOException {
        Z z;
        synchronized (BY_UID) {
            z = BY_UID.get(pkg.uid);
            if (z != null && z.process.isAlive()) {
                if (!z.children.isEmpty() || z.starting > 0 || java.util.Objects.equals(z.sdk, AppConfig.get(pkg.name, "sdk"))) { z.starting++; return z; }
                synchronized (z) { if (z.fd >= 0) nSend(z.fd, "quit", -1, -1); }   // another Android version
            }
            z = new Z(); z.uid = pkg.uid; z.pkg = pkg.name; z.starting = 1;
            Broker.serveUid(pkg.uid);   // the app's way to the broker, as long as it has a zygote
            BY_UID.put(pkg.uid, z);
        }
        try { start(z, pkg); }
        catch (java.io.IOException e) { gone(z); throw e; }
        return z;
    }
    /** An app that is about to be started: its zygote meanwhile. Not one without code: that is verified first (Dexopt.starting). */
    static void expect(Pm.Pkg pkg) {
        if (!Dexopt.hasCode(pkg)) return;
        Am.LAUNCHER.execute(() -> {
            try {
                Z z = of(pkg);
                synchronized (BY_UID) { z.starting--; }
                IDLE.schedule(() -> endIdle(z), IDLE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.io.IOException e) { D.log("broker: " + e); }
        });
    }
    /** The compositor proxies of an app's processes: in the Flatpak in the app's data directory, which its sandbox has
     *  anyway (box-flatpak.sh: each path the portal exposes costs a descriptor of the call, about 10 fit). */
    static boolean seesAll(Pm.Pkg pkg) {
        return pkg.granted.contains(android.Manifest.permission.QUERY_ALL_PACKAGES) || Instrument.OF_OTHERS.contains(pkg.name);
    }

    /** Flatpak: the package dirs an app that sees every package reads (AHL_RUN/view/APP, box-flatpak.sh) are hard links
     *  made when its zygote starts; a package installed, updated or removed later is linked in or out here, as every app
     *  reads the current /data/app on Android (the starter app: the label and icon of an app it just installed). */
    static void viewUpdate(String name) {
        File[] views = new File(System.getenv("AHL_RUN"), "view").listFiles();
        if (!FP || views == null) return;
        File reg = new File(Broker.pm.reg, name), lib = new File("/data/app-lib/" + name);
        for (File v : views) {
            Pm.Pkg viewer = Broker.pm.byName.get(v.getName());
            if (viewer == null || !seesAll(viewer) || v.getName().equals(name)) continue;
            File a = new File(v, "app/" + name), l = new File(v, "app-lib/" + name);
            Installs.delete(a); Installs.delete(l);
            if (Broker.pm.byName.containsKey(name)) { link(reg, a); link(lib, l); }
        }
    }

    /** A copy of the tree FROM at TO made of hard links (cp -al). */
    private static void link(File from, File to) {
        if (!from.isDirectory()) return;
        java.nio.file.Path f = from.toPath(), t = to.toPath();
        try (java.util.stream.Stream<java.nio.file.Path> s = java.nio.file.Files.walk(f)) {
            for (java.nio.file.Path p : (Iterable<java.nio.file.Path>) s::iterator) {
                java.nio.file.Path q = t.resolve(f.relativize(p));
                if (java.nio.file.Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) java.nio.file.Files.createDirectories(q);
                else java.nio.file.Files.createLink(q, p);
            }
        } catch (java.io.IOException | RuntimeException e) { D.log("broker: view " + to + " not linked: " + e); }
    }

    private static String wlDir(int uid) {
        Pm.Pkg k = FP ? Broker.pm.forUid(uid) : null;
        return FP ? System.getenv("AHL_APPS") + "/" + (k != null ? k.name : String.valueOf(uid)) + "/wl" : System.getenv("XDG_RUNTIME_DIR") + "/ahl-wl-" + uid;
    }
    /** An app's log (broker/layout.sh: AHL_LOG), kept under 4 MB as logcat keeps its buffers: when a process starts,
     *  a larger one becomes NAME.log.1 and that one NAME.log.2. */
    static File log(String name) {
        File f = new File(System.getenv("AHL_LOG"), name + ".log");
        if (f.length() > 4L << 20) { new File(f + ".1").renameTo(new File(f + ".2")); f.renameTo(new File(f + ".1")); }
        return f;
    }
    private static void start(Z z, Pm.Pkg pkg) throws java.io.IOException {
        String d = dir(pkg.uid);
        new File(d + "/iso").mkdirs();
        int l = nListen(d + "/cmd.sock");
        ProcessBuilder pb = new ProcessBuilder("/bin/bash", System.getenv("AHL_B") + "/box.sh", "zygote", pkg.name, String.valueOf(pkg.uid));
        pb.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log(pkg.name)));
        // the app's processes reach the compositor through the broker's proxies (WlFocus), here a directory of them
        if (System.getenv("XDG_RUNTIME_DIR") != null && System.getenv("WAYLAND_DISPLAY") != null) {
            new File(wlDir(pkg.uid)).mkdirs();
            pb.environment().put(FP ? "AHL_WL" : "WAYLAND_DISPLAY", FP ? wlDir(pkg.uid) : "ahl-wl-" + pkg.uid);
        }
        // an app that sees every package (QUERY_ALL_PACKAGES: launchers, installers) reads their APKs (labels, icons), as
        // every app may read /data/app on Android; others only see their own (box.sh AHL_ALL_APKS)
        if (seesAll(pkg)) pb.environment().put("AHL_ALL_APKS", "1");
        else pb.environment().remove("AHL_ALL_APKS");
        // the whole shared storage only for apps that have it on Android without FUSE's checks (WRITE_MEDIA_STORAGE:
        // MediaProvider, ExternalStorageProvider; MANAGE_EXTERNAL_STORAGE: "all files access", its app op allowed (the
        // shell may: appops set); every other one sees its
        // own directories (box.sh storage_view), the rest through MediaStore and the file picker
        if (pkg.granted.contains(android.Manifest.permission.WRITE_MEDIA_STORAGE) || pkg.granted.contains(android.Manifest.permission.MANAGE_EXTERNAL_STORAGE)
                || pkg.p.requestedPermissions.contains(android.Manifest.permission.MANAGE_EXTERNAL_STORAGE) && Broker.appOps != null && Broker.appOps.checkOperationRaw(android.app.AppOpsManager.OP_MANAGE_EXTERNAL_STORAGE, pkg.uid, pkg.name, null) == android.app.AppOpsManager.MODE_ALLOWED) {
            pb.environment().put("AHL_STORAGE", "full");
            D.log("broker: " + pkg.name + " sees the whole shared storage");
        } else if ((pkg.p.applicationInfo.targetSdkVersion < 29 || pkg.p.applicationInfo.targetSdkVersion == 29 && pkg.p.applicationInfo.hasRequestedLegacyExternalStorage())
                && pkg.granted.contains(android.Manifest.permission.READ_EXTERNAL_STORAGE)) {
            // legacy storage (OP_LEGACY_STORAGE: target SDK 28 or lower, or 29 with requestLegacyExternalStorage): all of it, to
            // write only with WRITE_EXTERNAL_STORAGE
            pb.environment().put("AHL_STORAGE", pkg.granted.contains(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ? "full" : "read");
            D.log("broker: " + pkg.name + " has legacy storage (" + pb.environment().get("AHL_STORAGE") + ")");
        } else pb.environment().remove("AHL_STORAGE");
        // media files by path, read only, as FUSE gives them to holders of READ_MEDIA_* (and of READ_EXTERNAL_STORAGE up
        // to target SDK 32): their folders (box.sh storage_view); decided at the zygote's start
        boolean legacy = pkg.granted.contains(android.Manifest.permission.READ_EXTERNAL_STORAGE) && pkg.p.applicationInfo.targetSdkVersion <= 32;
        StringBuilder media = new StringBuilder();
        if (legacy || pkg.granted.contains(android.Manifest.permission.READ_MEDIA_IMAGES)) media.append("images ");
        if (legacy || pkg.granted.contains(android.Manifest.permission.READ_MEDIA_VIDEO)) media.append("video ");
        if (legacy || pkg.granted.contains(android.Manifest.permission.READ_MEDIA_AUDIO)) media.append("audio ");
        if (media.length() > 0) pb.environment().put("AHL_MEDIA", media.toString().trim()); else pb.environment().remove("AHL_MEDIA");
        // the Android version it sees (AppConfig)
        String sdk = z.sdk = AppConfig.sdk(pkg.name);
        if (sdk != null) pb.environment().put("AHL_SDK", sdk); else pb.environment().remove("AHL_SDK");
        pb.environment().put("AHL_TARGET_SDK", String.valueOf(pkg.p.applicationInfo.targetSdkVersion));
        // the code path AOSP's PackageManagerService installed to (/data/app/~~X/PKG-Y, device-ART path: SystemZygote)
        String code = System.getProperty("ahl.app.code." + pkg.name);
        if (code != null) pb.environment().put("AHL_APP_CODE", code); else pb.environment().remove("AHL_APP_CODE");
        pb.environment().remove("AHL_DEVICE_ART");   // the app process stays today's (host ART) on the device-ART path too
        // the WebView provider the unchanged WebViewUpdateService names (device-ART path), for every app: box.sh zygote
        String wv = code != null ? SystemZygote.webViewProvider() : null;
        if (wv != null) pb.environment().put("AHL_WV_APP", wv); else pb.environment().remove("AHL_WV_APP");
        // Digitalis only for an app with arm64 libraries
        String abi = pkg.p.applicationInfo.primaryCpuAbi;
        if (abi != null) pb.environment().put("AHL_APP_ABI", abi); else pb.environment().remove("AHL_APP_ABI");
        // sound through its own socket (Pulse)
        String pulse = Pulse.start(pkg.uid, z.pulse);
        if (pulse != null) pb.environment().put("AHL_APP_PULSE", pulse); else pb.environment().remove("AHL_APP_PULSE");
        // network only with INTERNET (as the inet group on Android)
        if (pkg.granted.contains(android.Manifest.permission.INTERNET)) pb.environment().put("AHL_APP_NET", "1");
        else pb.environment().remove("AHL_APP_NET");
        // a Java debugger (AHL_JDWP=PACKAGE from the launcher's environment, box.sh: the network for its port) only for an app
        // that declares android:debuggable, as ProcessList gives Zygote.DEBUG_ENABLE_JDWP only to those on a user build
        String jdwp = System.getenv("AHL_JDWP");
        if (pkg.name.equals(jdwp) && (pkg.p.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) pb.environment().put("AHL_JDWP", jdwp);
        else {
            if (pkg.name.equals(jdwp)) D.log("broker: " + pkg.name + " is not debuggable: no debugger");
            pb.environment().remove("AHL_JDWP");
        }
        long t0 = System.nanoTime();
        z.process = pb.start();   // on Am.LAUNCHER (fork): the parent-death signal of its sandbox refers to that thread
        Am.OF_PACKAGE.computeIfAbsent(pkg.name, x -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(z.process);
        z.cmd.execute(() -> { try { connect(z, d, t0, l); } catch (java.io.IOException e) { D.log("broker: " + e); gone(z); } });
    }
    /** The zygote has ended, with all its processes: what was there for them goes, unless the app has a new one. */
    static void gone(Z z) {
        synchronized (BY_UID) {
            BY_UID.remove(z.uid, z);
            if (BY_UID.containsKey(z.uid)) return;
            Broker.stopUid(z.uid);
            for (String f : new String[] {dir(z.uid) + "/iso", dir(z.uid), System.getenv("AHL_RUN") + "/pulse/" + z.uid,
                    wlDir(z.uid)}) new File(f).delete();
        }
        Life.changed();
    }
    static void connect(Z z, String d, long t0, int l) throws java.io.IOException {
        for (int i = 0; i < 3000 && z.fd < 0 && z.process.isAlive(); i++) if (nPoll(l, 10) == 1) z.fd = nAccept(l);
        nClose(l);
        new File(d + "/cmd.sock").delete();   // the broker is its only peer, ever
        if (z.fd < 0) {
            String how = z.process.isAlive() ? "no connection in 30 s" : "it ended with " + z.process.exitValue();
            z.process.destroyForcibly();
            throw new java.io.IOException("zygote of " + z.pkg + " did not start: " + how);
        }
        D.log("broker: zygote of " + z.pkg + " uid " + z.uid + " launched " + D.ms(t0) + " ms after its start");
        Thread t = new Thread(() -> read(z), "zygote-" + z.uid);
        t.setDaemon(true); t.start();
    }

    /** Ended processes as the zygote reports them; at its end all of the app's processes ended with it. */
    static void read(Z z) {
        int[] got = new int[2];
        for (String m; (m = nRecv(z.fd, got)) != null; ) {
            String[] w = m.split(" ");
            if (w[0].equals("pid")) z.forked.offer(Integer.parseInt(w[2]));
            else if (w[1].equals("0")) z.forked.offer(w[2].equals("-2") ? -2 : -1);   // refused (-2: an isolated process, no Landlock)
            else ended(z, Integer.parseInt(w[1]), Integer.parseInt(w[2]));
        }
        synchronized (BY_UID) { BY_UID.remove(z.uid, z); }   // no new processes
        synchronized (z) { nClose(z.fd); z.fd = -1; }
        z.forked.offer(-1);
        if (z.pulse[0] != 0) Pulse.nStop(z.pulse[0]);
        z.cmd.shutdown();
        try { D.log("broker: zygote of " + z.pkg + " ended (exit " + z.process.waitFor() + ")"); } catch (InterruptedException e) { }
        for (Integer p : z.children.keySet()) ended(z, p, 137);
        gone(z);
        java.util.List<Process> l = Am.OF_PACKAGE.get(z.pkg);
        if (l != null) l.remove(z.process);
    }
    static void ended(Z z, int pid, int code) {
        Am.Start s = z.children.remove(pid);
        long[] wl = z.wl.remove(pid);
        if (wl != null && wl[0] != 0) WlFocus.stop(wl[0]);
        if (s != null && s.codePkg != null) Rpc.stop(dir(z.uid) + "/iso/" + s.uid + ".sock");
        // its session ends with it, though another process of the app may hold its descriptors (SCM_RIGHTS, fork)
        else if (s != null && s.pid > 0) Rpc.endSessions(Broker.sockDir + "/" + z.uid + ".sock", s.pid);
        if (s != null) try { Am.processDied(s, code); } catch (RuntimeException e) { D.log("broker: " + android.util.Log.getStackTraceString(e)); }
        if (z.children.isEmpty()) IDLE.schedule(() -> endIdle(z), IDLE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** A zygote without processes ends after ProcessList's KILL_APP_ZYGOTE_DELAY_MS. */
    static final long IDLE_MS = 5000;
    static final java.util.concurrent.ScheduledExecutorService IDLE = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "zygote-idle"); t.setDaemon(true); return t; });
    static void endIdle(Z z) {
        synchronized (BY_UID) {
            if (!z.children.isEmpty() || z.starting > 0 || !BY_UID.remove(z.uid, z)) return;
        }
        synchronized (z) { if (z.fd >= 0) nSend(z.fd, "quit", -1, -1); }
    }

    /** New process of the app from its zygote (Am.startProcess): its log, its Wayland proxy. Done on Am.LAUNCHER, so the
     *  caller (holding Am.PROCS) does not wait for a zygote to start; a failure ends the process record as its death would. */
    static void fork(Am.Start s, String logName) { Dexopt.starting(s.pkg, () -> Am.LAUNCHER.execute(() -> launch(s, logName))); }
    private static void launch(Am.Start s, String logName) {
        Z z;
        try { z = of(s.pkg); }
        catch (Exception e) { D.log("broker: process " + s.proc + " seq " + s.seq + " not started: " + e); Am.processDied(s, -1); return; }
        s.zygote = z;
        try {
            z.cmd.execute(() -> {
                Roles.awaitUserStart(s.pkg.name);   // as apps start after RoleService.onUserStarting
                try { forkNow(z, s, logName); }
                catch (Exception e) { D.log("broker: process " + s.proc + " seq " + s.seq + " not started: " + e); Am.processDied(s, -1); }
                finally {
                    synchronized (BY_UID) { z.starting--; }
                    if (z.children.isEmpty()) IDLE.schedule(() -> endIdle(z), IDLE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);   // no fork
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {   // the zygote just ended
            D.log("broker: process " + s.proc + " seq " + s.seq + " not started: zygote of " + s.pkg.name + " ended");
            Am.processDied(s, -1);
        }
    }
    static void forkNow(Z z, Am.Start s, String logName) throws java.io.IOException {
        if (z.fd < 0) throw new java.io.IOException("zygote of " + s.pkg.name + " is not running");
        String wd = null;
        long[] wl = new long[1];
        int sockFd = -1;
        if (s.codePkg != null) {   // its broker socket
            String sock = dir(z.uid) + "/iso/" + s.uid + ".sock";
            Broker.serveAt(sock, s.uid, z.uid);
            sockFd = nOpenPath(sock);
        } else {
            String n = WlFocus.start(s.uid, s.seq, wl, wlDir(z.uid));
            if (n != null) wd = (FP ? wlDir(z.uid) : "ahl-wl-" + z.uid) + "/" + n;
        }
        Integer pid = null;
        try (android.os.ParcelFileDescriptor log = android.os.ParcelFileDescriptor.open(log(logName),
                android.os.ParcelFileDescriptor.MODE_WRITE_ONLY | android.os.ParcelFileDescriptor.MODE_CREATE | android.os.ParcelFileDescriptor.MODE_APPEND)) {
            synchronized (z) {
                if (s.killed) throw new java.io.IOException("not wanted any more");
                z.forked.clear();
                if (!nSend(z.fd, "fork " + s.seq + " " + (s.codePkg == null ? "app 0 -" : "isolated " + s.uid + " " + s.codePkg)
                        + " " + (wd == null ? "-" : wd) + " " + (s.preload == null ? "-" : s.preload), log.getFd(), sockFd)) throw new java.io.IOException("zygote of " + s.pkg.name + " is gone");
                // the pid is the kernel's choice, known here before the process runs (lock held: the answer is the next message)
                try {
                    while ((pid = z.forked.poll(20, java.util.concurrent.TimeUnit.SECONDS)) != null && pid > 0 && !claim(z, s, pid, wl)) nSend(z.fd, "no", -1, -1);
                } catch (InterruptedException e) { }
                if (pid != null && pid == -2) throw new java.io.IOException("the zygote of " + s.pkg.name + " refused it: " + NO_LANDLOCK);
                if (pid == null || pid < 0) throw new java.io.IOException("no fork by the zygote of " + s.pkg.name);
                D.log("broker: process " + s.proc + " seq " + s.seq + " forked as pid " + pid + " uid " + s.uid + " " + D.ms(s.t0) + " ms after its start");
                nSend(z.fd, "go", -1, -1);
            }
        } finally {
            nClose(sockFd);
            if (pid == null || pid < 0) WlFocus.stop(wl[0]);
        }
    }

    /** The pid (in the app's pid namespace) is the process' if no process of this zygote whose end is not yet handled has it. */
    static boolean claim(Z z, Am.Start s, int pid, long[] wl) {
        synchronized (BY_UID) {
            if (z.children.containsKey(pid)) return false;
            s.innerPid = pid; z.wl.put(pid, wl); z.children.put(pid, s);
            return true;
        }
    }

    /** Ends one process of an app (an isolated process whose service was brought down). */
    static void kill(Am.Start s) {
        Z z = s.zygote;
        if (z == null) { s.killed = true; return; }
        synchronized (z) { s.killed = true; if (s.innerPid > 0 && z.fd >= 0) nSend(z.fd, "kill " + s.innerPid, -1, -1); }
    }
}
