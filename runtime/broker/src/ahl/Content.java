package ahl;

import android.database.IContentObserver;
import android.net.Uri;
import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * ContentService ("content"): content observers as in ContentService/ObserverNode (an observer sees changes of its Uri,
 * with notifyForDescendants also below it; the notifier itself only if it asked for self notifications). Sync adapters
 * and the rest of IContentService: not implemented.
 */
final class Content extends android.content.IContentService.Stub {
    static final class Obs { final Uri uri; final boolean desc; final IContentObserver o; final int user;
        Obs(Uri u, boolean d, IContentObserver o, int user) { uri = u; desc = d; this.o = o; this.user = user; } }
    final CopyOnWriteArrayList<Obs> obs = new CopyOnWriteArrayList<>();
    Content() { super(Broker.ENF); }   // the generated Stub() asks a Context for the PermissionEnforcer

    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    public void registerContentObserver(Uri uri, boolean desc, IContentObserver o, int user, int sdk) {
        Broker.who("content.registerContentObserver");
        if (uri == null || o == null) throw new IllegalArgumentException("You must pass a valid uri and observer");
        obs.add(new Obs(uri, desc, o, user));
    }
    public void unregisterContentObserver(IContentObserver o) {
        if (o == null) throw new IllegalArgumentException("You must pass a valid observer");
        obs.removeIf(x -> x.o.asBinder() == o.asBinder());
    }
    static boolean matches(Obs x, Uri u) {
        String a = x.uri.toString(), b = u.toString();
        return b.equals(a) || (x.desc && b.startsWith(a.endsWith("/") ? a : a + "/")) || a.startsWith(b.endsWith("/") ? b : b + "/");
    }
    /** As ContentService.putCache/getCache (CACHE_CONTENT holders, e.g. DocumentsUI's roots): values per (package, key
     *  Uri); a change notified for a Uri drops the entries whose key starts with it (invalidateCacheLocked). User 0. */
    final java.util.Map<android.util.Pair<String, Uri>, android.os.Bundle> cache = new java.util.HashMap<>();
    void enforceCache(String pkg) {
        int uid = Binder.getCallingUid();
        if (Am.checkComponentPermission(android.Manifest.permission.CACHE_CONTENT, Binder.getCallingPid(), uid, 0, -1, true)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) throw new SecurityException("ContentService: uid " + uid + " lacks CACHE_CONTENT");
        Pm.Pkg k = Broker.pm.forUid(uid);
        if (k == null || !k.name.equals(pkg)) throw new SecurityException("Package " + pkg + " does not belong to " + uid);
    }
    public void putCache(String pkg, Uri key, android.os.Bundle value, int user) {
        enforceCache(pkg);
        synchronized (cache) { if (value != null) cache.put(android.util.Pair.create(pkg, key), value); else cache.remove(android.util.Pair.create(pkg, key)); }
    }
    public android.os.Bundle getCache(String pkg, Uri key, int user) {
        enforceCache(pkg);
        synchronized (cache) { return cache.get(android.util.Pair.create(pkg, key)); }
    }
    public void notifyChange(Uri[] uris, IContentObserver from, boolean self, int flags, int user, int sdk, String pkg) {
        Broker.who("content.notifyChange");
        synchronized (cache) { for (Uri u : uris) cache.keySet().removeIf(k -> k.second != null && k.second.toString().startsWith(u.toString())); }
        for (Obs x : obs) {
            if (x.user != user && x.user != -1 && user != -1) continue;   // UserHandle.USER_ALL = -1
            boolean me = from != null && x.o.asBinder() == from.asBinder();
            if (me && !self) continue;
            java.util.ArrayList<Uri> hit = new java.util.ArrayList<>();
            for (Uri u : uris) if (matches(x, u)) hit.add(u);
            if (hit.isEmpty()) continue;
            try { x.o.onChangeEtc(me, hit.toArray(new Uri[0]), flags, user); }
            catch (RemoteException e) { obs.remove(x); }   // dead observer
        }
    }

    /** ContentService.onDbCorruption: a client's SQLite database was corrupt; logged (Slog.e, Slog.wtf there) */
    public void onDbCorruption(String tag, String message, String stacktrace) { D.log("broker: " + tag + ": " + message + " at " + stacktrace); }

    // Sync (SyncManager) without accounts and sync adapters: nothing syncs, the master switch has its default (on)
    static void readSync() { need(android.Manifest.permission.READ_SYNC_SETTINGS); }
    static void need(String p) {
        if (Am.checkComponentPermission(p, android.os.Binder.getCallingPid(), android.os.Binder.getCallingUid(), 0, -1, true)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) throw new SecurityException("uid " + android.os.Binder.getCallingUid() + " needs " + p);
    }
    public void addStatusChangeListener(int mask, android.content.ISyncStatusObserver callback) {}   // the status never changes
    public void removeStatusChangeListener(android.content.ISyncStatusObserver callback) {}
    public android.content.SyncAdapterType[] getSyncAdapterTypes() { return new android.content.SyncAdapterType[0]; }
    public android.content.SyncAdapterType[] getSyncAdapterTypesAsUser(int userId) { return new android.content.SyncAdapterType[0]; }
    public boolean getMasterSyncAutomatically() { readSync(); return true; }
    public boolean getSyncAutomatically(android.accounts.Account account, String provider) { readSync(); return false; }
    public int getIsSyncable(android.accounts.Account account, String provider) { readSync(); return 0; }
    public boolean isSyncActive(android.accounts.Account account, String authority, android.content.ComponentName cn) { need(android.Manifest.permission.READ_SYNC_STATS); return false; }
    public boolean isSyncPending(android.accounts.Account account, String authority, android.content.ComponentName cn) { need(android.Manifest.permission.READ_SYNC_STATS); return false; }
    public void requestSync(android.accounts.Account account, String authority, android.os.Bundle extras, String callingPackage) {}   // no adapter
    // ContentService.sync/syncAsUser -> SyncManager.scheduleSync: no adapter for any (account, authority), nothing is
    // scheduled (ContactsProvider asks for a sync of its authority when it creates its database)
    public void sync(android.content.SyncRequest request, String callingPackage) {}
    public void syncAsUser(android.content.SyncRequest request, int userId, String callingPackage) {}
}
