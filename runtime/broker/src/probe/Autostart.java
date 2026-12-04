package probe;

import android.content.Intent;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The broker starts with the desktop session (apk-starter boot) while something stands that comes back after a boot: an
 * alarm or a job of a package that gets BOOT_COMPLETED, where Android's apps set theirs again, or an app waits for SMS; it has to stand for DELAY_MS
 * (a job that runs at once needs no session start). Or while the user wants the services kept ready (AppConfig "background"). The entry goes when the broker ends because nothing is left.
 * WEGC_AUTOSTART: the desktop's autostart directory, or "portal" (a Flatpak: the Background portal, first asked when the
 * first reason is there, never again after a no); unset: none. Persisted jobs come back by themselves (Schedule).
 */
final class Autostart {
    static final long DELAY_MS = 10000;
    static final String ITF = "org.freedesktop.portal.Background";
    private static final String MODE = System.getenv("WEGC_AUTOSTART");
    private static final boolean PORTAL = "portal".equals(MODE);
    private static final Path SYS = Paths.get("/data/system"), ENTRY = SYS.resolve("autostart-entry"), REFUSED = SYS.resolve("autostart-refused");
    private static boolean checking, asked;   // this class; asked: by this broker

    static void start() {
        if (Files.exists(ENTRY) || System.getenv("WEGC_BOOT") != null) BroadcastQueue.bootCompleted();   // perhaps no window will be idle
        if (AppConfig.background()) changed();   // the entry may have gone (the user's own session settings)
    }

    static boolean stands() {
        Set<String> p = new HashSet<>();
        if (AppConfig.background() || ((Jobs) Broker.SERVICES.get("jobscheduler")).persisted() || Telephony.waits()) return true;
        ((Scheduling.Alarms) Broker.SERVICES.get("alarm")).packages(p);
        ((Jobs) Broker.SERVICES.get("jobscheduler")).packages(p);
        for (String n : p) {
            Pm.Pkg k = Broker.pm.byName.get(n);
            if (k != null && !k.priv && k.started && k.granted.contains(android.Manifest.permission.RECEIVE_BOOT_COMPLETED)   // not for the system image's apps (Jobs.holds)
                    && !Broker.pm.queryReceivers(new Intent(Intent.ACTION_BOOT_COMPLETED).setPackage(n), null, 0, 0).isEmpty()) return true;
        }
        return false;
    }

    /** An alarm or a job was set, or an app waits for SMS. */
    static synchronized void changed() {
        if (checking || asked || Files.exists(ENTRY)) return;
        checking = true;
        Scheduling.TIMER.schedule(() -> {
            boolean s = stands();
            synchronized (Autostart.class) { checking = false; if (!s) return; asked = true; }
            new Thread(() -> set(true), "autostart").start();   // D-Bus may be slow
        }, DELAY_MS, TimeUnit.MILLISECONDS);
    }

    /** The user switched "background": the entry now (asked again even after a no: it was asked for), or gone with the reason. */
    static synchronized void background() {
        boolean on = AppConfig.background();
        D.log("broker: background " + on);
        if (on ? !Files.exists(ENTRY) : Files.exists(ENTRY) && !stands()) {
            asked = on;
            if (on) mark(REFUSED, false);
            new Thread(() -> set(on), "autostart").start();
        }
        Life.changed();
    }

    /** The broker ends. */
    static void ending() {
        if (Files.exists(ENTRY) && !stands()) set(false);   // stands: a new version takes over (Life.leave)
    }

    private static void mark(Path p, boolean v) {
        try { if (v) { Files.createDirectories(SYS); Files.write(p, new byte[0]); } else Files.deleteIfExists(p); }
        catch (IOException e) { D.log("broker: autostart: " + e); }
    }

    private static void set(boolean v) { synchronized (ENTRY) { set1(v); } }
    private static void set1(boolean v) {
        try {
            if (PORTAL) { portal(v); return; }
            if (MODE == null) return;
            Path f = Paths.get(MODE, "io.github.Jimbambuli.ApkStarter.desktop");
            if (v) Files.write(f, ("[Desktop Entry]\nType=Application\nName=APK Starter\nExec=" + DesktopEntries.quote(System.getenv("WEGC_CLI"))
                    + " boot\nNoDisplay=true\nTerminal=false\n").getBytes(StandardCharsets.UTF_8));
            else Files.deleteIfExists(f);
            mark(ENTRY, v);
            D.log("broker: autostart " + (v ? "entry " + f : "entry removed"));
        } catch (IOException | Dbus.Error e) { D.log("broker: autostart: " + e); }
    }

    private static void portal(boolean v) throws Dbus.Error, IOException {
        if (Files.exists(REFUSED)) return;
        Dbus bus = Dbus.session();
        CountDownLatch l = new CountDownLatch(1);
        Map<String, Object> o = new HashMap<>();
        o.put("reason", AppConfig.background() ? "Android services kept ready: apps start faster" : "Alarms and background jobs of the installed Android apps");
        o.put("autostart", v);
        o.put("commandline", new Dbus.Var("as", List.of("apk-starter", "boot")));
        o.put("dbus-activatable", false);
        try {
            Portal.request(bus, ITF, "RequestBackground", "sa{sv}", new Object[] {""}, o, (r, m) -> {
                D.log("broker: autostart " + v + ": portal response " + r + ", " + m);
                boolean set = Boolean.TRUE.equals(m.get("autostart"));
                if (v && set || !v && r == 0) mark(ENTRY, v);
                if (v && !set && r != 2) mark(REFUSED, true);
                bus.close();
                l.countDown();
            });
        } catch (Dbus.Error e) { bus.close(); throw e; }
        if (!v) try { l.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { /* ends */ }   // the request ends with the broker
    }
}
