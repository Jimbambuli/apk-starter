package ahl;

import android.os.Binder;
import android.os.Bundle;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What Android has no place for: the starter's settings of one app and its desktop entry. Kept in /data/system/app-config
 * ("PACKAGE KEY VALUE"), taken over when the app's process starts next:
 *   sdk    the Android version the app sees (Build.VERSION.SDK_INT)      mouse  1: the left mouse button is a finger
 *   debug  debug | full: every start is recorded                         size   WxH (dp): of its windows; the last one the desktop gave
 *   menu   off: no desktop entry is made when it is installed
 *   background  1, for the starter itself: the broker stays when nothing is left to do, and starts with the desktop session
 * For the starter app (a system app) and the shell, as a content provider of the system (call()):
 *   get PACKAGE -> the keys, "menu_entry" (boolean; not there: unknown), "preparing" (its code is being compiled), "label"
 *   (the shell cannot read the APK)
 *   put PACKAGE {KEY: VALUE, null removes}    once PACKAGE {sdk, debug}: the next start only, the app is stopped
 *   session {id} -> package, label, version, installer of a session that waits for the user's answer
 *   menu PACKAGE {on: boolean}   makes or removes the desktop entry
 *   file PACKAGE {fd, name} -> uri, type: an open file of the desktop for PACKAGE (not built yet)
 */
final class AppConfig {
    static final String AUTH = "io.github.jimbambuli.apkstarter.config", STARTER = "io.github.jimbambuli.apkstarter";
    private static final Path FILE = Paths.get("/data/system/app-config");
    private static Map<String, String> all;
    private static final Map<String, String> ONCE = new ConcurrentHashMap<>();   // "PACKAGE KEY" of the next start

    private static synchronized Map<String, String> all() {
        if (all != null) return all;
        all = new TreeMap<>();
        try {
            if (Files.exists(FILE)) for (String l : Files.readAllLines(FILE)) { String[] f = l.split(" ", 3); if (f.length == 3) all.put(f[0] + " " + f[1], f[2]); }
        } catch (IOException e) { D.log("broker: " + FILE + ": " + e); }
        return all;
    }
    static synchronized String get(String pkg, String key) {
        String o = ONCE.get(pkg + " " + key);
        return o != null ? o : all().get(pkg + " " + key);
    }
    static synchronized void put(String pkg, String key, String value) {
        String k = pkg + " " + key;
        if (java.util.Objects.equals(value == null ? all().remove(k) : all().put(k, value), value)) return;
        save();
    }
    static synchronized void forget(String pkg) { if (all().keySet().removeIf(k -> k.startsWith(pkg + " "))) save(); }
    private static void save() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : all.entrySet()) sb.append(e.getKey()).append(' ').append(e.getValue()).append('\n');
        try {
            Path t = Paths.get(FILE + ".tmp");
            Files.createDirectories(FILE.getParent());
            Files.write(t, sb.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(t, FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) { D.log("broker: " + FILE + " not written: " + e); }
    }

    /** For its new zygote: the SDK level, null: the system's own. */
    static String sdk(String pkg) {
        String v = get(pkg, "sdk");
        ONCE.remove(pkg + " sdk");
        return v;
    }
    /** Build.VERSION.RELEASE of an SDK level. */
    static String release(int sdk) { return String.valueOf(sdk >= 33 ? sdk - 20 : sdk >= 31 ? 12 : sdk >= 28 ? sdk - 19 : sdk >= 26 ? 8 : sdk >= 24 ? 7 : sdk == 23 ? 6 : 5); }

    /** Android services are kept ready: asked for often (DeviceLife), the map is in memory. */
    static boolean background() { return get(STARTER, "background") != null; }

    static void check(String pkg, String key, String v) {
        boolean ok = v == null;
        if (!ok) switch (key) {
            case "sdk": ok = v.matches("\\d{2}") && Integer.parseInt(v) >= 21 && Integer.parseInt(v) <= android.os.Build.VERSION.SDK_INT; break;
            case "mouse": ok = v.equals("1"); break;
            case "debug": ok = v.equals("debug") || v.equals("full"); break;
            case "size": ok = v.matches("[1-9]\\d{1,3}x[1-9]\\d{1,3}"); break;
            case "menu": ok = v.equals("off"); break;
            case "bar": ok = v.equals("back") || v.equals("system") || v.equals("nav"); break;   // window bar (A3): with Back, from the system, + navigation bar
            case "background": ok = v.equals("1") && pkg.equals(STARTER); break;
            default: ok = false;
        }
        if (!ok) throw new IllegalArgumentException(key + ": " + v);
    }

    // ---- the calls: the provider is the system package AhlAppConfig's (aosp/vendor/ahl/appconfig), which hands each call
    // here with its caller's identity; the packages are the PackageManager's. "file" (a file of the desktop for the app)
    // is not built yet.

    /** ahl.app_config: method, argument and extras in; the result Bundle or the exception out. */
    static final class Service extends Binder {
        @Override protected boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) throws android.os.RemoteException {
            if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags);
            String method = data.readString(), pkg = data.readString();
            Bundle x = data.readBundle(Bundle.class.getClassLoader());
            Bundle r;
            try { r = call(method, pkg, x); }
            catch (IllegalArgumentException | IllegalStateException | SecurityException | UnsupportedOperationException e) { reply.writeException(e); return true; }
            reply.writeNoException();
            reply.writeBundle(r);
            return true;
        }
    }

    static Bundle call(String method, String pkg, Bundle x) {
        int uid = Binder.getCallingUid();
        android.content.pm.PackageManager pm = SystemServices.ctx.getPackageManager();
        long id = Binder.clearCallingIdentity();
        try {
            if (uid != android.os.Process.SHELL_UID) {
                android.content.pm.ApplicationInfo s = info(pm, STARTER);
                if (s == null || s.uid != uid || !s.isPrivilegedApp()) throw new SecurityException("uid " + uid + ": only for the starter");
            }
            if (method.equals("session")) return asked(pm, x == null ? -1 : x.getInt("id"));
            if (method.equals("file")) throw new UnsupportedOperationException(method + ": not built yet");
            android.content.pm.ApplicationInfo a = info(pm, pkg);
            if (a == null) throw new IllegalArgumentException("not installed: " + pkg);
            switch (method) {
                case "get": {
                    Bundle r = new Bundle();
                    for (String n : new String[] {"sdk", "mouse", "debug", "size", "menu", "bar", "background"}) r.putString(n, get(pkg, n));
                    Boolean e = DesktopEntries.has(pkg);
                    if (e != null) r.putBoolean("menu_entry", e);
                    r.putString("label", a.loadLabel(pm).toString());
                    r.putBoolean("preparing", false);   // no compilation at install here (pm.dexopt.install=skip)
                    return r;
                }
                case "put": case "once":
                    if (x == null) x = new Bundle();
                    for (String n : x.keySet()) check(pkg, n, x.getString(n));
                    for (String n : x.keySet()) {
                        if (method.equals("put")) put(pkg, n, x.getString(n)); else if (x.getString(n) != null) ONCE.put(pkg + " " + n, x.getString(n));
                    }
                    if (x.containsKey("background")) return null;
                    // taken over when its processes start: for the next start it is stopped now, otherwise when none of it is seen
                    if (method.equals("once") || !visible(pkg)) {
                        // IActivityManager.forceStopPackage: not on the broker's compile class path
                        Object am = android.app.ActivityManager.getService();
                        try { am.getClass().getMethod("forceStopPackage", String.class, int.class).invoke(am, pkg, 0); }
                        catch (ReflectiveOperationException e) { throw new IllegalStateException("forceStopPackage: " + e, e); }
                    }
                    return null;
                case "menu": {
                    boolean on = x != null && x.getBoolean("on");
                    put(pkg, "menu", on ? null : "off");
                    if (!on) DesktopEntries.removed(pkg);
                    else PackageEvents.run(() -> DesktopEntries.installed(pkg, SystemServices.ctx));   // its thread has a Looper
                    Bundle r = new Bundle();
                    Boolean e = DesktopEntries.has(pkg);
                    if (e != null) r.putBoolean("menu_entry", e);
                    return r;
                }
                default: return null;
            }
        } finally { Binder.restoreCallingIdentity(id); }
    }
    /** session: package, label, version and installer of PackageInstaller session id while it is open (its APK: the
     *  session's resolved base, PackageInstallerSession.generateInfo), null for none */
    private static Bundle asked(android.content.pm.PackageManager pm, int id) {
        android.content.pm.PackageInstaller.SessionInfo s = pm.getPackageInstaller().getSessionInfo(id);
        if (s == null || s.resolvedBaseCodePath == null) return null;
        android.content.pm.PackageInfo i = pm.getPackageArchiveInfo(s.resolvedBaseCodePath, 0);
        if (i == null) return null;
        i.applicationInfo.sourceDir = i.applicationInfo.publicSourceDir = s.resolvedBaseCodePath;
        Bundle b = new Bundle();
        b.putString("package", i.packageName); b.putString("version", i.versionName); b.putString("installer", s.getInstallerPackageName());
        b.putString("label", i.applicationInfo.loadLabel(pm).toString());
        return b;
    }
    private static android.content.pm.ApplicationInfo info(android.content.pm.PackageManager pm, String pkg) {
        try { return pkg == null ? null : pm.getApplicationInfo(pkg, 0); }
        catch (android.content.pm.PackageManager.NameNotFoundException e) { return null; }
    }
    /** a process of the package that the user sees */
    private static boolean visible(String pkg) {
        java.util.List<android.app.ActivityManager.RunningAppProcessInfo> l = SystemServices.ctx.getSystemService(android.app.ActivityManager.class).getRunningAppProcesses();
        if (l != null) for (android.app.ActivityManager.RunningAppProcessInfo p : l)
            if (p.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE && p.pkgList != null && java.util.Arrays.asList(p.pkgList).contains(pkg)) return true;
        return false;
    }

}
