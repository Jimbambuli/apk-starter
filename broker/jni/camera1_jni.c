/*
 * Natives of the unchanged android.hardware.Camera (in libwegc_app: app processes have them from the start, nothing else
 * is loaded for them): every one goes to probe.Camera1.call(camera, name, int a, int b, Object o, Object p).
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
JNIEXPORT void JNICALL Java_probe_Camera1_install(JNIEnv *e, jclass k) {
    c1 = (*e)->NewGlobalRef(e, k);
    c1_call = (*e)->GetStaticMethodID(e, k, "call", "(Ljava/lang/Object;Ljava/lang/String;IILjava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
    if (c1_call) (*e)->RegisterNatives(e, (*e)->FindClass(e, "android/hardware/Camera"), methods, sizeof methods / sizeof *methods);
}
