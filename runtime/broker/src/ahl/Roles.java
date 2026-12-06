package ahl;

import android.app.role.IOnRoleHoldersChangedListener;
import android.app.role.IRoleController;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.RemoteCallback;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * RoleManager ("role", RoleService of the permission module). Of the roles SMS, DIALER, HOME and Telecom's have a counterpart here: the default
 * SMS app, if the desktop's modem has messaging; the default dialer, if it makes calls (Telecom's in-call UI); call screening,
 * call redirection and system call streaming (Telecom asks for their holders); the home screen (the starter app: Home, `am start -c HOME`, Pm.home), whose
 * default holder the PermissionController grants as RoleService has it do (grantDefaultRoles, maybeGrantDefaultRoles:
 * HomeRoleBehavior's fallback, the home activity of highest priority). Who holds it is the user's choice in the unchanged PermissionController
 * (RequestRoleActivity); its RoleControllerService checks the app, grants permissions and app ops and says so through the
 * *FromController calls. No other role is available or held (adding a holder fails, callback
 * without a result). The holders are kept in /data/system/roles; the test-only state is kept as RoleUserState keeps it.
 */
final class Roles extends android.app.role.IRoleManager.Stub {
    final Set<String> names = new HashSet<>();                       // RoleUserState.mRoles keys
    final Map<String, Set<String>> holders = new HashMap<>();        // RoleUserState.mRoles
    final Map<String, List<String>> defaultHoldersForTest = new HashMap<>();
    final Set<String> visibleForTest = new HashSet<>(), fallbackDisabled = new HashSet<>();
    final List<IOnRoleHoldersChangedListener> listeners = new ArrayList<>();
    boolean bypassQualification;
    static final String SMS = "android.app.role.SMS", HOME = android.app.role.RoleManager.ROLE_HOME;
    private static final Path FILE = Paths.get("/data/system/roles");   // "ROLE PACKAGE"
    private static final Intent CONTROLLER = new Intent("android.app.role.RoleControllerService").setPackage(Roles.CONTROLLER_PKG);

    Roles() {
        if (Broker.pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TELEPHONY_MESSAGING, 0)) names.add(SMS);
        if (Broker.pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TELEPHONY_CALLING, 0)) names.add(android.app.role.RoleManager.ROLE_DIALER);   // DialerRoleBehavior: voice capable
        names.add(HOME);
        // Telecom's roles: available on every device (roles.xml: no behavior; SYSTEM_CALL_STREAMING is static and system only)
        names.addAll(List.of(android.app.role.RoleManager.ROLE_CALL_SCREENING, android.app.role.RoleManager.ROLE_CALL_REDIRECTION,
                "android.app.role.SYSTEM_CALL_STREAMING"));   // RoleManager.ROLE_SYSTEM_CALL_STREAMING (system API)
        try { if (Files.exists(FILE)) for (String l : Files.readAllLines(FILE)) { String[] f = l.split(" "); if (names.contains(f[0])) holders.computeIfAbsent(f[0], x -> new LinkedHashSet<>()).add(f[1]); } }
        catch (IOException e) { D.log("broker: " + FILE + ": " + e); }
    }
    // --- RoleService.maybeGrantDefaultRolesInternal: at the user's start (the broker's) and when a package is added, changed
    // or removed, the PermissionController grants the default roles again if the packages' state changed since it last did
    // (computePackageStateHash; RoleUserState keeps it). grantDefaultRoles is in the module's IRoleController, not in the
    // stubs we build against.
    private static final Path HASH = Paths.get("/data/system/roles.hash");
    private static final java.util.concurrent.ExecutorService GRANTS = java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final java.util.concurrent.atomic.AtomicInteger GRANTING = new java.util.concurrent.atomic.AtomicInteger();
    static { Broker.PENDING.add(() -> GRANTING.get() > 0); }
    /** RoleService.onUserStarting grants them synchronously (maybeGrantDefaultRolesSync, up to 30 s) before apps run: here
     *  the first grant ends this; until then app processes but the controller's wait for it (awaitUserStart). */
    private static final java.util.concurrent.CountDownLatch USER_STARTED = new java.util.concurrent.CountDownLatch(1);
    static final String CONTROLLER_PKG = "com.android.permissioncontroller";
    static void awaitUserStart(String pkg) {
        if (USER_STARTED.getCount() == 0 || pkg.equals(CONTROLLER_PKG)) return;
        try { if (!USER_STARTED.await(30, java.util.concurrent.TimeUnit.SECONDS)) D.log("broker: " + pkg + " starts before the default roles are granted (30 s)"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
    static void maybeGrantDefaultRoles() {
        if (!Broker.pm.byName.containsKey(CONTROLLER_PKG)) { USER_STARTED.countDown(); return; }   // no role controller to ask (a test's packages)
        GRANTING.incrementAndGet();
        GRANTS.execute(() -> {
            try {
                String h = packagesHash();
                if (Files.exists(HASH) && h.equals(new String(Files.readAllBytes(HASH)))) return;
                D.log("broker: granting default roles");
                java.util.concurrent.CompletableFuture<android.os.Bundle> done = new java.util.concurrent.CompletableFuture<>();
                RemoteCallback cb = new RemoteCallback(done::complete);
                ((Roles) Broker.service("role")).controller(HOME, cb, (c, r) -> {
                    try { c.getClass().getMethod("grantDefaultRoles", RemoteCallback.class).invoke(c, r); }
                    catch (ReflectiveOperationException e) { D.log("broker: role controller: " + e); r.sendResult(null); }
                });
                if (done.get(60, java.util.concurrent.TimeUnit.SECONDS) == null) { D.log("broker: granting default roles failed"); return; }
                Files.createDirectories(HASH.getParent()); Files.write(HASH, h.getBytes());
            } catch (Exception e) { D.log("broker: granting default roles: " + e); }
            finally { GRANTING.decrementAndGet(); USER_STARTED.countDown(); Life.changed(); }
        });
    }
    /** PlatformHelper.computePackageStateHash: each package's code, enabled state and component states. */
    private static String packagesHash() throws java.security.NoSuchAlgorithmException {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        Pm pm = Broker.pm;
        for (Pm.Pkg k : new TreeMap<>(pm.byName).values()) {
            if (k.p == null) continue;
            md.update((k.name + " " + k.p.baseCodePath + " " + k.lastUpdate + " " + pm.getApplicationEnabledSetting(k.name, 0) + "\n").getBytes());
            pm.enabledStates.entrySet().stream().filter(e -> e.getKey().getPackageName().equals(k.name))
                    .map(e -> e.getKey().getClassName() + " " + e.getValue() + "\n").sorted().forEach(l -> md.update(l.getBytes()));
        }
        return new java.math.BigInteger(1, md.digest()).toString(16);
    }
    private void save() {
        StringBuilder s = new StringBuilder();
        holders.forEach((r, l) -> { for (String p : l) s.append(r).append(' ').append(p).append('\n'); });
        try { Files.createDirectories(FILE.getParent()); Files.write(FILE, s.toString().getBytes()); } catch (IOException e) { D.log("broker: " + FILE + ": " + e); }
    }
    /** The holders that are (still) installed. */
    private synchronized List<String> held(String role) {
        List<String> l = new ArrayList<>();
        for (String p : holders.getOrDefault(role, Collections.emptySet())) if (Broker.pm.byName.containsKey(p)) l.add(p);
        return l;
    }
    static void enforce(String p) {
        if (Am.checkComponentPermission(p, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("uid " + Binder.getCallingUid() + " does not have " + p);
    }
    static final String MANAGE = "android.permission.MANAGE_ROLE_HOLDERS", FROM_CONTROLLER = "com.android.permissioncontroller.permission.MANAGE_ROLES_FROM_CONTROLLER";
    interface Request { void on(IRoleController c, RemoteCallback cb) throws RemoteException; }
    /** RoleController: bound for the request. */
    private void controller(String role, RemoteCallback cb, Request q) {
        synchronized (this) { if (!names.contains(role)) { fail(cb); return; } }
        long id = Binder.clearCallingIdentity();
        try {
            android.app.IServiceConnection[] c = new android.app.IServiceConnection[1];
            c[0] = new android.app.IServiceConnection.Stub() {
                public void connected(ComponentName n, IBinder b, android.app.IBinderSession session, boolean dead) {
                    if (b == null) return;
                    // RoleControllerManager: KEY_RESULT, KEY_EXCEPTION of the controller to RoleManager's result (null: failed)
                    try { q.on(IRoleController.Stub.asInterface(b), new RemoteCallback(r -> {
                        ActiveServices.unbind(c[0]);
                        Object x = r == null ? null : r.getSerializable("android.app.role.RoleControllerManager.key.EXCEPTION");
                        if (x instanceof Throwable) D.log("broker: role controller: " + android.util.Log.getStackTraceString((Throwable) x));
                        if (cb != null) cb.sendResult(r != null && r.getBoolean("android.app.role.RoleControllerManager.key.RESULT") ? android.os.Bundle.EMPTY : null);
                    })); }
                    catch (RemoteException e) { D.log("broker: role controller: " + e); fail(cb); }
                }
            };
            if (ActiveServices.bind(CONTROLLER, null, c[0], android.content.Context.BIND_AUTO_CREATE, null, "android", android.os.Process.SYSTEM_UID, android.os.Process.myPid()) <= 0) fail(cb);
        } finally { Binder.restoreCallingIdentity(id); }
    }

    /** RoleShellCommand (`cmd role`): the role holders, as there; --user 0 only. */
    @Override public void onShellCommand(java.io.FileDescriptor in, java.io.FileDescriptor out, java.io.FileDescriptor err, String[] a,
            android.os.ShellCallback sc, android.os.ResultReceiver rr) {
        new ShellCmd() {
            int user() { String o = getNextOption(); return o != null && o.equals("--user") ? Integer.parseInt(getNextArgRequired()) : 0; }
            int flags() { String f = getNextArg(); return f == null ? 0 : Integer.parseInt(f); }
            /** CallbackFuture.waitForResult */
            int await(java.util.function.Consumer<RemoteCallback> call) throws Exception {
                java.util.concurrent.CompletableFuture<android.os.Bundle> done = new java.util.concurrent.CompletableFuture<>();
                call.accept(new RemoteCallback(done::complete));
                if (done.get(5, java.util.concurrent.TimeUnit.SECONDS) != null) return 0;
                getErrPrintWriter().println("Error: see logcat"); return -1;
            }
            @Override public int onCommand(String cmd) {
                if (cmd == null) return handleDefaultCommands(cmd);
                try {
                    switch (cmd) {
                        case "get-role-holders": { int u = user(); getOutPrintWriter().println(String.join(";", getRoleHoldersAsUser(getNextArgRequired(), u))); return 0; }
                        case "add-role-holder": { int u = user(); String r = getNextArgRequired(), p = getNextArgRequired(); int f = flags(); return await(cb -> addRoleHolderAsUser(r, p, f, u, cb)); }
                        case "remove-role-holder": { int u = user(); String r = getNextArgRequired(), p = getNextArgRequired(); int f = flags(); return await(cb -> removeRoleHolderAsUser(r, p, f, u, cb)); }
                        case "clear-role-holders": { int u = user(); String r = getNextArgRequired(); int f = flags(); return await(cb -> clearRoleHoldersAsUser(r, f, u, cb)); }
                        case "set-bypassing-role-qualification": setBypassingRoleQualification(Boolean.parseBoolean(getNextArgRequired())); return 0;
                        default: return unknown(cmd, "get-role-holders add-role-holder remove-role-holder clear-role-holders set-bypassing-role-qualification");
                    }
                } catch (RuntimeException e) { throw e; } catch (Exception e) { getErrPrintWriter().println("Error: " + e); return -1; }
            }
        }.run(this, in, out, err, a, sc, rr);
    }

    @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    static void user(int u) { if (u != 0) throw new IllegalArgumentException("unknown user " + u); }   // one user
    static void fail(RemoteCallback cb) { if (cb != null) cb.sendResult(null); }                     // RoleManager: null = failed

    public synchronized boolean isRoleAvailableAsUser(String role, int u) { user(u); return names.contains(role); }
    public synchronized boolean isRoleHeldAsUser(String role, String pkg, int u) {
        user(u); return held(role).contains(pkg);
    }
    public synchronized List<String> getRoleHoldersAsUser(String role, int u) {
        user(u); enforce(MANAGE); return held(role);
    }
    public void addRoleHolderAsUser(String role, String pkg, int flags, int u, RemoteCallback cb) { Broker.who("role.addRoleHolder"); user(u); enforce(MANAGE); controller(role, cb, (c, r) -> c.onAddRoleHolder(role, pkg, flags, r)); }
    public void removeRoleHolderAsUser(String role, String pkg, int flags, int u, RemoteCallback cb) { user(u); enforce(MANAGE); controller(role, cb, (c, r) -> c.onRemoveRoleHolder(role, pkg, flags, r)); }
    public void clearRoleHoldersAsUser(String role, int flags, int u, RemoteCallback cb) { user(u); enforce(MANAGE); controller(role, cb, (c, r) -> c.onClearRoleHolders(role, flags, r)); }
    public String getDefaultApplicationAsUser(String role, int u) { user(u); enforce("android.permission.MANAGE_DEFAULT_APPLICATIONS"); return first(role); }
    public void setDefaultApplicationAsUser(String role, String pkg, int flags, int u, RemoteCallback cb) {
        user(u); enforce("android.permission.MANAGE_DEFAULT_APPLICATIONS");
        controller(role, cb, (c, r) -> { if (pkg != null) c.onAddRoleHolder(role, pkg, flags, r); else c.onClearRoleHolders(role, flags, r); });
    }
    public int getActiveUserForRoleAsUser(String role, int u) { user(u); return u; }
    public void setActiveUserForRoleAsUser(String role, int active, int flags, int u) { user(u); }
    public synchronized void addOnRoleHoldersChangedListenerAsUser(IOnRoleHoldersChangedListener l, int u) { listeners.add(l); }
    public synchronized void removeOnRoleHoldersChangedListenerAsUser(IOnRoleHoldersChangedListener l, int u) {
        listeners.removeIf(x -> x.asBinder() == l.asBinder());
    }
    public synchronized boolean isBypassingRoleQualification() { return bypassQualification; }
    public synchronized void setBypassingRoleQualification(boolean b) { bypassQualification = b; }
    public synchronized boolean isRoleFallbackEnabledAsUser(String role, int u) { user(u); return !fallbackDisabled.contains(role); }
    public synchronized void setRoleFallbackEnabledAsUser(String role, boolean on, int u) {
        user(u); if (on) fallbackDisabled.remove(role); else fallbackDisabled.add(role);
    }
    public synchronized void setRoleNamesFromControllerAsUser(List<String> l, int u) { user(u); enforce(FROM_CONTROLLER); }   // they are fixed (Roles())
    public synchronized boolean addRoleHolderFromControllerAsUser(String role, String pkg, int u) {
        user(u); enforce(FROM_CONTROLLER);
        if (!names.contains(role)) return false;
        boolean n = holders.computeIfAbsent(role, x -> new LinkedHashSet<>()).add(pkg);
        if (n) changed(role);
        return true;
    }
    public synchronized boolean removeRoleHolderFromControllerAsUser(String role, String pkg, int u) {
        user(u); enforce(FROM_CONTROLLER);
        Set<String> h = holders.get(role);
        if (h != null && h.remove(pkg)) changed(role);
        return h != null;
    }
    private void changed(String role) {
        save();
        D.log("broker: role " + role + " " + holders.get(role));
        for (IOnRoleHoldersChangedListener l : listeners) try { l.onRoleHoldersChanged(role, 0); } catch (RemoteException e) { /* gone */ }
    }
    public synchronized List<String> getHeldRolesFromControllerAsUser(String pkg, int u) {
        user(u); enforce(FROM_CONTROLLER);
        List<String> l = new ArrayList<>();
        for (String r : holders.keySet()) if (held(r).contains(pkg)) l.add(r);
        return l;
    }
    public String getBrowserRoleHolder(int u) { return first("android.app.role.BROWSER"); }
    public boolean setBrowserRoleHolder(String pkg, int u) { return false; }
    public String getSmsRoleHolder(int u) { return first("android.app.role.SMS"); }
    public String getEmergencyRoleHolder(int u) { return first("android.app.role.EMERGENCY"); }
    String first(String role) { List<String> h = held(role); return h.isEmpty() ? null : h.get(0); }
    public synchronized boolean isRoleVisibleAsUser(String role, int u) { user(u); return names.contains(role); }
    public synchronized boolean isApplicationVisibleForRoleAsUser(String role, String pkg, int u) { user(u); return false; }
    public synchronized List<String> getDefaultHoldersForTestAsUser(String role, int u) {
        user(u); return new ArrayList<>(defaultHoldersForTest.getOrDefault(role, Collections.emptyList()));
    }
    public synchronized void setDefaultHoldersForTestAsUser(String role, List<String> l, int u) { user(u); defaultHoldersForTest.put(role, new ArrayList<>(l)); }
    public synchronized boolean isRoleVisibleForTestAsUser(String role, int u) { user(u); return visibleForTest.contains(role); }
    public synchronized void setRoleVisibleForTestAsUser(String role, boolean v, int u) { user(u); if (v) visibleForTest.add(role); else visibleForTest.remove(role); }
}
