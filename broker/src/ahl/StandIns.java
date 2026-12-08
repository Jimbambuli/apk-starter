package ahl;

/**
 * Stand-ins of the device-ART broker (AHL draft 7.2 §4: named gaps, no silent second boot) for native services and HAL
 * instances below AOSP's system services that AHL does not run yet (data/system-services.txt names each and why). A
 * stand-in answers the methods its line names (zero:M,N,... or zero:* for all) without an exception and with zero values;
 * every other method fails with EX_UNSUPPORTED_OPERATION (draft 7.2 §4: what is not implemented fails), so that the caller
 * sees the gap instead of a silent success. Each method is logged once. Installd, Vold and Netstats answer the calls the
 * services depend on.
 */
final class StandIns {
    private static final java.util.Set<String> SEEN = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** the stand-in for the service name with the AIDL interface descriptor; zero: the methods it answers with zero values
     *  (null: all of them) */
    static android.os.IBinder of(String name, String descriptor, java.util.Set<String> zero) {
        switch (name) {
            case "installd": return new Installd(zero);
            case "vold": return new Vold(zero);
            case "netstats": return new Netstats(descriptor, zero);
            default: return new StandIn(name, descriptor, zero);
        }
    }

    /** the methods of a list line's word zero:M,N,... (zero:* all, null) */
    static java.util.Set<String> zero(String word) {
        if (!word.startsWith("zero:")) throw new IllegalArgumentException("stand-in without zero:METHODS: " + word);
        String l = word.substring(5);
        return l.equals("*") ? null : new java.util.HashSet<>(java.util.Arrays.asList(l.split(",")));
    }

    /** a stand-in for a native service or HAL instance: the methods of zero answered without an exception and with zero/null
     *  values, every other one with EX_UNSUPPORTED_OPERATION */
    static class StandIn extends android.os.Binder {
        private final String name;
        private final java.util.Set<String> zero;
        StandIn(String name, String descriptor, java.util.Set<String> zero) {
            this.name = name;
            this.zero = zero;
            attachInterface(null, descriptor);
            if (name.contains("/")) try {   // a HAL instance (VINTF): its clients check the stability
                android.os.Binder.class.getMethod("markVintfStability").invoke(this);
            } catch (ReflectiveOperationException e) { D.log("stand-in: markVintfStability " + name + ": " + e); }
        }
        @Override protected boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) throws android.os.RemoteException {
            if (code < FIRST_CALL_TRANSACTION || code > LAST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags);
            String m = method(getInterfaceDescriptor(), code);
            boolean answered = zero == null || zero.contains(m);
            if (SEEN.add(name + "/" + code)) D.log("stand-in: " + name + " " + m + " from uid " + getCallingUid() + (answered ? "" : ": unsupported"));
            if (reply == null) return true;   // oneway
            if (!answered) {
                reply.writeException(new UnsupportedOperationException("AHL stand-in " + name + ": " + m + " is not implemented"));
                return true;
            }
            // zero values: 8 zero bytes read as 0, false, null, an empty array or 0L (Java proxies read zeros past the end
            // anyway; native ones fail there)
            reply.writeNoException(); reply.writeLong(0);
            return true;
        }
    }

    /** names of the transaction codes of an AIDL interface (its Stub's TRANSACTION_ fields), for the log */
    static String method(String descriptor, int code) {
        try {
            for (java.lang.reflect.Field f : Class.forName(descriptor + "$Stub").getDeclaredFields())
                if (f.getName().startsWith("TRANSACTION_") && f.getType() == int.class) {
                    f.setAccessible(true);
                    if (f.getInt(null) == code) return f.getName().substring(12);
                }
        } catch (ReflectiveOperationException | LinkageError e) { }
        return "code " + code;
    }

    /** vold as far as the services need it (AHL draft 7.1 §4: vold is a stand-in): AHL's /data has no per-user file-based
     *  encryption, so the CE storage of user 0 is readable from the start; getUnlockedUsers says so, as vold does after a
     *  userspace reboot (StorageManagerService.restoreCeUnlockedUsers). Then UserController unlocks user 0 without the
     *  synthetic password (which needs keystore2: gate Keystore). prepareUserStorage makes the user's directories of the
     *  internal volume as vold's fscrypt_prepare_user_storage does (FsCrypt.cpp, without key policy and chown). Every other
     *  call as a stand-in */
    static final class Vold extends StandIn {
        Vold(java.util.Set<String> zero) { super("vold", "android.os.IVold", zero); }
        @Override protected boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) throws android.os.RemoteException {
            String m = method("android.os.IVold", code);
            if (m.equals("getUnlockedUsers")) {
                data.enforceInterface("android.os.IVold");
                D.log("stand-in: vold getUnlockedUsers: [0] (no file-based encryption)");
                reply.writeNoException();
                reply.writeIntArray(new int[] {0});
                return true;
            }
            if (!m.equals("prepareUserStorage")) return super.onTransact(code, data, reply, flags);
            data.enforceInterface("android.os.IVold");
            String uuid = data.readString();
            int user = data.readInt(), fl = data.readInt();
            if (uuid == null) {   // the internal volume; adopted volumes (/mnt/expand) as a stand-in
                java.util.List<String> dirs = new java.util.ArrayList<>();
                if ((fl & 1) != 0) dirs.addAll(java.util.Arrays.asList("system/users/", "misc/profiles/cur/", "system_de/", "vendor_de/", "misc_de/", "user_de/"));   // STORAGE_FLAG_DE
                if ((fl & 2) != 0) dirs.addAll(java.util.Arrays.asList("system_ce/", "vendor_ce/", "media/", "misc_ce/", "user/"));   // STORAGE_FLAG_CE
                for (String d : dirs) new java.io.File("/data/" + d + user).mkdirs();
            }
            D.log("stand-in: vold prepareUserStorage " + uuid + " user " + user + " flags " + fl);
            reply.writeNoException();
            return true;
        }
    }

    /** netstats (NetworkStatsService lives in service-connectivity, whose native library needs BPF: C1) as far as TrafficStats
     *  needs it: getRateLimitCacheConfig a config with the cache off (its defaults), get*Stats a StatsResult of
     *  TrafficStats.UNSUPPORTED (-1, no traffic accounting without BPF). Every other call as a stand-in */
    static final class Netstats extends StandIn {
        private final String descriptor;
        Netstats(String descriptor, java.util.Set<String> zero) { super("netstats", descriptor, zero); this.descriptor = descriptor; }
        @Override protected boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) throws android.os.RemoteException {
            String m = method(descriptor, code);
            if (!m.equals("getRateLimitCacheConfig") && !(m.startsWith("get") && m.endsWith("Stats") && !m.equals("getDataLayerSnapshotForUid")))
                return super.onTransact(code, data, reply, flags);
            try {
                Class<?> r = null;
                for (java.lang.reflect.Method x : Class.forName(descriptor).getMethods()) if (x.getName().equals(m)) r = x.getReturnType();
                if (r == null || !android.os.Parcelable.class.isAssignableFrom(r)) return super.onTransact(code, data, reply, flags);
                java.lang.reflect.Constructor<?> c = r.getDeclaredConstructors()[0];
                for (java.lang.reflect.Constructor<?> k : r.getDeclaredConstructors()) if (k.getParameterCount() == 0) c = k;
                Object[] a = new Object[c.getParameterCount()];
                for (int i = 0; i < a.length; i++) a[i] = c.getParameterTypes()[i] == long.class ? -1L : c.getParameterTypes()[i] == int.class ? (Object) 0 : c.getParameterTypes()[i] == boolean.class ? (Object) false : null;
                c.setAccessible(true);
                Object o = c.newInstance(a);
                if (SEEN.add("netstats/" + m)) D.log("stand-in: netstats " + m + ": " + o);
                reply.writeNoException();
                reply.writeTypedObject((android.os.Parcelable) o, 0);
                return true;
            } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        }
    }

    /** installd as far as the services need it (AHL draft 7.2 §4: IInstalld minimal answer, app data without chown). An app's
     *  data of user 0 has one place: AHL_APPS/PKG/ce and de, which its sandbox binds as /data/user/0/PKG and
     *  /data/user_de/0/PKG (box.sh zygote); here those two paths are links to them, so that the services see the app's own
     *  data. createAppData and createAppDataBatched make the directories (and answer their inodes), destroyAppData removes
     *  them (all of user 0's: AHL_APPS/PKG), clearAppData empties them, rmPackageDir removes a package's code directory
     *  under /data/app (installd's checks: validate_apk_path), createOatDirs and linkFile prepare a session that inherits
     *  an installed package's files (install -p); other users' data stays under
     *  /data, which no app sees. Every other call as a stand-in */
    static final class Installd extends StandIn {
        Installd(java.util.Set<String> zero) { super("installd", "android.os.IInstalld", zero); }
        @Override protected boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) throws android.os.RemoteException {
            String m = method("android.os.IInstalld", code);
            try {
                switch (m) {
                    case "createAppData": case "createAppDataBatched": createAppData(m, data, reply); return true;
                    case "destroyAppData": {
                        data.enforceInterface("android.os.IInstalld");
                        data.readString();   // uuid: the internal volume only
                        String pkg = data.readString();
                        int user = data.readInt(), fl = data.readInt();
                        if ((fl & 1) != 0) remove(user, pkg, false);   // FLAG_STORAGE_DE
                        if ((fl & 2) != 0) remove(user, pkg, true);    // FLAG_STORAGE_CE
                        // all of user 0's data: the app's place goes with it, the root of its sandbox's /data too (box.sh appzygote)
                        if (user == 0 && (fl & 3) == 3) deleteTree(java.nio.file.Paths.get(System.getenv("AHL_APPS"), pkg));
                        D.log("stand-in: installd destroyAppData " + pkg + " user " + user + " flags " + fl);
                        reply.writeNoException();
                        return true;
                    }
                    case "clearAppData": {
                        data.enforceInterface("android.os.IInstalld");
                        data.readString();   // uuid: the internal volume only
                        String pkg = data.readString();
                        int user = data.readInt(), fl = data.readInt();
                        // as InstalldNativeService::clearAppData: the contents of CE and DE, or only their cache or code_cache
                        // (FLAG_CLEAR_CACHE_ONLY 0x10, FLAG_CLEAR_CODE_CACHE_ONLY 0x20); no shared storage is mounted here
                        String sub = (fl & 0x10) != 0 ? "cache" : (fl & 0x20) != 0 ? "code_cache" : null;
                        for (boolean ce : new boolean[] {true, false}) {
                            if ((fl & (ce ? 2 : 1)) == 0) continue;
                            java.nio.file.Path d = user == 0 ? shared(pkg, ce) : dir(user, pkg, ce);
                            if (sub != null) d = d.resolve(sub);
                            java.io.File[] l = d.toFile().listFiles();
                            if (l != null) for (java.io.File f : l) deleteTree(f.toPath());
                        }
                        D.log("stand-in: installd clearAppData " + pkg + " user " + user + " flags " + fl);
                        reply.writeNoException();
                        return true;
                    }
                    case "rmPackageDir": {
                        data.enforceInterface("android.os.IInstalld");
                        String pkg = data.readString();
                        java.nio.file.Path d = java.nio.file.Paths.get(data.readString());
                        java.nio.file.Path app = java.nio.file.Paths.get("/data/app");
                        if (!d.isAbsolute() || !d.normalize().equals(d) || !d.startsWith(app) || d.getNameCount() < 3) {
                            reply.writeException(new IllegalArgumentException("not a package directory: " + d));
                            return true;
                        }
                        deleteTree(d);
                        D.log("stand-in: installd rmPackageDir " + pkg + " " + d);
                        reply.writeNoException();
                        return true;
                    }
                    case "createOatDirs": {
                        // as InstalldNativeService::createOatDirs (a session that inherits an installed package's compiled
                        // code links it into its staging directory): the oat directory and its sub-directories, mode 0771;
                        // no chown, the sandbox maps one uid
                        data.enforceInterface("android.os.IInstalld");
                        String pkg = data.readString(), oat = data.readString();
                        java.util.List<String> subs = data.createStringArrayList();
                        if (!apkPath(oat, 2)) { reply.writeException(new android.os.ServiceSpecificException(0, "Invalid path " + oat)); return true; }
                        java.nio.file.Path d = java.nio.file.Paths.get(oat);
                        prepareDir(d);
                        for (String sub : subs) {
                            java.nio.file.Path s = java.nio.file.Paths.get(sub);
                            if (s.isAbsolute()) { reply.writeException(new android.os.ServiceSpecificException(0, "Invalid oat sub directory " + sub)); return true; }
                            java.nio.file.Path c = d;
                            for (java.nio.file.Path part : s) {
                                if (part.toString().equals("..")) { reply.writeException(new android.os.ServiceSpecificException(0, "Invalid oat sub directory " + sub)); return true; }
                                prepareDir(c = c.resolve(part));
                            }
                        }
                        D.log("stand-in: installd createOatDirs " + pkg + " " + oat + " " + subs);
                        reply.writeNoException();
                        return true;
                    }
                    case "linkFile": {
                        // as InstalldNativeService::linkFile: a hard link of an inherited file into the session's directory
                        data.enforceInterface("android.os.IInstalld");
                        String pkg = data.readString(), rel = data.readString(), from = data.readString() + "/" + rel, to = data.readString() + "/" + rel;
                        if (!apkPath(from, 4) || !apkPath(to, 4)) { reply.writeException(new android.os.ServiceSpecificException(0, "Invalid path " + (apkPath(from, 4) ? to : from))); return true; }
                        try { java.nio.file.Files.createLink(java.nio.file.Paths.get(to), java.nio.file.Paths.get(from)); }
                        catch (java.io.IOException e) { reply.writeException(new android.os.ServiceSpecificException(0, "Failed to link from " + from + " to " + to + ": " + e)); return true; }
                        if (SEEN.add("installd/linkFile")) D.log("stand-in: installd linkFile " + pkg + " " + rel);
                        reply.writeNoException();
                        return true;
                    }
                    case "getAppSize": getAppSize(data, reply); return true;
                    default: return super.onTransact(code, data, reply, flags);
                }
            } catch (ReflectiveOperationException | java.io.IOException e) { throw new IllegalStateException(e); }
        }

        private void createAppData(String m, android.os.Parcel data, android.os.Parcel reply) throws ReflectiveOperationException, java.io.IOException {
            data.enforceInterface("android.os.IInstalld");
            Class<?> a = Class.forName("android.os.CreateAppDataArgs"), r = Class.forName("android.os.CreateAppDataResult");
            android.os.Parcelable.Creator<?> c = (android.os.Parcelable.Creator<?>) a.getField("CREATOR").get(null);
            Object[] args = m.equals("createAppData") ? new Object[] {data.readTypedObject(c)} : data.createTypedArray(c);
            android.os.Parcelable[] res = new android.os.Parcelable[args.length];
            for (int i = 0; i < args.length; i++) {
                String pkg = (String) a.getField("packageName").get(args[i]);
                int user = a.getField("userId").getInt(args[i]), fl = a.getField("flags").getInt(args[i]);
                res[i] = (android.os.Parcelable) r.getConstructor().newInstance();
                // the inodes of the directories, as installd answers: PackageManager keeps them (a package uninstalled
                // with DELETE_KEEP_DATA has data while one is not 0, PackageUserState.dataExists)
                if ((fl & 1) != 0) r.getField("deDataInode").setLong(res[i], make(user, pkg, false));   // FLAG_STORAGE_DE
                if ((fl & 2) != 0) r.getField("ceDataInode").setLong(res[i], make(user, pkg, true));    // FLAG_STORAGE_CE
            }
            if (SEEN.add("installd/" + m)) D.log("stand-in: installd " + m + " (" + args.length + " packages)");
            reply.writeNoException();
            if (m.equals("createAppData")) reply.writeTypedObject(res[0], 0); else reply.writeTypedArray(res, 0);
        }

        /** installd's validate_apk_path (maxSubdirs 2) and validate_apk_path_subdirs (4): under one of the APK directories
         *  of /data, no "..", at most maxSubdirs directories below it */
        private static boolean apkPath(String p, int maxSubdirs) {
            for (String dir : new String[] {"/data/app/", "/data/app-staging/", "/data/app-private/", "/data/app-ephemeral/"}) {
                if (!p.startsWith(dir)) continue;
                String[] w = p.substring(dir.length()).split("/", -1);
                int n = 0;
                for (int i = 0; i < w.length; i++) {
                    if (w[i].equals("..")) return false;
                    if (i < w.length - 1 && !w[i].isEmpty()) n++;
                }
                return n <= maxSubdirs;
            }
            return false;
        }

        /** fs_prepare_dir with mode 0771 (S_IRWXU | S_IRWXG | S_IXOTH), without the owner */
        private static void prepareDir(java.nio.file.Path d) throws java.io.IOException {
            if (!java.nio.file.Files.isDirectory(d, java.nio.file.LinkOption.NOFOLLOW_LINKS)) java.nio.file.Files.createDirectory(d);
            java.nio.file.Files.setPosixFilePermissions(d, java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwx--x"));
        }

        /** As InstalldNativeService::getAppSize without quotas (the internal volume, user 0's data where the app's sandbox
         *  has it): code = its code paths, data = its CE and DE directories, cache = their cache and code_cache; the
         *  external sizes are 0 (the shared storage is the desktop's folders). Sizes in allocated blocks as installd counts. */
        private void getAppSize(android.os.Parcel data, android.os.Parcel reply) {
            data.enforceInterface("android.os.IInstalld");
            data.readString();   // uuid: the internal volume only
            String[] pkgs = data.createStringArray();
            int user = data.readInt();
            data.readInt(); data.readInt();   // flags (no quota here), appId
            data.createLongArray();           // ceDataInodes
            String[] code = data.createStringArray();
            long[] st = new long[6];          // code, data, cache; external code, data, cache
            for (String c : code) st[0] += treeSize(java.nio.file.Paths.get(c));
            for (String pkg : pkgs) for (boolean ce : new boolean[] {true, false}) {
                java.nio.file.Path d = user == 0 ? shared(pkg, ce) : dir(user, pkg, ce);
                java.io.File[] l = d.toFile().listFiles();
                if (l == null) continue;
                st[1] += blocks(d);
                for (java.io.File f : l) {
                    // installd: the legacy lib link is not the app's
                    if (f.getName().equals("lib") && java.nio.file.Files.isSymbolicLink(f.toPath())) continue;
                    long n = treeSize(f.toPath());
                    st[1] += n;
                    if (f.isDirectory() && (f.getName().equals("cache") || f.getName().equals("code_cache"))) st[2] += n;
                }
            }
            reply.writeNoException();
            reply.writeLongArray(st);
        }

        /** calculate_tree_size: the allocated size of a file or a tree, without following links */
        private static long treeSize(java.nio.file.Path p) {
            long[] n = {0};
            try {
                java.nio.file.Files.walkFileTree(p, new java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                    @Override public java.nio.file.FileVisitResult preVisitDirectory(java.nio.file.Path f, java.nio.file.attribute.BasicFileAttributes x) { n[0] += blocks(f); return java.nio.file.FileVisitResult.CONTINUE; }
                    @Override public java.nio.file.FileVisitResult visitFile(java.nio.file.Path f, java.nio.file.attribute.BasicFileAttributes x) { n[0] += blocks(f); return java.nio.file.FileVisitResult.CONTINUE; }
                    @Override public java.nio.file.FileVisitResult visitFileFailed(java.nio.file.Path f, java.io.IOException e) { return java.nio.file.FileVisitResult.CONTINUE; }
                });
            } catch (java.io.IOException e) { /* gone meanwhile */ }
            return n[0];
        }
        private static long blocks(java.nio.file.Path p) {
            try { return android.system.Os.lstat(p.toString()).st_blocks * 512; } catch (android.system.ErrnoException e) { return 0; }
        }

        /** the path the services use for an app's CE or DE data */
        private static java.nio.file.Path dir(int user, String pkg, boolean ce) {
            return java.nio.file.Paths.get("/data/" + (ce ? "user/" : "user_de/") + user + "/" + pkg);
        }

        /** the app's data directory: for user 0 the one its sandbox sees (AHL_APPS/PKG/ce or de) with a link to it at dir;
         *  its inode */
        private static long make(int user, String pkg, boolean ce) throws java.io.IOException {
            java.nio.file.Path d = dir(user, pkg, ce);
            if (user != 0) { java.nio.file.Files.createDirectories(d); return inode(d); }
            java.nio.file.Path real = shared(pkg, ce);
            java.nio.file.Files.createDirectories(real);
            if (!java.nio.file.Files.isSymbolicLink(d)) {
                if (java.nio.file.Files.isDirectory(d)) deleteTree(d);   // an empty double of an earlier stand-in: the app never saw it
                java.nio.file.Files.createDirectories(d.getParent());
                java.nio.file.Files.createSymbolicLink(d, real);
            }
            return inode(real);
        }
        private static long inode(java.nio.file.Path p) throws java.io.IOException {
            try { return android.system.Os.stat(p.toString()).st_ino; } catch (android.system.ErrnoException e) { throw new java.io.IOException(p + ": " + e); }
        }

        /** the directory of an app's data of user 0 that its sandbox sees (layout.sh: AHL_APPS) */
        private static java.nio.file.Path shared(String pkg, boolean ce) {
            return java.nio.file.Paths.get(System.getenv("AHL_APPS"), pkg, ce ? "ce" : "de");
        }

        /** an app's data directory and, for user 0, the link to it */
        private static void remove(int user, String pkg, boolean ce) throws java.io.IOException {
            java.nio.file.Path d = dir(user, pkg, ce);
            if (java.nio.file.Files.isSymbolicLink(d)) java.nio.file.Files.delete(d); else deleteTree(d);
            if (user == 0) deleteTree(shared(pkg, ce));
        }
    }

    /** a directory with what is in it, without following links */
    static void deleteTree(java.nio.file.Path d) throws java.io.IOException {
        if (!java.nio.file.Files.exists(d, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        java.nio.file.Files.walkFileTree(d, new java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            @Override public java.nio.file.FileVisitResult visitFile(java.nio.file.Path f, java.nio.file.attribute.BasicFileAttributes x) throws java.io.IOException {
                java.nio.file.Files.delete(f);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult postVisitDirectory(java.nio.file.Path f, java.io.IOException e) throws java.io.IOException {
                if (e != null) throw e;
                java.nio.file.Files.delete(f);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }
}
