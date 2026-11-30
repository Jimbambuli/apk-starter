package probe;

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

    /** A proxy socket for one app process next to the compositor's (same XDG_RUNTIME_DIR, which box.sh binds into the
     *  app); returns its WAYLAND_DISPLAY name, or null (no desktop, or the proxy cannot start: the app then gets none). */
    static String start(int uid, int pid, long[] handle) { return start(uid, pid, handle, null); }
    /** ... in the subdirectory dir of XDG_RUNTIME_DIR (an app's zygote has the directory of its uid, probe.Zygote) */
    static synchronized String start(int uid, int pid, long[] handle, String dir) {
        String xdg = System.getenv("XDG_RUNTIME_DIR"), wd = System.getenv("WAYLAND_DISPLAY");
        if (xdg == null || wd == null) return null;
        try { if (!loaded) { System.loadLibrary("wegc_wlfocus"); loaded = true; } }
        catch (Throwable e) { D.log("broker: wlfocus: " + e); return null; }
        String name = "wegc-wl-" + pid;
        long h = nStart(xdg + "/" + (dir != null ? dir + "/" : "") + name, wd.startsWith("/") ? wd : xdg + "/" + wd, uid);
        if (h == 0) return null;
        handle[0] = h;
        return name;
    }
    static void stop(long h) { if (h != 0) nStop(h); }

    /** The desktop's display as the apps see it (the proxy reads their first wl_output along): width, height in
     *  pixels, scale; null until an app connected (no desktop). One output, as the window layer's display stand-in. */
    static volatile int[] display;

    /** From the proxy threads: wl_output.done of a connection of uid (current mode and integer scale). */
    static void output(int uid, int w, int h, int scale) {
        if (w <= 0 || h <= 0) return;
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
    }
}
