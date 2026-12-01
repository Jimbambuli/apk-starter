package probe;

import android.graphics.PixelFormat;
import android.hardware.HardwareBuffer;
import android.media.Image;
import android.media.ImageReader;
import android.view.Surface;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MediaCodec.createInputSurface of an encoder (libwegc_media): the Surface is an ImageReader's (RGBA) of this process, as
 * MediaRecorder's (probe.Recorder); a thread hands its frames to the encoder with their timestamps until the codec stops.
 */
final class InputSurface {
    /** The producer waits for a free buffer and drops none (an ImageReader's queue drops, an encoder's does not). */
    static native void nWait(Surface s);
    static native boolean nFeed(long codec, java.nio.ByteBuffer rgba, int stride, int w, int h, long ptsUs);   // false: the encoder is behind
    static native void nEos(long codec);
    static final Map<Object, InputSurface> ALL = new ConcurrentHashMap<>();   // by identity: MediaCodec does not override equals

    final long codec;
    final ImageReader reader;
    final Thread thread;
    volatile boolean run = true, eos;
    long last = Long.MIN_VALUE;

    InputSurface(long codec, int w, int h) {
        this.codec = codec;
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4, HardwareBuffer.USAGE_VIDEO_ENCODE | HardwareBuffer.USAGE_CPU_READ_OFTEN);
        thread = new Thread(this::pump, "MediaCodec-input");
    }
    static Surface create(Object mc, long codec, int w, int h) {
        InputSurface s = new InputSurface(codec, w, h);
        ALL.put(mc, s);
        s.thread.start();
        Surface in = s.reader.getSurface();
        nWait(in);
        return in;
    }
    /** signalEndOfInputStream: what is queued, then the end. */
    static boolean end(Object mc) {
        InputSurface s = ALL.get(mc);
        if (s != null) s.eos = true;
        return s != null;
    }
    /** stop/reset/release: no frame reaches the codec any more. */
    static void close(Object mc) {
        InputSurface s = ALL.remove(mc);
        if (s == null) return;
        s.run = false;
        try { s.thread.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        s.reader.close();
    }
    void pump() {
        while (run) {
            Image img;
            try { img = reader.acquireNextImage(); } catch (IllegalStateException e) { img = null; }
            boolean got = false;
            if (img != null) try {
                long ts = img.getTimestamp();
                if (ts > 0 && ts != last) {   // else the buffer before anything was queued, or the same one again
                    got = true; last = ts;
                    Image.Plane p = img.getPlanes()[0];
                    while (run && !nFeed(codec, p.getBuffer(), p.getRowStride(), img.getWidth(), img.getHeight(), ts / 1000)) sleep();
                }
            } finally { img.close(); }
            if (got) continue;
            if (eos) { nEos(codec); return; }
            sleep();
        }
    }
    static void sleep() { try { Thread.sleep(3); } catch (InterruptedException e) { } }
}
