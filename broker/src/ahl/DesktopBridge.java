package ahl;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The desktop's D-Bus for the broker in the device ART (bionic), which cannot load GIO: the desktop bridge (AHL draft 7.1 §3),
 * a host process (aosp/vendor/ahl/desktop: ahl_desktop_bridge with libahl_dbusbridge, broker/jni/dbus_bridge.c), started on
 * first need, reached over RPC binder (§5) on a socket of its own (uid system). ahl.Dbus keeps its operations; here each one
 * becomes a transaction to the bridge: a byte stream (format in dbus_bridge.c) and the descriptors of type h. Signals, name
 * changes and calls to exported objects come back as oneway transactions to {@link #HOST} and go to ahl.Dbus's handlers.
 */
final class DesktopBridge {
    /** the device-ART broker: ahl.Dbus goes through the bridge */
    static final boolean ON = System.getenv("AHL_DEVICE_ART") != null;
    static final String NAME = "ahl.desktop";
    private static final int ATTACH = 1;
    static final int CONNECT = 1, CLOSE = 2, CALL = 3, SUBSCRIBE = 4, UNSUBSCRIBE = 5, WATCH = 6, EXPORT = 7, UNEXPORT = 8,
            EXPORT_SUBTREE = 9, UNEXPORT_SUBTREE = 10, UNIQUE_NAME = 11, REPLY = 12, ERROR = 13, EMIT = 14;
    private static final int ON_SIGNAL = 101, ON_NAME = 102, ON_CALL = 103;

    private static IBinder bridge;
    private static Process process;
    private static int pid;   // the bridge's
    private static String token;

    /** the broker's side: the bridge attaches here, its callbacks arrive here */
    static final Binder HOST = new Binder() {
        @Override protected boolean onTransact(int code, Parcel d, Parcel r, int flags) {
            // only the bridge this broker started (its socket has uid system, the connection the bridge's pid)
            synchronized (DesktopBridge.class) {
                if (Binder.getCallingUid() != android.os.Process.SYSTEM_UID || process == null || Binder.getCallingPid() != pid) return false;
            }
            if (code == ATTACH) {
                String t = new String(d.createByteArray(), StandardCharsets.UTF_8);
                IBinder b = d.readStrongBinder();
                synchronized (DesktopBridge.class) {
                    if (token == null || !token.equals(t) || b == null) return false;
                    token = null;
                    bridge = b;
                    try { b.linkToDeath(DesktopBridge::ended, 0); } catch (android.os.RemoteException e) { bridge = null; }
                    DesktopBridge.class.notifyAll();
                }
                return true;
            }
            synchronized (DesktopBridge.class) { if (bridge == null) return false; }
            In in = new In(d);
            switch (code) {
                case ON_SIGNAL: Dbus.onSignal(in.i32(), in.str(), in.str(), in.str(), in.value()); return true;
                case ON_NAME: Dbus.onName(in.i32(), in.u8() != 0); return true;
                case ON_CALL: Dbus.onCall(in.i32(), in.i64(), in.str(), in.str(), in.str(), in.value()); return true;
            }
            return false;
        }
    };

    private static synchronized void ended() {
        bridge = null;
        D.log("broker: the desktop bridge ended");
    }

    static void start() throws Dbus.Error { bridge(); }

    /** the bridge, started if it is not running; throws if it does not attach */
    private static synchronized IBinder bridge() throws Dbus.Error {
        if (bridge != null) return bridge;
        try {
            if (process != null) process.destroyForcibly();
            Broker.SERVICES.put(NAME, HOST);
            String sock = Broker.sockDir + "/desktop.sock";
            Broker.serveAt(sock, android.os.Process.SYSTEM_UID, 0);
            byte[] t = new byte[16];
            new java.security.SecureRandom().nextBytes(t);
            token = new java.math.BigInteger(1, t).toString(16);
            // the device world's host programs beside its system (components/device.sh), in the tree the world was made of
            // (device-world.sh: /system is a mount point for the broker, AHL_PATHS); a glibc process: no loader variables
            String bin = System.getenv("AHL_TREE") + "/device/host/bin/ahl_desktop_bridge";
            ProcessBuilder pb = new ProcessBuilder(bin, sock, System.getenv("AHL_B") + "/libahl_dbusbridge.so").redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(Zygote.log("desktop")));
            pb.environment().remove("LD_PRELOAD");
            pb.environment().remove("LD_LIBRARY_PATH");
            pb.environment().put("AHL_DESKTOP_TOKEN", token);
            process = pb.start();
            // its pid: java.lang.Process of the device ART has no pid() (libcore's ProcessManager keeps it in a field)
            try { java.lang.reflect.Field f = process.getClass().getDeclaredField("pid"); f.setAccessible(true); pid = f.getInt(process); }
            catch (ReflectiveOperationException e) { throw new java.io.IOException("the bridge's pid: " + e); }
            long end = System.currentTimeMillis() + 10000;
            while (bridge == null && process.isAlive() && System.currentTimeMillis() < end) DesktopBridge.class.wait(100);
        } catch (java.io.IOException | InterruptedException e) {
            throw new Dbus.Error("org.freedesktop.DBus.Error.NotSupported", "no desktop bridge: " + e);
        }
        if (bridge == null) throw new Dbus.Error("org.freedesktop.DBus.Error.NotSupported", "no desktop bridge (desktop.log)");
        D.log("broker: desktop bridge attached");
        return bridge;
    }

    /** an operation: the stream and descriptors out, the result in; an 'E' result is thrown */
    static In op(int code, Out o) throws Dbus.Error {
        IBinder b = bridge();
        Parcel d = Parcel.obtain(b), r = Parcel.obtain();
        try {
            o.writeTo(d);
            if (!b.transact(code, d, r, 0)) throw new Dbus.Error("org.freedesktop.DBus.Error.Failed", "desktop bridge: operation " + code + " refused");
            In in = new In(r);
            if (in.u8() == 'E') throw new Dbus.Error(in.str(), in.str());
            return in;
        } catch (android.os.RemoteException e) {
            throw new Dbus.Error("org.freedesktop.DBus.Error.Disconnected", "desktop bridge: " + e);
        } finally { d.recycle(); r.recycle(); }
    }
    /** an operation whose ahl.Dbus counterpart throws nothing: an error is logged */
    static In quiet(int code, Out o) {
        try { return op(code, o); } catch (Dbus.Error e) { D.log("broker: dbus: " + e.getMessage()); return null; }
    }

    // ---- the byte stream (broker/jni/dbus_bridge.c), little endian
    static final class Out {
        private final ByteArrayOutputStream b = new ByteArrayOutputStream();
        private final List<Integer> fds = new ArrayList<>();
        Out u8(int v) { b.write(v); return this; }
        Out i32(int v) { return raw(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()); }
        Out i64(long v) { return raw(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()); }
        Out f64(double v) { return raw(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(v).array()); }
        Out str(String s) {
            if (s == null) return i32(-1);
            byte[] u = s.getBytes(StandardCharsets.UTF_8);
            return i32(u.length).raw(u);
        }
        private Out raw(byte[] a) { b.write(a, 0, a.length); return this; }
        /** the parameters of a call, reply or signal, by their D-Bus signature (dbus_jni.c params) */
        Out params(String sig, Object[] args) { return typed("(" + (sig == null ? "" : sig) + ")", args); }

        /** dbus_jni.c fromJava: the value o as D-Bus type t */
        @SuppressWarnings("unchecked")
        Out typed(String t, Object o) {
            char c = t.charAt(0);
            switch (c) {
                case 'b': return u8((Boolean) o ? 1 : 0);
                case 'd': return f64(((Number) o).doubleValue());
                case 's': case 'o': case 'g': return str((String) o);
                case 'v': {   // Dbus.Var names its type, else by the Java class
                    if (o instanceof Dbus.Var) { Dbus.Var v = (Dbus.Var) o; return str(v.sig).typed(v.sig, v.value); }
                    String s = o instanceof String ? "s" : o instanceof Boolean ? "b" : o instanceof Integer ? "i" : o instanceof Long ? "x"
                            : o instanceof Double ? "d" : o instanceof byte[] ? "ay" : o instanceof Map ? "a{sv}" : "as";
                    return str(s).typed(s, o);
                }
                case 'a': {
                    if (t.equals("ay")) { byte[] a = (byte[]) o; return i32(a.length).raw(a); }
                    String el = t.substring(1, end(t, 1));
                    if (el.charAt(0) == '{') {
                        String k = el.substring(1, end(el, 1)), v = el.substring(1 + k.length(), el.length() - 1);
                        Map<Object, Object> m = (Map<Object, Object>) o;
                        i32(m.size());
                        for (Map.Entry<Object, Object> e : m.entrySet()) typed(k, e.getKey()).typed(v, e.getValue());
                        return this;
                    }
                    List<Object> l = (List<Object>) o;
                    i32(l.size());
                    for (Object x : l) typed(el, x);
                    return this;
                }
                case '(': {
                    Object[] a = (Object[]) o;
                    for (int i = 1, k = 0; i < t.length() - 1; k++) { int e = end(t, i); typed(t.substring(i, e), a[k]); i = e; }
                    return this;
                }
                case 'h': fds.add(((Number) o).intValue()); return i32(fds.size() - 1);
            }
            return i64(((Number) o).longValue());
        }
        void writeTo(Parcel p) throws Dbus.Error {
            p.writeByteArray(b.toByteArray());
            p.writeInt(fds.size());
            for (int fd : fds) {
                try (ParcelFileDescriptor f = ParcelFileDescriptor.fromFd(fd)) { p.writeFileDescriptor(f.getFileDescriptor()); }
                catch (java.io.IOException e) { throw new Dbus.Error("org.freedesktop.DBus.Error.InvalidArgs", "descriptor " + fd + ": " + e); }
            }
        }
    }
    /** the end of the complete type that begins at i in signature s */
    static int end(String s, int i) {
        char c = s.charAt(i);
        if (c == 'a') return end(s, i + 1);
        if (c != '(' && c != '{') return i + 1;
        int depth = 0;
        do { char x = s.charAt(i++); if (x == '(' || x == '{') depth++; else if (x == ')' || x == '}') depth--; } while (depth > 0);
        return i;
    }

    static final class In {
        private final ByteBuffer b;
        private final List<Integer> fds = new ArrayList<>();
        In(Parcel p) {
            byte[] a = p.createByteArray();
            b = ByteBuffer.wrap(a == null ? new byte[0] : a).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0, n = p.readInt(); i < n; i++) {
                ParcelFileDescriptor f = p.readFileDescriptor();
                fds.add(f == null ? -1 : f.detachFd());   // now the broker's, as the descriptors GIO hands out (dbus_jni.c)
            }
        }
        int u8() { return b.get() & 0xff; }
        int i32() { return b.getInt(); }
        long i64() { return b.getLong(); }
        String str() {
            int n = b.getInt();
            if (n < 0) return null;
            byte[] u = new byte[n]; b.get(u);
            return new String(u, StandardCharsets.UTF_8);
        }
        /** dbus_jni.c toJava */
        Object value() {
            int tag = u8(), n;
            switch (tag) {
                case 'N': return null;
                case 'b': return u8() != 0;
                case 'i': return i32();
                case 'l': return i64();
                case 'd': return b.getDouble();
                case 's': return str();
                case 'B': { byte[] a = new byte[i32()]; b.get(a); return a; }
                case 'L': { n = i32(); ArrayList<Object> l = new ArrayList<>(n); for (int i = 0; i < n; i++) l.add(value()); return l; }
                case 'M': { n = i32(); LinkedHashMap<Object, Object> m = new LinkedHashMap<>(); for (int i = 0; i < n; i++) m.put(value(), value()); return m; }
                case 'T': { n = i32(); Object[] a = new Object[n]; for (int i = 0; i < n; i++) a[i] = value(); return a; }
                case 'h': return fds.get(i32());
            }
            throw new IllegalStateException("desktop bridge: tag " + tag);
        }
    }
}
