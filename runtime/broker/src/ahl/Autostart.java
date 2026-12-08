package ahl;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The broker's entry in the desktop session's autostart (AHL draft 7.3 §4): while something stands that has to come back after
 * the world's end (the session's end or the machine's), the session starts the broker (apk-starter boot), as a device boots.
 * What comes back is AOSP's: persisted jobs from JobStore, BOOT_COMPLETED to the packages that are not stopped, which set their
 * alarms again. DeviceLife says when it stands. AHL_AUTOSTART: the desktop's autostart directory (natively an XDG autostart
 * entry), or "portal" (a Flatpak: the Background portal; after a no it is not asked again until the user switches
 * "background" on); unset: none.
 */
final class Autostart {
    static final String ITF = "org.freedesktop.portal.Background", NAME = "io.github.Jimbambuli.ApkStarter.desktop";
    private static final String MODE = System.getenv("AHL_AUTOSTART");
    private static final Path ENTRY = Paths.get("/data/system/autostart-entry"), REFUSED = Paths.get("/data/system/autostart-refused");
    private static Boolean wanted;   // this class; the last one set by this broker

    /** The entry stands (true) or goes (false); now when the broker ends (sync), else on a thread of its own (D-Bus may be slow). */
    static void set(boolean on, boolean background, boolean sync) {
        synchronized (Autostart.class) {
            if (MODE == null || Boolean.valueOf(on).equals(wanted)) return;
            wanted = on;
        }
        if (on && background) mark(REFUSED, false);   // the user switched it on: asked again
        if (sync) write(on); else new Thread(() -> write(on), "autostart").start();
    }

    private static synchronized void write(boolean on) {
        try {
            if ("portal".equals(MODE)) { portal(on); return; }
            Path f = Paths.get(MODE, NAME);
            if (on) {
                Files.createDirectories(f.getParent());
                Files.write(f, ("[Desktop Entry]\nType=Application\nName=APK Starter\nComment=Android services: alarms and jobs of the apps\nExec="
                        + DesktopEntries.quote(System.getenv("AHL_CLI")) + " boot\nNoDisplay=true\nTerminal=false\n").getBytes(StandardCharsets.UTF_8));
            } else if (!Files.deleteIfExists(f)) { mark(ENTRY, false); return; }
            mark(ENTRY, on);
            D.log("broker: autostart " + (on ? "entry " + f : "entry removed"));
        } catch (IOException | Dbus.Error e) { D.log("broker: autostart: " + e); }
    }

    private static void portal(boolean on) throws Dbus.Error {
        if (on ? Files.exists(REFUSED) || Files.exists(ENTRY) : !Files.exists(ENTRY)) return;
        Dbus bus = Dbus.session();
        CountDownLatch l = new CountDownLatch(1);
        Map<String, Object> o = new HashMap<>();
        o.put("reason", "Alarms and background jobs of the installed Android apps");
        o.put("autostart", on);
        o.put("commandline", new Dbus.Var("as", List.of("apk-starter", "boot")));
        o.put("dbus-activatable", false);
        Portal.request(bus, ITF, "RequestBackground", "sa{sv}", new Object[] {""}, o, (r, m) -> {
            D.log("broker: autostart " + on + ": portal response " + r + ", " + m);
            boolean set = Boolean.TRUE.equals(m.get("autostart"));
            if (on ? set : r == 0) mark(ENTRY, on);
            if (on && !set && r != 2) mark(REFUSED, true);
            l.countDown();
        });
        try { l.await(on ? 120 : 5, TimeUnit.SECONDS); } catch (InterruptedException e) { /* the broker ends */ }
    }

    private static void mark(Path p, boolean v) {
        try { if (v) Files.write(p, new byte[0]); else Files.deleteIfExists(p); }
        catch (IOException e) { D.log("broker: autostart: " + e); }
    }
}
