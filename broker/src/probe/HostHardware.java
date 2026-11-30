package probe;

/**
 * What the desktop has of the hardware that Android announces at boot (system features: PackageManager's cache is written
 * once): asked at the broker's start with gdbus (as HostNetwork), beside the rest of the start, so that the bridges
 * themselves open nothing before an app uses them.
 */
final class HostHardware {
    static boolean location, light, proximity, orientation;
    static final Thread PROBE = new Thread(HostHardware::probe, "host-hardware");
    static void probe() {
        // the portal answers in a Flatpak; outside GeoClue runs or can be started
        String running = String.valueOf(bus("ListNames"));
        location = Dbus.FLATPAK || running.contains("'" + DesktopLocation.GC + "'") || String.valueOf(bus("ListActivatableNames")).contains("'" + DesktopLocation.GC + "'");
        // iio-sensor-proxy runs when there are sensors (udev starts it); it is never started from here
        if (!running.contains("'" + Sensors.PROXY + "'")) return;
        String p = HostNetwork.gdbus("--system", "--dest", Sensors.PROXY, "--object-path", Sensors.PROXY_PATH, "--method", "org.freedesktop.DBus.Properties.GetAll", Sensors.PROXY);
        light = "true".equals(HostNetwork.prop(p, "HasAmbientLight")); proximity = "true".equals(HostNetwork.prop(p, "HasProximity"));
        orientation = "true".equals(HostNetwork.prop(p, "HasAccelerometer"));
    }
    static String bus(String m) {
        return HostNetwork.gdbus("--system", "--dest", "org.freedesktop.DBus", "--object-path", "/org/freedesktop/DBus", "--method", "org.freedesktop.DBus." + m);
    }
    static void done() { try { PROBE.join(); } catch (InterruptedException e) { throw new IllegalStateException(e); } }
}
