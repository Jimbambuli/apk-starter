package ahl;

import android.Manifest;
import android.app.AppOpsManager;
import android.bluetooth.*;
import android.content.AttributionSource;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelUuid;
import android.os.RemoteException;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Bluetooth on BlueZ (ahl.Bluez): BluetoothManagerService ("bluetooth_manager") and, behind it, the binders of AOSP's
 * Bluetooth app (AdapterServiceBinder; BluetoothScan, BluetoothGatts, BluetoothAdvertiser, BluetoothSockets, the A2DP and
 * headset proxies) with their permission checks, for the unchanged framework classes of the apps. Pairing asks the user
 * through BlueZ's default agent (the desktop's). The connection to BlueZ is there while an app uses Bluetooth or declares a
 * receiver it may have for one of EVENTS.
 * The profiles: A2DP, headset, LE audio, coordinated sets and hearing aids (state, BluetoothProfiles) and the HID device role (BluetoothHid).
 * Not from BlueZ, and so not here: pairing from the app (setPin), metadata, active audio devices, HCI vendor commands.
 */
final class Bluetooth extends IBluetoothManager.Stub implements Broker.Receives, Broker.Died, Bluez.Observer {
    static final String SERVICE = "bluetooth_manager", TAG = "BluetoothAdapter";
    static final long INQUIRY_MS = 10 * 1280;   // BTIF_DM_DEFAULT_INQ_MAX_DURATION
    static final String CONNECT = Manifest.permission.BLUETOOTH_CONNECT, SCAN = Manifest.permission.BLUETOOTH_SCAN, ADVERTISE = Manifest.permission.BLUETOOTH_ADVERTISE;

    /** The process a callback or a discovery belongs to; it ends with it. */
    static final class Owner {
        final int uid = Binder.getCallingUid(), pid = Binder.getCallingPid(); final String pkg;
        Owner(String pkg) { this.pkg = pkg; }
    }
    interface Part extends Bluez.Observer {
        /** A process ended; on the module's thread. */
        void died(int pid);
        /** It wants to stay without a process of uid. */
        default boolean keeps(int uid) { return false; }
        /** The adapter is switched off; on the module's thread. */
        void off();
    }

    final Bluez bz;
    final BluetoothScan scan = new BluetoothScan(this);
    final BluetoothGatts gatt = new BluetoothGatts(this);
    final BluetoothAdvertiser advertiser = new BluetoothAdvertiser(this);
    final BluetoothSockets sockets = new BluetoothSockets(this);
    final BluetoothHid hid = new BluetoothHid(this);
    final BluetoothProfiles le = new BluetoothProfiles(this);
    final Part[] parts = {scan, gatt, advertiser, sockets, hid};
    final Adapter adapter = new Adapter();

    Bluetooth() {
        List<Bluez.Observer> l = new ArrayList<>(List.of(this));
        l.addAll(Arrays.asList(parts));
        bz = new Bluez(l);
        Broker.ON_PROCESS_DIED.add(this);
        Broker.PENDING.add(scan::pending);
    }
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    // ---- events: what the module sends. AOSP lets only those with FLAG_RECEIVER_INCLUDE_BACKGROUND start apps from targetSdk 26 on
    static final class Events {   // read at the broker's start, without the module
        static void put(Map<String, Broker.Event> m) {
            for (String a : new String[] {BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED, BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                    BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED, BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED, BluetoothCsipSetCoordinator.ACTION_CSIS_CONNECTION_STATE_CHANGED,
                    BluetoothHearingAid.ACTION_CONNECTION_STATE_CHANGED, BluetoothHid.ACTION}) m.put(a, new Broker.Event(SERVICE, CONNECT, Integer.MAX_VALUE));
            for (String a : new String[] {BluetoothDevice.ACTION_BOND_STATE_CHANGED, BluetoothDevice.ACTION_UUID, BluetoothDevice.ACTION_NAME_CHANGED, BluetoothDevice.ACTION_ALIAS_CHANGED,
                    BluetoothDevice.ACTION_CLASS_CHANGED, BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED, BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED}) m.put(a, new Broker.Event(SERVICE, CONNECT, Build.VERSION_CODES.N_MR1));
            for (String a : new String[] {BluetoothDevice.ACTION_FOUND, BluetoothAdapter.ACTION_DISCOVERY_STARTED, BluetoothAdapter.ACTION_DISCOVERY_FINISHED,
                    BluetoothAdapter.ACTION_SCAN_MODE_CHANGED}) m.put(a, new Broker.Event(SERVICE, SCAN, Build.VERSION_CODES.N_MR1));
            m.put(BluetoothAdapter.ACTION_STATE_CHANGED, new Broker.Event(SERVICE, null, Build.VERSION_CODES.N_MR1));
        }
    }

    // ---- users
    private final Set<Integer> users = new HashSet<>();   // uids
    void use(int uid) {
        if (uid < android.os.Process.FIRST_APPLICATION_UID) return;
        synchronized (users) {
            if (!users.add(uid) && bz.running()) return;
            if (bz.running()) return;
            D.log("broker: bluetooth: first user uid " + uid);
            long id = Binder.clearCallingIdentity();
            try {
                bz.start();
                state = hostState(); name = hostName(); scanMode = hostScanMode();
                profiles.clear(); profiles.addAll(hostProfiles());
            } finally { Binder.restoreCallingIdentity(id); }
        }
    }
    public void receiver(String action, int uid) {
        String p = Broker.EVENTS.get(action).permission;
        if (p == null || granted(p, uid)) use(uid);
    }
    public void processDied(int uid, int pid, boolean last) {
        Bluez.post(() -> { callbacks.removeIf(c -> c.pid == pid); discoverers.remove(pid); if (discoverers.isEmpty()) endDiscovery(); for (Part p : parts) p.died(pid); });
        if (!last) return;
        synchronized (users) {
            for (Part p : parts) if (p.keeps(uid)) return;
            if (Broker.declares(uid, SERVICE) || !users.remove(uid) || !users.isEmpty()) return;
        }
        Bluez.post(() -> {
            synchronized (users) {
                if (!users.isEmpty()) return;
                D.log("broker: bluetooth: no users");
                bz.stop();
                filter = null; session = false; bonding.clear();
            }
        });
    }

    // ---- permissions (com.android.bluetooth.Utils). The caller is who Binder says, not what the AttributionSource says
    static boolean granted(String p, int uid) { return Am.checkComponentPermission(p, -1, uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED; }
    static void enforcePrivileged() {
        int uid = Binder.getCallingUid();
        if (!granted(Manifest.permission.BLUETOOTH_PRIVILEGED, uid))
            throw new SecurityException("Neither user " + uid + " nor current process has " + Manifest.permission.BLUETOOTH_PRIVILEGED + ".");
    }
    /** checkPermissionForDataDelivery: the source, and all it acts for, hold p (else SecurityException) and its app op (else false). */
    boolean allowed(String p, AttributionSource s, String what) {
        s.enforceCallingUid();
        checkPackage(s);
        for (AttributionSource a = s; a != null; a = a.getNext()) if (!granted(p, a.getUid()) && !granted(Manifest.permission.BLUETOOTH_PRIVILEGED, a.getUid())) throw new SecurityException("Need " + p + " permission for " + s + ": " + what);
        use(s.getUid());
        if (granted(Manifest.permission.BLUETOOTH_PRIVILEGED, s.getUid())) return true;
        for (AttributionSource a = s; a != null; a = a.getNext()) if (!op(p, a)) { D.log("broker: bluetooth: " + what + ": " + p + " is off for " + a.getPackageName()); return false; }
        return true;
    }
    static boolean op(String p, AttributionSource s) {
        return Broker.appOps.checkOperation(AppOpsManager.permissionToOpCode(p), s.getUid(), s.getPackageName()) == AppOpsManager.MODE_ALLOWED;
    }
    static void checkPackage(AttributionSource s) {
        if (Broker.appOps.checkPackage(s.getUid(), s.getPackageName()) != AppOpsManager.MODE_ALLOWED)
            throw new SecurityException("Package " + s.getPackageName() + " does not belong to " + s.getUid());
    }
    boolean connect(AttributionSource s, String what) { return allowed(CONNECT, s, TAG + "." + what + "()"); }
    boolean scan(AttributionSource s, String what) { return allowed(SCAN, s, TAG + "." + what + "()"); }
    static boolean targets(int uid, int sdk) { Pm.Pkg k = Broker.pm.forUid(uid); return k == null || k.p.applicationInfo.targetSdkVersion >= sdk; }
    static boolean disavowed(AttributionSource s) {
        for (AttributionSource a = s; a != null; a = a.getNext()) {   // AOSP: the last one; nothing vouches for what an app says there
            Pm.Pkg k = Broker.pm.forUid(a.getUid());
            if (k == null || !k.name.equals(a.getPackageName()) || !Pm.neverForLocation(k)) return false;
        }
        return true;
    }
    static boolean locationOff() {
        long id = Binder.clearCallingIdentity();
        try { return !android.location.ILocationManager.Stub.asInterface(Broker.service("location")).isLocationEnabledForUser(0); }
        catch (RemoteException | RuntimeException e) { return true; }
        finally { Binder.restoreCallingIdentity(id); }
    }
    static boolean location(AttributionSource s, String... any) {
        if (locationOff()) { D.log("broker: bluetooth: location is off"); return false; }
        next: for (String p : any) {
            for (AttributionSource a = s; a != null; a = a.getNext()) if (!granted(p, a.getUid()) || !op(p, a)) continue next;
            return true;
        }
        D.log("broker: bluetooth: " + s.getPackageName() + " needs " + String.join(" or ", any));
        return false;
    }

    // ---- devices and broadcasts
    private static final java.lang.reflect.Constructor<BluetoothDevice> DEV;
    static {
        try { DEV = BluetoothDevice.class.getDeclaredConstructor(String.class, int.class); DEV.setAccessible(true); }
        catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
    }
    static BluetoothDevice device(String address, int type) {
        try { return DEV.newInstance(address, type); } catch (ReflectiveOperationException e) { throw new IllegalArgumentException(e.getCause()); }
    }
    BluetoothDevice device(String address) { return device(address, addressType(bz.props(bz.device(address), Bluez.DEVICE))); }
    static int addressType(Map<String, Object> p) { return p != null && "random".equals(p.get("AddressType")) ? BluetoothDevice.ADDRESS_TYPE_RANDOM : BluetoothDevice.ADDRESS_TYPE_PUBLIC; }
    static void send(Intent i, String... permissions) { BroadcastQueue.system(i, false, Integer.MAX_VALUE, permissions, null); }
    Intent about(String action, String address) { return new Intent(action).putExtra(BluetoothDevice.EXTRA_DEVICE, device(address)); }
    Object prop(BluetoothDevice d, String name) { return bz.get(bz.device(d.getAddress()), Bluez.DEVICE, name); }
    List<String> addresses() {
        List<String> l = new ArrayList<>();
        String a = bz.adapter();
        if (a != null) for (String p : bz.paths(Bluez.DEVICE, a)) { String x = bz.address(p); if (x != null && BluetoothAdapter.checkBluetoothAddress(x)) l.add(x); }
        return l;
    }
    /** BlueZ has no device type: a class of device comes from BR/EDR, advertising flags, an appearance or a random address from LE. */
    int type(String address) {
        Map<String, Object> p = bz.props(bz.device(address), Bluez.DEVICE);
        if (p == null) return BluetoothDevice.DEVICE_TYPE_UNKNOWN;
        boolean classic = p.containsKey("Class"), le = p.containsKey("AdvertisingFlags") || p.containsKey("Appearance") || "random".equals(p.get("AddressType"));
        return (classic ? BluetoothDevice.DEVICE_TYPE_CLASSIC : 0) | (le ? BluetoothDevice.DEVICE_TYPE_LE : 0);
    }
    List<ParcelUuid> uuids(String address) {
        Object l = bz.get(bz.device(address), Bluez.DEVICE, "UUIDs");
        if (l == null) return null;
        List<ParcelUuid> r = new ArrayList<>();
        for (Object u : (List<?>) l) r.add(ParcelUuid.fromString((String) u));
        return r;
    }
    boolean connected(String address) { return bz.is(bz.device(address), Bluez.DEVICE, "Connected"); }
    /** Bonded: BlueZ 5.72 and later */
    boolean bonded(String address) {
        String p = bz.device(address);
        Object b = bz.get(p, Bluez.DEVICE, "Bonded");
        return b instanceof Boolean ? (Boolean) b : bz.is(p, Bluez.DEVICE, "Paired");
    }

    // ---- adapter state (BluetoothManagerService)
    volatile int state = BluetoothAdapter.STATE_OFF;
    volatile String name;
    volatile int scanMode;
    private int hostState() {
        String a = bz.adapter();
        if (a == null) return BluetoothAdapter.STATE_OFF;
        Object p = bz.get(a, Bluez.ADAPTER, "PowerState");
        return "off-enabling".equals(p) ? BluetoothAdapter.STATE_TURNING_ON : "on-disabling".equals(p) ? BluetoothAdapter.STATE_TURNING_OFF
                : bz.is(a, Bluez.ADAPTER, "Powered") ? BluetoothAdapter.STATE_ON : BluetoothAdapter.STATE_OFF;
    }
    private String hostName() { return (String) bz.get(bz.adapter(), Bluez.ADAPTER, "Alias"); }
    private int hostScanMode() {
        return hostState() != BluetoothAdapter.STATE_ON ? BluetoothAdapter.SCAN_MODE_NONE
                : bz.is(bz.adapter(), Bluez.ADAPTER, "Discoverable") ? BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE : BluetoothAdapter.SCAN_MODE_CONNECTABLE;
    }
    boolean on() { return state == BluetoothAdapter.STATE_ON; }
    private static final class Callback { final IBluetoothManagerCallback cb; final int pid = Binder.getCallingPid(); Callback(IBluetoothManagerCallback c) { cb = c; } }
    private final List<Callback> callbacks = new CopyOnWriteArrayList<>();
    private interface Tell { void to(IBluetoothManagerCallback c) throws RemoteException; }
    private void tell(Tell t) { for (Callback c : callbacks) try { t.to(c.cb); } catch (RemoteException e) { callbacks.remove(c); } }
    /** AOSP goes OFF, TURNING_ON, ON and back; BlueZ without PowerState reports only the ends. */
    private void to(int now) {
        int old = state;
        if (old == now) return;
        state = now;
        D.log("broker: bluetooth: " + BluetoothAdapter.nameForState(old) + " -> " + BluetoothAdapter.nameForState(now));
        if (now == BluetoothAdapter.STATE_TURNING_ON) tell(c -> c.onBluetoothServiceUp(adapter));
        send(new Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, now).putExtra(BluetoothAdapter.EXTRA_PREVIOUS_STATE, old)
                .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT));
        if (now == BluetoothAdapter.STATE_ON) tell(IBluetoothManagerCallback::onBluetoothOn);
        if (now == BluetoothAdapter.STATE_TURNING_OFF) tell(IBluetoothManagerCallback::onBluetoothOff);
        if (now == BluetoothAdapter.STATE_OFF) for (Part p : parts) p.off();
        if (now == BluetoothAdapter.STATE_OFF) tell(IBluetoothManagerCallback::onBluetoothServiceDown);
    }
    private void checkAdapter() {
        int now = hostState();
        if (now == BluetoothAdapter.STATE_ON && state == BluetoothAdapter.STATE_OFF) to(BluetoothAdapter.STATE_TURNING_ON);
        if (now == BluetoothAdapter.STATE_OFF && state == BluetoothAdapter.STATE_ON) to(BluetoothAdapter.STATE_TURNING_OFF);
        if (now != BluetoothAdapter.STATE_ON && state == BluetoothAdapter.STATE_TURNING_OFF) { session = false; filter = null; endDiscovery(); }
        to(now);
        String n = hostName();
        if (n != null && !n.equals(name)) {
            name = n;
            send(new Intent(BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED).putExtra(BluetoothAdapter.EXTRA_LOCAL_NAME, n).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT), CONNECT);
        }
        int m = hostScanMode(), old = scanMode;
        if (m != old) {
            scanMode = m;
            send(new Intent(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED).putExtra(BluetoothAdapter.EXTRA_SCAN_MODE, m).putExtra(BluetoothAdapter.EXTRA_PREVIOUS_SCAN_MODE, old)
                    .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT), SCAN);
        }
        updateSession();
    }

    public IBinder registerAdapter(IBluetoothManagerCallback c) {
        Broker.who("bluetooth_manager.registerAdapter");
        Objects.requireNonNull(c);
        callbacks.add(new Callback(c));   // before the state is read: what changes after this comes as a callback
        use(Binder.getCallingUid());
        return state == BluetoothAdapter.STATE_OFF ? null : adapter;
    }
    public void unregisterAdapter(IBluetoothManagerCallback c) { callbacks.removeIf(x -> x.cb.asBinder() == c.asBinder()); }
    public int getState() { use(Binder.getCallingUid()); return state; }
    public String getAddress(AttributionSource s) {
        if (!connect(s, "getAddress")) return null;
        return granted(Manifest.permission.LOCAL_MAC_ADDRESS, s.getUid()) ? (String) bz.get(bz.adapter(), Bluez.ADAPTER, "Address") : DEFAULT_MAC_ADDRESS;
    }
    public String getName(AttributionSource s) { return connect(s, "getName") ? name : null; }
    public boolean isHearingAidProfileSupported() { use(Binder.getCallingUid()); return le.hearingAidSupported(); }
    public boolean isBleScanAvailable() { return false; }   // only while switched on
    /** BtPermissionUtils.callerCanToggle: from targetSdk 33 on only privileged apps (others ask with ACTION_REQUEST_ENABLE). */
    private boolean power(AttributionSource s, boolean on, String what) {
        if (!connect(s, what)) return false;
        int uid = Binder.getCallingUid();
        if (targets(uid, Build.VERSION_CODES.TIRAMISU) && !granted(Manifest.permission.BLUETOOTH_PRIVILEGED, uid)) { D.log("broker: bluetooth: " + what + " not allowed for " + s.getPackageName()); return false; }
        String a = bz.adapter();
        if (a == null) return false;
        if (on() != on) bz.set(a, Bluez.ADAPTER, "Powered", "b", on);
        return true;
    }
    public boolean enable(AttributionSource s) { return power(s, true, "enable"); }
    public boolean disable(AttributionSource s, boolean persist) { if (!persist) enforcePrivileged(); return power(s, false, "disable"); }
    public boolean enableNoAutoConnect(AttributionSource s) { enforcePrivileged(); return power(s, true, "enableNoAutoConnect"); }
    public boolean enableBle(AttributionSource s, IBinder b) { enforcePrivileged(); return on(); }
    public boolean disableBle(AttributionSource s, IBinder b) { enforcePrivileged(); return true; }
    public boolean factoryReset(AttributionSource s) { enforcePrivileged(); return false; }
    public int setBtHciSnoopLogMode(int mode) { enforcePrivileged(); return BluetoothStatusCodes.ERROR_UNKNOWN; }
    public int getBtHciSnoopLogMode() { enforcePrivileged(); return BT_SNOOP_LOG_MODE_DISABLED; }
    public boolean isAutoOnSupported() { return false; }
    public boolean isAutoOnEnabled() { throw new IllegalStateException("AutoOnFeature is not supported"); }
    public void setAutoOnEnabled(boolean on) { throw new IllegalStateException("AutoOnFeature is not supported"); }
    public android.os.Messenger getServiceMessenger() { throw new UnsupportedOperationException(); }   // Flags.systemServerMessenger is off

    // ---- discovery. BlueZ has one session and one filter for the connection: startDiscovery (inquiry and LE) and the LE scans of all apps share it
    private static final class Discoverer { final Owner o; final String permission; Discoverer(Owner o, String p) { this.o = o; permission = p; } }
    private final Map<Integer, Discoverer> discoverers = new HashMap<>();   // pid ->; on the module's thread
    private java.util.concurrent.ScheduledFuture<?> inquiry;
    private volatile boolean discovering;
    private boolean session;
    private String filter;
    private void discover(Discoverer d) {
        discoverers.put(d.o.pid, d);
        if (!on()) { discoverers.clear(); return; }
        boolean was = discovering;
        discovering = true;
        if (inquiry != null) inquiry.cancel(false);
        inquiry = Bluez.later(this::endDiscovery, INQUIRY_MS);
        updateSession();
        if (!was) send(new Intent(BluetoothAdapter.ACTION_DISCOVERY_STARTED), SCAN);
        for (String a : addresses()) if (bz.get(bz.device(a), Bluez.DEVICE, "RSSI") != null) found(a);   // in range in this session already
    }
    private void endDiscovery() {
        discoverers.clear();
        if (!discovering) return;
        discovering = false;
        inquiry.cancel(false);
        updateSession();
        send(new Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED), SCAN);
    }
    void updateSession() {
        String a = bz.adapter();
        boolean wanted = on() && (discovering || scan.scanning() || gatt.searching());
        if (a == null || !bz.running()) { session = false; filter = null; return; }
        try {
            if (!wanted) {
                if (session) { session = false; filter = null; bz.call(a, Bluez.ADAPTER, "StopDiscovery", ""); }
                return;
            }
            String t = discovering ? "auto" : "le";
            boolean dup = scan.scanning() || gatt.searching();   // every advertisement is a result
            if (!(t + dup).equals(filter)) {
                bz.call(a, Bluez.ADAPTER, "SetDiscoveryFilter", "a{sv}", Map.of("Transport", t, "DuplicateData", dup));
                filter = t + dup;
            }
            if (!session) { bz.call(a, Bluez.ADAPTER, "StartDiscovery", ""); session = true; }
        } catch (Dbus.Error e) {
            D.log("broker: bluetooth: discovery: " + e.getMessage());
            if (wanted && "InProgress".equals(Bluez.error(e))) session = true;
        }
    }
    /** RemoteDevices.deviceFoundCallback */
    private void found(String address) {
        if (!discovering) return;
        Map<String, Object> p = bz.props(bz.device(address), Bluez.DEVICE);
        if (p == null) return;
        Intent i = about(BluetoothDevice.ACTION_FOUND, address).putExtra(BluetoothDevice.EXTRA_CLASS, new BluetoothClass(num(p.get("Class"), 0)))
                .putExtra(BluetoothDevice.EXTRA_RSSI, (short) num(p.get("RSSI"), Short.MIN_VALUE)).putExtra(BluetoothDevice.EXTRA_NAME, (String) p.get("Name"))
                .putExtra(BluetoothDevice.EXTRA_IS_COORDINATED_SET_MEMBER, false);
        for (Discoverer d : discoverers.values()) {
            i.setPackage(d.o.pkg);
            if (d.permission != null) send(new Intent(i), SCAN, d.permission); else send(new Intent(i), SCAN);
        }
    }
    static int num(Object o, int def) { return o instanceof Number ? ((Number) o).intValue() : def; }

    // ---- profiles: A2DP from BlueZ's transports, headset (an approximation) from the link and the device's role, the LE
    // profiles from the link and the device's service (BluetoothProfiles), the HID device role from its channels
    static final int[] PROFILES = {BluetoothProfile.A2DP, BluetoothProfile.HEADSET, BluetoothProfile.LE_AUDIO, BluetoothProfile.CSIP_SET_COORDINATOR, BluetoothProfile.HEARING_AID};
    static String action(int profile) {
        switch (profile) {
            case BluetoothProfile.A2DP: return BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED;
            case BluetoothProfile.HEADSET: return BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED;
            case BluetoothProfile.LE_AUDIO: return BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED;
            case BluetoothProfile.CSIP_SET_COORDINATOR: return BluetoothCsipSetCoordinator.ACTION_CSIS_CONNECTION_STATE_CHANGED;
            default: return BluetoothHearingAid.ACTION_CONNECTION_STATE_CHANGED;
        }
    }
    static final String A2DP_SOURCE = "0000110a-0000-1000-8000-00805f9b34fb";   // this side's role
    static final Set<String> HEADSETS = Set.of("00001108-0000-1000-8000-00805f9b34fb", "0000111e-0000-1000-8000-00805f9b34fb");   // HSP, HFP
    private String transport(String address) {
        String d = bz.device(address);
        if (d != null) for (String t : bz.paths(Bluez.TRANSPORT, d)) if (A2DP_SOURCE.equalsIgnoreCase((String) bz.get(t, Bluez.TRANSPORT, "UUID"))) return t;
        return null;
    }
    boolean profile(int profile, String address) {
        if (profile == BluetoothProfile.A2DP) return transport(address) != null;
        if (profile == BluetoothProfile.HID_DEVICE) return hid.connected(address);
        String service = BluetoothProfiles.service(profile);
        if (service != null && !supported(profile)) return false;
        List<ParcelUuid> u = (profile == BluetoothProfile.HEADSET || service != null) && connected(address) ? uuids(address) : null;
        return u != null && u.stream().anyMatch(x -> service != null ? service.equalsIgnoreCase(x.toString()) : HEADSETS.contains(x.toString()));
    }
    private Set<String> hostProfiles() {
        Set<String> s = new HashSet<>();
        for (String a : addresses()) for (int p : PROFILES) if (profile(p, a)) s.add(p + " " + a);
        return s;
    }
    private final Set<String> profiles = new HashSet<>();   // "profile address" of the connected ones
    private void checkProfiles() {
        Set<String> now = hostProfiles(), old;
        synchronized (users) { old = new HashSet<>(profiles); profiles.clear(); profiles.addAll(now); }
        Set<String> all = new TreeSet<>(now);
        all.addAll(old);
        for (String s : all) if (now.contains(s) != old.contains(s)) {
            int p = Integer.parseInt(s.substring(0, s.indexOf(' ')));
            int on = BluetoothProfile.STATE_CONNECTED, off = BluetoothProfile.STATE_DISCONNECTED;
            send(about(action(p), s.substring(s.indexOf(' ') + 1))
                    .putExtra(BluetoothProfile.EXTRA_STATE, now.contains(s) ? on : off).putExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, now.contains(s) ? off : on)
                    .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT | Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND), CONNECT);
        }
        if (now.isEmpty() != old.isEmpty()) send(new Intent(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_CONNECTION_STATE, now.isEmpty() ? 0 : 2)
                .putExtra(BluetoothAdapter.EXTRA_PREVIOUS_CONNECTION_STATE, now.isEmpty() ? 2 : 0).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT), CONNECT);
    }
    List<BluetoothDevice> profileDevices(int profile, int... states) {
        List<BluetoothDevice> l = new ArrayList<>();
        for (String a : addresses()) for (int s : states) if (s == (profile(profile, a) ? BluetoothProfile.STATE_CONNECTED : BluetoothProfile.STATE_DISCONNECTED)) { l.add(device(a)); break; }
        return l;
    }

    // ---- bonding (BondStateMachine): Device1.Pair; BlueZ's agent asks the user
    private final Set<String> bonding = Collections.synchronizedSet(new HashSet<>());
    private void sendBond(String address, int now, int old, int reason) {
        Intent i = about(BluetoothDevice.ACTION_BOND_STATE_CHANGED, address).putExtra(BluetoothDevice.EXTRA_BOND_STATE, now).putExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, old);
        if (now == BluetoothDevice.BOND_NONE) i.putExtra(BluetoothDevice.EXTRA_UNBOND_REASON, reason);
        send(i, CONNECT);
    }
    private void bonded(String address, boolean now) {
        boolean was = bonding.remove(address);
        sendBond(address, now ? BluetoothDevice.BOND_BONDED : BluetoothDevice.BOND_NONE, was ? BluetoothDevice.BOND_BONDING : now ? BluetoothDevice.BOND_NONE : BluetoothDevice.BOND_BONDED,
                BluetoothDevice.UNBOND_REASON_REMOVED);
    }
    private void pair(String path, String address) {
        sendBond(address, BluetoothDevice.BOND_BONDING, BluetoothDevice.BOND_NONE, 0);
        bz.async(path, Bluez.DEVICE, "Pair", "", new Object[0], (r, e) -> {
            if (e == null) { if (bonded(address) && bonding.contains(address)) bonded(address, true); return; }   // or Paired follows
            D.log("broker: bluetooth: pairing: " + e.getMessage());
            if (!bonding.remove(address)) return;
            String n = Bluez.error(e);
            sendBond(address, BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING, "AuthenticationCanceled".equals(n) ? BluetoothDevice.UNBOND_REASON_AUTH_CANCELED
                    : "AuthenticationRejected".equals(n) ? BluetoothDevice.UNBOND_REASON_AUTH_REJECTED
                    : "AuthenticationTimeout".equals(n) || "ConnectionAttemptFailed".equals(n) ? BluetoothDevice.UNBOND_REASON_REMOTE_DEVICE_DOWN : BluetoothDevice.UNBOND_REASON_AUTH_FAILED);
        });
    }

    // ---- Bluez.Observer
    public void added(String path, String itf, Map<String, Object> p) {
        if (itf.equals(Bluez.ADAPTER)) checkAdapter();
        if (itf.equals(Bluez.TRANSPORT)) checkProfiles();
        String a = itf.equals(Bluez.DEVICE) ? bz.address(path) : null;
        if (a == null) return;
        if (p.containsKey("RSSI")) found(a);
        if (Boolean.TRUE.equals(p.get("Connected"))) acl(a, true);
    }
    public void removed(String path, String itf, Map<String, Object> last) {
        if (itf.equals(Bluez.ADAPTER)) checkAdapter();
        if (itf.equals(Bluez.TRANSPORT) || itf.equals(Bluez.DEVICE)) checkProfiles();
        String a = itf.equals(Bluez.DEVICE) ? bz.address(path) : null;
        if (a == null) return;
        if (Boolean.TRUE.equals(last.get("Connected"))) acl(a, false);
        if (Boolean.TRUE.equals(last.get("Paired")) || Boolean.TRUE.equals(last.get("Bonded"))) bonded(a, false);
    }
    public void changed(String path, String itf, Map<String, Object> c) {
        if (itf.equals(Bluez.ADAPTER)) checkAdapter();
        String a = itf.equals(Bluez.DEVICE) ? bz.address(path) : null;
        if (a == null) return;
        if (c.containsKey("RSSI")) found(a);
        if (c.containsKey("Name")) send(about(BluetoothDevice.ACTION_NAME_CHANGED, a).putExtra(BluetoothDevice.EXTRA_NAME, (String) c.get("Name")).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT), CONNECT);
        if (c.containsKey("Alias")) send(about(BluetoothDevice.ACTION_ALIAS_CHANGED, a).putExtra(BluetoothDevice.EXTRA_NAME, (String) c.get("Alias")), CONNECT);
        if (c.containsKey("Class")) send(about(BluetoothDevice.ACTION_CLASS_CHANGED, a).putExtra(BluetoothDevice.EXTRA_CLASS, new BluetoothClass(num(c.get("Class"), 0))).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT), CONNECT);
        if (c.containsKey("Connected")) acl(a, Boolean.TRUE.equals(c.get("Connected")));
        if (c.containsKey("Connected") || c.containsKey("UUIDs")) checkProfiles();
        if (c.containsKey("UUIDs")) sendUuids(a);
        Object b = c.containsKey("Bonded") ? c.get("Bonded") : c.get("Paired");
        if (b != null && !(b.equals(true) && !bonded(a))) bonded(a, (Boolean) b);   // Paired without Bonded: not stored
    }
    private void acl(String address, boolean on) {
        send(about(on ? BluetoothDevice.ACTION_ACL_CONNECTED : BluetoothDevice.ACTION_ACL_DISCONNECTED, address)
                .putExtra(BluetoothDevice.EXTRA_TRANSPORT, type(address) == BluetoothDevice.DEVICE_TYPE_LE ? BluetoothDevice.TRANSPORT_LE : BluetoothDevice.TRANSPORT_BREDR)
                .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT | Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND), CONNECT);
    }
    private void sendUuids(String address) {
        List<ParcelUuid> u = uuids(address);
        send(about(BluetoothDevice.ACTION_UUID, address).putExtra(BluetoothDevice.EXTRA_UUID, u == null ? null : u.toArray(new ParcelUuid[0])), CONNECT);
    }
    public void reset(boolean present) {
        session = false; filter = null;
        bonding.clear();
        checkAdapter();
        checkProfiles();
    }

    // ---- AdapterServiceBinder
    final class Adapter extends IBluetooth.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public IBinder getBluetoothGatt() { return gatt; }
        public IBinder getBluetoothScan() { return scan; }
        public IBinder getBluetoothAdvertise() { return advertiser; }
        public IBinder getDistanceMeasurement() { return null; }
        public IBluetoothSocketManager getSocketManager() { return sockets; }
        public IBinder getProfile(int profile) { return Bluetooth.this.profile(profile); }
        /** AdapterService.getProfile: a reply only for a profile that runs */
        public void getProfileOneway(int profile, IBluetoothProfileCallback c) {
            IBinder b = Bluetooth.this.profile(profile);
            if (b != null) try { c.getProfileReply(b); } catch (RemoteException e) { }
        }
        public byte[] getMetadata(BluetoothDevice d, int key, AttributionSource s) {
            if (!connect(s, "getMetadata")) return null;
            enforcePrivileged();
            return null;
        }
        /** BlueZ has no D-Bus call for vendor HCI commands and events: a privileged caller's callback hears nothing */
        public void registerHciVendorSpecificCallback(IBluetoothHciVendorSpecificCallback c, int[] codes) {
            enforcePrivileged();
            Objects.requireNonNull(c); Objects.requireNonNull(codes);
            for (int n : codes) if (n < 0 || (n >= 0x52 && n < 0x60) || n > 0xff) throw new IllegalArgumentException("invalid vendor-specific event code");
        }
        public void unregisterHciVendorSpecificCallback(IBluetoothHciVendorSpecificCallback c) { enforcePrivileged(); }
        public void sendHciVendorSpecificCommand(int ocf, byte[] parameters, IBluetoothHciVendorSpecificCallback c) { enforcePrivileged(); }
        /** BlueZ resolves a private address of a bonded LE device to its identity address and type */
        public BluetoothDevice.BluetoothAddress getIdentityAddressWithType(String address) {
            Pm.Pkg k = Broker.pm.forUid(Binder.getCallingUid());   // Utils.getCallingAttributionSource
            AttributionSource s = new AttributionSource.Builder(Binder.getCallingUid()).setPackageName(k == null ? null : k.name).build();
            if (!connect(s, "getIdentityAddressWithType")) return new BluetoothDevice.BluetoothAddress(null, BluetoothDevice.ADDRESS_TYPE_UNKNOWN);
            enforcePrivileged();
            String p = bz.device(address.toUpperCase(Locale.ROOT));
            return bz.has(p, Bluez.DEVICE) ? new BluetoothDevice.BluetoothAddress(bz.address(p), addressType(bz.props(p, Bluez.DEVICE)))
                    : new BluetoothDevice.BluetoothAddress(null, BluetoothDevice.ADDRESS_TYPE_UNKNOWN);
        }
        /** DatabaseManager: how often the bonded device's key was missing; BlueZ does not count it */
        public int getKeyMissingCount(BluetoothDevice d, AttributionSource s) {
            if (!BluetoothAdapter.checkBluetoothAddress(d.getAddress())) throw new IllegalArgumentException("device cannot have an invalid address");
            if (!connect(s, "getKeyMissingCount")) return -1;
            return bonded(d.getAddress()) ? 0 : -1;
        }

        public List<ParcelUuid> getUuids(AttributionSource s) {
            List<ParcelUuid> l = new ArrayList<>();
            Object u = connect(s, "getUuids") ? bz.get(bz.adapter(), Bluez.ADAPTER, "UUIDs") : null;
            if (u != null) for (Object x : (List<?>) u) l.add(ParcelUuid.fromString((String) x));
            return l;
        }
        public String getName(AttributionSource s) { return connect(s, "getName") ? name : null; }
        public int getNameLengthForAdvertise(AttributionSource s) {
            return !allowed(ADVERTISE, s, TAG + ".getNameLengthForAdvertise()") || name == null ? -1 : name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        }
        public boolean setName(String n, AttributionSource s) {
            if (!connect(s, "setName")) return false;
            n = n.trim();
            if (n.isEmpty()) throw new IllegalArgumentException("Empty names are not valid");
            if (!on()) return false;
            bz.set(bz.adapter(), Bluez.ADAPTER, "Alias", "s", n);
            return true;
        }
        public int getScanMode(AttributionSource s) { return scan(s, "getScanMode") ? scanMode : BluetoothAdapter.SCAN_MODE_NONE; }
        public int setScanMode(int mode, AttributionSource s) {
            if (!scan(s, "setScanMode")) return BluetoothStatusCodes.ERROR_MISSING_BLUETOOTH_SCAN_PERMISSION;
            enforcePrivileged();
            if (!on()) return BluetoothStatusCodes.ERROR_UNKNOWN;
            bz.set(bz.adapter(), Bluez.ADAPTER, "Discoverable", "b", mode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE);
            return BluetoothStatusCodes.SUCCESS;
        }
        public long getDiscoverableTimeout(AttributionSource s) { return scan(s, "getDiscoverableTimeout") ? bz.num(bz.adapter(), Bluez.ADAPTER, "DiscoverableTimeout", -1) : -1; }
        public int setDiscoverableTimeout(long t, AttributionSource s) {
            if (!scan(s, "setDiscoverableTimeout")) return BluetoothStatusCodes.ERROR_MISSING_BLUETOOTH_SCAN_PERMISSION;
            enforcePrivileged();
            String a = bz.adapter();
            if (a == null) return BluetoothStatusCodes.ERROR_UNKNOWN;
            bz.set(a, Bluez.ADAPTER, "DiscoverableTimeout", "u", t);
            return BluetoothStatusCodes.SUCCESS;
        }
        /** AdapterService.startDiscovery */
        public boolean startDiscovery(AttributionSource s) {
            Broker.who("bluetooth.startDiscovery");
            if (!scan(s, "startDiscovery") || !on()) return false;
            String p = null;
            if (!disavowed(s)) {
                p = targets(s.getUid(), Build.VERSION_CODES.Q) ? Manifest.permission.ACCESS_FINE_LOCATION : Manifest.permission.ACCESS_COARSE_LOCATION;
                if (!location(s, p)) return false;
            }
            Discoverer d = new Discoverer(new Owner(s.getPackageName()), p);
            Bluez.post(() -> discover(d));
            return true;
        }
        public boolean cancelDiscovery(AttributionSource s) {
            if (!scan(s, "cancelDiscovery") || !on()) return false;
            Bluez.post(Bluetooth.this::endDiscovery);
            return true;
        }
        public boolean isDiscovering(AttributionSource s) { return scan(s, "isDiscovering") && discovering; }
        public int getAdapterConnectionState() { synchronized (users) { return profiles.isEmpty() ? BluetoothAdapter.STATE_DISCONNECTED : BluetoothAdapter.STATE_CONNECTED; } }
        public int getProfileConnectionState(int profile, AttributionSource s) {
            if (targets(Binder.getCallingUid(), Build.VERSION_CODES.UPSIDE_DOWN_CAKE) && !connect(s, "getProfileConnectionState")) return BluetoothProfile.STATE_DISCONNECTED;   // ENFORCE_CONNECT
            return profileDevices(profile, BluetoothProfile.STATE_CONNECTED).isEmpty() ? BluetoothProfile.STATE_DISCONNECTED : BluetoothProfile.STATE_CONNECTED;
        }

        public List<BluetoothDevice> getBondedDevices(AttributionSource s) {
            List<BluetoothDevice> l = new ArrayList<>();
            if (connect(s, "getBondedDevices")) for (String a : addresses()) if (bonded(a)) l.add(device(a));
            return l;
        }
        public boolean createBond(BluetoothDevice d, int transport, AttributionSource s) {
            if (!connect(s, "createBond") || !on()) return false;
            String a = d.getAddress(), p = bz.device(a);
            if (!bz.has(p, Bluez.DEVICE) || bonded(a) || !bonding.add(a)) return false;
            Bluez.post(() -> pair(p, a));
            return true;
        }
        public boolean createBondOutOfBand(BluetoothDevice d, int transport, OobData a, OobData b, AttributionSource s) { connect(s, "createBondOutOfBand"); enforcePrivileged(); return false; }
        public boolean cancelBondProcess(BluetoothDevice d, AttributionSource s) {
            if (!connect(s, "cancelBondProcess")) return false;
            enforcePrivileged();
            if (!bonding.contains(d.getAddress())) return false;
            bz.async(bz.device(d.getAddress()), Bluez.DEVICE, "CancelPairing", "", new Object[0], null);
            return true;
        }
        public boolean removeBond(BluetoothDevice d, AttributionSource s) {
            if (!connect(s, "removeBond") || !bonded(d.getAddress())) return false;
            bz.async(bz.adapter(), Bluez.ADAPTER, "RemoveDevice", "o", new Object[] {bz.device(d.getAddress())}, null);
            return true;
        }
        public int getBondState(BluetoothDevice d, AttributionSource s) {
            return !connect(s, "getBondState") ? BluetoothDevice.BOND_NONE : bonding.contains(d.getAddress()) ? BluetoothDevice.BOND_BONDING
                    : bonded(d.getAddress()) ? BluetoothDevice.BOND_BONDED : BluetoothDevice.BOND_NONE;
        }
        public boolean isBondingInitiatedLocally(BluetoothDevice d, AttributionSource s) { return connect(s, "isBondingInitiatedLocally") && bonding.contains(d.getAddress()); }
        public boolean setPin(BluetoothDevice d, boolean accept, int len, byte[] pin, AttributionSource s) { connect(s, "setPin"); return false; }   // the desktop's agent asks
        public boolean setPairingConfirmation(BluetoothDevice d, boolean accept, AttributionSource s) { connect(s, "setPairingConfirmation"); enforcePrivileged(); return false; }

        public int getConnectionState(BluetoothDevice d, AttributionSource s) {
            return connect(s, "getConnectionState") && connected(d.getAddress()) ? BluetoothDevice.CONNECTION_STATE_CONNECTED : BluetoothDevice.CONNECTION_STATE_DISCONNECTED;
        }
        public boolean isConnected(BluetoothDevice d, AttributionSource s, int transport) { return connect(s, "isConnected") && connected(d.getAddress()); }
        public EncryptionStatus.InnerParcel getEncryptionStatus(BluetoothDevice d, AttributionSource s, int transport) { connect(s, "getEncryptionStatus"); return null; }
        public String getRemoteName(BluetoothDevice d, AttributionSource s) { return connect(s, "getRemoteName") ? (String) prop(d, "Name") : null; }
        public int getRemoteType(BluetoothDevice d, AttributionSource s) { return connect(s, "getRemoteType") ? type(d.getAddress()) : BluetoothDevice.DEVICE_TYPE_UNKNOWN; }
        /** BlueZ's alias falls back to the address with dashes; on Android there is none then. */
        public String getRemoteAlias(BluetoothDevice d, AttributionSource s) {
            String a = connect(s, "getRemoteAlias") ? (String) prop(d, "Alias") : null;
            return a != null && a.replace('-', ':').equalsIgnoreCase(d.getAddress()) ? null : a;
        }
        /** AdapterServiceBinder: only for the app's companion devices (Utils.enforceCdmAssociationIfNotBluetoothPrivileged) */
        public int setRemoteAlias(BluetoothDevice d, String alias, AttributionSource s) {
            if (alias != null && alias.isEmpty()) throw new IllegalArgumentException("alias cannot be the empty string");
            if (!connect(s, "setRemoteAlias")) return BluetoothStatusCodes.ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION;
            if (!granted(Manifest.permission.BLUETOOTH_PRIVILEGED, s.getUid()) && !associated(s.getPackageName(), d.getAddress()))
                throw new SecurityException("The application with package name " + s.getPackageName() + " does not have a CDM association with the Bluetooth Device");
            if (!bz.has(bz.device(d.getAddress()), Bluez.DEVICE)) return BluetoothStatusCodes.ERROR_DEVICE_NOT_BONDED;
            bz.set(bz.device(d.getAddress()), Bluez.DEVICE, "Alias", "s", alias == null ? "" : alias);
            return BluetoothStatusCodes.SUCCESS;
        }
        public int getRemoteClass(BluetoothDevice d, AttributionSource s) { return connect(s, "getRemoteClass") ? num(prop(d, "Class"), 0) : 0; }
        public List<ParcelUuid> getRemoteUuids(BluetoothDevice d, AttributionSource s) { return connect(s, "getRemoteUuids") ? uuids(d.getAddress()) : new ArrayList<>(); }
        /** BlueZ resolves the services when it connects: the answer is what it has. */
        public boolean fetchRemoteUuids(BluetoothDevice d, int transport, AttributionSource s) {
            if (!connect(s, "fetchRemoteUuids") || !on()) return false;
            Bluez.post(() -> sendUuids(d.getAddress()));
            return true;
        }
        public int getBatteryLevel(BluetoothDevice d, AttributionSource s) { return connect(s, "getBatteryLevel") ? BluetoothDevice.BATTERY_LEVEL_UNKNOWN : BluetoothDevice.BATTERY_LEVEL_BLUETOOTH_OFF; }
        public int getMaxConnectedAudioDevices(AttributionSource s) { return connect(s, "getMaxConnectedAudioDevices") ? 1 : -1; }
        public int getPhonebookAccessPermission(BluetoothDevice d, AttributionSource s) { connect(s, "getPhonebookAccessPermission"); return BluetoothDevice.ACCESS_UNKNOWN; }
        public int getMessageAccessPermission(BluetoothDevice d, AttributionSource s) { connect(s, "getMessageAccessPermission"); return BluetoothDevice.ACCESS_UNKNOWN; }
        public void logL2capcocServerConnection(BluetoothDevice d, int port, boolean secured, int result, long a, long b, long c, long t) {}
        public void logL2capcocClientConnection(BluetoothDevice d, int port, boolean secured, int result, long a, long b, long c) {}

        public boolean isMultiAdvertisementSupported() { return advertiser.instances() >= 5; }   // MIN_ADVT_INSTANCES_FOR_MA
        /** the controller filters (BlueZ's advertisement monitor offloads its patterns) */
        public boolean isOffloadedFilteringSupported() {
            Object f = bz.get(bz.adapter(), "org.bluez.AdvertisementMonitorManager1", "SupportedFeatures");
            return f instanceof List && ((List<?>) f).contains("controller-patterns");
        }
        public boolean isOffloadedScanBatchingSupported() { return false; }
        public boolean isActivityAndEnergyReportingSupported() { return false; }
        public boolean isLe2MPhySupported() { return advertiser.channel("2M"); }
        public boolean isLeCodedPhySupported() { return advertiser.channel("Coded"); }
        public boolean isLeExtendedAdvertisingSupported() { return advertiser.channel("1M"); }
        public boolean isLePeriodicAdvertisingSupported() { return false; }
        public int getLeMaximumAdvertisingDataLength() { return advertiser.maxLength(); }
        public boolean isLeAudioSupported() { return le.leAudio(); }
        public boolean isLeAudioBroadcastSourceSupported() { return le.media(BluetoothProfiles.BROADCAST_SOURCE); }
        public boolean isLeAudioBroadcastAssistantSupported() { return le.media(BluetoothProfiles.BROADCAST_SINK); }
        public int isDistanceMeasurementSupported(AttributionSource s) { return BluetoothStatusCodes.FEATURE_NOT_SUPPORTED; }
        public int getOffloadedTransportDiscoveryDataScanSupported(AttributionSource s) { return BluetoothStatusCodes.FEATURE_NOT_SUPPORTED; }
        public boolean isLeCocSocketOffloadSupported(AttributionSource s) { return false; }
        public boolean isRfcommSocketOffloadSupported(AttributionSource s) { return false; }
    }

    /** pkg has a companion device association (not self-managed) with the device at address */
    static boolean associated(String pkg, String address) {
        long id = Binder.clearCallingIdentity();
        try {
            android.companion.ICompanionDeviceManager m = android.companion.ICompanionDeviceManager.Stub.asInterface(Broker.service(Context.COMPANION_DEVICE_SERVICE));
            if (m != null) for (android.companion.AssociationInfo a : m.getAllAssociationsForUser(0))
                if (a.getPackageName().equals(pkg) && !a.isSelfManaged() && a.getDeviceMacAddress() != null && address.equalsIgnoreCase(a.getDeviceMacAddress().toString())) return true;
            return false;
        } catch (RemoteException e) { return false; }
        finally { Binder.restoreCallingIdentity(id); }
    }

    // ---- A2dpServiceBinder, HeadsetService's binder: the state; connecting and the active device are the desktop's
    private final A2dp a2dp = new A2dp();
    private final Headset headset = new Headset();
    /** the binder of a profile that runs (AdapterService.getStartedProfile); LE_AUDIO_BROADCAST is LE_AUDIO's */
    IBinder profile(int profile) {
        if (!supported(profile)) return null;
        switch (profile) {
            case BluetoothProfile.A2DP: return a2dp;
            case BluetoothProfile.HEADSET: return headset;
            case BluetoothProfile.LE_AUDIO: case BluetoothProfile.LE_AUDIO_BROADCAST: return le.leAudio;
            case BluetoothProfile.CSIP_SET_COORDINATOR: return le.csip;
            case BluetoothProfile.HEARING_AID: return le.hearingAid;
            case BluetoothProfile.HID_DEVICE: return hid;
            default: return null;
        }
    }
    boolean supported(int profile) {
        switch (profile) {
            case BluetoothProfile.A2DP: case BluetoothProfile.HEADSET: case BluetoothProfile.HID_DEVICE: return true;
            case BluetoothProfile.LE_AUDIO: case BluetoothProfile.LE_AUDIO_BROADCAST: return le.leAudio();
            case BluetoothProfile.CSIP_SET_COORDINATOR: return le.csipSupported();
            case BluetoothProfile.HEARING_AID: return le.hearingAidSupported();
            default: return false;
        }
    }
    int profileState(int profile, BluetoothDevice d, AttributionSource s) {
        return connect(s, "getConnectionState") && profile(profile, d.getAddress()) ? BluetoothProfile.STATE_CONNECTED : BluetoothProfile.STATE_DISCONNECTED;
    }
    List<BluetoothDevice> states(int profile, AttributionSource s, int... states) {
        return connect(s, "getDevicesMatchingConnectionStates") ? profileDevices(profile, states) : new ArrayList<>();
    }
    boolean privileged(AttributionSource s, String what) { connect(s, what); enforcePrivileged(); return false; }
    final class A2dp extends IBluetoothA2dp.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public boolean connect(BluetoothDevice d, AttributionSource s) { return privileged(s, "connect"); }
        public boolean disconnect(BluetoothDevice d, AttributionSource s) { return privileged(s, "disconnect"); }
        public List<BluetoothDevice> getConnectedDevices(AttributionSource s) { return states(BluetoothProfile.A2DP, s, BluetoothProfile.STATE_CONNECTED); }
        public List<BluetoothDevice> getDevicesMatchingConnectionStates(int[] x, AttributionSource s) { return states(BluetoothProfile.A2DP, s, x); }
        public int getConnectionState(BluetoothDevice d, AttributionSource s) { return profileState(BluetoothProfile.A2DP, d, s); }
        public boolean setActiveDevice(BluetoothDevice d, AttributionSource s) { return privileged(s, "setActiveDevice"); }
        public BluetoothDevice getActiveDevice(AttributionSource s) { Bluetooth.this.connect(s, "getActiveDevice"); return null; }
        public boolean isA2dpPlaying(BluetoothDevice d, AttributionSource s) { return Bluetooth.this.connect(s, "isA2dpPlaying") && "active".equals(bz.get(transport(d.getAddress()), Bluez.TRANSPORT, "State")); }
        public List<BluetoothCodecType> getSupportedCodecTypes() { return new ArrayList<>(); }
        public BluetoothCodecStatus getCodecStatus(BluetoothDevice d, AttributionSource s) { Bluetooth.this.connect(s, "getCodecStatus"); return null; }
    }
    final class Headset extends IBluetoothHeadset.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public boolean connect(BluetoothDevice d, AttributionSource s) { return privileged(s, "connect"); }
        public boolean disconnect(BluetoothDevice d, AttributionSource s) { return privileged(s, "disconnect"); }
        public List<BluetoothDevice> getConnectedDevices(AttributionSource s) { return states(BluetoothProfile.HEADSET, s, BluetoothProfile.STATE_CONNECTED); }
        public List<BluetoothDevice> getDevicesMatchingConnectionStates(int[] x, AttributionSource s) { return states(BluetoothProfile.HEADSET, s, x); }
        public int getConnectionState(BluetoothDevice d, AttributionSource s) { return profileState(BluetoothProfile.HEADSET, d, s); }
        public boolean startVoiceRecognition(BluetoothDevice d, AttributionSource s) { Bluetooth.this.connect(s, "startVoiceRecognition"); return false; }
        public boolean stopVoiceRecognition(BluetoothDevice d, AttributionSource s) { Bluetooth.this.connect(s, "stopVoiceRecognition"); return false; }
        public boolean isAudioConnected(BluetoothDevice d, AttributionSource s) { Bluetooth.this.connect(s, "isAudioConnected"); return false; }
        public int getAudioState(BluetoothDevice d, AttributionSource s) { Bluetooth.this.connect(s, "getAudioState"); return BluetoothHeadset.STATE_AUDIO_DISCONNECTED; }
        public boolean sendVendorSpecificResultCode(BluetoothDevice d, String command, String arg, AttributionSource s) { Bluetooth.this.connect(s, "sendVendorSpecificResultCode"); return false; }
        public BluetoothDevice getActiveDevice(AttributionSource s) { Bluetooth.this.connect(s, "getActiveDevice"); return null; }
        public boolean isNoiseReductionSupported(BluetoothDevice d, AttributionSource s) { Bluetooth.this.connect(s, "isNoiseReductionSupported"); return false; }
        public boolean isVoiceRecognitionSupported(BluetoothDevice d, AttributionSource s) { Bluetooth.this.connect(s, "isVoiceRecognitionSupported"); return false; }
    }
}
