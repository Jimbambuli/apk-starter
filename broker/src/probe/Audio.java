package probe;

import android.os.Parcel;
import android.os.RemoteException;

/**
 * AudioService ("audio"), first methods only: UI sound effects. Sound output (PipeWire bridge) is not built yet, so
 * sound effects are not played; navigation-repeat and home sounds are off (AudioService defaults without the
 * config_*SoundEffect overlays). Everything else: not implemented (logged once).
 */
final class Audio extends android.media.IAudioService.Stub {
    Audio() { super(Broker.ENF); }
    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    public void playSoundEffect(int effect, int user) { Broker.who("audio.playSoundEffect"); }
    public void playSoundEffectVolume(int effect, float volume) { Broker.who("audio.playSoundEffectVolume"); }
    public boolean areNavigationRepeatSoundEffectsEnabled() { return false; }
    public boolean isHomeSoundEffectEnabled() { return false; }
}
