package ahl;

import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * `pm ...` / `cmd package ...` (PackageManagerShellCommand): the subcommands CTS uses, through the broker's package
 * installer and package manager with the shell's identity (INSTALL_PACKAGES, DELETE_PACKAGES), output as there. The
 * shell's files (/data/local/tmp) are read here in the broker's /data: the shell process hands no ShellCallback.
 */
final class PmShell extends ShellCmd {
    final Pm pm;
    PmShell(Pm pm) { this.pm = pm; }

    /** LocalIntentReceiver */
    static final class Receiver {
        final LinkedBlockingQueue<Intent> q = new LinkedBlockingQueue<>();
        final android.content.IIntentSender.Stub binder = new android.content.IIntentSender.Stub() {
            @Override public void send(int code, Intent intent, String resolvedType, android.os.IBinder allowlistToken,
                    android.content.IIntentReceiver finished, String requiredPermission, android.os.Bundle options) { q.offer(intent); }
        };
        IntentSender sender() { return new IntentSender((android.content.IIntentSender) binder); }
        Intent result() throws InterruptedException {
            Intent i = q.poll(10, TimeUnit.MINUTES);
            if (i == null) throw new IllegalStateException("no answer from the package installer");
            return i;
        }
    }

    @Override public int onCommand(String cmd) {
        if (cmd == null) return handleDefaultCommands(cmd);
        PrintWriter pw = getOutPrintWriter();
        try {
            switch (cmd) {
                case "install": case "install-streaming": return install(pw);
                case "uninstall": return uninstall(pw);
                case "list": return list(pw);
                // one desktop user: no device with several users (UserManager.getMaxSupportedUsers of such a device)
                case "get-max-users": pw.println("Maximum supported users: 1"); return 0;
                case "get-max-running-users": pw.println("Maximum supported running users: 1"); return 0;
                case "wait-for-handler": case "wait-for-background-handler": {
                    long t = 60000;
                    for (String o; (o = getNextOption()) != null; ) if (o.equals("--timeout")) t = Long.parseLong(getNextArgRequired()); else { pw.println("Error: Unknown option: " + o); return -1; }
                    if (t <= 0) { pw.println("Error: --timeout value must be positive: " + t); return -1; }
                    synchronized (Installs.INSTALL_LOCK) { }   // the package handler: installs run under this lock
                    pw.println("Success"); return 0;
                }
                case "set-home-activity": {
                    for (String o; (o = getNextOption()) != null; ) if (o.equals("--user")) user(o); else { pw.println("Error: Unknown option: " + o); return 1; }
                    String c = getNextArgRequired();
                    String pkg = c.indexOf('/') < 0 ? c : android.content.ComponentName.unflattenFromString(c) == null ? null : android.content.ComponentName.unflattenFromString(c).getPackageName();
                    if (pkg == null) { pw.println("Error: invalid component name"); return 1; }
                    java.util.concurrent.CompletableFuture<Boolean> done = new java.util.concurrent.CompletableFuture<>();
                    ((Roles) Broker.service("role")).addRoleHolderAsUser(android.app.role.RoleManager.ROLE_HOME, pkg, 0, 0,
                            new android.os.RemoteCallback(b -> done.complete(b != null)));
                    if (done.get(60, TimeUnit.SECONDS)) { pw.println("Success"); return 0; }
                    pw.println("Error: Failed to set default home."); return 1;
                }
                default: return unknown(cmd, "install install-streaming uninstall list wait-for-handler set-home-activity");
            }
        } catch (RuntimeException e) { throw e; } catch (Exception e) { pw.println("Failure [" + e.getClass().getName() + " - " + e.getMessage() + "]"); return -1; }
    }

    /** runInstall: options as there; the APKs named (or one from stdin with -S), one session, base + splits. */
    int install(PrintWriter pw) throws Exception {
        PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        boolean grant = false; long size = -1; String installer = null;
        for (String o; (o = getNextOption()) != null; ) {
            switch (o) {
                case "-r": case "--dont-kill": case "--restrict-permissions": case "--force-queryable": break;
                case "--bypass-low-target-sdk-block": p.installFlags |= PackageManager.INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK; break;
                case "-t": p.installFlags |= PackageManager.INSTALL_ALLOW_TEST; break;
                case "-d": p.installFlags |= PackageManager.INSTALL_REQUEST_DOWNGRADE; break;
                case "-g": grant = true; break;
                case "-i": installer = getNextArgRequired(); break;
                case "-p": p.mode = PackageInstaller.SessionParams.MODE_INHERIT_EXISTING; p.setAppPackageName(getNextArgRequired()); break;   // a split into the installed package
                case "-S": size = Long.parseLong(getNextArgRequired()); break;
                case "--user": user(o); break;
                case "--abi": p.abiOverride = getNextArgRequired(); break;
                default: getErrPrintWriter().println("Error: Unknown option: " + o); return 1;
            }
        }
        List<String> paths = new ArrayList<>();
        for (String a; (a = getNextArg()) != null; ) paths.add(a);
        if (paths.isEmpty() && size < 0) { getErrPrintWriter().println("Error: must either specify a package size or an APK file"); return 1; }
        if (installer != null) p.installerPackageName = installer;
        Installs in = pm.installs;
        int id = in.createSession(p, installer != null ? installer : "com.android.shell", null, 0);
        Receiver r = new Receiver();
        boolean committed = false;
        try {
            android.content.pm.IPackageInstallerSession s = in.openSession(id);
            if (paths.isEmpty()) write(s, "base.apk", new java.io.FileInputStream(getInFileDescriptor()), size);
            else for (int i = 0; i < paths.size(); i++) {
                // ShellCommand.openFileForSystem: a relative path is the shell's, whose working directory is / (adb shell, UiAutomation)
                java.io.File f = new java.io.File("/", paths.get(i));
                if (!f.isFile()) { getErrPrintWriter().println("Error: Can't open file: " + paths.get(i)); pw.println("Failure [INSTALL_FAILED_INVALID_APK: Can't open file]"); return 1; }
                try (java.io.FileInputStream fi = new java.io.FileInputStream(f)) { write(s, i == 0 ? "base.apk" : "split" + i + ".apk", fi, f.length()); }
            }
            s.commit(r.sender(), false);
            committed = true;
        } finally { if (!committed) try { in.abandonSession(id); } catch (RuntimeException e) { } }
        Intent res = r.result();
        int st = res.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (st != PackageInstaller.STATUS_SUCCESS) {
            int legacy = res.getIntExtra(PackageInstaller.EXTRA_LEGACY_STATUS, PackageManager.INSTALL_FAILED_INTERNAL_ERROR);
            pw.println("Failure [" + PackageManager.installStatusToString(legacy, res.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)) + "]");
            return 1;
        }
        // -g (INSTALL_GRANT_ALL_REQUESTED_PERMISSIONS): every runtime permission it asks for, granted by the shell
        String name = res.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME);
        Pm.Pkg k = name == null ? null : pm.byName.get(name);
        if (grant && k != null) for (String perm : k.p.requestedPermissions)
            if (RuntimePermissions.isRuntime(pm.permissionInfo(perm, 0))) Broker.rt.setGranted(name, perm, true, 0);
        pw.println("Success");
        return 0;
    }
    static void write(android.content.pm.IPackageInstallerSession s, String name, java.io.InputStream in, long size) throws Exception {
        // as PackageInstaller.Session.openWrite/fsync: the bridge has written all before the session is sealed
        try (android.os.FileBridge.FileBridgeOutputStream o = new android.os.FileBridge.FileBridgeOutputStream(s.openWrite(name, 0, size))) {
            in.transferTo(o);
            o.fsync();
        }
    }

    /** runUninstall: [-k] [--user USER] [--versionCode V] PACKAGE */
    int uninstall(PrintWriter pw) throws Exception {
        int flags = 0; long version = PackageManager.VERSION_CODE_HIGHEST;
        for (String o; (o = getNextOption()) != null; ) {
            switch (o) {
                case "-k": flags |= PackageManager.DELETE_KEEP_DATA; break;
                case "--user": user(o); break;
                case "--versionCode": version = Long.parseLong(getNextArgRequired()); break;
                default: getErrPrintWriter().println("Error: Unknown option: " + o); return 1;
            }
        }
        String pkg = getNextArg();
        if (pkg == null) { getErrPrintWriter().println("Error: package name not specified"); return 1; }
        Receiver r = new Receiver();
        pm.installs.uninstall(new android.content.pm.VersionedPackage(pkg, version), "com.android.shell", flags, r.sender(), 0);
        Intent res = r.result();
        if (res.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE) == PackageInstaller.STATUS_SUCCESS) { pw.println("Success"); return 0; }
        pw.println("Failure [" + res.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) + "]");
        return 1;
    }

    /** runList: `list packages [-3|-s] [-U] [--uid UID] [FILTER]` (package:NAME[ uid:UID]) */
    int list(PrintWriter pw) throws Exception {
        String what = getNextArg();
        if (!"packages".equals(what)) { getErrPrintWriter().println("Error: unknown list type '" + what + "' (here: packages)"); return -1; }
        boolean third = false, sys = false, uid = false; int only = -1;
        for (String o; (o = getNextOption()) != null; ) {
            switch (o) {
                case "-3": third = true; break;
                case "-s": sys = true; break;
                case "-U": uid = true; break;
                case "--uid": only = Integer.parseInt(getNextArgRequired()); break;
                case "--user": user(o); break;
                case "-a": case "-d": case "-e": case "-f": case "-i": case "-l": case "-u": case "--show-versioncode": case "--apex-only": break;
                default: getErrPrintWriter().println("Error: Unknown option: " + o); return -1;
            }
        }
        String filter = getNextArg();
        java.util.List<android.content.pm.PackageInfo> l = pm.getInstalledPackages(0L, 0).getList();
        java.util.Collections.sort(l, (a, b) -> a.packageName.compareTo(b.packageName));
        for (android.content.pm.PackageInfo i : l) {
            boolean isSys = (i.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0;
            if ((third && isSys) || (sys && !isSys) || (only >= 0 && i.applicationInfo.uid != only)) continue;
            if (filter != null && !i.packageName.contains(filter)) continue;
            pw.println("package:" + i.packageName + (uid ? " uid:" + i.applicationInfo.uid : ""));
        }
        return 0;
    }
}
