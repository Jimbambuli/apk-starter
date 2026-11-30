package probe;

import android.Manifest;
import android.app.ActivityManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.IBluetoothScan;
import android.bluetooth.le.*;
import android.content.AttributionSource;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.bluetooth.BluetoothUuid;
import android.os.ParcelUuid;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.WorkSource;
import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * LE scans (ScanController) on BlueZ's discovery: a result for every change of a device's advertisement. Its scan record is
 * put together again from the fields that BlueZ parsed. As on a controller without offload: no batches, no first match/lost
 * (BluetoothLeScanner refuses them itself). BlueZ has no scan modes; an opportunistic scan sees what others find.
 */
final class BluetoothScan extends IBluetoothScan.Stub implements Bluetooth.Part {
    private static final class Client {
        final int id; final Bluetooth.Owner o; final IScannerCallback callback; final PendingIntent intent;
        ScanSettings settings; List<ScanFilter> filters; boolean disavowed, location, started; long since;
        Client(int id, Bluetooth.Owner o, IScannerCallback c, PendingIntent i) { this.id = id; this.o = o; callback = c; intent = i; }
    }
    final Bluetooth bt;
    private final Map<Integer, Client> clients = new ConcurrentHashMap<>();
    private final AtomicInteger ids = new AtomicInteger();
    BluetoothScan(Bluetooth bt) { this.bt = bt; }
    private boolean may(AttributionSource s, String what) { return bt.allowed(Bluetooth.SCAN, s, "ScanController." + what + "()"); }

    boolean scanning() {
        for (Client c : clients.values()) if (c.started && c.settings.getScanMode() != ScanSettings.SCAN_MODE_OPPORTUNISTIC) return true;
        return false;
    }
    /** Broker.PENDING: results start the app again. */
    boolean pending() { for (Client c : clients.values()) if (c.intent != null && c.started) return true; return false; }
    public boolean keeps(int uid) { for (Client c : clients.values()) if (c.intent != null && c.o.uid == uid) return true; return false; }
    public void died(int pid) { if (clients.values().removeIf(c -> c.intent == null && c.o.pid == pid)) bt.updateSession(); }
    public void off() { clients.clear(); Life.changed(); }

    /** The caller's scanner; scanners of others do not exist for it. */
    private Client mine(int id) { Client c = clients.get(id); return c != null && c.o.uid == Binder.getCallingUid() ? c : null; }
    /** AppScanStats: no more than 5 scans in 30 s (those that are over, by their start). */
    private final Map<Integer, ArrayDeque<Long>> over = new HashMap<>();   // uid ->; on the module's thread
    private void ended(Client c) {
        if (!c.started) return;
        c.started = false;
        ArrayDeque<Long> l = over.computeIfAbsent(c.o.uid, u -> new ArrayDeque<>());
        l.add(c.since);
        if (l.size() > 5) l.remove();
    }
    private boolean tooFrequent(int uid) {
        ArrayDeque<Long> l = over.get(uid);
        return l != null && l.size() == 5 && SystemClock.elapsedRealtime() - l.peek() < 30000;
    }
    private void remove(Client c) { if (clients.remove(c.id) != null) Bluez.post(() -> { ended(c); bt.updateSession(); Life.changed(); }); }

    public void registerScanner(IScannerCallback cb, WorkSource ws, AttributionSource s) {
        Broker.who("bluetooth.registerScanner");
        if (ws != null && !Bluetooth.granted(Manifest.permission.UPDATE_DEVICE_STATS, Binder.getCallingUid())) throw new SecurityException("uid " + Binder.getCallingUid() + " needs " + Manifest.permission.UPDATE_DEVICE_STATS);
        if (!may(s, "registerScanner")) return;
        Client c = new Client(ids.incrementAndGet(), new Bluetooth.Owner(s.getPackageName()), Objects.requireNonNull(cb), null);
        boolean privileged = Bluetooth.granted(Manifest.permission.BLUETOOTH_PRIVILEGED, s.getUid());
        Bluez.post(() -> {
            boolean no = !privileged && tooFrequent(c.o.uid);
            if (no) D.log("broker: bluetooth: " + c.o.pkg + " is scanning too frequently"); else clients.put(c.id, c);
            try { cb.onScannerRegistered(no ? ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY : ScanCallback.NO_ERROR, no ? -1 : c.id); } catch (RemoteException e) { remove(c); }
        });
    }
    public void unregisterScanner(int id, AttributionSource s) { Client c = may(s, "unregisterScanner") ? mine(id) : null; if (c != null) remove(c); }
    /** ScanBinder.enforcePrivilegedPermissionIfNeeded */
    private static void checkPrivileged(boolean on, ScanSettings t, List<ScanFilter> filters) {
        if (!on || t != null && (t.getScanMode() == ScanSettings.SCAN_MODE_AMBIENT_DISCOVERY || t.getReportDelayMillis() != 0 && t.getScanResultType() == ScanSettings.SCAN_RESULT_TYPE_ABBREVIATED)) Bluetooth.enforcePrivileged();
        if (filters != null) for (ScanFilter f : filters)
            if (f.getDeviceAddress() != null && (f.getAddressType() != BluetoothDevice.ADDRESS_TYPE_PUBLIC || f.getIrk() != null)) Bluetooth.enforcePrivileged();
    }
    private void start(Client c, ScanSettings t, List<ScanFilter> filters, AttributionSource s) {
        c.settings = t != null ? t : new ScanSettings.Builder().build();
        c.filters = filters != null ? filters : new ArrayList<>();
        c.disavowed = Bluetooth.disavowed(s);
        c.location = c.disavowed || (Bluetooth.targets(s.getUid(), Build.VERSION_CODES.Q) ? Bluetooth.location(s, Manifest.permission.ACCESS_FINE_LOCATION)
                : Bluetooth.location(s, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION));
        Bluez.post(() -> {
            if (!bt.on()) { clients.remove(c.id); return; }
            c.started = true; c.since = SystemClock.elapsedRealtime();
            bt.updateSession();
            for (String a : bt.addresses()) {   // in range in this session already
                Map<String, Object> p = bt.bz.props(bt.bz.device(a), Bluez.DEVICE);
                if (p != null && p.containsKey("RSSI")) deliver(List.of(c), a, p);
            }
        });
    }
    public void startScan(int id, ScanSettings t, List<ScanFilter> filters, AttributionSource s) {
        checkPrivileged(bt.on(), t, filters);
        Client c = may(s, "startScan") ? mine(id) : null;
        if (c != null && !c.started) start(c, t, filters, s);
    }
    public void registerPiAndStartScan(PendingIntent i, ScanSettings t, List<ScanFilter> filters, AttributionSource s) {
        checkPrivileged(bt.on(), t, filters);
        if (!may(s, "registerPiAndStartScan") || i.getCreatorUid() != s.getUid()) return;
        Client c = new Client(ids.incrementAndGet(), new Bluetooth.Owner(s.getPackageName()), null, i);
        synchronized (clients) {
            for (Client o : clients.values()) if (i.equals(o.intent)) return;
            clients.put(c.id, c);
        }
        start(c, t, filters, s);
    }
    public void stopScan(int id, AttributionSource s) {
        Client c = may(s, "stopScan") ? mine(id) : null;
        if (c != null) Bluez.post(() -> { ended(c); bt.updateSession(); });
    }
    public void stopScanForIntent(PendingIntent i, AttributionSource s) {
        if (may(s, "stopScanForIntent")) for (Client c : clients.values()) if (i.equals(c.intent) && c.o.uid == s.getUid()) remove(c);
    }
    public void flushPendingBatchResults(int id, AttributionSource s) { may(s, "flushPendingBatchResults"); }
    /** Periodic advertising: not in BlueZ's D-Bus API. */
    public void registerSync(ScanResult r, int skip, int timeout, IPeriodicAdvertisingCallback cb, AttributionSource s) {
        if (may(s, "registerSync")) Bluez.post(() -> { try { cb.onSyncEstablished(0, r.getDevice(), 0, 0, 0, PeriodicAdvertisingCallback.SYNC_NO_RESOURCES); } catch (RemoteException e) { } });
    }
    public void unregisterSync(IPeriodicAdvertisingCallback cb, AttributionSource s) { may(s, "unregisterSync"); }
    public void transferSync(BluetoothDevice d, int data, int handle, AttributionSource s) { may(s, "transferSync"); }
    public void transferSetInfo(BluetoothDevice d, int data, int handle, IPeriodicAdvertisingCallback cb, AttributionSource s) { may(s, "transferSetInfo"); }
    public int numHwTrackFiltersAvailable(AttributionSource s) { may(s, "numHwTrackFiltersAvailable"); return 0; }

    // ---- results
    private static final Set<String> ADVERTISED = Set.of("RSSI", "ManufacturerData", "ServiceData", "AdvertisingData", "TxPower", "AdvertisingFlags");
    private void advertisement(String path, String itf, Map<String, Object> ch) {
        if (!itf.equals(Bluez.DEVICE) || clients.isEmpty() || Collections.disjoint(ch.keySet(), ADVERTISED)) return;
        String a = bt.bz.address(path);
        Map<String, Object> p = a == null ? null : bt.bz.props(path, Bluez.DEVICE);
        if (p != null && p.containsKey("RSSI")) deliver(clients.values(), a, p);
    }
    public void added(String path, String itf, Map<String, Object> p) { advertisement(path, itf, p); }
    public void changed(String path, String itf, Map<String, Object> ch) { advertisement(path, itf, ch); }
    public void removed(String path, String itf, Map<String, Object> last) {}
    public void reset(boolean present) {}

    private void deliver(Collection<Client> to, String address, Map<String, Object> p) {
        ScanResult r = null;
        boolean off = Bluetooth.locationOff();
        for (Client c : to) {
            if (!c.started || !c.location || off && !c.disavowed) continue;
            // AOSP looks at the permission when the scan starts; taken away later, the app ends there
            if (!Bluetooth.granted(Bluetooth.SCAN, c.o.uid)) continue;
            if (r == null) r = result(address, p);
            if (!matches(c, r) || c.disavowed && r.getScanRecord().matchesAnyField(BluetoothScan::beacon)) continue;
            int type = c.settings.getCallbackType();
            if (type != ScanSettings.CALLBACK_TYPE_ALL_MATCHES && type != ScanSettings.CALLBACK_TYPE_ALL_MATCHES_AUTO_BATCH) continue;
            try {
                if (c.callback != null) c.callback.onScanResult(r);
                else send(c, r);
            } catch (RemoteException e) { remove(c); }
        }
    }
    /** AdapterService's location denylist, for apps with neverForLocation: Eddystone (but for encrypted ids), iBeacon. */
    private static boolean beacon(byte[] f) {   // length, type, data
        return f.length > 3 && f[1] == 0x16 && f[2] == (byte) 0xAA && f[3] == (byte) 0xFE && !(f.length > 4 && (f[4] & 0xF0) == 0x40)
                || f.length > 4 && f[1] == (byte) 0xFF && f[2] == 0x4C && f[3] == 0 && f[4] == 2;
    }
    private void send(Client c, ScanResult r) {
        Intent i = new Intent().putParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, new ArrayList<>(List.of(r)))
                .putExtra(BluetoothLeScanner.EXTRA_CALLBACK_TYPE, ScanSettings.CALLBACK_TYPE_ALL_MATCHES);
        PendingIntents.Pir t = PendingIntents.pir(c.intent.getTarget());
        if (t == null || Broker.pm.forUid(c.o.uid) == null || t.sendInner(0, i, null, null, null, null) == ActivityManager.START_CANCELED) remove(c);
    }
    private static boolean matches(Client c, ScanResult r) {
        if (r.getRssi() < c.settings.getRssiThreshold()) return false;
        for (ScanFilter f : c.filters) if (f.matches(r)) return true;
        return c.filters.isEmpty();
    }
    private static ScanResult result(String address, Map<String, Object> p) {
        Object tx = p.get("TxPower");
        // as ScanResult(device, record, rssi, time): legacy, connectable, 1M
        return new ScanResult(Bluetooth.device(address, Bluetooth.addressType(p)), ScanResult.DATA_COMPLETE << 5 | 0x11, BluetoothDevice.PHY_LE_1M, ScanResult.PHY_UNUSED, ScanResult.SID_NOT_PRESENT,
                Bluetooth.num(tx, ScanResult.TX_POWER_NOT_PRESENT), Bluetooth.num(p.get("RSSI"), 0), ScanResult.PERIODIC_INTERVAL_NOT_PRESENT, ScanRecord.parseFromBytes(record(p)), SystemClock.elapsedRealtimeNanos());
    }

    /** The AD structures. */
    @SuppressWarnings("unchecked") static byte[] record(Map<String, Object> p) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(), u16 = new ByteArrayOutputStream(), u32 = new ByteArrayOutputStream(), u128 = new ByteArrayOutputStream();
        if (p.get("AdvertisingFlags") instanceof byte[]) ad(out, ScanRecord.DATA_TYPE_FLAGS, (byte[]) p.get("AdvertisingFlags"));
        if (p.get("UUIDs") != null) for (Object u : (List<?>) p.get("UUIDs")) {
            byte[] b = uuid((String) u);
            (b.length == 2 ? u16 : b.length == 4 ? u32 : u128).write(b, 0, b.length);
        }
        if (u16.size() > 0) ad(out, ScanRecord.DATA_TYPE_SERVICE_UUIDS_16_BIT_COMPLETE, u16.toByteArray());
        if (u32.size() > 0) ad(out, ScanRecord.DATA_TYPE_SERVICE_UUIDS_32_BIT_COMPLETE, u32.toByteArray());
        if (u128.size() > 0) ad(out, ScanRecord.DATA_TYPE_SERVICE_UUIDS_128_BIT_COMPLETE, u128.toByteArray());
        if (p.get("Name") != null) ad(out, ScanRecord.DATA_TYPE_LOCAL_NAME_COMPLETE, ((String) p.get("Name")).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if (p.get("TxPower") != null) ad(out, ScanRecord.DATA_TYPE_TX_POWER_LEVEL, new byte[] {(byte) Bluetooth.num(p.get("TxPower"), 0)});
        if (p.get("Appearance") != null) ad(out, 0x19, le16(Bluetooth.num(p.get("Appearance"), 0)));
        if (p.get("ServiceData") != null) ((Map<String, byte[]>) p.get("ServiceData")).forEach((u, d) -> {
            byte[] b = uuid(u);
            ad(out, b.length == 2 ? ScanRecord.DATA_TYPE_SERVICE_DATA_16_BIT : b.length == 4 ? ScanRecord.DATA_TYPE_SERVICE_DATA_32_BIT : ScanRecord.DATA_TYPE_SERVICE_DATA_128_BIT, join(b, d));
        });
        if (p.get("ManufacturerData") != null) ((Map<Number, byte[]>) p.get("ManufacturerData")).forEach((id, d) -> ad(out, ScanRecord.DATA_TYPE_MANUFACTURER_SPECIFIC_DATA, join(le16(id.intValue()), d)));
        if (p.get("AdvertisingData") != null) ((Map<Number, byte[]>) p.get("AdvertisingData")).forEach((t, d) -> ad(out, t.intValue(), d));
        return out.toByteArray();
    }
    private static byte[] uuid(String u) { return BluetoothUuid.uuidToBytes(ParcelUuid.fromString(u)); }   // 2, 4 or 16, little endian
    private static byte[] le16(int v) { return new byte[] {(byte) v, (byte) (v >> 8)}; }
    private static byte[] join(byte[] a, byte[] b) { byte[] r = Arrays.copyOf(a, a.length + b.length); System.arraycopy(b, 0, r, a.length, b.length); return r; }
    private static void ad(ByteArrayOutputStream out, int type, byte[] d) {
        int n = Math.min(d.length, 254);
        out.write(n + 1); out.write(type); out.write(d, 0, n);
    }
}
