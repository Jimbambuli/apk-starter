package android.media;
public interface IAudioService extends android.os.IInterface {
    void playSoundEffect(int effectType, int userId) throws android.os.RemoteException;
    void playSoundEffectVolume(int effectType, float volume) throws android.os.RemoteException;
    boolean areNavigationRepeatSoundEffectsEnabled() throws android.os.RemoteException;
    boolean isHomeSoundEffectEnabled() throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IAudioService {
        public Stub() {}
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
}
