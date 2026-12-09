package ahl;

import java.util.ArrayList;
import java.util.List;

/**
 * The sockets AOSP's ActivityManagerService talks to on a device, served by the device-ART broker (AHL draft 7.1 §4):
 * <ul>
 * <li>/dev/socket/zygote (ZygoteProcess' protocol): the ABI list, boot completed and the other settings answered; a process
 * start of an app is handed on to the app's own zygote: AOSP's, unchanged, in the device ART, in the app's sandbox (AppZygote,
 * box.sh appzygote, AHL draft 7.2 §3), with the package as the unchanged PackageManagerService installed it; the answer is
 * the pid as this process sees it. The packages of the system's partitions (the WebView provider's own process, AOSP's
 * PackageInstaller and PermissionController with their dialogs, the starter app ...) start as on a device from one
 * zygote: AOSP's, in one sandbox they share (AppZygote.system), each process under the uid ActivityManagerService
 * names, with the broker socket of that uid.</li>
 * <li>the WebView zygote (WebViewZygote: ZygoteProcess.startChildZygote, a child zygote with its own socket, a filesystem
 * socket of the world here (aosp/patches frameworks-base-0017, startChild),
 * uids of the isolated range): AOSP forks the WebView's renderers from it (isolated services of the provider
 * that run for the calling app: BIND_EXTERNAL_SERVICE, --package-name). A renderer belongs into the calling app's sandbox
 * (AHL draft 7.2 §3, §6), and one child zygote serves every app; so the child zygote is served here, without a process of
 * its own (its pid is that of a placeholder the system may end: WebViewZygote kills it when the provider changes, which
 * closes its socket), and each renderer start is handed on to the calling app's zygote (AOSP's, as above): an isolated
 * process of that app, with a broker socket of its isolated uid and under Landlock (libahl_d_appzygote).</li>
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
                    o.writeInt(child != null ? start(args, child) : args.contains("--start-child-zygote") ? startChild(args) : start(args, null));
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

    /** a process of an app (child null), or a renderer of the child zygote child: an isolated process of the calling app */
    private static int start(List<String> args, Child child) {
        try {
            int uid = -1; long seq = -1; String nice = null, pkg = null; boolean inet = false;
            for (String a : args) {
                if (a.startsWith("--setuid=")) uid = Integer.parseInt(a.substring(9));
                else if (a.startsWith("--setgroups=")) inet = java.util.Arrays.asList(a.substring(12).split(",")).contains("3003");   // AID_INET: INTERNET
                else if (a.startsWith("--nice-name=")) nice = a.substring(12);
                else if (a.startsWith("--package-name=")) pkg = a.substring(15);
                else if (a.startsWith("seq=")) seq = Long.parseLong(a.substring(4));
            }
            if (pkg == null) pkg = nice;
            if (child != null) {
                if (child.app == null) throw new IllegalStateException("child zygote " + child.name + " not preloaded");
                if (!android.os.Process.isIsolated(uid)) throw new IllegalArgumentException("uid " + uid + " is not isolated");
            }
            android.content.pm.ApplicationInfo ai = SystemServices.ctx.getPackageManager().getApplicationInfo(pkg, 0);
            boolean installed = ai.sourceDir != null && ai.sourceDir.startsWith("/data/app/");
            // A package of the system's partitions (/system, /product, an APEX: the starter app, the WebView provider,
            // AOSP's PackageInstaller and PermissionController ...) starts from the zygote all of them share, in their
            // one sandbox (AppZygote.system); an installed app from its own. Not started: the WebView provider's relro
            // file creator (relroRefused).
            if (nice != null && nice.startsWith("WebViewLoader-")) {
                relroRefused(nice);
                D.log("system zygote: start of " + nice + " (uid " + uid + ") refused: no relro file here");
                return -1;
            }
            // the code as PackageManagerService installed it (/data/app/~~X/PKG-Y), or none of the app's own: the provider's
            // is on its partition, which every app's sandbox shows (box.sh appzygote)
            String code = installed ? new java.io.File(ai.sourceDir).getParent().substring("/data/app/".length()) : null;
            final String p = pkg; final int u = ai.uid; final boolean n = inet || child != null && appInet(pkg);
            // the app's zygote dies with the thread that started it (its sandbox's parent-death signal): one that lives as
            // long as the broker, not this connection's
            // a privileged or platform-signed app reads what a session staged by its path (AOSP's PackageInstaller:
            // SessionInfo.getResolvedBaseApkPath; on a device SELinux gives priv_app and platform_app the staging
            // directories, apk_tmp_file, and seInfo names those domains): its sandbox shows /data/app read only
            final boolean staged = ai.seInfo != null && (ai.seInfo.startsWith("platform") || ai.seInfo.contains(":privapp"));
            AppZygote z = LAUNCHER.submit(() -> installed ? AppZygote.of(p, u, code, n, staged) : AppZygote.system()).get();
            // an isolated process' way to the broker, a socket of its isolated uid: a renderer of the WebView zygote, and an
            // isolated service of the app itself (android:isolatedProcess, started through the zygote's main socket); the
            // broker knows it by the socket as that uid, as a device knows it by its uid (libahl_d_appzygote isolate())
            if (android.os.Process.isIsolated(uid)) Broker.serveAt(z.isolated + "/" + uid, uid, z.sandbox);
            else if (z.uids != null) z.serve(uid);   // the shared sandbox: the socket of this process' uid
            // the request as ActivityManagerService made it, without what the app's sandbox does instead: the shared storage
            // (MountEmulatedStorage bind-mounts /mnt/user/N; box.sh gives the app its storage view)
            List<String> fwd = new ArrayList<>();
            for (String a : args) if (!a.startsWith("--mount-external-")) fwd.add(a);
            int inner = z.fork(fwd);
            if (inner <= 0) { D.log("system zygote: " + nice + " uid " + uid + " seq " + seq + ": the app's zygote answered " + inner); return -1; }
            // the zygote reports the pid in the app's own pid namespace; AMS needs the one Binder.getCallingPid gives here
            int pid = outerPid(z.pid, inner);
            if (z.uids != null) Rpc.forked(pid, uid);   // the shared sandbox: whose socket this process may open
            if (child == null) z.forked.put(inner, pid);   // for its exit status (reportExits)
            AppLogs.forked(pid, pkg);
            D.log("system zygote: " + nice + (child != null ? " isolated uid " + uid + " of " + pkg + " (code " + child.app.packageName + ")" : " uid " + uid)
                    + " seq " + seq + " forked by AOSP's zygote as pid " + inner + ", here " + pid);
            return pid;
        } catch (Throwable e) {
            D.log("system zygote: start " + args + ": " + android.util.Log.getStackTraceString(e));
            return -1;
        }
    }

    private static boolean appInet(String pkg) {
        return SystemServices.ctx.getPackageManager().checkPermission(android.Manifest.permission.INTERNET, pkg) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /**
     * The WebView provider's relro file creator (WebViewLibraryLoader.createRelroFile: an isolated process of the system,
     * uid 1037) is not started. A relro file shares the provider's relocated pages between processes that load the library
     * at the address one zygote reserved for it (WebViewFactory.prepareWebViewInZygote); here every app has a zygote of its
     * own, each reserving at another address, so no app's pages would match the file. As the creator's crash handler does
     * ("Proceeding without"), the update service is told it finished; else every app's WebViewFactory waits 1 s for it
     * (WebViewUpdateServiceImpl2.waitForAndGetProvider). Apps then load the library without it, as AOSP does when the file
     * is missing (WebViewLibraryLoader.loadNativeLibrary).
     */
    private static void relroRefused(String nice) {
        daemon("relro-refused", () -> {
            try {
                android.webkit.IWebViewUpdateService.Stub.asInterface(android.os.ServiceManager.getService("webviewupdate")).notifyRelroCreationCompleted();
                D.log("system zygote: " + nice + " not started, the WebView provider loads without a relro file");
            } catch (android.os.RemoteException e) { D.log("system zygote: " + nice + ": " + e); }
        });
    }

    /** the package of the WebView provider WebViewUpdateService names, or null */
    private static String webViewProvider() {
        try {
            android.content.pm.PackageInfo pi = android.webkit.IWebViewUpdateService.Stub.asInterface(
                    android.os.ServiceManager.getService("webviewupdate")).getCurrentWebViewPackage();
            return pi == null ? null : pi.packageName;
        } catch (Throwable e) {
            D.log("system zygote: WebView provider: " + e);
            return null;
        }
    }

    private static final String CHILD_DIR = "/dev/socket/zygote_child/";

    /** a child zygote (ZygoteProcess.startChildZygote): its socket and the app it was preloaded with */
    private static final class Child {
        String name;
        volatile android.content.pm.ApplicationInfo app;
    }

    /** --start-child-zygote: the child zygote's socket, served here at the path ZygoteProcess names and connects to
     *  (--zygote-socket=/dev/socket/zygote_child/UUID, aosp/patches frameworks-base-0017): a filesystem socket in the
     *  world's socket directory, which no app's sandbox has. AOSP's abstract name would be in the host's network namespace
     *  here, open to every process in it (apps with INTERNET too); any other name is refused. The pid of its placeholder
     *  process, or -1 */
    private static int startChild(List<String> args) {
        try {
            Child child = new Child();
            for (String a : args) if (a.startsWith("--zygote-socket=")) child.name = a.substring(16);
            if (child.name == null || !child.name.matches(CHILD_DIR + "[0-9a-f-]{36}"))
                throw new IllegalArgumentException("child zygote socket " + child.name + ": not " + CHILD_DIR + "UUID");
            java.io.File path = new java.io.File(child.name);
            path.getParentFile().mkdirs(); path.delete();
            android.net.LocalSocket l = new android.net.LocalSocket();
            l.bind(new android.net.LocalSocketAddress(path.getPath(), android.net.LocalSocketAddress.Namespace.FILESYSTEM));
            android.net.LocalServerSocket srv = new android.net.LocalServerSocket(l.getFileDescriptor());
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
                path.delete();
            });
            int pid = pid(holder);
            D.log("system zygote: child zygote " + child.name + " served here, placeholder pid " + pid);
            return pid;
        } catch (Throwable e) {
            D.log("system zygote: child zygote " + args + ": " + android.util.Log.getStackTraceString(e));
            return -1;
        }
    }

    /** the pid of a process this process started (Android's UNIXProcess has no Process.pid()) */
    private static int pid(Process p) throws ReflectiveOperationException {
        java.lang.reflect.Field f = p.getClass().getDeclaredField("pid");
        f.setAccessible(true);
        return f.getInt(p);
    }

    /** The zygote of one app: AOSP's, in the device ART, in the app's sandbox (box.sh appzygote), one per app uid, started
     *  with the app's first process; it and the app's processes end with the broker. */
    static final class AppZygote {
        private static final java.util.Map<Integer, AppZygote> BY_UID = new java.util.HashMap<>();
        Process process;
        long pid;          // the process all of the app's descend from: its sandbox (bwrap), in a Flatpak the zygote itself
        String socket;     // its /dev/socket/zygote, seen from here
        android.os.ParcelFileDescriptor dev;   // in a Flatpak: its /dev/socket, open (socket is below it)
        String isolated;   // the broker sockets of its isolated processes, one per uid (box.sh appzygote: /dev/socket/isolated)
        int sandbox;       // the number of its sandbox for Rpc.serve: the app's uid, SYSTEM for the shared one
        String uids;       // the shared sandbox: the broker sockets of its uids, one per uid (/dev/socket/uid), else null
        private final java.util.Set<Integer> served = new java.util.HashSet<>();   // the uids with a socket in uids
        String sdk;        // the Android version its app sees (AppConfig "sdk"), null: the system's
        String code;       // the app's code directory below /data/app its sandbox shows, null: none
        final java.util.Map<Integer, Integer> forked = new java.util.concurrent.ConcurrentHashMap<>();   // pid there -> pid here
        android.net.LocalSocket exits;   // the zygote's reports of its children's ends (reportExits)

        /** inet: the app's processes are in init's group inet (ActivityManagerService's --setgroups has AID_INET for an app
         *  with INTERNET): the network in its sandbox (box.sh appzygote); staged: it shows /data/app read only */
        static synchronized AppZygote of(String pkg, int uid, String code, boolean inet, boolean staged) throws Exception {
            AppZygote z = BY_UID.get(uid);
            // the Android version is the zygote's (Build.VERSION, preloaded there): another one needs another zygote
            // and it shows the code it was started with: an update's is at another place
            if (z != null && z.process.isAlive() && java.util.Objects.equals(z.sdk, AppConfig.get(pkg, "sdk"))
                    && java.util.Objects.equals(z.code, code)) return z;
            removals();
            if (z != null && z.process.isAlive()) { z.process.destroyForcibly(); z.process.waitFor(); new java.io.File(z.socket).delete(); }
            if (z != null && z.exits != null) try { z.exits.close(); } catch (java.io.IOException e) { }
            z = new AppZygote();
            z.sdk = AppConfig.sdk(pkg);
            z.code = code;
            z.sandbox = uid;
            Broker.serveUid(uid);   // the app's way to the broker: its service manager
            z.launch(pkg, uid, code, inet, staged, null);
            D.log("system zygote: AOSP's zygote of " + pkg + " uid " + uid + ": its socket " + z.ready + " ms after its start");
            BY_UID.put(uid, z);
            return z;
        }

        private static boolean removals;

        /** A removed package's zygote ends with it, when no package of its uid is left: ActivityManagerService ends the
         *  app's processes, as on a device, where nothing else of the app is left then; here its zygote and sandbox would be. */
        private static void removals() {
            if (removals) return;
            removals = true;
            android.content.IntentFilter f = new android.content.IntentFilter(android.content.Intent.ACTION_PACKAGE_REMOVED);
            f.addDataScheme("package");
            SystemServices.ctx.registerReceiverAsUser(new android.content.BroadcastReceiver() {
                @Override public void onReceive(android.content.Context c, android.content.Intent i) {
                    int uid = i.getIntExtra(android.content.Intent.EXTRA_UID, -1);
                    if (i.getBooleanExtra(android.content.Intent.EXTRA_REPLACING, false) || uid < 0) return;
                    if (c.getPackageManager().getPackagesForUid(uid) != null) return;
                    LAUNCHER.execute(() -> end(uid));
                }
            }, android.os.UserHandle.ALL, f, null, null);
        }

        private static synchronized void end(int uid) {
            AppZygote z = BY_UID.remove(uid);
            if (z == null) return;
            z.process.destroyForcibly();
            if (z.exits != null) try { z.exits.close(); } catch (java.io.IOException e) { }
            Broker.stopUid(uid);
            D.log("system zygote: AOSP's zygote of uid " + uid + " ended: its package was removed");
        }

        /** The number of the shared sandbox (Rpc.serve) and its key: no app's uid. */
        private static final int SYSTEM = 1;
        /** The name of the shared sandbox' directory below AHL_APPS and of its log: no package's (a package name has a dot). */
        private static final String SYSTEM_NAME = "sys";

        /**
         * The zygote of the packages of the system's partitions, as on a device one for all of them, in one sandbox
         * (box.sh appzygote with AHL_APP_SHARED): every package's data directory of user 0, the network (as the processes
         * of init's group inet), /data/app read only (as SELinux gives it to priv_app and platform_app). Each process has
         * the uid ActivityManagerService asked for (libahl_d_appzygote reports it) and reaches the broker at the socket of
         * that uid (serve), which the broker gives to no process forked for another uid (Rpc.checked, Rpc.forked).
         * NAMED DEVIATION: the packages in it share one mount, pid and network namespace and one uid of the kernel; what
         * keeps their files and processes apart on a device (uid, SELinux domain) does not here.
         */
        static synchronized AppZygote system() throws Exception {
            AppZygote z = BY_UID.get(SYSTEM);
            if (z != null && z.process.isAlive()) return z;
            if (z != null && z.exits != null) try { z.exits.close(); } catch (java.io.IOException e) { }
            z = new AppZygote();
            z.sandbox = SYSTEM;
            z.uids = Broker.sockDir + "/" + SYSTEM_NAME + ".uid";
            Rpc.checked(SYSTEM);
            new java.io.File(z.uids).mkdirs();
            // the packages whose data the sandbox shows: those with their code on the system's partitions
            java.io.File list = new java.io.File(Broker.sockDir, SYSTEM_NAME + ".packages");
            StringBuilder names = new StringBuilder();
            for (android.content.pm.ApplicationInfo ai : SystemServices.ctx.getPackageManager().getInstalledApplications(
                    android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS | android.content.pm.PackageManager.MATCH_UNINSTALLED_PACKAGES))
                if (ai.sourceDir != null && !ai.sourceDir.startsWith("/data/app/")) names.append(ai.packageName).append('\n');
            java.nio.file.Files.write(list.toPath(), names.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            z.launch(SYSTEM_NAME, SYSTEM, null, true, true, list.getPath());
            D.log("system zygote: AOSP's zygote of the system's packages: its socket " + z.ready + " ms after its start");
            BY_UID.put(SYSTEM, z);
            return z;
        }

        /** the shared sandbox: the broker socket of a uid in it, listening when this returns */
        synchronized void serve(int uid) throws java.io.IOException {
            if (served.add(uid)) Broker.serveAt(uids + "/" + uid, uid, sandbox);
        }

        private long ready;   // ms from the start of its sandbox to its socket

        /** starts the sandbox with the zygote (box.sh appzygote NAME UID SOCK) and waits for its socket; shared: the list
         *  of the shared sandbox' packages (a file), null for an app's own sandbox */
        private void launch(String pkg, int uid, String code, boolean inet, boolean staged, String shared) throws Exception {
            if (!SessionEnd.mayStart()) throw new java.io.IOException("the session ends: no sandbox for " + pkg);
            AppZygote z = this;
            reportExits(pkg, z);
            z.isolated = Broker.sockDir + "/" + (shared != null ? pkg : String.valueOf(uid)) + ".iso";
            new java.io.File(z.isolated).mkdirs();
            ProcessBuilder pb = new ProcessBuilder("/bin/bash", System.getenv("AHL_B") + "/box.sh", "appzygote", pkg, String.valueOf(uid),
                    shared != null ? z.uids : Broker.sockDir + "/" + uid + ".sock");
            if (code != null) pb.environment().put("AHL_APP_CODE", code); else pb.environment().remove("AHL_APP_CODE");
            if (inet) pb.environment().put("AHL_APP_NET", "1"); else pb.environment().remove("AHL_APP_NET");
            if (staged) pb.environment().put("AHL_APP_STAGED", "1"); else pb.environment().remove("AHL_APP_STAGED");
            if (shared != null) pb.environment().put("AHL_APP_SHARED", shared); else pb.environment().remove("AHL_APP_SHARED");
            if (z.sdk != null) { pb.environment().put("AHL_SDK", z.sdk); pb.environment().put("AHL_RELEASE", AppConfig.release(Integer.parseInt(z.sdk))); }
            else { pb.environment().remove("AHL_SDK"); pb.environment().remove("AHL_RELEASE"); }
            pb.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(D.logFile(pkg)));
            long t0 = System.nanoTime();
            z.process = pb.start();
            z.pid = pid(z.process);
            for (int i = 0; i < 300 && z.socket == null && z.process.isAlive(); i++) {
                if (D.FP) {   // its /dev/socket is SOCK.dev (box.sh appzygote), held open: a short socket path (108 bytes)
                    java.io.File dev = new java.io.File(Broker.sockDir + "/" + (shared != null ? pkg : String.valueOf(uid)) + ".dev");
                    android.os.ParcelFileDescriptor dir = dev.isDirectory() ? android.os.ParcelFileDescriptor.open(dev, android.os.ParcelFileDescriptor.MODE_READ_ONLY) : null;
                    String s = dir == null ? null : "/proc/self/fd/" + dir.getFd() + "/zygote";
                    long zp = s != null && new java.io.File(s).exists() ? listener(s) : -1;   // the zygote's pid from its socket
                    if (zp > 0) { z.socket = s; z.pid = zp; z.dev = dir; continue; }
                    if (dir != null) dir.close();
                    Thread.sleep(50);
                    continue;
                }
                long zp = descendant(z.pid, "zygote64");
                String s = "/proc/" + zp + "/root/dev/socket/zygote";
                if (zp > 0 && new java.io.File(s).exists()) z.socket = s; else Thread.sleep(50);
            }
            if (z.socket == null) {
                z.process.destroyForcibly();
                throw new java.io.IOException("AOSP's zygote of " + pkg + " did not start (" + (z.process.isAlive() ? "no socket in 15 s" : "it ended") + ")");
            }
            z.ready = D.ms(t0);
        }

        /** AOSP's zygote reports each child's end (pid, uid, wait status) to system_server's socket
         *  /data/system/unsolzygotesocket (com_android_internal_os_Zygote.cpp sendSigChildStatus), from which
         *  ActivityManagerService records ApplicationExitInfo. In the app's sandbox that path is a socket of the broker
         *  (the app's /data: AHL_APPS/PKG/root); the report goes on to system_server's socket with the pid AMS knows. The
         *  sandbox has its own pid namespace: a pid not forked for AMS by this zygote is dropped. */
        private static void reportExits(String pkg, AppZygote z) {
            java.io.File dir = new java.io.File(System.getenv("AHL_APPS"), pkg + "/root/system");
            android.net.LocalSocket s = new android.net.LocalSocket(android.net.LocalSocket.SOCKET_DGRAM);
            try (android.os.ParcelFileDescriptor d = (dir.mkdirs() || dir.isDirectory()) ? android.os.ParcelFileDescriptor.open(dir, android.os.ParcelFileDescriptor.MODE_READ_ONLY) : null) {
                if (d == null) throw new java.io.IOException(dir + ": no directory");
                String path = "/proc/self/fd/" + d.getFd() + "/unsolzygotesocket";   // a short path for the socket (108 bytes)
                new java.io.File(path).delete();
                s.bind(new android.net.LocalSocketAddress(path, android.net.LocalSocketAddress.Namespace.FILESYSTEM));
            } catch (java.io.IOException e) { D.log("system zygote: ends of " + pkg + "'s processes not reported: " + e); return; }
            z.exits = s;
            Thread t = new Thread(() -> {
                byte[] b = new byte[16];   // UnsolicitedZygoteMessageSigChld: type, pid, uid, status (native ints)
                try (android.net.LocalSocket out = new android.net.LocalSocket(android.net.LocalSocket.SOCKET_DGRAM)) {
                    out.connect(new android.net.LocalSocketAddress("/data/system/unsolzygotesocket", android.net.LocalSocketAddress.Namespace.FILESYSTEM));
                    java.io.InputStream in = s.getInputStream();
                    for (;;) {
                        int n = in.read(b);
                        if (n < 0) return;
                        if (n != b.length) continue;
                        java.nio.ByteBuffer m = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.nativeOrder());
                        Integer here = z.forked.remove(m.getInt(4));
                        if (here == null) continue;
                        if (z.uids != null) Rpc.forked(here, -1);
                        m.putInt(4, here);
                        try { out.getOutputStream().write(b); }
                        catch (java.io.IOException e) { D.log("system zygote: end of pid " + here + " not reported: " + e); }
                    }
                } catch (java.io.IOException e) { /* its zygote was replaced, or no socket of system_server */ }
            }, "zygote ends " + pkg);
            t.setDaemon(true);
            t.start();
        }

        /** ZygoteProcess' request on a connection of its own: the pid in the app's pid namespace, or -1 */
        int fork(List<String> args) throws java.io.IOException {
            try (android.net.LocalSocket c = new android.net.LocalSocket(android.net.LocalSocket.SOCKET_STREAM)) {
                c.connect(new android.net.LocalSocketAddress(socket, android.net.LocalSocketAddress.Namespace.FILESYSTEM));
                StringBuilder m = new StringBuilder().append(args.size()).append('\n');
                for (String a : args) m.append(a).append('\n');
                c.getOutputStream().write(m.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                java.io.DataInputStream in = new java.io.DataInputStream(c.getInputStream());
                int pid = in.readInt();
                in.readBoolean();   // usingWrapper
                return pid;
            }
        }
    }

    /** the pid of the process listening on the socket at PATH (its credentials), or -1 if it does not accept yet; the
     *  connection ends without a request (ZygoteServer closes it) */
    private static long listener(String path) {
        try (android.net.LocalSocket c = new android.net.LocalSocket(android.net.LocalSocket.SOCKET_STREAM)) {
            c.connect(new android.net.LocalSocketAddress(path, android.net.LocalSocketAddress.Namespace.FILESYSTEM));
            return c.getPeerCredentials().getPid();
        } catch (java.io.IOException e) {
            return -1;
        }
    }

    /** a process below ANCESTOR whose command line starts with NAME, or -1 */
    private static long descendant(long ancestor, String name) {
        for (java.io.File d : new java.io.File("/proc").listFiles()) {
            if (!d.getName().matches("[0-9]+")) continue;
            try {
                byte[] b = java.nio.file.Files.readAllBytes(new java.io.File(d, "cmdline").toPath());
                if (!new String(b, java.nio.charset.StandardCharsets.UTF_8).startsWith(name)) continue;
            } catch (java.io.IOException e) { continue; }
            long me = Long.parseLong(d.getName());
            for (long p = parent(me); p > 1; p = parent(p)) if (p == ancestor) return me;
        }
        return -1;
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
