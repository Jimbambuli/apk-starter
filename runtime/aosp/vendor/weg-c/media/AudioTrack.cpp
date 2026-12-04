// The sound of a ToneGenerator: android.media.AudioTrack of this process (include/media/AudioTrack.h), and what it asks
// of AudioSystem
#define LOG_TAG "wegc-media"
#include <log/log.h>
#include <media/AudioSystem.h>
#include <media/AudioTrack.h>

#include <math.h>

#include <algorithm>
#include <condition_variable>
#include <mutex>
#include <thread>
#include <vector>

JNIEnv* wegcJniEnv();   // Jni.cpp

namespace android {

namespace {

constexpr jint kPcm16 = 2;          // AudioFormat.ENCODING_PCM_16BIT
constexpr jint kModeStream = 1;     // AudioTrack.MODE_STREAM
constexpr auto kWaitPeriod = std::chrono::milliseconds(10);   // AudioTrack.cpp WAIT_PERIOD_MS: the callback had nothing

bool failed(JNIEnv* env) {
    if (!env->ExceptionCheck()) return false;
    env->ExceptionDescribe();
    env->ExceptionClear();
    return true;
}
jclass javaClass(JNIEnv* env, const char* name) {
    jclass local = env->FindClass(name);
    jclass c = static_cast<jclass>(env->NewGlobalRef(local));
    env->DeleteLocalRef(local);
    return c;
}
jclass trackClass(JNIEnv* env) {
    static const jclass c = javaClass(env, "android/media/AudioTrack");
    return c;
}

// android.media.AudioAttributes of these native attributes
jobject javaAttributes(JNIEnv* env, const audio_attributes_t& attr) {
    static const jclass c = javaClass(env, "android/media/AudioAttributes$Builder");
    jobject b = env->NewObject(c, env->GetMethodID(c, "<init>", "()V"));
    const char* const sig = "(I)Landroid/media/AudioAttributes$Builder;";
    env->DeleteLocalRef(env->CallObjectMethod(b, env->GetMethodID(c, "setUsage", sig), static_cast<jint>(attr.usage)));
    env->DeleteLocalRef(env->CallObjectMethod(b, env->GetMethodID(c, "setContentType", sig), static_cast<jint>(attr.content_type)));
    env->DeleteLocalRef(env->CallObjectMethod(b, env->GetMethodID(c, "setFlags", sig), static_cast<jint>(attr.flags)));
    jobject a = env->CallObjectMethod(b, env->GetMethodID(c, "build", "()Landroid/media/AudioAttributes;"));
    env->DeleteLocalRef(b);
    return failed(env) ? nullptr : a;
}

}  // namespace

struct AudioTrack::Stream {
    wp<IAudioTrackCallback> callback;
    size_t frames = 0;
    jobject track = nullptr;
    std::mutex mutex;
    std::condition_variable wake;
    bool playing = false, exit = false, running = false;

    ~Stream() {
        if (track == nullptr) return;
        JNIEnv* env = wegcJniEnv();
        env->CallVoidMethod(track, env->GetMethodID(trackClass(env), "release", "()V"));
        failed(env);
        env->DeleteGlobalRef(track);
    }
    // as AudioTrackThread with TRANSFER_CALLBACK: the callback fills a buffer of the notification size, which is written
    static void run(std::shared_ptr<Stream> s) {
        JNIEnv* env = wegcJniEnv();
        const jint bytes = s->frames * sizeof(int16_t);
        std::vector<int16_t> data(s->frames);
        jbyteArray array = env->NewByteArray(bytes);
        const jmethodID write = env->GetMethodID(trackClass(env), "write", "([BII)I");
        std::unique_lock lock(s->mutex);
        while (true) {
            s->wake.wait(lock, [&] { return s->playing || s->exit; });
            if (s->exit) break;
            lock.unlock();
            size_t n = 0;
            if (sp<IAudioTrackCallback> callback = s->callback.promote(); callback != nullptr) {
                Buffer buffer;
                buffer.frameCount = s->frames;
                buffer.mSize = bytes;
                buffer.raw = data.data();
                n = callback->onMoreData(buffer);
            }
            if (n > 0) {
                env->SetByteArrayRegion(array, 0, n, reinterpret_cast<jbyte*>(data.data()));
                env->CallIntMethod(s->track, write, array, 0, static_cast<jint>(n));
                failed(env);
            }
            lock.lock();
            if (n == 0) s->wake.wait_for(lock, kWaitPeriod, [&] { return !s->playing || s->exit; });
        }
        env->DeleteLocalRef(array);
    }
};

AudioTrack::AudioTrack(const content::AttributionSourceState&) {}

status_t AudioTrack::set(audio_stream_type_t streamType, uint32_t sampleRate, audio_format_t format, audio_channel_mask_t channelMask,
                         size_t frameCount, audio_output_flags_t, const wp<IAudioTrackCallback>& callback, int32_t notificationFrames,
                         const sp<IMemory>& sharedBuffer, bool, audio_session_t sessionId, transfer_type transferType,
                         const audio_offload_info_t*, const content::AttributionSourceState&, const audio_attributes_t* pAttributes) {
    // what this AudioTrack does: a mono stream of 16-bit samples, filled by the callback
    if (format != AUDIO_FORMAT_PCM_16_BIT || channelMask != AUDIO_CHANNEL_OUT_MONO || sharedBuffer != nullptr ||
        transferType != TRANSFER_CALLBACK || callback.unsafe_get() == nullptr || mStream != nullptr)
        return BAD_VALUE;
    audio_attributes_t attr = AUDIO_ATTRIBUTES_INITIALIZER;
    if (pAttributes != nullptr) attr = *pAttributes;
    else if (AudioSystem::getAttributesForStreamType(streamType == AUDIO_STREAM_DEFAULT ? AUDIO_STREAM_MUSIC : streamType, attr) != OK)
        return BAD_VALUE;
    if (sampleRate == 0 && AudioSystem::getOutputSamplingRate(&sampleRate, AUDIO_STREAM_MUSIC) != OK) return NO_INIT;
    JNIEnv* env = wegcJniEnv();
    jclass c = trackClass(env);
    const jint minBytes = env->CallStaticIntMethod(c, env->GetStaticMethodID(c, "getMinBufferSize", "(III)I"), sampleRate,
                                                   static_cast<jint>(channelMask << 2) /* AudioFormat's mask */, kPcm16);
    if (failed(env) || minBytes <= 0) return BAD_VALUE;
    jclass fb = env->FindClass("android/media/AudioFormat$Builder");
    jobject b = env->NewObject(fb, env->GetMethodID(fb, "<init>", "()V"));
    const char* const sig = "(I)Landroid/media/AudioFormat$Builder;";
    env->DeleteLocalRef(env->CallObjectMethod(b, env->GetMethodID(fb, "setSampleRate", sig), static_cast<jint>(sampleRate)));
    env->DeleteLocalRef(env->CallObjectMethod(b, env->GetMethodID(fb, "setEncoding", sig), kPcm16));
    env->DeleteLocalRef(env->CallObjectMethod(b, env->GetMethodID(fb, "setChannelMask", sig), static_cast<jint>(channelMask << 2)));
    jobject f = env->CallObjectMethod(b, env->GetMethodID(fb, "build", "()Landroid/media/AudioFormat;"));
    env->DeleteLocalRef(b);
    env->DeleteLocalRef(fb);
    jobject a = javaAttributes(env, attr);
    if (failed(env) || f == nullptr || a == nullptr) return BAD_VALUE;
    const jint bytes = std::max<jint>(minBytes, frameCount * sizeof(int16_t));
    jobject t = env->NewObject(c, env->GetMethodID(c, "<init>", "(Landroid/media/AudioAttributes;Landroid/media/AudioFormat;III)V"), a, f,
                               bytes, kModeStream, static_cast<jint>(sessionId == AUDIO_SESSION_ALLOCATE ? 0 : sessionId));
    env->DeleteLocalRef(a);
    env->DeleteLocalRef(f);
    if (failed(env) || t == nullptr) return NO_INIT;
    auto s = std::make_shared<Stream>();
    s->track = env->NewGlobalRef(t);
    env->DeleteLocalRef(t);
    if (env->CallIntMethod(s->track, env->GetMethodID(c, "getState", "()I")) != 1 /* STATE_INITIALIZED */ || failed(env)) return NO_INIT;
    s->callback = callback;
    // the notification size: as AudioTrack.cpp, half the buffer unless asked for
    s->frames = notificationFrames > 0 ? notificationFrames : frameCount > 0 ? frameCount / 2 : bytes / sizeof(int16_t) / 2;
    mRate = env->CallIntMethod(s->track, env->GetMethodID(c, "getSampleRate", "()I"));
    mSession = static_cast<audio_session_t>(env->CallIntMethod(s->track, env->GetMethodID(c, "getAudioSessionId", "()I")));
    if (failed(env)) return NO_INIT;
    mStream = s;
    return OK;
}

AudioTrack::~AudioTrack() {
    if (mStream == nullptr) return;
    std::lock_guard lock(mStream->mutex);
    mStream->exit = true;
    mStream->wake.notify_all();
}

status_t AudioTrack::start() {
    if (mStream == nullptr) return NO_INIT;
    JNIEnv* env = wegcJniEnv();
    env->CallVoidMethod(mStream->track, env->GetMethodID(trackClass(env), "play", "()V"));
    if (failed(env)) return INVALID_OPERATION;
    std::lock_guard lock(mStream->mutex);
    mStream->playing = true;
    if (!mStream->running) {
        mStream->running = true;
        std::thread(Stream::run, mStream).detach();   // ends with exit (the destructor), holding the stream till then
    }
    mStream->wake.notify_all();
    return OK;
}

void AudioTrack::stop() {
    if (mStream == nullptr) return;
    {
        std::lock_guard lock(mStream->mutex);
        if (!mStream->playing) return;
        mStream->playing = false;
        mStream->wake.notify_all();
    }
    JNIEnv* env = wegcJniEnv();
    env->CallVoidMethod(mStream->track, env->GetMethodID(trackClass(env), "stop", "()V"));   // plays what was written
    failed(env);
}

status_t AudioTrack::setVolume(float volume) {
    if (mStream == nullptr) return NO_INIT;
    JNIEnv* env = wegcJniEnv();
    const jint r = env->CallIntMethod(mStream->track, env->GetMethodID(trackClass(env), "setVolume", "(F)I"), volume);
    return failed(env) || r != 0 ? BAD_VALUE : OK;
}

// AudioSystem: from the same place as android.media.AudioTrack's (AudioAttributes of the legacy stream type: AudioProductStrategy
// of AudioSystem, else AudioAttributes' table; the output rate of the sound server)
status_t AudioSystem::getAttributesForStreamType(audio_stream_type_t stream, audio_attributes_t& attributes) {
    JNIEnv* env = wegcJniEnv();
    jclass c = env->FindClass("android/media/AudioAttributes$Builder");
    jobject b = env->NewObject(c, env->GetMethodID(c, "<init>", "()V"));
    env->DeleteLocalRef(env->CallObjectMethod(b, env->GetMethodID(c, "setLegacyStreamType", "(I)Landroid/media/AudioAttributes$Builder;"),
                                              static_cast<jint>(stream)));
    jobject a = env->CallObjectMethod(b, env->GetMethodID(c, "build", "()Landroid/media/AudioAttributes;"));
    env->DeleteLocalRef(b);
    env->DeleteLocalRef(c);
    if (failed(env) || a == nullptr) return BAD_VALUE;
    c = env->GetObjectClass(a);
    attributes = AUDIO_ATTRIBUTES_INITIALIZER;
    attributes.usage = static_cast<audio_usage_t>(env->CallIntMethod(a, env->GetMethodID(c, "getUsage", "()I")));
    attributes.content_type = static_cast<audio_content_type_t>(env->CallIntMethod(a, env->GetMethodID(c, "getContentType", "()I")));
    attributes.flags = static_cast<audio_flags_mask_t>(env->CallIntMethod(a, env->GetMethodID(c, "getAllFlags", "()I")));
    env->DeleteLocalRef(c);
    env->DeleteLocalRef(a);
    return failed(env) ? BAD_VALUE : OK;
}

status_t AudioSystem::getOutputSamplingRate(uint32_t* samplingRate, audio_stream_type_t stream) {
    JNIEnv* env = wegcJniEnv();
    const jint rate = env->CallStaticIntMethod(trackClass(env), env->GetStaticMethodID(trackClass(env), "getNativeOutputSampleRate", "(I)I"),
                                               static_cast<jint>(stream));
    if (failed(env) || rate <= 0) return BAD_VALUE;
    *samplingRate = rate;
    return OK;
}

// AudioSystem.cpp, unchanged
// convert volume steps to natural log scale

// change this value to change volume scaling
constexpr float kdbPerStep = 0.5f;
// shouldn't need to touch these
constexpr float kdBConvert = -kdbPerStep * 2.302585093f / 20.0f;

float AudioSystem::linearToLog(int volume) {
    return volume ? exp(float(100 - volume) * kdBConvert) : 0;
}

}  // namespace android
