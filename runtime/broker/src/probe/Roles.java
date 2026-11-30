package probe;

import android.app.role.IOnRoleHoldersChangedListener;
import android.os.Binder;
import android.os.RemoteCallback;
import java.util.*;

/**
 * RoleManager ("role", RoleService of the permission module) as it answers before the role controller has granted any
 * default role: the role names and holders are only what the controller (PermissionController's RoleControllerService)
 * sets through the *FromController calls, which nobody calls here (roles are default apps for dialer, SMS, home, browser,
 * assistant: no desktop counterpart yet). So no role is available or held, adding a holder fails (callback without a
 * result, as RoleService reports a failed RoleController request), the test-only state is kept as RoleUserState keeps it.
 * State in memory only (RoleService: roles.xml through RolesPersistence; nothing is held, nothing to persist).
 */
final class Roles extends android.app.role.IRoleManager.Stub {
    final Set<String> names = new HashSet<>();                       // RoleUserState.mRoles keys
    final Map<String, Set<String>> holders = new HashMap<>();        // RoleUserState.mRoles
    final Map<String, List<String>> defaultHoldersForTest = new HashMap<>();
    final Set<String> visibleForTest = new HashSet<>(), fallbackDisabled = new HashSet<>();
    final List<IOnRoleHoldersChangedListener> listeners = new ArrayList<>();
    boolean bypassQualification;

    @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    static void user(int u) { if (u != 0) throw new IllegalArgumentException("unknown user " + u); }   // one user
    static void fail(RemoteCallback cb) { if (cb != null) cb.sendResult(null); }                     // RoleManager: null = failed

    public synchronized boolean isRoleAvailableAsUser(String role, int u) { user(u); return names.contains(role); }
    public synchronized boolean isRoleHeldAsUser(String role, String pkg, int u) {
        user(u); Set<String> h = holders.get(role); return h != null && h.contains(pkg);
    }
    public synchronized List<String> getRoleHoldersAsUser(String role, int u) {
        user(u); Set<String> h = holders.get(role); return h == null ? new ArrayList<>() : new ArrayList<>(h);
    }
    public void addRoleHolderAsUser(String role, String pkg, int flags, int u, RemoteCallback cb) { Broker.who("role.addRoleHolder"); fail(cb); }
    public void removeRoleHolderAsUser(String role, String pkg, int flags, int u, RemoteCallback cb) { fail(cb); }
    public void clearRoleHoldersAsUser(String role, int flags, int u, RemoteCallback cb) { fail(cb); }
    public String getDefaultApplicationAsUser(String role, int u) { user(u); return null; }
    public void setDefaultApplicationAsUser(String role, String pkg, int flags, int u, RemoteCallback cb) { fail(cb); }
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
    public synchronized void setRoleNamesFromControllerAsUser(List<String> l, int u) { user(u); names.clear(); names.addAll(l); holders.keySet().retainAll(names); }
    public synchronized boolean addRoleHolderFromControllerAsUser(String role, String pkg, int u) {
        user(u); if (!names.contains(role)) return false; holders.computeIfAbsent(role, x -> new LinkedHashSet<>()).add(pkg); return true;
    }
    public synchronized boolean removeRoleHolderFromControllerAsUser(String role, String pkg, int u) {
        user(u); Set<String> h = holders.get(role); return h != null && h.remove(pkg);
    }
    public synchronized List<String> getHeldRolesFromControllerAsUser(String pkg, int u) {
        user(u); List<String> l = new ArrayList<>();
        for (Map.Entry<String, Set<String>> e : holders.entrySet()) if (e.getValue().contains(pkg)) l.add(e.getKey());
        return l;
    }
    public String getBrowserRoleHolder(int u) { return first("android.app.role.BROWSER"); }
    public boolean setBrowserRoleHolder(String pkg, int u) { return false; }
    public String getSmsRoleHolder(int u) { return first("android.app.role.SMS"); }
    public String getEmergencyRoleHolder(int u) { return first("android.app.role.EMERGENCY"); }
    synchronized String first(String role) { Set<String> h = holders.get(role); return h == null || h.isEmpty() ? null : h.iterator().next(); }
    public synchronized boolean isRoleVisibleAsUser(String role, int u) { user(u); return names.contains(role); }
    public synchronized boolean isApplicationVisibleForRoleAsUser(String role, String pkg, int u) { user(u); return false; }
    public synchronized List<String> getDefaultHoldersForTestAsUser(String role, int u) {
        user(u); return new ArrayList<>(defaultHoldersForTest.getOrDefault(role, Collections.emptyList()));
    }
    public synchronized void setDefaultHoldersForTestAsUser(String role, List<String> l, int u) { user(u); defaultHoldersForTest.put(role, new ArrayList<>(l)); }
    public synchronized boolean isRoleVisibleForTestAsUser(String role, int u) { user(u); return visibleForTest.contains(role); }
    public synchronized void setRoleVisibleForTestAsUser(String role, boolean v, int u) { user(u); if (v) visibleForTest.add(role); else visibleForTest.remove(role); }
}
