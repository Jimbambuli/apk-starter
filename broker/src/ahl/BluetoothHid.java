package ahl;

import android.bluetooth.*;
import android.content.AttributionSource;
import android.content.Intent;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.IOException;
import java.util.*;

/**
 * HidDeviceService (the app is a keyboard, mouse ... for a host) on BlueZ's profile API: two org.bluez.Profile1 servers,
 * the HID service with the app's SDP record on the control channel (L2CAP PSM 17) and one for the interrupt channel (PSM 19,
 * a record of its own: BlueZ gives every external profile one). A host connects both; the HIDP messages are read and written
 * here as bta_hd does. BlueZ's input plugin (the host side) holds both PSMs while it runs: then registering fails, as when
 * the stack has no HID device profile. Connecting from this side needs the host's SDP record of a device, which a host has not:
 * the host connects.
 */
final class BluetoothHid extends IBluetoothHidDevice.Stub implements Bluetooth.Part {
    static final String HID = BluetoothProfiles.uuid(0x1124), INTERRUPT = "a9a2a5b8-6c8e-4c3d-9b51-3f3a1e1d0013";
    static final int CONTROL_PSM = 17, INTERRUPT_PSM = 19;
    // HIDP message types and parameters (HID profile 1.1, 3.1)
    static final int HANDSHAKE = 0x00, CONTROL = 0x10, GET_REPORT = 0x40, SET_REPORT = 0x50, GET_PROTOCOL = 0x60, SET_PROTOCOL = 0x70, DATA = 0xa0;
    static final int UNPLUG = 0x05, SUCCESS = 0x00, INPUT = 0x01;
    final Bluetooth bt;
    private App app;   // the one registered app (HidDeviceService: one at a time)
    BluetoothHid(Bluetooth bt) { this.bt = bt; }
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    private final class App implements IBinder.DeathRecipient {
        final BluetoothHidDeviceAppSdpSettings sdp; final IBluetoothHidDeviceCallback cb; final int uid;
        final String control = "/io/github/jimbambuli/ahl/hid/control", interrupt = "/io/github/jimbambuli/ahl/hid/interrupt";
        final List<Runnable> unexport = new ArrayList<>();
        String address; ParcelFileDescriptor ctrl, intr; boolean reportIds; int protocol = 1;   // report protocol
        App(BluetoothHidDeviceAppSdpSettings sdp, IBluetoothHidDeviceCallback cb, int uid) {
            this.sdp = sdp; this.cb = cb; this.uid = uid;
            byte[] d = sdp.getDescriptors();
            for (int i = 0; d != null && i < d.length; i += 1 + size(d[i])) if ((d[i] & 0xfc) == 0x84) reportIds = true;   // a Report ID item
        }
        public void binderDied() { Bluez.post(() -> { if (app == this) unregister(); }); }
    }
    /** the data size of a short item of a report descriptor */
    private static int size(byte prefix) { int s = prefix & 3; return s == 3 ? 4 : s; }

    // ---- SDP record (HID profile 1.1, 5.3) of the app's settings
    private static String record(BluetoothHidDeviceAppSdpSettings s) {
        StringBuilder hex = new StringBuilder();
        for (byte b : s.getDescriptors()) hex.append(String.format("%02x", b));
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" ?><record>"
                + "<attribute id=\"0x0001\"><sequence><uuid value=\"0x1124\"/></sequence></attribute>"
                + "<attribute id=\"0x0004\"><sequence><sequence><uuid value=\"0x0100\"/><uint16 value=\"0x0011\"/></sequence><sequence><uuid value=\"0x0011\"/></sequence></sequence></attribute>"
                + "<attribute id=\"0x0005\"><sequence><uuid value=\"0x1002\"/></sequence></attribute>"
                + "<attribute id=\"0x0006\"><sequence><uint16 value=\"0x656e\"/><uint16 value=\"0x006a\"/><uint16 value=\"0x0100\"/></sequence></attribute>"
                + "<attribute id=\"0x0009\"><sequence><sequence><uuid value=\"0x1124\"/><uint16 value=\"0x0101\"/></sequence></sequence></attribute>"
                + "<attribute id=\"0x000d\"><sequence><sequence><sequence><uuid value=\"0x0100\"/><uint16 value=\"0x0013\"/></sequence><sequence><uuid value=\"0x0011\"/></sequence></sequence></sequence></attribute>"
                + "<attribute id=\"0x0100\"><text value=\"" + xml(s.getName()) + "\"/></attribute>"
                + "<attribute id=\"0x0101\"><text value=\"" + xml(s.getDescription()) + "\"/></attribute>"
                + "<attribute id=\"0x0102\"><text value=\"" + xml(s.getProvider()) + "\"/></attribute>"
                + "<attribute id=\"0x0201\"><uint16 value=\"0x0111\"/></attribute>"
                + "<attribute id=\"0x0202\"><uint8 value=\"0x" + String.format("%02x", s.getSubclass() & 0xff) + "\"/></attribute>"
                + "<attribute id=\"0x0203\"><uint8 value=\"0x00\"/></attribute>"
                + "<attribute id=\"0x0204\"><boolean value=\"true\"/></attribute>"
                + "<attribute id=\"0x0205\"><boolean value=\"true\"/></attribute>"
                + "<attribute id=\"0x0206\"><sequence><sequence><uint8 value=\"0x22\"/><text encoding=\"hex\" value=\"" + hex + "\"/></sequence></sequence></attribute>"
                + "<attribute id=\"0x0207\"><sequence><sequence><uint16 value=\"0x0409\"/><uint16 value=\"0x0100\"/></sequence></sequence></attribute>"
                + "<attribute id=\"0x020b\"><uint16 value=\"0x0100\"/></attribute>"
                + "<attribute id=\"0x020e\"><boolean value=\"false\"/></attribute>"
                + "</record>";
    }
    private static String xml(String s) { return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;"); }

    private void export(App a, String path, String uuid, int psm, String record) throws Dbus.Error {
        Map<String, Object> o = new HashMap<>();
        o.put("Role", "server"); o.put("PSM", new Dbus.Var("q", psm));
        o.put("RequireAuthentication", true); o.put("RequireAuthorization", false); o.put("AutoConnect", false);
        if (record != null) o.put("ServiceRecord", record);
        Runnable u = bt.bz.export(b -> b.export(path, BluetoothSockets.XML, (p, i, m, x) -> call(a, psm, m, x)));
        try { bt.bz.call("/org/bluez", Bluez.PROFILES, "RegisterProfile", "osa{sv}", path, uuid, o); }
        catch (Dbus.Error e) { u.run(); throw e; }
        a.unexport.add(() -> bt.bz.async("/org/bluez", Bluez.PROFILES, "UnregisterProfile", "o", new Object[] {path}, (r, e) -> u.run()));
    }
    /** Profile1 of a channel: NewConnection hands the connected L2CAP socket over */
    private Object[] call(App a, int psm, String m, Object[] x) {
        if (m.equals("NewConnection") && (Integer) x[1] >= 0) {
            ParcelFileDescriptor fd = ParcelFileDescriptor.adoptFd((Integer) x[1]);
            String from = bt.bz.address((String) x[0]);
            Bluez.post(() -> connected(a, from, psm, fd));
        }
        if (m.equals("RequestDisconnection")) Bluez.post(() -> { if (a == app) disconnected(a); });
        return new Object[] {""};
    }
    private void connected(App a, String from, int psm, ParcelFileDescriptor fd) {
        if (a != app || from == null || a.address != null && !a.address.equals(from)) { close(fd); return; }
        boolean first = a.address == null;
        a.address = from;
        if (psm == CONTROL_PSM) { close(a.ctrl); a.ctrl = fd; } else { close(a.intr); a.intr = fd; }
        if (first) state(a, BluetoothProfile.STATE_CONNECTING);
        read(a, fd, psm == CONTROL_PSM);
        if (a.ctrl != null && a.intr != null) state(a, BluetoothProfile.STATE_CONNECTED);
    }
    private void disconnected(App a) {
        if (a.address == null) return;
        shut(a.ctrl); shut(a.intr);
        close(a.ctrl); close(a.intr);
        a.ctrl = a.intr = null;
        state(a, BluetoothProfile.STATE_DISCONNECTED);
        a.address = null;
    }
    private int last = BluetoothProfile.STATE_DISCONNECTED;
    private void state(App a, int now) {
        if (now == last) return;
        int old = last; last = now;
        BluetoothDevice d = bt.device(a.address);
        callback(() -> a.cb.onConnectionStateChanged(d, now));
        Bluetooth.send(new Intent(ACTION).putExtra(BluetoothDevice.EXTRA_DEVICE, d).putExtra(BluetoothProfile.EXTRA_STATE, now)
                .putExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, old).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT | Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND), Bluetooth.CONNECT);
    }
    static final String ACTION = android.bluetooth.BluetoothHidDevice.ACTION_CONNECTION_STATE_CHANGED;

    /** Reads the HIDP messages of a channel until it ends (then the connection ends) */
    private void read(App a, ParcelFileDescriptor fd, boolean control) {
        BluetoothSockets.thread(control ? "bt-hid-control" : "bt-hid-interrupt", () -> {
            byte[] b = new byte[1024];
            try {
                for (int n; (n = Os.read(fd.getFileDescriptor(), b, 0, b.length)) > 0; ) {
                    byte[] m = Arrays.copyOf(b, n);
                    Bluez.post(() -> message(a, m, control));
                }
            } catch (ErrnoException | IOException e) { }
            Bluez.post(() -> { if (a == app && (control ? a.ctrl : a.intr) == fd) disconnected(a); });
        });
    }
    /** bta_hd: the host's requests go to the app; SET_PROTOCOL is answered here */
    private void message(App a, byte[] m, boolean control) {
        if (a != app || a.address == null) return;
        BluetoothDevice d = bt.device(a.address);
        int type = m[0] & 0xf0, param = m[0] & 0x0f;
        if (type == DATA && !control) {   // output report on the interrupt channel
            byte id = a.reportIds && m.length > 1 ? m[1] : 0;
            callback(() -> a.cb.onInterruptData(d, id, Arrays.copyOfRange(m, a.reportIds ? 2 : 1, m.length)));
        } else if (type == GET_REPORT) {
            int i = 1; byte id = 0; int size = 0;
            if (a.reportIds && m.length > i) id = m[i++];
            if ((param & 0x08) != 0 && m.length >= i + 2) size = (m[i] & 0xff) | (m[i + 1] & 0xff) << 8;
            byte reportId = id; int bufferSize = size;
            callback(() -> a.cb.onGetReport(d, (byte) (param & 3), reportId, bufferSize));
        } else if (type == SET_REPORT) {
            byte id = a.reportIds && m.length > 1 ? m[1] : 0;
            callback(() -> a.cb.onSetReport(d, (byte) (param & 3), id, Arrays.copyOfRange(m, a.reportIds ? 2 : 1, m.length)));
        } else if (type == SET_PROTOCOL) {
            a.protocol = param & 1;
            byte protocol = (byte) a.protocol;
            callback(() -> a.cb.onSetProtocol(d, protocol));
            write(a.ctrl, new byte[] {(byte) (HANDSHAKE | SUCCESS)});
        } else if (type == GET_PROTOCOL) {
            write(a.ctrl, new byte[] {(byte) DATA, (byte) a.protocol});
        } else if (type == CONTROL && param == UNPLUG) {
            callback(() -> a.cb.onVirtualCableUnplug(d));
            disconnected(a);
        }
    }
    /** The app's callbacks, in order, on a thread of their own, as HidDeviceService calls them from its handler: a callback may
     *  call the service again (sendReport, replyReport), whose work runs on BlueZ's thread, which must not wait for the app */
    private final java.util.concurrent.Executor callbacks = java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "bt-hid-callbacks"));
    private interface Callback { void call() throws RemoteException; }
    private void callback(Callback c) { callbacks.execute(() -> { try { c.call(); } catch (RemoteException e) { } }); }
    private static boolean write(ParcelFileDescriptor fd, byte[] m) {
        if (fd == null) return false;
        try { return Os.write(fd.getFileDescriptor(), m, 0, m.length) == m.length; } catch (ErrnoException | IOException e) { return false; }
    }
    private static void shut(ParcelFileDescriptor f) { if (f != null) try { Os.shutdown(f.getFileDescriptor(), OsConstants.SHUT_RDWR); } catch (ErrnoException e) { } }
    private static void close(ParcelFileDescriptor f) { if (f != null) try { f.close(); } catch (IOException e) { } }

    private void unregister() {
        App a = app;
        if (a == null) return;
        disconnected(a);
        app = null;
        for (Runnable u : a.unexport) u.run();
        a.cb.asBinder().unlinkToDeath(a, 0);
        callback(() -> a.cb.onAppStatusChanged(null, false));
    }
    private <T> T on(java.util.concurrent.Callable<T> c) {
        Object[] r = new Object[1];
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        Bluez.post(() -> { try { r[0] = c.call(); } catch (Exception e) { D.log("broker: bluetooth: hid device: " + e); } finally { done.countDown(); } });
        try { done.await(); } catch (InterruptedException e) { }
        @SuppressWarnings("unchecked") T t = (T) r[0];
        return t;
    }
    private boolean mine(AttributionSource s, String what) {
        return bt.connect(s, what) && on(() -> app != null && app.uid == s.getUid()) == Boolean.TRUE;
    }
    private App ours(BluetoothDevice d) { App a = app; return a != null && a.address != null && a.address.equals(d.getAddress()) ? a : null; }

    // ---- IBluetoothHidDevice
    public boolean registerApp(BluetoothHidDeviceAppSdpSettings sdp, BluetoothHidDeviceAppQosSettings in, BluetoothHidDeviceAppQosSettings out,
            IBluetoothHidDeviceCallback cb, AttributionSource s) {
        if (!bt.connect(s, "registerApp") || !bt.on()) return false;
        App a = new App(sdp, cb, s.getUid());
        long id = android.os.Binder.clearCallingIdentity();
        try {
            return on(() -> {
                if (app != null) return false;
                try {
                    export(a, a.control, HID, CONTROL_PSM, record(sdp));
                    export(a, a.interrupt, INTERRUPT, INTERRUPT_PSM, null);
                } catch (Dbus.Error e) {
                    D.log("broker: bluetooth: hid device: " + e.getMessage());
                    for (Runnable u : a.unexport) u.run();
                    return false;
                }
                cb.asBinder().linkToDeath(a, 0);
                app = a;
                callback(() -> cb.onAppStatusChanged(null, true));
                return true;
            }) == Boolean.TRUE;
        } finally { android.os.Binder.restoreCallingIdentity(id); }
    }
    public boolean unregisterApp(AttributionSource s) {
        if (!mine(s, "unregisterApp")) return false;
        long id = android.os.Binder.clearCallingIdentity();
        try { return on(() -> { unregister(); return true; }) == Boolean.TRUE; }
        finally { android.os.Binder.restoreCallingIdentity(id); }
    }
    /** bta_hd_send_report: the input report on the interrupt channel, with its id when there is one */
    public boolean sendReport(BluetoothDevice d, int reportId, byte[] data, AttributionSource s) {
        if (!mine(s, "sendReport")) return false;
        return on(() -> { App a = ours(d); return a != null && write(a.intr, report(DATA | INPUT, reportId, data)); }) == Boolean.TRUE;
    }
    public boolean replyReport(BluetoothDevice d, byte type, byte reportId, byte[] data, AttributionSource s) {
        if (!mine(s, "replyReport")) return false;
        return on(() -> { App a = ours(d); return a != null && write(a.ctrl, report(DATA | (type & 3), reportId, data)); }) == Boolean.TRUE;
    }
    private static byte[] report(int header, int id, byte[] data) {
        byte[] m = new byte[(id != 0 ? 2 : 1) + data.length];
        m[0] = (byte) header;
        if (id != 0) m[1] = (byte) id;
        System.arraycopy(data, 0, m, id != 0 ? 2 : 1, data.length);
        return m;
    }
    public boolean reportError(BluetoothDevice d, byte error, AttributionSource s) {
        if (!mine(s, "reportError")) return false;
        return on(() -> { App a = ours(d); return a != null && write(a.ctrl, new byte[] {(byte) (HANDSHAKE | (error & 0x0f))}); }) == Boolean.TRUE;
    }
    public boolean unplug(BluetoothDevice d, AttributionSource s) {
        if (!mine(s, "unplug")) return false;
        return on(() -> {
            App a = ours(d);
            if (a == null) return false;
            write(a.ctrl, new byte[] {(byte) (CONTROL | UNPLUG)});
            disconnected(a);
            return true;
        }) == Boolean.TRUE;
    }
    /** The host connects (see the class) */
    public boolean connect(BluetoothDevice d, AttributionSource s) { mine(s, "connect"); return false; }
    public boolean disconnect(BluetoothDevice d, AttributionSource s) {
        if (!mine(s, "disconnect")) return false;
        return on(() -> { App a = ours(d); if (a != null) disconnected(a); return a != null; }) == Boolean.TRUE;
    }
    public List<BluetoothDevice> getConnectedDevices(AttributionSource s) { return bt.states(BluetoothProfile.HID_DEVICE, s, BluetoothProfile.STATE_CONNECTED); }
    public List<BluetoothDevice> getDevicesMatchingConnectionStates(int[] x, AttributionSource s) { return bt.states(BluetoothProfile.HID_DEVICE, s, x); }
    public int getConnectionState(BluetoothDevice d, AttributionSource s) { return bt.profileState(BluetoothProfile.HID_DEVICE, d, s); }
    public String getUserAppName(AttributionSource s) {
        if (!bt.connect(s, "getUserAppName")) return "";
        App a = app;
        Pm.Pkg k = a == null ? null : Broker.pm.forUid(a.uid);
        return k == null ? "" : k.name;
    }
    public boolean setConnectionPolicy(BluetoothDevice d, int policy, AttributionSource s) { return bt.privileged(s, "setConnectionPolicy"); }

    /** connected to the device now (Bluetooth.profile) */
    boolean connected(String address) { App a = app; return a != null && address.equals(a.address) && last == BluetoothProfile.STATE_CONNECTED; }

    // ---- Bluetooth.Part
    public void died(int pid) {}   // the callback's death
    public boolean keeps(int uid) { App a = app; return a != null && a.uid == uid; }
    public void off() { if (app != null) unregister(); }
    public void reset(boolean present) { off(); }
    public void added(String path, String itf, Map<String, Object> p) {}
    public void removed(String path, String itf, Map<String, Object> last) {}
    public void changed(String path, String itf, Map<String, Object> c) {}
}
