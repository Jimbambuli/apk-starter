package ahl;

/**
 * Stand-ins of the device-ART broker (AHL draft 7.1 §4: named gaps, no silent second boot) for native services and HAL
 * instances below AOSP's system services that AHL does not run yet (data/system-services.txt names each and why). A
 * stand-in answers every call without an exception and with zero values and logs each method once; Installd, Vold and
 * Netstats answer the calls the services depend on.
 */
final class StandIns {
    private static final java.util.Set<String> SEEN = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** the stand-in for the service name with the AIDL interface descriptor */
    static android.os.IBinder of(String name, String descriptor) {
        switch (name) {
            case "installd": return new Installd();
            case "vold": return new Vold();
            case "netstats": return new Netstats(descriptor);
            default: return new StandIn(name, descriptor);
        }
    }

    /** a stand-in for a native service or HAL instance: every call answered without an exception and with zero/null values */
    static class StandIn extends android.os.Binder {
        private final String name;
        StandIn(String name, String descriptor) {
            this.name = name;
            attachInterface(null, descriptor);
            if (name.contains("/")) try {   // a HAL instance (VINTF): its clients check the stability
                android.os.Binder.class.getMethod("markVintfStability").invoke(this);
            } catch (ReflectiveOperationException e) { D.log("stand-in: markVintfStability " + name + ": " + e); }
        }
        @Override protected boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) throws android.os.RemoteException {
            if (code < FIRST_CALL_TRANSACTION || code > LAST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags);
            if (SEEN.add(name + "/" + code)) D.log("stand-in: " + name + " " + method(getInterfaceDescriptor(), code) + " from uid " + getCallingUid());
            // zero values: 8 zero bytes read as 0, false, null, an empty array or 0L (Java proxies read zeros past the end
            // anyway; native ones fail there)
            if (reply != null) { reply.writeNoException(); reply.writeLong(0); }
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
        Vold() { super("vold", "android.os.IVold"); }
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
        Netstats(String descriptor) { super("netstats", descriptor); this.descriptor = descriptor; }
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

    /** installd as far as the services need it (AHL draft 7.1 §4: IInstalld minimal answer, app data without chown): createAppData
     *  and createAppDataBatched make the CE/DE directories; every other call as a stand-in */
    static final class Installd extends StandIn {
        Installd() { super("installd", "android.os.IInstalld"); }
        @Override protected boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) throws android.os.RemoteException {
            String m = method("android.os.IInstalld", code);
            if (!m.equals("createAppData") && !m.equals("createAppDataBatched")) return super.onTransact(code, data, reply, flags);
            try {
                data.enforceInterface("android.os.IInstalld");
                Class<?> a = Class.forName("android.os.CreateAppDataArgs"), r = Class.forName("android.os.CreateAppDataResult");
                android.os.Parcelable.Creator<?> c = (android.os.Parcelable.Creator<?>) a.getField("CREATOR").get(null);
                Object[] args = m.equals("createAppData") ? new Object[] {data.readTypedObject(c)} : data.createTypedArray(c);
                android.os.Parcelable[] res = new android.os.Parcelable[args.length];
                for (int i = 0; i < args.length; i++) {
                    String pkg = (String) a.getField("packageName").get(args[i]);
                    int user = a.getField("userId").getInt(args[i]), fl = a.getField("flags").getInt(args[i]);
                    if ((fl & 1) != 0) new java.io.File("/data/user_de/" + user + "/" + pkg).mkdirs();   // FLAG_STORAGE_DE
                    if ((fl & 2) != 0) new java.io.File("/data/user/" + user + "/" + pkg).mkdirs();      // FLAG_STORAGE_CE
                    res[i] = (android.os.Parcelable) r.getConstructor().newInstance();
                }
                if (SEEN.add("installd/" + m)) D.log("stand-in: installd " + m + " (" + args.length + " packages)");
                reply.writeNoException();
                if (m.equals("createAppData")) reply.writeTypedObject(res[0], 0); else reply.writeTypedArray(res, 0);
            } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
            return true;
        }
    }
}
