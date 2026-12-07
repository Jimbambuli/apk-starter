package ahl;

import java.util.HashMap;
import java.util.Map;

/**
 * Which app has the desktop's keyboard focus, as the broker sees it itself (the role of InputDispatcher's focused
 * window, decided by WindowManagerService on Android): every app process reaches the compositor through a proxy of the
 * broker (broker/jni/wlfocus.c) that reads the compositor's wl_keyboard.enter/leave events along. The app's own claim
 * (BrokerInput's FOCUS transaction) only names the receiver for the events; Input delivers to the uid this says.
 */
final class WlFocus {
    static boolean loaded;
    /** per uid: connections whose keyboard has focus */
    static final Map<Integer, Integer> count = new HashMap<>();
    /** the uid that got the keyboard last and still has it; -1: none of the apps */
    static volatile int focusedUid = -1;

    static native long nStart(String listen, String compositor, int uid);
    static native void nStop(long handle);

    /** A proxy socket for one app process (its start sequence) in the directory dir, which the app's zygote has
     *  (ahl.Zygote); returns its name there, or null (no desktop, or the proxy cannot start: the app then gets none). */
    static synchronized String start(int uid, long seq, long[] handle, String dir) {
        String xdg = System.getenv("XDG_RUNTIME_DIR"), wd = System.getenv("WAYLAND_DISPLAY");
        if (xdg == null || wd == null) return null;
        // libc and JNI only: the device-ART broker has it built for bionic (components/device.sh)
        try { if (!loaded) { System.loadLibrary(System.getenv("AHL_DEVICE_ART") != null ? "ahl_d_wlfocus" : "ahl_wlfocus"); loaded = true; } }
        catch (Throwable e) { D.log("broker: wlfocus: " + e); return null; }
        String name = "ahl-wl-" + seq;
        long h = nStart(dir + "/" + name, wd.startsWith("/") ? wd : xdg + "/" + wd, uid);
        if (h == 0) return null;
        handle[0] = h;
        return name;
    }
    static void stop(long h) { if (h != 0) nStop(h); }

    /** The desktop's display as the apps see it (the proxy reads along the output their focused toplevel is on, W9): width, height in
     *  pixels, scale; null until an app connected (no desktop). One display, as the window layer's stand-in (A5). */
    static volatile int[] display;

    /** The scale (* 120) a new window gets, 0: not known (a desktop without fractional scales): the last one the desktop gave a
     *  window of an app, else the output's (its mode over its logical size). */
    static int scale120() { int p = preferred; return p > 0 ? p : outputScale; }
    static volatile int preferred, outputScale;

    /** What a drag of another client offered to an app of uid, read along by its proxy when the app took it (W10): per
     *  uid the type (text/uri-list or application/vnd.portal.filetransfer), the bytes and when. Taken once by Windows (DROP). */
    static final Map<Integer, Object[]> offers = new HashMap<>();

    /** From the proxy threads: the app of uid read the drag's offer as mime, these bytes. */
    static void offered(int uid, String mime, byte[] data) {
        synchronized (offers) { offers.put(uid, new Object[] {mime, new String(data, java.nio.charset.StandardCharsets.UTF_8), android.os.SystemClock.uptimeMillis()}); }
        D.log("broker: wlfocus: uid " + uid + " took a drop as " + mime + ", " + data.length + " bytes");
    }
    /** The drop the app of uid read last (mime, text), if within a minute; once. */
    static String[] takeOffer(int uid) {
        Object[] o;
        synchronized (offers) { o = offers.remove(uid); }
        return o == null || android.os.SystemClock.uptimeMillis() - (Long) o[2] > 60000 ? null : new String[] {(String) o[0], (String) o[1]};
    }

    /** From the proxy threads: wp_fractional_scale_v1.preferred_scale of a window. */
    static void preferred(int scale120) { if (scale120 >= 60 && scale120 <= 1200) preferred = scale120; }

    /** From the proxy threads: wl_output.done of a connection of uid (current mode, integer scale, fractional scale * 120 or 0). */
    static void output(int uid, int w, int h, int scale, int scale120) {
        if (w <= 0 || h <= 0) return;
        if (scale120 < 60 || scale120 > 1200) scale120 = 0;
        if (scale120 > 0 && scale120 != outputScale) { outputScale = scale120; preferred = 0; }
        int[] d = {w, h, Math.max(1, scale)}, o = display;
        display = d;
        if (o == null || !java.util.Arrays.equals(o, d)) D.log("broker: wlfocus: uid " + uid + " output " + w + "x" + h + " scale " + d[2]);
    }

    /** From the proxy threads: a connection of uid got (has) or lost the keyboard focus. */
    static synchronized void focus(int uid, boolean has) {
        int n = count.getOrDefault(uid, 0) + (has ? 1 : -1);
        if (n <= 0) count.remove(uid); else count.put(uid, n);
        if (has) focusedUid = uid;
        else if (focusedUid == uid && n <= 0) focusedUid = -1;
        D.log("broker: wlfocus: uid " + uid + (has ? " got" : " lost") + " the keyboard; focused uid " + focusedUid);
        Accessibility.focusChanged();
    }
}
