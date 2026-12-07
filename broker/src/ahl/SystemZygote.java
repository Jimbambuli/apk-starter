package ahl;

import java.util.ArrayList;
import java.util.List;

/**
 * The sockets AOSP's ActivityManagerService talks to on a device, served by the device-ART broker (AHL draft 7.1 §4):
 * <ul>
 * <li>/dev/socket/zygote (ZygoteProcess' protocol): the ABI list, boot completed and the other settings answered; a process
 * start of an app is done by the app's own zygote (ahl.Zygote: box.sh zygote, the app's own sandbox), with the package as
 * the unchanged PackageManagerService installed it and the start sequence AMS gave ("seq=", which ActivityThread.main
 * reports in attachApplication); the answer is the pid as this process sees it. A start of a process without its own APK
 * (the system's persistent processes) is refused (pid -1, AMS: "Failure starting process").</li>
 * <li>/dev/socket/lmkd (ProcessList's LmkdConnection): a protocol counterpart that kills nothing (draft 7.1 §4 lmkd); without
 * it ProcessList.writeLmkd waits 3 s under the ActivityManager lock, every second again.</li>
 * </ul>
 */
final class SystemZygote {
    private static android.net.LocalSocket zygote;   // kept: its descriptor is the listening socket's

    static void serveZygote() throws java.io.IOException {
        android.net.LocalSocket l = zygote = new android.net.LocalSocket(android.net.LocalSocket.SOCKET_STREAM);
        l.bind(new android.net.LocalSocketAddress("/dev/socket/zygote", android.net.LocalSocketAddress.Namespace.FILESYSTEM));
        android.net.LocalServerSocket srv = new android.net.LocalServerSocket(l.getFileDescriptor());
        daemon("zygote", () -> {
            for (;;) try {
                android.net.LocalSocket c = srv.accept();
                daemon("zygote-connection", () -> zygoteConnection(c));
            } catch (java.io.IOException e) { D.log("system zygote: accept: " + e); return; }
        });
    }

    static void serveLmkd() throws Throwable {
        java.io.FileDescriptor l = android.system.Os.socket(android.system.OsConstants.AF_UNIX, android.system.OsConstants.SOCK_SEQPACKET, 0);
        android.system.Os.bind(l, (java.net.SocketAddress) SystemServices.call("android.system.UnixSocketAddress", "createFileSystem",
                new Class<?>[] {String.class}, "/dev/socket/lmkd"));
        android.system.Os.listen(l, 4);
        daemon("lmkd", () -> {
            for (;;) try {
                java.io.FileDescriptor c = android.system.Os.accept(l, null);
                daemon("lmkd-connection", () -> lmkdConnection(c));
            } catch (android.system.ErrnoException | java.net.SocketException e) { D.log("system lmkd: accept: " + e); return; }
        });
    }

    private static void daemon(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    /** one connection of ZygoteProcess: commands "argc\nargs..." (ZygoteConnection/ZygoteArguments) */
    private static void zygoteConnection(android.net.LocalSocket c) {
        try (android.net.LocalSocket s = c;
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream()));
                java.io.DataOutputStream o = new java.io.DataOutputStream(c.getOutputStream())) {
            for (String n; (n = r.readLine()) != null; ) {
                List<String> args = new ArrayList<>();
                for (int i = Integer.parseInt(n.trim()); i > 0; i--) args.add(r.readLine());
                if (args.contains("--query-abi-list")) {
                    byte[] b = android.os.Build.SUPPORTED_64_BIT_ABIS[0].getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                    o.writeInt(b.length);
                    o.write(b);
                } else if (args.stream().anyMatch(x -> x.startsWith("--setuid="))) {
                    o.writeInt(start(args));
                    o.writeBoolean(false);   // usingWrapper
                } else {
                    o.writeInt(0);   // the settings commands (boot completed, API deny list, ...): accepted
                }
                o.flush();
            }
        } catch (java.io.IOException | RuntimeException e) { D.log("system zygote: connection: " + e); }
    }

    /** the pid of the started process (as this process sees it), or -1 */
    private static final java.util.concurrent.ExecutorService LAUNCHER = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "system-zygote-launcher"); t.setDaemon(true); return t;
    });

    private static int start(List<String> args) {
        try {
            int uid = -1; long seq = -1; String nice = null, pkg = null;
            for (String a : args) {
                if (a.startsWith("--setuid=")) uid = Integer.parseInt(a.substring(9));
                else if (a.startsWith("--nice-name=")) nice = a.substring(12);
                else if (a.startsWith("--package-name=")) pkg = a.substring(15);
                else if (a.startsWith("seq=")) seq = Long.parseLong(a.substring(4));
            }
            if (pkg == null) pkg = nice;
            android.content.pm.ApplicationInfo ai = SystemServices.ctx.getPackageManager().getApplicationInfo(pkg, 0);
            if (ai.sourceDir == null || !ai.sourceDir.startsWith("/data/app/")) {
                D.log("system zygote: start of " + nice + " (uid " + uid + ") refused: no app of its own (" + ai.sourceDir + ")");
                return -1;
            }
            String code = new java.io.File(ai.sourceDir).getParent();   // /data/app/~~X/PKG-Y
            Pm.Pkg k = new Pm.Pkg();
            k.name = pkg; k.uid = uid;
            k.p = new android.content.pm.PackageParser().parsePackage(new java.io.File(code), 0);
            k.p.applicationInfo.uid = uid;
            for (String p : k.p.requestedPermissions)
                if (SystemServices.ctx.getPackageManager().checkPermission(p, pkg) == android.content.pm.PackageManager.PERMISSION_GRANTED) k.granted.add(p);
            Am.Start s = new Am.Start();
            s.seq = seq; s.pkg = k; s.uid = uid; s.proc = nice; s.t0 = System.nanoTime();
            System.setProperty("ahl.app.code." + pkg, code.substring("/data/app/".length()));
            // the app's zygote dies with the thread that started it (its sandbox's parent-death signal, Zygote.start): one
            // that lives as long as the broker, not this connection's
            Zygote.Z z = LAUNCHER.submit(() -> Zygote.of(k)).get();
            for (int i = 0; i < 200 && z.fd < 0 && z.process.isAlive(); i++) Thread.sleep(100);
            Zygote.forkNow(z, s, pkg);
            // the zygote reports the pid in the app's own pid namespace; AMS needs the one Binder.getCallingPid gives here
            java.lang.reflect.Field zp = z.process.getClass().getDeclaredField("pid");   // Android's UNIXProcess has no Process.pid()
            zp.setAccessible(true);
            int pid = outerPid(zp.getInt(z.process), s.innerPid);
            D.log("system zygote: " + nice + " uid " + uid + " seq " + seq + " forked as pid " + s.innerPid + ", here " + pid);
            return pid;
        } catch (Throwable e) {
            D.log("system zygote: start " + args + ": " + android.util.Log.getStackTraceString(e));
            return -1;
        }
    }

    /** the process below the zygote's sandbox (pid zygote, this namespace) whose pid in its innermost namespace is inner, or -1 */
    private static int outerPid(long zygote, int inner) throws java.io.IOException {
        for (java.io.File d : new java.io.File("/proc").listFiles()) {
            if (!d.getName().matches("[0-9]+")) continue;
            String ns = null; long ppid = -1;
            try {
                for (String l : java.nio.file.Files.readAllLines(new java.io.File(d, "status").toPath())) {
                    if (l.startsWith("NSpid:")) ns = l.substring(6).trim();
                    else if (l.startsWith("PPid:")) ppid = Long.parseLong(l.substring(5).trim());
                }
            } catch (java.io.IOException e) { continue; }   // ended meanwhile
            String[] n = ns == null ? new String[0] : ns.split("\\s+");   // "NSpid:<tab>267<tab>8": outermost first
            if (n.length < 2 || !n[n.length - 1].equals(String.valueOf(inner))) continue;
            for (long p = ppid; p > 1; p = parent(p)) if (p == zygote) return Integer.parseInt(d.getName());
        }
        return -1;
    }

    private static long parent(long pid) {
        try {
            for (String l : java.nio.file.Files.readAllLines(java.nio.file.Paths.get("/proc/" + pid + "/status")))
                if (l.startsWith("PPid:")) return Long.parseLong(l.substring(5).trim());
        } catch (java.io.IOException e) { }
        return -1;
    }

    /** one connection of ProcessList's LmkdConnection: packets of big-endian ints, the first the command (ProcessList.LMK_*);
     *  LMK_GETKILLCNT (4) and LMK_UPDATE_PROPS (7) expect a reply of the same command (count 0, result 0: success), the
     *  others none */
    private static void lmkdConnection(java.io.FileDescriptor c) {
        byte[] b = new byte[4096];
        try {
            for (int n; (n = android.system.Os.read(c, b, 0, b.length)) >= 4; ) {
                int cmd = java.nio.ByteBuffer.wrap(b, 0, n).getInt(0);
                if (cmd == 4 || cmd == 7) android.system.Os.write(c, java.nio.ByteBuffer.allocate(8).putInt(cmd).putInt(0).array(), 0, 8);
            }
        } catch (android.system.ErrnoException | java.io.InterruptedIOException e) { D.log("system lmkd: connection: " + e); }
        finally { try { android.system.Os.close(c); } catch (android.system.ErrnoException e) { } }
    }
}
