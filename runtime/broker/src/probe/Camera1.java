package probe;

import android.hardware.CameraStatus;
import android.hardware.ICameraService;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.ICameraDeviceCallbacks;
import android.hardware.camera2.impl.CameraMetadataNative;
import android.hardware.camera2.impl.CaptureResultExtras;
import android.hardware.camera2.impl.PhysicalCaptureResultInfo;
import android.os.RemoteException;
import android.os.ServiceSpecificException;
import android.view.Surface;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * android.hardware.Camera (the unchanged class; its natives come here, jni/camera1_jni.c) on the camera2 provider of this
 * process (Camera.Device), where Android has Camera2Client in the camera service (api1/Camera2Client, client2/Parameters):
 * the same states, parameters and messages for a fixed-focus camera without flash and zoom (the
 * preview of a front camera is mirrored, as Camera2Client does). Opening goes through the camera service like camera2's
 * (CAMERA, one client per camera, uid policy). The camera streams in the preview's size; a larger picture restarts the
 * stream for the picture (Camera2Client's slow JPEG mode).
 * Not built: SurfaceTexture previews (the host has no SurfaceTexture: only the callbacks run), GPS tags, thumbnails.
 */
final class Camera1 {
    static native void install();   // libwegc_app
    static final int MSG_ERROR = 1, MSG_SHUTTER = 2, MSG_FOCUS = 4, MSG_PREVIEW_FRAME = 0x10, MSG_COMPRESSED = 0x100, MSG_RAW_NOTIFY = 0x200;
    static final int ERROR_UNKNOWN = 1, ERROR_EVICTED = 2, ERROR_DISABLED = 3;
    static final int NV21 = 17, YV12 = 0x32315659;
    static final Map<Object, Camera1> ALL = new WeakHashMap<>();
    static Camera1 of(Object c) { synchronized (ALL) { return ALL.get(c); } }

    static ICameraService service() {
        ICameraService s = ICameraService.Stub.asInterface(android.os.ServiceManager.getService("media.camera"));
        if (s == null) throw new RuntimeException("Fail to connect to camera service");
        return s;
    }
    static android.content.AttributionSourceState who() { return android.app.ActivityThread.currentApplication().getAttributionSource().asState(); }
    static String[] ids() {
        try { return android.app.ActivityThread.currentApplication().getSystemService(android.hardware.camera2.CameraManager.class).getCameraIdList(); }
        catch (android.hardware.camera2.CameraAccessException e) { return new String[0]; }
    }

    /** One native method of android.hardware.Camera (camera1_jni.c): its name and arguments. */
    static Object call(Object cam, String op, int a, int b, Object o, Object p) throws Exception {
        switch (op) {
            case "_getNumberOfCameras": return service().getNumberOfCameras(0, who(), 0);
            case "_getCameraInfo": {
                android.hardware.CameraInfo i;
                try { i = service().getCameraInfo(a, null, who(), 0); }
                catch (ServiceSpecificException | RemoteException e) { throw new RuntimeException("Fail to get camera info"); }
                android.hardware.Camera.CameraInfo r = (android.hardware.Camera.CameraInfo) o;
                r.facing = i.info.facing; r.orientation = i.info.orientation; r.canDisableShutterSound = true;
                return null;
            }
            case "native_setup": {
                Camera1 c = new Camera1(o);
                int err = c.open(a);
                if (err == 0) synchronized (ALL) { ALL.put(cam, c); }
                return err;
            }
            case "native_release": {
                Camera1 c;
                synchronized (ALL) { c = ALL.remove(cam); }
                if (c != null) c.release();
                return null;
            }
        }
        Camera1 c = of(cam);
        if (c == null) throw new RuntimeException("Camera is being used after Camera.release() was called");
        return c.op(op, a, b, o);
    }
    static Camera1 forRecorder(Object camera) {
        Camera1 c = of(camera);
        if (c == null) throw new RuntimeException("setCamera failed.");
        return c;
    }

    final Object ref;   // the Camera's weak reference (postEventFromNative)
    Camera.Device dev; Camera.Hal hal; String id;
    final LinkedHashMap<String, String> params = new LinkedHashMap<>();
    Surface preview, texture, record, callbackSurface; int rw, rh;   // texture: preview, if it is a SurfaceTexture's
    boolean previewing, oneShot, manual, running; int displayOrientation, streamW, streamH, skip;
    boolean shoot;   // the next frame is the picture
    final ArrayDeque<byte[]> buffers = new ArrayDeque<>();

    Camera1(Object ref) { this.ref = ref; }
    void event(int what, int a, int b, Object o) {
        try {
            java.lang.reflect.Method m = android.hardware.Camera.class.getDeclaredMethod("postEventFromNative", Object.class, int.class, int.class, int.class, Object.class);
            m.setAccessible(true);
            m.invoke(null, ref, what, a, b, o);
        } catch (ReflectiveOperationException e) { D.log("app: camera1 event: " + e); }
    }

    int open(int index) {
        String[] l = ids();
        if (index < 0 || index >= l.length) return -android.system.OsConstants.EACCES;
        id = l[index];
        ICameraDeviceCallbacks.Stub cb = new ICameraDeviceCallbacks.Stub() {
            public void onDeviceError(int error, CaptureResultExtras x) {
                if (error == ERROR_CAMERA_REQUEST || error == ERROR_CAMERA_RESULT || error == ERROR_CAMERA_BUFFER) return;
                synchronized (Camera1.this) { previewing = false; }
                event(MSG_ERROR, error == ERROR_CAMERA_DISCONNECTED ? ERROR_EVICTED : error == ERROR_CAMERA_DISABLED ? ERROR_DISABLED : ERROR_UNKNOWN, 0, null);
            }
            public void onDeviceIdle() {}
            public void onCaptureStarted(CaptureResultExtras x, long t) {}
            public void onResultReceived(android.hardware.camera2.CameraMetadataInfo m, CaptureResultExtras x, PhysicalCaptureResultInfo[] p) {}
            public void onPrepared(int s) {}
            public void onRepeatingRequestError(long f, int r) {}
            public void onRequestQueueEmpty() {}
            public void onClientSharedAccessPriorityChanged(boolean primary) {}
        };
        try {
            dev = (Camera.Device) service().connectDevice(cb, id, 0, android.app.ActivityThread.currentApplication().getApplicationInfo().targetSdkVersion, null, who(), 0, false);
        } catch (ServiceSpecificException | RemoteException e) {
            D.log("app: camera1 open " + id + ": " + e.getMessage());
            return -android.system.OsConstants.EACCES;   // Camera::connect gives no camera
        }
        hal = dev.hal;
        initParameters();
        return 0;
    }
    void release() {
        synchronized (this) { previewing = false; }
        dev.sink(null);
        dev.disconnect();
        synchronized (this) { drop(preview); drop(record); drop(callbackSurface); if (texture != null) texture.release(); preview = texture = null; }
    }
    /** No more frames to s. */
    void drop(Surface s) { if (s != null) dev.drop(s); }
    boolean front() { return hal.facing == CameraMetadata.LENS_FACING_FRONT; }
    /** Parameters::degToTransform. */
    int transform() {
        switch (displayOrientation) {
            case 90: return front() ? Camera.FLIP_H | Camera.ROT_90 : Camera.ROT_90;
            case 180: return front() ? Camera.FLIP_V : Camera.ROT_180;
            case 270: return front() ? Camera.FLIP_V | Camera.ROT_90 : Camera.ROT_270;
            default: return front() ? Camera.FLIP_H : 0;
        }
    }

    // ---- Parameters::initialize
    static String size(int[] z) { return z[0] + "x" + z[1]; }
    static String list(java.util.List<int[]> l) { StringBuilder s = new StringBuilder(); for (int[] z : l) s.append(s.length() > 0 ? "," : "").append(size(z)); return s.toString(); }
    void initParameters() {
        java.util.List<int[]> all = new java.util.ArrayList<>(), pre = new java.util.ArrayList<>();
        for (Camera.Fmt f : hal.fmts) all.add(new int[] {f.w, f.h});
        all.sort((x, y) -> Integer.compare(y[0] * y[1], x[0] * x[1]));
        for (int[] z : all) if (z[0] <= 1920 && z[1] <= 1080) pre.add(z);   // MAX_PREVIEW_WIDTH/HEIGHT
        if (pre.isEmpty()) pre.add(all.get(all.size() - 1));
        params.put("preview-size", size(pre.get(0))); params.put("video-size", size(pre.get(0))); params.put("preferred-preview-size-for-video", size(pre.get(0)));
        params.put("preview-size-values", list(pre)); params.put("video-size-values", list(pre));
        params.put("preview-format", "yuv420sp"); params.put("preview-format-values", "yuv420sp,yuv420p");
        java.util.TreeSet<Integer> rates = new java.util.TreeSet<>();
        for (Camera.Fmt f : hal.fmts) for (int[] r : f.rates) rates.add(r[0] / r[1]);
        StringBuilder fr = new StringBuilder(), fv = new StringBuilder();
        for (int r : rates) { fr.append(fr.length() > 0 ? "," : "").append('(').append(r / 2 * 1000).append(',').append(r * 1000).append(')'); fv.append(fv.length() > 0 ? "," : "").append(r); }
        int fps = hal.defaultFps();
        params.put("preview-frame-rate", "" + fps); params.put("preview-fps-range", fps / 2 * 1000 + "," + fps * 1000);
        params.put("preview-fps-range-values", fr.toString()); params.put("preview-frame-rate-values", fv.toString());
        params.put("picture-size", size(all.get(0))); params.put("picture-size-values", list(all));
        params.put("picture-format", "jpeg"); params.put("picture-format-values", "jpeg");
        params.put("jpeg-thumbnail-width", "240"); params.put("jpeg-thumbnail-height", "180");
        params.put("jpeg-thumbnail-size-values", "0x0,176x144,240x144,256x144,240x160,256x154,240x180");
        params.put("jpeg-thumbnail-quality", "90"); params.put("jpeg-quality", "90"); params.put("rotation", "0");
        params.put("whitebalance", "auto"); params.put("whitebalance-values", "auto");
        params.put("effect", "none"); params.put("effect-values", "none");
        params.put("antibanding", "auto"); params.put("antibanding-values", "auto");
        params.put("focus-mode", "fixed"); params.put("focus-mode-values", "fixed");
        params.put("max-num-focus-areas", "0"); params.put("focus-areas", "(0,0,0,0,0)");
        params.put("focal-length", "3.4"); params.put("horizontal-view-angle", "60"); params.put("vertical-view-angle", "45");
        params.put("exposure-compensation", "0"); params.put("max-exposure-compensation", "0"); params.put("min-exposure-compensation", "0"); params.put("exposure-compensation-step", "0");
        params.put("auto-exposure-lock", "false"); params.put("auto-exposure-lock-supported", "false");
        params.put("auto-whitebalance-lock", "false"); params.put("auto-whitebalance-lock-supported", "false");
        params.put("max-num-metering-areas", "0"); params.put("metering-areas", "(0,0,0,0,0)");
        params.put("zoom", "0"); params.put("max-zoom", "0"); params.put("zoom-ratios", "100"); params.put("zoom-supported", "false"); params.put("smooth-zoom-supported", "false");
        params.put("focus-distances", "Infinity,Infinity,Infinity");
        params.put("max-num-detected-faces-hw", "0"); params.put("max-num-detected-faces-sw", "0");
        params.put("video-frame-format", "android-opaque"); params.put("recording-hint", "false");
        params.put("video-snapshot-supported", "true"); params.put("video-stabilization", "false"); params.put("video-stabilization-supported", "false");
    }
    int[] dim(String key) { String[] v = params.get(key).split("x"); return new int[] {Integer.parseInt(v[0]), Integer.parseInt(v[1])}; }
    static void bad(String why) { D.log("app: camera1 setParameters: " + why); throw new RuntimeException("setParameters failed"); }
    /** Parameters::set: the writable keys, each against what is supported. */
    void setParameters(String flat) {
        LinkedHashMap<String, String> n = new LinkedHashMap<>();
        for (String kv : flat.split(";")) { int i = kv.indexOf('='); if (i > 0) n.put(kv.substring(0, i), kv.substring(i + 1)); }
        for (String[] k : new String[][] {{"preview-size", "preview-size-values"}, {"video-size", "video-size-values"}, {"picture-size", "picture-size-values"},
                {"preview-format", "preview-format-values"}, {"whitebalance", "whitebalance-values"}, {"effect", "effect-values"}, {"antibanding", "antibanding-values"},
                {"focus-mode", "focus-mode-values"}, {"preview-frame-rate", "preview-frame-rate-values"}}) {
            String v = n.get(k[0]);
            if (v == null || v.equals(params.get(k[0]))) continue;
            if (!java.util.Arrays.asList(params.get(k[1]).split(",")).contains(v)) bad(k[0] + " " + v + " not in " + params.get(k[1]));
            if (previewing && (k[0].equals("preview-size") || k[0].equals("preview-format"))) bad(k[0] + " cannot change while the preview runs");
            params.put(k[0], v);
        }
        String r = n.get("preview-fps-range");
        if (r != null && !r.equals(params.get("preview-fps-range"))) {
            if (!params.get("preview-fps-range-values").contains("(" + r + ")")) bad("preview-fps-range " + r);
            params.put("preview-fps-range", r);
        }
        for (String k : new String[] {"jpeg-quality", "jpeg-thumbnail-quality"}) {
            String v = n.get(k);
            if (v == null) continue;
            int q = Integer.parseInt(v);
            if (q < 0 || q > 100) bad(k + " " + v);
            params.put(k, v);
        }
        String rot = n.get("rotation");
        if (rot != null) { if (!rot.equals("0") && !rot.equals("90") && !rot.equals("180") && !rot.equals("270")) bad("rotation " + rot); params.put("rotation", rot); }
        for (String k : new String[] {"zoom", "exposure-compensation"}) if (n.get(k) != null && !n.get(k).equals("0")) bad(k + " " + n.get(k));
        if ("torch".equals(n.get("flash-mode")) || "on".equals(n.get("flash-mode"))) bad("no flash unit");
        for (String k : new String[] {"recording-hint", "jpeg-thumbnail-width", "jpeg-thumbnail-height"}) if (n.get(k) != null) params.put(k, n.get(k));
    }

    // ---- Camera2Client
    Object op(String op, int a, int b, Object o) throws Exception {
        switch (op) {
            case "setPreviewSurface": synchronized (this) { if (preview != o) drop(preview); preview = (Surface) o; } return null;
            case "setPreviewTexture":
                synchronized (this) {
                    drop(preview);
                    if (texture != null) texture.release();
                    preview = texture = o != null ? new Surface((android.graphics.SurfaceTexture) o) : null;
                }
                return null;
            case "setPreviewCallbackSurface": synchronized (this) { if (callbackSurface != o) drop(callbackSurface); callbackSurface = (Surface) o; } return null;
            case "startPreview": {
                synchronized (this) { if (previewing) return null; previewing = true; shoot = false; }
                int[] z = dim("preview-size");
                stream(z[0], z[1], 0);
                return null;
            }
            case "_stopPreview": stop(); return null;
            case "previewEnabled": return previewing;
            case "setHasPreviewCallback": synchronized (this) { oneShot = a != 0 && b == 0; manual = a != 0 && b != 0; if (!manual) buffers.clear(); } return null;
            case "_addCallbackBuffer": if (b == MSG_PREVIEW_FRAME) synchronized (this) { buffers.add((byte[]) o); } return null;
            case "native_autoFocus":   // fixed focus: at once, and focused
                if (!previewing) throw new RuntimeException("autoFocus failed");
                event(MSG_FOCUS, 1, 0, null); return null;
            case "native_cancelAutoFocus": case "enableFocusMoveCallback": case "lock": case "unlock": case "_stopFaceDetection": return null;
            case "reconnect": if (dev.closed()) throw new IOException("reconnect failed"); return null;
            case "native_takePicture": {
                synchronized (this) { if (!previewing || shoot) throw new RuntimeException("takePicture failed"); }
                int[] z = dim("picture-size");
                if (z[0] * z[1] > streamW * streamH && record == null) stream(z[0], z[1], 4);   // the larger stream's first frames: exposure settles
                synchronized (this) { shoot = true; }
                return null;
            }
            case "native_setParameters": synchronized (this) { setParameters((String) o); } return null;
            case "native_getParameters": {
                StringBuilder s = new StringBuilder();
                synchronized (this) { for (Map.Entry<String, String> e : params.entrySet()) s.append(s.length() > 0 ? ";" : "").append(e.getKey()).append('=').append(e.getValue()); }
                return s.toString();
            }
            case "startSmoothZoom": case "stopSmoothZoom": throw new IllegalArgumentException("invalid zoom value = " + a);   // max-zoom 0
            case "setDisplayOrientation":
                if (a != 0 && a != 90 && a != 180 && a != 270) throw new RuntimeException("set display orientation failed");
                displayOrientation = a; return null;
            case "_enableShutterSound": return true;   // no shutter sound here
            case "_startFaceDetection": throw new IllegalArgumentException("CAMERA_FACE_DETECTION_HW not supported");
            case "setAudioRestriction": dev.setCameraAudioRestriction(a); return null;
            case "getAudioRestriction": return dev.getGlobalAudioRestriction();
            default: throw new RuntimeException("Camera." + op + " not built");
        }
    }
    void stream(int w, int h, int skipFrames) {
        if (running && streamW == w && streamH == h) return;
        synchronized (this) { skip = skipFrames; }
        int[] m = dev.stream(w, h, this::frame);
        running = m != null;
        if (m == null) { synchronized (this) { previewing = false; } throw new RuntimeException("startPreview failed"); }
        streamW = w; streamH = h;
    }
    void stop() {
        synchronized (this) { previewing = false; shoot = false; }
        if (record != null) return;
        dev.sink(null); running = false;
    }
    /** Recorder: frames also into its input surface (null: no more). */
    void record(Surface s, int w, int h) {
        synchronized (this) { if (record != s) drop(record); record = s; rw = w; rh = h; }
        if (s != null && !running) { int[] z = dim("preview-size"); stream(z[0], z[1], 0); }
        if (s == null && !previewing) stop();
    }

    /** The stream's thread: one frame. */
    void frame(long pw, long ts) {
        Surface p, rec, cbs; byte[] buf = null; boolean cb, shot, pre; int[] z, pic; int fmt, q, rot;
        synchronized (this) {
            if (skip > 0) { skip--; return; }
            pre = previewing; p = preview; rec = record; cbs = callbackSurface;
            z = dim("preview-size"); fmt = params.get("preview-format").equals("yuv420sp") ? NV21 : YV12;
            shot = shoot; shoot = false;
            if (shot) previewing = false;   // the preview stops when the picture is taken
            cb = pre && !shot && (oneShot || (manual && !buffers.isEmpty()));
            if (cb && manual) buf = buffers.poll();
            oneShot &= !cb;
            pic = dim("picture-size"); q = Integer.parseInt(params.get("jpeg-quality")); rot = Integer.parseInt(params.get("rotation"));
        }
        if (shot) {
            event(MSG_SHUTTER, 0, 0, null);
            event(MSG_RAW_NOTIFY, 0, 0, null);
            byte[] jpeg = Camera.nJpeg(pw, pic[0], pic[1], q, rot);
            event(MSG_COMPRESSED, 0, 0, jpeg);
        }
        if (pre && p != null && p.isValid()) { if (Camera.nIsEglWindow(p)) dev.gl.draw(pw, p, ts, displayOrientation, front()); else Camera.nDeliverSized(pw, p, z[0], z[1], transform(), ts); }
        if (pre && cbs != null && cbs.isValid()) Camera.nDeliver(pw, cbs, 90, 0, 0, 0, ts);
        if (rec != null) Camera.nDeliver(pw, rec, 90, 0, 0, 0, ts);
        if (cb) {
            int need = fmt == NV21 ? z[0] * z[1] + (z[0] + 1) / 2 * ((z[1] + 1) / 2) * 2
                    : ((z[0] + 15) & ~15) * z[1] + (((((z[0] + 15) & ~15) / 2) + 15) & ~15) * z[1];
            if (buf == null) buf = new byte[need];
            if (buf.length >= need && Camera.nFrameYuv(pw, buf, fmt, z[0], z[1]) == 0) event(MSG_PREVIEW_FRAME, 0, 0, buf);
            else D.log("app: camera1: callback buffer of " + buf.length + " bytes, " + need + " needed");
        }
    }
}
