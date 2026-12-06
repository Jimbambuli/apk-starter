package io.github.jimbambuli.ahl.bt;

import android.app.Activity;
import android.app.PendingIntent;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.*;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.ParcelUuid;
import android.os.Process;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeUnit;

/** Bluetooth as apps see it (public SDK only); extra "url": commands, run one after the other. Results as "BT ..." lines. */
public class Main extends Activity {
    static void log(String s) { System.err.println("BT " + s); }
    static final String LE = "C0:00:00:00:00:01", CLASSIC = "00:00:00:00:00:02", GONE = "00:00:00:00:00:99";
    static final UUID SPP = u(0x1101), HEART = u(0x180d), RATE = u(0x2a37), CCCD = u(0x2902), OWN = UUID.fromString("12345678-0000-4000-8000-000000000001"),
            OWN_CHAR = UUID.fromString("12345678-0000-4000-8000-000000000002"), SECRET = UUID.fromString("12345678-0000-4000-8000-000000000003");
    static UUID u(int x) { return UUID.fromString(String.format("%08x-0000-1000-8000-00805f9b34fb", x)); }
    BluetoothManager bm; BluetoothAdapter ad; Handler h = new Handler();
    static boolean registered;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        bm = getApplicationContext().getSystemService(BluetoothManager.class); ad = bm == null ? null : bm.getAdapter();
        String cmd = getIntent().getStringExtra("url");
        log(getPackageName() + " pid " + Process.myPid() + " cmd " + cmd);
        new Thread(() -> {
            for (String c : cmd == null ? new String[0] : cmd.split(",")) {
                try { run(c); } catch (Throwable e) { log(c + " FAILED " + e); }
                log("done " + c);
            }
        }).start();
    }
    void run(String c) throws Exception {
        switch (c) {
            case "state": state(); break;
            case "perm": perm(); break;
            case "recv": if (!registered) recv(); registered = true; break;
            case "disc": log("startDiscovery " + ad.startDiscovery()); break;
            case "cancel": log("cancelDiscovery " + ad.cancelDiscovery()); break;
            case "scan": scan(); break;
            case "scanstop": if (cb != null) ad.getBluetoothLeScanner().stopScan(cb); break;
            case "scanpi": log("scanpi " + ad.getBluetoothLeScanner().startScan(null, null, pi())); break;
            case "pistop": ad.getBluetoothLeScanner().stopScan(pi()); break;
            case "gatt": gatt(false); break;
            case "gattkeep": gatt(true); break;
            case "gattgone": gattGone(); break;
            case "auto": ad.getRemoteDevice(LE).connectGatt(this, true, new BluetoothGattCallback() {
                @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) { log("auto state " + status + " " + state); } }); break;
            case "bond": log("createBond " + ad.getRemoteDevice(CLASSIC).createBond()); break;
            case "unbond": log("removeBond " + BluetoothDevice.class.getMethod("removeBond").invoke(ad.getRemoteDevice(CLASSIC))); break;
            case "spp": spp(SPP); break;
            case "sppfail": spp(u(0x1199)); break;
            case "srv": srv(); break;
            case "adv": adv(); break;
            case "advstop": ad.getBluetoothLeAdvertiser().stopAdvertising(ac); break;
            case "server": server(); break;
            case "le": le(); break;
            case "hid": hid(); break;
            case "cdm": cdm(); break;
            case "vdm": vdm(); break;
            case "hidend": if (hidp != null) log("hid unregister " + hidp.unregisterApp()); break;
            case "enable": runOnUiThread(() -> startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 1)); break;
            case "discoverable": runOnUiThread(() -> startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120), 2)); break;
            case "legacy": log("legacy enable " + ad.enable() + " disable " + ad.disable()); break;
            case "kill": Process.killProcess(Process.myPid()); break;
            case "finish": runOnUiThread(this::finish); break;
            default: Thread.sleep(Integer.parseInt(c));
        }
    }
    @Override protected void onActivityResult(int req, int res, Intent d) { log("result " + req + " " + res); }

    interface X { Object run() throws Exception; }
    void try_(String n, X x) { String r; try { r = String.valueOf(x.run()); } catch (Throwable e) { r = e.getClass().getSimpleName() + " " + e.getMessage(); } log("try " + n + " = " + r); }

    static List<String> addresses(List<BluetoothDevice> l) { List<String> r = new ArrayList<>(); for (BluetoothDevice d : l) r.add(d.getAddress()); return r; }
    /** BluetoothDevice.toString() gives the anonymized address (CHANGE_TO_STRING_REDACTED) */
    static String address(BluetoothDevice d) { return d == null ? "null" : d.getAddress(); }
    void state() throws Exception {
        PackageManager pm = getPackageManager();
        log("features " + pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH) + " " + pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) + " adapter " + (ad != null));
        if (ad == null) return;
        log("state " + ad.getState() + " enabled " + ad.isEnabled());
        PackageInfo pi = pm.getPackageInfo(getPackageName(), PackageManager.GET_PERMISSIONS);
        for (int i = 0; i < pi.requestedPermissions.length; i++) if (pi.requestedPermissions[i].contains("BLUETOOTH_"))
            log("permission " + pi.requestedPermissions[i].substring(19) + " granted " + ((pi.requestedPermissionsFlags[i] & 2) != 0) + " neverForLocation " + ((pi.requestedPermissionsFlags[i] & PackageInfo.REQUESTED_PERMISSION_NEVER_FOR_LOCATION) != 0));
        try_("name", ad::getName);
        try_("address", ad::getAddress);
        try_("scanmode", ad::getScanMode);
        try_("bonded", () -> { List<String> l = new ArrayList<>(); for (BluetoothDevice d : ad.getBondedDevices()) l.add(d.getAddress() + " " + d.getName() + " type " + d.getType() + " class " + d.getBluetoothClass() + " bond " + d.getBondState() + " uuids " + (d.getUuids() == null ? 0 : d.getUuids().length)); return l; });
        try_("le", () -> ad.isMultipleAdvertisementSupported() + " 2m " + ad.isLe2MPhySupported() + " coded " + ad.isLeCodedPhySupported() + " batch " + ad.isOffloadedScanBatchingSupported() + " max " + ad.getLeMaximumAdvertisingDataLength());
        try_("gattdevices", () -> bm.getConnectedDevices(BluetoothProfile.GATT));
        for (int p : new int[] {BluetoothProfile.A2DP, BluetoothProfile.HEADSET}) {
            SynchronousQueue<BluetoothProfile> q = new SynchronousQueue<>();
            try_("proxy " + p, () -> ad.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
                @Override public void onServiceConnected(int n, BluetoothProfile x) { q.offer(x); }
                @Override public void onServiceDisconnected(int n) {}
            }, p));
            BluetoothProfile x = q.poll(5, TimeUnit.SECONDS);
            try_("profile " + p, () -> addresses(x.getConnectedDevices()) + (p == BluetoothProfile.A2DP && !x.getConnectedDevices().isEmpty() ? " playing " + ((BluetoothA2dp) x).isA2dpPlaying(x.getConnectedDevices().get(0)) : ""));
        }
        try_("profilestate", () -> ad.getProfileConnectionState(BluetoothProfile.A2DP));
    }
    BluetoothProfile proxy(int p) throws Exception {
        SynchronousQueue<BluetoothProfile> q = new SynchronousQueue<>();
        log("proxy " + p + " " + ad.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
            @Override public void onServiceConnected(int n, BluetoothProfile x) { q.offer(x); }
            @Override public void onServiceDisconnected(int n) {}
        }, p));
        return q.poll(5, TimeUnit.SECONDS);
    }
    /** LE audio, hearing aids: support, the connected devices, the group of a set */
    void le() throws Exception {
        log("le supported " + ad.isLeAudioSupported() + " source " + ad.isLeAudioBroadcastSourceSupported() + " assistant " + ad.isLeAudioBroadcastAssistantSupported());
        BluetoothLeAudio la = (BluetoothLeAudio) proxy(BluetoothProfile.LE_AUDIO);
        try_("leaudio", () -> { List<String> l = new ArrayList<>(); for (BluetoothDevice d : la.getConnectedDevices()) l.add(d.getAddress() + " group " + la.getGroupId(d) + " lead " + address(la.getConnectedGroupLeadDevice(la.getGroupId(d))) + " state " + la.getConnectionState(d)); return l; });
        BluetoothHearingAid ha = (BluetoothHearingAid) proxy(BluetoothProfile.HEARING_AID);
        try_("hearingaid", () -> addresses(ha.getConnectedDevices()));
        try_("profilestate le", () -> ad.getProfileConnectionState(BluetoothProfile.LE_AUDIO));
    }
    /** A companion device: the association request goes to CompanionDeviceManagerService, its dialog searches */
    void cdm() {
        android.companion.CompanionDeviceManager m = getSystemService(android.companion.CompanionDeviceManager.class);
        log("cdm " + (m != null) + " associations " + m.getMyAssociations().size());
        android.companion.AssociationRequest r = new android.companion.AssociationRequest.Builder().addDeviceFilter(new android.companion.BluetoothDeviceFilter.Builder().build()).build();
        m.associate(r, Runnable::run, new android.companion.CompanionDeviceManager.Callback() {
            @Override public void onAssociationPending(IntentSender s) {
                log("cdm pending");
                runOnUiThread(() -> { try { startIntentSenderForResult(s, 3, null, 0, 0, 0); } catch (IntentSender.SendIntentException e) { log("cdm " + e); } });
            }
            @Override public void onAssociationCreated(android.companion.AssociationInfo a) { log("cdm created " + a.getDeviceMacAddress()); }
            @Override public void onFailure(CharSequence e) { log("cdm failure " + e); }
        });
    }
    /** Virtual devices: none, the default device; a sound effect asks for the device's policy */
    void vdm() {
        android.companion.virtual.VirtualDeviceManager v = getSystemService(android.companion.virtual.VirtualDeviceManager.class);
        log("vdm " + (v != null) + (v != null ? " devices " + v.getVirtualDevices().size() : "") + " id " + getDeviceId());
        getSystemService(android.media.AudioManager.class).playSoundEffect(android.media.AudioManager.FX_KEY_CLICK);
        log("vdm sound");
    }
    static BluetoothHidDevice hidp;
    /** The HID device role: a keyboard; answers the host's requests and types an "a" once connected */
    void hid() throws Exception {
        hidp = (BluetoothHidDevice) proxy(BluetoothProfile.HID_DEVICE);
        byte[] keyboard = {0x05, 0x01, 0x09, 0x06, (byte) 0xa1, 0x01, 0x05, 0x07, 0x19, (byte) 0xe0, 0x29, (byte) 0xe7, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, (byte) 0x95, 0x08,
                (byte) 0x81, 0x02, (byte) 0x95, 0x01, 0x75, 0x08, (byte) 0x81, 0x01, (byte) 0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65,
                (byte) 0x81, 0x00, (byte) 0x95, 0x01, 0x75, 0x08, (byte) 0x91, 0x02, (byte) 0xc0};
        BluetoothHidDeviceAppSdpSettings sdp = new BluetoothHidDeviceAppSdpSettings("Tastatur", "Testtastatur", "AHL", BluetoothHidDevice.SUBCLASS1_KEYBOARD, keyboard);
        log("hid register " + hidp.registerApp(sdp, null, null, Runnable::run, new BluetoothHidDevice.Callback() {
            @Override public void onAppStatusChanged(BluetoothDevice d, boolean registered) { log("hid app " + registered); }
            @Override public void onConnectionStateChanged(BluetoothDevice d, int state) {
                log("hid state " + d.getAddress() + " " + state);
                if (state == BluetoothProfile.STATE_CONNECTED) log("hid sent " + hidp.sendReport(d, 0, new byte[] {0, 0, 4, 0, 0, 0, 0, 0}) + " connected " + addresses(hidp.getConnectedDevices()));
            }
            @Override public void onGetReport(BluetoothDevice d, byte type, byte id, int size) { log("hid get " + type + " " + id + " " + size + " reply " + hidp.replyReport(d, type, id, new byte[] {0, 0, 0, 0, 0, 0, 0, 0})); }
            @Override public void onSetProtocol(BluetoothDevice d, byte protocol) { log("hid protocol " + protocol); }
            @Override public void onInterruptData(BluetoothDevice d, byte id, byte[] data) { log("hid data " + id + " " + Arrays.toString(data)); }
            @Override public void onVirtualCableUnplug(BluetoothDevice d) { log("hid unplug " + d.getAddress()); }
        }));
    }
    void perm() {
        for (int p : new int[] {0, 3}) try_("socket " + p, () -> android.system.Os.socket(31 /* AF_BLUETOOTH */, p == 0 ? android.system.OsConstants.SOCK_SEQPACKET : android.system.OsConstants.SOCK_STREAM, p));
        try_("getName", ad::getName);
        try_("bonded", ad::getBondedDevices);
        try_("startDiscovery", ad::startDiscovery);
        try_("isDiscovering", ad::isDiscovering);
        try_("scan", () -> { ad.getBluetoothLeScanner().startScan(new ScanCallback() {}); return "ok"; });
        try_("gatt", () -> ad.getRemoteDevice(LE).connectGatt(this, false, new BluetoothGattCallback() {}));
        try_("socket", () -> { ad.getRemoteDevice(CLASSIC).createRfcommSocketToServiceRecord(SPP).connect(); return "ok"; });
        try_("listen", () -> ad.listenUsingRfcommWithServiceRecord("x", SPP));
        try_("advertise", () -> { ad.getBluetoothLeAdvertiser().startAdvertising(new AdvertiseSettings.Builder().build(), new AdvertiseData.Builder().build(), new AdvertiseCallback() {}); return "ok"; });
        try_("bond", () -> ad.getRemoteDevice(CLASSIC).createBond());
        try_("server", () -> bm.openGattServer(this, new BluetoothGattServerCallback() {}));
    }
    void recv() {
        IntentFilter f = new IntentFilter();
        for (String a : new String[] {BluetoothAdapter.ACTION_STATE_CHANGED, BluetoothAdapter.ACTION_DISCOVERY_STARTED, BluetoothAdapter.ACTION_DISCOVERY_FINISHED, BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED,
                BluetoothAdapter.ACTION_SCAN_MODE_CHANGED, BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED, BluetoothDevice.ACTION_FOUND, BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED,
                BluetoothDevice.ACTION_BOND_STATE_CHANGED, BluetoothDevice.ACTION_NAME_CHANGED, BluetoothDevice.ACTION_UUID, BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED, BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
                BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED, BluetoothHearingAid.ACTION_CONNECTION_STATE_CHANGED, BluetoothHidDevice.ACTION_CONNECTION_STATE_CHANGED}) f.addAction(a);
        Set<String> once = new HashSet<>();
        getApplicationContext().registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                StringBuilder s = new StringBuilder("recv " + i.getAction().replaceAll(".*\\.(action|profile\\.action)\\.(LE_AUDIO_)?", "") + (i.getAction().contains("a2dp") ? " a2dp" : i.getAction().contains("headset") ? " headset" : i.getAction().contains("LE_AUDIO") ? " leaudio"
                        : i.getAction().contains("hearingaid") ? " hearingaid" : i.getAction().contains("hiddevice") ? " hiddevice" : ""));
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d != null) s.append(" ").append(d.getAddress());
                for (String k : new String[] {BluetoothAdapter.EXTRA_PREVIOUS_STATE, BluetoothAdapter.EXTRA_STATE, BluetoothProfile.EXTRA_PREVIOUS_STATE, BluetoothProfile.EXTRA_STATE, BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.EXTRA_BOND_STATE, "android.bluetooth.device.extra.REASON"})
                    if (i.hasExtra(k)) s.append(" ").append(i.getIntExtra(k, -1));
                if (i.hasExtra(BluetoothDevice.EXTRA_NAME)) s.append(" name ").append(i.getStringExtra(BluetoothDevice.EXTRA_NAME));
                if (i.hasExtra(BluetoothDevice.EXTRA_RSSI)) s.append(" rssi ").append(i.getShortExtra(BluetoothDevice.EXTRA_RSSI, (short) 0)).append(" class ").append((Object) i.getParcelableExtra(BluetoothDevice.EXTRA_CLASS));
                if (!i.getAction().equals(BluetoothDevice.ACTION_FOUND) || once.add(String.valueOf(d))) log(s.toString());
            }
        }, f);
        log("receiver");
    }
    static ScanCallback cb;
    void scan() {
        Set<String> seen = new HashSet<>();
        cb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                if (seen.add(r.getDevice().getAddress())) log("scan " + r.getDevice().getAddress() + " rssi " + r.getRssi() + " name " + r.getScanRecord().getDeviceName() + " uuids " + r.getScanRecord().getServiceUuids()
                        + " manufacturer " + Arrays.toString(r.getScanRecord().getManufacturerSpecificData(0x1234)) + " data " + Arrays.toString(r.getScanRecord().getServiceData(new ParcelUuid(HEART))) + " type " + type + " legacy " + r.isLegacy());
            }
            @Override public void onScanFailed(int e) { log("scan failed " + e); }
        };
        ad.getBluetoothLeScanner().startScan(List.of(new ScanFilter.Builder().setServiceUuid(new ParcelUuid(HEART)).build()), new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb);
        log("scan started");
    }
    PendingIntent pi() { return PendingIntent.getBroadcast(this, 1, new Intent(this, Found.class), PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT); }

    final SynchronousQueue<String> q = new SynchronousQueue<>();
    void put(String s) { try { q.offer(s, 5, TimeUnit.SECONDS); } catch (InterruptedException e) { } }
    String take() throws InterruptedException { String s = q.poll(10, TimeUnit.SECONDS); log("gatt " + s); return s; }
    static BluetoothGatt kept;
    void gatt(boolean keep) throws Exception {
        int[] notes = {0};
        BluetoothGatt g = ad.getRemoteDevice(LE).connectGatt(this, false, new BluetoothGattCallback() {
            @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) { if (keep && state == 0) log("kept state " + status + " " + state); put("state " + status + " " + state); }
            @Override public void onServicesDiscovered(BluetoothGatt g, int status) { put("services " + status + " " + g.getServices().size()); }
            @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) { put("mtu " + mtu + " " + status); }
            @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v, int status) { put("read " + new String(v) + " " + status); }
            @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) { put("write " + status); }
            @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) { put("descriptor " + status); }
            @Override public void onDescriptorRead(BluetoothGatt g, BluetoothGattDescriptor d, int status, byte[] v) { put("descriptor read " + Arrays.toString(v) + " " + status); }
            @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v) { if (notes[0]++ < 2) log("notify " + c.getUuid() + " " + Arrays.toString(v)); else if (keep && notes[0] % 10 == 0) log("notify count " + notes[0]); }
            @Override public void onReadRemoteRssi(BluetoothGatt g, int rssi, int status) { put("rssi " + rssi + " " + status); }
        }, BluetoothDevice.TRANSPORT_LE);
        if (!"state 0 2".equals(take())) return;
        g.discoverServices(); take();
        BluetoothGattCharacteristic rate = g.getService(HEART).getCharacteristic(RATE), own = g.getService(OWN).getCharacteristic(OWN_CHAR);
        BluetoothGattDescriptor conf = rate.getDescriptor(CCCD);
        log("gatt properties " + rate.getProperties() + " " + own.getProperties());
        if (!keep) {
            g.requestMtu(512); take();
            g.readCharacteristic(own); take();
            log("gatt write " + g.writeCharacteristic(own, "neu".getBytes(), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)); take();
            g.readCharacteristic(own); take();
            g.writeCharacteristic(own, "cmd".getBytes(), BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE); take();
            g.readCharacteristic(own); take();
            g.readCharacteristic(g.getService(OWN).getCharacteristic(SECRET)); take();
            g.readRemoteRssi(); take();
        }
        g.setCharacteristicNotification(rate, true);
        g.writeDescriptor(conf, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE); take();
        if (keep) { kept = g; return; }
        Thread.sleep(1500);
        g.writeDescriptor(conf, BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE); take();
        log("gatt notifications " + (notes[0] >= 2));
        g.disconnect(); take();
        log("gatt reconnect " + reconnect(g)); take(); g.discoverServices(); take();
        try_("restricted", () -> g.readCharacteristic(g.getService(u(0xfffd)).getCharacteristics().get(0)));
        g.close();
    }
    /** BluetoothGatt marks the link idle on the binder thread only after the disconnect callback returned; connect() refuses
     *  until then (false, nothing sent). Try again for a moment, as an app on a device has to; the refusals are logged. */
    static String reconnect(BluetoothGatt g) throws InterruptedException {
        int refused = 0;
        while (!g.connect()) { if (++refused == 100) return "refused"; Thread.sleep(20); }
        return "after " + refused + " refusals";
    }
    void gattGone() throws Exception {
        ad.getRemoteDevice("C0:00:00:00:00:77").connectGatt(this, false, new BluetoothGattCallback() {
            @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) { put("gone " + status + " " + state); }
        }, BluetoothDevice.TRANSPORT_LE);
        log("gatt " + q.poll(40, TimeUnit.SECONDS));
    }
    void spp(UUID uuid) {
        try (BluetoothSocket s = ad.getRemoteDevice(CLASSIC).createRfcommSocketToServiceRecord(uuid)) {
            s.connect();
            s.getOutputStream().write("hallo".getBytes());
            byte[] b = new byte[5];
            for (int n = 0; n < 5; ) n += s.getInputStream().read(b, n, 5 - n);
            log("spp " + new String(b) + " connected " + s.isConnected() + " to " + s.getRemoteDevice().getAddress());
            s.getOutputStream().write("bye".getBytes());   // the peer closes
            int n = 0; try { while (s.getInputStream().read(b) >= 0) n++; log("spp eof"); } catch (IOException e) { log("spp end " + e.getMessage()); }
        } catch (IOException e) { log("spp IOException " + e.getMessage()); }
    }
    void srv() throws IOException {
        BluetoothServerSocket s = ad.listenUsingInsecureRfcommWithServiceRecord("AHL", OWN);
        log("srv listening");
        for (int i = 0; i < 2; i++) try (BluetoothSocket c = s.accept(15000)) {
            byte[] b = new byte[64];
            int n = c.getInputStream().read(b);
            log("srv " + c.getRemoteDevice().getAddress() + " " + new String(b, 0, n));
            c.getOutputStream().write(("antwort" + i).getBytes());
        }
        s.close();
        log("srv closed");
    }
    static AdvertiseCallback ac;
    void adv() {
        ac = new AdvertiseCallback() {
            @Override public void onStartSuccess(AdvertiseSettings s) { log("adv started"); }
            @Override public void onStartFailure(int e) { log("adv failed " + e); }
        };
        ad.getBluetoothLeAdvertiser().startAdvertising(new AdvertiseSettings.Builder().setConnectable(true).build(),
                new AdvertiseData.Builder().addServiceUuid(new ParcelUuid(HEART)).addManufacturerData(0x1234, new byte[] {7, 8}).build(), new AdvertiseData.Builder().setIncludeDeviceName(true).build(), ac);
    }
    static BluetoothGattServer gs;
    void server() {
        BluetoothGattCharacteristic c = new BluetoothGattCharacteristic(OWN_CHAR, BluetoothGattCharacteristic.PROPERTY_READ | BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ | BluetoothGattCharacteristic.PERMISSION_WRITE);
        c.addDescriptor(new BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));
        c.addDescriptor(new BluetoothGattDescriptor(u(0x2901), BluetoothGattDescriptor.PERMISSION_READ));
        BluetoothGattService s = new BluetoothGattService(OWN, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        s.addCharacteristic(c);
        gs = bm.openGattServer(this, new BluetoothGattServerCallback() {
            @Override public void onServiceAdded(int status, BluetoothGattService s) { log("server added " + status + " " + s.getUuid().equals(OWN)); }
            @Override public void onConnectionStateChange(BluetoothDevice d, int status, int state) { log("server state " + d.getAddress() + " " + state); }
            @Override public void onCharacteristicReadRequest(BluetoothDevice d, int id, int off, BluetoothGattCharacteristic x) { log("server read " + d.getAddress() + " " + x.getUuid().equals(OWN_CHAR) + " offset " + off); gs.sendResponse(d, id, off == 99 ? BluetoothGatt.GATT_INVALID_OFFSET : 0, off, "wert".getBytes()); }
            @Override public void onCharacteristicWriteRequest(BluetoothDevice d, int id, BluetoothGattCharacteristic x, boolean prep, boolean rsp, int off, byte[] v) { log("server write " + new String(v) + " response " + rsp); if (rsp) gs.sendResponse(d, id, 0, 0, null); }
            @Override public void onDescriptorReadRequest(BluetoothDevice d, int id, int off, BluetoothGattDescriptor x) { log("server descriptor read " + x.getUuid()); gs.sendResponse(d, id, 0, 0, "text".getBytes()); }
            @Override public void onDescriptorWriteRequest(BluetoothDevice d, int id, BluetoothGattDescriptor x, boolean prep, boolean rsp, int off, byte[] v) {
                log("server config " + x.getUuid().equals(CCCD) + " " + Arrays.toString(v));
                gs.sendResponse(d, id, 0, 0, null);
                if (v[0] != 0) log("server notify " + gs.notifyCharacteristicChanged(d, c, false, new byte[] {42}));
            }
            @Override public void onNotificationSent(BluetoothDevice d, int status) { log("server sent " + status); }
        });
        log("server " + (gs != null) + " " + (gs != null && gs.addService(s)));
    }
}
