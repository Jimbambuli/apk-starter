package ahl;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.IBluetoothSocketManager;
import android.content.AttributionSource;
import android.os.ParcelFileDescriptor;
import android.os.ParcelUuid;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructCmsghdr;
import android.system.StructMsghdr;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * RFCOMM sockets (BluetoothSocketManagerBinder, btif_sock_rfc) by service UUID: an org.bluez.Profile1 for each client and
 * server socket. BlueZ publishes the SDP record and listens, or looks the channel up and connects, and hands the connected
 * socket over. The app has one end of a socket pair that speaks the stack's protocol (channel, then a signal for each
 * connection); the data is copied here, and a closed end closes the other. No L2CAP and no fixed channels: BlueZ has no D-Bus
 * call for them.
 */
final class BluetoothSockets extends IBluetoothSocketManager.Stub implements Bluetooth.Part {
    static final String ITF = "org.bluez.Profile1", XML = "<node><interface name='" + ITF + "'><method name='Release'/><method name='NewConnection'><arg type='o' direction='in'/>"
            + "<arg type='h' direction='in'/><arg type='a{sv}' direction='in'/></method><method name='RequestDisconnection'><arg type='o' direction='in'/></method></interface></node>";
    static final int SIGNAL = 44 /* sock_connect_signal_t */, SEC_FLAG_AUTH = 2 /* BluetoothSocket */, SCM_RIGHTS = 1;
    final Bluetooth bt;
    private final List<Profile> profiles = new CopyOnWriteArrayList<>();
    private final java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
    BluetoothSockets(Bluetooth bt) { this.bt = bt; }

    public void died(int pid) {}   // its ends are closed
    public void off() { for (Profile p : profiles) p.link.shut(); }
    public void reset(boolean present) { off(); }
    public void added(String path, String itf, Map<String, Object> p) {}
    public void removed(String path, String itf, Map<String, Object> last) {}
    public void changed(String path, String itf, Map<String, Object> c) {}

    static void thread(String name, Runnable r) { Thread t = new Thread(r, name); t.setDaemon(true); t.start(); }
    /** The app's side and, once there is one, the device's. Each direction has a thread; the last one closes. */
    private static final class Link {
        final ParcelFileDescriptor app; private ParcelFileDescriptor device; private int users; private boolean ended;
        Link(ParcelFileDescriptor app) { this.app = app; }
        synchronized boolean connect(ParcelFileDescriptor d) { if (ended || device != null) return false; device = d; return true; }
        synchronized void shut() { if (users > 0) { shut(app); shut(device); } }
        private static void shut(ParcelFileDescriptor f) { if (f != null) try { Os.shutdown(f.getFileDescriptor(), OsConstants.SHUT_RDWR); } catch (ErrnoException e) { } }
        /** Copies until an end is closed (out: from the app), then r. */
        void copy(boolean out, Runnable r) {
            synchronized (this) { users++; }
            thread(out ? "bt-rfcomm-out" : "bt-rfcomm-in", () -> {
                byte[] b = new byte[4096];
                try {
                    for (int n; (n = Os.read((out ? app : device).getFileDescriptor(), b, 0, b.length)) > 0; ) {
                        ParcelFileDescriptor to;
                        synchronized (this) { to = out ? device : app; }
                        if (to == null) continue;   // not connected yet
                        for (int i = 0; i < n; ) i += Os.write(to.getFileDescriptor(), b, i, n - i);
                    }
                } catch (ErrnoException | IOException e) { }
                synchronized (this) {
                    shut();
                    ended = true;
                    if (--users == 0) { close(app); close(device); }
                }
                if (r != null) r.run();
            });
        }
        private static void close(ParcelFileDescriptor f) { if (f != null) try { f.close(); } catch (IOException e) { } }
    }
    private static byte[] signal(String address) {
        ByteBuffer b = ByteBuffer.allocate(SIGNAL).order(ByteOrder.nativeOrder());
        b.putShort((short) SIGNAL);
        for (String x : address.split(":")) b.put((byte) Integer.parseInt(x, 16));
        b.putInt(1).putInt(0).putShort((short) 990).putShort((short) 990);   // channel, status, packet sizes (BTA_JV_DEF_RFC_MTU)
        return b.array();
    }
    /** With a descriptor. */
    private static void send(ParcelFileDescriptor to, byte[] d, ParcelFileDescriptor fd) throws ErrnoException, IOException {
        StructCmsghdr[] c = fd == null ? null : new StructCmsghdr[] {new StructCmsghdr(OsConstants.SOL_SOCKET, SCM_RIGHTS,
                ByteBuffer.allocate(4).order(ByteOrder.nativeOrder()).putInt(fd.getFd()).array())};
        Os.sendmsg(to.getFileDescriptor(), new StructMsghdr(null, new ByteBuffer[] {ByteBuffer.wrap(d)}, c, 0), 0);
    }

    private final class Profile {
        final String path = "/io/github/jimbambuli/ahl/profile" + next.incrementAndGet(), uuid, address;   // address: a client's device
        final Link link;
        private Runnable unexport;
        Profile(ParcelUuid uuid, String address, ParcelFileDescriptor ours) { this.uuid = uuid.toString(); this.address = address; link = new Link(ours); }
        void register(String name, boolean secure) throws Dbus.Error {
            Map<String, Object> o = new HashMap<>();
            o.put("Role", address == null ? "server" : "client");
            o.put("RequireAuthentication", secure); o.put("RequireAuthorization", false); o.put("AutoConnect", false);
            if (address == null) o.put("Channel", new Dbus.Var("q", 0));   // any
            if (name != null) o.put("Name", name);
            unexport = bt.bz.export(b -> b.export(path, XML, (p, i, m, a) -> call(m, a)));
            try { bt.bz.call("/org/bluez", Bluez.PROFILES, "RegisterProfile", "osa{sv}", path, uuid, o); }
            catch (Dbus.Error e) { unexport.run(); throw e; }
            profiles.add(this);
            link.copy(true, this::closed);
        }
        private void closed() {
            profiles.remove(this);
            if (bt.bz.running()) bt.bz.async("/org/bluez", Bluez.PROFILES, "UnregisterProfile", "o", new Object[] {path}, (r, e) -> unexport.run());
        }
        private Object[] call(String m, Object[] a) {
            if (m.equals("Release")) link.shut();
            if (!m.equals("NewConnection") || (Integer) a[1] < 0) return new Object[] {""};
            ParcelFileDescriptor d = ParcelFileDescriptor.adoptFd((Integer) a[1]);
            String from = bt.bz.address((String) a[0]);
            try {
                if (from == null) throw new IOException("not a device of the adapter");
                D.log("broker: bluetooth: rfcomm " + uuid + (address == null ? " accepted" : " connected"));
                if (address == null) accept(from, d);
                else {   // BlueZ picks one of the clients with this service
                    Profile p = this;
                    if (!from.equals(address) || link.device != null) for (Profile x : profiles) if (x.uuid.equals(uuid) && from.equals(x.address) && x.link.device == null) p = x;
                    if (!from.equals(p.address) || !p.link.connect(d)) throw new IOException("not asked for");
                    send(p.link.app, signal(from), null);
                    p.link.copy(false, null);
                }
            } catch (ErrnoException | IOException e) { D.log("broker: bluetooth: rfcomm: " + e); Link.close(d); }
            return new Object[] {""};
        }
        private void accept(String from, ParcelFileDescriptor d) throws ErrnoException, IOException {
            ParcelFileDescriptor[] p = ParcelFileDescriptor.createSocketPair();
            Link l = new Link(p[0]);
            l.connect(d);
            try { send(link.app, signal(from), p[1]); }
            catch (ErrnoException | IOException e) { p[0].close(); throw e; }
            finally { p[1].close(); }
            l.copy(true, null);
            l.copy(false, null);
        }
    }

    /** The app's end; null: not possible here (the app sees an IOException). */
    private ParcelFileDescriptor socket(BluetoothDevice d, int type, String name, ParcelUuid uuid, int flag) {
        if (type != BluetoothSocket.TYPE_RFCOMM || uuid == null || !bt.on() || d != null && !bt.bz.has(bt.bz.device(d.getAddress()), Bluez.DEVICE)) return null;
        long id = android.os.Binder.clearCallingIdentity();
        try {
            ParcelFileDescriptor[] p = ParcelFileDescriptor.createSocketPair();
            Profile f = new Profile(uuid, d == null ? null : d.getAddress(), p[0]);
            try {
                send(p[0], ByteBuffer.allocate(4).order(ByteOrder.nativeOrder()).putInt(1).array(), null);   // the channel: BlueZ does not say which
                f.register(name, (flag & SEC_FLAG_AUTH) != 0);
            } catch (Dbus.Error | ErrnoException | IOException e) { p[0].close(); p[1].close(); throw e; }
            if (d != null) bt.bz.async(bt.bz.device(d.getAddress()), Bluez.DEVICE, "ConnectProfile", "s", new Object[] {f.uuid}, (r, e) -> {
                if (e != null) { D.log("broker: bluetooth: ConnectProfile: " + e.getMessage()); f.link.shut(); }
            });
            return p[1];
        } catch (Dbus.Error | ErrnoException | IOException e) { D.log("broker: bluetooth: rfcomm: " + e.getMessage()); return null; }
        finally { android.os.Binder.restoreCallingIdentity(id); }
    }
    private boolean may(AttributionSource s, String what) { return bt.allowed(Bluetooth.CONNECT, s, "BluetoothSocketManagerBinder." + what + "()"); }
    public ParcelFileDescriptor connectSocket(BluetoothDevice d, int type, ParcelUuid uuid, int port, int flag, AttributionSource s) {
        Broker.who("bluetooth.connectSocket");
        return may(s, "connectSocket") ? socket(d, type, null, uuid, flag) : null;
    }
    public ParcelFileDescriptor createSocketChannel(int type, String name, ParcelUuid uuid, int port, int flag, AttributionSource s) {
        Broker.who("bluetooth.createSocketChannel");
        return may(s, "createSocketChannel") ? socket(null, type, name, uuid, flag) : null;
    }
    public ParcelFileDescriptor connectSocketWithOffload(BluetoothDevice d, int type, ParcelUuid uuid, int port, int flag, int path, String name, long hub, long endpoint, int max, AttributionSource s) { may(s, "connectSocketWithOffload"); return null; }
    public ParcelFileDescriptor createSocketChannelWithOffload(int type, String service, ParcelUuid uuid, int port, int flag, int path, String name, long hub, long endpoint, int max, AttributionSource s) { may(s, "createSocketChannelWithOffload"); return null; }
    public void requestMaximumTxDataLength(BluetoothDevice d, AttributionSource s) { may(s, "requestMaximumTxDataLength"); }
    public int getL2capLocalChannelId(ParcelUuid u, AttributionSource s) { may(s, "getL2capLocalChannelId"); Bluetooth.enforcePrivileged(); return -1; }
    public int getL2capRemoteChannelId(ParcelUuid u, AttributionSource s) { may(s, "getL2capRemoteChannelId"); Bluetooth.enforcePrivileged(); return -1; }
}
