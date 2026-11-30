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
    private static boolean mm /* ModemManager runs */; private static long mmAsked;
    static String modemText /* the interfaces and capabilities of its modem at the start, if it has one */; private static boolean modem /* it has one now */;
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
        if (mm = running.contains("'" + Modem.MM + "'")) modemText = askModem();   // started with the desktop, or by a modem
        // a modem that was there is taken to come when the computer has just started (phones: after the session)
        java.nio.file.Path seen = java.nio.file.Paths.get("/data/system/modem");
        try {
            if (modemText != null) {
                String s = "'" + Modem.MODEM + "'";
                for (String i : new String[] {Modem.GPP, Modem.MESSAGING, Modem.VOICE}) if (modemText.contains("'" + i + "'")) s += " '" + i + "'";
                modemText = s + " 'CurrentCapabilities': <" + HostNetwork.prop(modemText, "CurrentCapabilities") + ">";
                java.nio.file.Files.createDirectories(seen.getParent());
                java.nio.file.Files.write(seen, modemText.getBytes());
            } else if (java.nio.file.Files.exists(seen)) {
                if (android.os.SystemClock.elapsedRealtime() < 300000) modemText = new String(java.nio.file.Files.readAllBytes(seen));
                else java.nio.file.Files.delete(seen);
            }
        } catch (java.io.IOException e) { D.log("broker: " + seen + ": " + e); }
        modem = modemText != null;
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
    private static String askModem() {
        mmAsked = android.os.SystemClock.elapsedRealtime();
        String o = HostNetwork.gdbus("--system", "--dest", Modem.MM, "--object-path", Modem.PATH, "--method", Modem.OM + ".GetManagedObjects");
        return o != null && o.contains("'" + Modem.MODEM + "'") ? o : null;
    }
    /** A modem, also one that came after the start (the features stay as they were); asked again at most every 30 s. */
    static synchronized boolean modem() {
        done();
        if (!modem && mm && android.os.SystemClock.elapsedRealtime() - mmAsked > 30000) modem = askModem() != null;
        return modem;
    }
    static void done() { try { PROBE.join(); } catch (InterruptedException e) { throw new IllegalStateException(e); } }
}
