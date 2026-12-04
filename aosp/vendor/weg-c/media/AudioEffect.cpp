// AudioEffect of libaudioeffect_jni (AOSP's header, instead of libaudioclient's AudioEffect.cpp, whose other end is audioserver):
// the answers of AudioFlinger and AudioPolicyService with an effects factory that has no effect libraries. No effect is
// listed, every lookup of a type or uuid fails with NAME_NOT_FOUND, so no effect is ever created: set() ends as AOSP's
// does when AudioFlinger::createEffect fails, and the other calls answer as on such an object. The parts that do not talk
// to audioserver are AOSP's (AudioEffect.cpp), unchanged.
#define LOG_TAG "AudioEffect"
#include <android_runtime/AndroidRuntime.h>
#include <media/AudioEffect.h>
#include <utils/Log.h>

#include <atomic>

namespace android {

namespace {

// the effects factory: no effect library, so no effect of any type or uuid
status_t noSuchEffect() { return NAME_NOT_FOUND; }

// AudioPolicyService's CHECK_PERM, for this process (the caller)
bool granted(const char* permission) {
    JNIEnv* env = AndroidRuntime::getJNIEnv();
    if (env == nullptr) return false;
    jclass c = env->FindClass("android/app/ActivityThread");
    jobject app = env->CallStaticObjectMethod(c, env->GetStaticMethodID(c, "currentApplication", "()Landroid/app/Application;"));
    env->DeleteLocalRef(c);
    if (env->ExceptionCheck() || app == nullptr) {
        env->ExceptionClear();
        return false;
    }
    c = env->GetObjectClass(app);
    jstring name = env->NewStringUTF(permission);
    const jint r = env->CallIntMethod(app, env->GetMethodID(c, "checkSelfPermission", "(Ljava/lang/String;)I"), name);
    env->DeleteLocalRef(name);
    env->DeleteLocalRef(c);
    env->DeleteLocalRef(app);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    return r == 0;
}

// AudioPolicyService::addSourceDefaultEffect/addStreamDefaultEffect: permission, then AudioPolicyEffects' descriptor lookup
status_t addDefaultEffect(const char* typeStr, const char* uuidStr) {
    if (typeStr == nullptr && uuidStr == nullptr) return BAD_VALUE;   // AudioEffect.cpp
    effect_uuid_t type, uuid;
    if (typeStr != nullptr && AudioEffect::stringToGuid(typeStr, &type) != OK) return BAD_VALUE;
    if (uuidStr != nullptr && AudioEffect::stringToGuid(uuidStr, &uuid) != OK) return BAD_VALUE;
    if (!granted("android.permission.MODIFY_DEFAULT_AUDIO_EFFECTS")) return PERMISSION_DENIED;
    return noSuchEffect();
}

}  // namespace

AudioEffect::AudioEffect(const android::content::AttributionSourceState& attributionSource)
    : mClientAttributionSource(attributionSource) {}

status_t AudioEffect::set(const effect_uuid_t* type, const effect_uuid_t* uuid, int32_t priority, const wp<IAudioEffectCallback>& callback,
                          audio_session_t sessionId, audio_io_handle_t io, const AudioDeviceTypeAddr&, bool probe, bool) {
    if (mStatus == NO_ERROR || mStatus == ALREADY_EXISTS) return INVALID_OPERATION;   // AOSP: mIEffect != 0
    if (sessionId == AUDIO_SESSION_DEVICE && io != AUDIO_IO_HANDLE_NONE) return BAD_VALUE;
    if (type == nullptr && uuid == nullptr) return BAD_VALUE;
    mProbe = probe;
    mPriority = priority;
    mSessionId = sessionId;
    mCallback = callback;
    memset(&mDescriptor, 0, sizeof(effect_descriptor_t));
    mDescriptor.type = *(type != nullptr ? type : EFFECT_UUID_NULL);
    mDescriptor.uuid = *(uuid != nullptr ? uuid : EFFECT_UUID_NULL);
    // AudioFlinger::createEffect: getEffectDescriptor fails
    mStatus = noSuchEffect();
    char typeBuffer[64] = {}, uuidBuffer[64] = {};
    guidToString(type, typeBuffer, sizeof(typeBuffer));
    guidToString(uuid, uuidBuffer, sizeof(uuidBuffer));
    ALOGE_IF(!probe, "set(): AudioFlinger could not create effect %s / %s, status: %d", type != nullptr ? typeBuffer : "NULL",
             uuid != nullptr ? uuidBuffer : "NULL", mStatus);
    if (!probe) mStatus = NO_INIT;
    return mStatus;
}

// AudioEffect.cpp, unchanged from here to the next mark
namespace {
class LegacyCallbackWrapper : public AudioEffect::IAudioEffectCallback {
 public:
    LegacyCallbackWrapper(AudioEffect::legacy_callback_t callback, void* user):
            mCallback(callback), mUser(user) {}
 private:
    void onControlStatusChanged(bool isGranted) override {
        mCallback(AudioEffect::EVENT_CONTROL_STATUS_CHANGED, mUser, &isGranted);
    }

    void onEnableStatusChanged(bool isEnabled) override {
        mCallback(AudioEffect::EVENT_ENABLE_STATUS_CHANGED, mUser, &isEnabled);
    }

    void onParameterChanged(std::vector<uint8_t> param) override {
        mCallback(AudioEffect::EVENT_PARAMETER_CHANGED, mUser, param.data());
    }

    void onError(status_t errorCode) override {
        mCallback(AudioEffect::EVENT_ERROR, mUser, &errorCode);
    }

    void onFramesProcessed(int32_t framesProcessed) override {
        mCallback(AudioEffect::EVENT_FRAMES_PROCESSED, mUser, &framesProcessed);
    }

    const AudioEffect::legacy_callback_t mCallback;
    void* const mUser;
};
} // namespace

status_t AudioEffect::set(const effect_uuid_t *type,
                const effect_uuid_t *uuid,
                int32_t priority,
                legacy_callback_t cbf,
                void* user,
                audio_session_t sessionId,
                audio_io_handle_t io,
                const AudioDeviceTypeAddr& device,
                bool probe,
                bool notifyFramesProcessed)
{
    if (cbf != nullptr) {
        mLegacyWrapper = sp<LegacyCallbackWrapper>::make(cbf, user);
    } else if (user != nullptr) {
        LOG_ALWAYS_FATAL("%s: User provided without callback", __func__);
    }
    return set(type, uuid, priority, mLegacyWrapper, sessionId, io, device, probe,
               notifyFramesProcessed);
}
status_t AudioEffect::set(const char *typeStr,
                const char *uuidStr,
                int32_t priority,
                const wp<IAudioEffectCallback>& callback,
                audio_session_t sessionId,
                audio_io_handle_t io,
                const AudioDeviceTypeAddr& device,
                bool probe,
                bool notifyFramesProcessed)
{
    effect_uuid_t type;
    effect_uuid_t *pType = nullptr;
    effect_uuid_t uuid;
    effect_uuid_t *pUuid = nullptr;

    ALOGV("AudioEffect::set string\n - type: %s\n - uuid: %s",
            typeStr ? typeStr : "nullptr", uuidStr ? uuidStr : "nullptr");

    if (stringToGuid(typeStr, &type) == NO_ERROR) {
        pType = &type;
    }
    if (stringToGuid(uuidStr, &uuid) == NO_ERROR) {
        pUuid = &uuid;
    }

    return set(pType, pUuid, priority, callback, sessionId, io,
               device, probe, notifyFramesProcessed);
}

status_t AudioEffect::set(const char *typeStr,
                const char *uuidStr,
                int32_t priority,
                legacy_callback_t cbf,
                void* user,
                audio_session_t sessionId,
                audio_io_handle_t io,
                const AudioDeviceTypeAddr& device,
                bool probe,
                bool notifyFramesProcessed)
{
    if (cbf != nullptr) {
        mLegacyWrapper = sp<LegacyCallbackWrapper>::make(cbf, user);
    } else if (user != nullptr) {
        LOG_ALWAYS_FATAL("%s: User provided without callback", __func__);
    }
    return set(typeStr, uuidStr, priority, mLegacyWrapper, sessionId, io, device, probe,
               notifyFramesProcessed);
}

status_t AudioEffect::initCheck() const
{
    return mStatus;
}

effect_descriptor_t AudioEffect::descriptor() const
{
    return mDescriptor;
}

bool AudioEffect::getEnabled() const
{
    return (mEnabled != 0);
}

void AudioEffect::binderDied()
{
    ALOGW("IEffect died");
    mStatus = DEAD_OBJECT;
    auto cb = mCallback.promote();
    if (cb != nullptr) {
        cb->onError(mStatus);
    }
}

void AudioEffect::controlStatusChanged(bool controlGranted)
{
    auto cb = mCallback.promote();
    ALOGV("controlStatusChanged %p control %d callback %p", this, controlGranted, cb.get());
    if (controlGranted) {
        if (mStatus == ALREADY_EXISTS) {
            mStatus = NO_ERROR;
        }
    } else {
        if (mStatus == NO_ERROR) {
            mStatus = ALREADY_EXISTS;
        }
    }
    if (cb != nullptr) {
        cb->onControlStatusChanged(controlGranted);
    }
}

void AudioEffect::enableStatusChanged(bool enabled)
{
    auto cb = mCallback.promote();
    ALOGV("enableStatusChanged %p enabled %d mCallback %p", this, enabled, cb.get());
    if (mStatus == ALREADY_EXISTS) {
        mEnabled = enabled;
        if (cb != nullptr) {
            cb->onEnableStatusChanged(enabled);
        }
    }
}

void AudioEffect::commandExecuted(int32_t cmdCode,
                                  const std::vector<uint8_t>& cmdData,
                                  const std::vector<uint8_t>& replyData)
{
    if (cmdData.empty() || replyData.empty()) {
        return;
    }
    auto cb = mCallback.promote();
    if (cb != nullptr && cmdCode == EFFECT_CMD_SET_PARAM) {
        std::vector<uint8_t> cmdDataCopy(cmdData);
        effect_param_t* cmd = reinterpret_cast<effect_param_t *>(cmdDataCopy.data());
        cmd->status = *reinterpret_cast<const int32_t *>(replyData.data());
        cb->onParameterChanged(std::move(cmdDataCopy));
    }
}

void AudioEffect::framesProcessed(int32_t frames)
{
    auto cb = mCallback.promote();
    if (cb != nullptr) {
        cb->onFramesProcessed(frames);
    }
}

status_t AudioEffect::stringToGuid(const char *str, effect_uuid_t *guid)
{
    if (str == nullptr || guid == nullptr) {
        return BAD_VALUE;
    }

    int tmp[10];

    if (sscanf(str, "%08x-%04x-%04x-%04x-%02x%02x%02x%02x%02x%02x",
            tmp, tmp+1, tmp+2, tmp+3, tmp+4, tmp+5, tmp+6, tmp+7, tmp+8, tmp+9) < 10) {
        return BAD_VALUE;
    }
    guid->timeLow = (uint32_t)tmp[0];
    guid->timeMid = (uint16_t)tmp[1];
    guid->timeHiAndVersion = (uint16_t)tmp[2];
    guid->clockSeq = (uint16_t)tmp[3];
    guid->node[0] = (uint8_t)tmp[4];
    guid->node[1] = (uint8_t)tmp[5];
    guid->node[2] = (uint8_t)tmp[6];
    guid->node[3] = (uint8_t)tmp[7];
    guid->node[4] = (uint8_t)tmp[8];
    guid->node[5] = (uint8_t)tmp[9];

    return NO_ERROR;
}

status_t AudioEffect::guidToString(const effect_uuid_t *guid, char *str, size_t maxLen)
{
    if (guid == nullptr || str == nullptr) {
        return BAD_VALUE;
    }

    snprintf(str, maxLen, "%08x-%04x-%04x-%04x-%02x%02x%02x%02x%02x%02x",
            guid->timeLow,
            guid->timeMid,
            guid->timeHiAndVersion,
            guid->clockSeq,
            guid->node[0],
            guid->node[1],
            guid->node[2],
            guid->node[3],
            guid->node[4],
            guid->node[5]);

    return NO_ERROR;
}
// end of AOSP's code

// no effect was created: as AOSP's on such an object (mStatus is not NO_ERROR/ALREADY_EXISTS, mIEffect is null)
AudioEffect::~AudioEffect() {}

status_t AudioEffect::setEnabled(bool) {
    if (mProbe) return INVALID_OPERATION;
    return mStatus;
}
status_t AudioEffect::command(uint32_t, uint32_t, void*, uint32_t*, void*) {
    if (mProbe) return INVALID_OPERATION;
    return mStatus;
}
status_t AudioEffect::setParameter(effect_param_t*) {
    if (mProbe) return INVALID_OPERATION;
    return mStatus;
}
status_t AudioEffect::setParameterDeferred(effect_param_t*) {
    if (mProbe) return INVALID_OPERATION;
    return mStatus;
}
status_t AudioEffect::setParameterCommit() {
    if (mProbe) return INVALID_OPERATION;
    return mStatus;
}
status_t AudioEffect::getParameter(effect_param_t*) {
    if (mProbe) return INVALID_OPERATION;
    return mStatus;
}
status_t AudioEffect::getConfigs(audio_config_base_t*, audio_config_base_t*) {
    if (mProbe) return INVALID_OPERATION;
    return mStatus;
}

// the effects factory without effect libraries (AudioFlinger), its default effects (AudioPolicyEffects)
status_t AudioEffect::queryNumberEffects(uint32_t* numEffects) {
    if (numEffects == nullptr) return BAD_VALUE;
    *numEffects = 0;
    return NO_ERROR;
}
status_t AudioEffect::queryEffect(uint32_t, effect_descriptor_t* descriptor) {
    if (descriptor == nullptr) return BAD_VALUE;
    return BAD_VALUE;   // EffectsFactory: index out of range
}
status_t AudioEffect::getEffectDescriptor(const effect_uuid_t* uuid, const effect_uuid_t* type, uint32_t, effect_descriptor_t* descriptor) {
    if (uuid == nullptr || type == nullptr || descriptor == nullptr) return BAD_VALUE;
    return noSuchEffect();
}
status_t AudioEffect::queryDefaultPreProcessing(audio_session_t, effect_descriptor_t* descriptors, uint32_t* count) {
    if (descriptors == nullptr || count == nullptr) return BAD_VALUE;
    *count = 0;
    return OK;
}
status_t AudioEffect::newEffectUniqueId(audio_unique_id_t* id) {
    if (id == nullptr) return BAD_VALUE;
    static std::atomic<uint32_t> next{1};   // AudioFlinger::newAudioUniqueId
    *id = static_cast<audio_unique_id_t>(next++ * (AUDIO_UNIQUE_ID_USE_MAX + 1) | AUDIO_UNIQUE_ID_USE_EFFECT);
    return NO_ERROR;
}
status_t AudioEffect::addSourceDefaultEffect(const char* typeStr, const String16&, const char* uuidStr, int32_t, audio_source_t,
                                             audio_unique_id_t*) {
    return addDefaultEffect(typeStr, uuidStr);
}
status_t AudioEffect::addStreamDefaultEffect(const char* typeStr, const String16&, const char* uuidStr, int32_t, audio_usage_t,
                                             audio_unique_id_t*) {
    return addDefaultEffect(typeStr, uuidStr);
}
status_t AudioEffect::removeSourceDefaultEffect(audio_unique_id_t) {
    return granted("android.permission.MODIFY_DEFAULT_AUDIO_EFFECTS") ? NO_ERROR : PERMISSION_DENIED;   // nothing added: nothing to remove
}
status_t AudioEffect::removeStreamDefaultEffect(audio_unique_id_t) {
    return granted("android.permission.MODIFY_DEFAULT_AUDIO_EFFECTS") ? NO_ERROR : PERMISSION_DENIED;
}

}  // namespace android
