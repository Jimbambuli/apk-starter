package ahl;

import android.content.Intent;
import android.content.UriPermission;
import android.content.pm.PackageManager;
import android.content.pm.ParceledListSlice;
import android.content.pm.ProviderInfo;
import android.net.Uri;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import java.util.ArrayList;
import java.util.List;

/**
 * UriGrantsManagerService ("uri_grants") and the URI part of ActivityManagerService: an app passes access to a content
 * Uri of a provider it may use to another app with FLAG_GRANT_READ/WRITE_URI_PERMISSION on an Intent (activity
 * result, startActivity). As AOSP checkGrantUriPermission: the provider must allow grants (android:grantUriPermissions
 * or a matching grant-uri-permission pattern) and the granting uid must have that access itself (the provider's owner,
 * its read/write permission, or a grant). checkUriPermission answers from the grants. A grant made with
 * FLAG_GRANT_PERSISTABLE_URI_PERMISSION survives in /data/system/urigrants.txt once the target took it
 * (takePersistableUriPermission). Exact Uris and FLAG_GRANT_PREFIX_URI_PERMISSION prefixes; user 0 only.
 */
final class UriGrants extends android.app.IUriGrantsManager.Stub {
    static final int RW = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    static final class Grant {
        int uid; String pkg; Uri uri; boolean prefix; int modes, persistable, persisted; long time;
        IBinder owner;   // UriPermissionOwner of the grant (newUriPermissionOwner), null: from an intent
        boolean covers(Uri u) {
            if (uri.equals(u)) return true;
            if (!prefix || !java.util.Objects.equals(uri.getAuthority(), u.getAuthority())) return false;
            List<String> a = uri.getPathSegments(), b = u.getPathSegments();
            return b.size() >= a.size() && b.subList(0, a.size()).equals(a);
        }
    }
    static final List<Grant> GRANTS = new ArrayList<>();
    static final String FILE = "/data/system/urigrants.txt";

    UriGrants() { load(); }   // the Stub of this AIDL has no PermissionEnforcer constructor
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    /** AMS.checkUriPermission: root and system always, else a grant of the uid that covers uri with all of mode. */
    static int check(Uri uri, int uid, int mode) {
        int app = android.os.UserHandle.getAppId(uid);
        if (app == android.os.Process.ROOT_UID || app == android.os.Process.SYSTEM_UID) return PackageManager.PERMISSION_GRANTED;
        mode &= RW;
        synchronized (GRANTS) {
            int have = 0;
            for (Grant g : GRANTS) if (g.uid == uid && g.covers(uri)) have |= g.modes;
            return mode != 0 && (have & mode) == mode ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
        }
    }

    /** removeUriPermissionsForPackage: the package's own grants and those to its providers (also when its data goes). */
    static void forget(String pkg, int uid) {
        synchronized (GRANTS) { if (GRANTS.removeIf(g -> g.uid == uid || ownerUid(g.uri) == uid)) save(); }
    }

    /** As UriGrantsManagerService.checkAuthorityGrants: uid holds a grant for a Uri of the authority. */
    static boolean hasAuthorityGrant(int uid, String auth) {
        synchronized (GRANTS) {
            for (Grant g : GRANTS) if (g.uid == uid && auth.equals(g.uri.getAuthority())) return true;
        }
        return false;
    }

    /** Whether uid may use uri of provider pi itself (owner, provider permission, or a grant): may it pass it on. */
    static boolean hasAccess(ProviderInfo pi, Uri uri, int uid, int mode) { return holds(pi, uri, uid, mode) || check(uri, uid, mode) == PackageManager.PERMISSION_GRANTED; }
    /** UriGrantsManagerService.checkHoldingPermissionsInternalUnlocked: the owner, or the provider's read/write permission, or
     *  the permission of a <path-permission> that matches uri (not a grant). A path permission the uid does not hold takes
     *  away the provider's default access (without a provider permission). */
    static boolean holds(ProviderInfo pi, Uri uri, int uid, int mode) {
        if (pi.applicationInfo.uid == uid) return true;
        if (!pi.exported) return false;
        boolean readMet = (mode & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0, writeMet = (mode & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == 0;
        boolean defaultRead = pi.readPermission == null, defaultWrite = pi.writePermission == null;
        if (!readMet && pi.readPermission != null && granted(pi.readPermission, uid)) readMet = true;
        if (!writeMet && pi.writePermission != null && granted(pi.writePermission, uid)) writeMet = true;
        android.content.pm.PathPermission[] pps = pi.pathPermissions;
        if (pps != null) {
            String path = uri.getPath();
            for (int i = pps.length - 1; i >= 0 && (!readMet || !writeMet); i--) {
                android.content.pm.PathPermission pp = pps[i];
                if (!pp.match(path)) continue;
                if (!readMet && pp.getReadPermission() != null) { if (granted(pp.getReadPermission(), uid)) readMet = true; else defaultRead = false; }
                if (!writeMet && pp.getWritePermission() != null) { if (granted(pp.getWritePermission(), uid)) writeMet = true; else defaultWrite = false; }
            }
        }
        return (readMet || defaultRead) && (writeMet || defaultWrite);
    }
    private static boolean granted(String p, int uid) { return Am.checkComponentPermission(p, -1, uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED; }

    /** As UriGrantsManagerService.checkGrantUriPermissionFromIntent + grantUriPermissionUncheckedFromIntent: the data
     *  Uri and ClipData Uris of intent, from fromUid to the target package. Content Uris only; refused grants are logged. */
    static void grantFromIntent(int fromUid, Intent intent, int toUid, String toPkg) {
        if (intent == null) return;
        int mode = intent.getFlags() & RW;
        if (mode == 0) return;
        List<Uri> uris = new ArrayList<>();
        if (intent.getData() != null) uris.add(intent.getData());
        android.content.ClipData c = intent.getClipData();
        if (c != null) for (int i = 0; i < c.getItemCount(); i++) if (c.getItemAt(i).getUri() != null) uris.add(c.getItemAt(i).getUri());
        for (Uri u : uris) if ("content".equals(u.getScheme())) grant(fromUid, u, intent.getFlags(), toUid, toPkg, null);
    }

    /** One content Uri from fromUid to the target (checkGrantUriPermissionUnlocked + grantUriPermissionUnchecked), with the
     *  owner of the grant (null: none); false if refused. */
    static boolean grant(int fromUid, Uri u, int flags, int toUid, String toPkg, IBinder owner) {
        int mode = flags & RW;
        ProviderInfo pi = Am.pm.resolveContentProvider(u.getAuthority(), PackageManager.GET_URI_PERMISSION_PATTERNS, 0);
        if (pi == null) { D.log("broker: uri grant " + u + ": no provider"); return false; }
        if (pi.applicationInfo.uid == toUid) return true;   // the owner has access anyway
        if (!allowsGrants(pi, u)) { D.log("broker: uri grant " + u + " refused: provider " + pi.name + " does not allow grants"); return false; }
        if (!hasAccess(pi, u, fromUid, mode)) { D.log("broker: uri grant " + u + " refused: uid " + fromUid + " has no access"); return false; }
        synchronized (GRANTS) {
            boolean prefix = (flags & Intent.FLAG_GRANT_PREFIX_URI_PERMISSION) != 0;
            Grant g = find(toUid, u, prefix, owner);
            if (g == null) { g = new Grant(); g.uid = toUid; g.pkg = toPkg; g.uri = u; g.prefix = prefix; g.owner = owner; GRANTS.add(g); }
            g.modes |= mode;
            if ((flags & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) g.persistable |= mode;
        }
        D.log("broker: uri grant " + u + " mode " + mode + " from uid " + fromUid + " to " + toPkg + " (uid " + toUid + ")");
        return true;
    }
    /** grantUriPermissions of the provider, or one of its grant-uri-permission patterns matches */
    static boolean allowsGrants(ProviderInfo pi, Uri u) {
        if (pi.grantUriPermissions) return true;
        if (pi.uriPermissionPatterns != null) for (android.os.PatternMatcher p : pi.uriPermissionPatterns) if (p.match(u.getPath())) return true;
        return false;
    }

    /** UriGrantsManagerInternal.checkGrantUriPermission: the uid of targetPkg if it needs a grant that callingUid may give,
     *  -1 if it needs none (a non-content Uri, or it has access itself); SecurityException if callingUid may not grant it. */
    static int checkGrant(int callingUid, String targetPkg, Uri u, int mode) {
        if (!"content".equals(u.getScheme())) return -1;
        Pm.Pkg k = targetPkg == null ? null : Am.pm.byName.get(targetPkg);
        int target = k == null ? -1 : k.uid;
        ProviderInfo pi = Am.pm.resolveContentProvider(u.getAuthority(), PackageManager.GET_URI_PERMISSION_PATTERNS, 0);
        if (pi == null) return -1;   // as there: no provider, nothing to grant
        if (target >= 0 && (holds(pi, u, target, mode) || check(u, target, mode) == PackageManager.PERMISSION_GRANTED)) return -1;
        if (!allowsGrants(pi, u) && pi.applicationInfo.uid != callingUid)
            throw new SecurityException("Provider " + pi.packageName + "/" + pi.name + " does not allow granting of Uri permissions (uri " + u.toSafeString() + ")");
        if (!hasAccess(pi, u, callingUid, mode))
            throw new SecurityException("UID " + callingUid + " does not have permission to " + u.toSafeString());
        return target;
    }

    /** The owners newUriPermissionOwner made (UriPermissionOwner's external tokens). */
    static final java.util.Set<IBinder> OWNERS = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    static IBinder newOwner(String name) {
        IBinder t = new Binder(name);
        synchronized (OWNERS) { OWNERS.add(t); }
        return t;
    }
    /** IUriGrantsManager.grantUriPermissionFromOwner (system only): a grant held by owner, ended with its revocation. */
    public void grantUriPermissionFromOwner(IBinder owner, int fromUid, String targetPkg, Uri uri, int mode, int sourceUserId, int targetUserId) {
        if (android.os.UserHandle.getAppId(Binder.getCallingUid()) != android.os.Process.SYSTEM_UID) throw new SecurityException("system only");
        synchronized (OWNERS) { if (!OWNERS.contains(owner)) throw new IllegalArgumentException("Unknown owner: " + owner); }
        Pm.Pkg k = Am.pm.byName.get(targetPkg);
        if (k == null || !"content".equals(uri.getScheme())) return;
        grant(fromUid, uri, mode, k.uid, targetPkg, owner);
    }
    /** UriGrantsManagerInternal.revokeUriPermissionFromOwner: the owner's grants of uri (null: all of them), for every target. */
    static void revokeOwner(IBinder owner, Uri uri, int mode) {
        int m = mode & RW;
        synchronized (GRANTS) {
            for (java.util.Iterator<Grant> i = GRANTS.iterator(); i.hasNext(); ) {
                Grant g = i.next();
                if (g.owner != owner || uri != null && !g.uri.equals(uri)) continue;
                g.modes &= ~m;
                if (g.modes == 0) i.remove();
            }
        }
    }

    /** UriGrantsManagerService.revokeUriPermission: a caller with access to the provider of uri revokes the grants of uri
     *  (and of Uris below it) to targetPkg (null: to every package); one without revokes only what it was given itself. */
    static void revoke(int callingUid, String targetPkg, Uri uri, int mode) {
        mode &= RW;
        ProviderInfo pi = Am.pm.resolveContentProvider(uri.getAuthority(), 0, 0);
        if (pi == null) { D.log("broker: revokeUriPermission: no provider for " + uri); return; }
        boolean owner = holds(pi, uri, callingUid, mode);
        List<String> base = uri.getPathSegments();
        synchronized (GRANTS) {
            boolean changed = false;
            for (java.util.Iterator<Grant> i = GRANTS.iterator(); i.hasNext(); ) {
                Grant g = i.next();
                if (!java.util.Objects.equals(g.uri.getAuthority(), uri.getAuthority())) continue;
                List<String> p = g.uri.getPathSegments();
                if (p.size() < base.size() || !p.subList(0, base.size()).equals(base)) continue;
                if (owner ? targetPkg != null && !targetPkg.equals(g.pkg) : g.uid != callingUid) continue;
                g.modes &= ~mode; g.persistable &= ~mode; g.persisted &= ~mode;
                if (g.modes == 0) i.remove();
                changed = true;
            }
            if (changed) save();
        }
    }

    /** The grants of uri to uid that are not persistable end (the target is done with them). */
    static void end(int uid, Uri u) {
        synchronized (GRANTS) { GRANTS.removeIf(g -> g.uid == uid && g.uri.equals(u) && g.persistable == 0); }
    }
    static Grant find(int uid, Uri u, boolean prefix, IBinder owner) {
        for (Grant g : GRANTS) if (g.uid == uid && g.uri.equals(u) && g.prefix == prefix && g.owner == owner) return g;
        return null;
    }

    int callerOf(String pkg) {
        int uid = Binder.getCallingUid();
        Pm.Pkg k = Am.pm.forUid(uid);
        if (k == null || !k.name.equals(pkg)) throw new SecurityException("Package " + pkg + " does not belong to " + uid);
        return uid;
    }

    /** As takePersistableUriPermission: only what was granted persistable to the caller (exact or prefix grant). */
    public void takePersistableUriPermission(Uri uri, int modeFlags, String toPackage, int userId) {
        int uid = toPackage != null ? callerOf(toPackage) : Binder.getCallingUid();
        modeFlags &= RW;
        synchronized (GRANTS) {
            boolean done = false;
            for (Grant g : GRANTS)
                if (g.uid == uid && g.uri.equals(uri) && (g.persistable & modeFlags) == modeFlags) { g.persisted |= modeFlags; g.time = System.currentTimeMillis(); done = true; }
            if (!done) throw new SecurityException("No persistable permission grants found for UID " + uid + " and Uri " + uri.toSafeString());
            save();
        }
    }
    public void releasePersistableUriPermission(Uri uri, int modeFlags, String toPackage, int userId) {
        int uid = toPackage != null ? callerOf(toPackage) : Binder.getCallingUid();
        synchronized (GRANTS) {
            for (Grant g : GRANTS) if (g.uid == uid && g.uri.equals(uri)) { g.persisted &= ~modeFlags; g.modes &= ~modeFlags; }
            GRANTS.removeIf(g -> g.modes == 0);
            save();
        }
    }
    /** ContentResolver.getPersistedUriPermissions (incoming, persisted only) and getOutgoingPersistedUriPermissions. */
    public ParceledListSlice<UriPermission> getUriPermissions(String packageName, boolean incoming, boolean persistedOnly) {
        int uid = callerOf(packageName);
        List<UriPermission> r = new ArrayList<>();
        synchronized (GRANTS) {
            for (Grant g : GRANTS) {
                if (persistedOnly && g.persisted == 0) continue;
                boolean mine = incoming ? g.uid == uid : ownerUid(g.uri) == uid;
                if (mine) r.add(new UriPermission(g.uri, persistedOnly ? g.persisted : g.modes, g.time));
            }
        }
        return new ParceledListSlice<>(r);
    }
    static int ownerUid(Uri u) {
        ProviderInfo pi = Am.pm.resolveContentProvider(u.getAuthority(), 0, 0);
        return pi == null ? -1 : pi.applicationInfo.uid;
    }
    public void clearGrantedUriPermissions(String packageName, int userId) {
        Broker.who("uri_grants.clearGrantedUriPermissions");
        if (android.os.UserHandle.getAppId(Binder.getCallingUid()) != android.os.Process.SYSTEM_UID) throw new SecurityException("system only");
        synchronized (GRANTS) { GRANTS.removeIf(g -> g.pkg.equals(packageName)); save(); }
    }

    // ---------------------------------------------------------------- persisted grants (taken ones only)
    static void save() {
        StringBuilder sb = new StringBuilder();
        for (Grant g : GRANTS) if (g.persisted != 0)
            sb.append(g.uid).append(' ').append(g.pkg).append(' ').append(g.persisted).append(' ').append(g.prefix ? 1 : 0).append(' ').append(g.time).append(' ').append(g.uri).append('\n');
        try {
            java.nio.file.Path p = java.nio.file.Paths.get(FILE), t = java.nio.file.Paths.get(FILE + ".tmp");
            java.nio.file.Files.createDirectories(p.getParent());
            java.nio.file.Files.write(t, sb.toString().getBytes());
            java.nio.file.Files.move(t, p, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.io.IOException e) { D.log("broker: uri grants not saved: " + e); }
    }
    static void load() {
        try {
            for (String l : java.nio.file.Files.readAllLines(java.nio.file.Paths.get(FILE))) {
                String[] f = l.split(" ", 6);
                if (f.length < 6) continue;
                Grant g = new Grant(); g.uid = Integer.parseInt(f[0]); g.pkg = f[1]; g.persisted = g.persistable = g.modes = Integer.parseInt(f[2]);
                g.prefix = f[3].equals("1"); g.time = Long.parseLong(f[4]); g.uri = Uri.parse(f[5]);
                GRANTS.add(g);
            }
        } catch (java.nio.file.NoSuchFileException e) { // none yet
        } catch (java.io.IOException | RuntimeException e) { D.log("broker: uri grants not loaded: " + e); }
    }
}
