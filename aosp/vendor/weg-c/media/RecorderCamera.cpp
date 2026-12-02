// android.hardware.Camera for MediaRecorder.setCamera: the process's Camera (probe.Camera1) as AOSP's CameraSource takes it
#define LOG_TAG "wegc-media"
#include <android/hardware/ICamera.h>
#include <android_runtime/android_view_Surface.h>
#include <camera/Camera.h>
#include <gui/Surface.h>
#include <jni.h>
#include <log/log.h>
#include <nativehelper/JNIHelp.h>

JNIEnv* wegcJniEnv();   // Jni.cpp
struct JNICameraContext;

namespace android {

static jclass gCamera1;
static jmethodID gCall;

void wegcRecorderCamera(JNIEnv* env) {   // from JNI_OnLoad: the class loader of the library
    jclass c = env->FindClass("probe/Camera1");
    gCamera1 = static_cast<jclass>(env->NewGlobalRef(c));
    gCall = env->GetStaticMethodID(c, "call", "(Ljava/lang/Object;Ljava/lang/String;IILjava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
}

namespace {

class RecorderCamera : public hardware::BnCamera {
public:
    RecorderCamera(JNIEnv* env, jobject camera, bool own) : mCamera(env->NewGlobalRef(camera)), mOwn(own) {}
    ~RecorderCamera() override {
        disconnect();
        wegcJniEnv()->DeleteGlobalRef(mCamera);
    }

    binder::Status disconnect() override {   // a camera of its own: released
        if (!mOwn) return binder::Status::ok();
        mOwn = false;
        JNIEnv* env = wegcJniEnv();
        jclass c = env->GetObjectClass(mCamera);
        env->CallVoidMethod(mCamera, env->GetMethodID(c, "release", "()V"));
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(c);
        return binder::Status::ok();
    }
    status_t connect(const sp<hardware::ICameraClient>&) override { return OK; }
    status_t lock() override { return OK; }
    status_t unlock() override { return OK; }
    status_t setPreviewTarget(const sp<SurfaceType>& target) override {
        JNIEnv* env = wegcJniEnv();
        jobject surface = javaSurface(env, target);
        const status_t r = call(env, "setPreviewSurface", 0, 0, surface);
        env->DeleteLocalRef(surface);
        return r;
    }
    void setPreviewCallbackFlag(int) override {}
    status_t setPreviewCallbackTarget(const sp<SurfaceType>&) override { return INVALID_OPERATION; }
    status_t startPreview() override { return call(wegcJniEnv(), "startPreview", 0, 0, nullptr); }
    void stopPreview() override { call(wegcJniEnv(), "_stopPreview", 0, 0, nullptr); }
    bool previewEnabled() override { return true; }
    status_t startRecording() override { return record(mTarget); }
    void stopRecording() override { record(nullptr); }
    bool recordingEnabled() override { return mRecording; }
    void releaseRecordingFrame(const sp<IMemory>&) override {}
    void releaseRecordingFrameHandle(native_handle_t*) override {}
    void releaseRecordingFrameHandleBatch(const std::vector<native_handle_t*>&) override {}
    status_t autoFocus() override { return OK; }
    status_t cancelAutoFocus() override { return OK; }
    status_t takePicture(int) override { return INVALID_OPERATION; }
    status_t setParameters(const String8& params) override {
        JNIEnv* env = wegcJniEnv();
        jstring s = env->NewStringUTF(params.c_str());
        const status_t r = call(env, "native_setParameters", 0, 0, s);
        env->DeleteLocalRef(s);
        return r;
    }
    String8 getParameters() const override {
        JNIEnv* env = wegcJniEnv();
        jstring name = env->NewStringUTF("native_getParameters");
        auto s = static_cast<jstring>(env->CallStaticObjectMethod(gCamera1, gCall, mCamera, name, 0, 0, nullptr, nullptr));
        env->DeleteLocalRef(name);
        String8 out;
        if (env->ExceptionCheck()) env->ExceptionClear();
        else if (s != nullptr) {
            const char* p = env->GetStringUTFChars(s, nullptr);
            out = p;
            env->ReleaseStringUTFChars(s, p);
            env->DeleteLocalRef(s);
        }
        return out;
    }
    status_t sendCommand(int32_t, int32_t, int32_t) override { return OK; }
    status_t setVideoBufferMode(int32_t mode) override { return mode == VIDEO_BUFFER_MODE_BUFFER_QUEUE ? OK : INVALID_OPERATION; }
    status_t setVideoTarget(const sp<SurfaceType>& target) override {
        mTarget = target;
        return OK;
    }
    status_t setAudioRestriction(int32_t) override { return OK; }
    int32_t getGlobalAudioRestriction() override { return 0; }

private:
    const jobject mCamera;
    bool mOwn;
    sp<SurfaceType> mTarget;
    bool mRecording = false;

    static jobject javaSurface(JNIEnv* env, const sp<SurfaceType>& target) {
        if (target == nullptr) return nullptr;
#if WB_LIBCAMERASERVICE_WITH_DEPENDENCIES
        return android_view_Surface_createFromSurface(env, target);
#else
        return android_view_Surface_createFromIGraphicBufferProducer(env, target);
#endif
    }
    status_t call(JNIEnv* env, const char* op, jint a, jint b, jobject o) {
        jstring name = env->NewStringUTF(op);
        jobject r = env->CallStaticObjectMethod(gCamera1, gCall, mCamera, name, a, b, o, nullptr);
        env->DeleteLocalRef(name);
        if (r != nullptr) env->DeleteLocalRef(r);
        if (!env->ExceptionCheck()) return OK;
        env->ExceptionDescribe();
        env->ExceptionClear();
        return INVALID_OPERATION;
    }
    status_t record(const sp<SurfaceType>& target) {
        JNIEnv* env = wegcJniEnv();
        jobject surface = javaSurface(env, target);
        int w = 0, h = 0;
        if (target != nullptr) {
            const sp<Surface> s = android_view_Surface_getSurface(env, surface);
            s->query(NATIVE_WINDOW_DEFAULT_WIDTH, &w);
            s->query(NATIVE_WINDOW_DEFAULT_HEIGHT, &h);
        }
        const status_t r = call(env, "record", w, h, surface);
        if (surface != nullptr) env->DeleteLocalRef(surface);
        mRecording = r == OK && target != nullptr;
        return r;
    }
};

}  // namespace

}  // namespace android

android::sp<android::Camera> get_native_camera(JNIEnv* env, jobject camera, JNICameraContext**) {
    jmethodID of = env->GetStaticMethodID(android::gCamera1, "of", "(Ljava/lang/Object;)Lprobe/Camera1;");
    jobject c = env->CallStaticObjectMethod(android::gCamera1, of, camera);
    if (c == nullptr) {
        if (!env->ExceptionCheck()) jniThrowRuntimeException(env, "Camera is being used after Camera.release() was called");
        return nullptr;
    }
    env->DeleteLocalRef(c);
    return android::Camera::create(android::sp<android::RecorderCamera>::make(env, camera, false));
}

namespace android {
// CameraSource without a camera from the app: Camera.open(id) of the process, released with it
sp<Camera> wegcConnectCamera(int id, int, const content::res::CameraCompatibilityInfo&, bool, const content::AttributionSourceState&) {
    JNIEnv* env = wegcJniEnv();
    jclass c = env->FindClass("android/hardware/Camera");
    jobject camera = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "open", "(I)Landroid/hardware/Camera;"), id);
    env->DeleteLocalRef(c);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return nullptr;
    }
    sp<Camera> r = Camera::create(sp<RecorderCamera>::make(env, camera, true));
    env->DeleteLocalRef(camera);
    return r;
}
}  // namespace android
