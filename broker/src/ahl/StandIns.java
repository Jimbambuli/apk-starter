package ahl;

/**
 * Stand-ins of the device-ART broker (AHL draft 7.1 §4: named gaps, no silent second boot) for native services and HAL
 * instances below AOSP's system services that AHL does not run yet (data/system-services.txt names each and why). A
 * stand-in answers every call without an exception and with zero values and logs each method once; Installd, Vold,
 * Netstats and SurfaceFlinger answer the calls the services depend on.
 */
final class StandIns {
    private static final java.util.Set<String> SEEN = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** the stand-in for the service name with the AIDL interface descriptor */
    static android.os.IBinder of(String name, String descriptor) {
        switch (name) {
            case "installd": return new Installd();
            case "vold": return new Vold();
            case "netstats": return new Netstats(descriptor);
            case "SurfaceFlingerAIDL": return new SurfaceFlinger();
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
            // anyway; native ones fail there: SurfaceFlinger's clients in the broker, LocalDisplayDevice)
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

    /** SurfaceFlinger's AIDL interface (android.gui.ISurfaceComposer, "SurfaceFlingerAIDL") until AOSP's surfaceflinger runs
     *  beside the broker (package 4 step 2, gate F1): DisplayManagerService and WindowManagerService start on it. One internal
     *  display (1920x1080, 320 dpi, 60 Hz), the calls of their start answered with values; display events never arrive (a
     *  real socket pair, nothing written), layers are binder handles without content. The parcel layouts follow
     *  frameworks/native/libs/gui/aidl/android/gui (structured parcelables: a non-null mark, the size, the fields in order). */
    static final class SurfaceFlinger extends StandIn {
        static final long DISPLAY = 1;
        static final int W = 1920, H = 1080, DPI = 320;
        private final android.os.IBinder token = new android.os.Binder("display 0");
        private static final java.util.List<java.io.FileDescriptor> KEEP = new java.util.ArrayList<>();   // the event sockets' write ends
        private static final String[] NAMES = {"", "bootFinished", "createDisplayEventConnection", "createConnection", "createVirtualDisplay",
            "destroyVirtualDisplay", "getPhysicalDisplayIds", "getPhysicalDisplayToken", "getSupportedFrameTimestamps", "setPowerMode",
            "getDisplayStats", "getDisplayState", "getStaticDisplayInfo", "getDynamicDisplayInfoFromId", "getDynamicDisplayInfoFromToken",
            "getDisplayNativePrimaries"};

        SurfaceFlinger() { super("SurfaceFlingerAIDL", "android.gui.ISurfaceComposer"); }

        static int begin(android.os.Parcel p) { p.writeInt(1); int s = p.dataPosition(); p.writeInt(0); return s; }
        static void end(android.os.Parcel p, int s) { int e = p.dataPosition(); p.setDataPosition(s); p.writeInt(e - s); p.setDataPosition(e); }
        static void range(android.os.Parcel p, float min, float max) { int s = begin(p); p.writeFloat(min); p.writeFloat(max); end(p, s); }
        static void xyz(android.os.Parcel p, float x, float y, float z) { int s = begin(p); p.writeFloat(x); p.writeFloat(y); p.writeFloat(z); end(p, s); }

        static void displayMode(android.os.Parcel p) {
            int s = begin(p);
            p.writeInt(0);                                                     // id
            int r = begin(p); p.writeInt(W); p.writeInt(H); end(p, r);         // resolution
            p.writeFloat(DPI); p.writeFloat(DPI);                              // xDpi, yDpi
            p.writeIntArray(new int[0]);                                       // supportedHdrTypes
            p.writeFloat(60f); p.writeFloat(60f);                              // peakRefreshRate, vsyncRate
            p.writeLong(0); p.writeLong(0); p.writeLong(16_666_666L);          // appVsyncOffset, sfVsyncOffset, presentationDeadline
            p.writeInt(0); p.writeInt(0);                                      // group, outputType
            end(p, s);
        }

        @Override protected boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) throws android.os.RemoteException {
            if (code < FIRST_CALL_TRANSACTION || code > LAST_CALL_TRANSACTION || reply == null) return super.onTransact(code, data, reply, flags);
            if (SEEN.add("SurfaceFlingerAIDL+" + code)) D.log("stand-in: SurfaceFlingerAIDL call " + code + " from pid " + getCallingPid());
            int s;
            switch (code) {
                case 2:   // createDisplayEventConnection
                    reply.writeNoException(); reply.writeStrongBinder(new EventConnection()); return true;
                case 3:   // createConnection
                    reply.writeNoException(); reply.writeStrongBinder(new Client()); return true;
                case 6:   // getPhysicalDisplayIds
                    reply.writeNoException(); reply.writeLongArray(new long[] {DISPLAY}); return true;
                case 7:   // getPhysicalDisplayToken
                    data.enforceInterface("android.gui.ISurfaceComposer");
                    long id = data.readLong();
                    if (SEEN.add("SurfaceFlingerAIDL/token")) D.log("stand-in: SurfaceFlingerAIDL getPhysicalDisplayToken " + id);
                    int p0 = reply.dataPosition(); reply.writeNoException(); reply.writeStrongBinder(id == DISPLAY ? token : null);
                    D.log("DIAG token reply from pid " + getCallingPid() + " thread " + Thread.currentThread().getName() + ": " + p0 + " -> " + reply.dataSize() + " (kernel 32, rpc 20)");
                    return true;
                case 12:  // getStaticDisplayInfo
                    reply.writeNoException(); s = begin(reply);
                    reply.writeInt(0); reply.writeInt(-1); reply.writeFloat(DPI / 160f); reply.writeBoolean(true);   // Internal, port, density, secure
                    reply.writeInt(0); reply.writeInt(0); reply.writeInt(0);                                       // no product info, Rotation0, screenPartStatus
                    end(reply, s); return true;
                case 13: case 14:   // getDynamicDisplayInfoFromId / FromToken
                    reply.writeNoException(); s = begin(reply);
                    reply.writeInt(1); displayMode(reply);                            // supportedDisplayModes
                    reply.writeInt(0); reply.writeFloat(60f);                         // activeDisplayModeId, renderFrameRate
                    reply.writeIntArray(new int[] {0}); reply.writeInt(0);            // supportedColorModes (NATIVE), activeColorMode
                    int h = begin(reply); reply.writeIntArray(new int[0]); reply.writeFloat(0); reply.writeFloat(0); reply.writeFloat(0); end(reply, h);
                    reply.writeBoolean(false); reply.writeBoolean(false);             // autoLowLatencyMode, gameContentType
                    reply.writeInt(-1); reply.writeBoolean(false);                    // preferredBootDisplayMode, hasArrSupport
                    int f = begin(reply); reply.writeFloat(60f); reply.writeFloat(60f); end(reply, f);   // frameRateCategoryRate
                    reply.writeFloatArray(new float[] {60f});                         // supportedRefreshRates
                    end(reply, s); return true;
                case 15:  // getDisplayNativePrimaries: sRGB
                    reply.writeNoException(); s = begin(reply);
                    xyz(reply, 0.4124f, 0.2126f, 0.0193f); xyz(reply, 0.3576f, 0.7152f, 0.1192f);
                    xyz(reply, 0.1805f, 0.0722f, 0.9505f); xyz(reply, 0.9505f, 1f, 1.089f);
                    end(reply, s); return true;
                case 34:  // getCompositionPreference: sRGB / Display P3, RGBA_8888
                    reply.writeNoException(); s = begin(reply);
                    reply.writeInt(0x8810000); reply.writeInt(1); reply.writeInt(0x88A0000); reply.writeInt(1);
                    end(reply, s); return true;
                case 49:  // getDesiredDisplayModeSpecs
                    reply.writeNoException(); s = begin(reply);
                    reply.writeInt(0); reply.writeBoolean(false);
                    int a = begin(reply); range(reply, 60f, 60f); range(reply, 60f, 60f); end(reply, a);
                    int b = begin(reply); range(reply, 60f, 60f); range(reply, 60f, 60f); end(reply, b);
                    reply.writeInt(0);                                                // no idle screen config
                    end(reply, s); return true;
                case 68:  // addWindowInfosListener
                    reply.writeNoException(); s = begin(reply);
                    reply.writeLong(1); reply.writeStrongBinder(new StandIn("WindowInfosPublisher", "android.gui.IWindowInfosPublisher"));
                    end(reply, s); return true;
                case 70:  // getOverlaySupport: no overlays
                    reply.writeNoException(); s = begin(reply);
                    reply.writeInt(0); reply.writeBoolean(false); reply.writeInt(-1);
                    end(reply, s); return true;
                default:
                    if (code < NAMES.length && SEEN.add("SurfaceFlingerAIDL/" + code)) D.log("stand-in: SurfaceFlingerAIDL " + NAMES[code]);
                    return super.onTransact(code, data, reply, flags);
            }
        }

        /** IDisplayEventConnection: a real event channel (BitTube: a SOCK_SEQPACKET pair), no events */
        static final class EventConnection extends StandIn {
            EventConnection() { super("DisplayEventConnection", "android.gui.IDisplayEventConnection"); }
            @Override protected boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) throws android.os.RemoteException {
                if (code != FIRST_CALL_TRANSACTION || reply == null) return super.onTransact(code, data, reply, flags);   // stealReceiveChannel
                try {
                    java.io.FileDescriptor r = new java.io.FileDescriptor(), w = new java.io.FileDescriptor();
                    android.system.Os.socketpair(android.system.OsConstants.AF_UNIX, android.system.OsConstants.SOCK_SEQPACKET, 0, r, w);
                    synchronized (KEEP) { KEEP.add(w); KEEP.add(r); }   // r too: the reply may carry the descriptor itself, not a copy
                    reply.writeNoException(); reply.writeInt(1);
                    int at = reply.dataPosition();
                    // gui::BitTube::writeToParcel: the receive fd, then the send fd (readFromandroid.os.Parcel dups both)
                    reply.writeFileDescriptor(r);
                    reply.writeFileDescriptor(w);
                } catch (android.system.ErrnoException e) { throw new IllegalStateException(e); }
                return true;
            }
        }

        /** ISurfaceComposerClient: createSurface/mirrorSurface/mirrorDisplay give a handle (a binder) and a layer id */
        static final class Client extends StandIn {
            private static final java.util.concurrent.atomic.AtomicInteger IDS = new java.util.concurrent.atomic.AtomicInteger(1);
            Client() { super("SurfaceComposerClient", "android.gui.ISurfaceComposerClient"); }
            @Override protected boolean onTransact(int code, android.os.Parcel data, android.os.Parcel reply, int flags) throws android.os.RemoteException {
                int m = code - FIRST_CALL_TRANSACTION;
                if ((m != 0 && m != 3 && m != 4) || reply == null) return super.onTransact(code, data, reply, flags);
                data.enforceInterface("android.gui.ISurfaceComposerClient");
                String name = m == 0 ? data.readString() : "mirror";
                int id = IDS.getAndIncrement();
                reply.writeNoException(); int s = begin(reply);
                reply.writeStrongBinder(new android.os.Binder("layer " + id)); reply.writeInt(id); reply.writeString(name + "#" + id); reply.writeInt(0);
                end(reply, s);
                return true;
            }
        }
    }
}
