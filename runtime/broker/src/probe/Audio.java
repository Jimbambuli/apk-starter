package probe;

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
 * LOSS_TRANSIENT_CAN_DUCK; abandoning gives it back with GAIN); player/recorder ids for PlayerBase/AudioRecord
 * (playback-configuration callbacks are not built). Ringer normal, mode normal, no sound effects (navigation-repeat and
 * home sounds off as without the config_*SoundEffect overlays).
 */
final class Audio extends android.media.IAudioService.Stub {
    static final int[] MAX = {5, 7, 7, 15, 7, 7, 15, 7, 15, 15, 15, 15}, MIN = {1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 1, 0};
    final int[] index = {4, 7, 5, 5, 6, 5, 7, 7, 5, 5, 5, 5};
    final AtomicInteger ids = new AtomicInteger(1);

    static final class Focus { IAudioFocusDispatcher fd; String client, pkg; int gain, uid; IBinder cb; }
    final List<Focus> stack = new ArrayList<>();   // top = last

    Audio() { super(Broker.ENF); }
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    static int stream(int s) {
        if (s < 0 || s >= MAX.length) throw new IllegalArgumentException("Bad stream type " + s);
        return s;
    }
    public void playSoundEffect(int effect, int user) { Broker.who("audio.playSoundEffect"); }
    public void playSoundEffectVolume(int effect, float volume) { Broker.who("audio.playSoundEffectVolume"); }
    public boolean areNavigationRepeatSoundEffectsEnabled() { return false; }
    public boolean isHomeSoundEffectEnabled() { return false; }

    public int trackPlayer(android.media.PlayerBase.PlayerIdCard pic) { Broker.who("audio.trackPlayer"); return ids.getAndIncrement(); }
    public void playerAttributes(int piid, AudioAttributes a) {}
    public void playerEvent(int piid, int event, int[] eventId) {}
    public void releasePlayer(int piid) {}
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
    public synchronized void setStreamVolumeWithAttribution(int s, int i, int flags, String pkg, String tag) {
        index[stream(s)] = Math.max(MIN[s], Math.min(MAX[s], i));
        D.log("broker: audio volume stream " + s + " = " + index[s] + "/" + MAX[s] + " from uid " + Binder.getCallingUid());
    }
    public void adjustStreamVolume(int s, int dir, int flags, String pkg) { adjustStreamVolumeWithAttribution(s, dir, flags, pkg, null); }
    public synchronized void adjustStreamVolumeWithAttribution(int s, int dir, int flags, String pkg, String tag) {
        if (dir == AudioManager.ADJUST_RAISE || dir == AudioManager.ADJUST_LOWER) setStreamVolumeWithAttribution(s, index[stream(s)] + dir, flags, pkg, tag);
    }
    public void adjustSuggestedStreamVolume(int dir, int s, int flags) {
        adjustStreamVolumeWithAttribution(s == AudioManager.USE_DEFAULT_STREAM_TYPE ? AudioManager.STREAM_MUSIC : s, dir, flags, null, null);
    }
    public boolean isStreamMute(int s) { return false; }
    public boolean isMasterMute() { return false; }
    public boolean isStreamAffectedByMute(int s) { return true; }
    public int getRingerModeExternal() { return AudioManager.RINGER_MODE_NORMAL; }
    public int getRingerModeInternal() { return AudioManager.RINGER_MODE_NORMAL; }
    public int getMode() { return AudioManager.MODE_NORMAL; }
    public boolean isSpeakerphoneOn() { return false; }
    public boolean isCameraSoundForced() { return false; }   // config_camera_sound_forced
    public boolean isBluetoothScoOn() { return false; }
    public boolean isBluetoothA2dpOn() { return false; }
    public int getUiSoundsStreamType() { return AudioManager.STREAM_SYSTEM; }
    public boolean isMusicActive(boolean remotely) { return false; }
    public boolean isVolumeFixed() { return false; }
    public int getFocusRampTimeMs(int gain, AudioAttributes a) { return 1000; }   // MediaFocusControl default for media
    public boolean isCallScreeningModeSupported() { return false; }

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
