package android.media;
public interface IAudioService extends android.os.IInterface {
    void playSoundEffect(int effectType, int userId) throws android.os.RemoteException;
    void playSoundEffectVolume(int effectType, float volume) throws android.os.RemoteException;
    boolean areNavigationRepeatSoundEffectsEnabled() throws android.os.RemoteException;
    boolean isHomeSoundEffectEnabled() throws android.os.RemoteException;
    int trackPlayer(PlayerBase.PlayerIdCard pic) throws android.os.RemoteException;
    void playerAttributes(int piid, AudioAttributes attr) throws android.os.RemoteException;
    void playerEvent(int piid, int event, int[] eventId) throws android.os.RemoteException;
    void releasePlayer(int piid) throws android.os.RemoteException;
    int trackRecorder(android.os.IBinder recorder) throws android.os.RemoteException;
    void recorderEvent(int riid, int event) throws android.os.RemoteException;
    void releaseRecorder(int riid) throws android.os.RemoteException;
    void playerSessionId(int piid, int sessionId) throws android.os.RemoteException;
    void portEvent(int portId, int event, android.os.PersistableBundle extras) throws android.os.RemoteException;
    void adjustStreamVolume(int streamType, int direction, int flags, String callingPackage) throws android.os.RemoteException;
    void adjustStreamVolumeWithAttribution(int streamType, int direction, int flags, String callingPackage, String attributionTag) throws android.os.RemoteException;
    void adjustSuggestedStreamVolume(int direction, int suggestedStreamType, int flags) throws android.os.RemoteException;
    void setStreamVolume(int streamType, int index, int flags, String callingPackage) throws android.os.RemoteException;
    void setStreamVolumeWithAttribution(int streamType, int index, int flags, String callingPackage, String attributionTag) throws android.os.RemoteException;
    boolean isStreamMute(int streamType) throws android.os.RemoteException;
    boolean isMasterMute() throws android.os.RemoteException;
    int getStreamVolume(int streamType) throws android.os.RemoteException;
    int getStreamMinVolume(int streamType) throws android.os.RemoteException;
    int getStreamMaxVolume(int streamType) throws android.os.RemoteException;
    int getLastAudibleStreamVolume(int streamType) throws android.os.RemoteException;
    int getRingerModeExternal() throws android.os.RemoteException;
    int getRingerModeInternal() throws android.os.RemoteException;
    int getMode() throws android.os.RemoteException;
    boolean isSpeakerphoneOn() throws android.os.RemoteException;
    boolean isCameraSoundForced() throws android.os.RemoteException;
    boolean isBluetoothScoOn() throws android.os.RemoteException;
    boolean isBluetoothA2dpOn() throws android.os.RemoteException;
    int requestAudioFocus(AudioAttributes aa, int focusReqType, android.os.IBinder cb, IAudioFocusDispatcher fd, String clientId,
            String callingPackageName, String attributionTag, int flags, android.media.audiopolicy.IAudioPolicyCallback pcb, int sdk) throws android.os.RemoteException;
    int abandonAudioFocus(IAudioFocusDispatcher fd, String clientId, AudioAttributes aa, String callingPackageName) throws android.os.RemoteException;
    void unregisterAudioFocusClient(String clientId) throws android.os.RemoteException;
    int getCurrentAudioFocus() throws android.os.RemoteException;
    int getUiSoundsStreamType() throws android.os.RemoteException;
    boolean isStreamAffectedByMute(int streamType) throws android.os.RemoteException;
    boolean isMusicActive(boolean remotely) throws android.os.RemoteException;
    boolean isVolumeFixed() throws android.os.RemoteException;
    int getFocusRampTimeMs(int focusGain, AudioAttributes attr) throws android.os.RemoteException;
    boolean isCallScreeningModeSupported() throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IAudioService {
        public Stub() {}
        public Stub(android.os.PermissionEnforcer e) {}
        public android.os.IBinder asBinder() { return this; }
    }
    void registerModeDispatcher(android.media.IAudioModeDispatcher d) throws android.os.RemoteException;
    void unregisterModeDispatcher(android.media.IAudioModeDispatcher d) throws android.os.RemoteException;
    void setMicrophoneMute(boolean on, String callingPackage, int userId, String attributionTag) throws android.os.RemoteException;
    void registerRecordingCallback(android.media.IRecordingConfigDispatcher rcdb) throws android.os.RemoteException;
    void unregisterRecordingCallback(android.media.IRecordingConfigDispatcher rcdb) throws android.os.RemoteException;
    java.util.List<android.media.AudioRecordingConfiguration> getActiveRecordingConfigurations() throws android.os.RemoteException;
    void registerStrategyPreferredDevicesDispatcher(android.media.IStrategyPreferredDevicesDispatcher d) throws android.os.RemoteException;
    void unregisterStrategyPreferredDevicesDispatcher(android.media.IStrategyPreferredDevicesDispatcher d) throws android.os.RemoteException;
    boolean shouldNotificationSoundPlay(android.media.AudioAttributes aa) throws android.os.RemoteException;
    boolean setCommunicationDevice(android.os.IBinder cb, int portId, android.content.AttributionSource attributionSource) throws android.os.RemoteException;
    int getCommunicationDevice() throws android.os.RemoteException;
    int[] getAvailableCommunicationDeviceIds() throws android.os.RemoteException;
    void registerCommunicationDeviceDispatcher(android.media.ICommunicationDeviceDispatcher d) throws android.os.RemoteException;
    void unregisterCommunicationDeviceDispatcher(android.media.ICommunicationDeviceDispatcher d) throws android.os.RemoteException;
}
