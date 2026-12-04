package probe;

import android.app.usage.StorageStats;
import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;
import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;

/** StorageStatsService ("storagestats"): the one volume; sizes are counted when asked (no quota). Its own package may ask
 *  without usage access. Services add what they keep for a package (StorageStatsManagerLocal: BlobStoreManagerService
 *  its blobs) to its data, as AOSP's augmenters on the internal volume. */
final class StorageStatsService extends android.app.usage.IStorageStatsManager.Stub {
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    public boolean isQuotaSupported(String volume, String caller) { return false; }
    public boolean isReservedSupported(String volume, String caller) { return false; }
    public long getTotalBytes(String volume, String caller) { return new File("/data").getTotalSpace(); }
    public long getFreeBytes(String volume, String caller) { return new File("/data").getUsableSpace(); }

    static void enforce(int uid, String caller) {
        if (Binder.getCallingUid() != uid && !Usage.access(caller))
            throw new SecurityException("Caller does not have " + android.Manifest.permission.PACKAGE_USAGE_STATS + "; callingPackage=" + caller + ", callingUid=" + Binder.getCallingUid());
    }
    public StorageStats queryStatsForPackage(String volume, String pkg, int userId, String caller) {
        Pm.Pkg k = Broker.pm.byName.get(pkg);
        enforce(k == null ? -1 : k.uid, caller);
        if (k == null) throw new android.os.ParcelableException(new android.content.pm.PackageManager.NameNotFoundException(pkg));
        return augmented(stats(k), k.uid, caller);   // one package per uid: AOSP's fast path through queryStatsForUid
    }
    public StorageStats queryStatsForUid(String volume, int uid, String caller) {
        enforce(uid, caller);
        Pm.Pkg k = Broker.pm.forUid(uid);
        return augmented(k == null ? new StorageStats() : stats(k), uid, caller);
    }

    /** StorageStatsService.LocalService: the augmenters of the services, in the order they came */
    static final java.util.List<com.android.server.usage.StorageStatsManagerLocal.StorageStatsAugmenter> AUGMENTERS = new java.util.concurrent.CopyOnWriteArrayList<>();
    static final com.android.server.usage.StorageStatsManagerLocal LOCAL = (a, tag) -> AUGMENTERS.add(a);
    /** queryStatsForUid: what the augmenters add to the uid's data (callerHasStatsPermission: asking for another uid
     *  needs usage access anyway, about itself it is whether it has it) */
    static StorageStats augmented(StorageStats s, int uid, String caller) {
        boolean statsPermission = Binder.getCallingUid() != uid || Usage.access(caller);
        android.content.pm.PackageStats p = new android.content.pm.PackageStats("StorageStatsService");
        for (com.android.server.usage.StorageStatsManagerLocal.StorageStatsAugmenter a : AUGMENTERS) a.augmentStatsForUid(p, uid, statsPermission);
        s.dataBytes += p.dataSize;   // translate: dataBytes = dataSize + externalDataSize
        return s;
    }

    /** StorageStatsService.queryArtManagedStats: the ART files (dexopt output) of the uid's packages, without system
     *  apps; a uid shared by several packages: empty. Here the broker's dexopt keeps none per package (boot image only). */
    public StorageStats queryArtManagedStats(String pkg, int userId, int uid) {
        if (userId != android.os.UserHandle.getCallingUserId() && Am.checkComponentPermission(android.Manifest.permission.INTERACT_ACROSS_USERS,
                Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("StorageStatsService: Neither user " + Binder.getCallingUid() + " nor current process has android.permission.INTERACT_ACROSS_USERS.");
        if (pkg != null && !pkg.isEmpty()) {
            Pm.Pkg k = Broker.pm.byName.get(pkg);
            if (k == null) throw new android.os.ParcelableException(new android.content.pm.PackageManager.NameNotFoundException(pkg));
            uid = k.uid;
        }
        if (Binder.getCallingUid() != uid) {
            Pm.Pkg c = Broker.pm.forUid(Binder.getCallingUid());
            enforce(uid, c != null ? c.name : null);
        }
        return new StorageStats();
    }
    static StorageStats stats(Pm.Pkg k) {
        StorageStats s = new StorageStats();
        s.packageName = k.name; s.uid = k.uid;
        s.apkBytes = size(new File(k.p.codePath)); s.libBytes = size(new File("/data/app-lib/" + k.name)); s.codeBytes = s.apkBytes + s.libBytes;
        File d = Installs.data(k.name);
        for (String t : new String[] {"ce", "de"}) {
            s.dataBytes += size(new File(d, t));
            s.cacheBytes += size(new File(d, t + "/cache")) + size(new File(d, t + "/code_cache"));
        }
        for (File e : Installs.external(k.name)) {
            s.dataBytes += size(e);
            s.externalCacheBytes += size(new File(e, "cache"));
        }
        s.cacheBytes += s.externalCacheBytes;
        return s;
    }
    static long size(File f) {
        long[] n = {0};
        try {
            if (f.exists()) Files.walkFileTree(f.toPath(), new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult visitFile(Path p, BasicFileAttributes a) { if (a.isRegularFile()) n[0] += a.size(); return FileVisitResult.CONTINUE; }
                @Override public FileVisitResult visitFileFailed(Path p, IOException e) { return FileVisitResult.CONTINUE; }
            });
        } catch (IOException e) { /* what could be counted */ }
        return n[0];
    }
}
