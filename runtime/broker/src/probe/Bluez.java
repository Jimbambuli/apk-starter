package probe;

import java.util.*;
import java.util.concurrent.*;

/**
 * BlueZ (org.bluez on the system bus; in a Flatpak --system-talk-name=org.bluez) as the Bluetooth module sees it: one
 * connection while it has users, and a mirror of BlueZ's object tree. Observers and replies run in order on one thread
 * ("bluetooth", ends when idle), calls that may wait for a device or for the user on others.
 */
final class Bluez {
    interface Observer {
        void added(String path, String itf, Map<String, Object> props);
        void removed(String path, String itf, Map<String, Object> last);
        void changed(String path, String itf, Map<String, Object> changed);
        /** BlueZ went away, or came (back) with a new tree. */
        void reset(boolean present);
    }
    interface Reply { void on(Object[] r, Dbus.Error e) throws Exception; }

    static final String NAME = "org.bluez", ADAPTER = "org.bluez.Adapter1", DEVICE = "org.bluez.Device1", SERVICE = "org.bluez.GattService1",
            CHARACTERISTIC = "org.bluez.GattCharacteristic1", DESCRIPTOR = "org.bluez.GattDescriptor1", ADVERTISING = "org.bluez.LEAdvertisingManager1",
            GATT_MANAGER = "org.bluez.GattManager1", PROFILES = "org.bluez.ProfileManager1", TRANSPORT = "org.bluez.MediaTransport1",
            OM = "org.freedesktop.DBus.ObjectManager";
    private static ThreadFactory named(String n) { return r -> { Thread t = new Thread(r, n); t.setDaemon(true); return t; }; }
    private static final ThreadPoolExecutor EXEC = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), named("bluetooth"));
    static { EXEC.allowCoreThreadTimeOut(true); }
    private static final ExecutorService CALLS = new ThreadPoolExecutor(0, 64, 10, TimeUnit.SECONDS, new SynchronousQueue<>(), named("bluetooth-call"));

    private final List<Observer> observers;
    private final Map<String, Map<String, Map<String, Object>>> objects = new TreeMap<>();   // path -> interface -> properties
    private boolean present;
    private Conn conn;
    Bluez(List<Observer> observers) { this.observers = observers; }

    static void post(Runnable r) {
        EXEC.execute(() -> { try { r.run(); } catch (RuntimeException e) { D.log("broker: bluetooth: " + android.util.Log.getStackTraceString(e)); } });
    }
    static ScheduledFuture<?> later(Runnable r, long ms) { return Scheduling.TIMER.schedule(() -> post(r), ms, TimeUnit.MILLISECONDS); }

    /** The connection, closed after the last call on it. */
    private static final class Conn {
        final Dbus bus; private int calls; private boolean closed;
        Conn(Dbus b) { bus = b; }
        synchronized boolean enter() { if (closed) return false; calls++; return true; }
        void leave() { synchronized (this) { if (--calls > 0 || !closed) return; } bus.close(); }
        void close() { synchronized (this) { closed = true; if (calls > 0) return; } bus.close(); }
    }

    synchronized boolean running() { return conn != null; }
    /** Synchronous, so that the first user sees the state. */
    void start() {
        Conn c;
        try { c = new Conn(Dbus.system()); } catch (Dbus.Error e) { D.log("broker: bluetooth: " + e.getMessage()); return; }
        synchronized (this) { conn = c; }
        c.bus.subscribe(NAME, null, null, null, (p, i, m, a) -> post(() -> signal(p, i, m, a)));
        load();
        c.bus.watch(NAME, false, now -> post(() -> owner(now)));
    }
    void stop() {
        Conn c;
        synchronized (this) { c = conn; conn = null; objects.clear(); present = false; }
        if (c != null) c.close();
    }
    @SuppressWarnings("unchecked") private void load() {
        Map<String, Map<String, Map<String, Object>>> t = null;
        try { t = (Map<String, Map<String, Map<String, Object>>>) call("/", OM, "GetManagedObjects", "")[0]; }
        catch (Dbus.Error e) { D.log("broker: bluetooth: no BlueZ: " + e.getMessage()); }
        synchronized (this) {
            objects.clear();
            present = t != null;
            if (t != null) objects.putAll(t);
        }
    }
    private void owner(boolean now) {
        synchronized (this) { if (now == present || conn == null) return; }
        D.log("broker: bluetooth: BlueZ " + (now ? "there" : "gone"));
        if (now) load(); else synchronized (this) { objects.clear(); present = false; }
        for (Observer o : observers) o.reset(now);
    }
    @SuppressWarnings("unchecked") private void signal(String path, String itf, String member, Object[] a) {
        if (itf.equals(OM) && member.equals("InterfacesAdded")) {
            Map<String, Map<String, Object>> add = (Map<String, Map<String, Object>>) a[1];
            synchronized (this) { if (!present) return; objects.computeIfAbsent((String) a[0], k -> new HashMap<>()).putAll(add); }
            add.forEach((i, p) -> { for (Observer o : observers) o.added((String) a[0], i, p); });
        } else if (itf.equals(OM) && member.equals("InterfacesRemoved")) {
            Map<String, Map<String, Object>> last = new HashMap<>();
            synchronized (this) {
                Map<String, Map<String, Object>> m = objects.get(a[0]);
                if (m == null) return;
                for (Object i : (List<?>) a[1]) { Map<String, Object> p = m.remove(i); if (p != null) last.put((String) i, p); }
                if (m.isEmpty()) objects.remove(a[0]);
            }
            last.forEach((i, p) -> { for (Observer o : observers) o.removed((String) a[0], i, p); });
        } else if (itf.equals(Dbus.PROPS) && member.equals("PropertiesChanged")) {
            Map<String, Object> ch = (Map<String, Object>) a[1];
            synchronized (this) {
                Map<String, Map<String, Object>> m = objects.get(path);
                Map<String, Object> p = m == null ? null : m.get(a[0]);
                if (p == null) return;
                p.putAll(ch);
                for (Object x : (List<?>) a[2]) p.remove(x);
            }
            for (Observer o : observers) o.changed(path, (String) a[0], ch);
        }
    }

    // ---- the tree
    synchronized Map<String, Object> props(String path, String itf) {
        Map<String, Map<String, Object>> m = path == null ? null : objects.get(path);
        Map<String, Object> p = m == null ? null : m.get(itf);
        return p == null ? null : new HashMap<>(p);
    }
    synchronized Object get(String path, String itf, String prop) {
        Map<String, Map<String, Object>> m = path == null ? null : objects.get(path);
        Map<String, Object> p = m == null ? null : m.get(itf);
        return p == null ? null : p.get(prop);
    }
    boolean is(String path, String itf, String prop) { return Boolean.TRUE.equals(get(path, itf, prop)); }
    int num(String path, String itf, String prop, int def) { Object o = get(path, itf, prop); return o instanceof Number ? ((Number) o).intValue() : def; }
    synchronized boolean has(String path, String itf) { return path != null && objects.containsKey(path) && objects.get(path).containsKey(itf); }
    /** The paths with itf, sorted; below prefix. */
    synchronized List<String> paths(String itf, String prefix) {
        List<String> l = new ArrayList<>();
        objects.forEach((p, m) -> { if (m.containsKey(itf) && p.startsWith(prefix + "/")) l.add(p); });
        return l;
    }
    /** The adapter in use: the first one that is switched on, else the first; null: none. */
    String adapter() {
        String first = null;
        for (String p : paths(ADAPTER, "")) {
            if (first == null) first = p;
            if (is(p, ADAPTER, "Powered")) return p;
        }
        return first;
    }
    /** The device object of an address (there may be none). */
    String device(String address) {
        String a = adapter();
        return a == null ? null : a + "/dev_" + address.toUpperCase(Locale.ROOT).replace(':', '_');
    }
    /** The address of a device object of the adapter in use, else null. */
    String address(String path) {
        String a = adapter();
        if (a == null || !path.startsWith(a + "/dev_") || path.indexOf('/', a.length() + 1) >= 0) return null;
        return path.substring(a.length() + 5).replace('_', ':');
    }

    // ---- calls
    private Conn enter() throws Dbus.Error {
        Conn c;
        synchronized (this) { c = conn; }
        if (c == null || !c.enter()) throw new Dbus.Error("org.bluez.Error.NotReady", "not connected");
        return c;
    }
    /** A call that BlueZ answers at once. */
    Object[] call(String path, String itf, String method, String sig, Object... args) throws Dbus.Error {
        Conn c = enter();
        try { return c.bus.call(NAME, path, itf, method, sig, args); } finally { c.leave(); }
    }
    /** A call that may take long; r (may be null) runs on the module's thread. */
    void async(String path, String itf, String method, String sig, Object[] args, Reply r) {
        CALLS.execute(() -> {
            Object[] res = null; Dbus.Error err = null;
            try { Conn c = enter(); try { res = c.bus.callLong(NAME, path, itf, method, sig, args); } finally { c.leave(); } }
            catch (Dbus.Error e) { err = e; }
            Object[] fr = res; Dbus.Error fe = err;
            if (r != null) post(() -> { try { r.on(fr, fe); } catch (Exception e) { D.log("broker: bluetooth: " + android.util.Log.getStackTraceString(e)); } });
            else if (fe != null) D.log("broker: bluetooth: " + method + ": " + fe.getMessage());
        });
    }
    void set(String path, String itf, String prop, String sig, Object v) {
        async(path, Dbus.PROPS, "Set", "ssv", new Object[] {itf, prop, new Dbus.Var(sig, v)}, null);
    }
    interface Export { int on(Dbus b) throws Dbus.Error; }
    /** An exported object; returns what takes it back. */
    Runnable export(Export x) throws Dbus.Error {
        Conn c = enter();
        try {
            int id = x.on(c.bus);
            return () -> { if (c.enter()) try { c.bus.unexport(id); } finally { c.leave(); } };
        } finally { c.leave(); }
    }
    void emit(String path, String itf, String member, String sig, Object... args) {
        try { Conn c = enter(); try { c.bus.emit(path, itf, member, sig, args); } finally { c.leave(); } } catch (Dbus.Error e) { }
    }
    /** "org.bluez.Error.InProgress" -> "InProgress" */
    static String error(Dbus.Error e) { return e == null ? null : e.name.substring(e.name.lastIndexOf('.') + 1); }
}
