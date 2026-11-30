package probe;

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
 * RoleManager ("role", RoleService of the permission module). Of the roles only SMS has a counterpart here: the default SMS
 * app, if the desktop's modem has messaging. Who holds it is the user's choice in the unchanged PermissionController
 * (RequestRoleActivity); its RoleControllerService checks the app, grants permissions and app ops and says so through the
 * *FromController calls. No role is granted by default; no other is available or held (adding a holder fails, callback
 * without a result). The holders are kept in /data/system/roles; the test-only state is kept as RoleUserState keeps it.
 */
final class Roles extends android.app.role.IRoleManager.Stub {
    final Set<String> names = new HashSet<>();                       // RoleUserState.mRoles keys
    final Map<String, Set<String>> holders = new HashMap<>();        // RoleUserState.mRoles
    final Map<String, List<String>> defaultHoldersForTest = new HashMap<>();
    final Set<String> visibleForTest = new HashSet<>(), fallbackDisabled = new HashSet<>();
    final List<IOnRoleHoldersChangedListener> listeners = new ArrayList<>();
    boolean bypassQualification;
    static final String SMS = "android.app.role.SMS";
    private static final Path FILE = Paths.get("/data/system/roles");   // "ROLE PACKAGE"
    private static final Intent CONTROLLER = new Intent("android.app.role.RoleControllerService").setPackage("com.android.permissioncontroller");

    Roles() {
        if (Broker.pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TELEPHONY_MESSAGING, 0)) names.add(SMS);
        try { if (Files.exists(FILE)) for (String l : Files.readAllLines(FILE)) { String[] f = l.split(" "); if (names.contains(f[0])) holders.computeIfAbsent(f[0], x -> new LinkedHashSet<>()).add(f[1]); } }
        catch (IOException e) { D.log("broker: " + FILE + ": " + e); }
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
                    try { q.on(IRoleController.Stub.asInterface(b), new RemoteCallback(r -> { ActiveServices.unbind(c[0]); if (cb != null) cb.sendResult(r); })); }
                    catch (RemoteException e) { D.log("broker: role controller: " + e); fail(cb); }
                }
            };
            if (ActiveServices.bind(CONTROLLER, null, c[0], android.content.Context.BIND_AUTO_CREATE, null, "android", android.os.Process.SYSTEM_UID, android.os.Process.myPid()) <= 0) fail(cb);
        } finally { Binder.restoreCallingIdentity(id); }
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
