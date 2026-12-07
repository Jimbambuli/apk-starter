package ahl;

import java.io.File;

/**
 * The sound server's socket of an app (jni/pulseguard.c): the app has no other way to the desktop's sound, so RECORD_AUDIO
 * holds for its native code too, and the server's administration (modules, devices, other programs' streams) is out of
 * reach. Started with the app's zygote, only if the launcher named a sound server (AHL_PULSE).
 */
final class Pulse {
    static native long nStart(String listen, String server, int uid);
    static native void nStop(long h);
    private static boolean loaded;

    /** The directory with the app's socket ("native"), or null without a sound server; handle in h[0]. */
    static synchronized String start(int uid, long[] h) {
        String server = System.getenv("AHL_PULSE");
        if (server == null) return null;
        if (!loaded) { D.hostLib("ahl_pulse", "Pulse: PulseAudio guard"); loaded = true; }
        File d = new File(System.getenv("AHL_RUN") + "/pulse/" + uid);
        d.mkdirs();
        h[0] = nStart(d + "/native", server, uid);
        return h[0] != 0 ? d.getPath() : null;
    }

    // ---- record streams: silent while the app may not record (AudioPolicyService::updateActiveClients_l), they run on
    static native int[] nRecording();   // the uids with record streams
    static native void nMute(int uid, boolean mute);
    private static java.util.concurrent.ScheduledFuture<?> watch;
    /** A record stream was made (pulseguard.c). Runs on while there is one. */
    static synchronized void recording() {
        if (watch == null) watch = Scheduling.TIMER.scheduleWithFixedDelay(Pulse::check, 1, 1, java.util.concurrent.TimeUnit.SECONDS);
        Scheduling.TIMER.execute(Pulse::check);
    }
    private static synchronized void check() {
        if (watch == null) return;
        int[] uids = nRecording();
        for (int uid : uids) {
            Pm.Pkg k = Broker.pm.forUid(uid);
            nMute(uid, Audio.micMuted || !Am.uidActive(uid) || k == null
                    || Broker.appOps.checkOperation(android.app.AppOpsManager.OP_RECORD_AUDIO, uid, k.name) != android.app.AppOpsManager.MODE_ALLOWED);
        }
        if (uids.length == 0) { watch.cancel(false); watch = null; }
    }

    /** AudioFlinger's recordingAllowed (from pulseguard.c, when a record stream is made). */
    static boolean mayRecord(int uid) {
        return Am.checkComponentPermission(android.Manifest.permission.RECORD_AUDIO, 0, uid, 0, -1, true) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }
}
