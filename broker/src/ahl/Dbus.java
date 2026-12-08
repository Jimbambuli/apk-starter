package ahl;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The desktop's D-Bus (system and session bus) for the broker's hardware bridges, through GDBus (broker/jni/dbus_jni.c,
 * types there). A bridge opens a connection when an app first needs it and closes it when none does any more; with the
 * last one the GLib threads end. Signals, name changes and calls to exported objects run in order on one thread ("dbus",
 * ends when idle).
 */
final class Dbus {
    /** A value of D-Bus type v with a type that the Java class does not say (uint32, object paths, arrays ...). */
    static final class Var {
        final String sig; final Object value;
        Var(String sig, Object value) { this.sig = sig; this.value = value; }
    }
    static final class Error extends Exception {
        final String name;
        Error(String name, String message) { super(name + ": " + message); this.name = name; }
    }
    interface Signal { void on(String path, String itf, String member, Object[] args) throws Exception; }
    interface Name { void changed(boolean present) throws Exception; }
    /** A call to an exported object: returns {signature, result...}. */
    interface Method { Object[] call(String path, String itf, String method, Object[] args) throws Exception; }
    /** A call that is answered later: with nReply or nError, once. */
    interface Deferred { void call(long inv, String path, String itf, String method, Object[] args) throws Exception; }

    static final String PROPS = "org.freedesktop.DBus.Properties";
    static final java.util.concurrent.ThreadPoolExecutor EXEC = new java.util.concurrent.ThreadPoolExecutor(1, 1, 10, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.LinkedBlockingQueue<>(), r -> { Thread t = new Thread(r, "dbus"); t.setDaemon(true); return t; });
    static { EXEC.allowCoreThreadTimeOut(true); }
    static final Map<Integer, Object> HANDLERS = new ConcurrentHashMap<>();
    static final Map<Integer, Integer> SUBS = new ConcurrentHashMap<>();
    static final AtomicInteger ids = new AtomicInteger();
    static boolean loaded;

    final long c;
    final java.util.Set<Integer> mine = ConcurrentHashMap.newKeySet();   // handlers of this connection
    Dbus(long c) { this.c = c; }

    /** A new connection; throws if there is no such bus (no socket in the sandbox, no daemon). */
    static synchronized Dbus open(boolean system) throws Error {
        load();
        return new Dbus(nConnect(system));
    }
    void close() {
        for (int id : mine) { HANDLERS.remove(id); SUBS.remove(id); SUBTREES.remove(id); }
        nClose(c);
    }
    /** A connection to the bus at an address (AT-SPI's own bus). */
    static synchronized Dbus open(String address) throws Error {
        load();
        return new Dbus(nConnectAddress(address));
    }
    private static void load() throws Error {
        if (loaded) return;
        DesktopBridge.start();   // the bus connections are the desktop bridge's (no GIO in a bionic process)
        loaded = true;
    }
    static Dbus system() throws Error { return open(true); }
    static Dbus session() throws Error { return open(false); }
    static final boolean FLATPAK = new java.io.File("/.flatpak-info").exists();

    Object[] call(String dest, String path, String itf, String method, String sig, Object... args) throws Error {
        return (Object[]) nCall(c, dest, path, itf, method, sig, args, 10000);
    }
    /** A call that may wait for the user (portal dialogs, polkit). */
    Object[] callLong(String dest, String path, String itf, String method, String sig, Object... args) throws Error {
        return (Object[]) nCall(c, dest, path, itf, method, sig, args, Integer.MAX_VALUE);
    }
    Object get(String dest, String path, String itf, String prop) throws Error { return call(dest, path, PROPS, "Get", "ss", itf, prop)[0]; }
    void set(String dest, String path, String itf, String prop, String sig, Object v) throws Error {
        call(dest, path, PROPS, "Set", "ssv", itf, prop, new Var(sig, v));
    }
    @SuppressWarnings("unchecked") Map<String, Object> getAll(String dest, String path, String itf) throws Error {
        return (Map<String, Object>) call(dest, path, PROPS, "GetAll", "s", itf)[0];
    }
    /** null for path/itf/member: any. Returns a handle for unsubscribe. */
    int subscribe(String sender, String path, String itf, String member, Signal h) {
        int id = ids.incrementAndGet();
        mine.add(id);
        HANDLERS.put(id, h);
        SUBS.put(id, nSubscribe(c, id, sender, path, itf, member));
        return id;
    }
    void unsubscribe(int id) {
        Integer s = SUBS.remove(id);
        if (s != null) nUnsubscribe(c, s);
        HANDLERS.remove(id);
        mine.remove(id);
    }
    /** Called once with the current state, then on every change; start: an activatable service is started. */
    void watch(String name, boolean start, Name h) {
        int id = ids.incrementAndGet();
        mine.add(id);
        HANDLERS.put(id, h);
        nWatch(c, id, name, start);
    }
    int export(String path, String xml, Method h) throws Error { return exported(path, xml, h); }
    int exportDeferred(String path, String xml, Deferred h) throws Error { return exported(path, xml, h); }
    /** One interface. Returns a handle for unexport. */
    private int exported(String path, String xml, Object h) throws Error {
        int id = ids.incrementAndGet();
        mine.add(id);
        HANDLERS.put(id, h);
        SUBS.put(id, nExport(c, id, path, xml));
        return id;
    }
    /** All objects below path, with the interfaces of xml; the handler gets each call with its object's path. */
    int exportSubtree(String path, String xml, Method h) throws Error {
        int id = ids.incrementAndGet();
        mine.add(id);
        HANDLERS.put(id, h);
        SUBTREES.put(id, nExportSubtree(c, id, path, xml));
        return id;
    }
    static final Map<Integer, Integer> SUBTREES = new ConcurrentHashMap<>();
    void unexport(int id) {
        Integer t = SUBTREES.remove(id);
        if (t != null) nUnexportSubtree(c, t);
        Integer r = SUBS.remove(id);
        if (r != null) nUnexport(c, r);
        HANDLERS.remove(id);
        mine.remove(id);
    }
    void emit(String path, String itf, String member, String sig, Object... args) { nEmit(c, path, itf, member, sig, args); }
    String uniqueName() { return nUniqueName(c); }
    /** RequestName; true if this connection owns it now. */
    boolean own(String name) throws Error {
        return ((Number) call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "RequestName", "su", name, 4 /* DO_NOT_QUEUE */)[0]).intValue() == 1;
    }
    void release(String name) throws Error { call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "ReleaseName", "s", name); }

    // ---- from libahl_dbus (its GLib thread)
    static void onSignal(int id, String path, String itf, String member, Object args) {
        EXEC.execute(() -> {
            Signal h = (Signal) HANDLERS.get(id);
            if (h != null) try { h.on(path, itf, member, (Object[]) args); } catch (Throwable e) { D.log("broker: dbus " + itf + "." + member + ": " + e); }
        });
    }
    static void onName(int id, boolean present) {
        EXEC.execute(() -> {
            Name h = (Name) HANDLERS.get(id);
            if (h != null) try { h.changed(present); } catch (Throwable e) { D.log("broker: dbus name: " + e); }
        });
    }
    static void onCall(int id, long inv, String path, String itf, String member, Object args) {
        EXEC.execute(() -> {
            try {
                Object o = HANDLERS.get(id);
                if (o == null) return;   // closed meanwhile
                if (o instanceof Deferred) { ((Deferred) o).call(inv, path, itf, member, (Object[]) args); return; }
                Object[] r = ((Method) o).call(path, itf, member, (Object[]) args);
                nReply(inv, (String) r[0], java.util.Arrays.copyOfRange(r, 1, r.length));
            } catch (Error e) { nError(inv, e.name, String.valueOf(e.getMessage())); }
            catch (Throwable e) { D.log("broker: dbus call " + itf + "." + member + ": " + e); nError(inv, "org.freedesktop.DBus.Error.Failed", String.valueOf(e)); }
        });
    }

    // ---- the operations: the desktop bridge's (ahl.DesktopBridge)
    static long nConnect(boolean system) throws Error {
        return DesktopBridge.op(DesktopBridge.CONNECT, new DesktopBridge.Out().u8(system ? 1 : 0)).i64();
    }
    static long nConnectAddress(String address) throws Error {
        return DesktopBridge.op(DesktopBridge.CONNECT, new DesktopBridge.Out().u8(2).str(address)).i64();
    }
    static int nExportSubtree(long c, int id, String path, String xml) throws Error {
        return DesktopBridge.op(DesktopBridge.EXPORT_SUBTREE, new DesktopBridge.Out().i64(c).i32(id).str(path).str(xml)).i32();
    }
    static void nUnexportSubtree(long c, int reg) {
        DesktopBridge.quiet(DesktopBridge.UNEXPORT_SUBTREE, new DesktopBridge.Out().i64(c).i32(reg));
    }
    static String nUniqueName(long c) {
        DesktopBridge.In r = DesktopBridge.quiet(DesktopBridge.UNIQUE_NAME, new DesktopBridge.Out().i64(c));
        return r == null ? null : r.str();
    }
    static void nClose(long c) { DesktopBridge.quiet(DesktopBridge.CLOSE, new DesktopBridge.Out().i64(c)); }
    static Object nCall(long c, String dest, String path, String itf, String method, String sig, Object[] args, int timeout) throws Error {
        return DesktopBridge.op(DesktopBridge.CALL, new DesktopBridge.Out().i64(c).str(dest).str(path).str(itf).str(method).str(sig)
                .params(sig, args).i32(timeout)).value();
    }
    static int nSubscribe(long c, int id, String sender, String path, String itf, String member) {
        DesktopBridge.In r = DesktopBridge.quiet(DesktopBridge.SUBSCRIBE, new DesktopBridge.Out().i64(c).i32(id).str(sender).str(path).str(itf).str(member));
        return r == null ? 0 : r.i32();
    }
    static void nUnsubscribe(long c, int sub) {
        DesktopBridge.quiet(DesktopBridge.UNSUBSCRIBE, new DesktopBridge.Out().i64(c).i32(sub));
    }
    static void nWatch(long c, int id, String name, boolean start) {
        DesktopBridge.quiet(DesktopBridge.WATCH, new DesktopBridge.Out().i64(c).i32(id).str(name).u8(start ? 1 : 0));
    }
    static int nExport(long c, int id, String path, String xml) throws Error {
        return DesktopBridge.op(DesktopBridge.EXPORT, new DesktopBridge.Out().i64(c).i32(id).str(path).str(xml)).i32();
    }
    static void nUnexport(long c, int reg) { DesktopBridge.quiet(DesktopBridge.UNEXPORT, new DesktopBridge.Out().i64(c).i32(reg)); }
    static void nReply(long inv, String sig, Object[] args) {
        DesktopBridge.quiet(DesktopBridge.REPLY, new DesktopBridge.Out().i64(inv).str(sig).params(sig, args));
    }
    static void nError(long inv, String name, String msg) {
        DesktopBridge.quiet(DesktopBridge.ERROR, new DesktopBridge.Out().i64(inv).str(name).str(msg));
    }
    static void nEmit(long c, String path, String itf, String member, String sig, Object[] args) {
        DesktopBridge.quiet(DesktopBridge.EMIT, new DesktopBridge.Out().i64(c).str(path).str(itf).str(member).str(sig).params(sig, args));
    }
}
