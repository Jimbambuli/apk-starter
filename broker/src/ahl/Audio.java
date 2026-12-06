package ahl;

import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.IAudioFocusDispatcher;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * AudioService ("audio"): the policy side only. Sound itself goes from each app process straight to the desktop's sound
 * server (broker/jni/audio_jni.c, where Android's client library talks to AudioFlinger), so mixing, routing and the
 * device volume are the desktop's. Here: stream volume indices (AudioService MIN/MAX_STREAM_VOLUME, defaults of
 * AudioSystem.DEFAULT_STREAM_VOLUME) kept per stream and reported back, not applied to the samples; audio focus as a
 * stack like MediaFocusControl (a new holder makes the previous one lose focus: LOSS, LOSS_TRANSIENT or
 * LOSS_TRANSIENT_CAN_DUCK; abandoning gives it back with GAIN); players and their playback configurations (PlaybackActivityMonitor;
 * recorder ids only, recording configurations are not built); the audio mode of its owner. Ringer mode (below), no sound effects (navigation-repeat and
 * home sounds off as without the config_*SoundEffect overlays).
 */
final class Audio extends android.media.IAudioService.Stub {
    static final int[] MAX = {5, 7, 7, 15, 7, 7, 15, 7, 15, 15, 15, 15}, MIN = {1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 1, 0};
    final int[] index = {4, 7, 5, 5, 6, 5, 7, 7, 5, 5, 5, 5};
    final AtomicInteger ids = new AtomicInteger(1);

    static final class Focus { IAudioFocusDispatcher fd; String client, pkg; int gain, uid; IBinder cb; }
    final List<Focus> stack = new ArrayList<>();   // top = last

    Audio() { super(Broker.ENF); }
    static final int RECORDING = IBinder.LAST_CALL_TRANSACTION - 10;   // from the app processes' ahl.Recordings
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        if (code == RECORDING) { d.enforceInterface("android.media.IAudioService"); recording(d); return true; }
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    static int stream(int s) {
        if (s < 0 || s >= MAX.length) throw new IllegalArgumentException("Bad stream type " + s);
        return s;
    }
    /** AudioService.getStreamTypeAlias (@EnforcePermission MODIFY_AUDIO_SETTINGS_PRIVILEGED): the indices here are kept per
     *  stream and none follows another's, so each stream is its own alias. */
    public int getStreamTypeAlias(int s) {
        if (Am.checkComponentPermission(android.Manifest.permission.MODIFY_AUDIO_SETTINGS_PRIVILEGED, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("Access denied, requires: android.permission.MODIFY_AUDIO_SETTINGS_PRIVILEGED");
        return stream(s);
    }
    /** AudioService runs these after its handler's queue; here every change is done within the call, nothing waits. */
    public void waitForAudioHandlerBarrier() {}
    public void permissionUpdateBarrier() {}
    public void playSoundEffect(int effect, int user) { Broker.who("audio.playSoundEffect"); }
    public void playSoundEffectVolume(int effect, float volume) { Broker.who("audio.playSoundEffectVolume"); }
    public boolean areNavigationRepeatSoundEffectsEnabled() { return false; }
    public boolean isHomeSoundEffectEnabled() { return false; }

    // players and their state as PlaybackActivityMonitor: AudioPlaybackConfiguration per player, its changes to the
    // playback callbacks (apps: anonymized, active players only)
    final java.util.Map<Integer, android.media.AudioPlaybackConfiguration> players = new java.util.HashMap<>();
    final android.os.RemoteCallbackList<android.media.IPlaybackConfigDispatcher> playbackCbs = new android.os.RemoteCallbackList<>();
    final java.util.Map<Integer, Integer> capturePolicy = new java.util.HashMap<>();   // uid -> AudioAttributes.ALLOW_CAPTURE_BY_*

    public int trackPlayer(android.media.PlayerBase.PlayerIdCard pic) {
        Broker.who("audio.trackPlayer");
        int piid = ids.getAndIncrement();
        android.media.AudioPlaybackConfiguration apc = new android.media.AudioPlaybackConfiguration(pic, piid, Binder.getCallingUid(), Binder.getCallingPid());
        apc.init();
        synchronized (players) { players.put(piid, apc); }
        return piid;
    }
    android.media.AudioPlaybackConfiguration player(int piid) {   // checkConfigurationCaller: only the player's own uid
        android.media.AudioPlaybackConfiguration apc = players.get(piid);
        return apc != null && (apc.getClientUid() == Binder.getCallingUid() || Binder.getCallingUid() == android.os.Process.SYSTEM_UID) ? apc : null;
    }
    public void playerAttributes(int piid, AudioAttributes a) {
        boolean change;
        synchronized (players) { android.media.AudioPlaybackConfiguration apc = player(piid); change = apc != null && apc.handleAudioAttributesEvent(a); }
        if (change) dispatchPlayback();
    }
    public void playerEvent(int piid, int event, int[] values) {
        if (event == android.media.AudioPlaybackConfiguration.PLAYER_UPDATE_PORT_ID) return;
        boolean change;
        synchronized (players) {
            android.media.AudioPlaybackConfiguration apc = player(piid);
            change = apc != null && (apc.getPlayerType() != android.media.AudioPlaybackConfiguration.PLAYER_TYPE_JAM_SOUNDPOOL
                    || event == android.media.AudioPlaybackConfiguration.PLAYER_STATE_RELEASED) && apc.handleStateEvent(event, values);
        }
        if (change) dispatchPlayback();
    }
    public void releasePlayer(int piid) {
        boolean change;
        synchronized (players) {
            android.media.AudioPlaybackConfiguration apc = player(piid);
            if (apc != null) players.remove(piid);
            change = apc != null && apc.handleStateEvent(android.media.AudioPlaybackConfiguration.PLAYER_STATE_RELEASED,
                    android.media.AudioPlaybackConfiguration.PLAYER_DEVICEIDS_INVALID);
        }
        if (change) dispatchPlayback();
    }
    List<android.media.AudioPlaybackConfiguration> activePublic() {
        List<android.media.AudioPlaybackConfiguration> l = new ArrayList<>();
        synchronized (players) { for (android.media.AudioPlaybackConfiguration c : players.values()) if (c.isActive()) l.add(android.media.AudioPlaybackConfiguration.anonymizedCopy(c)); }
        return l;
    }
    void dispatchPlayback() {
        List<android.media.AudioPlaybackConfiguration> l = activePublic();
        int n = playbackCbs.beginBroadcast();
        for (int i = 0; i < n; i++) try { playbackCbs.getBroadcastItem(i).dispatchPlaybackConfigChange(l, false); } catch (RemoteException e) {}
        playbackCbs.finishBroadcast();
    }
    /** AudioPlayerStateMonitor.isPlaybackActive: a player of uid is active. */
    boolean playing(int uid) {
        synchronized (players) { for (android.media.AudioPlaybackConfiguration c : players.values()) if (c.getClientUid() == uid && c.isActive()) return true; }
        return false;
    }
    public void registerPlaybackCallback(android.media.IPlaybackConfigDispatcher cb) { playbackCbs.register(cb); }
    public void unregisterPlaybackCallback(android.media.IPlaybackConfigDispatcher cb) { playbackCbs.unregister(cb); }
    /** AudioService.getActivePlaybackConfigurations for an app (no MODIFY_AUDIO_ROUTING): the active players, anonymized. */
    public List<android.media.AudioPlaybackConfiguration> getActivePlaybackConfigurations() { return activePublic(); }
    /** AudioService.setAllowedCapturePolicy: kept for the caller's uid (no app captures another's playback here). */
    public int setAllowedCapturePolicy(int policy) {
        if (policy < AudioAttributes.ALLOW_CAPTURE_BY_ALL || policy > AudioAttributes.ALLOW_CAPTURE_BY_NONE)
            throw new IllegalArgumentException("Invalid capture policy " + policy);
        synchronized (capturePolicy) { capturePolicy.put(Binder.getCallingUid(), policy); }
        return AudioManager.SUCCESS;
    }
    public int getAllowedCapturePolicy() {
        synchronized (capturePolicy) { return capturePolicy.getOrDefault(Binder.getCallingUid(), AudioAttributes.ALLOW_CAPTURE_BY_ALL); }
    }
    // recording configurations as RecordingActivityMonitor: each AudioRecord's session from its process (ahl.Recordings,
    // in AudioPolicyService's place), the active ones to the callbacks (apps without MODIFY_AUDIO_ROUTING: anonymized)
    static final class Rec { IBinder token; int pid, port; android.media.AudioRecordingConfiguration config; boolean active; }
    final List<Rec> recs = new ArrayList<>();
    final android.os.RemoteCallbackList<android.media.IRecordingConfigDispatcher> recordingCbs = new android.os.RemoteCallbackList<>();
    void recording(Parcel d) {
        IBinder token = d.readStrongBinder();
        int pid = Binder.getCallingPid(), uid = Binder.getCallingUid(), port = d.readInt(), event = d.readInt();
        synchronized (recs) {
            Rec c = null;
            for (Rec x : recs) if (x.pid == pid && x.port == port) c = x;
            if (event == 0) {   // RECORD_CONFIG_EVENT_START
                int session = d.readInt(), source = d.readInt(), enc = d.readInt(), mask = d.readInt(), rate = d.readInt();
                String pkg = d.readString();
                android.media.AudioFormat fmt = new android.media.AudioFormat.Builder().setEncoding(enc).setChannelMask(mask).setSampleRate(rate).build();
                if (c == null) {
                    Rec n = c = new Rec(); c.token = token; c.pid = pid; c.port = port;
                    try { token.linkToDeath(() -> { synchronized (recs) { recs.removeIf(x -> x.pid == n.pid); } dispatchRecording(); }, 0); } catch (RemoteException e) { return; }
                    recs.add(c);
                }
                c.config = new android.media.AudioRecordingConfiguration(uid, session, source, fmt, fmt, android.media.AudioManager.ERROR /* no patch */, pkg == null ? "" : pkg,
                        port, false, source, new android.media.audiofx.AudioEffect.Descriptor[0], new android.media.audiofx.AudioEffect.Descriptor[0]);
                c.active = true;
            } else if (c == null) return;
            else if (event == 1) c.active = false;   // STOP
            else recs.remove(c);                      // RELEASE
        }
        dispatchRecording();
    }
    List<android.media.AudioRecordingConfiguration> activeRecordings(boolean privileged) {
        List<android.media.AudioRecordingConfiguration> l = new ArrayList<>();
        synchronized (recs) { for (Rec c : recs) if (c.active) l.add(privileged ? c.config : android.media.AudioRecordingConfiguration.anonymizedCopy(c.config)); }
        return l;
    }
    void dispatchRecording() {
        List<android.media.AudioRecordingConfiguration> all = activeRecordings(true), pub = activeRecordings(false);
        synchronized (recordingCbs) {
            int n = recordingCbs.beginBroadcast();
            for (int i = 0; i < n; i++) try { recordingCbs.getBroadcastItem(i).dispatchRecordingConfigChange((Boolean) recordingCbs.getBroadcastCookie(i) ? all : pub); } catch (RemoteException e) {}
            recordingCbs.finishBroadcast();
        }
    }
    public void registerRecordingCallback(android.media.IRecordingConfigDispatcher cb) {
        if (cb != null) recordingCbs.register(cb, granted(android.Manifest.permission.MODIFY_AUDIO_ROUTING, Binder.getCallingUid()));
    }
    public void unregisterRecordingCallback(android.media.IRecordingConfigDispatcher cb) { if (cb != null) recordingCbs.unregister(cb); }
    public List<android.media.AudioRecordingConfiguration> getActiveRecordingConfigurations() {
        int uid = Binder.getCallingUid();
        return activeRecordings(uid == android.os.Process.SYSTEM_UID || granted(android.Manifest.permission.MODIFY_AUDIO_ROUTING, uid));
    }

    /** Dynamic audio policies as AudioService.registerAudioPolicy (isPolicyRegisterAllowed: MODIFY_AUDIO_ROUTING, or for a
     *  loopback mix a current MediaProjection that may project audio; privileged media capture: CAPTURE_MEDIA_OUTPUT or
     *  CAPTURE_AUDIO_OUTPUT; voice communication capture: CAPTURE_VOICE_COMMUNICATION_OUTPUT; call redirection:
     *  CALL_AUDIO_INTERCEPTION). The sound server has no dynamic mixes: a policy whose mixes capture or render (loopback,
     *  render) cannot be set up there and is refused (null, as when AudioSystem.registerPolicyMixes fails); one without
     *  mixes (focus policy, volume controller) is registered and kept until unregistered or its process dies. */
    final java.util.Map<IBinder, String> policies = new java.util.HashMap<>();
    public String registerAudioPolicy(android.media.audiopolicy.AudioPolicyConfig config, android.media.audiopolicy.IAudioPolicyCallback pcb, boolean focusListener,
            boolean focusPolicy, boolean testFocusPolicy, boolean volumeController, android.media.projection.IMediaProjection projection,
            android.content.AttributionSource src) {
        java.util.Objects.requireNonNull(src);
        if (!policyAllowed(config, focusPolicy || testFocusPolicy || focusListener, volumeController, projection)) {
            D.log("broker: audio policy of uid " + Binder.getCallingUid() + " refused: needs a system permission or a MediaProjection that can project audio");
            return null;
        }
        if (!config.getMixes().isEmpty()) { D.log("broker: audio policy with mixes: not available (the sound server has no dynamic mixes)"); return null; }
        IBinder b = pcb.asBinder();
        synchronized (policies) {
            if (policies.containsKey(b)) return null;   // cannot re-register
            try { b.linkToDeath(() -> { synchronized (policies) { policies.remove(b); } }, 0); } catch (RemoteException e) { return null; }
            String id = "ahl_policy:" + b.hashCode() + ":" + ids.getAndIncrement();   // AudioPolicyProxy.getRegistrationId: unique per policy
            policies.put(b, id);
            return id;
        }
    }
    boolean policyAllowed(android.media.audiopolicy.AudioPolicyConfig config, boolean focus, boolean volume, android.media.projection.IMediaProjection projection) {
        int uid = Binder.getCallingUid();
        boolean projectionNeeded = false, capture = false, routing = focus || volume || config.getMixes().isEmpty(), redirect = false, voice = false;
        for (android.media.audiopolicy.AudioMix m : config.getMixes()) {
            if (m.getRule().allowPrivilegedMediaPlaybackCapture()) {
                if (m.canBeUsedForPrivilegedMediaCapture(m.getFormat()) != null) return false;
                capture = true;
            }
            boolean vc = m.containsMatchAttributeRuleForUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION);
            if (vc && m.getRouteFlags() == android.media.audiopolicy.AudioMix.ROUTE_FLAG_LOOP_BACK_RENDER) voice = true;
            if (m.getRouteFlags() == android.media.audiopolicy.AudioMix.ROUTE_FLAG_LOOP_BACK_RENDER && projection != null) projectionNeeded = true;
            else if (m.isForCallRedirection()) redirect = true;
            else if (vc) routing = true;
        }
        if (capture && !granted(android.Manifest.permission.CAPTURE_MEDIA_OUTPUT, uid) && !granted(android.Manifest.permission.CAPTURE_AUDIO_OUTPUT, uid)) return false;
        if (voice && !granted(android.Manifest.permission.CAPTURE_VOICE_COMMUNICATION_OUTPUT, uid)) return false;
        if (projectionNeeded && !canProjectAudio(projection)) return false;
        if (routing && !granted(android.Manifest.permission.MODIFY_AUDIO_ROUTING, uid)) return false;
        return !redirect || granted(android.Manifest.permission.CALL_AUDIO_INTERCEPTION, uid);
    }
    static boolean canProjectAudio(android.media.projection.IMediaProjection p) {
        if (p == null) return false;
        long id = Binder.clearCallingIdentity();
        try {
            android.media.projection.IMediaProjectionManager m = android.media.projection.IMediaProjectionManager.Stub.asInterface(Broker.service("media_projection"));
            return m != null && m.isCurrentProjection(p) && p.canProjectAudio();
        } catch (RemoteException e) { return false; }
        finally { Binder.restoreCallingIdentity(id); }
    }
    public void unregisterAudioPolicyAsync(android.media.audiopolicy.IAudioPolicyCallback pcb) { unregisterAudioPolicy(pcb); }
    public void unregisterAudioPolicy(android.media.audiopolicy.IAudioPolicyCallback pcb) {
        if (pcb == null) return;
        synchronized (policies) { policies.remove(pcb.asBinder()); }
    }

    public int trackRecorder(IBinder recorder) { Broker.who("audio.trackRecorder"); return ids.getAndIncrement(); }
    public void recorderEvent(int riid, int event) {}
    public void releaseRecorder(int riid) {}
    public void playerSessionId(int piid, int session) {}
    public void portEvent(int port, int event, android.os.PersistableBundle extras) {}

    public synchronized int getStreamVolume(int s) { return index[stream(s)]; }
    public int getStreamMinVolume(int s) { return MIN[stream(s)]; }
    public int getStreamMaxVolume(int s) { return MAX[stream(s)]; }
    public synchronized int getLastAudibleStreamVolume(int s) { return index[stream(s)]; }
    public void setStreamVolume(int s, int i, int flags, String pkg) { setStreamVolumeWithAttribution(s, i, flags, pkg, null); }
    public void setStreamVolumeWithAttribution(int s, int i, int flags, String pkg, String tag) {
        if (s == AudioManager.STREAM_ACCESSIBILITY && !canChangeAccessibilityVolume()) return;
        int old, now;
        synchronized (this) {
            old = index[stream(s)];
            now = index[s] = Math.max(MIN[s], Math.min(MAX[s], i));
        }
        D.log("broker: audio volume stream " + s + " = " + now + "/" + MAX[s] + " from uid " + Binder.getCallingUid());
        if (now != old) volumeChanged(s, old, now);
    }
    /** AudioService.canChangeAccessibilityVolume: CHANGE_ACCESSIBILITY_VOLUME, or the uid of a bound accessibility service */
    private static boolean canChangeAccessibilityVolume() {
        int uid = Binder.getCallingUid();
        return Am.checkComponentPermission(android.Manifest.permission.CHANGE_ACCESSIBILITY_VOLUME, Binder.getCallingPid(), uid, -1, -1, true)
                == android.content.pm.PackageManager.PERMISSION_GRANTED || Accessibility.serviceUids().contains(uid);
    }
    /** VolumeStreamState.setIndex: a changed index goes to all registered receivers as VOLUME_CHANGED_ACTION (sendBroadcastToAll:
     *  REGISTERED_ONLY_BEFORE_BOOT, FOREGROUND, no permission). Each stream is its own alias here. AOSP's delivery group
     *  options (only the most recent per stream) only drop stale ones of a queue; this broker's queue has no such policy. */
    void volumeChanged(int s, int old, int now) {
        BroadcastQueue.system(new android.content.Intent(AudioManager.VOLUME_CHANGED_ACTION)
                .putExtra(AudioManager.EXTRA_VOLUME_STREAM_TYPE, s).putExtra(AudioManager.EXTRA_VOLUME_STREAM_VALUE, now)
                .putExtra(AudioManager.EXTRA_PREV_VOLUME_STREAM_VALUE, old).putExtra(AudioManager.EXTRA_VOLUME_STREAM_TYPE_ALIAS, s)
                .addFlags(android.content.Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT | android.content.Intent.FLAG_RECEIVER_FOREGROUND), false, 0);
    }
    public void adjustStreamVolume(int s, int dir, int flags, String pkg) { adjustStreamVolumeWithAttribution(s, dir, flags, pkg, null); }
    public void adjustStreamVolumeWithAttribution(int s, int dir, int flags, String pkg, String tag) {
        if (dir == AudioManager.ADJUST_RAISE || dir == AudioManager.ADJUST_LOWER) setStreamVolumeWithAttribution(s, getStreamVolume(s) + dir, flags, pkg, tag);
    }
    public void adjustSuggestedStreamVolume(int dir, int s, int flags) {
        adjustStreamVolumeWithAttribution(s == AudioManager.USE_DEFAULT_STREAM_TYPE ? AudioManager.STREAM_MUSIC : s, dir, flags, null, null);
    }
    public boolean isStreamMute(int s) { return false; }
    public boolean isMasterMute() { return false; }
    public boolean isStreamAffectedByMute(int s) { return true; }
    /**
     * Ringer mode as AudioService.setRingerMode with fixed volume off and no RingerModeDelegate (here DND does not follow the
     * ringer, see Services.Notifications): the external mode the apps set and the internal one follow each other, VIBRATE
     * is SILENT without a vibrator, the internal mode is kept in Settings.Global.MODE_RINGER; each change is told as
     * AOSP's sticky RINGER_MODE_CHANGED_ACTION / INTERNAL_RINGER_MODE_CHANGED_ACTION. Not here: the muting of the ring and
     * notification streams in SILENT (isStreamMute) and the HardeningEnforcer (its volume methods are not blocked).
     */
    private int ringerExternal = -1, ringerInternal = -1;
    private synchronized void ringerLoad() {
        if (ringerInternal >= 0) return;
        String v = Am.settings.table(0, "global").getProperty(android.provider.Settings.Global.MODE_RINGER);
        int m = AudioManager.RINGER_MODE_NORMAL;
        try { if (v != null && isValidRingerMode(Integer.parseInt(v))) m = Integer.parseInt(v); } catch (NumberFormatException e) { }
        ringerInternal = ringerExternal = m;
    }
    public synchronized int getRingerModeExternal() { ringerLoad(); return ringerExternal; }
    public synchronized int getRingerModeInternal() { ringerLoad(); return ringerInternal; }
    /** AudioService.setRingerModeExternal: a caller targeting N or later needs DND access to go into or out of SILENT. */
    public void setRingerModeExternal(int mode, String caller) {
        int ext = getRingerModeExternal();
        boolean zen = ext == AudioManager.RINGER_MODE_SILENT ? mode != AudioManager.RINGER_MODE_SILENT : mode == AudioManager.RINGER_MODE_SILENT;   // wouldToggleZenMode
        Pm.Pkg k = caller == null ? null : Broker.pm.byName.get(caller);
        boolean nPlus = k == null || k.p.applicationInfo.targetSdkVersion >= android.os.Build.VERSION_CODES.N;   // isAndroidNPlus
        if (nPlus && zen && !((Services.Notifications) Broker.SERVICES.get("notification")).policyAccess.contains(caller))
            throw new SecurityException("Not allowed to change Do Not Disturb state");
        setRingerMode(mode, caller, true);
    }
    public void setRingerModeInternal(int mode, String caller) {
        if (!granted(android.Manifest.permission.STATUS_BAR_SERVICE, Binder.getCallingUid()))   // enforceVolumeController
            throw new SecurityException("Only SystemUI can setRingerModeInternal");
        setRingerMode(mode, caller, false);
    }
    private void setRingerMode(int mode, String caller, boolean external) {
        if (caller == null || caller.length() == 0) throw new IllegalArgumentException("Bad caller: " + caller);
        if (!isValidRingerMode(mode)) throw new IllegalArgumentException("Bad ringer mode " + mode);
        if (mode == AudioManager.RINGER_MODE_VIBRATE && Vibrations.Manager.device() < 0) mode = AudioManager.RINGER_MODE_SILENT;
        boolean ext, in;
        synchronized (this) {
            ringerLoad();
            ext = ringerExternal != mode; in = ringerInternal != mode;
            ringerExternal = ringerInternal = mode;
        }
        long id = Binder.clearCallingIdentity();
        try {
            if (in) {
                Am.settings.put("global", 0, android.provider.Settings.Global.MODE_RINGER, String.valueOf(mode));
                ringerChanged(AudioManager.INTERNAL_RINGER_MODE_CHANGED_ACTION, mode);
            }
            if (ext) ringerChanged(AudioManager.RINGER_MODE_CHANGED_ACTION, mode);
        } finally { Binder.restoreCallingIdentity(id); }
        D.log("broker: audio ringer mode " + (external ? "external" : "internal") + " " + mode + ", caller " + caller);
    }
    /** AudioService.broadcastRingerMode */
    private static void ringerChanged(String action, int mode) {
        BroadcastQueue.system(new android.content.Intent(action).putExtra(AudioManager.EXTRA_RINGER_MODE, mode)
                .addFlags(android.content.Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT | android.content.Intent.FLAG_RECEIVER_REPLACE_PENDING), true, 0);
    }
    /** Audio mode as AudioService.setMode: MODIFY_AUDIO_SETTINGS, IN_CALL/CALL_REDIRECT/COMMUNICATION_REDIRECT only with
     *  MODIFY_PHONE_STATE (else ignored), the last requester of a mode other than NORMAL owns it until it sets NORMAL or
     *  dies. Routing stays the desktop's. */
    static final class ModeOwner { IBinder cb; int mode, uid; }
    final List<ModeOwner> modes = new ArrayList<>();
    public void setMode(int mode, IBinder cb, String pkg) {
        int uid = Binder.getCallingUid();
        if (!granted(android.Manifest.permission.MODIFY_AUDIO_SETTINGS, uid) || cb == null) return;
        if (mode < AudioManager.MODE_CURRENT || mode >= android.media.AudioSystem.NUM_MODES) return;
        if (mode == AudioManager.MODE_CURRENT) mode = getMode();
        if (mode == AudioManager.MODE_CALL_SCREENING) return;   // isCallScreeningModeSupported: false
        if ((mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_CALL_REDIRECT || mode == AudioManager.MODE_COMMUNICATION_REDIRECT)
                && !granted(android.Manifest.permission.MODIFY_PHONE_STATE, uid)) return;
        int before = getMode();
        synchronized (modes) {
            modes.removeIf(o -> o.cb == cb);
            if (mode != AudioManager.MODE_NORMAL) {
                ModeOwner o = new ModeOwner(); o.cb = cb; o.mode = mode; o.uid = uid;
                try { cb.linkToDeath(() -> { synchronized (modes) { modes.remove(o); } }, 0); modes.add(o); } catch (RemoteException e) {}
            }
        }
        D.log("broker: audio mode " + getMode() + " (asked " + mode + " by uid " + uid + ")");
        if (getMode() != before) dispatch(modeDispatchers, x -> x.dispatchAudioModeChanged(getMode()));
    }
    /** AudioManager.addOnModeChangedListener: told the new mode when it changes (AudioService.sendMsg MSG_DISPATCH_AUDIO_MODE). */
    final android.os.RemoteCallbackList<android.media.IAudioModeDispatcher> modeDispatchers = new android.os.RemoteCallbackList<>();
    public void registerModeDispatcher(android.media.IAudioModeDispatcher d) { modeDispatchers.register(d); }
    public void unregisterModeDispatcher(android.media.IAudioModeDispatcher d) { modeDispatchers.unregister(d); }
    interface Call<T> { void to(T t) throws RemoteException; }
    static <T extends android.os.IInterface> void dispatch(android.os.RemoteCallbackList<T> l, Call<T> c) {
        synchronized (l) {
            for (int i = l.beginBroadcast() - 1; i >= 0; i--) try { c.to(l.getBroadcastItem(i)); } catch (RemoteException e) {}
            l.finishBroadcast();
        }
    }
    public int getMode() { synchronized (modes) { return modes.isEmpty() ? AudioManager.MODE_NORMAL : modes.get(modes.size() - 1).mode; } }
    static boolean granted(String p, int uid) { return Am.checkComponentPermission(p, -1, uid, 0, -1, true) == android.content.pm.PackageManager.PERMISSION_GRANTED; }
    /** Microphone mute as AudioService (setMicrophoneMute: MODIFY_AUDIO_SETTINGS; ACTION_MICROPHONE_MUTE_CHANGED on a change).
     *  AudioSystem.muteMicrophone's part: every app's record streams are muted in the sound server (Pulse.check). */
    static volatile boolean micMuted;
    public boolean isMicrophoneMuted() { return micMuted; }
    public void setMicrophoneMute(boolean on, String pkg, int userId, String tag) {
        if (!granted(android.Manifest.permission.MODIFY_AUDIO_SETTINGS, Binder.getCallingUid()) || micMuted == on) return;
        micMuted = on;
        Pulse.recording();
        long id = Binder.clearCallingIdentity();
        try { BroadcastQueue.system(new android.content.Intent(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED).setFlags(android.content.Intent.FLAG_RECEIVER_REGISTERED_ONLY), false, 0); }
        finally { Binder.restoreCallingIdentity(id); }
    }
    /** Preferred devices of product strategies: none is set here, so the listeners are never told. */
    final android.os.RemoteCallbackList<android.media.IStrategyPreferredDevicesDispatcher> strategyDispatchers = new android.os.RemoteCallbackList<>();
    public void registerStrategyPreferredDevicesDispatcher(android.media.IStrategyPreferredDevicesDispatcher d) { strategyDispatchers.register(d); }
    public void unregisterStrategyPreferredDevicesDispatcher(android.media.IStrategyPreferredDevicesDispatcher d) { strategyDispatchers.unregister(d); }
    /** AudioService.shouldNotificationSoundPlay (QUERY_AUDIO_STATE): not when the stream of the attributes is at volume 0, nor
     *  while the owner of GAIN_TRANSIENT_EXCLUSIVE focus is recording (MediaFocusControl.getExclusiveFocusOwnerUid). */
    public boolean shouldNotificationSoundPlay(AudioAttributes aa) {
        if (!granted(android.Manifest.permission.QUERY_AUDIO_STATE, Binder.getCallingUid())) throw new SecurityException("Requires QUERY_AUDIO_STATE");
        java.util.Objects.requireNonNull(aa);
        if (getStreamVolume(AudioAttributes.toLegacyStreamType(aa)) == 0) return false;
        int owner;
        synchronized (stack) { owner = stack.isEmpty() || stack.get(stack.size() - 1).gain != AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE ? -1 : stack.get(stack.size() - 1).uid; }
        if (owner == -1) return true;
        synchronized (recs) { for (Rec c : recs) if (c.active && c.config.getClientUid() == owner) return false; }
        return true;
    }
    /** AudioManager.adjustVolume: no media session takes it (MediaSessionService.dispatchAdjustVolume), the default stream. */
    public void adjustVolume(int dir, int flags) { adjustSuggestedStreamVolume(dir, AudioManager.USE_DEFAULT_STREAM_TYPE, flags); }
    public boolean isValidRingerMode(int mode) { return mode >= AudioManager.RINGER_MODE_SILENT && mode <= AudioManager.RINGER_MODE_MAX; }
    /** The system's ringtone player: SystemUI's RingtonePlayer (AhlRingtonePlayer, aosp/vendor/ahl/ringtone) registers
     *  itself here (REMOTE_AUDIO_PLAYBACK). SystemUI runs from the boot on a device; here its service is bound on the
     *  first lookup and waited for (not on the main thread, which handles the binding). */
    private volatile android.media.IRingtonePlayer ringtonePlayer;
    private final java.util.concurrent.CountDownLatch ringtonePlayerSet = new java.util.concurrent.CountDownLatch(1);
    private boolean ringtonePlayerBound;
    public void setRingtonePlayer(android.media.IRingtonePlayer player) {
        if (!granted(android.Manifest.permission.REMOTE_AUDIO_PLAYBACK, Binder.getCallingUid())) throw new SecurityException("Requires REMOTE_AUDIO_PLAYBACK");
        ringtonePlayer = player;
        ringtonePlayerSet.countDown();
    }
    public android.media.IRingtonePlayer getRingtonePlayer() {
        if (ringtonePlayer == null && bindRingtonePlayer() && android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            try { ringtonePlayerSet.await(RINGTONE_PLAYER_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        return ringtonePlayer;
    }
    private static final long RINGTONE_PLAYER_WAIT_MS = 10_000;
    private static final android.content.ComponentName RINGTONE_PLAYER = new android.content.ComponentName("io.github.jimbambuli.ahl.ringtoneplayer",
            "io.github.jimbambuli.ahl.ringtoneplayer.RingtonePlayerService");
    private synchronized boolean bindRingtonePlayer() {
        if (ringtonePlayerBound) return true;
        long id = Binder.clearCallingIdentity();
        try {
            ringtonePlayerBound = Broker.context.bindServiceAsUser(new android.content.Intent().setComponent(RINGTONE_PLAYER), new android.content.ServiceConnection() {
                @Override public void onServiceConnected(android.content.ComponentName n, IBinder b) {}
                @Override public void onServiceDisconnected(android.content.ComponentName n) { ringtonePlayer = null; }   // rebinds by itself
            }, android.content.Context.BIND_IMPORTANT | android.content.Context.BIND_FOREGROUND_SERVICE | android.content.Context.BIND_AUTO_CREATE, android.os.UserHandle.SYSTEM);
        } finally { Binder.restoreCallingIdentity(id); }
        if (!ringtonePlayerBound) D.log("broker: audio: " + RINGTONE_PLAYER.flattenToShortString() + " not found");
        return ringtonePlayerBound;
    }
    /** AudioManager.ENCODED_SURROUND_OUTPUT setting in its default (auto). */
    public int getEncodedSurroundMode(int targetSdk) { return AudioManager.ENCODED_SURROUND_OUTPUT_AUTO; }
    // Spatializer as SpatializerHelper on a device without one (no spatializer effect, no head tracker)
    public boolean isSpatializerAvailable() { return false; }
    public boolean isSpatializerEnabled() { return false; }
    public boolean canBeSpatialized(AudioAttributes aa, android.media.AudioFormat af) { return false; }
    public int getSpatializerImmersiveAudioLevel() { return android.media.Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE; }
    public boolean isHeadTrackerAvailable() { return false; }
    /** AudioDeviceBroker.startWatchingRoutes: the current routes (the desktop's output: main type speaker, no Bluetooth
     *  route); they do not change here, so the observer is never called. */
    final android.os.RemoteCallbackList<android.media.IAudioRoutesObserver> routeObservers = new android.os.RemoteCallbackList<>();
    public android.media.AudioRoutesInfo startWatchingRoutes(android.media.IAudioRoutesObserver o) { routeObservers.register(o); return new android.media.AudioRoutesInfo(); }
    public List getSpatializedChannelMasks() { return new ArrayList<>(); }
    /** Listeners of the spatializer's state and of head tracker availability: neither changes without one, never called. */
    public void registerSpatializerCallback(android.media.ISpatializerCallback cb) {}
    public void unregisterSpatializerCallback(android.media.ISpatializerCallback cb) {}
    public void registerSpatializerHeadTrackerAvailableCallback(android.media.ISpatializerHeadTrackerAvailableCallback cb, boolean register) {}
    /** Communication route as AudioDeviceBroker: each requester (cb, until it asks again, clears or dies) is a route
     *  client for a device (setSpeakerphoneOn: the built-in speaker, MODIFY_AUDIO_SETTINGS; setCommunicationDevice: an
     *  output of AudioDeviceBroker.VALID_COMMUNICATION_DEVICE_TYPES; startBluetoothSco: Bluetooth SCO), the last one
     *  decides. Without a client the communication device is the earpiece, else the first valid output (AudioDeviceBroker
     *  .getCommunicationDevice). Changes go to the ICommunicationDeviceDispatchers and, for the speaker,
     *  ACTION_SPEAKERPHONE_STATE_CHANGED. The desktop's output stays the default sink (the server routes, not this). */
    static final class RouteClient { IBinder cb; int type; android.media.AudioDeviceInfo device; }   // type: AudioDeviceInfo.TYPE_*, 0 = none
    final List<RouteClient> routeClients = new ArrayList<>();
    final android.os.RemoteCallbackList<android.media.ICommunicationDeviceDispatcher> commDispatchers = new android.os.RemoteCallbackList<>();
    static final int[] COMM_TYPES = {android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET, android.media.AudioDeviceInfo.TYPE_USB_HEADSET, android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
        android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES, android.media.AudioDeviceInfo.TYPE_HEARING_AID, android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
        android.media.AudioDeviceInfo.TYPE_USB_DEVICE, android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER, android.media.AudioDeviceInfo.TYPE_LINE_ANALOG,
        android.media.AudioDeviceInfo.TYPE_HDMI, android.media.AudioDeviceInfo.TYPE_AUX_LINE, android.media.AudioDeviceInfo.TYPE_BUS};
    static boolean commDevice(android.media.AudioDeviceInfo d) {
        if (!d.isSink()) return false;
        for (int t : COMM_TYPES) if (d.getType() == t) return true;
        return false;
    }
    static List<android.media.AudioDeviceInfo> commDevices() {
        List<android.media.AudioDeviceInfo> l = new ArrayList<>();
        long id = Binder.clearCallingIdentity();
        try { for (android.media.AudioDeviceInfo d : AudioManager.getDevicesStatic(AudioManager.GET_DEVICES_OUTPUTS)) if (commDevice(d)) l.add(d); }
        finally { Binder.restoreCallingIdentity(id); }
        return l;
    }
    static android.media.AudioDeviceInfo ofType(List<android.media.AudioDeviceInfo> l, int type) {
        for (android.media.AudioDeviceInfo d : l) if (d.getType() == type) return d;
        return null;
    }
    android.media.AudioDeviceInfo commDevice() {
        List<android.media.AudioDeviceInfo> l = commDevices();
        RouteClient c;
        synchronized (routeClients) { c = routeClients.isEmpty() ? null : routeClients.get(routeClients.size() - 1); }
        android.media.AudioDeviceInfo d = c == null ? null : c.device != null ? c.device : ofType(l, c.type);
        if (d == null) d = ofType(l, android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE);
        return d != null ? d : l.isEmpty() ? null : l.get(0);
    }
    /** One client's request (device null with type 0: removed), then the notices of what changed. */
    void route(IBinder cb, int type, android.media.AudioDeviceInfo device) {
        boolean speaker = isSpeakerphoneOn();
        android.media.AudioDeviceInfo was = commDevice();
        synchronized (routeClients) {
            routeClients.removeIf(c -> c.cb == cb);
            if (type != 0) {
                RouteClient c = new RouteClient(); c.cb = cb; c.type = type; c.device = device;
                try {
                    cb.linkToDeath(() -> route(cb, 0, null), 0);
                    routeClients.add(c);
                } catch (RemoteException e) {}
            }
        }
        android.media.AudioDeviceInfo now = commDevice();
        if ((was == null ? 0 : was.getId()) != (now == null ? 0 : now.getId())) {
            int port = now == null ? 0 : now.getId();
            dispatch(commDispatchers, x -> x.dispatchCommunicationDeviceChanged(port));
        }
        if (speaker == isSpeakerphoneOn()) return;
        long id = Binder.clearCallingIdentity();
        try { BroadcastQueue.system(new android.content.Intent(AudioManager.ACTION_SPEAKERPHONE_STATE_CHANGED).setFlags(android.content.Intent.FLAG_RECEIVER_REGISTERED_ONLY), false, 0); }
        finally { Binder.restoreCallingIdentity(id); }
    }
    public void setSpeakerphoneOn(IBinder cb, boolean on, android.content.AttributionSource src) {
        if (src == null || cb == null || !granted(android.Manifest.permission.MODIFY_AUDIO_SETTINGS, Binder.getCallingUid())) return;
        route(cb, on ? android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER : 0, null);
    }
    /** AudioDeviceBroker.isSpeakerphoneOn: the communication device a client asked for is the speaker. */
    public boolean isSpeakerphoneOn() {
        synchronized (routeClients) { return !routeClients.isEmpty() && routeClients.get(routeClients.size() - 1).type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER; }
    }
    public int[] getAvailableCommunicationDeviceIds() { return commDevices().stream().mapToInt(android.media.AudioDeviceInfo::getId).toArray(); }
    public boolean setCommunicationDevice(IBinder cb, int portId, android.content.AttributionSource src) {
        if (src == null || cb == null) return false;
        android.media.AudioDeviceInfo d = null;
        if (portId != 0) {
            long id = Binder.clearCallingIdentity();
            try { d = AudioManager.getDeviceForPortId(portId, AudioManager.GET_DEVICES_OUTPUTS); } finally { Binder.restoreCallingIdentity(id); }
            if (d == null) { D.log("broker: audio: setCommunicationDevice: invalid portID " + portId); return false; }
            if (!commDevice(d)) throw new IllegalArgumentException(d.isSink() ? "invalid device type: " + d.getType() : "device must have sink role");
        }
        route(cb, d == null ? 0 : d.getType(), d);
        return true;
    }
    public int getCommunicationDevice() { android.media.AudioDeviceInfo d = commDevice(); return d == null ? 0 : d.getId(); }
    public void registerCommunicationDeviceDispatcher(android.media.ICommunicationDeviceDispatcher d) { if (d != null) commDispatchers.register(d); }
    public void unregisterCommunicationDeviceDispatcher(android.media.ICommunicationDeviceDispatcher d) { if (d != null) commDispatchers.unregister(d); }

    /** Bluetooth SCO as AudioDeviceBroker and BtHelper (MODIFY_AUDIO_SETTINGS): a request makes the client's communication
     *  device Bluetooth SCO; BtHelper.requestScoState announces CONNECTING and, with no headset whose SCO link it could
     *  open (the desktop's Bluetooth headsets are its sound devices, not driven from here), DISCONNECTED, and the client
     *  is removed again. ACTION_SCO_AUDIO_STATE_UPDATED is sticky, the state starts as ERROR (BtHelper). */
    int scoState = AudioManager.SCO_AUDIO_STATE_ERROR;
    boolean scoOnByApp;
    void scoBroadcast(int state) {
        int prev;
        synchronized (this) { if (state == scoState) return; prev = scoState; scoState = state; }
        long id = Binder.clearCallingIdentity();
        try {
            BroadcastQueue.system(new android.content.Intent(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED).putExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, state)
                    .putExtra(AudioManager.EXTRA_SCO_AUDIO_PREVIOUS_STATE, prev), true, 0);
        } finally { Binder.restoreCallingIdentity(id); }
    }
    public void startBluetoothSco(IBinder cb, int targetSdk, android.content.AttributionSource src) {
        if (src == null || cb == null || !granted(android.Manifest.permission.MODIFY_AUDIO_SETTINGS, Binder.getCallingUid())) return;
        scoBroadcast(AudioManager.SCO_AUDIO_STATE_CONNECTING);
        scoBroadcast(AudioManager.SCO_AUDIO_STATE_DISCONNECTED);   // requestScoState: no active headset device
    }
    public void stopBluetoothSco(IBinder cb, android.content.AttributionSource src) {
        if (src == null || cb == null || !granted(android.Manifest.permission.MODIFY_AUDIO_SETTINGS, Binder.getCallingUid())) return;
        boolean sco;
        synchronized (routeClients) { sco = routeClients.stream().anyMatch(c -> c.cb == cb && c.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO); }
        if (sco) route(cb, 0, null);
    }
    /** AudioService.setBluetoothScoOn: from an app only remembered (mBtScoOnByApp), isBluetoothScoOn reports it. */
    public void setBluetoothScoOn(boolean on) { if (granted(android.Manifest.permission.MODIFY_AUDIO_SETTINGS, Binder.getCallingUid())) scoOnByApp = on; }

    /** Product strategies of the audio policy engine (AudioSystem: audio_sys.c), MODIFY_AUDIO_ROUTING or MODIFY_AUDIO_SETTINGS_PRIVILEGED. */
    public List<android.media.audiopolicy.AudioProductStrategy> getAudioProductStrategies(boolean filterInternal) {
        int uid = Binder.getCallingUid();
        if (!granted(android.Manifest.permission.MODIFY_AUDIO_ROUTING, uid) && !granted(android.Manifest.permission.MODIFY_AUDIO_SETTINGS_PRIVILEGED, uid))
            throw new SecurityException("uid " + uid + " needs MODIFY_AUDIO_ROUTING or MODIFY_AUDIO_SETTINGS_PRIVILEGED");
        long id = Binder.clearCallingIdentity();
        try {
            ArrayList<android.media.audiopolicy.AudioProductStrategy> l = new ArrayList<>();   // AudioSystemAdapter.getAudioProductStrategies
            if (android.media.audiopolicy.AudioProductStrategy.native_list_audio_product_strategies(l) != android.media.AudioSystem.SUCCESS) l.clear();
            return filterInternal ? android.media.audiopolicy.AudioProductStrategy.filterNonInternalStrategies(l) : l;
        } finally { Binder.restoreCallingIdentity(id); }
    }

    /** Preferred devices of capture presets (AudioService -> AudioDeviceBroker -> AudioSystem's device roles); all MODIFY_AUDIO_ROUTING. */
    static void enforceRouting() {
        if (!granted(android.Manifest.permission.MODIFY_AUDIO_ROUTING, Binder.getCallingUid()))
            throw new SecurityException("Missing MODIFY_AUDIO_ROUTING permission");
    }
    /** AudioService.getDevicesForAttributes (MODIFY_AUDIO_ROUTING or QUERY_AUDIO_STATE) and its unprotected form for
     *  AudioManager.getAudioDevicesForAttributes: what the audio policy routes the attributes to, Bluetooth addresses
     *  anonymized unless the caller may connect to Bluetooth devices */
    public List<android.media.AudioDeviceAttributes> getDevicesForAttributes(AudioAttributes a) {
        int uid = Binder.getCallingUid();
        if (!granted(android.Manifest.permission.MODIFY_AUDIO_ROUTING, uid) && !granted(android.Manifest.permission.QUERY_AUDIO_STATE, uid))
            throw new SecurityException("Missing MODIFY_AUDIO_ROUTING or QUERY_AUDIO_STATE permissions");
        return getDevicesForAttributesUnprotected(a);
    }
    public List<android.media.AudioDeviceAttributes> getDevicesForAttributesUnprotected(AudioAttributes a) {
        java.util.Objects.requireNonNull(a);
        boolean bt = granted(android.Manifest.permission.BLUETOOTH_CONNECT, Binder.getCallingUid()) || Binder.getCallingUid() == android.os.Process.SYSTEM_UID;
        List<android.media.AudioDeviceAttributes> l;
        long id = Binder.clearCallingIdentity();
        try { l = android.media.AudioSystem.getDevicesForAttributes(a, false); } finally { Binder.restoreCallingIdentity(id); }
        List<android.media.AudioDeviceAttributes> r = new ArrayList<>();
        for (android.media.AudioDeviceAttributes d : l) {
            if (!bt && d != null && android.media.AudioSystem.isBluetoothDevice(d.getInternalType()) && d.getAddress().length() == 17) {
                d = new android.media.AudioDeviceAttributes(d);
                d.setAddress("XX:XX:XX:XX" + d.getAddress().substring(11));   // Utils.anonymizeBluetoothAddress
            }
            r.add(d);
        }
        return r;
    }
    final android.os.RemoteCallbackList<android.media.ICapturePresetDevicesRoleDispatcher> presetDispatchers = new android.os.RemoteCallbackList<>();
    public int setPreferredDevicesForCapturePreset(int preset, List<android.media.AudioDeviceAttributes> devices) {
        if (devices == null) return android.media.AudioSystem.ERROR;
        enforceRouting();
        for (android.media.AudioDeviceAttributes a : devices) if (a.getRole() == android.media.AudioDeviceAttributes.ROLE_OUTPUT) return android.media.AudioSystem.ERROR;
        long id = Binder.clearCallingIdentity();
        try {
            int st = android.media.AudioSystem.setDevicesRoleForCapturePreset(preset, android.media.AudioSystem.DEVICE_ROLE_PREFERRED, devices);
            if (st == android.media.AudioSystem.SUCCESS) presetChanged(preset);
            return st;
        } finally { Binder.restoreCallingIdentity(id); }
    }
    public int clearPreferredDevicesForCapturePreset(int preset) {
        enforceRouting();
        long id = Binder.clearCallingIdentity();
        try {
            int st = android.media.AudioSystem.clearDevicesRoleForCapturePreset(preset, android.media.AudioSystem.DEVICE_ROLE_PREFERRED);
            if (st == android.media.AudioSystem.SUCCESS) presetChanged(preset);
            return st;
        } finally { Binder.restoreCallingIdentity(id); }
    }
    public List<android.media.AudioDeviceAttributes> getPreferredDevicesForCapturePreset(int preset) {
        enforceRouting();
        List<android.media.AudioDeviceAttributes> l = new ArrayList<>();
        long id = Binder.clearCallingIdentity();
        try { return android.media.AudioSystem.getDevicesForRoleAndCapturePreset(preset, android.media.AudioSystem.DEVICE_ROLE_PREFERRED, l) == android.media.AudioSystem.SUCCESS ? l : new ArrayList<>(); }
        finally { Binder.restoreCallingIdentity(id); }
    }
    void presetChanged(int preset) {   // AudioDeviceBroker.onCapturePresetDevicesRoleChanged -> dispatchDevicesRoleForCapturePreset
        List<android.media.AudioDeviceAttributes> l = new ArrayList<>();
        android.media.AudioSystem.getDevicesForRoleAndCapturePreset(preset, android.media.AudioSystem.DEVICE_ROLE_PREFERRED, l);
        int n = presetDispatchers.beginBroadcast();
        for (int i = 0; i < n; i++) try { presetDispatchers.getBroadcastItem(i).dispatchDevicesRoleChanged(preset, android.media.AudioSystem.DEVICE_ROLE_PREFERRED, l); } catch (RemoteException e) {}
        presetDispatchers.finishBroadcast();
    }
    public void registerCapturePresetDevicesRoleDispatcher(android.media.ICapturePresetDevicesRoleDispatcher d) { if (d == null) return; enforceRouting(); presetDispatchers.register(d); }
    public void unregisterCapturePresetDevicesRoleDispatcher(android.media.ICapturePresetDevicesRoleDispatcher d) { if (d == null) return; enforceRouting(); presetDispatchers.unregister(d); }

    /** Preferred mixer attributes (AudioService -> AudioPolicyManager via AudioSystem): MODIFY_AUDIO_SETTINGS, the listeners hear of each change. */
    final android.os.RemoteCallbackList<android.media.IPreferredMixerAttributesDispatcher> mixerDispatchers = new android.os.RemoteCallbackList<>();
    public List<android.media.AudioMixerAttributes> getSupportedMixerAttributes(int portId) {
        List<android.media.AudioMixerAttributes> l = new ArrayList<>();
        long id = Binder.clearCallingIdentity();
        try { return android.media.AudioSystem.getSupportedMixerAttributes(portId, l) == android.media.AudioSystem.SUCCESS ? l : new ArrayList<>(); }
        finally { Binder.restoreCallingIdentity(id); }
    }
    public int setPreferredMixerAttributes(AudioAttributes aa, int portId, android.media.AudioMixerAttributes m) {
        java.util.Objects.requireNonNull(aa); java.util.Objects.requireNonNull(m);
        int uid = Binder.getCallingUid();
        if (!granted(android.Manifest.permission.MODIFY_AUDIO_SETTINGS, uid)) return android.media.AudioSystem.PERMISSION_DENIED;
        long id = Binder.clearCallingIdentity();
        try {
            int st = android.media.AudioSystem.setPreferredMixerAttributes(aa, portId, uid, m);
            if (st == android.media.AudioSystem.SUCCESS) mixerChanged(aa, portId, m);
            return st;
        } finally { Binder.restoreCallingIdentity(id); }
    }
    public android.media.AudioMixerAttributes getPreferredMixerAttributes(AudioAttributes aa, int portId) {
        java.util.Objects.requireNonNull(aa);
        List<android.media.AudioMixerAttributes> l = new ArrayList<>();
        long id = Binder.clearCallingIdentity();
        try { return android.media.AudioSystem.getPreferredMixerAttributes(aa, portId, l) == android.media.AudioSystem.SUCCESS && !l.isEmpty() ? l.get(0) : null; }
        finally { Binder.restoreCallingIdentity(id); }
    }
    public int clearPreferredMixerAttributes(AudioAttributes aa, int portId) {
        java.util.Objects.requireNonNull(aa);
        int uid = Binder.getCallingUid();
        if (!granted(android.Manifest.permission.MODIFY_AUDIO_SETTINGS, uid)) return android.media.AudioSystem.PERMISSION_DENIED;
        long id = Binder.clearCallingIdentity();
        try {
            int st = android.media.AudioSystem.clearPreferredMixerAttributes(aa, portId, uid);
            if (st == android.media.AudioSystem.SUCCESS) mixerChanged(aa, portId, null);
            return st;
        } finally { Binder.restoreCallingIdentity(id); }
    }
    void mixerChanged(AudioAttributes aa, int portId, android.media.AudioMixerAttributes m) {
        int n = mixerDispatchers.beginBroadcast();
        for (int i = 0; i < n; i++) try { mixerDispatchers.getBroadcastItem(i).dispatchPrefMixerAttributesChanged(aa, portId, m); } catch (RemoteException e) {}
        mixerDispatchers.finishBroadcast();
    }
    public void registerPreferredMixerAttributesDispatcher(android.media.IPreferredMixerAttributesDispatcher d) { if (d != null) mixerDispatchers.register(d); }
    public void unregisterPreferredMixerAttributesDispatcher(android.media.IPreferredMixerAttributesDispatcher d) { if (d != null) mixerDispatchers.unregister(d); }
    public boolean isCameraSoundForced() { return false; }   // config_camera_sound_forced
    public boolean isBluetoothScoOn() { return scoOnByApp; }   // || an SCO link: none here
    public boolean isBluetoothA2dpOn() { return false; }
    public int getUiSoundsStreamType() { return AudioManager.STREAM_SYSTEM; }
    public boolean isMusicActive(boolean remotely) { return false; }
    public boolean isVolumeFixed() { return false; }
    public int getFocusRampTimeMs(int gain, AudioAttributes a) { return 1000; }   // MediaFocusControl default for media
    public boolean isCallScreeningModeSupported() { return false; }

    /** Vibrate settings as AudioService: with a vibrator (VibratorManagerService has one) both types start ONLY_SILENT,
     *  without one every setting is OFF and nothing vibrates; changes broadcast VIBRATE_SETTING_CHANGED_ACTION. */
    int vibrateSetting = -1;
    synchronized int vibrateSetting() {
        if (vibrateSetting < 0) {
            int v = Vibrations.Manager.device() >= 0 ? AudioManager.VIBRATE_SETTING_ONLY_SILENT : AudioManager.VIBRATE_SETTING_OFF;
            vibrateSetting = android.media.AudioSystem.getValueForVibrateSetting(android.media.AudioSystem.getValueForVibrateSetting(0,
                    AudioManager.VIBRATE_TYPE_NOTIFICATION, v), AudioManager.VIBRATE_TYPE_RINGER, v);
        }
        return vibrateSetting;
    }
    public int getVibrateSetting(int type) { return Vibrations.Manager.device() < 0 ? AudioManager.VIBRATE_SETTING_OFF : (vibrateSetting() >> (type * 2)) & 3; }
    public void setVibrateSetting(int type, int setting) {
        if (Vibrations.Manager.device() < 0) return;
        synchronized (this) { vibrateSetting = android.media.AudioSystem.getValueForVibrateSetting(vibrateSetting(), type, setting); }
        long id = Binder.clearCallingIdentity();
        try {
            BroadcastQueue.system(new android.content.Intent(AudioManager.VIBRATE_SETTING_CHANGED_ACTION).putExtra(AudioManager.EXTRA_VIBRATE_TYPE, type)
                    .putExtra(AudioManager.EXTRA_VIBRATE_SETTING, getVibrateSetting(type)), false, 0);
        } finally { Binder.restoreCallingIdentity(id); }
    }
    public boolean shouldVibrate(int type) {
        switch (getVibrateSetting(type)) {
            case AudioManager.VIBRATE_SETTING_ON: return getRingerModeExternal() != AudioManager.RINGER_MODE_SILENT;
            case AudioManager.VIBRATE_SETTING_ONLY_SILENT: return getRingerModeExternal() == AudioManager.RINGER_MODE_VIBRATE;
            default: return false;
        }
    }

    /** UI sound effects: SoundEffectsHelper with no effect files to load reports them loaded (playSoundEffect: none). */
    public boolean loadSoundEffects() { return true; }
    public void unloadSoundEffects() {}

    /** Volume groups of the audio policy engine: it lists none (audio_sys.c), so attributes map to the default group
     *  (AudioProductStrategy.getVolumeGroupIdForAudioAttributes) and a group id is unknown (AudioService: log, nothing). */
    public int getVolumeGroupIdForAttributes(AudioAttributes a, int zoneId) {
        int uid = Binder.getCallingUid();
        if (!granted(android.Manifest.permission.MODIFY_AUDIO_ROUTING, uid) && !granted(android.Manifest.permission.QUERY_AUDIO_STATE, uid)
                && !granted(android.Manifest.permission.MODIFY_AUDIO_SETTINGS_PRIVILEGED, uid))
            throw new SecurityException("Access denied, requires: android.permission.MODIFY_AUDIO_ROUTING, QUERY_AUDIO_STATE or MODIFY_AUDIO_SETTINGS_PRIVILEGED");
        java.util.Objects.requireNonNull(a, "Audio attributes must not be null");
        return android.media.audiopolicy.AudioProductStrategy.getVolumeGroupIdForAudioAttributes(a, zoneId, true);
    }
    public void adjustVolumeGroupVolume(int groupId, int dir, int flags, String pkg) {
        if (dir != AudioManager.ADJUST_LOWER && dir != AudioManager.ADJUST_RAISE && dir != AudioManager.ADJUST_SAME && dir != AudioManager.ADJUST_MUTE
                && dir != AudioManager.ADJUST_UNMUTE && dir != AudioManager.ADJUST_TOGGLE_MUTE) throw new IllegalArgumentException("Bad direction " + dir);   // ensureValidDirection
    }
    public boolean isVolumeGroupMuted(int groupId) { return false; }

    /** Encoded surround formats as AudioService: the user's choice in Settings.Global (WRITE_SETTINGS to change). */
    static boolean surround(int f) { for (int x : android.media.AudioFormat.SURROUND_SOUND_ENCODING) if (x == f) return true; return false; }
    static java.util.Set<Integer> surroundEnabled() {
        java.util.Set<Integer> s = new java.util.TreeSet<>();
        String v = android.provider.Settings.Global.getString(Broker.context.getContentResolver(), android.provider.Settings.Global.ENCODED_SURROUND_OUTPUT_ENABLED_FORMATS);
        if (v != null && !v.isEmpty()) try { for (String x : v.split(",")) s.add(Integer.parseInt(x)); } catch (NumberFormatException e) {}
        return s;
    }
    public boolean isSurroundFormatEnabled(int f) {
        if (!surround(f)) return false;
        long id = Binder.clearCallingIdentity();
        try { return surroundEnabled().contains(f); } finally { Binder.restoreCallingIdentity(id); }
    }
    public boolean setSurroundFormatEnabled(int f, boolean on) {
        if (!surround(f)) return false;
        if (!granted(android.Manifest.permission.WRITE_SETTINGS, Binder.getCallingUid())) throw new SecurityException("Missing WRITE_SETTINGS permission");
        long id = Binder.clearCallingIdentity();
        try {
            synchronized (Audio.class) {
                java.util.Set<Integer> s = surroundEnabled();
                if (on) s.add(f); else s.remove(f);
                android.provider.Settings.Global.putString(Broker.context.getContentResolver(), android.provider.Settings.Global.ENCODED_SURROUND_OUTPUT_ENABLED_FORMATS,
                        android.text.TextUtils.join(",", s));
            }
        } finally { Binder.restoreCallingIdentity(id); }
        return true;
    }
    public boolean setEncodedSurroundMode(int mode) {
        if (!granted(android.Manifest.permission.WRITE_SETTINGS, Binder.getCallingUid())) throw new SecurityException("Access denied, requires: android.permission.WRITE_SETTINGS");
        int v = mode == AudioManager.ENCODED_SURROUND_OUTPUT_NEVER ? android.provider.Settings.Global.ENCODED_SURROUND_OUTPUT_NEVER
                : mode == AudioManager.ENCODED_SURROUND_OUTPUT_ALWAYS ? android.provider.Settings.Global.ENCODED_SURROUND_OUTPUT_ALWAYS
                : mode == AudioManager.ENCODED_SURROUND_OUTPUT_MANUAL ? android.provider.Settings.Global.ENCODED_SURROUND_OUTPUT_MANUAL
                : android.provider.Settings.Global.ENCODED_SURROUND_OUTPUT_AUTO;   // toEncodedSurroundSetting
        long id = Binder.clearCallingIdentity();
        try { android.provider.Settings.Global.putInt(Broker.context.getContentResolver(), android.provider.Settings.Global.ENCODED_SURROUND_OUTPUT, v); }
        finally { Binder.restoreCallingIdentity(id); }
        return true;
    }

    /** Remote submix at full volume (CAPTURE_AUDIO_OUTPUT): AudioService counts the requesters (one per binder, until it
     *  dies) and makes the submix a full-volume device. Here no submix device takes stream volume, the count is kept. */
    final List<IBinder> submixFull = new ArrayList<>();
    public void forceRemoteSubmixFullVolume(boolean start, IBinder cb) {
        if (cb == null || !granted(android.Manifest.permission.CAPTURE_AUDIO_OUTPUT, Binder.getCallingUid())) return;
        synchronized (submixFull) {
            if (!start) { submixFull.remove(cb); return; }
            if (submixFull.contains(cb)) return;
            try { cb.linkToDeath(() -> { synchronized (submixFull) { submixFull.remove(cb); } }, 0); submixFull.add(cb); } catch (RemoteException e) {}
        }
    }

    /** AudioManager.hasHapticChannelsImpl: the file's audio track has haptic channels (MediaExtractor). */
    public boolean hasHapticChannels(android.net.Uri uri) {
        long id = Binder.clearCallingIdentity();
        try { return AudioManager.hasHapticChannelsImpl(Broker.context, uri); } finally { Binder.restoreCallingIdentity(id); }
    }

    /** MediaFocusControl.requestAudioFocus without delayed focus or ducking by the framework. */
    public int requestAudioFocus(AudioAttributes aa, int gain, IBinder cb, IAudioFocusDispatcher fd, String client, String pkg,
            String tag, int flags, android.media.audiopolicy.IAudioPolicyCallback pcb, int sdk) {
        Focus n = new Focus();
        n.fd = fd; n.client = client; n.pkg = pkg; n.gain = gain; n.uid = Binder.getCallingUid(); n.cb = cb;
        Focus prev;
        synchronized (this) {
            stack.removeIf(f -> f.client.equals(client));
            prev = stack.isEmpty() ? null : stack.get(stack.size() - 1);
            stack.add(n);
        }
        if (prev != null) {
            int loss = gain == AudioManager.AUDIOFOCUS_GAIN ? AudioManager.AUDIOFOCUS_LOSS
                    : gain == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK ? AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK : AudioManager.AUDIOFOCUS_LOSS_TRANSIENT;
            dispatch(prev, loss);
            if (loss == AudioManager.AUDIOFOCUS_LOSS) synchronized (this) { stack.remove(prev); }
        }
        D.log("broker: audio focus " + gain + " to " + pkg + " (" + client + ")" + (prev != null ? ", " + prev.pkg + " loses it" : ""));
        return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }
    void dispatch(Focus f, int change) {
        try { if (f.fd != null) f.fd.dispatchAudioFocusChange(change, f.client); }
        catch (RemoteException e) { synchronized (this) { stack.remove(f); } }
    }
    public int abandonAudioFocus(IAudioFocusDispatcher fd, String client, AudioAttributes aa, String pkg) {
        Focus top = null;
        synchronized (this) {
            boolean wasTop = !stack.isEmpty() && stack.get(stack.size() - 1).client.equals(client);
            stack.removeIf(f -> f.client.equals(client));
            if (wasTop && !stack.isEmpty()) top = stack.get(stack.size() - 1);
        }
        if (top != null) dispatch(top, AudioManager.AUDIOFOCUS_GAIN);
        D.log("broker: audio focus abandoned by " + pkg + (top != null ? ", back to " + top.pkg : ""));
        return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }
    public synchronized void unregisterAudioFocusClient(String client) { stack.removeIf(f -> f.client.equals(client)); }
    public synchronized int getCurrentAudioFocus() { return stack.isEmpty() ? AudioManager.AUDIOFOCUS_NONE : stack.get(stack.size() - 1).gain; }
}
