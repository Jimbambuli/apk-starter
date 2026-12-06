package ahl;

import android.bluetooth.IBluetoothAdvertise;
import android.bluetooth.IBluetoothGattServerCallback;
import android.bluetooth.le.*;
import android.content.AttributionSource;
import android.os.Binder;
import android.os.ParcelUuid;
import android.os.RemoteException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * LE advertising (AdvertiseManager) as org.bluez.LEAdvertisement1 objects: advertisement and scan response are one object, a
 * change registers it again. BlueZ chooses the address; periodic advertising is not in its D-Bus API (FEATURE_UNSUPPORTED).
 */
final class BluetoothAdvertiser extends IBluetoothAdvertise.Stub implements Bluetooth.Part {
    static final String ITF = "org.bluez.LEAdvertisement1", XML;
    static {   // GDBus answers for properties that are not declared
        StringBuilder b = new StringBuilder("<node><interface name='" + ITF + "'><method name='Release'/>");
        for (String p : new String[] {"Type s", "ServiceUUIDs as", "SolicitUUIDs as", "Includes as", "ManufacturerData a{qv}", "ServiceData a{sv}", "Discoverable b", "Timeout q", "SecondaryChannel s", "MinInterval u", "MaxInterval u", "TxPower n"})
            b.append("<property access='read' name='").append(p.split(" ")[0]).append("' type='").append(p.split(" ")[1]).append("'/>");
        XML = b.append("</interface></node>").toString();
    }
    private static final class Adv {
        final IAdvertisingSetCallback cb; final Bluetooth.Owner o; int id;
        AdvertisingSetParameters params; AdvertiseData data, response; int seconds;
        String path; Runnable unexport; boolean registered;
        Adv(IAdvertisingSetCallback cb, Bluetooth.Owner o) { this.cb = cb; this.o = o; }
    }
    private interface Done { void done(int status) throws RemoteException; }
    final Bluetooth bt;
    private final Map<Integer, Adv> sets = new ConcurrentHashMap<>();
    private int next;   // on the module's thread
    BluetoothAdvertiser(Bluetooth bt) { this.bt = bt; }
    private boolean may(AttributionSource s, String what) { return bt.allowed(Bluetooth.ADVERTISE, s, "AdvertiseManager " + what + "()"); }
    private static void tell(Done d, int status) { try { d.done(status); } catch (RemoteException e) { } }

    // ---- LEAdvertisingManager1
    private Object manager(String prop) { return bt.bz.get(bt.bz.adapter(), Bluez.ADVERTISING, prop); }
    int instances() { return Bluetooth.num(manager("SupportedInstances"), 0) + Bluetooth.num(manager("ActiveInstances"), 0); }
    boolean channel(String c) { return manager("SupportedSecondaryChannels") instanceof List && ((List<?>) manager("SupportedSecondaryChannels")).contains(c); }
    int maxLength() { Object c = manager("SupportedCapabilities"); return c instanceof Map ? Bluetooth.num(((Map<?, ?>) c).get("MaxAdvLen"), 31) : 31; }

    public void died(int pid) { for (Adv a : sets.values()) if (a.o.pid == pid) { sets.remove(a.id); unregister(a, null); } }
    public void off() { for (Adv a : sets.values()) { sets.remove(a.id); unregister(a, null); } }
    public void added(String path, String itf, Map<String, Object> p) {}
    public void removed(String path, String itf, Map<String, Object> last) {}
    public void changed(String path, String itf, Map<String, Object> c) {}
    public void reset(boolean present) {}

    // ---- the object
    private static List<String> strings(List<ParcelUuid> l) { List<String> r = new ArrayList<>(); for (ParcelUuid u : l) r.add(u.toString()); return r; }
    private static Map<String, Object> props(Adv a) {
        AdvertisingSetParameters p = a.params;
        List<String> uuids = new ArrayList<>(), solicit = new ArrayList<>(), includes = new ArrayList<>();
        Map<Object, Object> manufacturer = new HashMap<>(), service = new HashMap<>();
        boolean name = false, tx = p.includeTxPower();
        for (AdvertiseData d : new AdvertiseData[] {a.data, a.response}) if (d != null) {
            uuids.addAll(strings(d.getServiceUuids())); solicit.addAll(strings(d.getServiceSolicitationUuids()));
            for (int i = 0; i < d.getManufacturerSpecificData().size(); i++) manufacturer.put(d.getManufacturerSpecificData().keyAt(i), bytes(d.getManufacturerSpecificData().valueAt(i)));
            d.getServiceData().forEach((u, v) -> service.put(u.toString(), bytes(v)));
            name |= d.getIncludeDeviceName(); tx |= d.getIncludeTxPowerLevel();
        }
        if (name) includes.add("local-name");
        if (tx) includes.add("tx-power");
        Map<String, Object> m = new HashMap<>();
        m.put("Type", p.isConnectable() ? "peripheral" : "broadcast");
        m.put("ServiceUUIDs", new Dbus.Var("as", uuids)); m.put("SolicitUUIDs", new Dbus.Var("as", solicit)); m.put("Includes", new Dbus.Var("as", includes));
        m.put("ManufacturerData", new Dbus.Var("a{qv}", manufacturer)); m.put("ServiceData", new Dbus.Var("a{sv}", service));
        if (p.isConnectable()) m.put("Discoverable", p.isDiscoverable());
        m.put("Timeout", new Dbus.Var("q", a.seconds));
        if (!p.isLegacy()) m.put("SecondaryChannel", p.getSecondaryPhy() == 2 ? "2M" : p.getSecondaryPhy() == 3 ? "Coded" : "1M");
        long ms = Math.max(20, Math.round(p.getInterval() * 0.625));   // 0.625 ms units
        m.put("MinInterval", new Dbus.Var("u", ms)); m.put("MaxInterval", new Dbus.Var("u", ms));
        m.put("TxPower", new Dbus.Var("n", p.getTxPowerLevel()));
        return m;
    }
    private static byte[] bytes(byte[] b) { return b == null ? new byte[0] : b; }
    private Object[] call(Adv a, String path, String itf, String m, Object[] args) throws Dbus.Error {
        if (m.equals("GetAll")) return new Object[] {"a{sv}", props(a)};
        if (m.equals("Get")) {
            Object v = props(a).get(args[1]);
            if (v == null) throw new Dbus.Error("org.freedesktop.DBus.Error.InvalidArgs", String.valueOf(args[1]));
            return new Object[] {"v", v};
        }
        if (m.equals("Release")) Bluez.post(() -> {   // the timeout ran out, or the adapter went off
            if (!a.registered || !path.equals(a.path)) return;
            a.registered = false;
            a.unexport.run();
            tell(x -> a.cb.onAdvertisingEnabled(a.id, false, x), AdvertisingSetCallback.ADVERTISE_SUCCESS);
        });
        return new Object[] {""};
    }
    /** src/advertising.c */
    private static int status(Dbus.Error e) {
        if (e == null) return AdvertisingSetCallback.ADVERTISE_SUCCESS;
        switch (Bluez.error(e)) {
            case "InvalidLength": return AdvertisingSetCallback.ADVERTISE_FAILED_DATA_TOO_LARGE;
            case "AlreadyExists": return AdvertisingSetCallback.ADVERTISE_FAILED_ALREADY_STARTED;
            case "NotSupported": return AdvertisingSetCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED;
            case "NotPermitted": return AdvertisingSetCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS;   // "Maximum advertisements reached"
            default: return AdvertisingSetCallback.ADVERTISE_FAILED_INTERNAL_ERROR;
        }
    }
    private void register(Adv a, Done done) {
        String ad = bt.bz.adapter(), path = "/io/github/jimbambuli/ahl/advertisement" + ++next;
        if (!bt.on() || !bt.bz.has(ad, Bluez.ADVERTISING)) { tell(done, AdvertisingSetCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED); return; }
        try { a.unexport = bt.bz.export(b -> b.export(path, XML, (p, i, m, args) -> call(a, p, i, m, args))); }
        catch (Dbus.Error e) { tell(done, status(e)); return; }
        a.path = path;
        bt.bz.async(ad, Bluez.ADVERTISING, "RegisterAdvertisement", "oa{sv}", new Object[] {path, new HashMap<>()}, (r, e) -> {
            a.registered = e == null;
            if (e != null) { D.log("broker: bluetooth: RegisterAdvertisement: " + e.getMessage()); a.unexport.run(); }
            else if (!sets.containsKey(a.id)) { unregister(a, null); return; }   // stopped meanwhile
            done.done(status(e));
        });
    }
    private void unregister(Adv a, Done done) {
        if (!a.registered) { if (done != null) tell(done, AdvertisingSetCallback.ADVERTISE_SUCCESS); return; }
        a.registered = false;
        Runnable un = a.unexport;
        bt.bz.async(bt.bz.adapter(), Bluez.ADVERTISING, "UnregisterAdvertisement", "o", new Object[] {a.path}, (r, e) -> { un.run(); if (done != null) done.done(AdvertisingSetCallback.ADVERTISE_SUCCESS); });
    }
    private static int seconds(int duration) { return duration <= 0 ? 0 : Math.max(1, (duration + 99) / 100); }   // 10 ms units

    // ---- IBluetoothAdvertise
    public void startAdvertisingSet(AdvertisingSetParameters p, AdvertiseData data, AdvertiseData response, PeriodicAdvertisingParameters pp, AdvertiseData pd, int duration, int maxEvents,
            IBluetoothGattServerCallback gatt, IAdvertisingSetCallback cb, AttributionSource s) {
        Broker.who("bluetooth.startAdvertisingSet");
        if (!may(s, "startAdvertisingSet")) return;
        if (p.getOwnAddressType() != AdvertisingSetParameters.ADDRESS_TYPE_DEFAULT || p.isDirected()) Bluetooth.enforcePrivileged();
        Adv a = new Adv(Objects.requireNonNull(cb), new Bluetooth.Owner(s.getPackageName()));
        a.params = p; a.data = data; a.response = response; a.seconds = seconds(duration);
        Bluez.post(() -> {
            if (pp != null || pd != null) { tell(x -> cb.onAdvertisingSetStarted(this, 0, 0, x), AdvertisingSetCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED); return; }
            a.id = ++next;
            sets.put(a.id, a);
            register(a, x -> {
                if (x != AdvertisingSetCallback.ADVERTISE_SUCCESS) sets.remove(a.id);
                cb.onAdvertisingSetStarted(this, a.id, p.getTxPowerLevel(), x);
            });
        });
    }
    /** The caller's set. */
    private Adv mine(int id) { Adv a = sets.get(id); return a != null && a.o.uid == Binder.getCallingUid() ? a : null; }
    public void stopAdvertisingSet(IAdvertisingSetCallback cb, AttributionSource s) {
        if (!may(s, "stopAdvertisingSet")) return;
        int uid = s.getUid();
        Bluez.post(() -> {
            for (Adv a : sets.values()) if (a.o.uid == uid && a.cb.asBinder() == cb.asBinder()) { sets.remove(a.id); unregister(a, x -> cb.onAdvertisingSetStopped(a.id)); }
        });
    }
    public void getOwnAddress(int id, AttributionSource s) {
        Adv a = may(s, "getOwnAddress") ? mine(id) : null;
        Bluetooth.enforcePrivileged();
        if (a != null) Bluez.post(() -> tell(x -> a.cb.onOwnAddressRead(id, -1, "00:00:00:00:00:00"), 0));
    }
    public void enableAdvertisingSet(int id, boolean on, int duration, int maxEvents, AttributionSource s) {
        Adv a = may(s, "enableAdvertisingSet") ? mine(id) : null;
        if (a == null) return;
        Bluez.post(() -> {
            Done done = x -> a.cb.onAdvertisingEnabled(id, on, x);
            if (!on) { unregister(a, done); return; }
            a.seconds = seconds(duration);
            if (a.registered) tell(done, AdvertisingSetCallback.ADVERTISE_SUCCESS); else register(a, done);
        });
    }
    private void change(int id, AttributionSource s, String what, java.util.function.Consumer<Adv> apply, java.util.function.Function<Adv, Done> report) {
        Adv a = may(s, what) ? mine(id) : null;
        if (a == null) return;
        Bluez.post(() -> {
            apply.accept(a);
            if (a.registered) unregister(a, x -> register(a, report.apply(a))); else tell(report.apply(a), AdvertisingSetCallback.ADVERTISE_SUCCESS);
        });
    }
    public void setAdvertisingData(int id, AdvertiseData d, AttributionSource s) { change(id, s, "setAdvertisingData", a -> a.data = d, a -> x -> a.cb.onAdvertisingDataSet(id, x)); }
    public void setScanResponseData(int id, AdvertiseData d, AttributionSource s) { change(id, s, "setScanResponseData", a -> a.response = d, a -> x -> a.cb.onScanResponseDataSet(id, x)); }
    public void setAdvertisingParameters(int id, AdvertisingSetParameters p, AttributionSource s) {
        Objects.requireNonNull(p);
        if (p.getOwnAddressType() != AdvertisingSetParameters.ADDRESS_TYPE_DEFAULT || p.isDirected()) Bluetooth.enforcePrivileged();
        change(id, s, "setAdvertisingParameters", a -> a.params = p, a -> x -> a.cb.onAdvertisingParametersUpdated(id, p.getTxPowerLevel(), x));
    }
    private void unsupported(int id, AttributionSource s, String what, java.util.function.Function<Adv, Done> report) {
        Adv a = may(s, what) ? mine(id) : null;
        if (a != null) Bluez.post(() -> tell(report.apply(a), AdvertisingSetCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED));
    }
    public void setPeriodicAdvertisingParameters(int id, PeriodicAdvertisingParameters p, AttributionSource s) { unsupported(id, s, "setPeriodicAdvertisingParameters", a -> x -> a.cb.onPeriodicAdvertisingParametersUpdated(id, x)); }
    public void setPeriodicAdvertisingData(int id, AdvertiseData d, AttributionSource s) { unsupported(id, s, "setPeriodicAdvertisingData", a -> x -> a.cb.onPeriodicAdvertisingDataSet(id, x)); }
    public void setPeriodicAdvertisingEnable(int id, boolean on, AttributionSource s) { unsupported(id, s, "setPeriodicAdvertisingEnable", a -> x -> a.cb.onPeriodicAdvertisingEnabled(id, on, x)); }
}
