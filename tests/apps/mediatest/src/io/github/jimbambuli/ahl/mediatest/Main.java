package io.github.jimbambuli.ahl.mediatest;

import android.app.Activity;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import java.io.File;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Media test app (smoke "media"): MediaCodecList, MediaExtractor, MediaCodec (sync and callback mode, ByteBuffer and
 * Surface output), MediaMuxer (remux, encoder output), MediaPlayer with a SurfaceView, and a MediaCodec + AudioTrack
 * player as ExoPlayer plays. Public SDK only; results are "MEDIA ..." lines on stderr. Test media (made by the smoke
 * test with the host's ffmpeg) are in the app's own storage (getFilesDir), as are its outputs. The decoders are chosen by
 * type (the first of MediaCodecList: AHL's hardware decoder c2.ahl.TYPE.decoder where the machine decodes the type) and,
 * for comparison, AOSP's software decoders c2.android.TYPE.decoder by name.
 */
public class Main extends Activity implements SurfaceHolder.Callback {
    String DIR;
    static void log(String s) { System.err.println("MEDIA " + s); }
    SurfaceView view;
    final CountDownLatch surfaceReady = new CountDownLatch(1);
    volatile Surface surface;
    volatile SurfaceHolder holder;
    boolean surfaceTried;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        DIR = getFilesDir() + "/";
        // as a video app keeps the display on while it plays (else PowerManager's screen-off timeout of 60 s ends the Surface)
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        view = new SurfaceView(this);
        view.getHolder().setFixedSize(640, 480);
        view.getHolder().addCallback(this);
        setContentView(view);
        new Thread(this::run, "mediatest").start();
    }
    @Override public void surfaceCreated(SurfaceHolder h) { log("surface created"); holder = h; surface = h.getSurface(); surfaceReady.countDown(); }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { log("surface changed " + w + "x" + hh); }
    @Override public void surfaceDestroyed(SurfaceHolder h) { log("surface destroyed"); }

    void run() {
        String[] steps = {"list", "extract", "bytes", "async", "remux", "encode", "insurface", "noeos", "broken", "surface", "player", "http", "avplayer", "recorder", "perf"};
        for (String s : steps) {
            try {
                switch (s) {
                    case "list": list(); break;
                    case "extract": extract(DIR + "quad.mp4"); break;
                    case "bytes": bytes(); break;
                    case "async": async(firstDecoder("video/avc"), DIR + "quad.mp4"); break;
                    case "remux": remux(DIR + "quad.mp4", DIR + "remux.mp4"); break;
                    case "encode":   // AOSP's software encoder, and the one by type if that is another (VA-API where the machine encodes)
                        encode(DIR + "enc.mp4", "c2.android.avc.encoder");
                        if (!"c2.android.avc.encoder".equals(firstEncoder("video/avc"))) encode(DIR + "enc-hw.mp4", firstEncoder("video/avc"));
                        break;
                    case "insurface":
                        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos())
                            for (String t : new String[] {"video/avc", "video/hevc"}) if (i.isEncoder() && !i.isAlias() && i.getSupportedTypes()[0].equals(t))
                                inputSurface(i.getName(), t, DIR + "in-" + (t.equals("video/avc") ? "" : "hevc-") + (i.isHardwareAccelerated() ? "hw" : "sw") + ".mp4");
                        break;
                    case "noeos":
                        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos())
                            for (String t : new String[] {"video/avc", "video/hevc"}) if (i.isEncoder() && !i.isAlias() && i.getSupportedTypes()[0].equals(t))
                                for (int interval = 0; interval < 2; interval++)
                                    for (int k = 0; k < 4; k++) noEos(i.getName(), t, interval, DIR + "noeos-" + i.getName() + "-" + interval + k + ".bin");
                        break;
                    case "broken": broken(); break;
                    case "surface":   // the first decoder by type (VA-API where the machine has it; held for a screenshot), the software ones
                        if (!waitSurface()) break;
                        surfaceDecode(firstDecoder("video/avc"), DIR + "quad.mp4", true);
                        surfaceDecode("c2.android.avc.decoder", DIR + "quad.mp4", false);
                        surfaceDecode(firstDecoder("video/x-vnd.on2.vp9"), DIR + "quad.webm", false);
                        surfaceDecode("c2.android.vp9.decoder", DIR + "quad.webm", false);
                        break;
                    case "player": waitSurface(); player(DIR + "quad.mp4"); break;   // without a Surface: sound only
                    case "http": http(); break;
                    case "avplayer": waitSurface(); avplayer(DIR + "tone2.mp4"); break;
                    case "recorder": recorder(DIR + "rec.mp4"); break;
                    case "perf": if (waitSurface()) { log("perf start"); perf(); } break;
                }
            } catch (Throwable e) { log(s + " FAILED " + e); e.printStackTrace(); }
        }
        log("done");
    }
    boolean waitSurface() throws InterruptedException {
        if (surfaceReady.await(surfaceTried ? 0 : 15, TimeUnit.SECONDS) && surface != null && surface.isValid()) return true;
        surfaceTried = true;
        log("no surface");
        return false;
    }

    // ---- MediaCodecList ----
    static String firstDecoder(String mime) {
        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos())
            if (!i.isEncoder()) for (String t : i.getSupportedTypes()) if (t.equalsIgnoreCase(mime)) return i.getName();
        return null;
    }
    static String firstEncoder(String mime) {
        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos())
            if (i.isEncoder()) for (String t : i.getSupportedTypes()) if (t.equalsIgnoreCase(mime)) return i.getName();
        return null;
    }
    static boolean listed(String name) {
        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos()) if (i.getName().equals(name)) return true;
        return false;
    }
    void list() throws Exception {
        MediaCodecInfo[] all = new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos();
        for (MediaCodecInfo i : all) {
            String t = i.getSupportedTypes()[0];
            MediaCodecInfo.CodecCapabilities c = i.getCapabilitiesForType(t);
            String extra = c.getVideoCapabilities() != null ? " sizes " + c.getVideoCapabilities().getSupportedWidths() + "x" + c.getVideoCapabilities().getSupportedHeights()
                    : c.getAudioCapabilities() != null ? " rates " + c.getAudioCapabilities().getSupportedSampleRateRanges().length : "";
            log("codec " + i.getName() + " " + t + " encoder=" + i.isEncoder() + " hw=" + i.isHardwareAccelerated() + " sw=" + i.isSoftwareOnly()
                    + " profiles " + c.profileLevels.length + extra);
        }
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", 1920, 1080);
        MediaCodecList l = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        log("list " + all.length + " codecs; findDecoderForFormat avc 1080p " + l.findDecoderForFormat(f)
                + " vp9 " + l.findDecoderForFormat(MediaFormat.createVideoFormat("video/x-vnd.on2.vp9", 1280, 720))
                + " aac " + l.findDecoderForFormat(MediaFormat.createAudioFormat("audio/mp4a-latm", 48000, 2))
                + " avc encoder " + l.findEncoderForFormat(MediaFormat.createVideoFormat("video/avc", 640, 480)));
        MediaCodec c = MediaCodec.createDecoderByType("video/avc");
        log("createDecoderByType video/avc -> " + c.getName() + " info " + c.getCodecInfo().getName());
        c.release();
    }

    // ---- MediaExtractor ----
    static String fmt(MediaFormat f) {
        StringBuilder s = new StringBuilder(f.getString(MediaFormat.KEY_MIME));
        for (String k : new String[] {"width", "height", "sample-rate", "channel-count", "durationUs"})
            if (f.containsKey(k)) s.append(' ').append(k).append('=').append(k.equals("durationUs") ? f.getLong(k) : f.getInteger(k));
        for (String k : new String[] {"csd-0", "csd-1"}) if (f.containsKey(k)) {
            ByteBuffer b = f.getByteBuffer(k); s.append(' ').append(k).append('=').append(b.remaining());
            if (b.remaining() > 4) s.append(String.format("(%02x%02x%02x%02x%02x)", b.get(0), b.get(1), b.get(2), b.get(3), b.get(4)));
        }
        return s.toString();
    }
    void extract(String path) throws Exception {
        MediaExtractor x = new MediaExtractor();
        x.setDataSource(path);
        int n = x.getTrackCount();
        for (int i = 0; i < n; i++) { log("extract track " + i + " " + fmt(x.getTrackFormat(i))); x.selectTrack(i); }
        ByteBuffer b = ByteBuffer.allocate(1 << 20);
        int[] samples = new int[n]; int sync = 0; long last = -1; boolean annexb = true;
        while (true) {
            int sz = x.readSampleData(b, 0);
            if (sz < 0) break;
            int t = x.getSampleTrackIndex();
            samples[t]++;
            if ((x.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 && t == 0) sync++;
            if (t == 0 && samples[0] == 1) annexb = b.get(0) == 0 && b.get(1) == 0 && (b.get(2) == 1 || b.get(3) == 1);
            last = x.getSampleTime();
            x.advance();
        }
        log("extract samples " + java.util.Arrays.toString(samples) + " sync " + sync + " annexb " + annexb + " last " + last);
        x.seekTo(1000000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        log("extract seek 1000000 -> " + x.getSampleTime() + " track " + x.getSampleTrackIndex());
        x.release();
    }
    static int track(MediaExtractor x, String prefix) {
        for (int i = 0; i < x.getTrackCount(); i++) if (x.getTrackFormat(i).getString(MediaFormat.KEY_MIME).startsWith(prefix)) return i;
        return -1;
    }

    // ---- ByteBuffer decode: SHA-256 over all frames (I420, stride = width), compared with the host's ffmpeg ----
    /** Damaged files (media.sh): everything that reads them ends, with whatever result; software decoders (a driver is another matter). */
    void broken() {
        java.io.File[] files = new java.io.File(DIR + "broken").listFiles();
        int opened = 0, frames = 0;
        for (java.io.File f : files) {
            try { frames += brokenDecode(f.getPath()); opened++; } catch (Exception e) { }
            android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
            try { r.setDataSource(f.getPath()); r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION); r.getEmbeddedPicture(); r.getFrameAtTime(1000000); } catch (Exception e) { }
            try { r.release(); } catch (Exception e) { }
        }
        log("broken files " + files.length + " opened " + opened + " outputs " + frames);
    }
    int brokenDecode(String path) throws Exception {
        MediaExtractor x = new MediaExtractor();
        int outputs = 0;
        try {
            x.setDataSource(path);
            for (int t = 0; t < Math.min(x.getTrackCount(), 4); t++) {
                MediaFormat in = x.getTrackFormat(t);
                x.selectTrack(t);
                String name = null;
                for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos())
                    if (name == null && !i.isEncoder() && i.isSoftwareOnly() && java.util.Arrays.asList(i.getSupportedTypes()).contains(in.getString(MediaFormat.KEY_MIME))) name = i.getName();
                if (name == null) { x.unselectTrack(t); continue; }
                MediaCodec c = MediaCodec.createByCodecName(name);
                try {
                    c.configure(in, null, null, 0);
                    c.start();
                    MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                    boolean eos = false;
                    for (long end = SystemClock.elapsedRealtime() + 3000; SystemClock.elapsedRealtime() < end; ) {
                        int i = eos ? -1 : c.dequeueInputBuffer(5000);
                        if (i >= 0) {
                            int n = x.readSampleData(c.getInputBuffer(i), 0);
                            c.queueInputBuffer(i, 0, Math.max(n, 0), Math.max(x.getSampleTime(), 0), n < 0 ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                            eos = n < 0;
                            x.advance();
                        }
                        int o = c.dequeueOutputBuffer(bi, 5000);
                        if (o >= 0) { outputs++; c.releaseOutputBuffer(o, false); if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break; }
                    }
                } catch (Exception e) {
                } finally { c.release(); x.unselectTrack(t); }
            }
        } finally { x.release(); }
        return outputs;
    }
    void bytes() throws Exception {
        decodeBytes(firstDecoder("video/avc"), DIR + "quad.mp4");
        decodeBytes(firstDecoder("video/x-vnd.on2.vp9"), DIR + "quad.webm");
        if (!firstDecoder("video/avc").equals("c2.android.avc.decoder")) decodeBytes("c2.android.avc.decoder", DIR + "quad.mp4");
        if (!firstDecoder("video/x-vnd.on2.vp9").equals("c2.android.vp9.decoder")) decodeBytes("c2.android.vp9.decoder", DIR + "quad.webm");
        decodeAudio("c2.android.aac.decoder", DIR + "quad.mp4");
    }
    void decodeBytes(String name, String path) throws Exception {
        MediaExtractor x = new MediaExtractor(); x.setDataSource(path);
        int t = track(x, "video/"); x.selectTrack(t);
        MediaFormat in = x.getTrackFormat(t);
        MediaCodec c = MediaCodec.createByCodecName(name);
        in.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar);
        c.configure(in, null, null, 0);
        c.start();
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        boolean inEos = false; int frames = 0, w = 0, h = 0, stride = 0; long t0 = SystemClock.elapsedRealtime(); long lastPts = -1; boolean ordered = true;
        byte[] tmp = new byte[0];
        while (true) {
            if (!inEos) {
                int i = c.dequeueInputBuffer(10000);
                if (i >= 0) {
                    ByteBuffer ib = c.getInputBuffer(i);
                    int sz = x.readSampleData(ib, 0);
                    if (sz < 0) { c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true; }
                    else { c.queueInputBuffer(i, 0, sz, x.getSampleTime(), x.getSampleFlags() & 1); x.advance(); }
                }
            }
            int o = c.dequeueOutputBuffer(bi, 10000);
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat f = c.getOutputFormat();
                w = f.getInteger("width"); h = f.getInteger("height"); stride = f.containsKey("stride") ? f.getInteger("stride") : w;
                log("bytes " + name + " format " + w + "x" + h + " stride " + stride + " color " + f.getInteger("color-format"));
            } else if (o >= 0) {
                if (bi.size > 0) {
                    ByteBuffer ob = c.getOutputBuffer(o);
                    if (tmp.length < bi.size) tmp = new byte[bi.size];
                    ob.get(tmp, 0, bi.size); md.update(tmp, 0, bi.size); frames++;
                    if (bi.presentationTimeUs < lastPts) ordered = false;
                    lastPts = bi.presentationTimeUs;
                }
                c.releaseOutputBuffer(o, false);
                if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
            if (SystemClock.elapsedRealtime() - t0 > 30000) { log("bytes " + name + " timeout"); break; }
        }
        c.stop(); c.release(); x.release();
        log("bytes " + name + " frames " + frames + " ordered " + ordered + " sha256 " + hex(md.digest()) + " in " + (SystemClock.elapsedRealtime() - t0) + " ms");
    }
    static String hex(byte[] d) { StringBuilder s = new StringBuilder(); for (byte b : d) s.append(String.format("%02x", b)); return s.toString(); }
    void decodeAudio(String name, String path) throws Exception {
        MediaExtractor x = new MediaExtractor(); x.setDataSource(path);
        int t = track(x, "audio/"); x.selectTrack(t);
        MediaCodec c = MediaCodec.createByCodecName(name);
        c.configure(x.getTrackFormat(t), null, null, 0); c.start();
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        boolean inEos = false; long samples = 0; int zc = 0; short prev = 0; int ch = 1, rate = 0;
        ByteBuffer[] outs = c.getOutputBuffers();   // legacy array API (INFO_OUTPUT_BUFFERS_CHANGED)
        while (true) {
            if (!inEos) {
                int i = c.dequeueInputBuffer(10000);
                if (i >= 0) {
                    int sz = x.readSampleData(c.getInputBuffers()[i], 0);
                    if (sz < 0) { c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true; }
                    else { c.queueInputBuffer(i, 0, sz, x.getSampleTime(), 0); x.advance(); }
                }
            }
            int o = c.dequeueOutputBuffer(bi, 10000);
            if (o == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) outs = c.getOutputBuffers();
            else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { ch = c.getOutputFormat().getInteger("channel-count"); rate = c.getOutputFormat().getInteger("sample-rate"); }
            else if (o >= 0) {
                ByteBuffer ob = outs[o].duplicate(); ob.position(bi.offset); ob.limit(bi.offset + bi.size);
                java.nio.ShortBuffer s = ob.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer();
                for (int k = 0; k < s.remaining(); k += ch) { short v = s.get(k); if ((v >= 0) != (prev >= 0)) zc++; prev = v; samples++; }
                c.releaseOutputBuffer(o, false);
                if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        }
        c.stop(); c.release(); x.release();
        log("audio " + name + " rate " + rate + " channels " + ch + " samples " + samples + " zero-crossings/s " + (rate > 0 ? zc * (long) rate / Math.max(1, samples) : 0));
    }

    // ---- callback (async) mode: same frames as the sync decode ----
    void async(String name, String path) throws Exception {
        MediaExtractor x = new MediaExtractor(); x.setDataSource(path);
        int t = track(x, "video/"); x.selectTrack(t);
        MediaFormat in = x.getTrackFormat(t);
        in.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar);
        MediaCodec c = MediaCodec.createByCodecName(name);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        CountDownLatch done = new CountDownLatch(1);
        int[] frames = {0};
        android.os.HandlerThread ht = new android.os.HandlerThread("cb"); ht.start();
        c.setCallback(new MediaCodec.Callback() {
            boolean eos;
            @Override public void onInputBufferAvailable(MediaCodec mc, int i) {
                if (eos) return;
                int sz = x.readSampleData(mc.getInputBuffer(i), 0);
                if (sz < 0) { mc.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eos = true; }
                else { mc.queueInputBuffer(i, 0, sz, x.getSampleTime(), 0); x.advance(); }
            }
            @Override public void onOutputBufferAvailable(MediaCodec mc, int i, MediaCodec.BufferInfo bi) {
                if (bi.size > 0) { ByteBuffer b = mc.getOutputBuffer(i); byte[] a = new byte[bi.size]; b.get(a); md.update(a); frames[0]++; }
                mc.releaseOutputBuffer(i, false);
                if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) done.countDown();
            }
            @Override public void onError(MediaCodec mc, MediaCodec.CodecException e) { log("async error " + e); done.countDown(); }
            @Override public void onOutputFormatChanged(MediaCodec mc, MediaFormat f) { log("async format " + f.getInteger("width") + "x" + f.getInteger("height")); }
        }, new android.os.Handler(ht.getLooper()));
        c.configure(in, null, null, 0);
        c.start();
        boolean ok = done.await(30, TimeUnit.SECONDS);
        c.stop(); c.release(); x.release(); ht.quitSafely();
        log("async " + name + " frames " + frames[0] + " eos " + ok + " sha256 " + hex(md.digest()));
    }

    // ---- MediaMuxer: extractor -> muxer copy of every track ----
    void remux(String src, String dst) throws Exception {
        MediaExtractor x = new MediaExtractor(); x.setDataSource(src);
        new File(dst).delete();
        MediaMuxer m = new MediaMuxer(dst, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int n = x.getTrackCount(); int[] map = new int[n];
        for (int i = 0; i < n; i++) { x.selectTrack(i); map[i] = m.addTrack(x.getTrackFormat(i)); }
        m.setOrientationHint(90);
        m.start();
        ByteBuffer b = ByteBuffer.allocateDirect(1 << 20); MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo(); int count = 0;
        while (true) {
            int sz = x.readSampleData(b, 0);
            if (sz < 0) break;
            bi.set(0, sz, x.getSampleTime(), (x.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            m.writeSampleData(map[x.getSampleTrackIndex()], b, bi); count++;
            x.advance();
        }
        m.stop(); m.release(); x.release();
        log("remux " + dst + " samples " + count + " bytes " + new File(dst).length());
    }

    // ---- encoder with an input surface: 30 frames drawn by Canvas (red, green, blue, 10 each), muxed ----
    void inputSurface(String codec, String mime, String dst) throws Exception {
        int w = 320, h = 240;
        MediaFormat f = MediaFormat.createVideoFormat(mime, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 1000000); f.setInteger(MediaFormat.KEY_FRAME_RATE, 30); f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec c = MediaCodec.createByCodecName(codec);
        c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        android.view.Surface s = c.createInputSurface();
        c.start();
        MediaMuxer m = new MediaMuxer(dst, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        new Thread(() -> {
            int[] col = {0xffff0000, 0xff00ff00, 0xff0000ff};
            for (int i = 0; i < 30; i++) {
                android.graphics.Canvas k = s.lockCanvas(null);
                k.drawColor(col[i / 10]);
                s.unlockCanvasAndPost(k);
                try { Thread.sleep(33); } catch (InterruptedException e) { }
            }
            c.signalEndOfInputStream();
        }).start();
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        int track = -1, n = 0;
        long end = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < end) {
            int i = c.dequeueOutputBuffer(bi, 100000);
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = m.addTrack(c.getOutputFormat()); m.start(); }
            if (i < 0) continue;
            if (bi.size > 0 && (bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) { m.writeSampleData(track, c.getOutputBuffer(i), bi); n++; }
            c.releaseOutputBuffer(i, false);
            if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
        }
        c.stop(); c.release(); m.stop(); m.release(); s.release();
        log("insurface " + codec + " packets " + n + " bytes " + new File(dst).length());
    }

    // ---- an encoder that is released (k even: stopped and released) without its end of stream; the caller opens the next at once ----
    void noEos(String codec, String mime, int interval, String dst) throws Exception {
        int w = 320, h = 240;
        MediaFormat f = MediaFormat.createVideoFormat(mime, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 1000000); f.setInteger(MediaFormat.KEY_FRAME_RATE, 30); f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, interval);
        MediaCodec c = MediaCodec.createByCodecName(codec);
        c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); c.start();
        byte[] frame = new byte[w * h * 3 / 2];
        java.util.Arrays.fill(frame, (byte) 128);
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        int in = 0, out = 0;
        long end = SystemClock.elapsedRealtime() + 10000;
        try (java.io.FileOutputStream o = new java.io.FileOutputStream(dst)) {
            while (out < 5 && SystemClock.elapsedRealtime() < end) {
                int i = in < 8 ? c.dequeueInputBuffer(1000) : -1;
                if (i >= 0) {
                    // YUV420Flexible: the planes as the codec lays them out (its input Image)
                    android.media.Image im = c.getInputImage(i);
                    android.media.Image.Plane[] pl = im.getPlanes();
                    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++)
                        pl[0].getBuffer().put(y * pl[0].getRowStride() + x * pl[0].getPixelStride(), (byte) (16 + (x + in * 8) % 220));
                    for (int q = 1; q < 3; q++) for (int y = 0; y < h / 2; y++) for (int x = 0; x < w / 2; x++)
                        pl[q].getBuffer().put(y * pl[q].getRowStride() + x * pl[q].getPixelStride(), (byte) 128);
                    c.queueInputBuffer(i, 0, frame.length, in++ * 33333L, 0);
                }
                int k = c.dequeueOutputBuffer(bi, 1000);
                if (k < 0) continue;
                byte[] b = new byte[bi.size];
                c.getOutputBuffer(k).get(b); o.write(b);
                if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) out++;
                c.releaseOutputBuffer(k, false);
            }
        }
        if (dst.endsWith("0.bin") || dst.endsWith("2.bin")) c.stop();
        c.release();
        log("noeos " + codec + " interval " + interval + " packets " + out);
    }

    // ---- encoders + muxer (what a camera recording does): H.264 from I420 frames (by the video encoder name), AAC from PCM ----
    void encode(String dst, String name) throws Exception {
        int w = 320, h = 240, fps = 30, nf = 30;
        MediaFormat vf = MediaFormat.createVideoFormat("video/avc", w, h);
        vf.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        vf.setInteger(MediaFormat.KEY_BIT_RATE, 1000000); vf.setInteger(MediaFormat.KEY_FRAME_RATE, fps); vf.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec ve = MediaCodec.createByCodecName(name);
        ve.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); ve.start();
        MediaFormat af = MediaFormat.createAudioFormat("audio/mp4a-latm", 48000, 1);
        af.setInteger(MediaFormat.KEY_BIT_RATE, 96000); af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        MediaCodec ae = MediaCodec.createEncoderByType("audio/mp4a-latm");
        ae.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); ae.start();
        log("encode with " + ve.getName() + " and " + ae.getName());
        new File(dst).delete();
        MediaMuxer m = new MediaMuxer(dst, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int[] tr = {-1, -1}; int[] outs = {0, 0}; boolean[] eos = {false, false};
        MediaCodec[] enc = {ve, ae};
        ArrayList<Object[]> pending = new ArrayList<>();
        int vIn = 0, aIn = 0, aTotal = 48000; boolean started = false;
        byte[] frame = new byte[w * h * 3 / 2];
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        long t0 = SystemClock.elapsedRealtime();
        while (!(eos[0] && eos[1]) && SystemClock.elapsedRealtime() - t0 < 30000) {
            if (vIn <= nf) {
                int i = ve.dequeueInputBuffer(1000);
                if (i >= 0) {
                    if (vIn == nf) ve.queueInputBuffer(i, 0, 0, vIn * 1000000L / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    else {
                        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) frame[y * w + x] = (byte) ((x + vIn * 4) & 0xff);   // moving gradient
                        java.util.Arrays.fill(frame, w * h, frame.length, (byte) 128);
                        ve.getInputBuffer(i).put(frame);
                        ve.queueInputBuffer(i, 0, frame.length, vIn * 1000000L / fps, 0);
                    }
                    vIn++;
                }
            }
            if (aIn <= aTotal) {
                int i = ae.dequeueInputBuffer(1000);
                if (i >= 0) {
                    if (aIn == aTotal) { ae.queueInputBuffer(i, 0, 0, aIn * 1000000L / 48000, MediaCodec.BUFFER_FLAG_END_OF_STREAM); aIn++; }
                    else {
                        ByteBuffer ib = ae.getInputBuffer(i).order(java.nio.ByteOrder.LITTLE_ENDIAN); int n = Math.min(ib.remaining() / 2, aTotal - aIn);   // the encoder's input buffers are as large as it wants
                        for (int k = 0; k < n; k++) ib.putShort((short) (8000 * Math.sin(2 * Math.PI * 440 * (aIn + k) / 48000)));
                        ae.queueInputBuffer(i, 0, n * 2, aIn * 1000000L / 48000, 0); aIn += n;
                    }
                }
            }
            for (int k = 0; k < 2; k++) {
                if (eos[k]) continue;
                int o = enc[k].dequeueOutputBuffer(bi, 1000);
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = enc[k].getOutputFormat(); log("encode " + (k == 0 ? "video" : "audio") + " format " + fmt(of));
                    tr[k] = m.addTrack(of);
                    if (tr[0] >= 0 && tr[1] >= 0) { m.start(); started = true; for (Object[] p : pending) m.writeSampleData((Integer) p[0] == 0 ? tr[0] : tr[1], (ByteBuffer) p[1], (MediaCodec.BufferInfo) p[2]); pending.clear(); }
                } else if (o >= 0) {
                    ByteBuffer ob = enc[k].getOutputBuffer(o);
                    if (bi.size > 0 && (bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        outs[k]++;
                        if (started) m.writeSampleData(tr[k], ob, bi);
                        else { ByteBuffer c = ByteBuffer.allocate(bi.size); c.put(ob); c.flip(); MediaCodec.BufferInfo b2 = new MediaCodec.BufferInfo(); b2.set(0, bi.size, bi.presentationTimeUs, bi.flags); pending.add(new Object[] {k, c, b2}); }
                    }
                    enc[k].releaseOutputBuffer(o, false);
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos[k] = true;
                }
            }
        }
        ve.stop(); ve.release(); ae.stop(); ae.release();
        if (started) m.stop();
        m.release();
        log("encode " + dst + " video packets " + outs[0] + " audio packets " + outs[1] + " bytes " + new File(dst).length());
    }

    // ---- MediaCodec to a Surface ----
    // the codec renders into the SurfaceView's Surface (its output buffers are the Surface's); hold: the last frame stays
    // until the smoke test has its screenshot (the file "shot-done" in the app's storage, at most 20 s)
    void surfaceDecode(String name, String path, boolean hold) throws Exception {
        MediaExtractor x = new MediaExtractor(); x.setDataSource(path);
        int t = track(x, "video/"); x.selectTrack(t);
        MediaCodec c = MediaCodec.createByCodecName(name);
        int[] rendered = {0};
        android.os.HandlerThread ht = new android.os.HandlerThread("rendered"); ht.start();
        c.setOnFrameRenderedListener((mc, pts, ns) -> rendered[0]++, new android.os.Handler(ht.getLooper()));
        c.configure(x.getTrackFormat(t), surface, null, 0); c.start();
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        boolean inEos = false; int frames = 0; long base = System.nanoTime() + 100_000_000L; long first = -1;
        while (true) {
            if (!inEos) {
                int i = c.dequeueInputBuffer(5000);
                if (i >= 0) {
                    int sz = x.readSampleData(c.getInputBuffer(i), 0);
                    if (sz < 0) { c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true; }
                    else { c.queueInputBuffer(i, 0, sz, x.getSampleTime(), 0); x.advance(); }
                }
            }
            int o = c.dequeueOutputBuffer(bi, 5000);
            if (o >= 0) {
                if (first < 0) first = bi.presentationTimeUs;
                boolean eos = (bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                if (!eos) frames++;
                // presentation time as a player would give it (30 fps from the stream's timestamps)
                long at = base + (bi.presentationTimeUs - first) * 1000;
                while (at - System.nanoTime() > 50_000_000L) SystemClock.sleep(10);
                c.releaseOutputBuffer(o, at);
                if (eos) break;
            }
        }
        SystemClock.sleep(200);
        if (hold) {
            File done = new File(DIR + "shot-done");
            log("surface " + name + " holding the last frame");
            for (long end = SystemClock.elapsedRealtime() + 20000; !done.exists() && SystemClock.elapsedRealtime() < end; ) SystemClock.sleep(50);
        }
        c.stop(); c.release(); x.release(); ht.quitSafely();
        log("surface " + name + " frames " + frames + " rendered " + rendered[0]);
    }

    // ---- MediaPlayer with the SurfaceView (picture + sound) ----
    void player(String path) throws Exception {
        // created on its own looper thread: its events (completion, video size) do not depend on the UI thread
        android.os.HandlerThread ht = new android.os.HandlerThread("player"); ht.start();
        MediaPlayer[] made = {null}; CountDownLatch made1 = new CountDownLatch(1);
        new android.os.Handler(ht.getLooper()).post(() -> { made[0] = new MediaPlayer(); made1.countDown(); });
        made1.await();
        MediaPlayer mp = made[0];
        CountDownLatch done = new CountDownLatch(1);
        int[] size = {0, 0};
        mp.setOnCompletionListener(p -> done.countDown());
        mp.setOnErrorListener((p, what, extra) -> { log("player error " + what + " " + extra); done.countDown(); return true; });
        mp.setOnVideoSizeChangedListener((p, w, h) -> { size[0] = w; size[1] = h; });
        mp.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build());
        if (holder != null) mp.setDisplay(holder);
        mp.setDataSource(path);
        mp.prepare();
        log("player prepared duration " + mp.getDuration() + " video " + mp.getVideoWidth() + "x" + mp.getVideoHeight());
        mp.start();
        boolean ok = done.await(20, TimeUnit.SECONDS);
        log("player completed " + ok + " position " + mp.getCurrentPosition() + " size-event " + size[0] + "x" + size[1]);
        mp.release(); ht.quitSafely();
    }

    // ---- MediaPlayer from an http source: mediaserver reads through the app's IMediaHTTPService and IMediaHTTPConnection
    // (the smoke test serves the app's files on the port in the file "http-port") ----
    void http() throws Exception {
        String port = new String(java.nio.file.Files.readAllBytes(new File(DIR + "http-port").toPath())).trim();
        MediaPlayer mp = new MediaPlayer();
        CountDownLatch done = new CountDownLatch(1);
        mp.setOnCompletionListener(p -> done.countDown());
        mp.setOnErrorListener((p, what, extra) -> { log("http error " + what + " " + extra); done.countDown(); return true; });
        mp.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build());
        mp.setDataSource("http://127.0.0.1:" + port + "/quad.mp4");
        mp.prepare();
        log("http prepared duration " + mp.getDuration() + " video " + mp.getVideoWidth() + "x" + mp.getVideoHeight());
        mp.start();
        boolean ok = done.await(20, TimeUnit.SECONDS);
        log("http completed " + ok + " position " + mp.getCurrentPosition());
        mp.release();
    }

    // ---- MediaRecorder (in mediaserver) from a Surface the app draws, its events back to the app (IMediaRecorderClient):
    // the maximal duration ends the recording ----
    void recorder(String dst) throws Exception {
        new File(dst).delete();
        android.media.MediaRecorder r = new android.media.MediaRecorder(this);
        CountDownLatch max = new CountDownLatch(1);
        r.setOnInfoListener((mr, what, extra) -> { log("recorder info " + what); if (what == android.media.MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) max.countDown(); });
        r.setOnErrorListener((mr, what, extra) -> log("recorder error " + what + " " + extra));
        r.setVideoSource(android.media.MediaRecorder.VideoSource.SURFACE);
        r.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4);
        r.setVideoEncoder(android.media.MediaRecorder.VideoEncoder.H264);
        r.setVideoSize(320, 240); r.setVideoFrameRate(30); r.setVideoEncodingBitRate(1000000);
        r.setMaxDuration(2000);
        r.setOutputFile(dst);
        r.prepare();
        Surface in = r.getSurface();
        r.start();
        int frames = 0;
        android.graphics.Paint paint = new android.graphics.Paint();
        int[] col = {0xffff0000, 0xff00ff00, 0xff0000ff};
        for (long end = SystemClock.elapsedRealtime() + 5000; max.getCount() > 0 && SystemClock.elapsedRealtime() < end; frames++) {
            android.graphics.Canvas c;
            try { c = in.lockCanvas(null); }
            catch (IllegalArgumentException e) {   // the recorder stopped at its maximal duration: its Surface is abandoned
                if (max.await(1, TimeUnit.SECONDS)) break;
                throw e;
            }
            c.drawColor(col[frames / 10 % 3]);
            in.unlockCanvasAndPost(c);
            SystemClock.sleep(33);
        }
        boolean reached = max.getCount() == 0;
        try { r.stop(); } catch (RuntimeException e) { log("recorder stop " + e); }
        r.release();
        log("recorder max duration reached " + reached + " frames drawn " + frames + " bytes " + new File(dst).length());
    }

    // ---- MediaCodec video (Surface) + MediaCodec audio (AudioTrack), clocked by the audio as ExoPlayer does ----
    void avplayer(String path) throws Exception {
        MediaExtractor vx = new MediaExtractor(); vx.setDataSource(path);
        MediaExtractor ax = new MediaExtractor(); ax.setDataSource(path);
        int vt = track(vx, "video/"), at = track(ax, "audio/"); vx.selectTrack(vt); ax.selectTrack(at);
        MediaFormat vf = vx.getTrackFormat(vt), af = ax.getTrackFormat(at);
        MediaCodec vd = MediaCodec.createDecoderByType(vf.getString(MediaFormat.KEY_MIME));
        MediaCodec ad = MediaCodec.createDecoderByType(af.getString(MediaFormat.KEY_MIME));
        vd.configure(vf, surface, null, 0); ad.configure(af, null, null, 0); vd.start(); ad.start();
        int rate = af.getInteger(MediaFormat.KEY_SAMPLE_RATE), ch = af.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        AudioTrack tr = new AudioTrack.Builder().setAudioFormat(new AudioFormat.Builder().setSampleRate(rate)
                .setChannelMask(ch == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STREAM).build();
        tr.play();
        log("avplayer " + vd.getName() + " + " + ad.getName() + " -> AudioTrack " + rate + " Hz");
        android.media.AudioManager am = getSystemService(android.media.AudioManager.class);
        log("avsync track buffer " + tr.getBufferSizeInFrames() + " capacity " + tr.getBufferCapacityInFrames() + " frames; output "
                + am.getProperty(android.media.AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER) + " frames per buffer at "
                + am.getProperty(android.media.AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE) + " Hz");
        // measurement: the clock's steps (wall ms between changes of the head position, frames per change), the time blocked
        // in write, each frame's lag behind the clock at its release and behind the audio heard (getTimestamp)
        StringBuilder steps = new StringBuilder(), lags = new StringBuilder(), heard = new StringBuilder();
        long lastHead = 0, lastHeadNs = System.nanoTime(), maxBlockNs = 0, sumBlockNs = 0; int blocks = 0;
        log("avsync clocks wall " + System.currentTimeMillis() + " ms monotonic " + System.nanoTime() + " ns uptime " + SystemClock.uptimeMillis()
                + " ms boottime " + SystemClock.elapsedRealtimeNanos() + " ns zone " + java.util.TimeZone.getDefault().getID() + " date " + new java.util.Date());
        final java.util.concurrent.ConcurrentHashMap<Long, Long> releasedNs = new java.util.concurrent.ConcurrentHashMap<>();
        final StringBuilder latched = new StringBuilder();
        android.os.HandlerThread rht = new android.os.HandlerThread("avrendered"); rht.start();
        vd.setOnFrameRenderedListener((mc, pts, ns) -> { Long r = releasedNs.get(pts); if (r != null) synchronized (latched) { if (latched.length() == 0) latched.append(" first ").append(ns).append(" released ").append(r).append(':'); latched.append(' ').append((ns - r) / 1000000); } },
                new android.os.Handler(rht.getLooper()));
        android.media.AudioTimestamp ts = new android.media.AudioTimestamp();
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        boolean vIn = false, aIn = false, vOut = false, aOut = false; long written = 0; int shown = 0, late = 0;
        int pendingV = -1; long pendingPts = 0;
        byte[] pcm = new byte[0];
        long t0 = SystemClock.elapsedRealtime();
        while (!(vOut && aOut) && SystemClock.elapsedRealtime() - t0 < 20000) {
            if (!vIn) { int i = vd.dequeueInputBuffer(0); if (i >= 0) { int sz = vx.readSampleData(vd.getInputBuffer(i), 0);
                if (sz < 0) { vd.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); vIn = true; } else { vd.queueInputBuffer(i, 0, sz, vx.getSampleTime(), 0); vx.advance(); } } }
            if (!aIn) { int i = ad.dequeueInputBuffer(0); if (i >= 0) { int sz = ax.readSampleData(ad.getInputBuffer(i), 0);
                if (sz < 0) { ad.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); aIn = true; } else { ad.queueInputBuffer(i, 0, sz, ax.getSampleTime(), 0); ax.advance(); } } }
            if (!aOut) { int o = ad.dequeueOutputBuffer(bi, 2000);
                if (o >= 0) { ByteBuffer ob = ad.getOutputBuffer(o); if (pcm.length < bi.size) pcm = new byte[bi.size]; ob.get(pcm, 0, bi.size);
                    long w0 = System.nanoTime(); tr.write(pcm, 0, bi.size); long wb = System.nanoTime() - w0; written += bi.size / 2 / ch;
                    sumBlockNs += wb; if (wb > maxBlockNs) maxBlockNs = wb; if (wb > 10000000) blocks++;
                    ad.releaseOutputBuffer(o, false); if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) aOut = true; } }
            long head = tr.getPlaybackHeadPosition(), clockUs = head * 1000000L / rate;
            if (head != lastHead) { long n = System.nanoTime(); steps.append(' ').append((n - lastHeadNs) / 1000000).append('/').append(head - lastHead); lastHead = head; lastHeadNs = n; }
            if (pendingV < 0 && !vOut) { int o = vd.dequeueOutputBuffer(bi, 0);
                if (o >= 0) { if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) { vd.releaseOutputBuffer(o, false); vOut = true; } else { pendingV = o; pendingPts = bi.presentationTimeUs; } } }
            if (pendingV >= 0 && (pendingPts <= clockUs || aOut)) {
                lags.append(' ').append((clockUs - pendingPts) / 1000);
                if (tr.getTimestamp(ts)) heard.append(' ').append((ts.framePosition * 1000000L / rate + (System.nanoTime() - ts.nanoTime) / 1000 - pendingPts) / 1000);
                if (clockUs - pendingPts > 100000 && !aOut) { vd.releaseOutputBuffer(pendingV, false); late++; lags.append('L'); } else { releasedNs.put(pendingPts, System.nanoTime()); vd.releaseOutputBuffer(pendingV, true); shown++; }
                pendingV = -1;
            }
        }
        long end = SystemClock.elapsedRealtime() + 2000;
        while (tr.getPlaybackHeadPosition() < written && SystemClock.elapsedRealtime() < end) SystemClock.sleep(20);
        tr.stop(); tr.release(); vd.stop(); vd.release(); ad.stop(); ad.release(); vx.release(); ax.release();
        rht.quitSafely();
        synchronized (latched) { log("avsync release to latch (OnFrameRendered, ms)" + latched); }
        log("avsync clock steps (ms/frames)" + steps);
        log("avsync write blocked max " + maxBlockNs / 1000000 + " ms total " + sumBlockNs / 1000000 + " ms, " + blocks + " writes over 10 ms");
        log("avsync lag behind the clock at release (ms, L late)" + lags);
        log("avsync lag behind the audio heard (getTimestamp, ms)" + heard);
        log("avplayer shown " + shown + " late " + late + " audio frames " + written);
    }

    // ---- decode speed and CPU: VA-API vs software, to the Surface (needs the perf files) ----
    void perf() throws Exception {
        for (String[] f : new String[][] {{"perf-avc.mp4", "avc"}, {"perf-vp9.webm", "vp9"}}) {
            if (!new File(DIR + f[0]).exists()) continue;
            for (String n : new String[] {"c2.ahl." + f[1] + ".decoder", "c2.android." + f[1] + ".decoder"}) {
                if (!listed(n)) { log("perf " + n + " not listed"); continue; }
                perfRun(n, DIR + f[0], false);
            }
        }
    }
    void perfRun(String name, String path, boolean realtime) throws Exception {
        MediaExtractor x = new MediaExtractor(); x.setDataSource(path);
        int t = track(x, "video/"); x.selectTrack(t);
        MediaCodec c = MediaCodec.createByCodecName(name);
        c.configure(x.getTrackFormat(t), surface, null, 0); c.start();
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        boolean inEos = false; int frames = 0; long first = -1;
        long cpu0 = Process.getElapsedCpuTime(), w0 = SystemClock.elapsedRealtime(), base = System.nanoTime() + 50_000_000L;
        while (true) {
            if (!inEos) {
                int i = c.dequeueInputBuffer(2000);
                if (i >= 0) {
                    int sz = x.readSampleData(c.getInputBuffer(i), 0);
                    if (sz < 0) { c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true; }
                    else { c.queueInputBuffer(i, 0, sz, x.getSampleTime(), 0); x.advance(); }
                }
            }
            int o = c.dequeueOutputBuffer(bi, 2000);
            if (o >= 0) {
                boolean eos = (bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                if (first < 0) first = bi.presentationTimeUs;
                if (!eos) frames++;
                if (realtime) {
                    long at = base + (bi.presentationTimeUs - first) * 1000;
                    while (at - System.nanoTime() > 20_000_000L) SystemClock.sleep(5);
                    c.releaseOutputBuffer(o, at);
                } else c.releaseOutputBuffer(o, true);
                if (eos) break;
            }
        }
        long wall = SystemClock.elapsedRealtime() - w0, cpu = Process.getElapsedCpuTime() - cpu0;
        c.stop(); c.release(); x.release();
        log(String.format("perf %s %s frames %d wall %d ms fps %.1f cpu %d ms cpu%% %.0f", name, realtime ? "realtime" : "fullspeed", frames, wall,
                frames * 1000.0 / Math.max(1, wall), cpu, cpu * 100.0 / Math.max(1, wall)));
    }
}
