// The sound of a MediaRecorder: android.media.AudioRecord of this process
#define LOG_TAG "wegc-media"
#include <log/log.h>
#include <media/AudioRecord.h>
#include <media/stagefright/foundation/ADebug.h>
#include <mediautils/ServiceUtilities.h>
#include <utils/Thread.h>

JNIEnv* wegcJniEnv();   // Jni.cpp

namespace android {

namespace {

constexpr jint kPcm16 = 2;   // AudioFormat.ENCODING_PCM_16BIT

jclass recordClass(JNIEnv* env) {
    static const jclass c = static_cast<jclass>(env->NewGlobalRef(env->FindClass("android/media/AudioRecord")));
    return c;
}
bool failed(JNIEnv* env) {
    if (!env->ExceptionCheck()) return false;
    env->ExceptionDescribe();
    env->ExceptionClear();
    return true;
}

}  // namespace

status_t AudioRecord::getMinFrameCount(size_t* frames, uint32_t rate, audio_format_t, audio_channel_mask_t mask) {
    JNIEnv* env = wegcJniEnv();
    const jint size = env->CallStaticIntMethod(recordClass(env), env->GetStaticMethodID(recordClass(env), "getMinBufferSize", "(III)I"), rate, mask, kPcm16);
    if (failed(env) || size <= 0) return BAD_VALUE;
    *frames = size / 2 / audio_channel_count_from_in_mask(mask);
    return OK;
}

AudioRecord::AudioRecord(audio_source_t source, uint32_t rate, audio_format_t, audio_channel_mask_t mask, const content::AttributionSourceState&,
                         size_t frames, const wp<IAudioRecordCallback>& callback, uint32_t notificationFrames, audio_session_t, transfer_type,
                         audio_input_flags_t, const audio_attributes_t* attributes, audio_port_handle_t device,
                         audio_microphone_direction_t direction, float zoom)
      : mChannels(audio_channel_count_from_in_mask(mask)), mNotificationFrames(notificationFrames), mCallback(callback) {
    JNIEnv* env = wegcJniEnv();
    jobject r = env->NewObject(recordClass(env), env->GetMethodID(recordClass(env), "<init>", "(IIIII)V"),
                               static_cast<jint>(attributes ? attributes->source : source), rate, mask, kPcm16, static_cast<jint>(frames * frameSize()));
    if (failed(env) || r == nullptr) return;
    mRecord = env->NewGlobalRef(r);
    env->DeleteLocalRef(r);
    if (intMethod("getState", "()I") != 1 /* STATE_INITIALIZED */) return;
    jclass ts = env->FindClass("android/media/AudioTimestamp");
    jobject t = env->NewObject(ts, env->GetMethodID(ts, "<init>", "()V"));
    mTimestamp = env->NewGlobalRef(t);
    env->DeleteLocalRef(t);
    env->DeleteLocalRef(ts);
    if (device != AUDIO_PORT_HANDLE_NONE) setInputDevice(device);
    if (direction != MIC_DIRECTION_UNSPECIFIED) setPreferredMicrophoneDirection(direction);
    if (zoom != MIC_FIELD_DIMENSION_DEFAULT) setPreferredMicrophoneFieldDimension(zoom);
    mStatus = OK;
}

AudioRecord::~AudioRecord() {
    stop();
    if (mThread.joinable()) {
        if (mThread.get_id() == std::this_thread::get_id()) mThread.detach(); else mThread.join();
    }
    JNIEnv* env = wegcJniEnv();
    if (mRecord != nullptr) {
        env->CallVoidMethod(mRecord, env->GetMethodID(recordClass(env), "release", "()V"));
        failed(env);
        env->DeleteGlobalRef(mRecord);
    }
    if (mTimestamp != nullptr) env->DeleteGlobalRef(mTimestamp);
}

jint AudioRecord::intMethod(const char* name, const char* signature, ...) {
    JNIEnv* env = wegcJniEnv();
    va_list args;
    va_start(args, signature);
    const jint r = env->CallIntMethodV(mRecord, env->GetMethodID(recordClass(env), name, signature), args);
    va_end(args);
    return failed(env) ? -1 : r;
}

status_t AudioRecord::start() {
    JNIEnv* env = wegcJniEnv();
    if (mThread.joinable()) mThread.join();
    env->CallVoidMethod(mRecord, env->GetMethodID(recordClass(env), "startRecording", "()V"));
    if (failed(env) || intMethod("getRecordingState", "()I") != 3 /* RECORDSTATE_RECORDING */) return INVALID_OPERATION;
    mRunning = true;
    mThread = std::thread([this] { run(); });
    return OK;
}

void AudioRecord::stop() {
    if (!mRunning.exchange(false)) return;
    JNIEnv* env = wegcJniEnv();
    env->CallVoidMethod(mRecord, env->GetMethodID(recordClass(env), "stop", "()V"));
    failed(env);
}

void AudioRecord::run() {
    JNIEnv* env = wegcJniEnv();
    const jint size = mNotificationFrames * frameSize();
    jbyteArray array = env->NewByteArray(size);
    const jmethodID read = env->GetMethodID(recordClass(env), "read", "([BII)I");
    std::vector<uint8_t> data(size);
    while (mRunning) {
        const jint n = env->CallIntMethod(mRecord, read, array, 0, size);
        if (failed(env) || n <= 0) break;
        env->GetByteArrayRegion(array, 0, n, reinterpret_cast<jbyte*>(data.data()));
        const sp<IAudioRecordCallback> callback = mCallback.promote();
        if (callback == nullptr || !mRunning) break;
        callback->onMoreData(Buffer(data.data(), n));
    }
    env->DeleteLocalRef(array);
}

status_t AudioRecord::getTimestamp(ExtendedTimestamp* timestamp) {
    JNIEnv* env = wegcJniEnv();
    const jint r = intMethod("getTimestamp", "(Landroid/media/AudioTimestamp;I)I", mTimestamp, 0 /* TIMEBASE_MONOTONIC */);
    if (r != 0) return INVALID_OPERATION;
    jclass c = env->GetObjectClass(mTimestamp);
    timestamp->clear();
    timestamp->mPosition[ExtendedTimestamp::LOCATION_SERVER] = env->GetLongField(mTimestamp, env->GetFieldID(c, "framePosition", "J"));
    timestamp->mTimeNs[ExtendedTimestamp::LOCATION_SERVER] = env->GetLongField(mTimestamp, env->GetFieldID(c, "nanoTime", "J"));
    env->DeleteLocalRef(c);
    return OK;
}

status_t AudioRecord::setInputDevice(audio_port_handle_t device) {
    JNIEnv* env = wegcJniEnv();
    const jboolean ok = env->CallBooleanMethod(mRecord, env->GetMethodID(recordClass(env), "native_setInputDevice", "(I)Z"), device);
    return !failed(env) && ok ? OK : INVALID_OPERATION;
}
DeviceIdVector AudioRecord::getRoutedDeviceIds() {
    JNIEnv* env = wegcJniEnv();
    DeviceIdVector out;
    auto ids = static_cast<jintArray>(env->CallObjectMethod(mRecord, env->GetMethodID(recordClass(env), "native_getRoutedDeviceIds", "()[I")));
    if (failed(env) || ids == nullptr) return out;
    std::vector<jint> v(env->GetArrayLength(ids));
    env->GetIntArrayRegion(ids, 0, v.size(), v.data());
    env->DeleteLocalRef(ids);
    out.insert(out.begin(), v.begin(), v.end());
    return out;
}
status_t AudioRecord::setPreferredMicrophoneDirection(audio_microphone_direction_t direction) {
    return intMethod("native_set_preferred_microphone_direction", "(I)I", direction);
}
status_t AudioRecord::setPreferredMicrophoneFieldDimension(float zoom) {
    return intMethod("native_set_preferred_microphone_field_dimension", "(F)I", zoom);
}
audio_port_handle_t AudioRecord::getPortId() { return intMethod("native_getPortId", "()I"); }

// of the list above, which is empty
jint convertMicrophoneInfoFromNative(JNIEnv*, jobject*, const media::MicrophoneInfoFw*) { return INVALID_OPERATION; }

// what MediaRecorderClient asks before a recording starts; the sound server's socket asks the broker too
static bool granted(const char* permission) {
    JNIEnv* env = wegcJniEnv();
    jclass c = env->FindClass("android/app/ActivityThread");
    jobject app = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "currentApplication", "()Landroid/app/Application;"));
    env->DeleteLocalRef(c);
    if (failed(env) || app == nullptr) return false;
    c = env->GetObjectClass(app);
    jstring name = env->NewStringUTF(permission);
    const jint r = env->CallIntMethod(app, env->GetMethodID(c, "checkSelfPermission", "(Ljava/lang/String;)I"), name);
    env->DeleteLocalRef(name);
    env->DeleteLocalRef(c);
    env->DeleteLocalRef(app);
    return !failed(env) && r == 0;
}
bool recordingAllowed(const content::AttributionSourceState&, audio_source_t) { return granted("android.permission.RECORD_AUDIO"); }
bool captureAudioOutputAllowed(const content::AttributionSourceState&) { return granted("android.permission.CAPTURE_AUDIO_OUTPUT"); }
bool captureTunerAudioInputAllowed(const content::AttributionSourceState&) { return granted("android.permission.CAPTURE_TUNER_AUDIO_INPUT"); }
bool modifyAudioRoutingAllowed(const content::AttributionSourceState&) { return granted("android.permission.MODIFY_AUDIO_ROUTING"); }

}  // namespace android
