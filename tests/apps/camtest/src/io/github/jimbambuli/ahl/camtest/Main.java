package io.github.jimbambuli.ahl.camtest;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.PixelFormat;
import android.hardware.HardwareBuffer;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Camera test (public SDK only): Camera2 preview (SurfaceView and a texture-like ImageReader checked against the
 *  SMPTE bars of the test source), a JPEG still through ImageReader, a 3 s MediaRecorder clip (VideoSource.SURFACE,
 *  H.264, MPEG-4). Other runs by the word in the app's external files/mode (Modes). Every result is a "CAM ..." line on stderr. */
public class Main extends Activity {
    static void log(String s) { System.err.println("CAM " + s); }

    SurfaceView sv;
    final CountDownLatch svReady = new CountDownLatch(1);
    Handler h;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        sv = new SurfaceView(this);
        sv.getHolder().setFixedSize(640, 480);
        sv.getHolder().addCallback(new SurfaceHolder.Callback() {
            public void surfaceCreated(SurfaceHolder x) { log("surfaceview created"); svReady.countDown(); }
            public void surfaceChanged(SurfaceHolder x, int f, int w, int hh) { log("surfaceview " + w + "x" + hh + " format " + f); }
            public void surfaceDestroyed(SurfaceHolder x) {}
        });
        setContentView(sv);
        HandlerThread t = new HandlerThread("cam");
        t.start();
        h = new Handler(t.getLooper());
        new Thread(() -> {
            try { if (!Modes.run(this)) run(); } catch (Throwable e) { log("FAIL " + e); e.printStackTrace(); }
            log("done");
        }, "camtest").start();
    }

    /** SMPTE bars (top part, 7 bars at 75 %): white yellow cyan green magenta red blue as RGB bits. */
    static final String BARS = "111 110 011 010 101 100 001";
    static String classify(int[][] rgb) {
        StringBuilder s = new StringBuilder();
        for (int[] c : rgb) s.append(s.length() > 0 ? " " : "").append(c[0] > 128 ? 1 : 0).append(c[1] > 128 ? 1 : 0).append(c[2] > 128 ? 1 : 0);
        return s.toString();
    }

    void run() throws Exception {
        CameraManager cm = getSystemService(CameraManager.class);
        String[] ids = cm.getCameraIdList();
        log("feature camera.any " + getPackageManager().hasSystemFeature("android.hardware.camera.any") + " ids " + Arrays.toString(ids));
        if (ids.length == 0) return;
        String id = ids[0];
        CameraCharacteristics cc = cm.getCameraCharacteristics(id);
        // camera extensions (CameraExtensionsProxy of handheld_system): none without a vendor's (ro.camerax.extensions.enabled unset)
        log("extensions " + cm.getCameraExtensionCharacteristics(id).getSupportedExtensions() + " proxy "
                + (getPackageManager().getPackageInfo("com.android.cameraextensions", android.content.pm.PackageManager.MATCH_SYSTEM_ONLY) != null));
        StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        log("characteristics level " + cc.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) + " facing " + cc.get(CameraCharacteristics.LENS_FACING)
                + " jpeg " + Arrays.toString(map.getOutputSizes(ImageFormat.JPEG)) + " yuv " + Arrays.toString(map.getOutputSizes(ImageFormat.YUV_420_888))
                + " surfaceholder " + Arrays.toString(map.getOutputSizes(SurfaceHolder.class)) + " fps " + Arrays.toString(cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)));

        CameraDevice[] dev = new CameraDevice[1];
        CountDownLatch opened = new CountDownLatch(1);
        try {
            cm.openCamera(id, new CameraDevice.StateCallback() {
                public void onOpened(CameraDevice d) { dev[0] = d; log("opened " + d.getId()); opened.countDown(); }
                public void onDisconnected(CameraDevice d) { log("disconnected"); opened.countDown(); }
                public void onError(CameraDevice d, int e) { log("error " + e); opened.countDown(); }
                public void onClosed(CameraDevice d) { log("closed"); }
            }, h);
        } catch (SecurityException e) {
            log("open denied SecurityException: " + e.getMessage());
            return;
        } catch (CameraAccessException e) {
            log("open denied CameraAccessException reason " + e.getReason() + ": " + e.getMessage());
            return;
        }
        if (!opened.await(10, TimeUnit.SECONDS) || dev[0] == null) { log("FAIL open"); return; }
        CameraDevice d = dev[0];

        boolean haveSv = svReady.await(3, TimeUnit.SECONDS);
        Surface svs = haveSv ? sv.getHolder().getSurface() : null;
        log("surfaceview " + (haveSv ? "ready" : "none (no SurfaceView layer in this build)"));
        // a texture-like consumer of the preview stream (GPU_SAMPLED_IMAGE: as a SurfaceTexture), read back by the CPU
        ImageReader tex = ImageReader.newInstance(640, 480, PixelFormat.RGBA_8888, 3, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_CPU_READ_OFTEN);
        ImageReader jpeg = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 2);
        List<Surface> outs = new ArrayList<>(Arrays.asList(tex.getSurface(), jpeg.getSurface()));
        if (svs != null) outs.add(svs);
        CameraCaptureSession s = session(d, outs);
        CaptureRequest.Builder pb = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        pb.addTarget(tex.getSurface());
        if (svs != null) pb.addTarget(svs);
        AtomicInteger completed = new AtomicInteger();
        Image[] latest = new Image[1];   // the newest preview frame, kept open
        tex.setOnImageAvailableListener(r -> { synchronized (latest) { Image i = r.acquireLatestImage(); if (i != null) { if (latest[0] != null) latest[0].close(); latest[0] = i; } } }, h);
        CountDownLatch thirty = new CountDownLatch(30);
        long t0 = System.nanoTime();
        s.setRepeatingRequest(pb.build(), new CameraCaptureSession.CaptureCallback() {
            public void onCaptureCompleted(CameraCaptureSession x, CaptureRequest r, TotalCaptureResult res) { completed.incrementAndGet(); thirty.countDown(); }
        }, h);
        boolean got = thirty.await(10, TimeUnit.SECONDS);
        double fps = completed.get() / ((System.nanoTime() - t0) / 1e9);
        Thread.sleep(100);
        tex.setOnImageAvailableListener(null, null);
        Image img;
        synchronized (latest) { img = latest[0]; latest[0] = null; }
        if (img == null) log("FAIL preview: no image (results " + completed.get() + ")");
        else {
            Image.Plane p = img.getPlanes()[0];
            ByteBuffer bb = p.getBuffer();
            int[][] rgb = new int[7][];
            for (int i = 0; i < 7; i++) {
                int x = img.getWidth() * (2 * i + 1) / 14, y = img.getHeight() / 4, o = y * p.getRowStride() + x * p.getPixelStride();
                rgb[i] = new int[] {bb.get(o) & 0xff, bb.get(o + 1) & 0xff, bb.get(o + 2) & 0xff};
            }
            String c = classify(rgb);
            log("preview results " + completed.get() + " (" + String.format("%.1f", fps) + " fps) image " + img.getWidth() + "x" + img.getHeight()
                    + " ts " + img.getTimestamp() + " bars " + c + (c.equals(BARS) ? " pattern ok" : " pattern WRONG") + " rgb0 " + Arrays.toString(rgb[0]) + " rgb1 " + Arrays.toString(rgb[1]));
            img.close();
        }
        // still: JPEG
        CaptureRequest.Builder jb = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
        jb.addTarget(jpeg.getSurface());
        jb.set(CaptureRequest.JPEG_QUALITY, (byte) 95);
        tex.setOnImageAvailableListener(r -> { Image i = r.acquireLatestImage(); if (i != null) i.close(); }, h);
        CountDownLatch shot = new CountDownLatch(1);
        long[] shotTs = new long[1];
        s.capture(jb.build(), new CameraCaptureSession.CaptureCallback() {
            public void onCaptureCompleted(CameraCaptureSession x, CaptureRequest r, TotalCaptureResult res) { shotTs[0] = res.get(android.hardware.camera2.CaptureResult.SENSOR_TIMESTAMP); shot.countDown(); }
        }, h);
        boolean shotOk = shot.await(5, TimeUnit.SECONDS);
        Image ji = null;
        for (int i = 0; i < 100 && ji == null; i++) { ji = jpeg.acquireNextImage(); if (ji == null) Thread.sleep(20); }
        if (ji == null) log("FAIL jpeg: no image (result " + shotOk + ")");
        else {
            ByteBuffer jbuf = ji.getPlanes()[0].getBuffer();
            byte[] bytes = new byte[jbuf.remaining()];
            jbuf.get(bytes);
            File f = new File(getExternalFilesDir(null), "still.jpg");
            try (FileOutputStream o = new FileOutputStream(f)) { o.write(bytes); }
            Bitmap bm = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            int[][] rgb = new int[7][];
            for (int i = 0; bm != null && i < 7; i++) { int c = bm.getPixel(bm.getWidth() * (2 * i + 1) / 14, bm.getHeight() / 4); rgb[i] = new int[] {(c >> 16) & 0xff, (c >> 8) & 0xff, c & 0xff}; }
            String c = bm != null ? classify(rgb) : "none";
            log("jpeg " + bytes.length + " bytes image " + ji.getWidth() + "x" + ji.getHeight() + " ts " + ji.getTimestamp() + " result ts " + shotTs[0]
                    + " decoded " + (bm != null ? bm.getWidth() + "x" + bm.getHeight() : "null") + " bars " + c + (c.equals(BARS) ? " pattern ok" : " pattern WRONG") + " file " + f);
            ji.close();
        }
        s.stopRepeating();
        s.close();

        // video: MediaRecorder with a surface input, the camera's record stream into it
        File mp4 = new File(getExternalFilesDir(null), "clip.mp4");
        MediaRecorder mr = new MediaRecorder(this);
        mr.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
        mr.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
        mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
        mr.setAudioSamplingRate(44100);
        mr.setAudioEncodingBitRate(96000);
        mr.setVideoSize(640, 480);
        mr.setVideoFrameRate(30);
        mr.setVideoEncodingBitRate(2000000);
        mr.setOutputFile(mp4.getPath());
        mr.prepare();
        Surface rs = mr.getSurface();
        List<Surface> vouts = new ArrayList<>(Arrays.asList(tex.getSurface(), rs));
        CameraCaptureSession vs = session(d, vouts);
        CaptureRequest.Builder rb = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
        rb.addTarget(tex.getSurface());
        rb.addTarget(rs);
        AtomicInteger vframes = new AtomicInteger();
        vs.setRepeatingRequest(rb.build(), new CameraCaptureSession.CaptureCallback() {
            public void onCaptureCompleted(CameraCaptureSession x, CaptureRequest r, TotalCaptureResult res) { vframes.incrementAndGet(); }
        }, h);
        mr.start();
        long r0 = System.nanoTime();
        Thread.sleep(3000);
        mr.stop();
        long rms = (System.nanoTime() - r0) / 1000000;
        vs.stopRepeating();
        vs.close();
        mr.release();
        log("recorded " + rms + " ms frames " + vframes.get() + " file " + mp4 + " bytes " + mp4.length());
        d.close();
        tex.close(); jpeg.close();
    }

    CameraCaptureSession session(CameraDevice d, List<Surface> outs) throws Exception {
        CameraCaptureSession[] s = new CameraCaptureSession[1];
        CountDownLatch l = new CountDownLatch(1);
        d.createCaptureSession(outs, new CameraCaptureSession.StateCallback() {
            public void onConfigured(CameraCaptureSession x) { s[0] = x; l.countDown(); }
            public void onConfigureFailed(CameraCaptureSession x) { log("FAIL configure"); l.countDown(); }
        }, h);
        if (!l.await(5, TimeUnit.SECONDS) || s[0] == null) throw new IllegalStateException("session not configured");
        log("session configured " + outs.size() + " outputs");
        return s[0];
    }
}
