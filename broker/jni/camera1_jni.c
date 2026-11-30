/*
 * Natives of the unchanged android.hardware.Camera, CamcorderProfile and CameraProfile (in libwegc_app: app processes have them from the start, nothing else
 * is loaded for them): the camera's go to probe.Camera1.call(camera, name, int a, int b, Object o, Object p), the profiles'
 * to probe.Profiles.call(name, camera, quality).
 */
#include <jni.h>
#include <stddef.h>

static jclass c1;
static jmethodID c1_call;
static jobject call(JNIEnv *e, jobject t, const char *op, jint a, jint b, jobject o, jobject p) {
    return (*e)->CallStaticObjectMethod(e, c1, c1_call, t, (*e)->NewStringUTF(e, op), a, b, o, p);
}
static jint int_(JNIEnv *e, jobject r) {
    if ((*e)->ExceptionCheck(e) || !r) return 0;
    return (*e)->CallIntMethod(e, r, (*e)->GetMethodID(e, (*e)->FindClass(e, "java/lang/Integer"), "intValue", "()I"));
}
static jboolean bool_(JNIEnv *e, jobject r) {
    if ((*e)->ExceptionCheck(e) || !r) return JNI_FALSE;
    return (*e)->CallBooleanMethod(e, r, (*e)->GetMethodID(e, (*e)->FindClass(e, "java/lang/Boolean"), "booleanValue", "()Z"));
}
#define C_V(n) static void n(JNIEnv *e, jobject t) { call(e, t, #n, 0, 0, NULL, NULL); }
#define C_VI(n) static void n(JNIEnv *e, jobject t, jint a) { call(e, t, #n, a, 0, NULL, NULL); }
#define C_VO(n) static void n(JNIEnv *e, jobject t, jobject o) { call(e, t, #n, 0, 0, o, NULL); }
C_V(native_release) C_VO(setPreviewSurface) C_VO(setPreviewTexture) C_VO(setPreviewCallbackSurface) C_V(startPreview) C_V(_stopPreview)
C_V(native_autoFocus) C_V(native_cancelAutoFocus) C_VI(native_takePicture) C_VO(native_setParameters) C_V(reconnect) C_V(lock) C_V(unlock)
C_VI(startSmoothZoom) C_V(stopSmoothZoom) C_VI(setDisplayOrientation) C_VI(_startFaceDetection) C_V(_stopFaceDetection)
C_VI(enableFocusMoveCallback) C_VI(setAudioRestriction)
static jint _getNumberOfCameras(JNIEnv *e, jclass c, jobject parcel, jint policy) { (void)c; (void)parcel; (void)policy; return int_(e, call(e, NULL, "_getNumberOfCameras", 0, 0, NULL, NULL)); }
static void _getCameraInfo(JNIEnv *e, jclass c, jint id, jobject compat, jobject parcel, jint policy, jobject info) {
    (void)c; (void)compat; (void)parcel; (void)policy; call(e, NULL, "_getCameraInfo", id, 0, info, NULL);
}
static jint native_setup(JNIEnv *e, jobject t, jobject weak, jint id, jobject compat, jboolean slow, jobject parcel, jint policy) {
    (void)compat; (void)slow; (void)parcel; (void)policy; return int_(e, call(e, t, "native_setup", id, 0, weak, NULL));
}
static jboolean previewEnabled(JNIEnv *e, jobject t) { return bool_(e, call(e, t, "previewEnabled", 0, 0, NULL, NULL)); }
static void setHasPreviewCallback(JNIEnv *e, jobject t, jboolean on, jboolean manual) { call(e, t, "setHasPreviewCallback", on, manual, NULL, NULL); }
static void _addCallbackBuffer(JNIEnv *e, jobject t, jbyteArray b, jint msg) { call(e, t, "_addCallbackBuffer", 0, msg, b, NULL); }
static jstring native_getParameters(JNIEnv *e, jobject t) { return call(e, t, "native_getParameters", 0, 0, NULL, NULL); }
static jboolean _enableShutterSound(JNIEnv *e, jobject t, jboolean on) { return bool_(e, call(e, t, "_enableShutterSound", on, 0, NULL, NULL)); }
static jint getAudioRestriction(JNIEnv *e, jobject t) { return int_(e, call(e, t, "getAudioRestriction", 0, 0, NULL, NULL)); }

#define M(n, s) {#n, s, (void *)n}
static const JNINativeMethod methods[] = {
    M(_getNumberOfCameras, "(Landroid/os/Parcel;I)I"),
    M(_getCameraInfo, "(ILandroid/content/res/CameraCompatibilityInfo;Landroid/os/Parcel;ILandroid/hardware/Camera$CameraInfo;)V"),
    M(native_setup, "(Ljava/lang/Object;ILandroid/content/res/CameraCompatibilityInfo;ZLandroid/os/Parcel;I)I"),
    M(native_release, "()V"), M(setPreviewSurface, "(Landroid/view/Surface;)V"), M(setPreviewTexture, "(Landroid/graphics/SurfaceTexture;)V"),
    M(setPreviewCallbackSurface, "(Landroid/view/Surface;)V"), M(startPreview, "()V"), M(_stopPreview, "()V"), M(previewEnabled, "()Z"),
    M(setHasPreviewCallback, "(ZZ)V"), M(_addCallbackBuffer, "([BI)V"), M(native_autoFocus, "()V"), M(native_cancelAutoFocus, "()V"),
    M(native_takePicture, "(I)V"), M(native_setParameters, "(Ljava/lang/String;)V"), M(native_getParameters, "()Ljava/lang/String;"),
    M(reconnect, "()V"), M(lock, "()V"), M(unlock, "()V"), M(startSmoothZoom, "(I)V"), M(stopSmoothZoom, "()V"),
    M(setDisplayOrientation, "(I)V"), M(_enableShutterSound, "(Z)Z"), M(_startFaceDetection, "(I)V"), M(_stopFaceDetection, "()V"),
    M(enableFocusMoveCallback, "(I)V"), M(setAudioRestriction, "(I)V"), M(getAudioRestriction, "()I"),
};
static jclass pr;
static jmethodID pr_call;
static jobject profile(JNIEnv *e, const char *op, jint camera, jint quality) { return (*e)->CallStaticObjectMethod(e, pr, pr_call, (*e)->NewStringUTF(e, op), camera, quality); }
static void p_init(JNIEnv *e, jclass c) { (void)e; (void)c; }
static jobject p_get(JNIEnv *e, jclass c, jint id, jint q) { (void)c; return profile(e, "get", id, q); }
static jobject p_all(JNIEnv *e, jclass c, jint id, jint q, jboolean adv) { (void)c; (void)adv; return profile(e, "all", id, q); }
static jboolean p_has(JNIEnv *e, jclass c, jint id, jint q) { (void)c; return bool_(e, profile(e, "has", id, q)); }
static jint p_levels(JNIEnv *e, jclass c, jint id) { (void)c; return int_(e, profile(e, "quality_levels", id, 0)); }
static jint p_level(JNIEnv *e, jclass c, jint id, jint i) { (void)c; return int_(e, profile(e, "quality_level", id, i)); }
static const JNINativeMethod profiles[] = {
    {"native_init", "()V", (void *)p_init}, {"native_get_camcorder_profile", "(II)Landroid/media/CamcorderProfile;", (void *)p_get},
    {"native_get_camcorder_profiles", "(IIZ)Landroid/media/EncoderProfiles;", (void *)p_all}, {"native_has_camcorder_profile", "(II)Z", (void *)p_has},
};
static const JNINativeMethod image_profiles[] = {
    {"native_init", "()V", (void *)p_init}, {"native_get_num_image_encoding_quality_levels", "(I)I", (void *)p_levels},
    {"native_get_image_encoding_quality_level", "(II)I", (void *)p_level},
};
JNIEXPORT void JNICALL Java_probe_Camera1_install(JNIEnv *e, jclass k) {
    c1 = (*e)->NewGlobalRef(e, k);
    c1_call = (*e)->GetStaticMethodID(e, k, "call", "(Ljava/lang/Object;Ljava/lang/String;IILjava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
    if (c1_call) (*e)->RegisterNatives(e, (*e)->FindClass(e, "android/hardware/Camera"), methods, sizeof methods / sizeof *methods);
    pr = (*e)->NewGlobalRef(e, (*e)->FindClass(e, "probe/Profiles"));
    pr_call = (*e)->GetStaticMethodID(e, pr, "call", "(Ljava/lang/String;II)Ljava/lang/Object;");
    (*e)->RegisterNatives(e, (*e)->FindClass(e, "android/media/CamcorderProfile"), profiles, sizeof profiles / sizeof *profiles);
    (*e)->RegisterNatives(e, (*e)->FindClass(e, "android/media/CameraProfile"), image_profiles, sizeof image_profiles / sizeof *image_profiles);
}
