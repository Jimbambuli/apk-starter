package ahl;

import android.graphics.Rect;
import android.hardware.CameraStatus;
import android.hardware.ICameraService;
import android.hardware.ICameraServiceListener;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.ICameraDeviceCallbacks;
import android.hardware.camera2.ICameraDeviceUser;
import android.hardware.camera2.impl.CameraMetadataNative;
import android.hardware.camera2.impl.CaptureResultExtras;
import android.hardware.camera2.impl.PhysicalCaptureResultInfo;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.StreamConfiguration;
import android.hardware.camera2.params.StreamConfigurationDuration;
import android.hardware.camera2.utils.SubmitInfo;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.ServiceSpecificException;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Surface;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Camera of AHL. The boundary is Android's: CameraService in the broker ("media.camera", ICameraService) decides
 * CAMERA and owns the device access (PipeWire); the HAL's place is a provider in the app process (Device, an
 * ICameraDeviceUser the unchanged CameraDeviceImpl talks to in-process). connectDevice hands the provider a PipeWire
 * connection that sees only the camera node (portal model, as Flatpak's camera portal); the provider streams from it and
 * fills the app's Surfaces. Static metadata, request templates and results as AOSP's external camera HAL
 * (hardware/interfaces/camera/device/default ExternalCameraDevice/ExternalCameraDeviceSession, android16-release):
 * level EXTERNAL, ids and facing as cameras() says, every camera size in BLOB/YCbCr_420_888/IMPLEMENTATION_DEFINED.
 * Ported from the ATL fork (camera2/impl/ExternalCameraDevice.java, which was checked against that HAL).
 */
final class Camera {
    // libahl_camsvc (broker and apps); watcher.onChange() (PipeWire's thread): a camera came or went, the connection broke
    static native long nOpen(int fd, Object watcher);
    static native String[] nNodes(long h);
    static native int nRemote(long h, int nodeId);
    static native boolean nFailed(long h);
    static native void nClose(long h);
    static native int nRegisterCamera2();
    // libahl_camera (apps): the stream; during onFrame the current frame in other shapes
    static native boolean nStart(long h, int nodeId, int w, int hh, int num, int den, int subtype, int format, Object listener);
    static native void nStop(long h);
    static native int nDeliver(long h, Surface s, int jpegQuality, int jpegOrientation, int jpegBufferSize, int transform, long ts);
    /** the same in RGBA into buffers of w x h (StreamingProcessor: those of the preview size) */
    static native int nDeliverSized(long h, Surface s, int w, int hh, int transform, long ts);
    static native int nFrameYuv(long h, byte[] dst, int imageFormat, int w, int hh);
    static native byte[] nJpeg(long h, int w, int hh, int quality, int orientation);
    static native int nFrameRgba(long h, java.nio.ByteBuffer dst, int w, int hh);
    static native boolean nIsEglWindow(Surface s);
    /** No more frames to s: other producers may use it. */
    static native void nRelease(Surface s);

    static final int CAMERA_ID_OFFSET = 100, MAX_JPEG_BUF_SIZE = 5 << 20, MIN_JPEG_BUF_SIZE = 256 * 1024;
    static final int MAX_PROCESSED_STREAM = 2, MAX_STALL_STREAM = 1;
    static final int HAL_BLOB = 0x21, HAL_IMPL = 0x22, HAL_YCBCR_420_888 = 0x23;
    static final int[] HAL_FORMATS = {HAL_BLOB, HAL_YCBCR_420_888, HAL_IMPL};
    /** onTransact code of ICameraService (outside its AIDL range): an app process registers its provider; its device is closed (camera id). */
    static final int REGISTER_PROVIDER = IBinder.LAST_CALL_TRANSACTION - 7, RELEASED = REGISTER_PROVIDER - 1;
    /** Provider transaction: open (callbacks, camera id, PipeWire fd, node serial) -> ICameraDeviceUser. */
    static final int OPEN = IBinder.FIRST_CALL_TRANSACTION;

    private static boolean loaded;
    static synchronized void load() {
        if (loaded) return;
        D.hostLib("ahl_camsvc", "Camera: PipeWire camera service");
        int r = nRegisterCamera2();
        if (r != 0) throw new IllegalStateException("camera2 natives: " + r);
        loaded = true;
    }

    // ------------------------------------------------------------------------------------- a camera node
    /** native_window_set_buffers_transform. */
    static final int FLIP_H = 1, FLIP_V = 2, ROT_90 = 4, ROT_180 = 3, ROT_270 = 7;

    /** A PipeWire camera node with its modes {w, h, num, den, subtype, format}. */
    static final class Node {
        int id; String serial, name, location; final List<int[]> modes = new ArrayList<>();
        static Node parse(String s) {
            String[] f = s.split("\t", -1);
            Node n = new Node(); n.id = Integer.parseInt(f[0]); n.serial = f[1]; n.name = f[2]; n.location = f.length > 4 ? f[4] : "";
            for (String m : f[3].split(";")) {
                if (m.isEmpty()) continue;
                String[] v = m.split(" ");
                int[] a = new int[6];
                for (int i = 0; i < 6; i++) a[i] = (int) Long.parseLong(v[i]);
                n.modes.add(a);
            }
            return n;
        }
    }

    /** A camera of the list: a node (null: only known to the portal) and where it looks. */
    static final class Cam {
        final Node node; final int facing;
        Cam(Node node, int facing) { this.node = node; this.facing = facing; }
        String serial() { return node == null ? "" : node.serial; }
    }

    // ------------------------------------------------------------------------------------- HAL metadata
    /** A size with its frame rates (ExternalCameraUtils SupportedV4L2Format). */
    static final class Fmt {
        final int w, h; final List<int[]> rates = new ArrayList<>();
        Fmt(int w, int h) { this.w = w; this.h = h; }
        float ar() { return (float) w / h; }
    }

    /** initSupportedFormatsLocked/getCandidateSupportedFormatsLocked/trimSupportedFormats. */
    static List<Fmt> formats(Node n) {
        Map<Long, Fmt> by = new HashMap<>();
        for (int[] m : n.modes) {
            if (m[1] > m[0] || m[2] <= 0 || m[3] <= 0) continue;
            Fmt f = by.computeIfAbsent(((long) m[0] << 32) | m[1], k -> new Fmt(m[0], m[1]));
            boolean known = false;
            for (int[] r : f.rates) known |= (long) r[0] * m[3] == (long) m[2] * r[1];
            if (!known) f.rates.add(new int[] {m[2], m[3]});
        }
        List<Fmt> hor = trim(false, by.values()), ver = trim(true, by.values());
        if (hor.isEmpty()) return ver;
        if (ver.isEmpty()) return hor;
        Fmt mh = hor.get(hor.size() - 1), mv = ver.get(ver.size() - 1);
        if (mh.w == mv.w && mh.h == mv.h) return hor.size() > ver.size() ? hor : ver;
        if (mh.w >= mv.w && mh.h >= mv.h) return hor;
        if (mh.w <= mv.w && mh.h <= mv.h) return ver;
        return hor.size() > ver.size() ? hor : ver;
    }
    static List<Fmt> trim(boolean vertical, java.util.Collection<Fmt> in) {
        List<Fmt> s = new ArrayList<>(in);
        if (vertical) s.sort((a, b) -> a.w == b.w ? Integer.compare(a.h, b.h) : Integer.compare(a.w, b.w));
        else s.sort((a, b) -> a.h == b.h ? Integer.compare(a.w, b.w) : Integer.compare(a.h, b.h));
        List<Fmt> out = new ArrayList<>();
        if (s.isEmpty()) return out;
        float max = s.get(s.size() - 1).ar();
        for (Fmt f : s) if (Math.abs(f.ar() - max) < 0.01f || (!vertical && f.ar() < max) || (vertical && f.ar() > max)) out.add(f);
        return out;
    }

    static int[] tags(String... names) {
        int[] t = new int[names.length];
        for (int i = 0; i < names.length; i++) t[i] = CameraMetadataNative.getTag(names[i]);
        return t;
    }

    /** The static metadata (ExternalCameraDevice::initCameraCharacteristics) plus what CameraProviderManager derives
     *  for every camera (zoom ratio range 1x, rotate-and-crop NONE). */
    static final class Hal {
        final List<Fmt> fmts; final CameraMetadataNative chars = new CameraMetadataNative();
        final ArrayList<String> charKeys = new ArrayList<>();
        Fmt max;
        <T> void put(CameraCharacteristics.Key<T> k, T v) { chars.set(k, v); charKeys.add(k.getName()); }

        final int facing;
        Hal(Node n, int facing) {
            this.facing = facing;
            fmts = formats(n);
            if (fmts.isEmpty()) throw new IllegalArgumentException("camera " + n.name + ": no supported formats");
            put(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL, CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL);
            put(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, new int[] {CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_OFF});
            put(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES, new int[] {CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO});
            put(CameraCharacteristics.CONTROL_MAX_REGIONS, new int[] {0, 0, 0});
            put(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, new int[] {CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF});
            put(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES, new int[] {CameraMetadata.CONTROL_AWB_MODE_AUTO});
            put(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES, new int[] {CameraMetadata.CONTROL_AE_MODE_ON});
            put(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS, new int[] {CameraMetadata.CONTROL_EFFECT_MODE_OFF});
            put(CameraCharacteristics.CONTROL_AVAILABLE_MODES, new int[] {CameraMetadata.CONTROL_MODE_OFF, CameraMetadata.CONTROL_MODE_AUTO});
            put(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, new int[] {CameraMetadata.EDGE_MODE_OFF});
            put(CameraCharacteristics.FLASH_INFO_AVAILABLE, false);
            put(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, new int[] {CameraMetadata.HOT_PIXEL_MODE_OFF});
            put(CameraCharacteristics.JPEG_AVAILABLE_THUMBNAIL_SIZES, new Size[] {new Size(0, 0), new Size(176, 144), new Size(240, 144), new Size(256, 144), new Size(240, 160), new Size(256, 154), new Size(240, 180)});
            put(new CameraCharacteristics.Key<Integer>("android.jpeg.maxSize", int.class), MAX_JPEG_BUF_SIZE);
            put(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION, CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED);
            put(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, new int[] {CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF});
            put(CameraCharacteristics.LENS_FACING, facing);
            put(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, new int[] {CameraMetadata.NOISE_REDUCTION_MODE_OFF});
            put(CameraCharacteristics.REQUEST_PARTIAL_RESULT_COUNT, 1);
            put(CameraCharacteristics.REQUEST_PIPELINE_MAX_DEPTH, (byte) 4);
            put(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_STREAMS, new int[] {0, MAX_PROCESSED_STREAM, MAX_STALL_STREAM});
            put(CameraCharacteristics.REQUEST_MAX_NUM_INPUT_STREAMS, 0);
            put(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM, 1f);
            put(CameraCharacteristics.SCALER_CROPPING_TYPE, CameraMetadata.SCALER_CROPPING_TYPE_CENTER_ONLY);
            put(CameraCharacteristics.SENSOR_AVAILABLE_TEST_PATTERN_MODES, new int[] {CameraMetadata.SENSOR_TEST_PATTERN_MODE_OFF, CameraMetadata.SENSOR_TEST_PATTERN_MODE_SOLID_COLOR});
            put(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE, CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN);
            put(CameraCharacteristics.SENSOR_ORIENTATION, 0);
            put(CameraCharacteristics.SHADING_AVAILABLE_MODES, new int[] {CameraMetadata.SHADING_MODE_OFF});
            put(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES, new int[] {CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF});
            put(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT, 0);
            put(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_HOT_PIXEL_MAP_MODES, new boolean[] {false});
            put(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES, new int[] {CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_OFF});
            put(CameraCharacteristics.SYNC_MAX_LATENCY, CameraMetadata.SYNC_MAX_LATENCY_UNKNOWN);
            put(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE, new Range<>(0, 0));
            put(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP, new Rational(0, 1));
            put(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, new int[] {CameraMetadata.CONTROL_AF_MODE_AUTO, CameraMetadata.CONTROL_AF_MODE_OFF});
            put(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES, new int[] {CameraMetadata.CONTROL_SCENE_MODE_DISABLED});
            put(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE, false);
            put(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE, false);
            // CameraProviderManager: deriveZoomRatioTags (no zoom: 1x), addRotateCropTags
            put(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE, new Range<>(1f, 1f));
            put(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES, new int[] {CameraMetadata.SCALER_ROTATE_AND_CROP_NONE});
            // initOutputCharsKeys: every size in the three formats; stall only for BLOB
            ArrayList<StreamConfiguration> sc = new ArrayList<>();
            ArrayList<StreamConfigurationDuration> fd = new ArrayList<>(), sd = new ArrayList<>();
            for (Fmt f : fmts) {
                long min = Long.MAX_VALUE;
                for (int[] r : f.rates) min = Math.min(min, 1000000000L * r[1] / r[0]);
                for (int hf : HAL_FORMATS) {
                    sc.add(new StreamConfiguration(hf, f.w, f.h, false));
                    fd.add(new StreamConfigurationDuration(hf, f.w, f.h, min));
                    sd.add(new StreamConfigurationDuration(hf, f.w, f.h, hf == HAL_BLOB ? 1000000000L : 0));
                }
            }
            put(CameraCharacteristics.SCALER_AVAILABLE_STREAM_CONFIGURATIONS, sc.toArray(new StreamConfiguration[0]));
            put(CameraCharacteristics.SCALER_AVAILABLE_MIN_FRAME_DURATIONS, fd.toArray(new StreamConfigurationDuration[0]));
            put(CameraCharacteristics.SCALER_AVAILABLE_STALL_DURATIONS, sd.toArray(new StreamConfigurationDuration[0]));
            // calculateMinFps: {fps / 2, fps} for every whole rate
            TreeSet<Integer> rates = new TreeSet<>();
            int minFps = Integer.MAX_VALUE;
            for (Fmt f : fmts) for (int[] r : f.rates) { int i = r[0] / r[1]; minFps = Math.min(minFps, i); rates.add(i); }
            @SuppressWarnings("unchecked") Range<Integer>[] fr = new Range[rates.size()];
            int i = 0;
            for (int r : rates) fr[i++] = new Range<>(r / 2, r);
            put(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES, fr);
            minFps /= 2;
            put(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION, minFps > 0 ? 1000000000L / minFps : Long.MAX_VALUE);
            for (Fmt f : fmts) if (max == null || (f.w >= max.w && f.h >= max.h)) max = f;
            put(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE, new Rect(0, 0, max.w, max.h));
            put(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE, new Rect(0, 0, max.w, max.h));
            put(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE, new Size(max.w, max.h));
            put(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, new int[] {CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE});
            String[] req = {"android.colorCorrection.aberrationMode", "android.control.aeAntibandingMode", "android.control.aeExposureCompensation",
                "android.control.aeLock", "android.control.aeMode", "android.control.aePrecaptureTrigger", "android.control.aeTargetFpsRange",
                "android.control.afMode", "android.control.afTrigger", "android.control.awbLock", "android.control.awbMode",
                "android.control.captureIntent", "android.control.effectMode", "android.control.mode", "android.control.sceneMode",
                "android.control.videoStabilizationMode", "android.flash.mode", "android.jpeg.orientation", "android.jpeg.quality",
                "android.jpeg.thumbnailQuality", "android.jpeg.thumbnailSize", "android.lens.opticalStabilizationMode",
                "android.noiseReduction.mode", "android.scaler.cropRegion", "android.sensor.testPatternMode",
                "android.statistics.faceDetectMode", "android.statistics.hotPixelMapMode", "android.control.zoomRatio",
                "android.scaler.rotateAndCrop"};
            String[] res = {"android.colorCorrection.aberrationMode", "android.control.aeAntibandingMode", "android.control.aeExposureCompensation",
                "android.control.aeLock", "android.control.aeMode", "android.control.aePrecaptureTrigger", "android.control.aeState",
                "android.control.aeTargetFpsRange", "android.control.afMode", "android.control.afState", "android.control.afTrigger",
                "android.control.awbLock", "android.control.awbMode", "android.control.awbState", "android.control.captureIntent",
                "android.control.effectMode", "android.control.mode", "android.control.sceneMode", "android.control.videoStabilizationMode",
                "android.flash.mode", "android.flash.state", "android.jpeg.orientation", "android.jpeg.quality", "android.jpeg.thumbnailQuality",
                "android.jpeg.thumbnailSize", "android.lens.opticalStabilizationMode", "android.noiseReduction.mode",
                "android.request.pipelineDepth", "android.scaler.cropRegion", "android.sensor.timestamp", "android.statistics.faceDetectMode",
                "android.statistics.hotPixelMapMode", "android.statistics.lensShadingMapMode", "android.statistics.sceneFlicker",
                "android.control.zoomRatio", "android.scaler.rotateAndCrop"};
            put(CameraCharacteristics.REQUEST_AVAILABLE_REQUEST_KEYS, tags(req));
            put(CameraCharacteristics.REQUEST_AVAILABLE_RESULT_KEYS, tags(res));
            put(CameraCharacteristics.REQUEST_AVAILABLE_SESSION_KEYS, new int[0]);
            charKeys.add("android.request.availableCharacteristicsKeys");
            chars.set(CameraCharacteristics.REQUEST_AVAILABLE_CHARACTERISTICS_KEYS, tags(charKeys.toArray(new String[0])));
        }

        int defaultFps() {
            boolean has30 = false; int maxFps = Integer.MIN_VALUE;
            for (Fmt f : fmts) for (int[] r : f.rates) { int i = r[0] / r[1]; maxFps = Math.max(maxFps, i); has30 |= i == 30; }
            return has30 ? 30 : maxFps;
        }

        /** ExternalCameraDeviceSession::initDefaultRequests (+ Camera3Device's zoom ratio / rotate-and-crop defaults);
         *  MANUAL and ZERO_SHUTTER_LAG: the HAL's ILLEGAL_ARGUMENT. */
        CameraMetadataNative defaults(int template) {
            int intent;
            switch (template) {
                case ICameraDeviceUser.TEMPLATE_PREVIEW: intent = CameraMetadata.CONTROL_CAPTURE_INTENT_PREVIEW; break;
                case ICameraDeviceUser.TEMPLATE_STILL_CAPTURE: intent = CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE; break;
                case ICameraDeviceUser.TEMPLATE_RECORD: intent = CameraMetadata.CONTROL_CAPTURE_INTENT_VIDEO_RECORD; break;
                case ICameraDeviceUser.TEMPLATE_VIDEO_SNAPSHOT: intent = CameraMetadata.CONTROL_CAPTURE_INTENT_VIDEO_SNAPSHOT; break;
                default: throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "Template ID " + template + " is invalid or not supported");
            }
            CameraMetadataNative m = new CameraMetadataNative();
            m.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_OFF);
            m.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 0);
            m.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            m.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO);
            m.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON);
            m.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
            m.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO);
            m.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
            m.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_DISABLED);
            m.set(CaptureRequest.CONTROL_EFFECT_MODE, CameraMetadata.CONTROL_EFFECT_MODE_OFF);
            m.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF);
            m.set(CaptureRequest.JPEG_THUMBNAIL_SIZE, new Size(240, 180));
            m.set(CaptureRequest.JPEG_QUALITY, (byte) 90);
            m.set(CaptureRequest.JPEG_THUMBNAIL_QUALITY, (byte) 90);
            m.set(CaptureRequest.JPEG_ORIENTATION, 0);
            m.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF);
            m.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF);
            m.set(CaptureRequest.SENSOR_TEST_PATTERN_MODE, CameraMetadata.SENSOR_TEST_PATTERN_MODE_OFF);
            m.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF);
            m.set(CaptureRequest.STATISTICS_HOT_PIXEL_MAP_MODE, false);
            int fps = defaultFps();
            m.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(fps / 2, fps));
            m.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO);
            m.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
            m.set(CaptureRequest.CONTROL_CAPTURE_INTENT, intent);
            m.set(CaptureRequest.SCALER_CROP_REGION, new Rect(0, 0, max.w, max.h));
            m.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f);
            m.set(CaptureRequest.SCALER_ROTATE_AND_CROP, CameraMetadata.SCALER_ROTATE_AND_CROP_NONE);
            return m;
        }

        /** The camera mode a stream of w x h is taken from: that size if the camera has it (all listed sizes are
         *  camera sizes), else the largest; the default frame rate if the size has it, else its highest. */
        int[] mode(Node n, int w, int h) {
            int[] best = null;
            int fps = defaultFps();
            for (int[] m : n.modes) {
                boolean size = m[0] == w && m[1] == h, bestSize = best != null && best[0] == w && best[1] == h;
                if (best == null || (size && !bestSize) || (size == bestSize && (m[0] * m[1] > best[0] * best[1]
                        || (m[0] * m[1] == best[0] * best[1] && rateScore(m, fps) > rateScore(best, fps))))) best = m;
            }
            return best;
        }
        static double rateScore(int[] m, int fps) { double r = m[3] > 0 ? (double) m[2] / m[3] : 0; return Math.abs(r - fps) < 0.5 ? 1000 : r; }
    }

    /** hardware::camera2::impl::CaptureResultExtras' defaults: an error of the device, not of a request. */
    static CaptureResultExtras noExtras() { return new CaptureResultExtras(-1, -1, -1, -1, -1, 0, -1, null, -1, -1, -1, false, 0); }

    // ------------------------------------------------------------------------------------- broker: CameraService
    static final class Service extends ICameraService.Stub implements Broker.Died {
        private long pw;   // the connection: open while an app listens for cameras or has one open, or is asking
        private final Map<Integer, IBinder> providers = new HashMap<>();   // by app pid
        private final Map<IBinder, ICameraServiceListener> listeners = new HashMap<>();
        private final Map<String, String> ids = new HashMap<>();   // camera ids by node serial, fixed while the broker runs
        private final Map<String, Client> clients = new HashMap<>();   // open cameras by id
        private final Map<String, Integer> told = new HashMap<>();   // the states the listeners know
        private Map<String, Cam> toldCams = Map.of();   // ... and their cameras
        private boolean portalRefused;
        private java.util.concurrent.ScheduledFuture<?> idle;

        Service() { load(); Broker.ON_PROCESS_DIED.add(this); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            if (code == REGISTER_PROVIDER || code == RELEASED) {
                d.enforceInterface("android.hardware.ICameraService");
                int pid = Binder.getCallingPid();
                if (code == RELEASED) closed(d.readString(), pid);
                else { IBinder p = d.readStrongBinder(); synchronized (this) { providers.put(pid, p); } }
                r.writeNoException();
                return true;
            }
            if (code == VENDOR_TAGS || code == VENDOR_TAG_CACHE) {   // as CameraService's C++ parcelables write none: their count, 0
                d.enforceInterface("android.hardware.ICameraService");
                r.writeNoException(); r.writeInt(1); r.writeInt(0);
                return true;
            }
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        static final int VENDOR_TAGS = transaction("getCameraVendorTagDescriptor"), VENDOR_TAG_CACHE = transaction("getCameraVendorTagCache");
        static int transaction(String method) {
            try {
                java.lang.reflect.Field f = ICameraService.Stub.class.getDeclaredField("TRANSACTION_" + method);
                f.setAccessible(true);
                return f.getInt(null);
            } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
        }

        // ---- the desktop's cameras
        /** An open camera. fd: the app's PipeWire connection, shut down when it has to give the camera back. */
        final class Client implements IBinder.DeathRecipient {
            final String id, serial; final int uid, pid; final String pkg; final ICameraDeviceCallbacks cb; final ParcelFileDescriptor fd;
            Client(String id, String serial, int uid, int pid, String pkg, ICameraDeviceCallbacks cb, ParcelFileDescriptor fd) {
                this.id = id; this.serial = serial; this.uid = uid; this.pid = pid; this.pkg = pkg; this.cb = cb; this.fd = fd;
            }
            @Override public void binderDied() { closed(id, pid); }
            /** CameraService evicts or blocks a client: the app is told, its connection ends whatever it does. */
            void evict(int error, String why) {
                D.log("broker: camera " + id + " taken from " + pkg + " pid " + pid + ": " + why);
                try { cb.onDeviceError(error, noExtras()); } catch (RemoteException e) { /* gone */ }
                end();
            }
            void end() {
                try { android.system.Os.shutdown(fd.getFileDescriptor(), android.system.OsConstants.SHUT_RDWR); } catch (android.system.ErrnoException e) { /* closed by PipeWire */ }
                try { fd.close(); } catch (java.io.IOException e) { }
                try { cb.asBinder().unlinkToDeath(this, 0); } catch (java.util.NoSuchElementException e) { }
            }
        }
        void closed(String id, int pid) {
            synchronized (this) {
                Client c = clients.get(id);
                if (c == null || c.pid != pid) return;
                clients.remove(id);
                c.end();
                D.log("broker: camera " + id + " closed by " + c.pkg + " pid " + pid);
            }
            changed();
        }
        public void processDied(int uid, int pid, boolean last) {
            ArrayList<String> mine = new ArrayList<>();
            synchronized (this) {
                providers.remove(pid);
                for (Client c : clients.values()) if (c.pid == pid) mine.add(c.id);
            }
            for (String id : mine) closed(id, pid);
        }
        /** The portal's question, if it has to be asked (no lock held: the user may take his time). */
        private void askPortal() {
            if (!Dbus.FLATPAK || System.getenv("PIPEWIRE_REMOTE") != null) return;
            synchronized (portalLock) {
                synchronized (this) { if (pw != 0 || portalRefused) return; }
                int fd = portal(true);
                if (fd >= 0) try { ParcelFileDescriptor.adoptFd(fd).close(); } catch (java.io.IOException e) { }
            }
        }
        private final Object portalLock = new Object();
        /** PipeWire's thread. */
        public void onChange() { Scheduling.TIMER.execute(this::changed); }

        private synchronized long connection() {
            if (pw != 0 && nFailed(pw)) { nClose(pw); pw = 0; }
            if (pw == 0) {
                if (System.getenv("PIPEWIRE_REMOTE") != null) pw = nOpen(-1, this);   // the desktop's PipeWire, bound into the broker only (box.sh AHL_PIPEWIRE)
                else if (Dbus.FLATPAK) { int fd = portal(false); if (fd >= 0) pw = nOpen(fd, this); }
                if (pw != 0) D.log("broker: camera: " + nNodes(pw).length + " camera(s)");
            }
            return pw;
        }
        /** What nobody needs any more: the connection. Holds this. */
        private void releaseIfUnused() {
            if (pw == 0 || !listeners.isEmpty() || !clients.isEmpty()) return;
            nClose(pw); pw = 0;
            D.log("broker: camera: PipeWire connection closed");
        }
        static final String CAMERA_PORTAL = "org.freedesktop.portal.Camera";
        /** A remote of the camera portal (Flatpak): without a question if the user allowed it before, else (ask) its question. */
        private int portal(boolean ask) {
            Dbus bus = null;
            try {
                bus = Dbus.session();
                try { return remote(bus); } catch (Dbus.Error e) { if (!ask || portalRefused) { D.log("broker: camera portal: " + e.getMessage()); return -1; } }
                java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
                long[] res = {2};
                Portal.request(bus, CAMERA_PORTAL, "AccessCamera", "a{sv}", new Object[0], (r, m) -> { res[0] = r; l.countDown(); });
                l.await();
                D.log("broker: camera portal: " + (res[0] == 0 ? "allowed" : "refused"));
                portalRefused = res[0] != 0;
                return portalRefused ? -1 : remote(bus);
            } catch (Dbus.Error | InterruptedException e) { D.log("broker: camera portal: " + e.getMessage()); return -1; }
            finally { if (bus != null) bus.close(); }
        }
        private static int remote(Dbus bus) throws Dbus.Error {
            return (Integer) bus.call(Portal.NAME, Portal.PATH, CAMERA_PORTAL, "OpenPipeWireRemote", "a{sv}", new HashMap<String, Object>())[0];
        }
        private static boolean portalHasCamera() {
            Dbus bus = null;
            try { bus = Dbus.session(); return Boolean.TRUE.equals(bus.get(Portal.NAME, Portal.PATH, CAMERA_PORTAL, "IsCameraPresent")); }
            catch (Dbus.Error e) { D.log("broker: camera portal: " + e.getMessage()); return false; }
            finally { if (bus != null) bus.close(); }
        }

        /** The cameras with supported formats. One webcam is what a phone has: camera 0 BACK and camera 1 FRONT, the same node (they
         *  conflict: one client at a time). Several: each once, where libcamera says it looks, else the first BACK and the second
         *  FRONT; the first BACK is 0, the first FRONT 1, others from 100 (ExternalCameraProvider's ids). Without the user's answer
         *  to the portal a Flatpak only knows that there is a camera. */
        private synchronized Map<String, Cam> cameras() {
            Map<String, Cam> m = new java.util.TreeMap<>(java.util.Comparator.comparingInt(Integer::parseInt));
            ArrayList<Node> nodes = new ArrayList<>();
            long c = connection();
            if (c != 0) for (String s : nNodes(c)) { Node n = Node.parse(s); if (!formats(n).isEmpty()) nodes.add(n); }
            else if (Dbus.FLATPAK && !portalRefused && portalHasCamera()) nodes.add(null);
            if (nodes.size() == 1) {
                m.put("0", new Cam(nodes.get(0), CameraMetadata.LENS_FACING_BACK));
                m.put("1", new Cam(nodes.get(0), CameraMetadata.LENS_FACING_FRONT));
                return m;
            }
            for (Node n : nodes) if (n.location.equals("back")) add(m, n, CameraMetadata.LENS_FACING_BACK);
                else if (n.location.equals("front")) add(m, n, CameraMetadata.LENS_FACING_FRONT);
            for (Node n : nodes) if (!n.location.equals("back") && !n.location.equals("front"))
                add(m, n, !m.containsKey("0") ? CameraMetadata.LENS_FACING_BACK : !m.containsKey("1") ? CameraMetadata.LENS_FACING_FRONT : CameraMetadata.LENS_FACING_EXTERNAL);
            return m;
        }
        private void add(Map<String, Cam> m, Node n, int facing) {
            String id = facing == CameraMetadata.LENS_FACING_BACK ? "0" : "1";
            if (facing == CameraMetadata.LENS_FACING_EXTERNAL || m.containsKey(id)) id = ids.computeIfAbsent(n.serial, k -> String.valueOf(CAMERA_ID_OFFSET + ids.size()));
            m.put(id, new Cam(n, facing));
        }
        /** One answer about the cameras; the connection stays only if somebody listens. */
        private synchronized <T> T ask(java.util.function.Function<Map<String, Cam>, T> f) {
            try { return f.apply(cameras()); } finally { releaseIfUnused(); }
        }
        private static Cam camera(Map<String, Cam> m, String id) {
            Cam n = m.get(id);
            if (n == null || n.node == null) throw new ServiceSpecificException(ERROR_ILLEGAL_ARGUMENT, "No camera device with ID \"" + id + "\" currently available");
            return n;
        }
        /** Characteristics. A Flatpak without the user's answer: the portal is asked only for an app that holds CAMERA (Android's
         *  question comes first); others get what any webcam does, so that they can go on and ask. */
        private Hal hal(String id) {
            boolean may = Am.checkComponentPermission(android.Manifest.permission.CAMERA, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (may) askPortal();
            return ask(m -> {
                Cam c = m.get(id);
                if (!may && c != null && c.node == null) return new Hal(Node.parse("0\t\tcamera\t640 480 30 1 0 0;1280 720 30 1 0 0;"), c.facing);
                return new Hal(camera(m, id).node, c.facing);
            });
        }
        private void exists(String id) { ask(m -> { if (!m.containsKey(id)) camera(m, id); return null; }); }

        private Map<String, Integer> states(Map<String, Cam> cams) {
            Map<String, Integer> m = new java.util.LinkedHashMap<>();
            for (String id : cams.keySet()) m.put(id, clients.containsKey(id) ? ICameraServiceListener.STATUS_NOT_AVAILABLE : ICameraServiceListener.STATUS_PRESENT);
            return m;
        }
        /** CameraService::updateStatus and onDeviceStatusChanged: clients of a camera that went are told, then the listeners. A
         *  camera whose node is another one now went and came. */
        private void changed() {
            ArrayList<Runnable> tell = new ArrayList<>();
            synchronized (this) {
                if (pw == 0 && listeners.isEmpty() && clients.isEmpty()) return;
                Map<String, Cam> cams = cameras();
                for (Client c : new ArrayList<>(clients.values())) if (!cams.containsKey(c.id) || !cams.get(c.id).serial().equals(c.serial))
                    clients.remove(c.id).evict(ICameraDeviceCallbacks.ERROR_CAMERA_DISCONNECTED, "the camera is gone");
                for (Map.Entry<String, Cam> e : toldCams.entrySet()) {
                    Cam n = cams.get(e.getKey());
                    boolean same = n != null && n.facing == e.getValue().facing && (n.serial().equals(e.getValue().serial()) || e.getValue().node == null);
                    if (!same && told.remove(e.getKey()) != null) tell(tell, e.getKey(), ICameraServiceListener.STATUS_NOT_PRESENT);
                }
                Map<String, Integer> now = states(cams);
                for (Map.Entry<String, Integer> e : now.entrySet()) if (!e.getValue().equals(told.get(e.getKey()))) tell(tell, e.getKey(), e.getValue());
                told.clear(); told.putAll(now); toldCams = cams;
                releaseIfUnused();
            }
            for (Runnable r : tell) r.run();
        }
        private void tell(ArrayList<Runnable> to, String id, int status) {
            for (ICameraServiceListener l : listeners.values())
                to.add(() -> { try { l.onStatusChanged(status, id, 0); } catch (RemoteException e) { /* its death is on the way */ } });
        }
        /** CameraService's UidPolicy and BasicClient::opChanged: a client whose uid went idle or whose CAMERA is only for the
         *  foreground it left is blocked (ERROR_CAMERA_DISABLED). Runs while a camera is open. */
        private void checkIdle() {
            boolean any = false;
            synchronized (this) {
                for (Client c : new ArrayList<>(clients.values())) {
                    boolean active = Am.uidActive(c.uid);
                    if (active && Broker.appOps.checkOperation(android.app.AppOpsManager.OP_CAMERA, c.uid, c.pkg) == android.app.AppOpsManager.MODE_ALLOWED) continue;
                    clients.remove(c.id).evict(ICameraDeviceCallbacks.ERROR_CAMERA_DISABLED, active ? "not in the foreground" : "its uid is idle"); any = true;
                }
                if (clients.isEmpty()) { idle.cancel(false); idle = null; }
            }
            if (any) changed();
        }

        public int getNumberOfCameras(int type, android.content.AttributionSourceState a, int policy) { return ask(Map::size); }
        public android.hardware.CameraInfo getCameraInfo(int id, android.content.res.CameraCompatibilityInfo c, android.content.AttributionSourceState a, int policy) {
            ArrayList<Cam> cams = new ArrayList<>(ask(Map::values));
            if (id < 0 || id >= cams.size()) throw new ServiceSpecificException(ERROR_ILLEGAL_ARGUMENT, "CameraInfo is invalid");
            android.hardware.CameraInfo i = new android.hardware.CameraInfo();
            i.info.facing = cams.get(id).facing == CameraMetadata.LENS_FACING_BACK ? android.hardware.Camera.CameraInfo.CAMERA_FACING_BACK
                    : android.hardware.Camera.CameraInfo.CAMERA_FACING_FRONT;   // CameraProviderManager: EXTERNAL -> FRONT
            i.info.orientation = 0;
            return i;
        }
        /** camera1's clients (ahl.Camera1, where Android has Camera2Client in the service) come through connectDevice. */
        public android.hardware.ICamera connect(android.hardware.ICameraClient c, int id, int t, android.content.res.CameraCompatibilityInfo ci,
                boolean slow, android.content.AttributionSourceState a, int p) {
            throw new ServiceSpecificException(ERROR_INVALID_OPERATION, "camera1 clients use connectDevice");
        }
        public android.hardware.camera2.ICameraDeviceUser connectDevice(ICameraDeviceCallbacks cb, String id, int oom, int targetSdk,
                android.content.res.CameraCompatibilityInfo compat, android.content.AttributionSourceState attr, int policy, boolean shared) {
            int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
            Pm.Pkg k = Broker.pm.forUid(uid);
            String pkg = k != null ? k.name : String.valueOf(uid);
            // CameraService::validateClientPermissionsLocked
            if (Am.checkComponentPermission(android.Manifest.permission.CAMERA, pid, uid, 0, -1, true) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                D.log("broker: camera: " + pkg + " denied (no CAMERA)");
                throw new ServiceSpecificException(ERROR_PERMISSION_DENIED, String.format("Caller \"%s\" (PID %d, UID %d) cannot open camera \"%s\" without camera permission", pkg, pid, uid, id));
            }
            if (shared) throw new ServiceSpecificException(ERROR_ILLEGAL_ARGUMENT, "Camera \"" + id + "\" does not support shared mode");
            if (!Am.uidActive(uid)) throw new ServiceSpecificException(ERROR_DISABLED, String.format("Caller \"%s\" (PID %d, UID %d) cannot open camera \"%s\" from background (calling UID is not active)", pkg, pid, uid, id));
            if (Broker.appOps.checkOperation(android.app.AppOpsManager.OP_CAMERA, uid, pkg) != android.app.AppOpsManager.MODE_ALLOWED)   // startCameraOps
                throw new ServiceSpecificException(ERROR_DISABLED, "Camera \"" + id + "\" disabled by policy");
            askPortal();
            IBinder p; Cam cam; Node n; ParcelFileDescriptor mine = null, app = null;
            synchronized (this) {
                p = providers.get(pid);
                if (p == null) throw new ServiceSpecificException(ERROR_DISCONNECTED, "No camera provider in process " + pid);
                try {
                    cam = camera(cameras(), id);
                    n = cam.node;
                    // handleEvictionsLocked (ClientManager::wouldEvictLocked): one client per camera and per node (conflicting devices). A
                    // caller that holds the node through the other id keeps that; else the caller, which is active, evicts an older
                    // client, but not a foreground app's camera while its own is only just leaving the foreground
                    for (Client old : new ArrayList<>(clients.values())) {
                        if (!old.serial.equals(n.serial)) continue;
                        boolean same = old.id.equals(id);
                        if (old.uid != uid && Am.uidResumed(old.uid) && !Am.uidResumed(uid) || !same && old.pid == pid)
                            throw same ? new ServiceSpecificException(ERROR_CAMERA_IN_USE, "Higher-priority client using camera, ID \"" + id + "\" currently unavailable")
                                    : new ServiceSpecificException(ERROR_MAX_CAMERAS_IN_USE, "Too many cameras already open, cannot open camera \"" + id + "\"");
                        clients.remove(old.id).evict(ICameraDeviceCallbacks.ERROR_CAMERA_DISCONNECTED, "evicted by " + pkg + " pid " + pid);
                    }
                    int fd = System.getenv("PIPEWIRE_REMOTE") != null ? nRemote(pw, n.id) : portal(false);
                    if (fd < 0) throw new ServiceSpecificException(ERROR_DISCONNECTED, "Camera \"" + id + "\" disconnected");
                    app = ParcelFileDescriptor.adoptFd(fd);
                    mine = app.dup();
                    Client c = new Client(id, n.serial, uid, pid, pkg, cb, mine);
                    clients.put(id, c);
                    cb.asBinder().linkToDeath(c, 0);
                } catch (RemoteException | java.io.IOException e) {
                    throw new ServiceSpecificException(ERROR_DISCONNECTED, "Camera \"" + id + "\": " + e);
                } finally { releaseIfUnused(); }
                if (idle == null) idle = Scheduling.TIMER.scheduleWithFixedDelay(this::checkIdle, 2, 2, java.util.concurrent.TimeUnit.SECONDS);
            }
            Parcel d = Parcel.obtain(p), r = Parcel.obtain();   // crafted for the provider's RPC session
            boolean ok = false;
            try {
                d.writeStrongBinder(cb.asBinder()); d.writeString(id); d.writeFileDescriptor(app.getFileDescriptor()); d.writeString(n.serial); d.writeInt(cam.facing);
                p.transact(OPEN, d, r, 0);
                r.readException();
                IBinder dev = r.readStrongBinder();
                D.log("broker: camera " + id + " (" + n.name + ") opened by " + pkg + " pid " + pid);
                ok = true;
                return ICameraDeviceUser.Stub.asInterface(dev);
            } catch (RemoteException e) {
                throw new ServiceSpecificException(ERROR_DISCONNECTED, "Camera provider of " + pkg + ": " + e);
            } finally {
                d.recycle(); r.recycle();
                try { app.close(); } catch (java.io.IOException e) { }
                if (ok) changed(); else closed(id, pid);
            }
        }
        public synchronized CameraStatus[] addListener(ICameraServiceListener l) {
            listeners.put(l.asBinder(), l);
            try { l.asBinder().linkToDeath(() -> removeListener(l), 0); } catch (RemoteException e) { removeListener(l); }
            Map<String, Cam> cams = cameras();
            Map<String, Integer> now = states(cams);
            told.putAll(now); toldCams = cams;
            ArrayList<CameraStatus> s = new ArrayList<>();
            for (Map.Entry<String, Integer> e : now.entrySet()) {
                CameraStatus c = new CameraStatus();
                c.cameraId = e.getKey(); c.status = e.getValue(); c.unavailablePhysicalCameras = new String[0]; c.clientPackage = ""; c.deviceId = 0;
                s.add(c);
            }
            return s.toArray(new CameraStatus[0]);
        }
        public synchronized void removeListener(ICameraServiceListener l) { listeners.remove(l.asBinder()); if (listeners.isEmpty()) { told.clear(); toldCams = Map.of(); } releaseIfUnused(); }
        public android.hardware.camera2.utils.ConcurrentCameraIdCombination[] getConcurrentCameraIds() { return new android.hardware.camera2.utils.ConcurrentCameraIdCombination[0]; }
        public boolean isConcurrentSessionConfigurationSupported(android.hardware.camera2.utils.CameraIdAndSessionConfiguration[] s, int t, android.content.AttributionSourceState a, int p) { return false; }
        public void injectSessionParams(String id, CameraMetadataNative m) { throw new ServiceSpecificException(ERROR_PERMISSION_DENIED, "injectSessionParams needs CAMERA_INJECT_EXTERNAL_CAMERA"); }
        /** No keys need the permission here (an external camera has none of REQUEST_CHARACTERISTIC_KEYS_NEEDING_PERMISSION). */
        public CameraMetadataNative getCameraCharacteristics(String id, int t, android.content.res.CameraCompatibilityInfo c, android.content.AttributionSourceState a, int p) {
            return hal(id).chars;
        }
        public android.hardware.camera2.params.VendorTagDescriptor getCameraVendorTagDescriptor() { return null; }
        public android.hardware.camera2.params.VendorTagDescriptorCache getCameraVendorTagCache() { return null; }
        public String getLegacyParameters(int id) { throw new ServiceSpecificException(ERROR_ILLEGAL_ARGUMENT, "No legacy parameters"); }
        public boolean isHiddenPhysicalCamera(String id) { return false; }
        public android.hardware.camera2.ICameraInjectionSession injectCamera(String pkg, String internal, String external, android.hardware.camera2.ICameraInjectionCallback cb) {
            throw new ServiceSpecificException(ERROR_PERMISSION_DENIED, "injectCamera needs CAMERA_INJECT_EXTERNAL_CAMERA");
        }
        public void setTorchMode(String id, boolean on, IBinder b, android.content.AttributionSourceState a, int p) { noFlash(id); }
        public void turnOnTorchWithStrengthLevel(String id, int l, IBinder b, android.content.AttributionSourceState a, int p) { noFlash(id); }
        public int getTorchStrengthLevel(String id, android.content.AttributionSourceState a, int p) { noFlash(id); return 0; }
        void noFlash(String id) { exists(id); throw new ServiceSpecificException(ERROR_ILLEGAL_ARGUMENT, "Camera \"" + id + "\" does not have a flash unit"); }
        public void notifySystemEvent(int e, int[] a) {}
        public void notifyDisplayConfigurationChange() {}
        public void notifyDeviceStateChange(long s) {}
        public String reportExtensionSessionStats(android.hardware.CameraExtensionSessionStats s) { return ""; }
        public CameraMetadataNative createDefaultRequest(String id, int t, android.content.AttributionSourceState a, int p) { return hal(id).defaults(t); }
        public boolean isSessionConfigurationWithParametersSupported(String id, int t, android.hardware.camera2.params.SessionConfiguration s, android.content.AttributionSourceState a, int p) {
            exists(id); return s.getSessionType() == android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR;
        }
        public CameraMetadataNative getSessionCharacteristics(String id, int t, android.content.res.CameraCompatibilityInfo c, android.hardware.camera2.params.SessionConfiguration s, android.content.AttributionSourceState a, int p) {
            return hal(id).chars;
        }
    }

    /** System features, fixed for the broker's lifetime as a device's feature XMLs: with the desktop's PipeWire the
     *  (or, in a Flatpak, the camera portal) the device has cameras on both sides and supports external ones, whatever is plugged in now. */
    static android.util.ArrayMap<String, android.content.pm.FeatureInfo> systemFeatures() {
        android.util.ArrayMap<String, android.content.pm.FeatureInfo> m = new android.util.ArrayMap<>();
        if (System.getenv("PIPEWIRE_REMOTE") != null || Dbus.FLATPAK)
            for (String n : new String[] {android.content.pm.PackageManager.FEATURE_CAMERA_ANY, android.content.pm.PackageManager.FEATURE_CAMERA,
                    android.content.pm.PackageManager.FEATURE_CAMERA_FRONT, android.content.pm.PackageManager.FEATURE_CAMERA_EXTERNAL}) {
                android.content.pm.FeatureInfo f = new android.content.pm.FeatureInfo(); f.name = n; m.put(n, f);
            }
        return m;
    }

    // ------------------------------------------------------------------------------------- app: provider (HAL's place)
    private static Provider provider;
    /** App process, first lookup of "media.camera" (Local): natives, and this process's provider with the broker. */
    static synchronized void registerProvider(IBinder service) {
        if (provider != null) return;
        load();
        D.camera();   // libahl_camera: the stream
        provider = new Provider();
        Parcel d = Parcel.obtain(service), r = Parcel.obtain();   // crafted for the broker's RPC session
        try {
            d.writeInterfaceToken("android.hardware.ICameraService");
            d.writeStrongBinder(provider);
            service.transact(REGISTER_PROVIDER, d, r, 0);
            r.readException();
        } catch (RemoteException e) { D.log("app: camera provider not registered: " + e); }
        finally { d.recycle(); r.recycle(); }
    }

    static void released(String id) {
        try {
            IBinder service = D.brokerSm.checkService("media.camera");
            Parcel d = Parcel.obtain(service), r = Parcel.obtain();
            try {
                d.writeInterfaceToken("android.hardware.ICameraService");
                d.writeString(id);
                service.transact(RELEASED, d, r, 0);
                r.readException();
            } finally { d.recycle(); r.recycle(); }
        } catch (RemoteException e) { D.log("app: camera " + id + ": " + e); }
    }

    static final class Provider extends Binder {
        @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            if (code != OPEN) return super.onTransact(code, d, r, f);   // only the broker has this binder
            ICameraDeviceCallbacks cb = ICameraDeviceCallbacks.Stub.asInterface(d.readStrongBinder());
            String id = d.readString();
            ParcelFileDescriptor fd = d.readFileDescriptor();
            String serial = d.readString();
            try {
                Device dev = new Device(cb, id, fd.detachFd(), serial, d.readInt());
                r.writeNoException();
                r.writeStrongBinder(dev);
            } catch (RuntimeException e) { r.writeException(e); }
            return true;
        }
    }

    /** One open camera: ICameraDeviceUser as CameraDeviceClient/Camera3Device answer it, frames from PipeWire. */
    static final class Device extends ICameraDeviceUser.Stub {
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
            if (code == SUBMIT || code == SUBMIT_LIST) return submit(code, d, r);
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        static final int SUBMIT = transaction("submitRequest"), SUBMIT_LIST = transaction("submitRequestList");
        static int transaction(String method) {
            try {
                java.lang.reflect.Field f = ICameraDeviceUser.Stub.class.getDeclaredField("TRANSACTION_" + method);
                f.setAccessible(true);
                return f.getInt(null);
            } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
        }
        /** Requests as libcamera2ndk sends them too: targets as stream and surface index (CameraDeviceClient takes both). */
        boolean submit(int code, android.os.Parcel d, android.os.Parcel r) {
            d.enforceInterface(DESCRIPTOR);
            try {
                CaptureRequest[] list;
                if (code == SUBMIT) list = new CaptureRequest[] {d.readInt() != 0 ? request(d) : null};
                else {
                    int n = d.readInt();
                    list = n < 0 ? null : new CaptureRequest[n];
                    for (int i = 0; i < n; i++) list[i] = d.readInt() != 0 ? request(d) : null;
                }
                boolean streaming = d.readBoolean();
                SubmitInfo s = code == SUBMIT ? submitRequest(list[0], streaming) : submitRequestList(list, streaming);
                r.writeNoException();
                r.writeTypedObject(s, 0);
            } catch (RuntimeException e) { r.writeException(e); }
            return true;
        }
        /** CaptureRequest.readFromParcel, and stream/surface index pairs for the targets they name. */
        CaptureRequest request(android.os.Parcel d) {
            android.os.Parcel j = android.os.Parcel.obtain();
            try {
                int n = d.readInt();
                j.writeInt(n);
                for (int i = 0; i < n; i++) {
                    j.writeString(d.readString());
                    CameraMetadataNative m = new CameraMetadataNative();
                    m.readFromParcel(d);
                    m.writeToParcel(j, 0);
                }
                j.writeInt(d.readInt());   // reprocess
                ArrayList<Surface> targets = new ArrayList<>();
                int ns = d.readInt();
                for (int i = 0; i < ns; i++) { d.readString(); targets.add(Surface.CREATOR.createFromParcel(d)); }
                int ni = d.readInt();
                for (int i = 0; i < ni; i++) {
                    int stream = d.readInt(), surface = d.readInt();
                    OutputConfiguration oc;
                    synchronized (this) { oc = streams.get(stream); }
                    if (oc == null || surface < 0 || surface >= oc.getSurfaces().size())
                        throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "Request targets Surface that is not part of current capture session");
                    targets.add(oc.getSurfaces().get(surface));
                }
                j.writeParcelableArray(targets.toArray(new Surface[0]), 0);
                j.writeInt(0);
                int tag = d.readInt();
                j.writeInt(tag);
                if (tag == 1) j.writeString(d.readString());
                j.setDataPosition(0);
                return CaptureRequest.CREATOR.createFromParcel(j);
            } finally { j.recycle(); }
        }
        static final class Req { final int id; final CaptureRequest[] list; int next; Req(int id, CaptureRequest[] l) { this.id = id; list = l; } }
        final ICameraDeviceCallbacks cb; final String id; final long pw; final Node node; final Hal hal;
        final ExecutorService cbx = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "camera-callbacks"); t.setDaemon(true); return t; });
        final android.util.SparseArray<OutputConfiguration> streams = new android.util.SparseArray<>();
        final ArrayDeque<Object[]> queue = new ArrayDeque<>();   // {Req, CaptureRequest, subsequence}
        Req repeating; int nextStream, nextRequest; long nextFrame, repeatingLast = NO_IN_FLIGHT_REPEATING_FRAMES;
        private final Object pwUse = new Object();   // pw is not closed meanwhile (never taken on the stream's thread)
        boolean busy, closed, streaming, lost; Sink sink; int[] streamMode; int audioRestriction; long frames;
        boolean afLocked;
        final Gl gl = new Gl();

        Device(ICameraDeviceCallbacks cb, String id, int fd, String serial, int facing) {
            this.cb = cb; this.id = id;
            pw = nOpen(fd, this);
            if (pw == 0) throw new ServiceSpecificException(ICameraService.ERROR_DISCONNECTED, "camera remote: no connection");
            Node n = null;
            for (String s : nNodes(pw)) { Node x = Node.parse(s); if (x.serial.equals(serial)) n = x; }
            if (n == null) { nClose(pw); throw new ServiceSpecificException(ICameraService.ERROR_DISCONNECTED, "camera node not visible"); }
            node = n; hal = new Hal(n, facing);
            D.log("app: camera " + id + " provider: node " + n.name + " (" + nNodes(pw).length + " node(s) visible), " + n.modes.size() + " modes");
        }

        void check() { if (closed || lost) throw new ServiceSpecificException(ICameraService.ERROR_DISCONNECTED, "Camera " + id + " has been disconnected"); }

        /** PipeWire's thread: the camera node went, or the connection ended. The app hears of it from the broker, which sees
         *  the node go too or ended the connection itself (with its reason). */
        public void onChange() {
            post(() -> {
                boolean here = false;
                synchronized (pwUse) {
                    synchronized (this) { if (closed || lost) return; }
                    if (!nFailed(pw)) for (String s : nNodes(pw)) here |= Node.parse(s).id == node.id;
                }
                if (here) return;
                synchronized (this) { lost = true; }
                D.log("app: camera " + id + " is gone");
            });
        }

        public void disconnect() {
            synchronized (this) { if (closed) return; closed = true; queue.clear(); repeating = null; }
            synchronized (pwUse) { nClose(pw); }
            gl.release();
            synchronized (this) { for (int i = 0; i < streams.size(); i++) release(streams.keyAt(i), null); }
            released(id);
            cbx.shutdown();
            D.log("app: camera " + id + " closed after " + frames + " frames");
        }
        public SubmitInfo submitRequest(CaptureRequest r, boolean streaming) { return submitRequestList(new CaptureRequest[] {r}, streaming); }
        public SubmitInfo submitRequestList(CaptureRequest[] list, boolean streaming) {
            long last;
            int rid;
            synchronized (this) {
                check();
                if (list == null || list.length == 0) throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "Empty request list");
                for (CaptureRequest r : list) {
                    if (r.getTargets().isEmpty()) throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "Request has no output targets");
                    for (Surface s : r.getTargets()) if (streamOf(s) < 0)
                        throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "Request targets Surface that is not part of current capture session");
                }
                rid = nextRequest++;
                Req q = new Req(rid, list);
                if (streaming) { last = repeatingLast; repeating = q; repeatingLast = NO_IN_FLIGHT_REPEATING_FRAMES; }
                else { for (int i = 0; i < list.length; i++) queue.add(new Object[] {q, list[i], i}); last = nextFrame + queue.size() - 1; }
                busy = true;
            }
            startStream();
            return new SubmitInfo(rid, last);
        }
        public SubmitInfo startStreaming(int[] s, int[] i) { throw new ServiceSpecificException(ICameraService.ERROR_INVALID_OPERATION, "startStreaming: shared mode only"); }
        public long cancelRequest(int rid) {
            synchronized (this) {
                check();
                if (repeating == null || repeating.id != rid) throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "Request ID " + rid + " is not the active repeating request");
                repeating = null;
                long l = repeatingLast; repeatingLast = NO_IN_FLIGHT_REPEATING_FRAMES;
                idleIfDone();
                return l;
            }
        }
        public void beginConfigure() { check(); }
        public int[] endConfigure(int mode, CameraMetadataNative params, long start) {
            check();
            if (mode != NORMAL_MODE) throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "Unsupported operating mode " + mode);
            int[] m = pickMode();
            if (streaming && (m == null || !java.util.Arrays.equals(m, streamMode))) { nStop(pw); streaming = false; }
            return new int[0];
        }
        public boolean isSessionConfigurationSupported(android.hardware.camera2.params.SessionConfiguration s) {
            return s.getSessionType() == android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR;
        }
        public synchronized void deleteStream(int sid) { check(); release(sid, null); streams.remove(sid); }
        /** The surfaces of a stream that is gone or has others now. */
        void drop(Surface s) {
            gl.drop(s);
            if (s.isValid()) nRelease(s);
        }
        private void release(int sid, OutputConfiguration now) {
            OutputConfiguration oc = streams.get(sid);
            if (oc != null) for (Surface s : oc.getSurfaces()) if (now == null || !now.getSurfaces().contains(s)) drop(s);
        }
        public synchronized int createStream(OutputConfiguration oc) {
            check();
            // SessionConfigurationUtils::createSurfaceFromGbp: a format of the stream configurations, or a flexible
            // consumer whose format the HAL picks (IMPLEMENTATION_DEFINED): a native EGL window (SurfaceView) or an RGBA
            // consumer (texture, video encoder; the host BufferQueue reports no consumer usage, so RGBA counts as one)
            for (Surface s : oc.getSurfaces()) {
                int f = android.hardware.camera2.utils.SurfaceUtils.getSurfaceFormat(s);
                boolean flexible = f == 1 || f == 2 || f == 5 || nIsEglWindow(s);   // HAL RGBA_8888, RGBX_8888, BGRA_8888
                if (f != HAL_BLOB && f != HAL_YCBCR_420_888 && f != HAL_IMPL && !flexible)
                    throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, String.format("Camera %s: Format %#x is not supported", id, f));
            }
            int sid = nextStream++;
            streams.put(sid, oc);
            return sid;
        }
        public int createInputStream(int w, int h, int f, boolean multi) { throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "No input streams (REQUEST_MAX_NUM_INPUT_STREAMS 0)"); }
        public Surface getInputSurface() { throw new ServiceSpecificException(ICameraService.ERROR_INVALID_OPERATION, "No input stream"); }
        public CameraMetadataNative createDefaultRequest(int t) { check(); return hal.defaults(t); }
        public CameraMetadataNative getCameraInfo() { check(); return new CameraMetadataNative(hal.chars); }
        public void waitUntilIdle() {
            synchronized (this) {
                check();
                if (repeating != null) throw new ServiceSpecificException(ICameraService.ERROR_INVALID_OPERATION, "Camera " + id + ": Cannot wait for idle while streaming");
                long until = System.currentTimeMillis() + 3000;
                while (!queue.isEmpty() && System.currentTimeMillis() < until) try { wait(50); } catch (InterruptedException e) { break; }
            }
        }
        public long flush() {
            ArrayList<Object[]> dropped;
            long last;
            synchronized (this) {
                check();
                dropped = new ArrayList<>(queue); queue.clear();
                repeating = null; last = repeatingLast; repeatingLast = NO_IN_FLIGHT_REPEATING_FRAMES;
                for (Object[] q : dropped) { long fn = nextFrame++; post(() -> cb.onDeviceError(ICameraDeviceCallbacks.ERROR_CAMERA_REQUEST, extras(q, fn, fn - 1))); }
                idleIfDone();
            }
            return last;
        }
        public void prepare(int sid) { check(); post(() -> cb.onPrepared(sid)); }
        public void tearDown(int sid) { check(); }
        public void prepare2(int max, int sid) { prepare(sid); }
        /** CameraDeviceClient::updateOutputConfiguration: the first surface names the stream, none of another stream; a surface
         *  that goes must not be a target of the repeating or a queued request (Camera3Device::updateStream: -EBUSY). */
        public synchronized void updateOutputConfiguration(int sid, OutputConfiguration oc) {
            check();
            java.util.List<Surface> now = oc.getSurfaces();
            if (now.isEmpty()) throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "surfaces must not be empty");
            int first = streamOf(now.get(0));
            if (first < 0) throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "OutputConfiguration is invalid");
            if (first != sid) throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "Stream id is invalid");
            for (Surface s : now) { int o = streamOf(s); if (o >= 0 && o != sid) throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "Target Surface is invalid"); }
            for (Surface s : streams.get(sid).getSurfaces()) {
                boolean stays = false;
                for (Surface n : now) stays |= same(s, n);
                if (!stays && pending(s)) throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT,
                        "Camera " + id + ": Error updating stream: Device or resource busy (-16)");
            }
            release(sid, oc); streams.put(sid, oc);
        }
        /** RequestThread::isOutputSurfacePending */
        private boolean pending(Surface s) {
            java.util.List<CaptureRequest> l = new ArrayList<>();
            if (repeating != null) l.addAll(java.util.Arrays.asList(repeating.list));
            for (Object[] q : queue) l.add((CaptureRequest) q[1]);
            for (CaptureRequest r : l) for (Surface t : r.getTargets()) if (same(s, t)) return true;
            return false;
        }
        public synchronized void finalizeOutputConfigurations(int sid, OutputConfiguration oc) { check(); release(sid, oc); streams.put(sid, oc); }
        /** A result queue as Camera3Device's (read pointer, write pointer, data): results come in the callback, never through it. */
        public android.hardware.common.fmq.MQDescriptor<Byte, Byte> getCaptureResultMetadataQueue() {
            android.hardware.common.fmq.MQDescriptor<Byte, Byte> q = new android.hardware.common.fmq.MQDescriptor<>();
            try (android.os.SharedMemory m = android.os.SharedMemory.create("camera results", 16 + 4096)) {
                q.handle = new android.hardware.common.NativeHandle();
                q.handle.fds = new ParcelFileDescriptor[] {ParcelFileDescriptor.dup(m.getFileDescriptor())};
                q.handle.ints = new int[0];
            } catch (android.system.ErrnoException | java.io.IOException e) { return new android.hardware.common.fmq.MQDescriptor<>(); }
            q.grantors = new android.hardware.common.fmq.GrantorDescriptor[3];
            for (int i = 0; i < 3; i++) {
                q.grantors[i] = new android.hardware.common.fmq.GrantorDescriptor();
                q.grantors[i].offset = i * 8; q.grantors[i].extent = i < 2 ? 8 : 4096;
            }
            q.quantum = 1;
            return q;
        }
        public void setCameraAudioRestriction(int m) { audioRestriction = m; }
        public int getGlobalAudioRestriction() { return audioRestriction; }
        public android.hardware.camera2.ICameraOfflineSession switchToOffline(ICameraDeviceCallbacks c, int[] ids) {
            throw new ServiceSpecificException(ICameraService.ERROR_INVALID_OPERATION, "Camera " + id + ": no offline processing");
        }
        public boolean isPrimaryClient() { return true; }

        int streamOf(Surface s) {
            for (int i = 0; i < streams.size(); i++) if (own(streams.keyAt(i), s) != null) return streams.keyAt(i);
            return -1;
        }
        /** The stream's Surface that is this one or another of the same queue (CameraDeviceClient: the producer's binder). */
        Surface own(int sid, Surface s) {
            for (Surface x : streams.get(sid).getSurfaces()) if (x == s) return x;
            for (Surface x : streams.get(sid).getSurfaces()) if (same(x, s)) return x;
            return null;
        }
        static boolean same(Surface a, Surface b) {
            return a == b || a.isValid() && b.isValid() && android.hardware.camera2.utils.SurfaceUtils.getSurfaceId(a) == android.hardware.camera2.utils.SurfaceUtils.getSurfaceId(b);
        }
        /** CameraUtils::getRotationTransform for a sensor in the display's orientation: the preview of a front camera is mirrored. */
        int transform(int sid) {
            OutputConfiguration oc;
            synchronized (this) { oc = streams.get(sid); }
            switch (oc.getMirrorMode()) {
                case OutputConfiguration.MIRROR_MODE_AUTO: return hal.facing == CameraMetadata.LENS_FACING_FRONT ? FLIP_H : 0;
                case OutputConfiguration.MIRROR_MODE_H: return FLIP_H;
                case OutputConfiguration.MIRROR_MODE_V: return FLIP_V;
                default: return 0;
            }
        }
        /** The camera mode for the largest configured output. */
        synchronized int[] pickMode() {
            int w = 0, h = 0;
            for (int i = 0; i < streams.size(); i++) {
                OutputConfiguration oc = streams.valueAt(i);
                for (Surface s : oc.getSurfaces()) {
                    Size z = android.hardware.camera2.utils.SurfaceUtils.getSurfaceSize(s);
                    if (z.getWidth() * z.getHeight() > w * h) { w = z.getWidth(); h = z.getHeight(); }
                }
            }
            return w > 0 ? hal.mode(node, w, h) : null;
        }
        boolean closed() { return closed || lost; }
        /** camera1: the stream for w x h frames into sink instead of capture requests; the mode, or null. */
        int[] stream(int w, int h, Sink s) {
            check();
            int[] m = hal.mode(node, w, h);
            if (streaming && !java.util.Arrays.equals(m, streamMode)) { nStop(pw); streaming = false; }
            synchronized (this) { sink = s; }
            if (!streaming) {
                streaming = nStart(pw, node.id, m[0], m[1], m[2], m[3], m[4], m[5], this);
                streamMode = m;
                D.log("app: camera " + id + " stream " + m[0] + "x" + m[1] + "@" + m[2] + "/" + m[3] + " (camera1)" + (streaming ? "" : " FAILED"));
            }
            return streaming ? m : null;
        }
        void sink(Sink s) {
            synchronized (this) { sink = s; }
            if (s == null && streaming && !closed) { nStop(pw); streaming = false; }
        }
        void startStream() {
            if (streaming) return;
            int[] m = pickMode();
            if (m == null) return;
            streamMode = m;
            streaming = nStart(pw, node.id, m[0], m[1], m[2], m[3], m[4], m[5], this);
            D.log("app: camera " + id + " stream " + m[0] + "x" + m[1] + "@" + m[2] + "/" + m[3] + (streaming ? "" : " FAILED"));
        }

        void post(Callback c) {
            if (cbx.isShutdown()) return;
            cbx.execute(() -> { try { c.run(); } catch (RemoteException | RuntimeException e) { D.log("app: camera callback: " + e); } });
        }
        /** camera1 (ahl.Camera1): what else takes the frames, on the stream's thread. */
        interface Sink { void frame(long pw, long ts); }
        interface Callback { void run() throws RemoteException; }
        static CaptureResultExtras extras(Object[] q, long fn, long lastCompleted) {
            return new CaptureResultExtras(((Req) q[0]).id, (Integer) q[2], 0, 0, fn, 1, -1, null, lastCompleted, -1, -1, false, 0);
        }
        void idleIfDone() {   // holds this
            if (busy && queue.isEmpty() && repeating == null) { busy = false; post(cb::onDeviceIdle); notifyAll(); }
        }

        /** PipeWire stream thread, one camera frame (readable by nDeliver during this call): the next request as
         *  Camera3Device's RequestThread takes it (single requests before the repeating one), its buffers, its result. */
        void onFrame(long ts) {
            Object[] q;
            long fn;
            Sink k;
            synchronized (this) {
                if (closed) return;
                k = sink;
                q = queue.poll();
                if (q == null && repeating != null) {
                    Req r = repeating; int i = r.next; r.next = (r.next + 1) % r.list.length;
                    q = new Object[] {r, r.list[i], i};
                }
                if (q == null) idleIfDone();
                fn = q != null ? nextFrame++ : 0;
                if (q != null && q[0] == repeating) repeatingLast = fn;
                frames++;
            }
            if (k != null) k.frame(pw, ts);
            if (q == null) return;
            final Object[] fq = q; final long ffn = fn;
            post(() -> cb.onCaptureStarted(extras(fq, ffn, ffn - 1), ts));
            CaptureRequest cr = (CaptureRequest) q[1];
            Byte jq = cr.get(CaptureRequest.JPEG_QUALITY);
            Integer jo = cr.get(CaptureRequest.JPEG_ORIENTATION);
            for (Surface target : cr.getTargets()) {
                int sid;
                Surface s;
                synchronized (this) { sid = streamOf(target); s = sid < 0 ? null : own(sid, target); }
                if (s == null) continue;
                Size z;
                try { z = android.hardware.camera2.utils.SurfaceUtils.getSurfaceSize(s); }
                catch (IllegalArgumentException e) { z = null; }   // abandoned by its consumer: the buffer is lost, as on a device
                if (z == null) {
                    final int fsid = sid;
                    post(() -> cb.onDeviceError(ICameraDeviceCallbacks.ERROR_CAMERA_BUFFER, new CaptureResultExtras(((Req) fq[0]).id, (Integer) fq[2], 0, 0, ffn, 1, fsid, null, ffn - 1, -1, -1, false, 0)));
                    continue;
                }
                // Camera3Device::getJpegBufferSize: scaled by the resolution between 256 KiB and JPEG_MAX_SIZE
                float scale = (float) z.getWidth() * z.getHeight() / ((float) hal.max.w * hal.max.h);
                int jpegSize = Math.max(MIN_JPEG_BUF_SIZE, (int) (scale * (MAX_JPEG_BUF_SIZE - MIN_JPEG_BUF_SIZE) + MIN_JPEG_BUF_SIZE));
                int t = transform(sid);
                boolean ok = nIsEglWindow(s) ? gl.draw(pw, s, ts, t == FLIP_V ? 180 : 0, t != 0) : nDeliver(pw, s, jq != null ? jq & 0xff : 90, jo != null ? jo : 0, jpegSize, t, ts) == 0;
                if (!ok) {
                    final int fsid = sid;
                    post(() -> cb.onDeviceError(ICameraDeviceCallbacks.ERROR_CAMERA_BUFFER, new CaptureResultExtras(((Req) fq[0]).id, (Integer) fq[2], 0, 0, ffn, 1, fsid, null, ffn - 1, -1, -1, false, 0)));
                }
            }
            CameraMetadataNative res = result(cr, ts);
            post(() -> cb.onResultReceived(android.hardware.camera2.CameraMetadataInfo.metadata(res), extras(fq, ffn, ffn), new PhysicalCaptureResultInfo[0]));
            synchronized (this) { idleIfDone(); }
        }

        /** ExternalCameraDeviceSession::fillCaptureResult: the request's settings plus the 3A state of a USB camera
         *  (AF locked after a trigger until a cancel, AE/AWB converged). */
        CameraMetadataNative result(CaptureRequest cr, long ts) {
            CameraMetadataNative m = cr.getNativeCopy();
            Integer trig = cr.get(CaptureRequest.CONTROL_AF_TRIGGER);
            if (trig != null && trig == CameraMetadata.CONTROL_AF_TRIGGER_START) afLocked = true;
            else if (trig != null && trig == CameraMetadata.CONTROL_AF_TRIGGER_CANCEL) afLocked = false;
            m.set(CaptureResult.CONTROL_AF_STATE, afLocked ? CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED : CameraMetadata.CONTROL_AF_STATE_INACTIVE);
            m.set(CaptureResult.CONTROL_AE_STATE, CameraMetadata.CONTROL_AE_STATE_CONVERGED);
            m.set(CaptureResult.CONTROL_AWB_STATE, CameraMetadata.CONTROL_AWB_STATE_CONVERGED);
            m.set(CaptureResult.FLASH_STATE, CameraMetadata.FLASH_STATE_UNAVAILABLE);
            m.set(CaptureResult.REQUEST_PIPELINE_DEPTH, (byte) 4);
            m.set(CaptureResult.STATISTICS_SCENE_FLICKER, CameraMetadata.STATISTICS_SCENE_FLICKER_NONE);
            m.set(CaptureResult.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_OFF);
            if (m.get(CaptureResult.SCALER_CROP_REGION) == null) m.set(CaptureResult.SCALER_CROP_REGION, new Rect(0, 0, hal.max.w, hal.max.h));
            m.set(CaptureResult.SENSOR_TIMESTAMP, ts);
            return m;
        }
    }

    /** Preview into a Surface with a native EGL window (SurfaceView: a wl_subsurface with a Mesa EGL window): the frame
     *  as a GLES texture drawn over the whole window, on the stream thread (as a HAL's GPU path into the consumer). */
    static final class Gl {
        android.opengl.EGLDisplay dpy; android.opengl.EGLContext ctx; android.opengl.EGLConfig cfg;
        int prog, tex; java.nio.ByteBuffer px; java.nio.FloatBuffer quad;
        final Map<Surface, android.opengl.EGLSurface> wins = new HashMap<>();
        int frames;

        void init() {
            dpy = android.opengl.EGL14.eglGetDisplay(android.opengl.EGL14.EGL_DEFAULT_DISPLAY);
            int[] v = new int[2];
            android.opengl.EGL14.eglInitialize(dpy, v, 0, v, 1);
            android.opengl.EGLConfig[] c = new android.opengl.EGLConfig[1]; int[] n = new int[1];
            android.opengl.EGL14.eglChooseConfig(dpy, new int[] {android.opengl.EGL14.EGL_RENDERABLE_TYPE, android.opengl.EGL14.EGL_OPENGL_ES2_BIT,
                    android.opengl.EGL14.EGL_RED_SIZE, 8, android.opengl.EGL14.EGL_GREEN_SIZE, 8, android.opengl.EGL14.EGL_BLUE_SIZE, 8,
                    android.opengl.EGL14.EGL_SURFACE_TYPE, android.opengl.EGL14.EGL_WINDOW_BIT, android.opengl.EGL14.EGL_NONE}, 0, c, 0, 1, n, 0);
            cfg = c[0];
            ctx = android.opengl.EGL14.eglCreateContext(dpy, cfg, android.opengl.EGL14.EGL_NO_CONTEXT, new int[] {android.opengl.EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, android.opengl.EGL14.EGL_NONE}, 0);
            quad = java.nio.ByteBuffer.allocateDirect(32).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
            quad.put(new float[] {-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
        }
        int shader(int type, String src) {
            int sh = android.opengl.GLES20.glCreateShader(type);
            android.opengl.GLES20.glShaderSource(sh, src);
            android.opengl.GLES20.glCompileShader(sh);
            return sh;
        }
        /** rotation (clockwise, degrees) and mirroring of camera1's display orientation */
        synchronized boolean draw(long pw, Surface s, long ts, int rotation, boolean mirror) {
            if (dpy == null) init();
            if (cfg == null || ctx == android.opengl.EGL14.EGL_NO_CONTEXT) return false;
            android.opengl.EGLSurface es = wins.get(s);
            if (es == null) {
                es = android.opengl.EGL14.eglCreateWindowSurface(dpy, cfg, s, new int[] {android.opengl.EGL14.EGL_NONE}, 0);
                if (es == null || es == android.opengl.EGL14.EGL_NO_SURFACE) return false;
                wins.put(s, es);
            }
            if (!android.opengl.EGL14.eglMakeCurrent(dpy, es, es, ctx)) return false;
            if (prog == 0) {
                android.opengl.EGL14.eglSwapInterval(dpy, 0);   // the camera's rate, not the display's
                prog = android.opengl.GLES20.glCreateProgram();
                android.opengl.GLES20.glAttachShader(prog, shader(android.opengl.GLES20.GL_VERTEX_SHADER,
                        "attribute vec2 p; uniform vec4 m; varying vec2 t; void main() { t = vec2(0.5 + 0.5 * dot(m.xy, p), 0.5 - 0.5 * dot(m.zw, p)); gl_Position = vec4(p, 0.0, 1.0); }"));
                android.opengl.GLES20.glAttachShader(prog, shader(android.opengl.GLES20.GL_FRAGMENT_SHADER,
                        "precision mediump float; varying vec2 t; uniform sampler2D s; void main() { gl_FragColor = texture2D(s, t); }"));
                android.opengl.GLES20.glLinkProgram(prog);
                int[] t = new int[1];
                android.opengl.GLES20.glGenTextures(1, t, 0);
                tex = t[0];
                android.opengl.GLES20.glBindTexture(android.opengl.GLES20.GL_TEXTURE_2D, tex);
                android.opengl.GLES20.glTexParameteri(android.opengl.GLES20.GL_TEXTURE_2D, android.opengl.GLES20.GL_TEXTURE_MIN_FILTER, android.opengl.GLES20.GL_LINEAR);
                android.opengl.GLES20.glTexParameteri(android.opengl.GLES20.GL_TEXTURE_2D, android.opengl.GLES20.GL_TEXTURE_MAG_FILTER, android.opengl.GLES20.GL_LINEAR);
                android.opengl.GLES20.glTexParameteri(android.opengl.GLES20.GL_TEXTURE_2D, android.opengl.GLES20.GL_TEXTURE_WRAP_S, android.opengl.GLES20.GL_CLAMP_TO_EDGE);
                android.opengl.GLES20.glTexParameteri(android.opengl.GLES20.GL_TEXTURE_2D, android.opengl.GLES20.GL_TEXTURE_WRAP_T, android.opengl.GLES20.GL_CLAMP_TO_EDGE);
            }
            int[] w = new int[1], h = new int[1];
            android.opengl.EGL14.eglQuerySurface(dpy, es, android.opengl.EGL14.EGL_WIDTH, w, 0);
            android.opengl.EGL14.eglQuerySurface(dpy, es, android.opengl.EGL14.EGL_HEIGHT, h, 0);
            if (w[0] <= 0 || h[0] <= 0) return false;
            if (px == null || px.capacity() < w[0] * h[0] * 4) px = java.nio.ByteBuffer.allocateDirect(w[0] * h[0] * 4);
            if (nFrameRgba(pw, px, w[0], h[0]) != 0) return false;
            px.position(0);
            android.opengl.GLES20.glViewport(0, 0, w[0], h[0]);
            android.opengl.GLES20.glUseProgram(prog);
            android.opengl.GLES20.glBindTexture(android.opengl.GLES20.GL_TEXTURE_2D, tex);
            android.opengl.GLES20.glTexImage2D(android.opengl.GLES20.GL_TEXTURE_2D, 0, android.opengl.GLES20.GL_RGBA, w[0], h[0], 0,
                    android.opengl.GLES20.GL_RGBA, android.opengl.GLES20.GL_UNSIGNED_BYTE, px);
            // where a window point (x right, y up) is in the picture: the rotation back, then the mirroring
            float c = rotation == 0 ? 1 : rotation == 180 ? -1 : 0, n = rotation == 90 ? 1 : rotation == 270 ? -1 : 0, f = mirror ? -1 : 1;
            android.opengl.GLES20.glUniform4f(android.opengl.GLES20.glGetUniformLocation(prog, "m"), c * f, -n * f, n, c);
            int loc = android.opengl.GLES20.glGetAttribLocation(prog, "p");
            android.opengl.GLES20.glEnableVertexAttribArray(loc);
            android.opengl.GLES20.glVertexAttribPointer(loc, 2, android.opengl.GLES20.GL_FLOAT, false, 0, quad);
            android.opengl.GLES20.glDrawArrays(android.opengl.GLES20.GL_TRIANGLE_STRIP, 0, 4);
            boolean ok = android.opengl.EGL14.eglSwapBuffers(dpy, es);
            // not current on the stream's thread between frames: release() may destroy the surface for good, another camera draws there next
            android.opengl.EGL14.eglMakeCurrent(dpy, android.opengl.EGL14.EGL_NO_SURFACE, android.opengl.EGL14.EGL_NO_SURFACE, android.opengl.EGL14.EGL_NO_CONTEXT);
            if (frames++ == 0) D.log("app: camera preview into a SurfaceView by GL: " + w[0] + "x" + h[0] + " swap " + ok);
            return ok;
        }
        /** No more frames to s: other producers may use it. */
        synchronized void drop(Surface s) {
            android.opengl.EGLSurface es = wins.remove(s);
            if (es != null) android.opengl.EGL14.eglDestroySurface(dpy, es);
        }
        synchronized void release() {
            if (dpy == null) return;
            android.opengl.EGL14.eglMakeCurrent(dpy, android.opengl.EGL14.EGL_NO_SURFACE, android.opengl.EGL14.EGL_NO_SURFACE, android.opengl.EGL14.EGL_NO_CONTEXT);
            for (android.opengl.EGLSurface es : wins.values()) android.opengl.EGL14.eglDestroySurface(dpy, es);
            wins.clear();
            android.opengl.EGL14.eglDestroyContext(dpy, ctx);
        }
    }
}
