package ahl;

import android.Manifest;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.os.Binder;
import android.os.Process;
import android.os.RemoteException;
import android.os.UserHandle;
import android.permission.IOnPermissionsChangeListener;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.*;

/**
 * Runtime permission state as the permission service keeps it (frameworks/base/services/permission, PermissionService
 * and AppIdPermissionPolicy, A16): grant/revoke by the holders of GRANT/REVOKE_RUNTIME_PERMISSIONS (PermissionController),
 * the public permission flags (PackageManager.FLAG_PERMISSION_*) per package and permission, listeners told per uid.
 * Persisted in /data/system/runtime-permissions.txt (the broker's data; AOSP: runtime-permissions.xml of the permission
 * module) as "PACKAGE PERMISSION granted|denied FLAGS": it survives a restart and overrides the registry's install-time
 * decision (packages.conf PERMISSION=granted|denied, as `pm install -g` / the installer's choice) of that permission.
 * Only the default device (no virtual devices), user 0.
 */
final class RuntimePermissions {
    static final String FILE = "/data/system/runtime-permissions.txt";
    /** PermissionService.UNREQUESTABLE_MASK */
    static final int UNREQUESTABLE = PackageManager.FLAG_PERMISSION_APPLY_RESTRICTION | PackageManager.FLAG_PERMISSION_SYSTEM_FIXED
            | PackageManager.FLAG_PERMISSION_POLICY_FIXED | PackageManager.FLAG_PERMISSION_USER_FIXED;

    final Pm pm;
    final Map<String, Map<String, Integer>> flags = new HashMap<>();   // package -> permission -> flags
    final Map<String, Map<String, Boolean>> decided = new HashMap<>(); // package -> permission -> granted (persisted)
    final List<IOnPermissionsChangeListener> listeners = new ArrayList<>();

    RuntimePermissions(Pm pm) { this.pm = pm; }

    static boolean isRuntime(PermissionInfo i) { return i != null && i.getProtection() == PermissionInfo.PROTECTION_DANGEROUS; }
    /** Signature spoofing only for microG, as on LineageOS: no other package gets FAKE_PACKAGE_SIGNATURE, not even by a decision. */
    static boolean mayHold(Pm.Pkg k, String perm) { return !perm.equals(Pm.FAKE_PACKAGE_SIGNATURE) || Pm.isMicrogSigned(k); }

    /** After Pm.load: the persisted state over the registry's. */
    synchronized void load() {
        if (!new File(FILE).exists()) return;
        int n = 0;
        try {
            for (String l : Files.readAllLines(Paths.get(FILE))) {
                String[] f = l.trim().split("\\s+");
                if (f.length != 4 || f[0].startsWith("#")) continue;
                Pm.Pkg k = pm.byName.get(f[0]);
                if (k == null ? !pm.kept.containsKey(f[0]) : !k.p.requestedPermissions.contains(f[1])) continue;   // uninstalled, or no longer requested
                boolean g = f[2].equals("granted") && (k == null || mayHold(k, f[1]));
                decided.computeIfAbsent(f[0], x -> new HashMap<>()).put(f[1], g);
                flags.computeIfAbsent(f[0], x -> new HashMap<>()).put(f[1], Integer.parseInt(f[3]));
                if (k == null) continue;   // its data is kept
                if (g) k.granted.add(f[1]); else k.granted.remove(f[1]);
                n++;
            }
        } catch (java.io.IOException | RuntimeException e) { D.log("broker: " + FILE + " not read: " + e); return; }
        D.log("broker: runtime permissions: " + n + " entries from " + FILE);
    }

    /** Package removed: its decisions and flags go (PermissionManagerService onPackageRemoved). */
    synchronized void forget(String pkg) {
        decided.remove(pkg); flags.remove(pkg);
        save();
    }

    /** PermissionManagerService.resetRuntimePermissions: as after the install. */
    void reset(Pm.Pkg k) {
        synchronized (this) {
            decided.remove(k.name); flags.remove(k.name);
            for (String r : k.p.requestedPermissions)
                if (isRuntime(pm.permissionInfo(r, 0))) { if (pm.grantedAtInstall(k, r, k.runtime)) k.granted.add(r); else k.granted.remove(r); }
        }
        save();
        notifyUid(k.uid);
    }

    /** Atomic rewrite (temporary file + rename), as AtomicFile. */
    synchronized void save() {
        StringBuilder sb = new StringBuilder("# PACKAGE PERMISSION granted|denied FLAGS (broker: runtime permission state)\n");
        Set<String> pkgs = new TreeSet<>(decided.keySet()); pkgs.addAll(flags.keySet());
        for (String p : pkgs) {
            Pm.Pkg k = pm.byName.get(p);
            if (k == null && !pm.kept.containsKey(p)) continue;
            Set<String> perms = new TreeSet<>(decided.getOrDefault(p, Collections.emptyMap()).keySet());
            perms.addAll(flags.getOrDefault(p, Collections.emptyMap()).keySet());
            for (String perm : perms)
                sb.append(p).append(' ').append(perm).append(' ').append((k != null ? k.granted.contains(perm) : decided.getOrDefault(p, Collections.emptyMap()).getOrDefault(perm, false)) ? "granted" : "denied").append(' ')
                        .append(flags(p, perm)).append('\n');
        }
        try {
            Path f = Paths.get(FILE), t = Paths.get(FILE + ".tmp");
            Files.createDirectories(f.getParent());
            Files.write(t, sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Files.move(t, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.io.IOException e) { D.log("broker: " + FILE + " not written: " + e); }
    }

    synchronized int flags(String pkg, String perm) { return flags.getOrDefault(pkg, Collections.emptyMap()).getOrDefault(perm, 0); }

    static void enforce(String perm, String method) {
        int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
        if (Am.checkComponentPermission(perm, pid, uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException(method + ": neither user " + uid + " nor current process has " + perm + ".");
    }
    static void user(int userId) { if (userId != 0) throw new IllegalArgumentException("unknown user " + userId); }
    /** PermissionService: a user that does not exist (also USER_CURRENT, which it does not resolve) is logged and the call
     *  does nothing (userManagerInternal.exists). */
    static boolean exists(int userId, String method) {
        if (userId == 0) return true;
        D.log("broker: " + method + ": Unknown user " + userId);
        return false;
    }

    /** PermissionService.setRuntimePermissionGranted: a runtime permission the package requests; policy- and
     *  system-fixed ones only with ADJUST_RUNTIME_PERMISSIONS_POLICY / by the system. */
    void setGranted(String pkg, String perm, boolean grant, int userId) {
        String method = grant ? "grantRuntimePermission" : "revokeRuntimePermission";
        if (!exists(userId, method)) return;
        enforce(grant ? Manifest.permission.GRANT_RUNTIME_PERMISSIONS : Manifest.permission.REVOKE_RUNTIME_PERMISSIONS, method);
        Pm.Pkg k = pm.byName.get(pkg);
        if (k == null) { D.log("broker: " + method + ": unknown package " + pkg); return; }
        PermissionInfo i = pm.permissionInfo(perm, 0);
        if (i == null) throw new IllegalArgumentException("Unknown permission " + perm);
        // development permissions (PROTECTION_FLAG_DEVELOPMENT) the shell grants and revokes too, as install-time ones
        // ... and role permissions (PROTECTION_FLAG_ROLE) the permission controller grants to role holders
        // (PermissionManagerServiceImpl.mayManageRolePermission: the caller is the PermissionController package)
        boolean role = (i.protectionLevel & PermissionInfo.PROTECTION_FLAG_ROLE) != 0 && pm.byUid.get(Binder.getCallingUid()) != null
                && "com.android.permissioncontroller".equals(pm.byUid.get(Binder.getCallingUid()).name);
        if (!isRuntime(i) && (i.protectionLevel & PermissionInfo.PROTECTION_FLAG_DEVELOPMENT) == 0 && !role)
            throw new SecurityException("Permission " + perm + " requested by " + pkg + " is not a changeable permission type");
        if (!k.p.requestedPermissions.contains(perm)) throw new SecurityException("Package " + pkg + " has not requested permission " + perm);
        if (grant && !mayHold(k, perm)) throw new SecurityException(method + ": only microG may hold " + perm + ", not " + pkg);
        int f = flags(pkg, perm);
        if ((f & PackageManager.FLAG_PERMISSION_SYSTEM_FIXED) != 0) throw new SecurityException(method + ": cannot change system-fixed permission " + perm + " of " + pkg);
        if ((f & PackageManager.FLAG_PERMISSION_POLICY_FIXED) != 0) {
            int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
            if (Am.checkComponentPermission(Manifest.permission.ADJUST_RUNTIME_PERMISSIONS_POLICY, pid, uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException(method + ": cannot change policy-fixed permission " + perm + " of " + pkg);
        }
        boolean changed;
        synchronized (this) {
            changed = grant ? k.granted.add(perm) : k.granted.remove(perm);
            decided.computeIfAbsent(pkg, x -> new HashMap<>()).put(perm, grant);
        }
        save();
        D.log("broker: " + (grant ? "granted " : "revoked ") + perm + " to " + pkg + " uid " + k.uid + " by uid " + Binder.getCallingUid()
                + (changed ? "" : " (unchanged)"));
        if (changed) notifyUid(k.uid);
        // PermissionService: a process that had a runtime permission does not live on without it; a development permission
        // is revoked as an install-time one (onInstallPermissionRevoked), the app lives on
        if (changed && !grant && isRuntime(i)) Zygote.IDLE.execute(() -> Am.killUid(k.uid, "permissions revoked"));
    }

    /** PermissionService.updatePermissionFlags: the caller needs GRANT or REVOKE_RUNTIME_PERMISSIONS; system flags only
     *  by the system (PermissionController counts as such here: it is the package that holds both). */
    void updateFlags(String pkg, String perm, int mask, int values, int userId) {
        if (!exists(userId, "updatePermissionFlags")) return;
        int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
        if (Am.checkComponentPermission(Manifest.permission.GRANT_RUNTIME_PERMISSIONS, pid, uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED
                && Am.checkComponentPermission(Manifest.permission.REVOKE_RUNTIME_PERMISSIONS, pid, uid, 0, -1, true) != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("updatePermissionFlags requires " + Manifest.permission.GRANT_RUNTIME_PERMISSIONS + " or "
                    + Manifest.permission.REVOKE_RUNTIME_PERMISSIONS);
        Pm.Pkg k = pm.byName.get(pkg);
        if (k == null || !k.p.requestedPermissions.contains(perm)) return;   // AOSP: logged, ignored
        boolean changed;
        synchronized (this) {
            int old = flags(pkg, perm), now = (old & ~mask) | (values & mask);
            changed = now != old;
            if (changed) flags.computeIfAbsent(pkg, x -> new HashMap<>()).put(perm, now);
        }
        if (changed) { save(); notifyUid(k.uid); }
    }

    void updateFlagsForAllApps(int mask, int values, int userId) {
        if (!exists(userId, "updatePermissionFlagsForAllApps")) return;
        for (Pm.Pkg k : new ArrayList<>(pm.byName.values()))
            for (String perm : k.p.requestedPermissions) if (isRuntime(pm.permissionInfo(perm, 0))) updateFlags(k.name, perm, mask, values, userId);
    }

    /** PermissionService.getPermissionFlags: callers with GRANT/REVOKE_RUNTIME_PERMISSIONS or GET_RUNTIME_PERMISSIONS. */
    int getFlags(String pkg, String perm, int userId) {
        if (!exists(userId, "getPermissionFlags")) return 0;
        int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
        boolean may = false;
        for (String p : new String[] {Manifest.permission.GRANT_RUNTIME_PERMISSIONS, Manifest.permission.REVOKE_RUNTIME_PERMISSIONS,
                Manifest.permission.GET_RUNTIME_PERMISSIONS})
            may |= Am.checkComponentPermission(p, pid, uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED;
        if (!may) throw new SecurityException("getPermissionFlags requires " + Manifest.permission.GRANT_RUNTIME_PERMISSIONS + ", "
                + Manifest.permission.REVOKE_RUNTIME_PERMISSIONS + " or " + Manifest.permission.GET_RUNTIME_PERMISSIONS);
        return pm.byName.containsKey(pkg) ? flags(pkg, perm) : 0;
    }

    /** PermissionService.shouldShowRequestPermissionRationale: only for the caller's own package; not granted, not
     *  fixed, and the user has decided before (USER_SET). */
    boolean shouldShowRationale(String pkg, String perm, int userId) {
        if (!exists(userId, "shouldShowRequestPermissionRationale")) return false;
        Pm.Pkg k = pm.byName.get(pkg);
        if (k == null || UserHandle.getAppId(Binder.getCallingUid()) != k.uid || k.granted.contains(perm)) return false;
        int f = flags(pkg, perm);
        if ((f & UNREQUESTABLE) != 0) return false;
        return (f & PackageManager.FLAG_PERMISSION_USER_SET) != 0;
    }

    synchronized void addListener(IOnPermissionsChangeListener l) { listeners.add(l); }
    synchronized void removeListener(IOnPermissionsChangeListener l) { listeners.removeIf(x -> x.asBinder() == l.asBinder()); }

    void notifyUid(int uid) {
        List<IOnPermissionsChangeListener> l;
        synchronized (this) { l = new ArrayList<>(listeners); }
        for (IOnPermissionsChangeListener x : l) {
            try { x.onPermissionsChanged(uid, android.companion.virtual.VirtualDeviceManager.PERSISTENT_DEVICE_ID_DEFAULT); }
            catch (RemoteException e) { removeListener(x); }
        }
    }
}
