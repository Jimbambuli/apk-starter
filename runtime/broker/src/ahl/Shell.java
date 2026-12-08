package ahl;

import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The shell's package commands (uid 2000, as `pm`/`am` of PackageManagerShellCommand/ActivityManagerShellCommand), for
 * the command line apk-starter (broker/apk-starter): through the same public APIs as any installer, the broker checks
 * as for every caller (the shell holds INSTALL_PACKAGES and DELETE_PACKAGES).
 *   install [--bypass-low-target-sdk-block] SIZE...   the APK parts one after the other on stdin (as `pm install -S SIZE`), one session: base + splits
 *   open [--bypass-low-target-sdk-block] SIZE... [-- INTENT-ARGS]   as install, unless this version is installed; then starts it
 *   remove-all [-k]   every app the user installed
 *   uninstall [-k] PACKAGE   -k: its data stays (DELETE_KEEP_DATA) | clear PACKAGE | list [-3 | -t]
 *   start PACKAGE [URI] [-- INTENT-ARGS]   URI: the link (VIEW); INTENT-ARGS as those of `am start` (Intent.parseCommandArgs)
 *   grant|revoke PACKAGE PERMISSION | grant|revoke --all-permissions PACKAGE
 *   setup aurora|microg   the starter app, to set it up
 *   config get PACKAGE | put PACKAGE KEY [VALUE] | once PACKAGE KEY VALUE... | menu PACKAGE on|off   (AppConfig)
 *   shutdown [REASON]   IPowerManager.shutdown, as `svc power shutdown`: AOSP's ShutdownThread, then the broker and its apps end
 *                       (sys.powerctl: init's role, device-world.sh)
 * Prints Success / Failure [MESSAGE] as pm does; exit code 0 on success.
 * Debugging (apk-starter-debug), as the shell's commands of the same names on Android:
 *   dumpsys SERVICE [ARGS]   Binder.dump of the broker's service (e.g. activity top, window windows)
 *   cmd SERVICE ARGS...      Binder.shellCommand of the broker's service (e.g. window dump-visible-window-views)
 *   instrument ARGS...       AOSP's `am instrument` (com.android.commands.am of /system/framework/am.jar)
 *   input tap X Y | input swipe X1 Y1 X2 Y2 [MS] | input keyevent KEY...   InputManager.injectInputEvent (InputShellCommand)
 */
final class Shell {
    static void log(String s) { System.out.println(s); System.out.flush(); }

    /** LocalIntentReceiver: the result of a session or uninstall, sent to this process by the broker. */
    static final class Receiver {
        final LinkedBlockingQueue<Intent> q = new LinkedBlockingQueue<>();
        final android.content.IIntentSender.Stub binder = new android.content.IIntentSender.Stub() {
            @Override public void send(int code, Intent intent, String resolvedType, android.os.IBinder allowlistToken,
                    android.content.IIntentReceiver finished, String requiredPermission, android.os.Bundle options) { q.offer(intent); }
        };
        IntentSender sender() { return new IntentSender((android.content.IIntentSender) binder); }
        Intent result() throws InterruptedException {
            Intent i = q.poll(10, TimeUnit.MINUTES);
            if (i == null) throw new IllegalStateException("no answer from the broker");
            return i;
        }
    }

    static int status(Intent r) {
        int st = r.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (st == PackageInstaller.STATUS_SUCCESS) { log("Success"); return 0; }
        log("Failure [" + r.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) + "]");
        return 1;
    }

    /** frameworks/base/cmds/appwidget: grantbind|revokebind --package PACKAGE [--user USER_ID|current] (setBindAppWidgetPermission) */
    static int appWidget(String[] a, java.io.PrintStream out) throws android.os.RemoteException {
        String op = a.length > 1 ? a[1] : null, pkg = null;
        int user = android.os.UserHandle.USER_SYSTEM;
        try {
            if (!"grantbind".equals(op) && !"revokebind".equals(op)) throw new IllegalArgumentException("Unsupported operation: " + op);
            for (int i = 2; i < a.length; i++) {
                String v = i + 1 < a.length && !a[i + 1].isEmpty() && !a[i + 1].startsWith("--") ? a[i + 1] : null;
                if (!a[i].equals("--package") && !a[i].equals("--user")) throw new IllegalArgumentException("Unsupported argument: " + a[i]);
                if (v == null) throw new IllegalArgumentException("No value for argument: " + a[i]);
                if (a[i].equals("--package")) pkg = v;
                else user = v.equals("current") ? android.os.UserHandle.USER_CURRENT : Integer.parseInt(v);
                i++;
            }
            if (pkg == null) throw new IllegalArgumentException("Package name not specified. Did you specify --package argument?");
        } catch (IllegalArgumentException e) {
            out.println("usage: appwidget grantbind|revokebind --package <PACKAGE> [--user <USER_ID> | current]");
            out.println("[ERROR] " + e.getMessage());
            return 0;   // as the command, which prints its usage and ends normally
        }
        com.android.internal.appwidget.IAppWidgetService.Stub.asInterface(D.brokerSm.checkService("appwidget"))
                .setBindAppWidgetPermission(pkg, user, op.equals("grantbind"));
        return 0;
    }

    /** AOSP's am command in this process (its ServiceManager is the broker's): `am instrument ARGS`. */
    static int instrument(String[] a) throws Exception {
        ClassLoader am = new dalvik.system.PathClassLoader("/system/framework/am.jar", Shell.class.getClassLoader());
        try { am.loadClass("com.android.commands.am.Am").getMethod("main", String[].class).invoke(null, (Object) a); }
        catch (ClassNotFoundException e) { log("Error: no /system/framework/am.jar in the device world"); return 1; }
        catch (java.lang.reflect.InvocationTargetException e) { if (e.getCause() instanceof Exception) throw (Exception) e.getCause(); throw e; }
        return 0;
    }

    static Context ctx;
    /** AppConfig's call as AOSP's `content call` makes it (ContentShellCommand): the provider through
     *  getContentProviderExternal, called as the shell's package com.android.shell (the ActivityManager checks the package
     *  against the caller's uid). IActivityManager and IContentProvider: not on the broker's compile class path. */
    static android.os.Bundle config(String method, String arg, android.os.Bundle x) throws Exception {
        Object am = android.app.ActivityManager.getService();
        android.os.IBinder token = new android.os.Binder();
        try {
            Object h = am.getClass().getMethod("getContentProviderExternal", String.class, int.class, android.os.IBinder.class, String.class)
                    .invoke(am, AppConfig.AUTH, 0, token, "*cmd*");
            if (h == null) throw new IllegalArgumentException("no provider " + AppConfig.AUTH);
            Object p = h.getClass().getField("provider").get(h);
            return (android.os.Bundle) p.getClass().getMethod("call", android.content.AttributionSource.class, String.class, String.class, String.class, android.os.Bundle.class)
                    .invoke(p, new android.content.AttributionSource(android.os.Process.myUid(), "com.android.shell", null), AppConfig.AUTH, method, arg, x);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof Exception) throw (Exception) e.getCause();
            throw e;
        } finally {
            am.getClass().getMethod("removeContentProviderExternalAsUser", String.class, android.os.IBinder.class, int.class).invoke(am, AppConfig.AUTH, token, 0);
        }
    }

    static int run(Context c, String[] a) throws Exception {
        ctx = c;
        PackageManager pm = c.getPackageManager();
        switch (a.length == 0 ? "" : a[0]) {
            case "install": case "open": {
                PackageInstaller pi = pm.getPackageInstaller();
                PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                if (a.length > 1 && a[1].equals("--bypass-low-target-sdk-block")) {   // as pm install; only the shell keeps it
                    p.installFlags |= PackageManager.INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK;
                    String[] rest = new String[a.length - 1];
                    rest[0] = a[0];
                    System.arraycopy(a, 2, rest, 1, a.length - 2);
                    a = rest;
                }
                p.setInstallerPackageName("com.android.shell");   // as pm install: the shell's package is the installer
                p.installFlags |= PackageManager.INSTALL_REPLACE_EXISTING;   // and an installed app is updated (pm install's default)
                int id = pi.createSession(p);
                int parts = 1;
                while (parts < a.length && !a[parts].equals("--")) parts++;
                java.io.File tmp = null;
                if (a[0].equals("open")) {   // the base (it alone parses) names the package: is this version installed?
                    tmp = new java.io.File("/data/local/tmp/open-" + android.os.Process.myPid());
                    tmp.mkdirs();
                    PackageInfo have = null, file = null;
                    try {
                        for (int i = 1; i < parts; i++) {
                            java.io.File f = new java.io.File(tmp, i + ".apk");
                            copy(System.in, new java.io.FileOutputStream(f), Long.parseLong(a[i]), i);
                            PackageInfo x = pm.getPackageArchiveInfo(f.getPath(), 0);
                            if (x != null && file == null) file = x;
                        }
                        if (file == null) { log("Failure [INSTALL_PARSE_FAILED_NOT_APK]"); pi.abandonSession(id); return 1; }
                        try { have = pm.getPackageInfo(file.packageName, 0); } catch (PackageManager.NameNotFoundException e) { /* new */ }
                        if (have == null || have.getLongVersionCode() != file.getLongVersionCode() || !java.util.Objects.equals(have.versionName, file.versionName)) {
                            Receiver rc = new Receiver();
                            try (PackageInstaller.Session s = pi.openSession(id)) {
                                for (int i = 1; i < parts; i++) try (InputStream in = new java.io.FileInputStream(new java.io.File(tmp, i + ".apk")); OutputStream o = s.openWrite(i + ".apk", 0, Long.parseLong(a[i]))) {
                                    in.transferTo(o); s.fsync(o);
                                }
                                s.commit(rc.sender());
                            }
                            int rs = status(rc.result());
                            if (rs != 0) return rs;
                        } else pi.abandonSession(id);
                    } finally {
                        java.io.File[] l = tmp.listFiles();
                        if (l != null) for (java.io.File f : l) f.delete();
                        tmp.delete();
                    }
                    return start(pm, file.packageName, null, parts < a.length ? java.util.Arrays.copyOfRange(a, parts + 1, a.length) : new String[0]);
                }
                Receiver rc = new Receiver();
                try (PackageInstaller.Session s = pi.openSession(id)) {
                    for (int i = 1; i < a.length; i++) {
                        long left = Long.parseLong(a[i]);
                        try (OutputStream o = s.openWrite(i + ".apk", 0, left)) {
                            copyOpen(System.in, o, left, i);
                            s.fsync(o);
                        }
                    }
                    s.commit(rc.sender());
                }
                return status(rc.result());
            }
            case "uninstall": {
                Receiver rc = new Receiver();
                boolean keep = a[1].equals("-k");
                String pkg = a[keep ? 2 : 1];
                pm.getPackageInstaller().uninstall(new android.content.pm.VersionedPackage(pkg, PackageManager.VERSION_CODE_HIGHEST),
                        keep ? PackageManager.DELETE_KEEP_DATA : 0, rc.sender());
                int st = status(rc.result());
                if (st != 0) try { pm.getPackageInfo(pkg, 0); } catch (PackageManager.NameNotFoundException e) { log("Error: not installed: " + pkg); st = 2; }
                return st;
            }
            case "remove-all": {
                int bad = 0;
                for (PackageInfo i : pm.getInstalledPackages(0)) {
                    if ((i.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0) continue;
                    log(i.packageName);
                    bad |= run(c, a.length > 1 ? new String[] {"uninstall", a[1], i.packageName} : new String[] {"uninstall", i.packageName});
                }
                return bad == 0 ? 0 : 1;
            }
            case "clear": {
                final int[] ok = {-1};
                java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                android.app.ActivityManager.getService().clearApplicationUserData(a[1], false, new android.content.pm.IPackageDataObserver.Stub() {
                    @Override public void onRemoveCompleted(String p, boolean s) { ok[0] = s ? 0 : 1; done.countDown(); }
                }, 0);
                done.await(60, TimeUnit.SECONDS);
                log(ok[0] == 0 ? "Success" : "Failed");
                return ok[0] == 0 ? 0 : 1;
            }
            case "grant": case "revoke": {
                // --all-permissions PACKAGE: every runtime permission the package requests (pm grant --all-permissions)
                java.util.List<String> perms = new java.util.ArrayList<>();
                String p = a[1];
                if (a[1].equals("--all-permissions")) {
                    p = a[2];
                    PackageInfo i = pm.getPackageInfo(p, PackageManager.GET_PERMISSIONS);
                    for (String r : i.requestedPermissions == null ? new String[0] : i.requestedPermissions) {
                        try { if (pm.getPermissionInfo(r, 0).getProtection() == android.content.pm.PermissionInfo.PROTECTION_DANGEROUS) perms.add(r); }
                        catch (PackageManager.NameNotFoundException e) { /* not defined here */ }
                    }
                } else perms.add(a[2]);
                for (String r : perms) {
                    try {
                        if (a[0].equals("grant")) pm.grantRuntimePermission(p, r, android.os.Process.myUserHandle());
                        else pm.revokeRuntimePermission(p, r, android.os.Process.myUserHandle());
                    } catch (RuntimeException e) { if (perms.size() == 1) throw e; }   // as pm: the others go on
                }
                return 0;
            }
            case "config": {
                android.os.Bundle x = new android.os.Bundle();
                if (a[1].equals("menu")) x.putBoolean("on", a[3].equals("on"));
                else for (int i = 3; i < a.length; i += 2) x.putString(a[i], i + 1 < a.length ? a[i + 1] : null);
                android.os.Bundle r;
                try { r = config(a[1], a[2], x); }
                catch (IllegalArgumentException e) { log("Error: " + e.getMessage()); return 1; }
                if (r != null) for (String k : new java.util.TreeSet<>(r.keySet())) log(k + "=" + r.get(k));
                return 0;
            }
            case "setup":
                return launch(new Intent().setClassName(AppConfig.STARTER, AppConfig.STARTER + ".Setup").putExtra("setup", a[1]), AppConfig.STARTER);
            case "list":
                if (a.length > 1 && a[1].equals("-t")) {   // apk-starter --list: package, label, version
                    for (PackageInfo i : pm.getInstalledPackages(0)) if ((i.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0)
                        log(i.packageName + "\t" + config("get", i.packageName, null)
                                .getString("label").replaceAll("\\s+", " ") + "\t" + i.versionName);
                    return 0;
                }
                for (PackageInfo i : pm.getInstalledPackages(0))
                    if (a.length < 2 || (i.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0)   // -3: third party, as pm
                    log(i.packageName + " " + i.versionName + " (" + i.getLongVersionCode() + ") uid " + i.applicationInfo.uid
                            + ((i.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0 ? " system" : ""));
                return 0;
            case "start": {
                int d = java.util.Arrays.asList(a).indexOf("--");
                return start(pm, a[1], d != 2 && a.length > 2 ? a[2] : null, d > 0 ? java.util.Arrays.copyOfRange(a, d + 1, a.length) : new String[0]);
            }
            case "instrument": return instrument(a);
            case "shutdown":
                try { android.os.IPowerManager.Stub.asInterface(D.brokerSm.checkService("power")).shutdown(false, a.length > 1 ? a[1] : "userrequested", false); }
                catch (IllegalStateException e) { log("Error: " + e.getMessage()); return 1; }
                return 0;
            case "dumpsys": case "cmd": {
                android.os.IBinder b = a.length < 2 ? null : D.brokerSm.checkService(a[1]);
                if (b == null) { log("Can't find service: " + (a.length < 2 ? "" : a[1])); return 1; }
                String[] args = java.util.Arrays.copyOfRange(a, 2, a.length);
                if (a[0].equals("dumpsys")) { b.dump(java.io.FileDescriptor.out, args); return 0; }
                final int[] res = {-1};
                java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                b.shellCommand(java.io.FileDescriptor.in, java.io.FileDescriptor.out, java.io.FileDescriptor.err, args, null,
                        new android.os.ResultReceiver(null) { @Override protected void onReceiveResult(int code, android.os.Bundle d) { res[0] = code; done.countDown(); } });
                done.await(60, TimeUnit.SECONDS);
                return res[0];
            }
            case "appwidget": return appWidget(a, System.out);
            case "input": return input(android.hardware.input.IInputManager.Stub.asInterface(D.brokerSm.checkService("input")), a);
            default:
                log("usage: install SIZE... (APKs on stdin) | uninstall [-k] PACKAGE | clear PACKAGE | list | start PACKAGE | config ... | shutdown [REASON] | dumpsys SERVICE [ARGS] | cmd SERVICE ARGS | input ...");
                return 2;
        }
    }

    static void copy(InputStream in, OutputStream out, long left, int part) throws java.io.IOException { try (OutputStream o = out) { copyOpen(in, o, left, part); } }
    static void copyOpen(InputStream in, OutputStream o, long left, int part) throws java.io.IOException {
        byte[] buf = new byte[1 << 16];
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) throw new java.io.EOFException("stdin ended " + left + " bytes early (part " + part + ")");
            o.write(buf, 0, n); left -= n;
        }
    }

    /** The app's launcher activity, or the one that takes the link; args: an intent as am start takes it, for this package. */
    static int start(PackageManager pm, String pkg, String uri, String[] args) throws Exception {
        try { pm.getPackageInfo(pkg, 0); } catch (PackageManager.NameNotFoundException e) { log("Error: not installed: " + pkg); return 2; }
        Intent i;
        if (uri != null && uri.startsWith("file:")) return startFile(pm, pkg, android.net.Uri.parse(uri).getPath());
        if (uri != null) {
            i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri)).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(pkg);
            if (pm.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY) == null) { log("Error: " + pkg + " takes no link " + uri); return 1; }
        } else i = pm.getLaunchIntentForPackage(pkg);
        if (i == null) { log("Error: no launcher activity in " + pkg); return 1; }
        if (args.length > 0) {
            String[] full = new String[args.length + 2];   // -p: for this app
            full[0] = "-p"; full[1] = pkg; System.arraycopy(args, 0, full, 2, args.length);
            Intent x;
            try { x = Intent.parseCommandArgs(new android.os.ShellCommand() {
                { init(null, java.io.FileDescriptor.in, java.io.FileDescriptor.out, java.io.FileDescriptor.err, full, 0); }
                @Override public int onCommand(String c) { return 0; }
                @Override public void onHelp() {}
            }, null); }
            catch (RuntimeException | java.net.URISyntaxException e) { log("Error: " + e.getMessage()); return 2; }
            if (x.getComponent() == null && x.getData() != null && x.getAction() == null) x.setAction(Intent.ACTION_VIEW);
            if (x.getComponent() == null && x.getAction() != null) i = x.setPackage(pkg);
            else { i.fillIn(x, Intent.FILL_IN_DATA | Intent.FILL_IN_CATEGORIES); if (x.getComponent() != null) i.setComponent(x.getComponent()); }
        }
        return launch(i, pkg);
    }

    /** A file of the desktop ("open with" an app's menu entry: --uri file://...): the command line opened it, it is stdin
     *  (the broker need not see its path: natively only the desktop's folders, in a Flatpak the document portal's file).
     *  The app cannot read a path (scoped storage); the broker gives the file as content:// of its provider (OtherFiles)
     *  with read access for the app. VIEW if the app views the type, else SEND (share) as Android's choosers would. */
    static int startFile(PackageManager pm, String pkg, String path) throws Exception {
        android.os.Bundle in = new android.os.Bundle(), r;
        in.putString("name", new java.io.File(path).getName());
        in.putParcelable("fd", android.os.ParcelFileDescriptor.dup(java.io.FileDescriptor.in));
        try { r = config("file", pkg, in); }
        catch (IllegalArgumentException e) { log("Error: " + e.getMessage()); return 2; }
        android.net.Uri u = android.net.Uri.parse(r.getString("uri"));
        String type = r.getString("type");
        Intent i = new Intent(Intent.ACTION_VIEW).setDataAndType(u, type).setPackage(pkg);
        if (pm.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY) == null)
        { i = new Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, u).setPackage(pkg); i.setClipData(android.content.ClipData.newRawUri(null, u)); }
        if (pm.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY) == null) { log("Error: " + pkg + " takes no file of type " + type); return 1; }
        return launch(i, pkg);
    }

    static int launch(Intent launch, String pkg) throws Exception {
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        // as `am start -W` (ActivityManagerShellCommand): the start and its WaitResult
        log("Starting: " + (launch.getComponent() != null ? launch.getComponent().flattenToShortString() : launch.toString()));
        // what the command line says about this start: --size (kept), --sdk, --debug
        android.os.Bundle put = new android.os.Bundle(), once = new android.os.Bundle();
        for (String k : new String[] {"size", "sdk", "debug"}) {
            String v = System.getenv("AHL_START_" + k.toUpperCase(java.util.Locale.ROOT));
            if (v != null && !v.isEmpty()) (k.equals("size") ? put : once).putString(k, v);
        }
        try {
            if (!put.isEmpty()) config("put", pkg, put);
            if (!once.isEmpty()) config("once", pkg, once);
        } catch (IllegalArgumentException e) { log("Error: " + e.getMessage()); return 2; }
        // the desktop launcher's activation token (xdg-activation-v1): its window may take the focus (DesktopTasks)
        String token = System.getenv("AHL_START_ACTIVATION");
        android.os.Bundle activation = new android.os.Bundle();
        if (token != null && !token.isEmpty()) {
            activation.putString("token", token);
            config("activation", pkg, activation);
        }
        android.app.WaitResult w;
        try {
            w = android.app.ActivityTaskManager.getService().startActivityAndWait(null, "com.android.shell", null, launch,
                    launch.getType(), null, null, 0, 0, null, null, 0);   // its type, as am start passes it
        } finally {
            if (!activation.isEmpty()) config("activation", pkg, new android.os.Bundle());   // used or not: once
        }
        if (w.result < 0) { log("Error: startActivity " + w.result); return 1; }
        if (w.result == android.app.ActivityManager.START_TASK_TO_FRONT) log("Warning: Activity not started, its current task has been brought to the front");
        if (w.result == android.app.ActivityManager.START_DELIVERED_TO_TOP) log("Warning: Activity not started, intent has been delivered to currently running top-most instance.");
        log("Status: " + (w.timeout ? "timeout" : "ok"));
        log("LaunchState: " + android.app.WaitResult.launchStateToString(w.launchState));
        if (w.who != null) log("Activity: " + w.who.flattenToShortString());
        if (w.totalTime >= 0) log("TotalTime: " + w.totalTime);
        log("Complete");
        // the process ended before its activity was shown (AOSP: the record was cleaned up, launch state unknown); an intent
        // delivered to the running activity or its task brought to the front has no launch state either (ActivityStarter
        // waitResultIfNeeded: nothing to wait for); an activity of another package shown first (an app built for Android 5:
        // PermissionController's review of its permissions, ActivityStarter) is no end of the app either
        boolean other = w.who != null && !w.who.getPackageName().equals(pkg);
        if (other) log("Warning: " + w.who.flattenToShortString() + " is shown first");
        if (!w.timeout && !other && w.launchState == android.app.WaitResult.LAUNCH_STATE_UNKNOWN && w.result != android.app.ActivityManager.START_DELIVERED_TO_TOP
                && w.result != android.app.ActivityManager.START_TASK_TO_FRONT) {
            log("Error: " + pkg + " stopped before its window was shown (crash: see apk-starter debug " + pkg + ")");
            return 1;
        }
        return 0;
    }

    /** As InputShellCommand (touchscreen taps/swipes, key events), injected with INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH. */
    static int input(android.hardware.input.IInputManager im, String[] a) throws Exception {
        String c = a.length < 2 ? "" : a[1];
        long now = android.os.SystemClock.uptimeMillis();
        switch (c) {
            case "tap": case "swipe": {
                float x1 = Float.parseFloat(a[2]), y1 = Float.parseFloat(a[3]);
                float x2 = c.equals("tap") ? x1 : Float.parseFloat(a[4]), y2 = c.equals("tap") ? y1 : Float.parseFloat(a[5]);
                long ms = c.equals("tap") ? 0 : a.length > 6 ? Long.parseLong(a[6]) : 300;
                motion(im, android.view.MotionEvent.ACTION_DOWN, now, now, x1, y1);
                for (long t = now + 10; t < now + ms; t += 10) { Thread.sleep(10); float f = (t - now) / (float) ms;
                    motion(im, android.view.MotionEvent.ACTION_MOVE, now, t, x1 + (x2 - x1) * f, y1 + (y2 - y1) * f); }
                motion(im, android.view.MotionEvent.ACTION_UP, now, now + ms, x2, y2);
                return 0;
            }
            case "keyevent":
                for (int i = 2; i < a.length; i++) {
                    int k = a[i].matches("\\d+") ? Integer.parseInt(a[i]) : android.view.KeyEvent.keyCodeFromString(a[i]);
                    if (k == android.view.KeyEvent.KEYCODE_UNKNOWN) { log("Error: unknown key " + a[i]); return 1; }
                    for (int act : new int[] {android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP}) {
                        long t = android.os.SystemClock.uptimeMillis();
                        im.injectInputEvent(new android.view.KeyEvent(t, t, act, k, 0, 0, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                                android.view.InputDevice.SOURCE_KEYBOARD), 2);
                    }
                }
                return 0;
            default:
                log("usage: input tap X Y | input swipe X1 Y1 X2 Y2 [MS] | input keyevent KEY...");
                return 2;
        }
    }

    static void motion(android.hardware.input.IInputManager im, int action, long down, long t, float x, float y) throws Exception {
        android.view.MotionEvent.PointerProperties[] pp = {new android.view.MotionEvent.PointerProperties()};
        pp[0].id = 0; pp[0].toolType = android.view.MotionEvent.TOOL_TYPE_FINGER;
        android.view.MotionEvent.PointerCoords[] pc = {new android.view.MotionEvent.PointerCoords()};
        pc[0].x = x; pc[0].y = y; pc[0].pressure = 1f; pc[0].size = 1f;
        android.view.MotionEvent e = android.view.MotionEvent.obtain(down, t, action, 1, pp, pc, 0, 0, 1f, 1f, 0, 0,
                android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
        im.injectInputEvent(e, 2);   // InputEventInjectionSync.WAIT_FOR_FINISHED
        e.recycle();
    }
}
