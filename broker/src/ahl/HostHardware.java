package ahl;

/**
 * What the desktop has of the hardware that Android announces at boot (system features: PackageManager's cache is written
 * once): asked at the broker's start with gdbus (as HostNetwork), beside the rest of the start, so that the bridges
 * themselves open nothing before an app uses them.
 */
final class HostHardware {
    static boolean location, light, proximity, orientation, bluez /* runs */, bluetooth, bluetoothLe /* it has an adapter */;
    private static boolean fprint /* runs, or can be started */, fingerprint /* it has a reader */;
    static boolean nfc /* neard has an adapter */;
    static boolean wifi /* the kernel has a Wi-Fi device (cfg80211: /sys/class/ieee80211) */;
    static int[] vulkan /* {hardware level, compute level, apiVersion} of the best Vulkan device (hosthw.c), or null */;
    static boolean touch /* a Wayland seat has touch */;
    private static boolean mm /* ModemManager runs */; private static long mmAsked;
    static String modemText /* the interfaces and capabilities of its modem at the start, if it has one */; private static boolean modem /* it has one now */;
    private static final java.nio.file.Path SEEN = java.nio.file.Paths.get("/data/system/modem");
    static final Thread PROBE = new Thread(HostHardware::probe, "host-hardware");
    static void probe() {
        java.util.concurrent.Future<String> activatable = beside(() -> bus("ListActivatableNames"));
        String running = String.valueOf(bus("ListNames"));
        String[] phys = new java.io.File("/sys/class/ieee80211").list();
        wifi = phys != null && phys.length > 0;
        // each answers for itself, beside the others; iio-sensor-proxy, BlueZ and ModemManager run when there is something (udev, the desktop): never started from here
        java.util.List<java.util.concurrent.Future<?>> all = new java.util.ArrayList<>();
        all.add(beside(() -> { gpuAndSeat(); return null; }));   // the desktop's Vulkan loader and compositor (hosthw.c)
        if (bluez = running.contains("'" + Bluez.NAME + "'")) all.add(beside(() -> { bluetooth(); return null; }));
        mm = running.contains("'" + Modem.MM + "'");
        if (mm || java.nio.file.Files.exists(SEEN)) all.add(beside(() -> { phone(); return null; }));
        if (running.contains("'" + Sensors.PROXY + "'")) all.add(beside(() -> { sensors(); return null; }));
        String known = running + get(activatable);
        // the portal answers in a Flatpak; outside GeoClue runs or can be started
        location = Dbus.FLATPAK || known.contains("'" + DesktopLocation.GC + "'");
        if (fprint = known.contains("'" + Biometrics.FPRINT + "'"))   // started on demand, it ends by itself
            all.add(beside(() -> { fingerprint = String.valueOf(HostNetwork.gdbus("--system", "--dest", Biometrics.FPRINT, "--object-path", Biometrics.PATH, "--method", Biometrics.MANAGER + ".GetDefaultDevice")).contains("objectpath"); return null; }));
        if (known.contains("'" + Nfc.NEARD + "'"))
            all.add(beside(() -> { nfc = String.valueOf(HostNetwork.gdbus("--system", "--dest", Nfc.NEARD, "--object-path", "/", "--method", Nfc.OM + ".GetManagedObjects")).contains("'" + Nfc.ADAPTER + "'"); return null; }));
        for (java.util.concurrent.Future<?> f : all) get(f);
    }
    private static <T> java.util.concurrent.Future<T> beside(java.util.concurrent.Callable<T> c) {
        java.util.concurrent.FutureTask<T> f = new java.util.concurrent.FutureTask<>(c);
        new Thread(f, "host-hardware").start();
        return f;
    }
    private static <T> T get(java.util.concurrent.Future<T> f) {
        try { return f.get(); } catch (InterruptedException | java.util.concurrent.ExecutionException e) { throw new IllegalStateException(e); }
    }
    private static native int[] nVulkan();
    private static native boolean nSeatTouch();
    private static void gpuAndSeat() {
        try { D.hostLib("ahl_hosthw", "HostHardware: host hardware probe"); } catch (Throwable e) { D.log("broker: no host hardware library: " + e); return; }
        vulkan = nVulkan();
        touch = nSeatTouch();
        D.log("broker: host vulkan " + (vulkan == null ? "none" : "level " + vulkan[0] + " compute " + vulkan[1] + " version 0x" + Integer.toHexString(vulkan[2])) + ", seat touch " + touch);
    }
    private static void bluetooth() {
        String o = String.valueOf(HostNetwork.gdbus("--system", "--dest", Bluez.NAME, "--object-path", "/", "--method", Bluez.OM + ".GetManagedObjects"));
        bluetooth = o.contains("'" + Bluez.ADAPTER + "'");
        bluetoothLe = bluetooth && o.contains("'" + Bluez.ADVERTISING + "'");
    }
    private static void sensors() {
        String p = HostNetwork.gdbus("--system", "--dest", Sensors.PROXY, "--object-path", Sensors.PROXY_PATH, "--method", "org.freedesktop.DBus.Properties.GetAll", Sensors.PROXY);
        light = "true".equals(HostNetwork.prop(p, "HasAmbientLight")); proximity = "true".equals(HostNetwork.prop(p, "HasProximity"));
        orientation = "true".equals(HostNetwork.prop(p, "HasAccelerometer"));
    }
    private static void phone() {
        if (mm) modemText = askModem();
        // a modem that was there is taken to come when the computer has just started (phones: after the session)
        try {
            if (modemText != null) {
                String s = "'" + Modem.MODEM + "'";
                for (String i : new String[] {Modem.GPP, Modem.MESSAGING, Modem.VOICE}) if (modemText.contains("'" + i + "'")) s += " '" + i + "'";
                modemText = s + " 'CurrentCapabilities': <" + HostNetwork.prop(modemText, "CurrentCapabilities") + ">";
                java.nio.file.Files.createDirectories(SEEN.getParent());
                java.nio.file.Files.write(SEEN, modemText.getBytes());
            } else if (java.nio.file.Files.exists(SEEN)) {
                if (android.os.SystemClock.elapsedRealtime() < 300000) modemText = new String(java.nio.file.Files.readAllBytes(SEEN));
                else java.nio.file.Files.delete(SEEN);
            }
        } catch (java.io.IOException e) { D.log("broker: " + SEEN + ": " + e); }
        modem = modemText != null;
    }
    static String bus(String m) {
        return HostNetwork.gdbus("--system", "--dest", "org.freedesktop.DBus", "--object-path", "/org/freedesktop/DBus", "--method", "org.freedesktop.DBus." + m);
    }
    /** BlueZ runs now, or can be started. */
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
