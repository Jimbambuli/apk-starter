package probe;

import java.io.File;

/**
 * The sound server's socket of an app (jni/pulseguard.c): the app has no other way to the desktop's sound, so RECORD_AUDIO
 * holds for its native code too, and the server's administration (modules, devices, other programs' streams) is out of
 * reach. Started with the app's zygote, only if the launcher named a sound server (WEGC_PULSE).
 */
final class Pulse {
    static native long nStart(String listen, String server, int uid);
    static native void nStop(long h);
    private static boolean loaded;

    /** The directory with the app's socket ("native"), or null without a sound server; handle in h[0]. */
    static synchronized String start(int uid, long[] h) {
        String server = System.getenv("WEGC_PULSE");
        if (server == null) return null;
        if (!loaded) { System.loadLibrary("wegc_pulse"); loaded = true; }
        File d = new File(System.getenv("WEGC_RUN") + "/pulse/" + uid);
        d.mkdirs();
        h[0] = nStart(d + "/native", server, uid);
        return h[0] != 0 ? d.getPath() : null;
    }

    /** AudioFlinger's recordingAllowed (from pulseguard.c, when a record stream is made). */
    static boolean mayRecord(int uid) {
        return Am.checkComponentPermission(android.Manifest.permission.RECORD_AUDIO, 0, uid, 0, -1, true) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }
}
