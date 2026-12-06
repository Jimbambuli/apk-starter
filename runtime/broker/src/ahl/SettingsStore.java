package ahl;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.UserHandle;
import android.provider.Settings;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

/**
 * The "settings" content provider (thin SettingsProvider): Settings.System/Secure/Global/Config over the call()
 * protocol of android.provider.Settings (GET_/PUT_/DELETE_/LIST_ + table), plus query/insert on content://settings/TABLE.
 * Runs in the broker (on Android: system_server). Defaults of a fresh AOSP SettingsProvider database
 * (settings-defaults.txt, tools/settings-defaults.py from DatabaseHelper + defaults.xml). Per user; Global and Config
 * only for user 0, as AOSP. Persisted as /data/system/users/USER/settings_TABLE.xml (java.util.Properties XML, not
 * AOSP's SettingsState format). Secure android_id: one random 64-bit id per (user, package), as AOSP's SSAID.
 * Writes: System needs WRITE_SETTINGS and, for apps, a public System key; Secure/Global need WRITE_SECURE_SETTINGS;
 * a write notifies content://settings/TABLE/NAME observers. Not implemented: generation tracking (clients then do not
 * cache), validators, reset modes, per-device (virtual device) values, DeviceConfig monitor callbacks.
 */
final class SettingsStore extends ContentProvider {
    static final String AUTH = "settings";
    static Map<String, String> defaults;   // "table name" -> value
    final Map<String, Properties> tables = new HashMap<>();   // "user/table"

    static SettingsStore create(android.content.Context ctx) throws java.io.IOException {
        defaults = new HashMap<>();
        String cp = System.getProperty("java.class.path", ""), dir = null;
        for (String e : cp.split(":")) if (e.endsWith("/broker.dex")) dir = e.substring(0, e.length() - "/broker.dex".length());
        if (dir != null && Files.exists(Paths.get(dir, "settings-defaults.txt")))
            for (String l : Files.readAllLines(Paths.get(dir, "settings-defaults.txt"))) {
                String[] f = l.split(" ", 3);
                if (f.length == 3) defaults.put(f[0] + " " + f[1], f[2]);
            }
        // what the handheld's Provision app (handheld_system_ext.mk, DefaultActivity) writes at the first start, in place of
        // a setup wizard: the device is provisioned and the user's setup complete (AutofillManagerServiceImpl and others
        // act only then); the desktop session is that set up user
        defaults.put("global " + Settings.Global.DEVICE_PROVISIONED, "1");
        defaults.put("secure " + Settings.Secure.USER_SETUP_COMPLETE, "1");
        SettingsStore s = new SettingsStore();
        ProviderInfo pi = new ProviderInfo();
        pi.authority = AUTH; pi.name = SettingsStore.class.getName(); pi.packageName = "com.android.providers.settings";
        pi.exported = true; pi.multiprocess = false; pi.applicationInfo = new android.content.pm.ApplicationInfo();
        pi.applicationInfo.packageName = pi.packageName; pi.applicationInfo.uid = android.os.Process.SYSTEM_UID;
        pi.processName = "system";
        s.info = pi;
        s.attachInfo(ctx, pi);
        D.log("broker: settings provider, " + defaults.size() + " defaults");
        return s;
    }
    ProviderInfo info;

    android.app.ContentProviderHolder holder() {
        android.app.ContentProviderHolder h = new android.app.ContentProviderHolder(info);
        h.provider = getIContentProvider();
        h.noReleaseNeeded = true;   // system provider, as AMS for providers of the system process
        return h;
    }

    /** SettingsProvider.onCreate: in the system process (here the broker) hidden keys stay readable, whoever's call the
     *  system code reads them in */
    @Override public boolean onCreate() { Settings.setInSystemServer(); return true; }

    static int userOf(String table, Bundle args) {
        int u = args != null ? args.getInt(Settings.CALL_METHOD_USER_KEY, UserHandle.getCallingUserId()) : UserHandle.getCallingUserId();
        if (u == UserHandle.USER_CURRENT || u == UserHandle.USER_CURRENT_OR_SELF) u = 0;   // one desktop user
        return table.equals("global") || table.equals("config") ? 0 : u;
    }

    synchronized Properties table(int user, String table) {
        return tables.computeIfAbsent(user + "/" + table, k -> {
            Properties p = new Properties();
            File f = file(user, table);
            if (f.exists()) { try (FileInputStream in = new FileInputStream(f)) { p.loadFromXML(in); } catch (java.io.IOException e) { D.log("broker: settings " + f + ": " + e); } }
            else for (Map.Entry<String, String> e : defaults.entrySet()) if (e.getKey().startsWith(table + " ")) p.setProperty(e.getKey().substring(table.length() + 1), e.getValue());
            return p;
        });
    }
    static File file(int user, String table) { return new File("/data/system/users/" + user + "/settings_" + table + ".xml"); }
    synchronized void save(int user, String table) {
        File f = file(user, table), tmp = new File(f.getPath() + ".new");
        f.getParentFile().mkdirs();
        try (FileOutputStream o = new FileOutputStream(tmp)) { table(user, table).storeToXML(o, null); }
        catch (java.io.IOException e) { D.log("broker: settings save " + f + ": " + e); return; }
        tmp.renameTo(f);
    }

    String global(String name) { return table(0, "global").getProperty(name); }

    /** android_id for API 26+: per (user, calling package), random, kept (AOSP: SSAID). */
    synchronized String ssaid(int user, int uid) {
        Pm.Pkg k = Broker.pm.forUid(uid);
        if (k == null) return table(user, "secure").getProperty(Settings.Secure.ANDROID_ID);
        Properties p = table(user, "ssaid");
        String v = p.getProperty(k.name);
        if (v == null) {
            v = String.format("%016x", new java.security.SecureRandom().nextLong());
            p.setProperty(k.name, v); save(user, "ssaid");
        }
        return v;
    }

    void enforceWrite(String table, String name) {
        int uid = Binder.getCallingUid();
        if (UserHandle.getAppId(uid) < android.os.Process.FIRST_APPLICATION_UID) return;   // system/shell
        Pm.Pkg k = Broker.pm.forUid(uid);
        if (table.equals("system")) {
            // a test with the shell's permissions (AccessCheckDelegate) writes as the shell: WRITE_SECURE_SETTINGS lifts the key restriction
            if (Am.checkComponentPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS, Binder.getCallingPid(), uid, 0, -1, true) == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
            if (k == null || Am.checkComponentPermission(android.Manifest.permission.WRITE_SETTINGS, Binder.getCallingPid(), uid, 0, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                throw new SecurityException((k != null ? k.name : String.valueOf(uid)) + " was not granted  this permission: "
                        + android.Manifest.permission.WRITE_SETTINGS + ".");
            if (!Settings.System.PUBLIC_SETTINGS.contains(name))
                throw new IllegalArgumentException("You cannot keep your settings in the secure settings.");
            return;
        }
        // SettingsProvider.enforceHasAtLeastOnePermission: through the permission checks (a test with the shell's permissions)
        String p = table.equals("config") ? android.Manifest.permission.WRITE_DEVICE_CONFIG : android.Manifest.permission.WRITE_SECURE_SETTINGS;
        if (Am.checkComponentPermission(p, Binder.getCallingPid(), uid, 0, -1, true) == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        throw new SecurityException("Permission denial, must have one of: [" + p + "]");
    }

    void put(String table, int user, String name, String value) {
        enforceWrite(table, name);
        synchronized (this) {
            Properties p = table(user, table);
            if (value == null) p.remove(name); else p.setProperty(name, value);
            save(user, table);
        }
        Uri u = Uri.parse("content://settings/" + table + "/" + name);
        long id = Binder.clearCallingIdentity();
        try { ((Content) Broker.SERVICES.get("content")).notifyChange(new Uri[] {u}, null, true, 0, user, 0, null); }
        finally { Binder.restoreCallingIdentity(id); }
    }

    /** SettingsProvider's sync disabled mode for tests (DeviceConfig.SYNC_DISABLED_MODE_*), kept while the broker runs */
    static volatile int syncDisabledMode = Settings.Config.SYNC_DISABLED_MODE_NONE;

    /**
     * SettingsProvider.setAllConfigSettings (SET_ALL_config): the config settings of a prefix become those given (others of
     * the prefix go), unless syncs are disabled for tests; the result in KEY_CONFIG_SET_ALL_RETURN.
     */
    @SuppressWarnings("unchecked")
    private Bundle setAllConfig(Bundle args) {
        enforceWrite("config", null);
        String prefix = args.getString(Settings.CALL_METHOD_PREFIX_KEY);
        HashMap<String, String> m = (HashMap<String, String>) args.getSerializable(Settings.CALL_METHOD_FLAGS_KEY, HashMap.class);
        Bundle r = new Bundle();
        if (syncDisabledMode != Settings.Config.SYNC_DISABLED_MODE_NONE) {
            r.putInt(Settings.KEY_CONFIG_SET_ALL_RETURN, Settings.SET_ALL_RESULT_DISABLED);
            return r;
        }
        java.util.Set<String> old = new java.util.HashSet<>();
        synchronized (this) { for (String n : table(0, "config").stringPropertyNames()) if (n.startsWith(prefix)) old.add(n); }
        for (String n : old) if (m == null || !m.containsKey(n)) put("config", 0, n, null);
        if (m != null) for (Map.Entry<String, String> e : m.entrySet()) put("config", 0, e.getKey(), e.getValue());
        r.putInt(Settings.KEY_CONFIG_SET_ALL_RETURN, Settings.SET_ALL_RESULT_SUCCESS);
        return r;
    }

    @Override public Bundle call(String method, String name, Bundle args) {
        Broker.who("settings." + method);
        if (method.equals(Settings.CALL_METHOD_SET_ALL_CONFIG) && args != null) return setAllConfig(args);
        if (method.equals(Settings.CALL_METHOD_SET_SYNC_DISABLED_MODE_CONFIG) && args != null) {
            enforceWrite("config", null);
            syncDisabledMode = args.getInt(Settings.CALL_METHOD_SYNC_DISABLED_MODE_KEY);
            return null;
        }
        if (method.equals(Settings.CALL_METHOD_GET_SYNC_DISABLED_MODE_CONFIG)) {
            Bundle r = new Bundle(); r.putInt(Settings.KEY_CONFIG_GET_SYNC_DISABLED_MODE_RETURN, syncDisabledMode); return r;
        }
        int us = method.indexOf('_');
        if (us < 0) return null;
        String op = method.substring(0, us), table = method.substring(us + 1);
        if (!table.equals("system") && !table.equals("secure") && !table.equals("global") && !table.equals("config")) return null;
        int user = userOf(table, args);
        switch (op) {
            case "GET": {
                String v = table.equals("secure") && Settings.Secure.ANDROID_ID.equals(name)
                        ? ssaid(user, Binder.getCallingUid()) : table(user, table).getProperty(name);
                Bundle r = new Bundle(); r.putString(Settings.NameValueTable.VALUE, v); return r;
            }
            case "PUT": put(table, user, name, args != null ? args.getString(Settings.NameValueTable.VALUE) : null); return null;
            case "DELETE": put(table, user, name, null); return null;
            case "LIST": {
                Bundle r = new Bundle();
                if (table.equals("config")) {   // LIST_config: prefix in args, map of name -> value
                    String prefix = args != null ? args.getString(Settings.CALL_METHOD_PREFIX_KEY) : null;
                    HashMap<String, String> m = new HashMap<>();
                    for (String n : table(user, table).stringPropertyNames()) if (prefix == null || n.startsWith(prefix)) m.put(n, table(user, table).getProperty(n));
                    r.putSerializable(Settings.NameValueTable.VALUE, m);
                } else {
                    ArrayList<String> l = new ArrayList<>();
                    for (String n : table(user, table).stringPropertyNames()) l.add(n + "=" + table(user, table).getProperty(n));
                    r.putStringArrayList("result_settings_list", l);
                }
                return r;
            }
            default: return null;
        }
    }

    // content://settings/TABLE[/NAME]: cursor with _id, name, value (as AOSP's query)
    @Override public Cursor query(Uri uri, String[] projection, String sel, String[] selArgs, String sort) {
        java.util.List<String> seg = uri.getPathSegments();
        if (seg.isEmpty()) return null;
        String table = seg.get(0);
        int user = userOf(table, null);
        String[] cols = projection != null ? projection : new String[] {"_id", "name", "value"};
        MatrixCursor c = new MatrixCursor(cols);
        Properties p = table(user, table);
        int id = 0;
        for (String n : p.stringPropertyNames()) {
            if (seg.size() > 1 && !seg.get(1).equals(n)) continue;
            if (seg.size() == 1 && sel != null && selArgs != null && selArgs.length == 1 && sel.replace(" ", "").equals("name=?") && !selArgs[0].equals(n)) continue;
            Object[] row = new Object[cols.length];
            for (int i = 0; i < cols.length; i++) row[i] = cols[i].equals("_id") ? (Object) (++id) : cols[i].equals("name") ? n : cols[i].equals("value") ? p.getProperty(n) : null;
            c.addRow(row);
        }
        return c;
    }
    @Override public Uri insert(Uri uri, ContentValues v) {
        String table = uri.getPathSegments().isEmpty() ? null : uri.getPathSegments().get(0);
        if (table == null || v == null) return null;
        put(table, userOf(table, null), v.getAsString("name"), v.getAsString("value"));
        return Uri.withAppendedPath(uri, v.getAsString("name"));
    }
    @Override public int delete(Uri uri, String sel, String[] args) {
        java.util.List<String> seg = uri.getPathSegments();
        if (seg.size() < 2) return 0;
        put(seg.get(0), userOf(seg.get(0), null), seg.get(1), null);
        return 1;
    }
    @Override public int update(Uri uri, ContentValues v, String sel, String[] args) { throw new UnsupportedOperationException("update not supported, use insert"); }
    @Override public String getType(Uri uri) { return null; }

    /**
     * The "settings" service of SettingsProvider (SettingsService): the shell's `settings [--user USER] get|put|delete|list
     * NAMESPACE ...` (system, secure, global) with the output of its MyShellCommand: get prints the value or "null", delete
     * "Deleted N rows", list the sorted KEY=VALUE lines. Reads and writes go through the provider as the shell. Not here:
     * reset, put's TAG and "default" (no tags are kept, see above).
     */
    static final class Service extends Binder {
        @Override public void onShellCommand(java.io.FileDescriptor in, java.io.FileDescriptor out, java.io.FileDescriptor err, String[] a,
                android.os.ShellCallback cb, android.os.ResultReceiver rr) {
            new ShellCmd() {
                @Override public int onCommand(String cmd) {
                    if (cmd == null) return handleDefaultCommands(cmd);
                    int user = 0; String verb = null, table = null, key = null, value = null;
                    for (String x = cmd; x != null; x = getNextArg()) {
                        if (x.equals("--user")) user = user(x);
                        else if (verb == null) verb = x;
                        else if (table == null) table = x;
                        else if (key == null && !verb.equals("list")) key = x;
                        else if (value == null && verb.equals("put")) value = x;
                    }
                    boolean known = table != null && (table.equals("system") || table.equals("secure") || table.equals("global"));
                    if (verb == null || !known || !verb.equals("list") && key == null || verb.equals("put") && value == null
                            || !java.util.Arrays.asList("get", "put", "delete", "list").contains(verb)) {
                        getErrPrintWriter().println("Bad arguments"); return -1;
                    }
                    SettingsStore s = Am.settings; java.io.PrintWriter pw = getOutPrintWriter();
                    int u = table.equals("global") ? 0 : user;   // Global only for user 0, as userOf
                    switch (verb) {
                        case "get": pw.println(table.equals("secure") && Settings.Secure.ANDROID_ID.equals(key)
                                ? s.ssaid(u, Binder.getCallingUid()) : s.table(u, table).getProperty(key)); return 0;
                        case "put": s.put(table, u, key, value); return 0;
                        case "delete": { boolean had = s.table(u, table).getProperty(key) != null; s.put(table, u, key, null);
                            pw.println("Deleted " + (had ? 1 : 0) + " rows"); return 0; }
                        default: {
                            java.util.TreeMap<String, String> m = new java.util.TreeMap<>();
                            java.util.Properties p = s.table(u, table);
                            for (String n : p.stringPropertyNames()) m.put(n, p.getProperty(n));
                            for (Map.Entry<String, String> e : m.entrySet()) pw.println(e.getKey() + "=" + e.getValue());
                            return 0;
                        }
                    }
                }
            }.run(this, in, out, err, a, cb, rr);
        }
    }

    /**
     * The "device_config" service of SettingsProvider (DeviceConfigService): the shell's `device_config get|put|delete|list`
     * on the config table (names NAMESPACE/KEY) with the output of its MyShellCommand: get prints the value or "null", delete
     * "Successfully deleted KEY from NAMESPACE", list the sorted KEY=VALUE lines of a namespace or NAMESPACE/KEY=VALUE of
     * all; set_sync_disabled_for_tests / get_sync_disabled_for_tests (the mode that keeps SET_ALL_config from changing
     * anything). Writes go through the provider as the shell, so DeviceConfig listeners hear them. Not here: override,
     * clear_override, list_namespaces, list_local_overrides, reset (no local overrides, no reset modes): as an invalid command.
     */
    static final class ConfigService extends Binder {
        @Override public void onShellCommand(java.io.FileDescriptor in, java.io.FileDescriptor out, java.io.FileDescriptor err, String[] a,
                android.os.ShellCallback cb, android.os.ResultReceiver rr) {
            new ShellCmd() {
                @Override public int onCommand(String cmd) {
                    if (cmd == null || "help".equals(cmd) || "-h".equals(cmd)) return -1;
                    String verb = cmd.toLowerCase(java.util.Locale.ROOT);
                    if (verb.equals("set_sync_disabled_for_tests")) {   // none, persistent or until_reboot
                        String mode = getNextArg();
                        int v = "none".equals(mode) ? Settings.Config.SYNC_DISABLED_MODE_NONE : "persistent".equals(mode)
                                ? Settings.Config.SYNC_DISABLED_MODE_PERSISTENT : "until_reboot".equals(mode)
                                ? Settings.Config.SYNC_DISABLED_MODE_UNTIL_REBOOT : -1;
                        if (v < 0) { getErrPrintWriter().println("Invalid sync disabled mode: " + mode); return -1; }
                        syncDisabledMode = v;
                        return 0;
                    }
                    if (verb.equals("get_sync_disabled_for_tests")) {
                        int v = syncDisabledMode;
                        getOutPrintWriter().println(v == Settings.Config.SYNC_DISABLED_MODE_PERSISTENT ? "persistent"
                                : v == Settings.Config.SYNC_DISABLED_MODE_UNTIL_REBOOT ? "until_reboot" : "none");
                        return 0;
                    }
                    if (!java.util.Arrays.asList("get", "put", "delete", "list").contains(verb)) {
                        getErrPrintWriter().println("Invalid command: " + cmd); return -1;
                    }
                    java.util.List<String> x = new ArrayList<>();
                    for (String n = getNextArg(); n != null; n = getNextArg()) x.add(n);
                    boolean ok = verb.equals("list") ? x.size() <= 1 : verb.equals("put")
                            ? x.size() == 3 || x.size() == 4 && "default".equalsIgnoreCase(x.get(3)) : x.size() == 2;
                    if (!ok) { getErrPrintWriter().println("Bad arguments"); return -1; }
                    SettingsStore s = Am.settings; java.io.PrintWriter pw = getOutPrintWriter();
                    Properties p = s.table(0, "config");
                    switch (verb) {
                        case "get": pw.println(p.getProperty(x.get(0) + "/" + x.get(1))); return 0;
                        case "put": s.put("config", 0, x.get(0) + "/" + x.get(1), x.get(2)); return 0;
                        case "delete": {
                            boolean had = p.getProperty(x.get(0) + "/" + x.get(1)) != null;
                            if (had) s.put("config", 0, x.get(0) + "/" + x.get(1), null);
                            pw.println((had ? "Successfully deleted " : "Failed to delete ") + x.get(1) + " from " + x.get(0)); return 0;
                        }
                        default: {
                            java.util.TreeMap<String, String> m = new java.util.TreeMap<>();
                            String prefix = x.isEmpty() ? "" : x.get(0) + "/";
                            for (String n : p.stringPropertyNames()) if (n.startsWith(prefix)) m.put(n.substring(prefix.length()), p.getProperty(n));
                            for (Map.Entry<String, String> e : m.entrySet()) pw.println(e.getKey() + "=" + e.getValue());
                            return 0;
                        }
                    }
                }
            }.run(this, in, out, err, a, cb, rr);
        }
    }
}
