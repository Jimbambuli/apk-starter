package probe;

import java.io.File;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The zygote of one app (box.sh zygote) and the broker's side of it. Each app gets its own zygote, never one shared by
 * apps: ART, the framework and our natives are started once in the app's sandbox, and every process of that app is
 * forked from it, as from Android's app zygote (ZygoteInit with the framework loaded): the main and :remote processes
 * and isolated processes (WebView renderers, bindIsolatedService), which get their own isolated uid and sandbox in the
 * fork (natives in jni/zygote.c). The fork protocol is ART's ZygoteHooks, as AOSP's Zygote.forkAndSpecialize uses it.
 *
 * Control socket /run/wegc/zygote/cmd.sock (SOCK_SEQPACKET), the broker its only peer:
 *   broker -> zygote  "fork SEQ PID app|isolated ISOUID CODEPKG WAYLAND" + the process' log file (SCM_RIGHTS)
 *                     "kill PID"
 *   zygote -> broker  "exit PID CODE" (also for a fork that failed: CODE -1)
 * The zygote itself never talks binder; it ends with the broker's connection (and the app's processes with it).
 */
final class Zygote {
    static native int nListen(String path);
    static native int nAccept(int fd);
    static native int nConnect(String path);
    static native boolean nSend(int fd, String msg, int sendFd);
    static native String nRecv(int fd, int[] fdOut);
    static native void nClose(int fd);
    static native void nNullStdin();
    static native int nPoll(int fd, int ms);
    static native long nReap();
    static native void nKill(int pid);
    static native String nCheckFds(int[] allowed);
    static native int nForkApp(int pid, int[] closeFds);
    static native int nForkIsolated(int pid, int isoUid, String codePkg, int[] closeFds);
    static native void nChild(int logFd, String wayland);

    static final String DIR = "/run/wegc/zygote";

    // ---- the zygote ----

    /** D zygote UID: init as every app process, then fork on the broker's commands; returns in a forked child. */
    static String[] main(int uid, long t0) throws Throwable {
        D.inZygote = true;
        D.init(false);
        D.appPreload();
        nNullStdin();
        Class<?> hooks = Class.forName("dalvik.system.ZygoteHooks");
        java.lang.reflect.Method preFork = hooks.getMethod("preFork"), postForkCommon = hooks.getMethod("postForkCommon"),
                postForkChild = hooks.getMethod("postForkChild", int.class, boolean.class, boolean.class, String.class);
        int l = nListen(DIR + "/cmd.sock");
        D.log("zygote: uid " + uid + " ready after " + D.ms(t0) + " ms, rss_kb=" + D.rssKb());
        int c = nAccept(l);
        nClose(l); new File(DIR + "/cmd.sock").delete();   // the broker is its only peer, ever
        int[] got = new int[1];
        Map<Integer, Integer> pidOf = new java.util.HashMap<>();   // our child (an isolated process' init) -> the broker's pid
        while (true) {
            int ready = nPoll(c, 200);
            for (long x; (x = nReap()) != -1; ) {
                Integer p = pidOf.remove((int) (x >> 32));
                if (p != null) nSend(c, "exit " + p + " " + (int) x, -1);
            }
            if (ready == 0) continue;
            String cmd = nRecv(c, got);
            if (cmd == null) { D.log("zygote: the broker is gone"); System.exit(0); }
            String[] w = cmd.split(" ");
            if (w[0].equals("kill")) {
                int p = Integer.parseInt(w[1]);
                for (Map.Entry<Integer, Integer> e : pidOf.entrySet()) if (e.getValue() == p) nKill(e.getKey());
                continue;
            }
            int pid = Integer.parseInt(w[2]);
            boolean isolated = w[3].equals("isolated");
            preFork.invoke(null);
            String bad = nCheckFds(new int[] {c, got[0]});
            int child = bad != null ? -1 : isolated ? nForkIsolated(pid, Integer.parseInt(w[4]), w[5], new int[] {c})
                    : nForkApp(pid, new int[] {c});
            if (child == 0) {
                long tc = System.nanoTime();
                nChild(got[0], isolated || w[6].equals("-") ? null : w[6]);
                long tn = System.nanoTime();
                // as Zygote.forkAndSpecialize: the runtime's post-fork part; "arm64": the native bridge is initialised for
                // apps' bionic code (nbshim; on Android the zygote passes the app's ABI when it needs the bridge)
                postForkChild.invoke(null, 0, false, false, System.getenv("WEGC_BIO") != null ? "arm64" : null);
                postForkCommon.invoke(null);   // in parent and child, as Zygote.forkAndSpecialize: the daemons start again
                D.log("zygote: process seq " + w[1] + " pid " + android.os.Process.myPid() + " uid " + android.os.Process.myUid()
                        + (isolated ? " (isolated, code " + w[5] + ")" : "") + " forked, set up in " + D.ms(tc) + " ms (runtime "
                        + D.ms(tn) + " ms)");
                return new String[] {w[1]};
            }
            postForkCommon.invoke(null);
            nClose(got[0]);
            if (child < 0) {
                D.log("zygote: fork of seq " + w[1] + " refused" + (bad != null ? ": " + bad : ""));
                nSend(c, "exit " + pid + " -1", -1);
            } else pidOf.put(child, pid);
        }
    }

    // ---- the broker's side ----

    /** Zygotes per app: off in a Flatpak (no nested sandboxes there) and for a debugged app (WEGC_JDWP), or WEGC_ZYGOTE=0. */
    static boolean on() {
        return !"0".equals(System.getenv("WEGC_ZYGOTE")) && !new File("/.flatpak-info").exists() && System.getenv("WEGC_JDWP") == null;
    }

    static final class Z {
        int uid, pid, fd = -1; String pkg; Process process;
        /** its commands in order, after it is ready (not on Am.LAUNCHER: starting another app's zygote must not wait) */
        final java.util.concurrent.ExecutorService cmd = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "zygote-cmd"); t.setDaemon(true); return t; });
        final Map<Integer, Am.Start> children = new ConcurrentHashMap<>();
        final Map<Integer, long[]> wl = new ConcurrentHashMap<>();
    }
    static final Map<Integer, Z> BY_UID = new ConcurrentHashMap<>();

    static String dir(int uid) { return System.getenv("WEGC_RUN") + "/zyg/" + uid; }

    /** The zygote of the package, started on the first process of the app (on Am.LAUNCHER; ready: z.cmd). */
    static Z of(Pm.Pkg pkg) throws java.io.IOException {
        Z z = BY_UID.get(pkg.uid);
        if (z != null && z.process.isAlive()) return z;
        z = new Z(); z.uid = pkg.uid; z.pkg = pkg.name; z.pid = Am.nextPid();
        String run = System.getenv("WEGC_RUN"), d = dir(pkg.uid);
        new File(d + "/iso").mkdirs(); new File(d + "/cmd.sock").delete();
        ProcessBuilder pb = new ProcessBuilder("/bin/bash", System.getenv("WEGC_B") + "/box.sh", "zygote", pkg.name,
                String.valueOf(pkg.uid), "0", String.valueOf(z.pid));
        pb.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(new File(run + "/apps/" + pkg.name + ".log")));
        // the app's processes reach the compositor through the broker's proxies (WlFocus), here a directory of them
        String xdg = System.getenv("XDG_RUNTIME_DIR");
        if (xdg != null && System.getenv("WAYLAND_DISPLAY") != null) {
            new File(xdg + "/wegc-wl-" + pkg.uid).mkdirs();
            pb.environment().put("WAYLAND_DISPLAY", "wegc-wl-" + pkg.uid);
        }
        if (pkg.granted.contains(android.Manifest.permission.QUERY_ALL_PACKAGES)) pb.environment().put("WEGC_ALL_APKS", "1");
        else pb.environment().remove("WEGC_ALL_APKS");
        long t0 = System.nanoTime();
        z.process = pb.start();   // on Am.LAUNCHER (fork): the parent-death signal of its sandbox refers to that thread
        Am.OF_PACKAGE.computeIfAbsent(pkg.name, x -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(z.process);
        BY_UID.put(pkg.uid, z);
        Z zz = z;
        z.cmd.execute(() -> { try { connect(zz, d, t0); } catch (java.io.IOException e) { D.log("broker: " + e); } });
        return z;
    }
    static void connect(Z z, String d, long t0) throws java.io.IOException {
        for (int i = 0; i < 600 && z.fd < 0 && z.process.isAlive(); i++) {
            if (new File(d + "/cmd.sock").exists()) z.fd = nConnect(d + "/cmd.sock");
            if (z.fd < 0) try { Thread.sleep(10); } catch (InterruptedException e) { throw new java.io.InterruptedIOException(); }
        }
        if (z.fd < 0) { z.process.destroyForcibly(); throw new java.io.IOException("zygote of " + z.pkg + " did not start"); }
        D.log("broker: zygote of " + z.pkg + " uid " + z.uid + " pid " + z.pid + " ready in " + D.ms(t0) + " ms");
        Thread t = new Thread(() -> read(z), "zygote-" + z.uid);
        t.setDaemon(true); t.start();
    }

    /** Ended processes as the zygote reports them; at its end all of the app's processes ended with it. */
    static void read(Z z) {
        int[] got = new int[1];
        for (String m; (m = nRecv(z.fd, got)) != null; ) {
            String[] w = m.split(" ");
            if (w[0].equals("exit")) ended(z, Integer.parseInt(w[1]), Integer.parseInt(w[2]));
        }
        BY_UID.remove(z.uid, z);
        nClose(z.fd);
        z.cmd.shutdown();
        try { D.log("broker: zygote of " + z.pkg + " ended (exit " + z.process.waitFor() + ")"); } catch (InterruptedException e) { }
        for (Integer p : z.children.keySet()) ended(z, p, 137);
    }
    static void ended(Z z, int pid, int code) {
        Am.Start s = z.children.remove(pid);
        long[] wl = z.wl.remove(pid);
        if (wl != null && wl[0] != 0) WlFocus.stop(wl[0]);
        if (s != null) Am.processDied(s, code);
    }

    /** New process of the app from its zygote (Am.startProcess): pid as chosen, its log, its Wayland proxy. Done on
     *  Am.LAUNCHER, so the caller (holding Am.PROCS) does not wait for a zygote to start; a failure ends the process
     *  record as its death would. */
    static void fork(Am.Start s, String logName) {
        Am.LAUNCHER.execute(() -> {
            Z z;
            try { z = of(s.pkg); }
            catch (Exception e) { D.log("broker: process " + s.proc + " seq " + s.seq + " not started: " + e); Am.processDied(s, -1); return; }
            s.zygote = z;
            z.cmd.execute(() -> {
                try { forkNow(z, s, logName); }
                catch (Exception e) { D.log("broker: process " + s.proc + " seq " + s.seq + " not started: " + e); z.children.remove(s.pid); Am.processDied(s, -1); }
            });
        });
    }
    static void forkNow(Z z, Am.Start s, String logName) throws java.io.IOException {
        if (z.fd < 0) throw new java.io.IOException("zygote of " + s.pkg.name + " is not running");
        String wd = null;
        long[] wl = new long[1];
        if (s.codePkg == null) {
            String n = WlFocus.start(s.uid, s.pid, wl, "wegc-wl-" + z.uid);
            if (n != null) wd = "wegc-wl-" + z.uid + "/" + n;
        } else Broker.serveAt(dir(z.uid) + "/iso/" + s.uid + ".sock", s.uid);   // its broker socket, in the zygote's dir
        z.wl.put(s.pid, wl);
        z.children.put(s.pid, s);
        android.os.ParcelFileDescriptor log = android.os.ParcelFileDescriptor.open(new File(System.getenv("WEGC_RUN") + "/apps/" + logName + ".log"),
                android.os.ParcelFileDescriptor.MODE_WRITE_ONLY | android.os.ParcelFileDescriptor.MODE_CREATE | android.os.ParcelFileDescriptor.MODE_APPEND);
        boolean sent;
        synchronized (z) {
            sent = nSend(z.fd, "fork " + s.seq + " " + s.pid + " " + (s.codePkg == null ? "app 0 -" : "isolated " + s.uid + " " + s.codePkg)
                    + " " + (wd == null ? "-" : wd), log.getFd());
        }
        log.close();
        if (!sent) { z.children.remove(s.pid); throw new java.io.IOException("zygote of " + s.pkg.name + " is gone"); }
    }

    /** Ends one process of an app (an isolated process whose service was brought down). */
    static void kill(Am.Start s) {
        Z z = s.zygote;
        if (z != null) synchronized (z) { nSend(z.fd, "kill " + s.pid, -1); }
    }
}
