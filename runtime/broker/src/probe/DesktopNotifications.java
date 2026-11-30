package probe;

import android.app.Notification;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Android notifications on the desktop: org.freedesktop.Notifications (Notify / CloseNotification, signals
 * ActionInvoked / NotificationClosed) on the session bus, through gdbus (glib; also in the Flatpak runtime). Title, text,
 * icon (large icon, else the app icon, as PNG), the "default" action = click -> the notification's contentIntent
 * (sent as its creator, FLAG_AUTO_CANCEL removes it). Only the broker talks to the bus; apps have no access to it.
 */
final class DesktopNotifications {
    interface Clicked { void run(String key); }

    static final String DEST = "org.freedesktop.Notifications", PATH = "/org/freedesktop/Notifications";
    static final Map<String, Integer> IDS = new ConcurrentHashMap<>();   // notification key -> desktop id
    static final Map<Integer, String> KEYS = new ConcurrentHashMap<>();
    static volatile boolean monitoring, unavailable;
    static Clicked onClick, onClosed;
    /** Thread for showing/closing (Looper: resources and drawables of the app are loaded there). */
    static final android.os.Handler HANDLER;
    static {
        android.os.HandlerThread t = new android.os.HandlerThread("notifications");
        t.start();
        HANDLER = new android.os.Handler(t.getLooper());
    }

    /** GVariant text literal of a string. */
    static String str(CharSequence s) {
        return "'" + (s == null ? "" : s.toString()).replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    static String gdbus(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("gdbus", "call", "--session", "--dest", DEST, "--object-path", PATH, "--method", args[0], "--"));
        cmd.addAll(List.of(args).subList(1, args.length));   // after "--": arguments such as -1 are not options
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes()).trim();
        if (p.waitFor() != 0) throw new IllegalStateException(out);
        return out;
    }

    /** Shows (or replaces) the notification key; returns false if there is no notification service. */
    static boolean show(String key, String appName, String iconPath, Notification n) {
        if (unavailable) return false;
        startMonitor();
        CharSequence title = n.extras.getCharSequence(Notification.EXTRA_TITLE), text = n.extras.getCharSequence(Notification.EXTRA_TEXT);
        Integer old = IDS.get(key);
        String hints = iconPath != null ? "{'image-path': <" + str("file://" + iconPath) + ">}" : "@a{sv} {}";
        try {
            String out = gdbus(DEST + ".Notify", str(appName), String.valueOf(old != null ? old : 0), str(iconPath != null ? iconPath : ""),
                    str(title), str(text), n.contentIntent != null ? "['default', 'Open']" : "@as []", hints, "-1");
            Matcher m = Pattern.compile("uint32 (\\d+)").matcher(out);
            if (!m.find()) throw new IllegalStateException(out);
            int id = Integer.parseInt(m.group(1));
            IDS.put(key, id); KEYS.put(id, key);
            D.log("broker: desktop notification " + id + " for " + key + " \"" + title + "\"");
            return true;
        } catch (Exception e) {
            D.log("broker: no desktop notification service (" + e.getMessage() + ")");
            unavailable = true;
            return false;
        }
    }

    static void close(String key) {
        Integer id = IDS.remove(key);
        if (id == null) return;
        KEYS.remove(id);
        Life.changed();
        try { gdbus(DEST + ".CloseNotification", String.valueOf(id)); } catch (Exception e) { D.log("broker: CloseNotification: " + e.getMessage()); }
    }

    /** One `gdbus monitor` for the service's signals: ActionInvoked (click) and NotificationClosed (dismissed). */
    static synchronized void startMonitor() {
        if (monitoring) return;
        monitoring = true;
        Thread t = new Thread(() -> {
            Pattern act = Pattern.compile("ActionInvoked \\(uint32 (\\d+), '([^']*)'\\)"), closed = Pattern.compile("NotificationClosed \\(uint32 (\\d+),");
            try {
                Process p = new ProcessBuilder("gdbus", "monitor", "--session", "--dest", DEST, "--object-path", PATH).redirectErrorStream(true).start();
                BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                for (String l; (l = r.readLine()) != null; ) {
                    Matcher m = act.matcher(l);
                    if (m.find()) {
                        String key = KEYS.get(Integer.parseInt(m.group(1)));
                        if (key != null && m.group(2).equals("default") && onClick != null) onClick.run(key);
                        continue;
                    }
                    m = closed.matcher(l);
                    if (m.find()) {
                        String key = KEYS.remove(Integer.parseInt(m.group(1)));
                        if (key != null) { IDS.remove(key); if (onClosed != null) onClosed.run(key); }
                    }
                }
            } catch (Exception e) { D.log("broker: notification monitor: " + e); }
            monitoring = false;
        }, "notification-monitor");
        t.setDaemon(true);
        t.start();
    }

    /** The notification's large icon, else the app icon, as PNG under WEGC_RUN/notifications (readable by the desktop). */
    static String icon(String key, String pkg, Notification n) {
        try {
            android.content.Context ctx = D.systemContext().createPackageContext(pkg, 0);
            Drawable d = n.getLargeIcon() != null ? n.getLargeIcon().loadDrawable(ctx) : ctx.getApplicationInfo().loadIcon(ctx.getPackageManager());
            if (d == null) return null;
            int s = 96;
            Bitmap b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, s, s);
            d.draw(new Canvas(b));
            File dir = new File(System.getenv("WEGC_RUN"), "notifications");
            dir.mkdirs();
            File f = new File(dir, key.replaceAll("[^A-Za-z0-9._-]", "_") + ".png");
            try (FileOutputStream o = new FileOutputStream(f)) { b.compress(Bitmap.CompressFormat.PNG, 100, o); }
            return f.getPath();
        } catch (Throwable e) {
            D.log("broker: notification icon of " + pkg + ": " + (e.getCause() != null ? e.getCause() : e));
            return null;
        }
    }
}
