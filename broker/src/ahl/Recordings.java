package ahl;

import android.os.IBinder;
import android.os.Parcel;

/**
 * The recording configurations of this process's AudioRecords, as AudioPolicyService reports each client's record session
 * to AudioService (onRecordingConfigurationUpdate): from the natives of AudioRecord (broker/jni/audio_jni.c) when one
 * starts, stops or is released, to the broker's audio service, which keeps them as RecordingActivityMonitor does.
 */
final class Recordings {
    static final int RECORDING = Audio.RECORDING;
    static final int START = 0, STOP = 1, RELEASE = 3;   // AudioManager.RECORD_CONFIG_EVENT_*
    private static final IBinder TOKEN = new android.os.Binder();   // this process: its sessions end with it

    /** called by audio_jni.c (on the thread of AudioRecord.startRecording/stop/release) */
    static void event(android.media.AudioRecord r, int portId, int event) {
        IBinder b = android.os.ServiceManager.getService("audio");
        if (b == null) return;
        Parcel d = Parcel.obtain();
        try {
            d.writeInterfaceToken("android.media.IAudioService");
            d.writeStrongBinder(TOKEN);
            d.writeInt(portId);
            d.writeInt(event);
            if (event == START) {
                d.writeInt(r.getAudioSessionId());
                d.writeInt(r.getAudioSource());
                d.writeInt(r.getAudioFormat());
                d.writeInt(r.getChannelConfiguration());
                d.writeInt(r.getSampleRate());
                d.writeString(android.app.ActivityThread.currentOpPackageName());
            }
            b.transact(RECORDING, d, null, IBinder.FLAG_ONEWAY);
        } catch (android.os.RemoteException e) {   // the broker is gone: so is every configuration
        } finally { d.recycle(); }
    }
}
