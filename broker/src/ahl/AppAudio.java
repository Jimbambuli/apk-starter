package ahl;

/**
 * The system side of the app buses of AHL's audio HAL (AHL draft 7.2 §7 Audio): every running app plays on a PipeWire node
 * of its own. The HAL (aosp/vendor/ahl/hal/audio) offers 32 output buses (OUT_BUS "bus0" to "bus31") beside the shared
 * output; this class gives an app's uid one of them while the app runs, with AOSP's own means only:
 * <ul>
 * <li>the uid's start and end as the ActivityManagerService reports them to a uid observer (the first state of an app uid, and
 *     onUidGone);</li>
 * <li>the HAL learns the app of the bus as a vendor parameter, "ahl_app_busN=UID" (AudioManager.setParameters -> AudioFlinger
 *     -> libaudiohal -> IHalAdapterVendorExtension of the HAL, ro.audio.ihaladaptervendorextension_enabled), before the
 *     app's stream on the bus starts: the HAL names the bus' node after the uid and its package (android.app.UID);</li>
 * <li>the routing is a dynamic audio policy (AudioManager.registerAudioPolicy) with one mix: RULE_MATCH_UID of the uid,
 *     rendered to that bus; unregistered when the uid is gone, and the bus is free again;</li>
 * <li>after audioserver and the HAL have restarted, AudioService registers its policies again; the vendor parameters are
 *     this class' to send again (AudioManager.AudioServerStateCallback, as a vendor's service restores its own).</li>
 * </ul>
 * With no free bus (more than 32 apps at once) the app plays on the shared output, as everything without a mix does (sounds
 * of the system: ringtones, notifications).
 */
final class AppAudio {
    static final int BUSES = 32;   // the HAL's ModulePipeWire::withAppBuses
    private static final java.util.concurrent.ExecutorService WORK = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "app-audio"); t.setDaemon(true); return t;
    });
    private static final android.media.audiopolicy.AudioPolicy[] POLICY = new android.media.audiopolicy.AudioPolicy[BUSES];
    private static final int[] UID = new int[BUSES];   // 0: free
    private static android.content.Context ctx;

    /** after the step audio (AudioService) of the list: the uid observer */
    static void start(android.content.Context c, com.android.server.am.ActivityManagerService ams) {
        ctx = c;
        ams.registerUidObserver(new android.app.IUidObserver.Stub() {
            @Override public void onUidStateChanged(int uid, int procState, long seq, int capability) {
                if (android.os.UserHandle.isApp(uid)) WORK.execute(() -> assign(uid));
            }
            @Override public void onUidGone(int uid, boolean disabled) {
                if (android.os.UserHandle.isApp(uid)) WORK.execute(() -> release(uid));
            }
            @Override public void onUidActive(int uid) {}
            @Override public void onUidIdle(int uid, boolean disabled) {}
            @Override public void onUidCachedChanged(int uid, boolean cached) {}
            @Override public void onUidProcAdjChanged(int uid, int adj) {}
        }, android.app.ActivityManager.UID_OBSERVER_PROCSTATE | android.app.ActivityManager.UID_OBSERVER_GONE,
                android.app.ActivityManager.PROCESS_STATE_UNKNOWN, "android");
        // an AudioManager of its own: each has one such callback
        new android.media.AudioManager(c).setAudioServerStateCallback(WORK, new android.media.AudioManager.AudioServerStateCallback() {
            @Override public void onAudioServerUp() { restore(); }
        });
    }

    /** the new HAL process learns the apps of the buses in use */
    private static void restore() {
        android.media.AudioManager am = ctx.getSystemService(android.media.AudioManager.class);
        for (int i = 0; i < BUSES; i++) if (UID[i] != 0) {
            am.setParameters("ahl_app_bus" + i + "=" + UID[i]);
            D.log("app audio: uid " + UID[i] + " on bus" + i + " again");
        }
    }

    private static void assign(int uid) {
        int free = -1;
        for (int i = BUSES - 1; i >= 0; i--) {
            if (UID[i] == uid) return;
            if (UID[i] == 0) free = i;
        }
        if (free < 0) { D.log("app audio: no free bus for uid " + uid + ", it plays on the shared output"); return; }
        String bus = "bus" + free;
        android.media.AudioManager am = ctx.getSystemService(android.media.AudioManager.class);
        am.setParameters("ahl_app_" + bus + "=" + uid);
        try {
            android.media.audiopolicy.AudioMixingRule rule = new android.media.audiopolicy.AudioMixingRule.Builder()
                    .addMixRule(android.media.audiopolicy.AudioMixingRule.RULE_MATCH_UID, uid).build();
            // linear PCM as the bus' mix port (the primary output's profiles): APM matches a mix of a mixed output only for a
            // PCM format (AudioPolicyMixCollection::mixMatch); AudioMix' own default has no encoding
            int rate = android.media.AudioSystem.getPrimaryOutputSamplingRate();
            android.media.AudioFormat format = new android.media.AudioFormat.Builder()
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate > 0 ? rate : 44100)
                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_STEREO).build();
            android.media.audiopolicy.AudioMix mix = new android.media.audiopolicy.AudioMix.Builder(rule).setFormat(format)
                    .setRouteFlags(android.media.audiopolicy.AudioMix.ROUTE_FLAG_RENDER)
                    .setDevice(android.media.AudioSystem.DEVICE_OUT_BUS, bus).build();
            android.media.audiopolicy.AudioPolicy p = new android.media.audiopolicy.AudioPolicy.Builder(ctx).addMix(mix).build();
            int r = am.registerAudioPolicy(p);
            if (r != android.media.AudioManager.SUCCESS) { D.log("app audio: uid " + uid + " on " + bus + ": registerAudioPolicy " + r); return; }
            POLICY[free] = p; UID[free] = uid;
            D.log("app audio: uid " + uid + " on " + bus);
        } catch (RuntimeException e) { D.log("app audio: uid " + uid + " on " + bus + ": " + e); }
    }

    private static void release(int uid) {
        for (int i = 0; i < BUSES; i++) if (UID[i] == uid) {
            ctx.getSystemService(android.media.AudioManager.class).unregisterAudioPolicy(POLICY[i]);
            POLICY[i] = null; UID[i] = 0;
            D.log("app audio: uid " + uid + " gone, bus" + i + " free");
        }
    }
}
