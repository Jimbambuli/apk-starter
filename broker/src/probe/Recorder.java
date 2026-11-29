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
 * video from the input surface (VideoSource.SURFACE: the camera fills it like any Surface) encoded with FFmpeg
 * (H.264) into the container of the output format. The input surface is an ImageReader (RGBA) of this process.
 * Not built: audio tracks (an audio source is accepted, the file has video only), Camera (camera1) sources,
 * pause/resume, max duration/size events, next output file.
 */
final class Recorder {
    static native long nEncOpen(int fd, int container, int w, int h, int fps, int bitrate);
    static native int nEncFrame(long h, java.nio.ByteBuffer rgba, int stride, int w, int hh, long ptsUs);
    static native long nEncClose(long h);
    static native int nRegister();

    static void install() {
        int r = nRegister();
        if (r != 0) D.log("app: MediaRecorder natives: " + r);
    }

    // MediaRecorderClient states (media_recorder_states)
    static final int IDLE = 0, INITIALIZED = 1, CONFIGURED = 2, PREPARED = 3, RECORDING = 4;
    static final class St {
        int state = IDLE, videoSource = -1, audioSource = -1, format = -1, videoEncoder = -1, w = 176, h = 144, fps = 30, bitrate = 0;
        int out = -1; ImageReader reader; long enc; Thread thread; volatile boolean run; long first = -1, frames, lastTs = Long.MIN_VALUE; String pkg;
    }
    static final Map<Object, St> ALL = new WeakHashMap<>();

    static St st(Object r) { synchronized (ALL) { return ALL.computeIfAbsent(r, k -> new St()); } }
    static IllegalStateException ise(String m) { return new IllegalStateException(m); }

    /** One native method of MediaRecorder (see camera_jni.c): its name and arguments. */
    static Object call(Object mr, String op, int a, int b, long l, Object o) throws Exception {
        St s = st(mr);
        synchronized (s) {
            switch (op) {
                case "native_setup": s.pkg = (String) o; return null;
                case "setVideoSource":
                    if (a < MediaRecorder.VideoSource.DEFAULT || a > MediaRecorder.VideoSource.SURFACE) throw new IllegalArgumentException("Invalid video source");
                    if (s.state > INITIALIZED) throw ise("setVideoSource called in an invalid state");
                    if (a == MediaRecorder.VideoSource.CAMERA || a == MediaRecorder.VideoSource.DEFAULT) throw new RuntimeException("setVideoSource failed.");   // camera1 not built
                    s.videoSource = a; s.state = INITIALIZED; return null;
                case "setAudioSource":
                    if (s.state > INITIALIZED) throw ise("setAudioSource called in an invalid state");
                    s.audioSource = a; s.state = INITIALIZED;
                    D.log("app: MediaRecorder: audio source " + a + " accepted, audio track not built (video only)");
                    return null;
                case "setOutputFormat":
                    if (s.state != INITIALIZED) throw ise("setOutputFormat called in an invalid state");
                    s.format = a; s.state = CONFIGURED; return null;
                case "setVideoEncoder":
                    if (s.state != CONFIGURED) throw ise("setVideoEncoder called in an invalid state");
                    s.videoEncoder = a; return null;
                case "setAudioEncoder":
                    if (s.state != CONFIGURED) throw ise("setAudioEncoder called in an invalid state");
                    return null;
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
                    if (eq > 0 && p.substring(0, eq).equals("video-param-encoding-bitrate")) s.bitrate = Integer.parseInt(p.substring(eq + 1).trim());
                    return null;
                }
                case "setMaxDuration": case "setMaxFileSize": case "setPrivacySensitive": case "native_enableDeviceCallback": return null;
                case "isPrivacySensitive": return 0;
                case "_setOutputFile":
                    if (s.state != CONFIGURED) throw ise("setOutputFile called in an invalid state");
                    s.out = android.os.ParcelFileDescriptor.dup((FileDescriptor) o).detachFd(); return null;
                case "_setNextOutputFile": throw ise("setNextOutputFile not supported");
                case "_prepare": {
                    if (s.state != CONFIGURED || s.out < 0) throw ise("prepare called in an invalid state");
                    if (s.videoSource != MediaRecorder.VideoSource.SURFACE) throw new IOException("prepare failed.");
                    if (s.videoEncoder != MediaRecorder.VideoEncoder.H264 && s.videoEncoder != MediaRecorder.VideoEncoder.DEFAULT) {
                        D.log("app: MediaRecorder: video encoder " + s.videoEncoder + " not built (H.264 only)");
                        throw new IOException("prepare failed.");
                    }
                    int container = s.format == MediaRecorder.OutputFormat.THREE_GPP ? 1 : s.format == MediaRecorder.OutputFormat.MPEG_2_TS ? 8 : 2;
                    s.enc = nEncOpen(s.out, container, s.w, s.h, s.fps, s.bitrate);
                    if (s.enc == 0) throw new IOException("prepare failed.");
                    s.reader = ImageReader.newInstance(s.w, s.h, PixelFormat.RGBA_8888, 4,
                            HardwareBuffer.USAGE_VIDEO_ENCODE | HardwareBuffer.USAGE_CPU_READ_OFTEN);
                    s.state = PREPARED;
                    return null;
                }
                case "getSurface":
                    if (s.state != PREPARED && s.state != RECORDING) throw ise("getSurface called in an invalid state");
                    return s.reader.getSurface();
                case "start":
                    if (s.state != PREPARED) throw ise("start called in an invalid state: " + s.state);
                    s.run = true;
                    s.thread = new Thread(() -> encode(s), "MediaRecorder");
                    s.thread.start();
                    s.state = RECORDING;
                    D.log("app: MediaRecorder: recording " + s.w + "x" + s.h);
                    return null;
                case "stop": {
                    if (s.state != RECORDING) throw ise("stop called in an invalid state: " + s.state);
                    finish(s);
                    if (s.frames == 0) throw new RuntimeException("stop failed.");   // no valid video data received
                    return null;
                }
                case "pause": case "resume": throw ise(op + " not supported");
                case "native_reset": case "release": case "native_finalize":
                    if (s.state == RECORDING) finish(s);
                    else if (s.enc != 0) { nEncClose(s.enc); s.enc = 0; }
                    if (s.reader != null) { s.reader.close(); s.reader = null; }
                    if (s.out >= 0) { try { android.os.ParcelFileDescriptor.adoptFd(s.out).close(); } catch (IOException e) {} s.out = -1; }
                    if (op.equals("native_reset")) { St n = new St(); n.pkg = s.pkg; synchronized (ALL) { ALL.put(mr, n); } }
                    else synchronized (ALL) { ALL.remove(mr); }
                    return null;
                case "getMaxAmplitude": return 0;
                case "native_setPreferredMicrophoneDirection": case "native_getPortId": return 0;
                case "setCamera": throw new RuntimeException("setCamera: camera1 not built");
                case "native_setInputSurface": throw new IllegalArgumentException("persistent input surfaces not built");
                case "native_getMetrics": return new android.os.PersistableBundle();
                default: throw ise("MediaRecorder." + op + " not built");
            }
        }
    }

    /** Recording thread: every frame of the input surface into the encoder, pts from the buffer timestamps. */
    static void encode(St s) {
        while (s.run) {
            Image img;
            try { img = s.reader.acquireNextImage(); } catch (IllegalStateException e) { img = null; }
            if (img == null) { try { Thread.sleep(3); } catch (InterruptedException e) { break; } continue; }
            try {
                if (img.getTimestamp() == s.lastTs) { try { Thread.sleep(3); } catch (InterruptedException e) { break; } continue; }
                long ts = img.getTimestamp();
                if (ts == s.lastTs || ts <= 0) continue;   // no new frame yet / the buffer before anything was queued
                s.lastTs = ts;
                if (s.first < 0) s.first = ts;
                Image.Plane p = img.getPlanes()[0];
                if (nEncFrame(s.enc, p.getBuffer(), p.getRowStride(), img.getWidth(), img.getHeight(), (ts - s.first) / 1000) == 0) s.frames++;
            } finally { img.close(); }
        }
    }

    static void finish(St s) throws InterruptedException {
        s.run = false;
        s.thread.join();
        long n = nEncClose(s.enc); s.enc = 0;
        s.state = IDLE;
        D.log("app: MediaRecorder: stopped, " + n + " frames");
    }
}
