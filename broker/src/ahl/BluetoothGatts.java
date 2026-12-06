package ahl;

import android.bluetooth.*;
import android.content.AttributionSource;
import android.os.Binder;
import android.os.IBinder;
import android.os.ParcelUuid;
import android.os.RemoteException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;

/**
 * GattService on BlueZ: GATT clients (Device1, GattService1 ...: the handles are those of the object paths) and GATT servers
 * (GattManager1; each added service is an application of its own, as BlueZ reads an application only once).
 * Clients: a link that a client made is closed when no client of ours wants it any more; one the desktop had stays.
 * Not in BlueZ's D-Bus API, and answered without the radio: PHY (GATT_REQUEST_NOT_SUPPORTED), connection parameters, the
 * RSSI of a link (the last advertisement's, else GATT_FAILURE). The MTU is the one BlueZ exchanged when it connected.
 * Servers: BlueZ keeps the client configuration itself and does not say who subscribed (a write of the descriptor is reported for
 * each connected device), a notification goes to all subscribers, included services are not published.
 */
final class BluetoothGatts extends IBluetoothGatt.Stub implements Bluetooth.Part {
    static final int ERROR = 0x85, PEER_USER = 0x13, TIMEOUT = 0x08, LOCAL_HOST = 0x16;   // gatt_api.h, hci_error_code.h
    static final long DIRECT_MS = 30000;
    static final UUID CCCD = uuid(0x2902);
    static UUID uuid(int u) { return new UUID((long) u << 32 | 0x1000, 0x800000805F9B34FBL); }
    /** GattUtil: services whose attributes need BLUETOOTH_PRIVILEGED */
    private static final Set<UUID> RESTRICTED = new HashSet<>(List.of(UUID.fromString("AB5E0001-5A21-4F05-BC7D-AF01F617B664"), uuid(0xFFFD),
            uuid(0x1844), uuid(0x1845), uuid(0x1843), uuid(0x1850), uuid(0x184E), uuid(0x184F), uuid(0x1854), uuid(0x1853), uuid(0x1846)));
    private static final UUID HID = uuid(0x1812);
    private static final Set<UUID> HID_CHARS = Set.of(uuid(0x2A4A), uuid(0x2A4B), uuid(0x2A4C), uuid(0x2A4D));

    final Bluetooth bt;
    BluetoothGatts(Bluetooth bt) { this.bt = bt; }
    private boolean may(AttributionSource s, String what) { return bt.allowed(Bluetooth.CONNECT, s, "GattService." + what + "()"); }
    private interface Call { void run() throws RemoteException; }
    /** oneway: never inside the app's call */
    private static void tell(Call c) { Bluez.post(() -> { try { c.run(); } catch (RemoteException e) { } }); }
    private String path(BluetoothDevice d) { return bt.bz.device(d.getAddress()); }

    public void died(int pid) {
        for (Client c : clients.values()) if (c.o.pid == pid) drop(c);
        for (Server s : servers.values()) if (s.o.pid == pid) drop(s);
    }
    public void off() {
        for (Client c : clients.values()) { c.want = false; stopSearching(c); }
        for (Server s : servers.values()) drop(s);
    }

    // ================ clients
    private static final class Client {
        final IBluetoothGattCallback cb; final Bluetooth.Owner o;
        String address; BluetoothDevice device;
        boolean want, direct, linked, leaving, search, reliable;   // want: connect until disconnect; linked: the link is ours to close; leaving: it is being closed for the app
        volatile boolean connected;                       // as the app knows it
        final Set<Integer> notify = new HashSet<>();
        final Set<String> subscribed = new HashSet<>();   // characteristics it enabled (CCCD)
        ScheduledFuture<?> timeout;
        Client(IBluetoothGattCallback cb, Bluetooth.Owner o) { this.cb = cb; this.o = o; }
    }
    private final Map<IBinder, Client> clients = new ConcurrentHashMap<>();
    private Client client(IBluetoothGattCallback cb) { Client c = cb == null ? null : clients.get(cb.asBinder()); return c != null && c.o.uid == Binder.getCallingUid() ? c : null; }
    private List<Client> of(String address) { List<Client> l = new ArrayList<>(); for (Client c : clients.values()) if (address.equals(c.address)) l.add(c); return l; }

    public List<BluetoothDevice> getDevicesMatchingConnectionStates(int[] states, AttributionSource s) {
        List<BluetoothDevice> l = new ArrayList<>();
        if (!may(s, "getDevicesMatchingConnectionStates")) return l;
        for (String a : bt.addresses()) if (bt.type(a) != BluetoothDevice.DEVICE_TYPE_CLASSIC)
            for (int x : states) if (x == (bt.connected(a) ? BluetoothProfile.STATE_CONNECTED : BluetoothProfile.STATE_DISCONNECTED)) { l.add(bt.device(a)); break; }
        return l;
    }
    public void registerClient(ParcelUuid id, IBluetoothGattCallback cb, boolean eatt, int transport, AttributionSource s) {
        Broker.who("bluetooth.registerClient");
        if (!may(s, "registerClient")) return;
        clients.putIfAbsent(cb.asBinder(), new Client(cb, new Bluetooth.Owner(s.getPackageName())));
        tell(() -> cb.onClientRegistered(BluetoothGatt.GATT_SUCCESS));
    }
    public void unregisterClient(IBluetoothGattCallback cb, AttributionSource s) {
        Client c = may(s, "unregisterClient") ? client(cb) : null;
        // out of the map at once: an app that disconnected unregisters and registers the same callback again with its next
        // connect(); a removal posted to the module's thread could overtake that registration and take it away again
        if (c != null) { clients.remove(c.cb.asBinder(), c); Bluez.post(() -> unlink(c)); }
    }
    private void drop(Client c) { clients.remove(c.cb.asBinder()); unlink(c); }

    public void clientConnect(IBluetoothGattCallback cb, BluetoothDevice d, int addressType, boolean direct, int transport, boolean opportunistic, int phy, AttributionSource s) {
        Client c = may(s, "clientConnect") ? client(cb) : null;
        if (c != null) Bluez.post(() -> {
            c.address = d.getAddress(); c.device = d; c.want = true; c.direct = direct;
            if (c.timeout != null) c.timeout.cancel(false);
            if (direct) c.timeout = Bluez.later(() -> { if (c.want && !c.connected) fail(c); }, DIRECT_MS);
            connect(c);
        });
    }
    private void fail(Client c) {
        c.want = c.linked = false;
        if (c.timeout != null) c.timeout.cancel(false);
        stopSearching(c);
        report(c, ERROR, false);
    }
    /** A device BlueZ does not know (yet) has no object: discover until it advertises. */
    private final Set<Client> searching = Collections.synchronizedSet(new HashSet<>());
    boolean searching() { return !searching.isEmpty(); }
    private void stopSearching(Client c) { if (searching.remove(c)) bt.updateSession(); }
    private void connect(Client c) {
        if (!c.want || c.connected || !clients.containsKey(c.cb.asBinder())) return;
        String p = bt.bz.device(c.address);
        if (!bt.bz.has(p, Bluez.DEVICE)) { if (searching.add(c)) bt.updateSession(); return; }
        stopSearching(c);
        if (closing.contains(c.address)) return;   // after that
        if (bt.connected(c.address)) { up(c); return; }   // the desktop's link, or another client's
        c.linked = true;
        bt.bz.async(p, Bluez.DEVICE, "Connect", "", new Object[0], (r, e) -> {
            if (!c.want || c.connected) { if (!c.want && e == null) closeLink(c.address); return; }
            if (e == null ? bt.connected(c.address) : "AlreadyConnected".equals(Bluez.error(e))) { up(c); return; }
            if (e == null) return;   // Connected follows
            D.log("broker: bluetooth: connect: " + e.getMessage());
            if (c.direct) fail(c); else Bluez.later(() -> connect(c), 2000);
        });
    }
    private void up(Client c) {
        if (!c.want || c.connected) return;
        if (c.timeout != null) c.timeout.cancel(false);
        report(c, BluetoothGatt.GATT_SUCCESS, true);
        searched(c);
    }
    private void report(Client c, int status, boolean connected) {
        c.connected = connected;
        c.leaving = false;
        if (!connected) { c.search = false; c.notify.clear(); c.subscribed.clear(); }
        try { c.cb.onClientConnectionState(status, connected, c.device); } catch (RemoteException e) { }
    }
    /** true: the link is being closed. */
    private boolean unlink(Client c) {
        c.want = false;
        stopSearching(c);
        if (c.timeout != null) c.timeout.cancel(false);
        for (String p : new ArrayList<>(c.subscribed)) unsubscribe(c, p);
        if (c.address == null || !c.linked) return false;
        c.linked = false;
        return closeLink(c.address);
    }
    private final Set<String> closing = new HashSet<>();
    private boolean closeLink(String address) {
        for (Client o : of(address)) if (o.want) { o.linked = true; return false; }
        String p = bt.bz.device(address);
        if (!bt.bz.has(p, Bluez.DEVICE)) return false;
        closing.add(address);
        bt.bz.async(p, Bluez.DEVICE, "Disconnect", "", new Object[0], (r, e) -> {
            closing.remove(address);
            for (Client c : of(address)) if (c.leaving) report(c, BluetoothGatt.GATT_SUCCESS, false);
            for (Client c : of(address)) connect(c);
        });
        return true;
    }
    public void clientDisconnect(IBluetoothGattCallback cb, BluetoothDevice d, AttributionSource s) {
        Client c = may(s, "clientDisconnect") ? client(cb) : null;
        if (c != null) Bluez.post(() -> { boolean was = c.connected; if (unlink(c) && was) c.leaving = true; else if (was) report(c, BluetoothGatt.GATT_SUCCESS, false); });
    }
    public void clientSetPreferredPhy(IBluetoothGattCallback cb, BluetoothDevice d, int tx, int rx, int options, AttributionSource s) {
        if (may(s, "clientSetPreferredPhy")) tell(() -> cb.onPhyUpdate(d, BluetoothDevice.PHY_LE_1M, BluetoothDevice.PHY_LE_1M, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED));
    }
    public void clientReadPhy(IBluetoothGattCallback cb, BluetoothDevice d, AttributionSource s) {
        if (may(s, "clientReadPhy")) tell(() -> cb.onPhyRead(d, BluetoothDevice.PHY_LE_1M, BluetoothDevice.PHY_LE_1M, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED));
    }
    public void refreshDevice(IBluetoothGattCallback cb, BluetoothDevice d, AttributionSource s) { may(s, "refreshDevice"); }

    // ---- the device's attributes
    public void discoverServices(IBluetoothGattCallback cb, BluetoothDevice d, AttributionSource s) {
        Client c = may(s, "discoverServices") ? client(cb) : null;
        if (c != null) Bluez.post(() -> { if (c.connected) { c.search = true; searched(c); } });
    }
    public void discoverServiceByUuid(IBluetoothGattCallback cb, BluetoothDevice d, ParcelUuid u, AttributionSource s) { discoverServices(cb, d, s); }
    private void searched(Client c) {
        String p = bt.bz.device(c.address);
        if (!c.search || !bt.bz.is(p, Bluez.DEVICE, "ServicesResolved")) return;
        c.search = false;
        try { c.cb.onSearchComplete(c.device, database(p), BluetoothGatt.GATT_SUCCESS); } catch (RemoteException e) { }
    }
    /** service0010, char0011, desc0013 */
    private static int handle(String path) { try { return Integer.parseInt(path.substring(path.length() - 4), 16); } catch (RuntimeException e) { return -1; } }
    private static final String[] FLAGS = {"broadcast", "read", "write-without-response", "write", "notify", "indicate", "authenticated-signed-writes", "extended-properties"};   // PROPERTY_ bits
    private UUID uuid(String path, String itf) { Object u = bt.bz.get(path, itf, "UUID"); return u == null ? null : UUID.fromString((String) u); }
    private List<BluetoothGattService> database(String dev) {
        Map<String, BluetoothGattService> services = new TreeMap<>();
        Map<String, BluetoothGattCharacteristic> chars = new HashMap<>();
        for (String p : bt.bz.paths(Bluez.SERVICE, dev)) {
            UUID u = uuid(p, Bluez.SERVICE);
            if (u != null) services.put(p, new BluetoothGattService(u, handle(p), Boolean.FALSE.equals(bt.bz.get(p, Bluez.SERVICE, "Primary")) ? BluetoothGattService.SERVICE_TYPE_SECONDARY : BluetoothGattService.SERVICE_TYPE_PRIMARY));
        }
        services.forEach((p, s) -> {
            Object inc = bt.bz.get(p, Bluez.SERVICE, "Includes");
            if (inc != null) for (Object x : (List<?>) inc) if (services.containsKey(x)) s.addIncludedService(services.get(x));
        });
        for (String p : bt.bz.paths(Bluez.CHARACTERISTIC, dev)) {
            BluetoothGattService s = services.get(String.valueOf(bt.bz.get(p, Bluez.CHARACTERISTIC, "Service")));
            UUID u = uuid(p, Bluez.CHARACTERISTIC);
            if (s == null || u == null) continue;
            int props = 0;
            Object f = bt.bz.get(p, Bluez.CHARACTERISTIC, "Flags");
            if (f != null) for (int i = 0; i < FLAGS.length; i++) if (((List<?>) f).contains(FLAGS[i])) props |= 1 << i;
            BluetoothGattCharacteristic c = new BluetoothGattCharacteristic(u, handle(p), props, 0);
            s.addCharacteristic(c);
            chars.put(p, c);
        }
        for (String p : bt.bz.paths(Bluez.DESCRIPTOR, dev)) {
            BluetoothGattCharacteristic c = chars.get(String.valueOf(bt.bz.get(p, Bluez.DESCRIPTOR, "Characteristic")));
            UUID u = uuid(p, Bluez.DESCRIPTOR);
            if (c != null && u != null) c.addDescriptor(new BluetoothGattDescriptor(u, handle(p), 0));
        }
        return new ArrayList<>(services.values());
    }
    /** The attribute's object, for a connected client; enforcePrivilegedPermissionIfNeededForHandle. */
    private String attribute(Client c, String itf, int handle) {
        if (c == null || !c.connected) return null;
        for (String p : bt.bz.paths(itf, bt.bz.device(c.address))) if (handle(p) == handle) {
            String ch = itf.equals(Bluez.DESCRIPTOR) ? (String) bt.bz.get(p, itf, "Characteristic") : p, sv = (String) bt.bz.get(ch, Bluez.CHARACTERISTIC, "Service");
            UUID su = uuid(sv, Bluez.SERVICE), cu = uuid(ch, Bluez.CHARACTERISTIC);
            if (RESTRICTED.contains(su) || HID.equals(su) && HID_CHARS.contains(cu)) Bluetooth.enforcePrivileged();
            return p;
        }
        return null;
    }
    /** BlueZ's errors (gatt-client.c create_gatt_dbus_error) as ATT status */
    private static int status(Dbus.Error e, boolean write) {
        if (e == null) return BluetoothGatt.GATT_SUCCESS;
        int i = e.getMessage().indexOf("ATT error: 0x");
        if (i >= 0) try { return Integer.parseInt(e.getMessage().substring(i + 13, i + 15), 16); } catch (RuntimeException x) { }
        switch (Bluez.error(e)) {
            case "NotPermitted": return write ? BluetoothGatt.GATT_WRITE_NOT_PERMITTED : BluetoothGatt.GATT_READ_NOT_PERMITTED;
            case "NotAuthorized": return BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION;
            case "InvalidOffset": return BluetoothGatt.GATT_INVALID_OFFSET;
            case "InvalidValueLength": return BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH;
            case "NotSupported": return BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED;
            default: return ERROR;
        }
    }
    private static byte[] value(Object[] r) { return r == null ? new byte[0] : (byte[]) r[0]; }
    private static final Map<String, Object> NONE = new HashMap<>();

    public void readCharacteristic(IBluetoothGattCallback cb, BluetoothDevice d, int handle, int auth, AttributionSource s) {
        String p = may(s, "readCharacteristic") ? attribute(client(cb), Bluez.CHARACTERISTIC, handle) : null;
        if (p != null) bt.bz.async(p, Bluez.CHARACTERISTIC, "ReadValue", "a{sv}", new Object[] {NONE}, (r, e) -> cb.onCharacteristicRead(d, status(e, false), handle, value(r)));
    }
    public void readUsingCharacteristicUuid(IBluetoothGattCallback cb, BluetoothDevice d, ParcelUuid u, int start, int end, int auth, AttributionSource s) {
        if (!may(s, "readUsingCharacteristicUuid")) return;
        for (String p : bt.bz.paths(Bluez.CHARACTERISTIC, path(d)))
            if (handle(p) >= start && handle(p) <= end && u.getUuid().equals(uuid(p, Bluez.CHARACTERISTIC))) { readCharacteristic(cb, d, handle(p), auth, s); return; }
    }
    public int writeCharacteristic(IBluetoothGattCallback cb, BluetoothDevice d, int handle, int type, int auth, byte[] v, AttributionSource s) {
        if (!may(s, "writeCharacteristic")) return BluetoothStatusCodes.ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION;
        Client c = client(cb);
        String p = attribute(c, Bluez.CHARACTERISTIC, handle);
        if (p == null || v == null) return BluetoothStatusCodes.ERROR_DEVICE_NOT_CONNECTED;
        String t = c.reliable ? "reliable" : type == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT ? "request" : "command";
        bt.bz.async(p, Bluez.CHARACTERISTIC, "WriteValue", "aya{sv}", new Object[] {v, Map.of("type", t)}, (r, e) -> cb.onCharacteristicWrite(d, status(e, true), handle, v));
        return BluetoothStatusCodes.SUCCESS;
    }
    public void readDescriptor(IBluetoothGattCallback cb, BluetoothDevice d, int handle, int auth, AttributionSource s) {
        String p = may(s, "readDescriptor") ? attribute(client(cb), Bluez.DESCRIPTOR, handle) : null;
        if (p != null) bt.bz.async(p, Bluez.DESCRIPTOR, "ReadValue", "a{sv}", new Object[] {NONE}, (r, e) -> cb.onDescriptorRead(d, status(e, false), handle, value(r)));
    }
    public int writeDescriptor(IBluetoothGattCallback cb, BluetoothDevice d, int handle, int auth, byte[] v, AttributionSource s) {
        if (!may(s, "writeDescriptor")) return BluetoothStatusCodes.ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION;
        Client c = client(cb);
        String p = attribute(c, Bluez.DESCRIPTOR, handle);
        if (p == null || v == null) return BluetoothStatusCodes.ERROR_DEVICE_NOT_CONNECTED;
        Bluez.Reply done = (r, e) -> cb.onDescriptorWrite(d, status(e, true), handle, v);
        if (!CCCD.equals(uuid(p, Bluez.DESCRIPTOR)) || v.length != 2) {
            bt.bz.async(p, Bluez.DESCRIPTOR, "WriteValue", "aya{sv}", new Object[] {v, NONE}, done);
            return BluetoothStatusCodes.SUCCESS;
        }
        String ch = (String) bt.bz.get(p, Bluez.DESCRIPTOR, "Characteristic");
        Bluez.post(() -> {
            try {
                if ((v[0] & 3) == 0) { unsubscribe(c, ch); done.on(null, null); return; }
                boolean first = subscribers(ch) == 0;
                c.subscribed.add(ch);
                if (!first) { done.on(null, null); return; }
                bt.bz.async(ch, Bluez.CHARACTERISTIC, "StartNotify", "", new Object[0], (r, e) -> { if (e != null) c.subscribed.remove(ch); done.on(r, e); });
            } catch (Exception e) { D.log("broker: bluetooth: notifications of " + ch + ": " + e); }
        });
        return BluetoothStatusCodes.SUCCESS;
    }
    /** BlueZ counts a subscription once for the connection that all apps share. */
    private int subscribers(String ch) { int n = 0; for (Client c : clients.values()) if (c.subscribed.contains(ch)) n++; return n; }
    private void unsubscribe(Client c, String ch) {
        if (c.subscribed.remove(ch) && subscribers(ch) == 0 && bt.bz.has(ch, Bluez.CHARACTERISTIC)) bt.bz.async(ch, Bluez.CHARACTERISTIC, "StopNotify", "", new Object[0], null);
    }
    public void registerForNotification(IBluetoothGattCallback cb, BluetoothDevice d, int handle, boolean on, AttributionSource s) {
        Client c = may(s, "registerForNotification") ? client(cb) : null;
        if (attribute(c, Bluez.CHARACTERISTIC, handle) != null) Bluez.post(() -> { if (on) c.notify.add(handle); else c.notify.remove(handle); });
    }
    public void beginReliableWrite(BluetoothDevice d, AttributionSource s) {
        if (may(s, "beginReliableWrite")) for (Client c : of(d.getAddress())) if (c.o.uid == s.getUid()) c.reliable = true;
    }
    /** BlueZ runs each "reliable" write at once: nothing is left to execute. */
    public void endReliableWrite(IBluetoothGattCallback cb, BluetoothDevice d, boolean execute, AttributionSource s) {
        Client c = may(s, "endReliableWrite") ? client(cb) : null;
        if (c == null) return;
        c.reliable = false;
        tell(() -> cb.onExecuteWrite(d, BluetoothGatt.GATT_SUCCESS));
    }
    public void readRemoteRssi(IBluetoothGattCallback cb, BluetoothDevice d, AttributionSource s) {
        if (!may(s, "readRemoteRssi")) return;
        Object r = bt.prop(d, "RSSI");
        tell(() -> cb.onReadRemoteRssi(d, Bluetooth.num(r, 0), r == null ? BluetoothGatt.GATT_FAILURE : BluetoothGatt.GATT_SUCCESS));
    }
    public void configureMTU(IBluetoothGattCallback cb, BluetoothDevice d, int mtu, AttributionSource s) {
        if (!may(s, "configureMTU")) return;
        int m = 23;
        for (String p : bt.bz.paths(Bluez.CHARACTERISTIC, path(d))) { m = bt.bz.num(p, Bluez.CHARACTERISTIC, "MTU", 23); break; }
        int r = m;
        tell(() -> cb.onConfigureMTU(d, r, BluetoothGatt.GATT_SUCCESS));
    }
    public void connectionParameterUpdate(IBluetoothGattCallback cb, BluetoothDevice d, int priority, AttributionSource s) { may(s, "connectionParameterUpdate"); }
    public void leConnectionUpdate(IBluetoothGattCallback cb, BluetoothDevice d, int min, int max, int latency, int timeout, int minLen, int maxLen, AttributionSource s) { may(s, "leConnectionUpdate"); }
    public int subrateModeRequest(IBluetoothGattCallback cb, BluetoothDevice d, int mode, AttributionSource s) { may(s, "subrateModeRequest"); return BluetoothStatusCodes.FEATURE_NOT_SUPPORTED; }
    public void disconnectAll(AttributionSource s) { may(s, "disconnectAll"); Bluetooth.enforcePrivileged(); }

    // ---- Bluez.Observer
    public void added(String path, String itf, Map<String, Object> p) {
        String a = itf.equals(Bluez.DEVICE) ? bt.bz.address(path) : null;
        if (a == null) return;
        for (Client c : of(a)) if (searching.contains(c)) connect(c);
        if (Boolean.TRUE.equals(p.get("Connected"))) serverLink(a, true);
    }
    public void removed(String path, String itf, Map<String, Object> last) {
        String a = itf.equals(Bluez.DEVICE) ? bt.bz.address(path) : null;
        if (a != null) down(a, TIMEOUT);
    }
    private void down(String address, int status) {
        for (Client c : of(address)) if (c.connected) {
            report(c, c.leaving ? BluetoothGatt.GATT_SUCCESS : status, false);
            c.linked = false;
            if (c.want && !c.direct) connect(c); else c.want = false;   // autoConnect: again in the background
        }
        serverLink(address, false);
    }
    public void changed(String path, String itf, Map<String, Object> ch) {
        if (itf.equals(Bluez.DEVICE)) {
            String a = bt.bz.address(path);
            if (a == null) return;
            if (Boolean.TRUE.equals(ch.get("Connected"))) { for (Client c : of(a)) up(c); serverLink(a, true); }
            else if (Boolean.FALSE.equals(ch.get("Connected"))) down(a, PEER_USER);   // BlueZ does not say why
            if (Boolean.TRUE.equals(ch.get("ServicesResolved"))) for (Client c : of(a)) if (c.connected) searched(c);
        } else if (itf.equals(Bluez.CHARACTERISTIC) && ch.get("Value") instanceof byte[] && bt.bz.is(path, itf, "Notifying")) {   // a read sets Value too
            int i = path.indexOf("/dev_"), end = i < 0 ? -1 : path.indexOf('/', i + 1);
            String a = end < 0 ? null : bt.bz.address(path.substring(0, end));
            if (a == null) return;
            int h = handle(path);
            for (Client c : of(a)) if (c.connected && c.notify.contains(h)) try { c.cb.onNotify(c.device, h, (byte[]) ch.get("Value")); } catch (RemoteException e) { }
        }
    }
    public void reset(boolean present) {
        for (Client c : clients.values()) if (c.connected) { report(c, LOCAL_HOST, false); c.linked = false; c.want = false; }
        for (Server s : servers.values()) drop(s);
    }

    // ================ servers
    private static final class App {
        String path; BluetoothGattService service; boolean registered;
        final List<Runnable> exports = new ArrayList<>();
        final Map<String, Object> objects = new LinkedHashMap<>();    // path -> interfaces, for GetManagedObjects
        final Map<Integer, String> chars = new HashMap<>();           // handle -> path
    }
    private static final class Server {
        final IBluetoothGattServerCallback cb; final Bluetooth.Owner o;
        final List<App> apps = new CopyOnWriteArrayList<>();
        final Map<Integer, Request> requests = new ConcurrentHashMap<>();
        Server(IBluetoothGattServerCallback cb, Bluetooth.Owner o) { this.cb = cb; this.o = o; }
    }
    private static final class Request {
        final long inv; final boolean read; ScheduledFuture<?> timeout;
        Request(long inv, boolean read) { this.inv = inv; this.read = read; }
    }
    private final Map<IBinder, Server> servers = new ConcurrentHashMap<>();
    private Server server(IBluetoothGattServerCallback cb) { Server s = cb == null ? null : servers.get(cb.asBinder()); return s != null && s.o.uid == Binder.getCallingUid() ? s : null; }
    private int nextHandle = 1, nextApp, nextRequest;   // on the module's thread

    public void registerServer(ParcelUuid id, IBluetoothGattServerCallback cb, boolean eatt, int transport, AttributionSource s) {
        Broker.who("bluetooth.registerServer");
        if (!may(s, "registerServer")) return;
        servers.putIfAbsent(cb.asBinder(), new Server(cb, new Bluetooth.Owner(s.getPackageName())));
        tell(() -> {
            cb.onServerRegistered(BluetoothGatt.GATT_SUCCESS);
            for (String a : bt.addresses()) if (bt.connected(a) && bt.type(a) != BluetoothDevice.DEVICE_TYPE_CLASSIC) cb.onServerConnectionState(BluetoothGatt.GATT_SUCCESS, true, bt.device(a));
        });
    }
    private void serverLink(String address, boolean on) {
        if (bt.type(address) == BluetoothDevice.DEVICE_TYPE_CLASSIC) return;
        for (Server s : servers.values()) try { s.cb.onServerConnectionState(on ? BluetoothGatt.GATT_SUCCESS : PEER_USER, on, bt.device(address)); } catch (RemoteException e) { }
    }
    public void unregisterServer(IBluetoothGattServerCallback cb, AttributionSource s) {
        Server v = may(s, "unregisterServer") ? server(cb) : null;
        if (v != null) Bluez.post(() -> drop(v));
    }
    private void drop(Server s) {
        servers.remove(s.cb.asBinder());
        for (App a : s.apps) remove(s, a);
        for (Integer r : s.requests.keySet()) answer(s, r, BluetoothGatt.GATT_FAILURE, null);
    }
    public void serverConnect(IBluetoothGattServerCallback cb, BluetoothDevice d, int addressType, boolean direct, int transport, AttributionSource s) {
        Server v = may(s, "serverConnect") ? server(cb) : null;
        if (v != null && bt.bz.has(path(d), Bluez.DEVICE)) bt.bz.async(path(d), Bluez.DEVICE, "Connect", "", new Object[0], null);
    }
    public void serverDisconnect(IBluetoothGattServerCallback cb, BluetoothDevice d, AttributionSource s) {
        Server v = may(s, "serverDisconnect") ? server(cb) : null;
        if (v != null && bt.bz.has(path(d), Bluez.DEVICE)) bt.bz.async(path(d), Bluez.DEVICE, "Disconnect", "", new Object[0], null);
    }
    public void serverSetPreferredPhy(IBluetoothGattServerCallback cb, BluetoothDevice d, int tx, int rx, int options, AttributionSource s) {
        if (may(s, "serverSetPreferredPhy")) tell(() -> cb.onPhyUpdate(d, BluetoothDevice.PHY_LE_1M, BluetoothDevice.PHY_LE_1M, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED));
    }
    public void serverReadPhy(IBluetoothGattServerCallback cb, BluetoothDevice d, AttributionSource s) {
        if (may(s, "serverReadPhy")) tell(() -> cb.onPhyRead(d, BluetoothDevice.PHY_LE_1M, BluetoothDevice.PHY_LE_1M, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED));
    }

    private static final String VALUE = "<method name='ReadValue'><arg type='a{sv}' direction='in'/><arg type='ay' direction='out'/></method>"
            + "<method name='WriteValue'><arg type='ay' direction='in'/><arg type='a{sv}' direction='in'/></method>";
    private static final String XML_OM = "<node><interface name='" + Bluez.OM + "'><method name='GetManagedObjects'><arg type='a{oa{sa{sv}}}' direction='out'/></method></interface></node>",
            XML_CHAR = "<node><interface name='" + Bluez.CHARACTERISTIC + "'>" + VALUE + "<method name='StartNotify'/><method name='StopNotify'/><method name='Confirm'/></interface></node>",
            XML_DESC = "<node><interface name='" + Bluez.DESCRIPTOR + "'>" + VALUE + "</interface></node>";
    /** BlueZ's flags for properties and permissions (the flag says who may, too). */
    private static List<String> flags(int props, int perms, boolean descriptor) {
        List<String> l = new ArrayList<>();
        boolean read = descriptor || (props & BluetoothGattCharacteristic.PROPERTY_READ) != 0, write = descriptor || (props & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0;
        if (read && (perms & BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED_MITM) != 0) l.add("encrypt-authenticated-read");
        else if (read && (perms & BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED) != 0) l.add("encrypt-read");
        else if (read && (perms & BluetoothGattCharacteristic.PERMISSION_READ) != 0) l.add("read");
        if (write && (perms & BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED_MITM) != 0) l.add("encrypt-authenticated-write");
        else if (write && (perms & BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED) != 0) l.add("encrypt-write");
        else if (write && (perms & BluetoothGattCharacteristic.PERMISSION_WRITE) != 0) l.add("write");
        for (int i : new int[] {0, 2, 4, 5, 6}) if (!descriptor && (props & 1 << i) != 0) l.add(FLAGS[i]);
        return l;
    }
    public void addService(IBluetoothGattServerCallback cb, BluetoothGattService g, AttributionSource s) {
        Server v = may(s, "addService") ? server(cb) : null;
        if (v != null) Bluez.post(() -> add(v, g));
    }
    private void add(Server s, BluetoothGattService g) {
        if (!servers.containsKey(s.cb.asBinder())) return;
        App a = new App();
        a.path = "/io/github/jimbambuli/ahl/gatt" + ++nextApp;
        String sp = a.path + "/service";
        a.service = new BluetoothGattService(g.getUuid(), nextHandle++, g.getType());
        String manager = bt.bz.adapter();
        try {
            a.objects.put(sp, Map.of(Bluez.SERVICE, Map.of("UUID", g.getUuid().toString(), "Primary", g.getType() == BluetoothGattService.SERVICE_TYPE_PRIMARY)));
            for (BluetoothGattCharacteristic x : g.getCharacteristics()) {
                int h = nextHandle += 2;   // declaration and value
                String cp = sp + "/char" + h;
                BluetoothGattCharacteristic c = new BluetoothGattCharacteristic(x.getUuid(), h, x.getProperties(), x.getPermissions());
                a.service.addCharacteristic(c);
                a.chars.put(h, cp);
                a.objects.put(cp, Map.of(Bluez.CHARACTERISTIC, Map.of("UUID", x.getUuid().toString(), "Service", new Dbus.Var("o", sp), "Flags", new Dbus.Var("as", flags(x.getProperties(), x.getPermissions(), false)))));
                int config = 0;
                for (BluetoothGattDescriptor y : x.getDescriptors()) {
                    int dh = ++nextHandle;
                    c.addDescriptor(new BluetoothGattDescriptor(y.getUuid(), dh, y.getPermissions()));
                    if (y.getUuid().equals(CCCD)) { config = dh; continue; }   // BlueZ has its own
                    String dp = cp + "/desc" + dh;
                    a.objects.put(dp, Map.of(Bluez.DESCRIPTOR, Map.of("UUID", y.getUuid().toString(), "Characteristic", new Dbus.Var("o", cp), "Flags", new Dbus.Var("as", flags(0, y.getPermissions(), true)))));
                    a.exports.add(bt.bz.export(b -> b.exportDeferred(dp, XML_DESC, (inv, p, i, m, args) -> Bluez.post(() -> request(s, dh, true, 0, inv, m, args)))));
                }
                int cfg = config;
                boolean indicate = (x.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0;
                a.exports.add(bt.bz.export(b -> b.exportDeferred(cp, XML_CHAR, (inv, p, i, m, args) -> Bluez.post(() -> request(s, h, false, indicate ? -cfg : cfg, inv, m, args)))));
            }
            a.exports.add(bt.bz.export(b -> b.export(a.path, XML_OM, (p, i, m, args) -> new Object[] {"a{oa{sa{sv}}}", a.objects})));
        } catch (Dbus.Error e) { added(s, a, e); return; }
        s.apps.add(a);
        bt.bz.async(manager, Bluez.GATT_MANAGER, "RegisterApplication", "oa{sv}", new Object[] {a.path, NONE}, (r, e) -> added(s, a, e));
    }
    private void added(Server s, App a, Dbus.Error e) {
        a.registered = e == null;
        if (e != null) { D.log("broker: bluetooth: RegisterApplication: " + e.getMessage()); s.apps.add(a); remove(s, a); }
        else if (!s.apps.contains(a)) remove(s, a);   // removed meanwhile
        try { s.cb.onServiceAdded(e == null ? BluetoothGatt.GATT_SUCCESS : BluetoothGatt.GATT_FAILURE, a.service); } catch (RemoteException x) { }
    }
    private void remove(Server s, App a) {
        s.apps.remove(a);
        if (a.registered) { a.registered = false; bt.bz.async(bt.bz.adapter(), Bluez.GATT_MANAGER, "UnregisterApplication", "o", new Object[] {a.path}, (r, e) -> a.exports.forEach(Runnable::run)); }
        else a.exports.forEach(Runnable::run);
    }
    public void removeService(IBluetoothGattServerCallback cb, int handle, AttributionSource s) {
        Server v = may(s, "removeService") ? server(cb) : null;
        if (v != null) Bluez.post(() -> { for (App a : v.apps) if (a.service.getInstanceId() == handle) remove(v, a); });
    }
    public void clearServices(IBluetoothGattServerCallback cb, AttributionSource s) {
        Server v = may(s, "clearServices") ? server(cb) : null;
        if (v != null) Bluez.post(() -> { for (App a : v.apps) remove(v, a); });
    }

    /** A call of BlueZ to an attribute; config: the handle of its configuration descriptor, negative: for indications. */
    private void request(Server s, int handle, boolean descriptor, int config, long inv, String m, Object[] args) {
        if (m.endsWith("Notify") || m.equals("Confirm")) {
            Dbus.nReply(inv, "", new Object[0]);
            byte[] v = {m.equals("StartNotify") ? (byte) (config < 0 ? 2 : 1) : 0, 0};
            if (config != 0 && !m.equals("Confirm")) for (String a : bt.addresses()) if (bt.connected(a) && bt.type(a) != BluetoothDevice.DEVICE_TYPE_CLASSIC)
                try { s.cb.onDescriptorWriteRequest(bt.device(a), ++nextRequest, 0, 2, false, true, Math.abs(config), v); } catch (RemoteException e) { }
            return;
        }
        boolean read = m.equals("ReadValue");
        Map<?, ?> o = (Map<?, ?>) args[args.length - 1];
        String address = bt.bz.address(String.valueOf(o.get("device")));
        int offset = Bluetooth.num(o.get("offset"), 0), id = ++nextRequest;
        if (address == null || !read && !m.equals("WriteValue")) { Dbus.nError(inv, "org.bluez.Error.NotSupported", m); return; }
        BluetoothDevice d = bt.device(address);
        boolean rsp = read || !"command".equals(o.get("type"));
        if (rsp) {
            Request q = new Request(inv, read);
            s.requests.put(id, q);
            q.timeout = Bluez.later(() -> answer(s, id, BluetoothGatt.GATT_FAILURE, null), DIRECT_MS);   // ATT transaction timeout
        } else Dbus.nReply(inv, "", new Object[0]);
        try {
            if (read && descriptor) s.cb.onDescriptorReadRequest(d, id, offset, offset > 0, handle);
            else if (read) s.cb.onCharacteristicReadRequest(d, id, offset, offset > 0, handle);
            else {
                byte[] v = (byte[]) args[0];
                if (descriptor) s.cb.onDescriptorWriteRequest(d, id, offset, v.length, false, rsp, handle, v);
                else s.cb.onCharacteristicWriteRequest(d, id, offset, v.length, false, rsp, handle, v);
            }
        } catch (RemoteException e) { answer(s, id, BluetoothGatt.GATT_FAILURE, null); }
    }
    private static void answer(Server s, int id, int status, byte[] v) {
        Request q = s.requests.remove(id);
        if (q == null) return;
        q.timeout.cancel(false);
        if (status == BluetoothGatt.GATT_SUCCESS) { if (q.read) Dbus.nReply(q.inv, "ay", new Object[] {v == null ? new byte[0] : v}); else Dbus.nReply(q.inv, "", new Object[0]); return; }
        String e;   // gatt-database.c dbus_error_to_att_ecode
        switch (status) {
            case BluetoothGatt.GATT_READ_NOT_PERMITTED: case BluetoothGatt.GATT_WRITE_NOT_PERMITTED: e = "NotPermitted"; break;
            case BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED: e = "NotSupported"; break;
            case BluetoothGatt.GATT_INVALID_OFFSET: e = "InvalidOffset"; break;
            case BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH: e = "InvalidValueLength"; break;
            case BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION: case BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION: e = "NotAuthorized"; break;
            default: e = "Failed";
        }
        Dbus.nError(q.inv, "org.bluez.Error." + e, "0x" + Integer.toHexString(status >= 0x80 && status <= 0x9f ? status : 0x80));
    }
    public void sendResponse(IBluetoothGattServerCallback cb, BluetoothDevice d, int id, int status, int offset, byte[] v, AttributionSource s) {
        Server x = may(s, "sendResponse") ? server(cb) : null;
        if (x != null) answer(x, id, status, v);
    }
    public int sendNotification(IBluetoothGattServerCallback cb, BluetoothDevice d, int handle, boolean confirm, byte[] v, AttributionSource s) {
        if (!may(s, "sendNotification")) return BluetoothStatusCodes.ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION;
        Server x = server(cb);
        if (x == null) return BluetoothStatusCodes.ERROR_CALLBACK_NOT_REGISTERED;
        if (v == null) throw new IllegalArgumentException("value must not be null");
        if (!bt.connected(d.getAddress())) return BluetoothStatusCodes.ERROR_DEVICE_NOT_CONNECTED;
        for (App a : x.apps) if (a.chars.containsKey(handle)) {
            bt.bz.emit(a.chars.get(handle), Dbus.PROPS, "PropertiesChanged", "sa{sv}as", Bluez.CHARACTERISTIC, Map.of("Value", v), new ArrayList<>());
            tell(() -> cb.onNotificationSent(d, BluetoothGatt.GATT_SUCCESS));
            return BluetoothStatusCodes.SUCCESS;
        }
        return BluetoothStatusCodes.ERROR_UNKNOWN;
    }
}
