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
 * <li>the WebView zygote (WebViewZygote: ZygoteProcess.startChildZygote, a child zygote with its own socket in the abstract
 * namespace, uids of the isolated range): AOSP forks the WebView's renderers (isolated services of the provider that run
 * for the calling app: BIND_EXTERNAL_SERVICE) from it; here the app's own zygote forks them as the app's isolated processes,
 * in the app's sandbox under Landlock (AHL draft 7.2 §3, §6: ahl.Zygote, jni/zygote.c), with the provider's code. The
 * child zygote has no process of its own: its pid is that of a placeholder process the system may end (WebViewZygote
 * kills it when the provider changes), which closes its socket.</li>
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
                daemon("zygote-connection", () -> zygoteConnection(c, null));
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

    /** one connection of ZygoteProcess: commands "argc\nargs..." (ZygoteConnection/ZygoteArguments); child: of a child
     *  zygote (null: of /dev/socket/zygote) */
    private static void zygoteConnection(android.net.LocalSocket c, Child child) {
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
                } else if (child != null && args.contains("--preload-app")) {
                    // the app the child zygote forks for (WebViewZygote: the provider), its ApplicationInfo as a parcel in base64
                    byte[] b = java.util.Base64.getDecoder().decode(args.get(args.indexOf("--preload-app") + 1));
                    android.os.Parcel pa = android.os.Parcel.obtain();
                    pa.unmarshall(b, 0, b.length); pa.setDataPosition(0);
                    child.app = android.content.pm.ApplicationInfo.CREATOR.createFromParcel(pa);
                    pa.recycle();
                    D.log("system zygote: child zygote " + child.name + " for " + child.app.packageName);
                    o.writeInt(0);   // preloaded
                } else if (args.stream().anyMatch(x -> x.startsWith("--setuid="))) {
                    o.writeInt(child != null ? startIsolated(args, child) : args.contains("--start-child-zygote") ? startChild(args) : start(args));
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

    /** the value of the argument --NAME= (ZygoteArguments), or null */
    private static String arg(List<String> args, String name) {
        for (String a : args) if (a.startsWith("--" + name + "=")) return a.substring(name.length() + 3);
        return null;
    }
    private static long seq(List<String> args) {
        for (String a : args) if (a.startsWith("seq=")) return Long.parseLong(a.substring(4));
        return -1;
    }

    private static int start(List<String> args) {
        try {
            int uid = Integer.parseInt(arg(args, "setuid"));
            String nice = arg(args, "nice-name"), pkg = arg(args, "package-name");
            if (pkg == null) pkg = nice;
            Am.Start s = new Am.Start();
            s.seq = seq(args); s.uid = uid; s.proc = nice; s.t0 = System.nanoTime();
            if ((s.pkg = app(pkg, uid, nice)) == null) {
                // the WebView provider's relro file creator (WebViewLibraryLoader.createRelroFile: an isolated process of
                // the system): today's app processes (host ART) load the provider without a relro file. As its crash
                // handler does ("Proceeding without"), the update service is told it finished; else every app's
                // WebViewFactory waits 1 s for it (WebViewUpdateServiceImpl2.waitForAndGetProvider)
                if (nice != null && nice.startsWith("WebViewLoader-")) daemon("relro-refused", () -> {
                    try {
                        android.webkit.IWebViewUpdateService.Stub.asInterface(android.os.ServiceManager.getService("webviewupdate")).notifyRelroCreationCompleted();
                        D.log("system zygote: " + nice + " not started, the WebView provider loads without a relro file");
                    } catch (android.os.RemoteException e) { D.log("system zygote: " + nice + ": " + e); }
                });
                return -1;
            }
            Zygote.Z z = zygote(s.pkg);
            Zygote.forkNow(z, s, pkg);
            int pid = outerPid(z, s.innerPid);
            D.log("system zygote: " + nice + " uid " + uid + " seq " + s.seq + " forked as pid " + s.innerPid + ", here " + pid);
            return pid;
        } catch (Throwable e) {
            D.log("system zygote: start " + args + ": " + android.util.Log.getStackTraceString(e));
            return -1;
        }
    }

    /** the app pkg as the unchanged PackageManagerService installed it, for a process of uid, or null (no app of its own).
     *  Of the system's apps only the WebView provider: its own process (the provider's services, e.g. the variations seed
     *  server every WebView asks) has to start, else ActivityManagerService stops the provider's package and with it
     *  every app that uses it ("stop com.android.webview due to start failure"); its code is on its partition, which
     *  every app sees (box.sh zygote AHL_WV_APP, AHL_APP_CODE=system) */
    private static Pm.Pkg app(String pkg, int uid, String nice) throws Exception {
        android.content.pm.ApplicationInfo ai = SystemServices.ctx.getPackageManager().getApplicationInfo(pkg, 0);
        boolean installed = ai.sourceDir != null && ai.sourceDir.startsWith("/data/app/");
        String wv = installed ? null : webViewProvider();
        if (!installed && (wv == null || !wv.startsWith(pkg + " "))) {
            D.log("system zygote: start of " + nice + " (uid " + uid + ") refused: no app of its own (" + ai.sourceDir + ")");
            return null;
        }
        String code = new java.io.File(ai.sourceDir).getParent();   // /data/app/~~X/PKG-Y, the provider's /product/app/webview
        Pm.Pkg k = new Pm.Pkg();
        k.name = pkg; k.uid = ai.uid;
        k.p = new android.content.pm.PackageParser().parsePackage(new java.io.File(code), 0);
        k.p.applicationInfo.uid = ai.uid;
        for (String p : k.p.requestedPermissions)
            if (SystemServices.ctx.getPackageManager().checkPermission(p, pkg) == android.content.pm.PackageManager.PERMISSION_GRANTED) k.granted.add(p);
        System.setProperty("ahl.app.code." + pkg, installed ? code.substring("/data/app/".length()) : "system");
        return k;
    }

    /** the app's zygote, started if it is not running yet. It dies with the thread that started it (its sandbox's
     *  parent-death signal, Zygote.start): one that lives as long as the broker, not a connection's */
    private static Zygote.Z zygote(Pm.Pkg k) throws Exception {
        Zygote.Z z = LAUNCHER.submit(() -> Zygote.of(k)).get();
        for (int i = 0; i < 200 && z.fd < 0 && z.process.isAlive(); i++) Thread.sleep(100);
        return z;
    }

    /** a child zygote (ZygoteProcess.startChildZygote): its socket and the app it was preloaded with */
    private static final class Child {
        String name;
        volatile android.content.pm.ApplicationInfo app;
    }

    /** --start-child-zygote: the child zygote's socket (--zygote-socket=, abstract namespace) served here; the pid of its
     *  placeholder process, or -1 */
    private static int startChild(List<String> args) {
        try {
            Child child = new Child();
            child.name = arg(args, "zygote-socket");
            android.net.LocalServerSocket srv = new android.net.LocalServerSocket(child.name);
            Process holder = new ProcessBuilder("/system/bin/sleep", "2147483647").redirectErrorStream(true)
                    .redirectOutput(new java.io.File("/dev/null")).start();
            daemon("zygote-child", () -> {
                for (;;) try {
                    android.net.LocalSocket c = srv.accept();
                    daemon("zygote-child-connection", () -> zygoteConnection(c, child));
                } catch (java.io.IOException e) { return; }   // closed: the placeholder ended
            });
            daemon("zygote-child-holder", () -> {
                for (;;) try { holder.waitFor(); break; } catch (InterruptedException e) { }
                D.log("system zygote: child zygote " + child.name + " ended");
                try { srv.close(); } catch (java.io.IOException e) { }
            });
            int pid = pid(holder);
            D.log("system zygote: child zygote " + child.name + " (" + arg(args, "nice-name") + ", uid " + arg(args, "setuid") + ") served here, placeholder pid " + pid);
            return pid;
        } catch (Throwable e) {
            D.log("system zygote: child zygote " + args + ": " + android.util.Log.getStackTraceString(e));
            return -1;
        }
    }

    /** a process the child zygote forks (WebViewZygote: a renderer, an isolated service of the provider that runs for the
     *  calling app, --package-name): an isolated process of that app, forked by the app's own zygote with the code of the
     *  child zygote's app */
    private static int startIsolated(List<String> args, Child child) {
        try {
            int uid = Integer.parseInt(arg(args, "setuid"));
            String nice = arg(args, "nice-name"), pkg = arg(args, "package-name");
            if (child.app == null) throw new IllegalStateException("child zygote " + child.name + " not preloaded");
            if (!android.os.Process.isIsolated(uid)) throw new IllegalArgumentException("uid " + uid + " is not isolated");
            Am.Start s = new Am.Start();
            s.seq = seq(args); s.uid = uid; s.proc = nice; s.t0 = System.nanoTime();
            s.codePkg = child.app.packageName;
            if ((s.pkg = app(pkg, uid, nice)) == null) return -1;
            Zygote.Z z = zygote(s.pkg);
            Zygote.forkNow(z, s, pkg);
            int pid = outerPid(z, s.innerPid);
            D.log("system zygote: " + nice + " isolated uid " + uid + " of " + pkg + " (code " + s.codePkg + ") seq " + s.seq + " forked as pid " + s.innerPid + ", here " + pid);
            return pid;
        } catch (Throwable e) {
            D.log("system zygote: isolated start " + args + ": " + android.util.Log.getStackTraceString(e));
            return -1;
        }
    }

    /**
     * The WebView provider of WebViewUpdateService as today's app process (host ART) loads it: "NAME CODEDIR LIBDIR", or
     * null without one. The provider's libraries are stored in its APK (extractNativeLibs=false), from where only bionic's
     * own linker maps them; the app process' linkers need them as files, as AHL extracts them for any app (Pm:
     * NativeLibraryHelper's ABI choice): lib/ABI/*.so of the APK into /data/app-lib/NAME/ISA, once for each APK.
     * box.sh zygote shows the code directory at its path and these files as its native library directory (LIBDIR).
     */
    static synchronized String webViewProvider() {
        try {
            android.content.pm.PackageInfo pi = android.webkit.IWebViewUpdateService.Stub.asInterface(
                    android.os.ServiceManager.getService("webviewupdate")).getCurrentWebViewPackage();
            if (pi == null || pi.applicationInfo == null || pi.applicationInfo.sourceDir == null) return null;
            android.content.pm.ApplicationInfo ai = pi.applicationInfo;
            String abi = ai.primaryCpuAbi != null ? ai.primaryCpuAbi : android.os.Build.SUPPORTED_64_BIT_ABIS[0];
            String isa = (String) Class.forName("dalvik.system.VMRuntime").getMethod("getInstructionSet", String.class).invoke(null, abi);
            java.io.File d = new java.io.File("/data/app-lib/" + pi.packageName + "/" + isa);
            java.io.File apk = new java.io.File(ai.sourceDir);
            int copied = 0;
            try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(apk)) {
                for (java.util.Enumeration<? extends java.util.zip.ZipEntry> e = z.entries(); e.hasMoreElements(); ) {
                    java.util.zip.ZipEntry en = e.nextElement();
                    String[] n = en.getName().split("/");
                    if (n.length != 3 || !n[0].equals("lib") || !n[1].equals(abi) || !n[2].endsWith(".so") || en.isDirectory()) continue;
                    java.io.File o = new java.io.File(d, n[2]);
                    if (o.length() == en.getSize() && o.lastModified() >= apk.lastModified()) continue;
                    d.mkdirs();
                    try (java.io.InputStream in = z.getInputStream(en)) {
                        java.nio.file.Files.copy(in, o.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    copied++;
                }
            }
            if (copied > 0) D.log("system zygote: WebView provider " + pi.packageName + " " + pi.versionName + ": " + copied + " libraries of " + abi + " -> " + d);
            return pi.packageName + " " + apk.getParent() + " " + ai.nativeLibraryDir;
        } catch (Throwable e) {
            D.log("system zygote: WebView provider: " + android.util.Log.getStackTraceString(e));
            return null;
        }
    }

    /** the pid of a process this process started (Android's UNIXProcess has no Process.pid()) */
    private static int pid(Process p) throws ReflectiveOperationException {
        java.lang.reflect.Field f = p.getClass().getDeclaredField("pid");
        f.setAccessible(true);
        return f.getInt(p);
    }

    /** the zygote reports the pid in the app's own pid namespace; AMS needs the one Binder.getCallingPid gives here */
    private static int outerPid(Zygote.Z z, int inner) throws Exception { return outerPid(pid(z.process), inner); }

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
