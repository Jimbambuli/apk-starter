package io.github.jimbambuli.ahl.textest;

import android.app.Activity;
import android.graphics.*;
import android.hardware.Camera;
import android.hardware.camera2.*;
import android.media.*;
import android.opengl.*;
import android.os.*;
import android.util.Range;
import android.view.*;
import android.widget.*;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;

/**
 * TextureView and SurfaceTexture with every kind of producer (Canvas, hardware Canvas, GL, MediaPlayer, MediaCodec,
 * camera2, camera1), the app's own GL consumer, GL into ImageReader and an encoder, size changes, release, leaks.
 * Each check logs "TEX ok NAME ..." or "TEX FAIL NAME ...". The pattern is red, green / blue, white ("RGBW").
 */
public class Main extends Activity {
    String MEDIA;   // the test media and the encoder's clip: the app's own storage (getFilesDir)
    TextureView tv;
    FrameLayout root;
    final Handler ui = new Handler(Looper.getMainLooper());
    final HandlerThread bg = new HandlerThread("bg");
    Handler bgh;

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        MEDIA = getFilesDir() + "/";
        root = new FrameLayout(this);
        setContentView(root);
        bg.start();
        bgh = new Handler(bg.getLooper());
        new Thread(this::all).start();
    }

    static void log(String s) { System.out.println("TEX " + s); }
    interface Check { String run() throws Exception; }   // null or "" + details: ok; throws: failed
    void check(String name, Check c) {
        try {
            log("ok " + name + " " + c.run());
        } catch (Throwable t) {
            StackTraceElement[] st = t.getStackTrace();
            log("FAIL " + name + " " + t + (st.length > 0 ? " at " + st[0] : ""));
        }
    }
    static void expect(String what, Object want, Object got) {
        if (!want.equals(got)) throw new IllegalStateException(what + ": " + got + " instead of " + want);
    }

    void all() {
        String[] mode = {""};
        try (BufferedReader r = new BufferedReader(new FileReader(new File(MEDIA + "mode")))) { mode[0] = r.readLine(); } catch (IOException e) { }
        if (mode[0].equals("perf")) { perf(); log("done"); return; }
        check("canvas", this::canvas);
        check("hwcanvas", this::hwCanvas);
        check("gl", () -> gl(0));
        check("msaa", () -> gl(4));
        check("resize", this::resize);
        check("player", this::player);
        check("codec", this::codec);
        check("oes", this::oes);
        check("drop", this::drop);
        check("single", this::single);
        check("reader", this::reader);
        check("encoder", this::encoder);
        if (cameras()) {
            check("camera2", this::camera2);
            check("camera1", this::camera1);
        } else log("not checked camera2 camera1: no camera");
        check("leak", this::leak);
        check("viewleak", this::viewLeak);
        log("done");
    }

    // ---- TextureView
    SurfaceTexture view(int w, int h) throws Exception {
        CountDownLatch l = new CountDownLatch(1);
        ui.post(() -> {
            root.removeAllViews();
            tv = new TextureView(this);
            tv.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) { l.countDown(); }
                public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) { sized = w + "x" + h; }
                public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { destroyed++; return true; }
                public void onSurfaceTextureUpdated(SurfaceTexture s) { updated++; }
            });
            root.addView(tv, new FrameLayout.LayoutParams(w, h));
        });
        if (!l.await(10, TimeUnit.SECONDS)) throw new TimeoutException("no SurfaceTexture");
        return tv.getSurfaceTexture();
    }
    volatile int updated, destroyed;
    volatile String sized;

    static String name(int c) {
        int r = Color.red(c) > 127 ? 1 : 0, g = Color.green(c) > 127 ? 1 : 0, b = Color.blue(c) > 127 ? 1 : 0;
        return new String[] {"0", "B", "G", "C", "R", "M", "Y", "W"}[r * 4 + g * 2 + b];
    }
    static String quad(Bitmap b) {
        String s = "";
        for (int i = 0; i < 4; i++) s += name(b.getPixel(b.getWidth() * (1 + i % 2 * 2) / 4, b.getHeight() * (i < 2 ? 1 : 3) / 4));
        return s;
    }
    /** what the view shows (getBitmap), until it is what is wanted */
    String shown(String want) throws Exception {
        String[] got = {null};
        for (long end = SystemClock.uptimeMillis() + 8000; SystemClock.uptimeMillis() < end; ) {
            CountDownLatch l = new CountDownLatch(1);
            ui.post(() -> { Bitmap b = tv.getBitmap(); got[0] = b == null ? null : want.length() == 4 ? quad(b) : bars(b); l.countDown(); });
            l.await(5, TimeUnit.SECONDS);
            if (want.equals(got[0])) return got[0];
            Thread.sleep(100);
        }
        throw new IllegalStateException("shown " + got[0] + " instead of " + want);
    }
    /** the colours of seven bars in the upper part (videotestsrc smpte: white yellow cyan green magenta red blue) */
    static String bars(Bitmap b) {
        String s = "";
        for (int i = 0; i < 7; i++) s += name(b.getPixel(b.getWidth() * (2 * i + 1) / 14, b.getHeight() / 4));
        return s;
    }
    static void paint(Canvas c) {
        Paint p = new Paint();
        int w = c.getWidth(), h = c.getHeight();
        int[] col = {Color.RED, Color.GREEN, Color.BLUE, Color.WHITE};
        for (int i = 0; i < 4; i++) { p.setColor(col[i]); c.drawRect(i % 2 * w / 2, i / 2 * h / 2, (i % 2 + 1) * w / 2, (i / 2 + 1) * h / 2, p); }
    }

    String canvas() throws Exception {
        view(400, 300);
        for (int i = 0; i < 5; i++) {
            Canvas c = tv.lockCanvas();
            if (c == null) throw new IllegalStateException("lockCanvas null");
            paint(c);
            tv.unlockCanvasAndPost(c);
            Thread.sleep(20);
        }
        String s = shown("RGBW");
        if (updated == 0) throw new IllegalStateException("no onSurfaceTextureUpdated");
        // only the dirty part is drawn again
        Rect d = new Rect(0, 0, 200, 150);
        Canvas c = tv.lockCanvas(d);
        c.drawColor(Color.YELLOW);
        tv.unlockCanvasAndPost(c);
        s += " dirty " + shown("YGBW");
        paint(c = tv.lockCanvas());
        tv.unlockCanvasAndPost(c);
        shown("RGBW");
        windowCanvas();
        log("shot canvas");
        Thread.sleep(2500);
        ui.post(() -> { tv.setAlpha(0.5f); tv.setRotation(90); });
        Thread.sleep(300);
        ui.post(() -> { tv.setAlpha(1); tv.setRotation(0); });
        return s + " updated " + updated;
    }
    /** a SurfaceView's own queue: CPU frames on the window (magenta, below the TextureView); one API at a time */
    void windowCanvas() throws Exception {
        CountDownLatch l = new CountDownLatch(1);
        SurfaceView[] v = {null};
        ui.post(() -> {
            v[0] = new SurfaceView(this);
            v[0].getHolder().addCallback(new SurfaceHolder.Callback() {
                public void surfaceCreated(SurfaceHolder h) { }
                public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { l.countDown(); }
                public void surfaceDestroyed(SurfaceHolder h) { }
            });
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(200, 200);
            p.topMargin = 320;
            root.addView(v[0], p);
        });
        if (!l.await(10, TimeUnit.SECONDS)) throw new TimeoutException("no Surface");
        SurfaceHolder h = v[0].getHolder();
        for (int i = 0; i < 3; i++) {
            Canvas c = h.lockCanvas();
            expect("canvas", "200x200", c.getWidth() + "x" + c.getHeight());
            c.drawColor(i < 2 ? Color.CYAN : Color.MAGENTA);
            h.unlockCanvasAndPost(c);
        }
        try { new Gl(h.getSurface(), 0, 0, 0); throw new Exception("EGL on a window of the CPU"); } catch (IllegalStateException e) { }
    }
    String hwCanvas() throws Exception {
        Surface s = new Surface(view(400, 300));
        for (int i = 0; i < 3; i++) { Canvas c = s.lockHardwareCanvas(); paint(c); s.unlockCanvasAndPost(c); Thread.sleep(30); }
        String r = shown("RGBW");
        s.release();
        return r;
    }
    String gl(int samples) throws Exception {
        Gl g = new Gl(view(400, 300), 0, 0, samples);
        expect("size", "400x300", g.query(EGL14.EGL_WIDTH) + "x" + g.query(EGL14.EGL_HEIGHT));
        for (int i = 0; i < 5; i++) { g.pattern(); Gl.must(g.swap(), "eglSwapBuffers"); Thread.sleep(20); }
        expect("GL error", 0, GLES20.glGetError());
        String r = shown("RGBW");
        int[] box = new int[4];
        GLES20.glGetIntegerv(GLES20.GL_SCISSOR_BOX, box, 0);
        expect("scissor", "[0, 0, 1, 1]true", Arrays.toString(box) + GLES20.glIsEnabled(GLES20.GL_SCISSOR_TEST));
        g.release();
        return r;
    }
    String resize() throws Exception {
        view(400, 300);
        sized = null;
        ui.post(() -> tv.setLayoutParams(new FrameLayout.LayoutParams(640, 360)));
        for (int i = 0; i < 100 && sized == null; i++) Thread.sleep(20);
        expect("onSurfaceTextureSizeChanged", "640x360", sized);
        Gl g = new Gl(tv.getSurfaceTexture(), 0, 0, 0);
        g.pattern(); g.swap();
        String s = shown("RGBW");
        sized = null;
        ui.post(() -> tv.setLayoutParams(new FrameLayout.LayoutParams(300, 500)));
        for (int i = 0; i < 100 && sized == null; i++) Thread.sleep(20);
        for (int i = 0; i < 3; i++) { g.pattern(); g.swap(); Thread.sleep(30); }
        expect("size", "300x500", g.query(EGL14.EGL_WIDTH) + "x" + g.query(EGL14.EGL_HEIGHT));
        s += shown("RGBW");
        // release: the view destroys the SurfaceTexture, the producer fails
        SurfaceTexture st = tv.getSurfaceTexture();
        int d = destroyed;
        ui.post(() -> root.removeAllViews());
        for (int i = 0; i < 100 && (destroyed == d || !st.isReleased()); i++) Thread.sleep(20);
        expect("released", true, st.isReleased());
        g.pattern();
        expect("swap after release", false, g.swap());
        g.release();
        try { new Gl(st, 0, 0, 0); throw new IllegalStateException("EGL surface on a released SurfaceTexture"); } catch (IllegalArgumentException | IllegalStateException e) { if (e.getMessage().startsWith("EGL surface on")) throw e; s += " " + e.getClass().getSimpleName(); }
        return s;
    }

    // ---- video
    String player() throws Exception {
        Surface s = new Surface(view(400, 300));
        MediaPlayer p = new MediaPlayer();
        p.setDataSource(MEDIA + "quad.mp4");
        p.setSurface(s);
        p.setLooping(true);
        p.prepare();
        p.setVolume(0, 0);
        p.start();
        String r = shown("RGBW");
        int u = updated;
        Thread.sleep(1000);
        r += " updates/s " + (updated - u);
        p.release();
        s.release();
        return r;
    }
    /** MediaCodec into an app's SurfaceTexture, drawn with its own GL: sizes and timestamps as on the decoder's side */
    String codec() throws Exception {
        Gl g = new Gl(null, 64, 64, 0);
        int tex = g.genTexture();
        SurfaceTexture st = new SurfaceTexture(tex);
        Semaphore got = new Semaphore(0);
        st.setOnFrameAvailableListener(x -> got.release(), ui);
        Surface s = new Surface(st);
        MediaExtractor x = new MediaExtractor();
        x.setDataSource(MEDIA + "quad.mp4");
        MediaFormat f = null;
        for (int i = 0; i < x.getTrackCount(); i++) if (x.getTrackFormat(i).getString(MediaFormat.KEY_MIME).startsWith("video/")) { f = x.getTrackFormat(i); x.selectTrack(i); }
        MediaCodec c = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
        c.configure(f, s, null, 0);
        c.start();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int frames = 0, wrong = 0;
        String pix = null;
        for (int n = 0; n < 400 && frames < 20; n++) {
            int in = c.dequeueInputBuffer(10000);
            if (in >= 0) {
                int len = x.readSampleData(c.getInputBuffer(in), 0);
                c.queueInputBuffer(in, 0, Math.max(len, 0), Math.max(0, x.getSampleTime()), len < 0 ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                x.advance();
            }
            int out = c.dequeueOutputBuffer(info, 10000);
            if (out < 0) continue;
            c.releaseOutputBuffer(out, true);
            if (!got.tryAcquire(5, TimeUnit.SECONDS)) throw new TimeoutException("frame " + frames);
            st.updateTexImage();
            if (st.getTimestamp() != info.presentationTimeUs * 1000) wrong++;
            float[] m = new float[16];
            st.getTransformMatrix(m);
            g.drawOes(tex, m);
            pix = g.read();
            frames++;
        }
        String name = c.getName();
        c.release();
        x.release();
        expect("picture", "RGBW", pix);
        expect("wrong timestamps", 0, wrong);
        s.release();
        st.release();
        g.release();
        return name + " " + pix + " frames " + frames;
    }

    // ---- SurfaceTexture with the app's GL
    String oes() throws Exception {
        Gl g = new Gl(null, 64, 64, 0);
        SurfaceTexture st = new SurfaceTexture(false);   // detached
        st.setDefaultBufferSize(320, 200);
        Semaphore got = new Semaphore(0);
        st.setOnFrameAvailableListener(x -> got.release(), bgh);
        Surface s = new Surface(st);
        int tex = g.genTexture();
        st.attachToGLContext(tex);
        Canvas c = s.lockCanvas(null);
        expect("canvas", "320x200", c.getWidth() + "x" + c.getHeight());
        paint(c);
        long t0 = System.nanoTime();
        s.unlockCanvasAndPost(c);
        got.acquire();
        st.updateTexImage();
        float[] m = new float[16];
        st.getTransformMatrix(m);
        g.drawOes(tex, m);
        String r = g.read();
        expect("picture", "RGBW", r);
        if (Math.abs(st.getTimestamp() - t0) > 1000000000L) throw new IllegalStateException("timestamp " + st.getTimestamp() + " at " + t0);
        // the same image in another context after detach/attach
        st.detachFromGLContext();
        Gl g2 = new Gl(null, 64, 64, 0);
        int tex2 = g2.genTexture();
        st.attachToGLContext(tex2);
        g2.drawOes(tex2, m);
        expect("after attach", "RGBW", g2.read());
        // the wrong context
        g.current();
        try { st.updateTexImage(); throw new Exception("updateTexImage in the wrong context"); } catch (IllegalStateException e) { r += " ISE"; }
        g2.current();
        // another size
        st.setDefaultBufferSize(100, 400);
        c = s.lockCanvas(null);
        expect("canvas", "100x400", c.getWidth() + "x" + c.getHeight());
        c.drawColor(Color.YELLOW);
        s.unlockCanvasAndPost(c);
        got.acquire();
        st.updateTexImage();
        st.getTransformMatrix(m);
        g2.drawOes(tex2, m);
        expect("picture", "YYYY", g2.read());
        // GL producer and GL consumer; a Surface that lockCanvas has used stays connected to the CPU until it is released
        try { new Gl(s, 0, 0, 0); throw new Exception("EGL on a Surface of the CPU"); } catch (IllegalStateException e) { }
        s.release();
        s = new Surface(st);
        Gl p = new Gl(s, 0, 0, 0);
        p.pattern();
        EGLExt.eglPresentationTimeANDROID(p.dpy, p.surf, 123456789L);
        p.swap();
        got.acquire();
        g2.current();
        st.updateTexImage();
        expect("eglPresentationTime", 123456789L, st.getTimestamp());
        st.getTransformMatrix(m);
        g2.drawOes(tex2, m);
        expect("picture", "RGBW", g2.read());
        p.release();
        g2.current();
        st.release();
        expect("released", true, st.isReleased());
        g2.release();
        g.current();
        g.release();
        s.release();
        return r;
    }
    /** a producer faster than its consumer does not block; the consumer gets the latest frame */
    String drop() throws Exception {
        Gl g = new Gl(null, 64, 64, 0);
        int tex = g.genTexture();
        SurfaceTexture st = new SurfaceTexture(tex);
        st.setDefaultBufferSize(64, 64);
        Surface s = new Surface(st);
        long t0 = SystemClock.uptimeMillis();
        for (int i = 0; i < 10; i++) { Canvas c = s.lockCanvas(null); if (i < 9) c.drawColor(Color.BLACK); else paint(c); s.unlockCanvasAndPost(c); }
        long t = SystemClock.uptimeMillis() - t0;
        st.updateTexImage();
        float[] m = new float[16];
        st.getTransformMatrix(m);
        g.drawOes(tex, m);
        expect("picture", "RGBW", g.read());
        s.release(); st.release(); g.release();
        return "10 frames in " + t + " ms";
    }
    /** single buffer mode: the buffer comes back with releaseTexImage */
    String single() throws Exception {
        Gl g = new Gl(null, 64, 64, 0);
        int tex = g.genTexture();
        SurfaceTexture st = new SurfaceTexture(tex, true);
        st.setDefaultBufferSize(64, 64);
        Surface s = new Surface(st);
        float[] m = new float[16];
        for (int i = 0; i < 3; i++) {
            Canvas c = s.lockCanvas(null);
            paint(c);
            s.unlockCanvasAndPost(c);
            st.updateTexImage();
            st.getTransformMatrix(m);
            g.drawOes(tex, m);
            expect("picture", "RGBW", g.read());
            st.releaseTexImage();
        }
        s.release(); st.release(); g.release();
        return "3 frames";
    }

    // ---- GL into other consumers
    String reader() throws Exception {
        ImageReader r = ImageReader.newInstance(320, 200, PixelFormat.RGBA_8888, 3);
        Gl g = new Gl(r.getSurface(), 0, 0, 0);
        String s = "";
        for (int i = 0; i < 4; i++) {
            g.pattern();
            EGLExt.eglPresentationTimeANDROID(g.dpy, g.surf, 1000L + i);
            Gl.must(g.swap(), "eglSwapBuffers");
            Image im = r.acquireNextImage();
            expect("timestamp", 1000L + i, im.getTimestamp());
            Image.Plane p = im.getPlanes()[0];
            s = "";
            for (int k = 0; k < 4; k++) {
                int o = p.getRowStride() * (200 * (k < 2 ? 1 : 3) / 4) + 4 * (320 * (1 + k % 2 * 2) / 4);
                s += name((p.getBuffer().get(o) & 255) << 16 | (p.getBuffer().get(o + 1) & 255) << 8 | (p.getBuffer().get(o + 2) & 255));
            }
            expect("picture", "RGBW", s);
            im.close();
        }
        g.release();
        r.close();
        return s;
    }
    /** GL into MediaCodec.createInputSurface, 60 frames at 30/s by eglPresentationTime -> gl.mp4 (checked with ffprobe) */
    String encoder() throws Exception {
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", 640, 480);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 2000000);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec c = MediaCodec.createEncoderByType("video/avc");
        c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface s = c.createInputSurface();
        c.start();
        MediaMuxer mux = new MediaMuxer(new File(MEDIA + "gl.mp4").getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        Gl g = new Gl(s, 0, 0, 0);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int track = -1, out = 0;
        for (int i = 0, idle = 0; idle < 200; ) {
            if (i < 60) {
                g.pattern();
                EGLExt.eglPresentationTimeANDROID(g.dpy, g.surf, 1000000000L + i * 1000000000L / 30);
                Gl.must(g.swap(), "eglSwapBuffers");
                if (++i == 60) c.signalEndOfInputStream();
            }
            int o = c.dequeueOutputBuffer(info, 10000);
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = mux.addTrack(c.getOutputFormat()); mux.start(); }
            if (o < 0) { idle++; continue; }
            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) { mux.writeSampleData(track, c.getOutputBuffer(o), info); out++; }
            c.releaseOutputBuffer(o, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
        }
        g.release();
        mux.stop(); mux.release();
        c.release();
        expect("frames", 60, out);
        return "60 frames";
    }

    // ---- camera
    boolean cameras() {
        try { return getSystemService(CameraManager.class).getCameraIdList().length > 0; } catch (Exception e) { return false; }
    }
    String camera2() throws Exception {
        CameraManager m = getSystemService(CameraManager.class);
        String r = "";
        for (String id : m.getCameraIdList()) {
            Integer facing = m.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            SurfaceTexture st = view(640, 480);
            st.setDefaultBufferSize(640, 480);
            Surface s = new Surface(st);
            BlockingQueue<Object> q = new LinkedBlockingQueue<>();
            m.openCamera(id, new CameraDevice.StateCallback() {
                public void onOpened(CameraDevice d) { q.add(d); }
                public void onDisconnected(CameraDevice d) { q.add("disconnected"); }
                public void onError(CameraDevice d, int e) { q.add("error " + e); }
            }, bgh);
            CameraDevice d = (CameraDevice) q.take();
            d.createCaptureSession(List.of(s), new CameraCaptureSession.StateCallback() {
                public void onConfigured(CameraCaptureSession c) { q.add(c); }
                public void onConfigureFailed(CameraCaptureSession c) { q.add("failed"); }
            }, bgh);
            CameraCaptureSession c = (CameraCaptureSession) q.take();
            CaptureRequest.Builder b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(s);
            c.setRepeatingRequest(b.build(), null, bgh);
            r += id + " facing " + facing + " " + shown(facing == CameraCharacteristics.LENS_FACING_FRONT ? "BRMGCYW" : "WYCGMRB") + "; ";
            d.close();
            s.release();
        }
        if (r.isEmpty()) throw new IllegalStateException("no camera");
        return r;
    }
    @SuppressWarnings("deprecation") String camera1() throws Exception {
        String r = "";
        for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(i, info);
            SurfaceTexture st = view(640, 480);
            Camera[] c = {null};
            CountDownLatch l = new CountDownLatch(1);
            int id = i;
            bgh.post(() -> { try { c[0] = Camera.open(id); } catch (RuntimeException e) { log("camera1 " + e); } l.countDown(); });
            l.await();
            c[0].setPreviewTexture(st);
            c[0].startPreview();
            r += i + " facing " + info.facing + " " + shown(info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT ? "BRMGCYW" : "WYCGMRB") + "; ";
            c[0].stopPreview();
            c[0].release();
        }
        if (r.isEmpty()) throw new IllegalStateException("no camera");
        return r;
    }

    // ---- leaks
    static int fds() { return new File("/proc/self/fd").list().length; }
    static int maps() throws IOException {
        int n = 0;
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/self/maps"))) { while (r.readLine() != null) n++; }
        return n;
    }
    /** the process's proportional share of anonymous and shmem pages (kB): its heaps and buffers. Not the file-backed part
     *  (Pss_File): the share of a library or boot image page falls and rises as other processes of the machine map it and exit */
    static long pss() throws IOException {
        long kb = 0;
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/self/smaps_rollup"))) {
            for (String l; (l = r.readLine()) != null; ) if (l.startsWith("Pss_Anon:") || l.startsWith("Pss_Shmem:")) kb += Long.parseLong(l.replaceAll("\\D", ""));
        }
        return kb;
    }
    static String settle() throws Exception {
        for (int i = 0; i < 4; i++) { System.gc(); System.runFinalization(); Thread.sleep(150); }
        return "";
    }
    interface Cycle { void run() throws Exception; }
    String cycles(int warm, int n, int fdMore, int kbMore, Cycle c) throws Exception {
        for (int i = 0; i < warm; i++) c.run();
        settle();
        int f0 = fds(), m0 = maps();
        long p0 = pss();
        for (int i = 0; i < n; i++) c.run();
        settle();
        int f1 = fds(), m1 = maps();
        long p1 = pss();
        String s = n + " cycles: fds " + f0 + " -> " + f1 + ", maps " + m0 + " -> " + m1 + ", PSS anon+shmem " + p0 + " -> " + p1 + " kB";
        if (f1 - f0 > fdMore || p1 - p0 > kbMore) throw new IllegalStateException(s);
        return s;
    }
    String leak() throws Exception {
        Gl g = new Gl(null, 16, 16, 0);
        String s = cycles(10, 100, 4, 8000, () -> {
            int tex = g.genTexture();
            SurfaceTexture st = new SurfaceTexture(tex);
            st.setDefaultBufferSize(640, 480);
            Surface sf = new Surface(st);
            Gl p = new Gl(sf, 0, 0, 0);
            for (int i = 0; i < 4; i++) { p.pattern(); p.swap(); }
            p.release();
            g.current();
            st.updateTexImage();
            Canvas c = sf.lockCanvas(null);
            paint(c);
            sf.unlockCanvasAndPost(c);
            st.updateTexImage();
            sf.release();
            st.release();
            GLES20.glDeleteTextures(1, new int[] {tex}, 0);
        });
        g.release();
        return s;
    }
    String viewLeak() throws Exception {
        return cycles(10, 100, 4, 12000, () -> {
            view(320, 240);
            Canvas c = tv.lockCanvas();
            paint(c);
            tv.unlockCanvasAndPost(c);
            int u = updated;
            for (int i = 0; i < 20 && updated == u; i++) Thread.sleep(5);
        });
    }

    /** 1080p60 H.264 for 8 s on a TextureView and on a SurfaceView: frames, CPU time of the process */
    void perf() {
        for (String what : new String[] {"surfaceview", "textureview", "surfaceview", "textureview"}) {
            try {
                Surface s;
                if (what.equals("textureview")) {
                    s = new Surface(view(960, 540));
                } else {
                    CountDownLatch l = new CountDownLatch(1);
                    SurfaceView[] sv = {null};
                    ui.post(() -> {
                        root.removeAllViews();
                        sv[0] = new SurfaceView(this);
                        sv[0].getHolder().addCallback(new SurfaceHolder.Callback() {
                            public void surfaceCreated(SurfaceHolder h) { l.countDown(); }
                            public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { }
                            public void surfaceDestroyed(SurfaceHolder h) { }
                        });
                        root.addView(sv[0], new FrameLayout.LayoutParams(960, 540));
                    });
                    l.await();
                    s = sv[0].getHolder().getSurface();
                }
                MediaPlayer p = new MediaPlayer();
                p.setDataSource(MEDIA + "perf-avc.mp4");
                p.setSurface(s);
                p.prepare();
                p.start();
                Thread.sleep(1500);
                int u0 = updated;
                long c0 = android.os.Process.getElapsedCpuTime(), t0 = SystemClock.uptimeMillis();
                Thread.sleep(6000);
                double t = (SystemClock.uptimeMillis() - t0) / 1000.0;
                log(String.format(Locale.ROOT, "perf %s cpu %.1f %% view updates/s %.1f", what, (android.os.Process.getElapsedCpuTime() - c0) / t / 10, (updated - u0) / t));
                p.release();
                Thread.sleep(500);
            } catch (Throwable t) { log("FAIL perf " + what + " " + t); }
        }
    }
}
