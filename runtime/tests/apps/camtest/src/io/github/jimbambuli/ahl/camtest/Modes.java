package io.github.jimbambuli.ahl.camtest;

import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.hardware.Camera;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.Size;
import android.view.Surface;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** The other runs: the words of the file "mode" in the app's external files directory. */
final class Modes {
    static void log(String s) { Main.log(s); }
    final Main a; final CameraManager cm; final Handler h;
    Modes(Main a) { this.a = a; cm = a.getSystemService(CameraManager.class); h = a.h; }

    static boolean run(Main a) throws Exception {
        File f = new File(a.getExternalFilesDir(null), "mode");
        if (!f.exists()) return false;
        Modes m = new Modes(a);
        for (String w : new String(java.nio.file.Files.readAllBytes(f.toPath())).trim().split("\\s+")) switch (w) {
            case "ask": m.ask(); break;
            case "ask0": m.denied(); break;
            case "sizes": m.sizes(); break;
            case "rec": m.recorder(); break;
            case "hevc": m.record("clip-hevc.mp4", MediaRecorder.VideoEncoder.HEVC, true, null, x -> Thread.sleep(3000)); break;
            case "mic": m.mic(); break;
            case "clip": m.clip(); break;
            case "cam1": m.camera1(); break;
            case "gone": m.hold(0); break;
            case "idle": m.hold(1); break;
            case "evict": m.hold(2); break;
            case "two": m.hold(5); break;
            case "fg": m.foreground(); break;
            case "list": m.list(); break;
            case "stay": m.hold(3); break;
            case "die": m.hold(4); break;
            default: log("unknown mode " + w);
        }
        return true;
    }

    /** The runtime permissions, asked of the user. */
    void ask() throws Exception {
        String[] p = {"android.permission.CAMERA", "android.permission.RECORD_AUDIO"};
        log("ask before " + a.checkSelfPermission(p[0]) + " " + a.checkSelfPermission(p[1]));
        try { cm.openCamera(cm.getCameraIdList()[0], new Cb(), h); log("FAIL open without permission"); }
        catch (SecurityException e) { log("open without permission: SecurityException"); }
        AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.MIC, 48000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, 9600);
        log("AudioRecord without permission state " + r.getState());
        r.release();
        log("asking");
        a.runOnUiThread(() -> a.requestPermissions(p, 1));
        for (int i = 0; i < 600 && (a.checkSelfPermission(p[0]) != 0 || a.checkSelfPermission(p[1]) != 0); i++) Thread.sleep(100);
        log("ask after " + a.checkSelfPermission(p[0]) + " " + a.checkSelfPermission(p[1]));
        Thread.sleep(500);   // the dialog's activity is gone
    }

    /** Without the permission. */
    void denied() throws Exception {
        try { cm.openCamera(cm.getCameraIdList()[0], new Cb(), h); log("FAIL open without permission"); }
        catch (SecurityException e) { log("open without permission: SecurityException"); }
    }

    static class Cb extends CameraDevice.StateCallback {
        final CountDownLatch opened = new CountDownLatch(1), ended = new CountDownLatch(1);
        CameraDevice d; volatile String end;
        public void onOpened(CameraDevice x) { d = x; opened.countDown(); }
        public void onDisconnected(CameraDevice x) { end = "disconnected"; log("state disconnected"); opened.countDown(); ended.countDown(); }
        public void onError(CameraDevice x, int e) { end = "error " + e; log("state error " + e); opened.countDown(); ended.countDown(); }
    }
    CameraDevice open(String id) throws Exception {
        Cb c = new Cb();
        cm.openCamera(id, c, h);
        if (!c.opened.await(60, TimeUnit.SECONDS) || c.d == null) throw new IllegalStateException("not opened: " + c.end);
        return c.d;
    }

    /** YUV_420_888: layout, colours of the SMPTE bars (BT.601 full range, JFIF) and brightness of the picture. */
    static String yuv(Image i) {
        Image.Plane[] p = i.getPlanes();
        int w = i.getWidth(), hh = i.getHeight();
        int[][] rgb = new int[7][];
        for (int k = 0; k < 7; k++) {
            int x = w * (2 * k + 1) / 14, y = hh / 4;
            int yy = p[0].getBuffer().get(y * p[0].getRowStride() + x * p[0].getPixelStride()) & 255;
            int u = (p[1].getBuffer().get(y / 2 * p[1].getRowStride() + x / 2 * p[1].getPixelStride()) & 255) - 128;
            int v = (p[2].getBuffer().get(y / 2 * p[2].getRowStride() + x / 2 * p[2].getPixelStride()) & 255) - 128;
            rgb[k] = new int[] {(int) (yy + 1.402 * v), (int) (yy - 0.344 * u - 0.714 * v), (int) (yy + 1.772 * u)};
        }
        long sum = 0, sq = 0; int n = 0; ByteBuffer b = p[0].getBuffer();
        for (int y = 0; y < hh; y += 8) for (int x = 0; x < w; x += 8) { int v = b.get(y * p[0].getRowStride() + x) & 255; sum += v; sq += v * v; n++; }
        double mean = (double) sum / n;
        return "planes " + p.length + " strides " + p[0].getRowStride() + "/" + p[0].getPixelStride() + " " + p[1].getRowStride() + "/" + p[1].getPixelStride()
                + " crop " + i.getCropRect().toShortString() + " luma " + Math.round(mean) + " dev " + Math.round(Math.sqrt((double) sq / n - mean * mean))
                + " bars " + Main.classify(rgb) + (Main.classify(rgb).equals(Main.BARS) ? " pattern ok" : " other");
    }

    /** Every camera size (at most five): YUV stream, JPEG still. */
    void sizes() throws Exception {
        String id = cm.getCameraIdList()[0];
        CameraCharacteristics cc = cm.getCameraCharacteristics(id);
        Size[] all = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(ImageFormat.YUV_420_888);
        log("sizes " + all.length + " " + Arrays.toString(all) + " fps " + Arrays.toString(cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)));
        Arrays.sort(all, (x, y) -> x.getWidth() * x.getHeight() - y.getWidth() * y.getHeight());
        List<Size> use = new ArrayList<>();
        for (Size z : all) if (z.getWidth() * z.getHeight() >= 640 * 360 && (z.getHeight() == 480 || z.getHeight() == 720 || z.getHeight() == 1080 || z.getHeight() == 1440 || z.getHeight() == 2160)) use.add(z);
        if (use.isEmpty()) use.add(all[all.length - 1]);
        while (use.size() > 5) use.remove(1);
        CameraDevice d = open(id);
        for (Size z : use) {
            ImageReader r = ImageReader.newInstance(z.getWidth(), z.getHeight(), ImageFormat.YUV_420_888, 3);
            ImageReader j = ImageReader.newInstance(z.getWidth(), z.getHeight(), ImageFormat.JPEG, 2);
            CameraCaptureSession s = a.session(d, Arrays.asList(r.getSurface(), j.getSurface()));
            AtomicInteger n = new AtomicInteger(); String[] last = {"none"}; long[] t = new long[2];
            r.setOnImageAvailableListener(x -> {
                try (Image i = x.acquireLatestImage()) {
                    if (i == null) return;
                    if (n.getAndIncrement() == 0) t[0] = i.getTimestamp();
                    t[1] = i.getTimestamp();
                    if (n.get() >= 20 && last[0].equals("none")) last[0] = yuv(i);
                }
            }, h);
            CaptureRequest.Builder b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(r.getSurface());
            s.setRepeatingRequest(b.build(), null, h);
            Thread.sleep(2500);
            log("yuv " + z + " frames " + n.get() + " fps " + String.format("%.1f", n.get() > 1 ? (n.get() - 1) * 1e9 / (t[1] - t[0]) : 0) + " age ms "
                    + (System.nanoTime() - t[1]) / 1000000 + " " + last[0]);
            CaptureRequest.Builder jb = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            jb.addTarget(j.getSurface());
            jb.set(CaptureRequest.JPEG_ORIENTATION, 90);
            s.capture(jb.build(), null, h);
            Image ji = null;
            for (int i = 0; i < 150 && ji == null; i++) { ji = j.acquireNextImage(); if (ji == null) Thread.sleep(20); }
            if (ji == null) log("FAIL jpeg " + z);
            else {
                byte[] by = new byte[ji.getPlanes()[0].getBuffer().remaining()];
                ji.getPlanes()[0].getBuffer().get(by);
                ji.close();
                jpeg("jpeg " + z, by);
            }
            s.close(); r.close(); j.close();
        }
        d.close();
    }
    void jpeg(String what, byte[] by) throws Exception {
        Bitmap bm = BitmapFactory.decodeByteArray(by, 0, by.length);
        android.media.ExifInterface x = new android.media.ExifInterface(new java.io.ByteArrayInputStream(by));
        long sum = 0; int n = 0; int[][] rgb = new int[7][];
        for (int y = 0; bm != null && y < bm.getHeight(); y += 16) for (int k = 0; k < bm.getWidth(); k += 16) { int c = bm.getPixel(k, y); sum += ((c >> 16 & 255) * 3 + (c >> 8 & 255) * 6 + (c & 255)) / 10; n++; }
        for (int i = 0; bm != null && i < 7; i++) { int c = bm.getPixel(bm.getWidth() * (2 * i + 1) / 14, bm.getHeight() / 4); rgb[i] = new int[] {c >> 16 & 255, c >> 8 & 255, c & 255}; }
        log(what + " bytes " + by.length + " decoded " + (bm == null ? "null" : bm.getWidth() + "x" + bm.getHeight()) + " luma " + (n > 0 ? sum / n : -1)
                + " exif orientation " + x.getAttributeInt("Orientation", -1) + " size " + x.getAttributeInt("PixelXDimension", 0) + "x" + x.getAttributeInt("PixelYDimension", 0)
                + " date " + (x.getAttribute("DateTimeOriginal") != null) + (bm != null && Main.classify(rgb).equals(Main.BARS) ? " pattern ok" : " other"));
    }

    /** MediaRecorder with the camera: H.264 and HEVC clips (files clip-*.mp4), 1280x720 if the camera has it. */
    MediaRecorder recorder(String file, boolean sound, boolean video, int enc, int w, int hh) throws Exception {
        MediaRecorder mr = new MediaRecorder(a);
        if (sound) mr.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
        if (video) mr.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        if (video) { mr.setVideoEncoder(enc); mr.setVideoSize(w, hh); mr.setVideoFrameRate(30); mr.setVideoEncodingBitRate(4000000); }
        if (sound) { mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC); mr.setAudioSamplingRate(48000); mr.setAudioEncodingBitRate(96000); }
        mr.setOutputFile(new File(a.getExternalFilesDir(null), file).getPath());
        mr.setOnInfoListener((x, what, extra) -> { log("recorder info " + what); info.countDown(); });
        return mr;
    }
    volatile CountDownLatch info = new CountDownLatch(1);
    Size video() throws Exception {
        for (Size z : cm.getCameraCharacteristics(cm.getCameraIdList()[0]).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(MediaRecorder.class)) if (z.getHeight() == 720) return z;
        return new Size(640, 480);
    }
    interface Body { void go(MediaRecorder mr) throws Exception; }
    void record(String file, int enc, boolean sound, java.util.function.Consumer<MediaRecorder> more, Body body) throws Exception {
        Size z = video();
        MediaRecorder mr = recorder(file, sound, true, enc, z.getWidth(), z.getHeight());
        if (more != null) more.accept(mr);
        info = new CountDownLatch(1);
        try { mr.prepare(); } catch (java.io.IOException e) { log("recorder " + file + " prepare " + e); mr.release(); return; }
        CameraDevice d = open(cm.getCameraIdList()[0]);
        CameraCaptureSession s = a.session(d, Arrays.asList(mr.getSurface()));
        CaptureRequest.Builder b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
        b.addTarget(mr.getSurface());
        s.setRepeatingRequest(b.build(), null, h);
        Thread.sleep(500);   // the camera runs before the recorder
        long t = System.nanoTime();
        mr.start();
        body.go(mr);
        long ms = (System.nanoTime() - t) / 1000000;
        mr.stop();
        s.close(); d.close();
        int amp = sound ? mr.getMaxAmplitude() : -1;
        mr.release();
        log("recorded " + file + " " + z + " in " + ms + " ms bytes " + new File(a.getExternalFilesDir(null), file).length() + (sound ? " amplitude " + amp : ""));
    }
    void recorder() throws Exception {
        record("clip-hevc.mp4", MediaRecorder.VideoEncoder.HEVC, true, null, m -> Thread.sleep(3000));
        record("clip-pause.mp4", MediaRecorder.VideoEncoder.H264, true, null, m -> { Thread.sleep(1500); m.pause(); Thread.sleep(1500); m.resume(); Thread.sleep(1500); });
        record("clip-maxd.mp4", MediaRecorder.VideoEncoder.H264, true, m -> m.setMaxDuration(1500), m -> { info.await(5, TimeUnit.SECONDS); Thread.sleep(1000); });
        record("clip-maxs.mp4", MediaRecorder.VideoEncoder.H264, true, m -> m.setMaxFileSize(400000), m -> { for (int i = 0; i < 50; i++) Thread.sleep(100); });
        MediaRecorder mr = recorder("audio.m4a", true, false, 0, 0, 0);
        mr.prepare(); mr.start(); Thread.sleep(2000); int amp = mr.getMaxAmplitude(); mr.stop(); mr.release();
        log("recorded audio.m4a bytes " + new File(a.getExternalFilesDir(null), "audio.m4a").length() + " amplitude " + amp);
    }
    void clip() throws Exception { record("clip-av.mp4", MediaRecorder.VideoEncoder.H264, true, null, m -> Thread.sleep(6000)); }

    /** AudioRecord: samples, level, zero samples at the start, timestamps. */
    void mic() throws Exception {
        for (int src : new int[] {MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.CAMCORDER}) {
            AudioRecord r = new AudioRecord(src, 48000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, 48000);
            if (r.getState() != AudioRecord.STATE_INITIALIZED) { log("mic source " + src + " not initialized"); r.release(); continue; }
            short[] b = new short[48000 * 2];
            long t = System.nanoTime();
            r.startRecording();
            int n = 0, first = -1;
            while (n < b.length) { int k = r.read(b, n, Math.min(480, b.length - n)); if (k <= 0) break; n += k; if (first < 0) first = (int) ((System.nanoTime() - t) / 1000000); }
            long ms = (System.nanoTime() - t) / 1000000;
            android.media.AudioTimestamp ts = new android.media.AudioTimestamp();
            int q = r.getTimestamp(ts, android.media.AudioTimestamp.TIMEBASE_MONOTONIC);
            long ahead = ts.framePosition - n;
            r.stop(); r.release();
            int zero = 0; while (zero < n && b[zero] == 0) zero++;
            double sq = 0; int peak = 0, zeros = 0;
            for (int i = zero; i < n; i++) { sq += b[i] * b[i]; peak = Math.max(peak, Math.abs(b[i])); if (b[i] == 0) zeros++; }
            log("mic source " + src + " got " + n + " in " + ms + " ms first read " + first + " ms leading zeros " + zero + " later zeros " + zeros + " rms "
                    + Math.round(Math.sqrt(sq / Math.max(1, n - zero))) + " peak " + peak + " timestamp " + q + " frames ahead " + ahead);
        }
    }

    /** android.hardware.Camera. */
    void camera1() throws Exception {
        int n = Camera.getNumberOfCameras();
        Camera.CameraInfo ci = new Camera.CameraInfo();
        Camera.getCameraInfo(0, ci);
        log("cam1 cameras " + n + " facing " + ci.facing + " orientation " + ci.orientation);
        Camera[] got = new Camera[1]; Exception[] ex = new Exception[1];
        CountDownLatch l = new CountDownLatch(1);
        h.post(() -> { try { got[0] = Camera.open(0); } catch (RuntimeException e) { ex[0] = e; } l.countDown(); });   // its callbacks on this looper
        l.await();
        if (got[0] == null) { log("cam1 open " + ex[0]); return; }
        Camera c = got[0];
        Camera.Parameters p = c.getParameters();
        log("cam1 preview sizes " + p.getSupportedPreviewSizes().size() + " picture " + p.getPictureSize().width + "x" + p.getPictureSize().height + " focus " + p.getFocusMode()
                + " formats " + p.getSupportedPreviewFormats() + " fps " + Arrays.toString(p.getSupportedPreviewFpsRange().get(0)));
        p.setPreviewSize(640, 480); p.setPreviewFormat(ImageFormat.NV21); p.setRotation(90);
        c.setParameters(p);
        try { Camera.Parameters bad = c.getParameters(); bad.setPreviewSize(123, 45); c.setParameters(bad); log("FAIL cam1 bad parameters"); } catch (RuntimeException e) { log("cam1 bad parameters: " + e.getMessage()); }
        try { c.takePicture(null, null, null); log("FAIL cam1 picture without preview"); } catch (RuntimeException e) { log("cam1 picture without preview: " + e.getMessage()); }
        c.setDisplayOrientation(0);
        if (a.svReady.await(3, TimeUnit.SECONDS)) c.setPreviewDisplay(a.sv.getHolder());
        AtomicInteger frames = new AtomicInteger(); String[] bars = {"none"};
        for (int i = 0; i < 3; i++) c.addCallbackBuffer(new byte[640 * 480 * 3 / 2]);
        c.setPreviewCallbackWithBuffer((b, x) -> {
            if (frames.incrementAndGet() == 20) {
                int[][] rgb = new int[7][];
                for (int k = 0; k < 7; k++) {
                    int px = 640 * (2 * k + 1) / 14, yy = b[120 * 640 + px] & 255, v = (b[640 * 480 + 60 * 640 + px / 2 * 2] & 255) - 128, u = (b[640 * 480 + 60 * 640 + px / 2 * 2 + 1] & 255) - 128;
                    rgb[k] = new int[] {(int) (yy + 1.402 * v), (int) (yy - 0.344 * u - 0.714 * v), (int) (yy + 1.772 * u)};
                }
                bars[0] = Main.classify(rgb).equals(Main.BARS) ? "pattern ok" : "other";
            }
            x.addCallbackBuffer(b);
        });
        c.startPreview();
        Thread.sleep(2000);
        CountDownLatch af = new CountDownLatch(1); boolean[] ok = new boolean[1];
        c.autoFocus((s, x) -> { ok[0] = s; af.countDown(); });
        af.await(2, TimeUnit.SECONDS);
        log("cam1 preview frames " + frames.get() + " " + bars[0] + " autofocus " + ok[0]);
        CountDownLatch pic = new CountDownLatch(1); byte[][] jp = new byte[1][]; AtomicInteger shutter = new AtomicInteger();
        c.takePicture(shutter::incrementAndGet, null, (b, x) -> { jp[0] = b; pic.countDown(); });
        pic.await(10, TimeUnit.SECONDS);
        if (jp[0] == null) log("FAIL cam1 picture"); else jpeg("cam1 picture shutter " + shutter.get(), jp[0]);
        int before = frames.get();
        Thread.sleep(500);
        log("cam1 preview stopped after the picture " + (frames.get() - before < 3));
        c.setPreviewCallback(null);
        c.startPreview();
        MediaRecorder mr = new MediaRecorder(a);
        c.unlock();
        mr.setCamera(c);
        mr.setVideoSource(MediaRecorder.VideoSource.CAMERA);
        mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4); mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
        mr.setVideoSize(640, 480); mr.setVideoFrameRate(30);
        File f = new File(a.getExternalFilesDir(null), "clip-cam1.mp4");
        mr.setOutputFile(f.getPath());
        mr.prepare(); mr.start(); Thread.sleep(2000); mr.stop(); mr.release();
        c.reconnect();
        log("cam1 recorded bytes " + f.length());
        c.stopPreview();
        c.release();
        log("cam1 released");
    }

    /** Camera held open with a preview: 0 until its end is told (camera gone), 1 the activity finishes (idle uid), 2 another
     *  process of the app opens it too, 3 is closed later, 4 (killed meanwhile), 5 the same webcam's other camera is opened by
     *  this process (refused) and by another one (evicts). */
    void hold(int what) throws Exception {
        String id = cm.getCameraIdList()[0];
        cm.registerAvailabilityCallback(new CameraManager.AvailabilityCallback() {
            public void onCameraAvailable(String i) { log("available " + i); }
            public void onCameraUnavailable(String i) { log("unavailable " + i); }
        }, h);
        Cb c = new Cb();
        cm.openCamera(id, c, h);
        if (!c.opened.await(10, TimeUnit.SECONDS) || c.d == null) { log("FAIL hold: " + c.end); return; }
        ImageReader r = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 3);
        AtomicInteger n = new AtomicInteger();
        r.setOnImageAvailableListener(x -> { Image i = x.acquireLatestImage(); if (i != null) { n.incrementAndGet(); i.close(); } }, h);
        CameraCaptureSession s = a.session(c.d, Arrays.asList(r.getSurface()));
        CaptureRequest.Builder b = c.d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        b.addTarget(r.getSurface());
        s.setRepeatingRequest(b.build(), null, h);
        Thread.sleep(1500);
        log("holding " + id + " frames " + n.get());
        Thread.sleep(500);   // cam.sh counts the streams now
        if (what == 1) a.runOnUiThread(a::finish);
        if (what == 2) a.startService(new Intent(a, Other.class));
        if (what == 5) {
            try { Cb o = new Cb(); cm.openCamera("1", o, h); o.opened.await(5, TimeUnit.SECONDS); log("other id " + o.end); }
            catch (Exception e) { log("other id " + e); }
            a.startService(new Intent(a, Other.class).putExtra("id", "1"));
        }
        if (what == 3) { Thread.sleep(3000); log("closing"); c.d.close(); r.close(); Thread.sleep(1500); log("closed, still running"); Thread.sleep(1000); return; }
        boolean ended = c.ended.await(20, TimeUnit.SECONDS);
        int at = n.get();
        Thread.sleep(1500);
        log("held " + (ended ? c.end : "until the end") + " frames after " + (n.get() - at) + " ids " + Arrays.toString(cm.getCameraIdList()));
        try { c.d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW); log("device still usable"); } catch (Exception e) { log("device " + e.getClass().getSimpleName()); }
        if (what == 0) for (int i = 0; i < 100 && cm.getCameraIdList().length == 0; i++) Thread.sleep(100);
        if (what == 0) log("ids later " + Arrays.toString(cm.getCameraIdList()));
        c.d.close(); r.close();
    }

    /** The cameras, camera2's and camera1's, and the profiles for them. */
    void list() throws Exception {
        for (String id : cm.getCameraIdList()) {
            CameraCharacteristics c = cm.getCameraCharacteristics(id);
            log("id " + id + " facing " + c.get(CameraCharacteristics.LENS_FACING) + " sizes " + Arrays.toString(c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(ImageFormat.YUV_420_888)));
        }
        for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
            Camera.CameraInfo ci = new Camera.CameraInfo();
            Camera.getCameraInfo(i, ci);
            log("index " + i + " facing " + ci.facing + " orientation " + ci.orientation + " profile 480p " + android.media.CamcorderProfile.hasProfile(i, android.media.CamcorderProfile.QUALITY_480P));
        }
        log("default profile 480p " + android.media.CamcorderProfile.hasProfile(android.media.CamcorderProfile.QUALITY_480P) + " concurrent " + cm.getConcurrentCameraIds());
        android.content.pm.PackageManager p = a.getPackageManager();
        for (String f : new String[] {"camera", "camera.front", "camera.any", "camera.external"}) log("feature " + f + " " + p.hasSystemFeature("android.hardware." + f));
    }

    /** "While in use": the activity finishes; the camera ends, the microphone gives silence until the next activity. */
    static volatile boolean background;
    void foreground() throws Exception {
        if (background) return;   // the activity that comes back
        background = true;
        Cb c = new Cb();
        cm.openCamera("0", c, h);
        c.opened.await(10, TimeUnit.SECONDS);
        AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.MIC, 48000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, 48000);
        r.startRecording();
        short[] b = new short[24000];
        long left = 0; boolean silent = false, back = false;
        for (int i = 0; i < 80 && !back; i++) {   // half a second each
            int n = 0, peak = 0;
            while (n < b.length) { int k = r.read(b, n, b.length - n); if (k <= 0) break; n += k; }
            for (int j = 0; j < n; j++) peak = Math.max(peak, Math.abs(b[j]));
            if (i == 3) { log("fg before peak " + (peak > 1000) + " frames " + n); left = System.nanoTime(); a.runOnUiThread(a::finish); }
            if (i > 4 && !silent && peak == 0 && n == b.length) { silent = true; log("fg silent after " + (System.nanoTime() - left) / 1000000000 + " s, running on"); }
            if (silent && peak > 1000) { back = true; log("fg back"); }
        }
        c.ended.await(1, TimeUnit.SECONDS);
        log("fg camera " + c.end);
        r.release();
    }

    /** Another process of the app that opens the camera. */
    public static class Other extends Service {
        @Override public IBinder onBind(Intent i) { return null; }
        @Override public int onStartCommand(Intent i, int f, int id) {
            HandlerThread t = new HandlerThread("other"); t.start();
            try {
                CameraManager cm = getSystemService(CameraManager.class);
                String cid = i.getStringExtra("id");
                cm.openCamera(cid != null ? cid : cm.getCameraIdList()[0], new CameraDevice.StateCallback() {
                    public void onOpened(CameraDevice d) { log("other opened " + d.getId()); new Handler(t.getLooper()).postDelayed(() -> { d.close(); log("other closed"); }, 1000); }
                    public void onDisconnected(CameraDevice d) { log("other disconnected"); }
                    public void onError(CameraDevice d, int e) { log("other error " + e); }
                }, new Handler(t.getLooper()));
            } catch (Exception e) { log("other " + e); }
            return START_NOT_STICKY;
        }
    }
}
