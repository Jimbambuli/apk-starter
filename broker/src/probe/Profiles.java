package probe;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.CamcorderProfile;
import android.media.EncoderProfiles;
import android.media.MediaCodecInfo;
import android.media.MediaRecorder;
import android.util.Size;
import java.lang.reflect.Constructor;

/**
 * MediaProfiles (natives of android.media.CamcorderProfile and CameraProfile, jni/camera1_jni.c), where a device has
 * media_profiles.xml: the standard qualities whose size the camera has, H.264 and AAC in MPEG-4 at the bit rates of AOSP's
 * reference devices; LOW and HIGH the smallest and largest of them. Image qualities: MediaProfiles' defaults.
 */
final class Profiles {
    static final int[][] STD = {   // quality, width, height, bit rate
        {CamcorderProfile.QUALITY_QCIF, 176, 144, 192000}, {CamcorderProfile.QUALITY_QVGA, 320, 240, 512000}, {CamcorderProfile.QUALITY_CIF, 352, 288, 1200000},
        {CamcorderProfile.QUALITY_VGA, 640, 480, 2000000}, {CamcorderProfile.QUALITY_480P, 720, 480, 2000000}, {CamcorderProfile.QUALITY_480P, 640, 480, 2000000},
        {CamcorderProfile.QUALITY_720P, 1280, 720, 10000000}, {CamcorderProfile.QUALITY_1080P, 1920, 1080, 17000000}, {CamcorderProfile.QUALITY_QHD, 2560, 1440, 24000000},
        {CamcorderProfile.QUALITY_2160P, 3840, 2160, 48000000}};

    /** The camera: camera1's index, or a camera2 id as a number. */
    static Size[] sizes(int camera) {
        try {
            CameraManager cm = android.app.ActivityThread.currentApplication().getSystemService(CameraManager.class);
            String[] ids = cm.getCameraIdList();
            for (int i = 0; i < ids.length; i++) if (i == camera || ids[i].equals(String.valueOf(camera)))
                return cm.getCameraCharacteristics(ids[i]).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(MediaRecorder.class);
        } catch (android.hardware.camera2.CameraAccessException | IllegalArgumentException e) { /* none */ }
        return new Size[0];
    }
    static int[] find(int camera, int quality) {
        if (quality >= CamcorderProfile.QUALITY_TIME_LAPSE_LOW && quality < CamcorderProfile.QUALITY_TIME_LAPSE_LOW + 1000) quality -= CamcorderProfile.QUALITY_TIME_LAPSE_LOW;   // the same, without sound
        java.util.List<Size> have = java.util.Arrays.asList(sizes(camera));
        int[] low = null, high = null;
        for (int[] p : STD) {
            if (!have.contains(new Size(p[1], p[2]))) continue;
            if (p[0] == quality) return p;
            if (low == null) low = p;
            high = p;
        }
        return quality == CamcorderProfile.QUALITY_LOW ? low : quality == CamcorderProfile.QUALITY_HIGH ? high : null;
    }
    static Object call(String op, int camera, int quality) throws ReflectiveOperationException {
        if (op.equals("quality_levels")) return 3;
        if (op.equals("quality_level")) return new int[] {70, 80, 90}[quality];
        int[] p = find(camera, quality);
        if (op.equals("has")) return p != null;
        if (p == null) throw new RuntimeException("Error retrieving camcorder profile params");
        if (op.equals("get")) {
            Constructor<CamcorderProfile> k = CamcorderProfile.class.getDeclaredConstructor(int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class);
            k.setAccessible(true);
            return k.newInstance(30, quality, MediaRecorder.OutputFormat.MPEG_4, MediaRecorder.VideoEncoder.H264, p[3], 30, p[1], p[2], MediaRecorder.AudioEncoder.AAC, 96000, 48000, 1);
        }
        Constructor<EncoderProfiles.VideoProfile> v = EncoderProfiles.VideoProfile.class.getDeclaredConstructor(int.class, int.class, int.class, int.class, int.class, int.class);
        Constructor<EncoderProfiles.AudioProfile> a = EncoderProfiles.AudioProfile.class.getDeclaredConstructor(int.class, int.class, int.class, int.class, int.class);
        Constructor<EncoderProfiles> e = EncoderProfiles.class.getDeclaredConstructor(int.class, int.class, EncoderProfiles.VideoProfile[].class, EncoderProfiles.AudioProfile[].class);
        v.setAccessible(true); a.setAccessible(true); e.setAccessible(true);
        return e.newInstance(30, MediaRecorder.OutputFormat.MPEG_4,
                new EncoderProfiles.VideoProfile[] {v.newInstance(MediaRecorder.VideoEncoder.H264, p[1], p[2], 30, p[3], MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)},
                new EncoderProfiles.AudioProfile[] {a.newInstance(MediaRecorder.AudioEncoder.AAC, 1, 48000, 96000, MediaCodecInfo.CodecProfileLevel.AACObjectLC)});
    }
}
