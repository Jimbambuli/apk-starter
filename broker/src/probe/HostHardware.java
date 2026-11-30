package probe;

/**
 * What the desktop has of the hardware that Android announces at boot (system features: PackageManager's cache is written
 * once): asked at the broker's start with gdbus (as HostNetwork), beside the rest of the start, so that the bridges
 * themselves open nothing before an app uses them.
 */
final class HostHardware {
    static boolean location, light, proximity, orientation, bluez /* runs */, bluetooth, bluetoothLe /* it has an adapter */;
    private static boolean fprint /* runs, or can be started */, fingerprint /* it has a reader */;
    static boolean nfc /* neard has an adapter */;
    static final Thread PROBE = new Thread(HostHardware::probe, "host-hardware");
    static void probe() {
        // the portal answers in a Flatpak; outside GeoClue runs or can be started
        String running = String.valueOf(bus("ListNames"));
        String known = running + bus("ListActivatableNames");
        location = Dbus.FLATPAK || known.contains("'" + DesktopLocation.GC + "'");
        if (fprint = known.contains("'" + Biometrics.FPRINT + "'"))   // started on demand, it ends by itself
            fingerprint = String.valueOf(HostNetwork.gdbus("--system", "--dest", Biometrics.FPRINT, "--object-path", Biometrics.PATH, "--method", Biometrics.MANAGER + ".GetDefaultDevice")).contains("objectpath");
        if (bluez = running.contains("'" + Bluez.NAME + "'")) {   // started by udev or the desktop when there is an adapter
            String o = String.valueOf(HostNetwork.gdbus("--system", "--dest", Bluez.NAME, "--object-path", "/", "--method", Bluez.OM + ".GetManagedObjects"));
            bluetooth = o.contains("'" + Bluez.ADAPTER + "'");
            bluetoothLe = bluetooth && o.contains("'" + Bluez.ADVERTISING + "'");
        }
        if (known.contains("'" + Nfc.NEARD + "'"))
            nfc = String.valueOf(HostNetwork.gdbus("--system", "--dest", Nfc.NEARD, "--object-path", "/", "--method", Nfc.OM + ".GetManagedObjects")).contains("'" + Nfc.ADAPTER + "'");
        // iio-sensor-proxy runs when there are sensors (udev starts it); it is never started from here
        if (!running.contains("'" + Sensors.PROXY + "'")) return;
        String p = HostNetwork.gdbus("--system", "--dest", Sensors.PROXY, "--object-path", Sensors.PROXY_PATH, "--method", "org.freedesktop.DBus.Properties.GetAll", Sensors.PROXY);
        light = "true".equals(HostNetwork.prop(p, "HasAmbientLight")); proximity = "true".equals(HostNetwork.prop(p, "HasProximity"));
        orientation = "true".equals(HostNetwork.prop(p, "HasAccelerometer"));
    }
    static String bus(String m) {
        return HostNetwork.gdbus("--system", "--dest", "org.freedesktop.DBus", "--object-path", "/org/freedesktop/DBus", "--method", "org.freedesktop.DBus." + m);
    }
    /** Runs now, or can be started. */
    static boolean bluez() { done(); return bluez || (bus("ListNames") + bus("ListActivatableNames")).contains("'" + Bluez.NAME + "'"); }
    static boolean fprint() { done(); return fprint; }
    static boolean fingerprint() { done(); return fingerprint; }
    static boolean nfc() { done(); return nfc; }
    static void done() { try { PROBE.join(); } catch (InterruptedException e) { throw new IllegalStateException(e); } }
}
