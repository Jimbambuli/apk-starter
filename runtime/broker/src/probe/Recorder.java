package probe;

import android.graphics.PixelFormat;
import android.hardware.HardwareBuffer;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.view.Surface;
import java.io.FileDescriptor;
import java.io.IOException;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * MediaRecorder of an app process (natives of the unchanged android.media.MediaRecorder, libwegc_camera.so), where
 * Android has MediaRecorderClient/StagefrightRecorder in mediaserver: the states and checks of MediaRecorderClient,
 * video from the input surface (VideoSource.SURFACE: camera2 fills it like any Surface; VideoSource.CAMERA: camera1,
 * probe.Camera1) encoded with FFmpeg (H.264, HEVC; VA-API first) and sound from an AudioRecord (RECORD_AUDIO checked as
 * MediaRecorderClient does; AAC) into the container of the output format, either alone or both. The input surface is an
 * ImageReader (RGBA) of this process. Times are capture times (camera's buffer timestamps, AudioRecord.getTimestamp) from
 * start on, without pauses. Not built: next output file.
 */
final class Recorder {
    static native long nEncOpen(int fd, int container, int videoCodec, int w, int h, int fps, int bitrate, int audioCodec, int rate, int channels, int audioBitrate);
    static native int nEncAudio(long h, byte[] pcm, int n, long ptsUs);
    static native int nEncFrame(long h, java.nio.ByteBuffer rgba, int stride, int w, int hh, long ptsUs);
    static native long nEncSize(long h);
    static native void nEncMax(long h, long bytes);
    static native long nEncClose(long h);
    static native int nRegister();

    static void install() {
        int r = nRegister();
        if (r != 0) D.log("app: MediaRecorder natives: " + r);
    }

    // MediaRecorderClient states (media_recorder_states)
    static final int IDLE = 0, INITIALIZED = 1, CONFIGURED = 2, PREPARED = 3, RECORDING = 4;
    static final class St {
        final Object lock = new Object();
        volatile int state = IDLE; int videoSource = -1, audioSource = -1, format = -1, videoEncoder = -1, w = 176, h = 144, fps = 30, bitrate = 0;
        int audioEncoder = -1, rate = 8000, channels = 1, audioBitrate = 0, maxDuration = 0; volatile int peak;   // StagefrightRecorder's defaults
        long maxSize; boolean approaching, ended; volatile boolean resync; Camera1 camera; Surface given;
        android.media.AudioRecord audio; Thread audioThread; volatile long start, pausedAt, paused;   // ns
        int out = -1; ImageReader reader; long enc; Thread thread; volatile boolean run; long clock = Long.MIN_VALUE, frames, lastTs = Long.MIN_VALUE; String pkg;
    }
    static final Map<Object, St> ALL = new WeakHashMap<>();

    static St st(Object r) { synchronized (ALL) { return ALL.computeIfAbsent(r, k -> new St()); } }
    /** MediaRecorder.mNativeContext: not 0 while there is a recorder (its event handler looks). */
    static void context(Object mr, long v) throws ReflectiveOperationException {
        java.lang.reflect.Field f = MediaRecorder.class.getDeclaredField("mNativeContext");
        f.setAccessible(true);
        f.setLong(mr, v);
    }
    static IllegalStateException ise(String m) { return new IllegalStateException(m); }

    /** One native method of MediaRecorder (see camera_jni.c): its name and arguments. */
    static Object call(Object mr, String op, int a, int b, long l, Object o) throws Exception {
        St s = st(mr);
        synchronized (s) {
            switch (op) {
                case "native_setup": s.pkg = (String) o; context(mr, 1); return null;
                case "setVideoSource":
                    if (a < MediaRecorder.VideoSource.DEFAULT || a > MediaRecorder.VideoSource.SURFACE) throw new IllegalArgumentException("Invalid video source");
                    if (s.state > INITIALIZED) throw ise("setVideoSource called in an invalid state");
                    s.videoSource = a; s.state = INITIALIZED; return null;
                case "setAudioSource":
                    if (s.state > INITIALIZED) throw ise("setAudioSource called in an invalid state");
                    if (android.app.ActivityThread.currentApplication().checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                        throw new RuntimeException("setAudioSource failed.");
                    s.audioSource = a; s.state = INITIALIZED; return null;
                case "setOutputFormat":
                    if (s.state != INITIALIZED) throw ise("setOutputFormat called in an invalid state");
                    s.format = a; s.state = CONFIGURED; return null;
                case "setVideoEncoder":
                    if (s.state != CONFIGURED) throw ise("setVideoEncoder called in an invalid state");
                    s.videoEncoder = a; return null;
                case "setAudioEncoder":
                    if (s.state != CONFIGURED) throw ise("setAudioEncoder called in an invalid state");
                    s.audioEncoder = a; return null;
                case "setVideoSize":
                    if (s.state != CONFIGURED) throw ise("setVideoSize called in an invalid state");
                    if (a <= 0 || b <= 0) throw new IllegalArgumentException("Invalid video size");
                    s.w = a; s.h = b; return null;
                case "setVideoFrameRate":
                    if (s.state != CONFIGURED) throw ise("setVideoFrameRate called in an invalid state");
                    if (a <= 0) throw new IllegalArgumentException("Invalid video frame rate");
                    s.fps = a; return null;
                case "setParameter": {
                    String p = (String) o; int eq = p.indexOf('=');
                    if (eq > 0) switch (p.substring(0, eq)) {
                        case "video-param-encoding-bitrate": s.bitrate = Integer.parseInt(p.substring(eq + 1).trim()); break;
                        case "audio-param-encoding-bitrate": s.audioBitrate = Integer.parseInt(p.substring(eq + 1).trim()); break;
                        case "audio-param-sampling-rate": s.rate = Integer.parseInt(p.substring(eq + 1).trim()); break;
                        case "audio-param-number-of-channels": s.channels = Integer.parseInt(p.substring(eq + 1).trim()); break;
                    }
                    return null;
                }
                case "setMaxDuration":   // StagefrightRecorder: <= 0 none, too short is an error
                    if (a > 0 && a <= 100) throw new IllegalArgumentException("setMaxDuration failed.");
                    s.maxDuration = Math.max(0, a); return null;
                case "setMaxFileSize":
                    if (l > 0 && l <= 1024) throw new IllegalArgumentException("setMaxFileSize failed.");
                    s.maxSize = Math.max(0, l); return null;
                case "setPrivacySensitive": case "native_enableDeviceCallback": return null;
                case "isPrivacySensitive": return 0;
                case "_setOutputFile":
                    if (s.state != CONFIGURED) throw ise("setOutputFile called in an invalid state");
                    s.out = android.os.ParcelFileDescriptor.dup((FileDescriptor) o).detachFd(); return null;
                case "_setNextOutputFile": throw ise("setNextOutputFile not supported");
                case "_prepare": {
                    if (s.state != CONFIGURED || s.out < 0) throw ise("prepare called in an invalid state");
                    boolean video = s.videoSource >= 0, audio = s.audioSource >= 0 && s.audioEncoder >= 0;
                    if (!video && !audio) throw new IOException("prepare failed.");
                    if (video && s.videoSource != MediaRecorder.VideoSource.SURFACE && s.camera == null) throw new IOException("prepare failed.");   // no setCamera
                    if (video && s.videoEncoder != MediaRecorder.VideoEncoder.H264 && s.videoEncoder != MediaRecorder.VideoEncoder.DEFAULT && s.videoEncoder != MediaRecorder.VideoEncoder.HEVC) {
                        D.log("app: MediaRecorder: video encoder " + s.videoEncoder + " not built (H.264 and HEVC only)");
                        throw new IOException("prepare failed.");
                    }
                    s.enc = nEncOpen(s.out, s.format, s.videoEncoder, video ? s.w : 0, s.h, s.fps, s.bitrate, s.audioEncoder, audio ? s.rate : 0, s.channels, s.audioBitrate);
                    if (s.enc == 0) throw new IOException("prepare failed.");
                    nEncMax(s.enc, s.maxSize);
                    if (video) {
                        s.reader = ImageReader.newInstance(s.w, s.h, PixelFormat.RGBA_8888, 4, HardwareBuffer.USAGE_VIDEO_ENCODE | HardwareBuffer.USAGE_CPU_READ_OFTEN);
                        s.run = true;   // from here on it takes frames (a camera session may run before start) and drops them until start
                        s.thread = new Thread(() -> encode(mr, s), "MediaRecorder");
                        s.thread.start();
                    }
                    s.state = PREPARED;
                    return null;
                }
                case "getSurface":
                    if ((s.state != PREPARED && s.state != RECORDING) || s.reader == null || s.videoSource != MediaRecorder.VideoSource.SURFACE) throw ise("getSurface called in an invalid state");
                    return s.reader.getSurface();
                case "start":
                    if (s.state != PREPARED) throw ise("start called in an invalid state: " + s.state);
                    s.run = true;
                    if (s.audioSource >= 0 && s.audioEncoder >= 0) startAudio(mr, s); else s.start = System.nanoTime();
                    if (s.camera != null && s.reader != null) s.camera.record(s.given = s.reader.getSurface(), s.w, s.h);
                    s.state = RECORDING;
                    D.log("app: MediaRecorder: recording" + (s.reader != null ? " " + s.w + "x" + s.h : "") + (s.audio != null ? " sound " + s.rate + " Hz" : ""));
                    return null;
                case "stop": {
                    if (s.state != RECORDING) throw ise("stop called in an invalid state: " + s.state);
                    finish(s);
                    if (s.frames == 0) throw new RuntimeException("stop failed.");   // no valid video data received
                    return null;
                }
                case "pause":
                    if (s.state != RECORDING) throw ise("pause called in an invalid state: " + s.state);
                    if (s.pausedAt == 0) s.pausedAt = System.nanoTime();
                    return null;
                case "resume":
                    if (s.state != RECORDING) throw ise("resume called in an invalid state: " + s.state);
                    if (s.pausedAt != 0) { s.paused += System.nanoTime() - s.pausedAt; s.pausedAt = 0; s.resync = true; }
                    return null;
                case "native_reset": case "release": case "native_finalize":
                    finish(s);
                    if (s.reader != null) { s.reader.close(); s.reader = null; }
                    if (s.out >= 0) { try { android.os.ParcelFileDescriptor.adoptFd(s.out).close(); } catch (IOException e) {} s.out = -1; }
                    if (op.equals("native_reset")) { St n = new St(); n.pkg = s.pkg; synchronized (ALL) { ALL.put(mr, n); } }
                    else { context(mr, 0); synchronized (ALL) { ALL.remove(mr); } }
                    return null;
                case "getMaxAmplitude": { int p = s.peak; s.peak = 0; return p; }
                case "native_setPreferredMicrophoneDirection": case "native_getPortId": return 0;
                case "setCamera": s.camera = Camera1.forRecorder(o); return null;
                case "native_setInputSurface": throw new IllegalArgumentException("persistent input surfaces not built");
                case "native_getMetrics": return new android.os.PersistableBundle();
                default: throw ise("MediaRecorder." + op + " not built");
            }
        }
    }

    /** The microphone (AudioRecord of this process) into the encoder; sound from before the start is dropped. */
    static void startAudio(Object mr, St s) {
        int mask = s.channels == 2 ? android.media.AudioFormat.CHANNEL_IN_STEREO : android.media.AudioFormat.CHANNEL_IN_MONO, pcm = android.media.AudioFormat.ENCODING_PCM_16BIT;
        int size = Math.max(android.media.AudioRecord.getMinBufferSize(s.rate, mask, pcm), s.rate * 2 * s.channels / 10);
        s.audio = new android.media.AudioRecord(s.audioSource, s.rate, mask, pcm, size);
        if (s.audio.getState() != android.media.AudioRecord.STATE_INITIALIZED) { s.audio.release(); s.audio = null; throw new RuntimeException("start failed."); }
        s.audio.startRecording();
        s.start = System.nanoTime();
        s.audioThread = new Thread(() -> {
            int frame = 2 * s.channels, block = s.rate / 50 * frame;
            byte[] b = new byte[block];
            long got = 0; boolean begun = false;
            android.media.AudioTimestamp ts = new android.media.AudioTimestamp();
            while (s.run) {
                int n = s.audio.read(b, 0, b.length);
                if (n <= 0) break;
                long time = System.nanoTime() - n / frame * 1000000000L / s.rate;   // when the block's first frame was captured
                if (s.audio.getTimestamp(ts, android.media.AudioTimestamp.TIMEBASE_MONOTONIC) == android.media.AudioRecord.SUCCESS)
                    time = ts.nanoTime - (ts.framePosition - got) * 1000000000L / s.rate;
                got += n / frame;
                if (s.pausedAt != 0 || time < s.start || s.ended) continue;
                int p = nEncAudio(s.enc, b, n, !begun || s.resync ? (time - s.start - s.paused) / 1000 : -1);
                begun = true; s.resync = false;
                if (p > s.peak) s.peak = p;
                limits(mr, s);
            }
        }, "MediaRecorder-audio");
        s.audioThread.start();
    }
    static long elapsed(St s) { return (s.pausedAt != 0 ? s.pausedAt : System.nanoTime()) - s.start - s.paused; }
    /** MPEG4Writer's limits: the recording ends at the duration, at 95 % of the size (told at 90 %); the app is told and still stops. */
    static void limits(Object mr, St s) {
        long size = s.maxSize > 0 ? nEncSize(s.enc) : 0;
        boolean time = s.maxDuration > 0 && elapsed(s) >= s.maxDuration * 1000000L, full = s.maxSize > 0 && size >= s.maxSize * 95 / 100;
        boolean near = s.maxSize > 0 && size >= s.maxSize * 90 / 100;
        boolean tellNear, tellEnd;
        synchronized (s.lock) {
            tellNear = near && !s.approaching && !s.ended; s.approaching |= near;
            tellEnd = (time || full) && !s.ended; s.ended |= tellEnd;
        }
        if (tellNear) info(mr, MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING);
        if (tellEnd) info(mr, time ? MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED : MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED);
    }
    static void info(Object mr, int what) {
        try {
            java.lang.reflect.Method m = MediaRecorder.class.getDeclaredMethod("postEventFromNative", Object.class, int.class, int.class, int.class, Object.class);
            m.setAccessible(true);
            m.invoke(null, new java.lang.ref.WeakReference<>(mr), 2 /* MEDIA_RECORDER_EVENT_INFO */, what, 0, null);
        } catch (ReflectiveOperationException e) { D.log("app: MediaRecorder event: " + e); }
    }

    /** Recording thread: every frame of the input surface into the encoder, pts from the buffer timestamps. */
    static void encode(Object mr, St s) {
        while (s.run) {
            Image img;
            try { img = s.reader.acquireNextImage(); } catch (IllegalStateException e) { img = null; }
            if (img == null) { try { Thread.sleep(3); } catch (InterruptedException e) { break; } continue; }
            try {
                long ts = img.getTimestamp(), now = System.nanoTime();
                if (ts == s.lastTs || ts <= 0) { if (ts == s.lastTs) try { Thread.sleep(3); } catch (InterruptedException e) { break; } continue; }   // no new frame yet / the buffer before anything was queued
                s.lastTs = ts;
                if (s.state != RECORDING || s.pausedAt != 0 || s.ended) continue;
                if (s.clock == Long.MIN_VALUE) s.clock = Math.abs(now - ts) < 1000000000L ? 0 : now - ts;   // a producer with a clock of its own
                long t = ts + s.clock - s.start - s.paused;
                if (t < 0) continue;   // before the start
                Image.Plane p = img.getPlanes()[0];
                if (nEncFrame(s.enc, p.getBuffer(), p.getRowStride(), img.getWidth(), img.getHeight(), t / 1000) == 0) s.frames++;
                limits(mr, s);
            } finally { img.close(); }
        }
    }

    static void finish(St s) throws InterruptedException {
        s.run = false;
        if (s.camera != null && s.given != null) { s.camera.record(null, 0, 0); s.given = null; }
        if (s.thread != null) { s.thread.join(); s.thread = null; }
        if (s.audioThread != null) { s.audio.stop(); s.audioThread.join(); s.audioThread = null; s.audio.release(); s.audio = null; s.frames++; }
        if (s.enc == 0) return;
        long n = nEncClose(s.enc); s.enc = 0;
        s.state = IDLE;
        D.log("app: MediaRecorder: stopped, " + n + " frames");
    }
}
