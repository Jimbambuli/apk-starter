package probe;

import android.location.Location;
import android.location.LocationRequest;
import android.os.SystemClock;
import com.android.server.location.WegcLocation;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The desktop's position for AOSP's LocationManagerService (WegcLocation): in a Flatpak the location portal
 * (org.freedesktop.portal.Location, GeoClue behind it), outside GeoClue2 on the system bus (as ATL 0.9.5). One session
 * while a network or fused request is active, with the accuracy the request asks for; it ends when no app asks any more.
 */
final class DesktopLocation implements WegcLocation.Host {
    static final String GC = "org.freedesktop.GeoClue2", PORTAL = "org.freedesktop.portal.Desktop", PPATH = "/org/freedesktop/portal/desktop",
            PLOC = "org.freedesktop.portal.Location";
    /** The app's desktop id (GeoClue's agent and the portal ask the user with it). */
    static final String DESKTOP_ID = "io.github.Jimbambuli.ApkStarter";
    final Dbus bus = Dbus.FLATPAK ? Dbus.session() : Dbus.system();
    int wanted = -1, running = -1;   // quality of the request; only on the "dbus" thread
    String session;                  // GeoClue client or portal session
    int signal;

    /** GeoClue runs or can be started (its absence: a device without a network location provider); the portal answers itself. */
    @Override public boolean available() { return there; }
    static boolean there;   // also the location features (Pm.systemFeatures)
    DesktopLocation() { there = probe(); }
    boolean probe() {
        if (bus == null) return false;
        if (Dbus.FLATPAK) return true;
        try {
            if ((Boolean) bus.call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "NameHasOwner", "s", GC)[0]) return true;
            return ((List<?>) bus.call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "ListActivatableNames", "")[0]).contains(GC);
        } catch (Dbus.Error e) { return false; }
    }

    @Override public void setRequest(int quality) { Dbus.EXEC.execute(() -> { wanted = quality; apply(); }); }

    void apply() {
        if (wanted == running) return;
        if (running >= 0) stop();
        running = wanted;
        if (wanted < 0) return;
        D.log("broker: location: desktop session, quality " + wanted);
        try { if (Dbus.FLATPAK) startPortal(); else startGeoClue(); }
        catch (Dbus.Error e) {
            D.log("broker: location: no position: " + e.getMessage());
            boolean denied = e.name.equals("org.freedesktop.DBus.Error.AccessDenied");
            stop();
            if (denied) WegcLocation.setAllowed(false);   // the user said no
        }
    }

    // GClueAccuracyLevel / portal accuracy: exact, street, city (their sources: GPS, Wi-Fi, GeoIP) for the request's quality
    static int level(int quality, int exact, int street, int city) {
        return quality == LocationRequest.QUALITY_HIGH_ACCURACY ? exact : quality == LocationRequest.QUALITY_BALANCED_POWER_ACCURACY ? street : city;
    }

    void startGeoClue() throws Dbus.Error {
        session = (String) bus.call(GC, "/org/freedesktop/GeoClue2/Manager", GC + ".Manager", "GetClient", "")[0];
        bus.set(GC, session, GC + ".Client", "DesktopId", "s", DESKTOP_ID);
        bus.set(GC, session, GC + ".Client", "RequestedAccuracyLevel", "u", level(running, 8, 6, 4));
        signal = bus.subscribe(GC, session, GC + ".Client", "LocationUpdated", (path, itf, m, a) -> {
            if (a[1].equals("/")) return;
            Map<String, Object> l = bus.getAll(GC, (String) a[1], GC + ".Location");
            Object[] t = (Object[]) l.get("Timestamp");
            report(l, t);
        });
        bus.callLong(GC, session, GC + ".Client", "Start", "");
    }

    void startPortal() throws Dbus.Error {
        Map<String, Object> o = new HashMap<>();
        o.put("session_handle_token", "wegc" + SystemClock.elapsedRealtimeNanos());
        o.put("accuracy", new Dbus.Var("u", level(running, 5, 4, 2)));
        session = (String) bus.call(PORTAL, PPATH, PLOC, "CreateSession", "a{sv}", o)[0];
        String mine = session;
        signal = bus.subscribe(PORTAL, PPATH, PLOC, "LocationUpdated", (path, itf, m, a) -> {
            if (!mine.equals(a[0])) return;
            @SuppressWarnings("unchecked") Map<String, Object> l = (Map<String, Object>) a[1];
            report(l, (Object[]) l.get("Timestamp"));
        });
        Portal.request(bus, PLOC, "Start", "osa{sv}", new Object[] {session, ""}, (response, results) -> {
            if (response == 0 || !mine.equals(session)) return;
            D.log("broker: location: portal response " + response);
            stop();
            if (response == 1) WegcLocation.setAllowed(false);
        });
    }

    void stop() {
        if (signal != 0) { bus.unsubscribe(signal); signal = 0; }
        if (session != null) try {
            if (Dbus.FLATPAK) bus.call(PORTAL, session, "org.freedesktop.portal.Session", "Close", "");
            else bus.call(GC, session, GC + ".Client", "Stop", "");
        } catch (Dbus.Error e) { D.log("broker: location: stop: " + e.getMessage()); }
        session = null;
    }

    /** GeoClue marks an unknown altitude with -DBL_MAX, unknown speed and heading with -1. */
    static void report(Map<String, Object> m, Object[] time) {
        Location l = new Location("network");
        l.setLatitude((Double) m.get("Latitude")); l.setLongitude((Double) m.get("Longitude"));
        l.setAccuracy(((Double) m.get("Accuracy")).floatValue());
        double alt = (Double) m.getOrDefault("Altitude", -Double.MAX_VALUE), speed = (Double) m.getOrDefault("Speed", -1.0), heading = (Double) m.getOrDefault("Heading", -1.0);
        if (alt != -Double.MAX_VALUE) l.setAltitude(alt);
        if (speed >= 0) l.setSpeed((float) speed);
        if (heading >= 0) l.setBearing((float) heading);
        l.setTime(time == null ? System.currentTimeMillis() : (Long) time[0] * 1000 + (Long) time[1] / 1000);
        l.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
        WegcLocation.report(l);
    }

    // ---- the injector's questions
    @Override public boolean hasPermission(String p, int pid, int uid) { return Am.checkComponentPermission(p, pid, uid, 0, -1, true) == 0; }
    @Override public boolean opAllowed(int op, int uid, String pkg) { return Broker.appOps.checkOperation(op, uid, pkg) == android.app.AppOpsManager.MODE_ALLOWED; }
    @Override public String packageOf(int uid) { Pm.Pkg k = Broker.pm.forUid(uid); return k == null ? null : k.name; }
    @Override public void log(String s) { D.log("broker: " + s); }
    @Override public void onPermissionsChanged(java.util.function.IntConsumer r) {
        Broker.rt.addListener(new android.permission.IOnPermissionsChangeListener.Stub() { @Override public void onPermissionsChanged(int uid, String dev) { r.accept(uid); } });
        com.android.internal.app.IAppOpsCallback cb = new com.android.internal.app.IAppOpsCallback.Stub() { @Override public void opChanged(int op, int uid, String pkg, String dev) { r.accept(uid); } };
        Broker.appOps.startWatchingMode(android.app.AppOpsManager.OP_FINE_LOCATION, null, cb);
        Broker.appOps.startWatchingMode(android.app.AppOpsManager.OP_COARSE_LOCATION, null, cb);
    }
}
