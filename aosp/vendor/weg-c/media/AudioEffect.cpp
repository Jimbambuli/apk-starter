// AudioEffect of libaudioeffect_jni (AOSP's header, instead of libaudioclient's AudioEffect.cpp, whose other end is
// audioserver), with the part of AudioFlinger that runs effects, here in the process: AOSP's effects factory (libeffects)
// with AOSP's software effect libraries (/vendor/etc/audio_effects.xml, /vendor/lib64/soundfx), one engine per session and
// effect with its handles as AudioFlinger's EffectModule and EffectHandle (control by priority, enable and parameter events
// to the other handles, deferred parameters), and the effect chains on the streams of the process (audio_sys.h): playback
// runs the insert effects of its session, then those of the output mix (session 0); a record stream runs the effects of
// its session (the pre-processing) in 10 ms frames, and the playback is the far end of its echo canceller. The client side
// (set, setEnabled, command, the parameters) is AOSP's AudioEffect.cpp with the calls to IEffect made in the process.
#define LOG_TAG "AudioEffect"
#include <android_runtime/AndroidRuntime.h>
#include <audio_utils/primitives.h>
#include <dlfcn.h>
#include <media/AudioEffect.h>
#include <media/EffectsFactoryApi.h>
#include <private/media/AudioEffectShared.h>
#include <system/audio_effects/effect_aec.h>
#include <system/audio_effects/effect_visualizer.h>
#include <utils/Log.h>

#include <algorithm>
#include <atomic>
#include <functional>
#include <map>
#include <mutex>
#include <new>
#include <vector>

namespace android {

namespace {

void appendToBuffer(const void* data, size_t size, std::vector<uint8_t>* buffer) {   // AudioEffect.cpp
    const uint8_t* p = reinterpret_cast<const uint8_t*>(data);
    buffer->insert(buffer->end(), p, p + size);
}

// AudioPolicyService's CHECK_PERM, AudioFlinger's settingsAllowed/recordingAllowed: for this process (the caller)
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

// AudioFlinger::newAudioUniqueId
audio_unique_id_t newUniqueId() {
    static std::atomic<uint32_t> next{1};
    return static_cast<audio_unique_id_t>(next++ * (AUDIO_UNIQUE_ID_USE_MAX + 1) | AUDIO_UNIQUE_ID_USE_EFFECT);
}

// AudioPolicyService::addSourceDefaultEffect/addStreamDefaultEffect: permission, then AudioPolicyEffects' descriptor
// lookup; no audio policy applies default effects here, so none is added
status_t addDefaultEffect(const char* typeStr, const char* uuidStr) {
    if (typeStr == nullptr && uuidStr == nullptr) return BAD_VALUE;   // AudioEffect.cpp
    effect_uuid_t type, uuid;
    if (typeStr != nullptr && AudioEffect::stringToGuid(typeStr, &type) != OK) return BAD_VALUE;
    if (uuidStr != nullptr && AudioEffect::stringToGuid(uuidStr, &uuid) != OK) return BAD_VALUE;
    if (!granted("android.permission.MODIFY_DEFAULT_AUDIO_EFFECTS")) return PERMISSION_DENIED;
    return NAME_NOT_FOUND;
}

// ---- AudioFlinger's effects: modules, handles, chains ----

// EffectHandle: the connection of one AudioEffect; the callbacks reach it (made by AudioEffect::set)
struct Handle {
    int32_t priority = 0;
    bool control = false;
    bool enabled = false;
    effect_param_cblk_t* cblk = nullptr;   // the deferred parameters (shared control block)
    std::function<void(bool)> controlChanged, enableChanged;
    std::function<void(int32_t, const std::vector<uint8_t>&, const std::vector<uint8_t>&)> executed;
};

// EffectModule: one engine per session and effect, its handles in control order (the first one has control)
struct Module {
    effect_descriptor_t desc = {};
    audio_session_t session = AUDIO_SESSION_OUTPUT_MIX;
    int32_t id = 0;
    effect_handle_t engine = nullptr;
    std::vector<Handle*> handles;
    enum { IDLE, ACTIVE, STOPPING } state = IDLE;
    bool enabled = false;
    bool record = false;        // configured for a record stream
    effect_config_t config = {};
    uint32_t stopFrames = 0;    // processed since it was disabled
};

// a record session's pre-processing: 10 ms frames (AOSP's pre-processing takes no other size); the stream gets them one
// frame later. farEnd: the playback for its echo canceller, mono, in 10 ms frames
struct RecordSession {
    uint32_t rate = 0, channels = 0;
    std::vector<float> in, out;
    std::vector<int16_t> farEnd;
};

std::recursive_mutex gLock;
std::vector<Module*> gModules;   // in creation order, the order of the chains
std::map<const AudioEffect*, std::pair<Module*, Handle*>> gClients;
std::map<int, RecordSession> gRecord;

bool isType(const effect_descriptor_t& d, uint32_t type) { return (d.flags & EFFECT_FLAG_TYPE_MASK) == type; }
bool isAec(const Module* m) { return memcmp(&m->desc.type, FX_IID_AEC, sizeof(effect_uuid_t)) == 0; }

int engineCommand(Module* m, uint32_t code, uint32_t size = 0, void* data = nullptr) {
    int32_t reply = 0;
    uint32_t replySize = sizeof(reply);
    const int r = (*m->engine)->command(m->engine, code, size, data, &replySize, &reply);
    return r != 0 ? r : reply;
}

// EffectModule::configure: the stream's rate and channels, in place (insert; auxiliary: mono into the output), float where
// the engine takes it and 16 bit where not; an echo canceller's far end in mono at the same rate
int configure(Module* m, uint32_t rate, uint32_t channels, bool record) {
    const audio_channel_mask_t mask = record ? audio_channel_in_mask_from_count(channels) : audio_channel_out_mask_from_count(channels);
    if (m->config.outputCfg.samplingRate == rate && m->config.outputCfg.channels == mask && m->record == record) return 0;
    const bool aux = isType(m->desc, EFFECT_FLAG_TYPE_AUXILIARY);   // mono in, accumulated into the output
    effect_config_t c = {};
    c.inputCfg.samplingRate = c.outputCfg.samplingRate = rate;
    c.inputCfg.channels = aux ? AUDIO_CHANNEL_OUT_MONO : mask;
    c.outputCfg.channels = mask;
    c.inputCfg.accessMode = EFFECT_BUFFER_ACCESS_READ;
    c.outputCfg.accessMode = aux ? EFFECT_BUFFER_ACCESS_ACCUMULATE : EFFECT_BUFFER_ACCESS_WRITE;
    c.inputCfg.mask = c.outputCfg.mask = EFFECT_CONFIG_ALL;
    c.inputCfg.format = c.outputCfg.format = AUDIO_FORMAT_PCM_FLOAT;
    int r = engineCommand(m, EFFECT_CMD_SET_CONFIG, sizeof(c), &c);
    if (r != 0) {
        c.inputCfg.format = c.outputCfg.format = AUDIO_FORMAT_PCM_16_BIT;
        r = engineCommand(m, EFFECT_CMD_SET_CONFIG, sizeof(c), &c);
    }
    if (r != 0) {
        ALOGW("configure(): %s does not take %u Hz, %u channels: %d", m->desc.name, rate, channels, r);
        return r;
    }
    m->config = c;
    m->record = record;
    if (isAec(m)) {
        c.inputCfg.channels = c.outputCfg.channels = AUDIO_CHANNEL_OUT_MONO;
        engineCommand(m, EFFECT_CMD_SET_CONFIG_REVERSE, sizeof(c), &c);
    }
    return 0;
}

// EffectModule::process and updateState: a stopping effect ends when it has nothing more to give (-ENODATA), at the
// latest after 50 ms (MAX_DISABLE_TIME_MS), then it is reset
void run(Module* m, float* data, uint32_t frames, uint32_t channels, std::vector<int16_t>& pcm) {
    audio_buffer_t in = {}, out = {};
    in.frameCount = out.frameCount = frames;
    int r;
    if (m->config.inputCfg.format == AUDIO_FORMAT_PCM_FLOAT) {
        in.f32 = out.f32 = data;
        r = (*m->engine)->process(m->engine, &in, &out);
    } else {
        pcm.resize(static_cast<size_t>(frames) * channels);
        memcpy_to_i16_from_float(pcm.data(), data, pcm.size());
        in.s16 = out.s16 = pcm.data();
        r = (*m->engine)->process(m->engine, &in, &out);
        if (r == 0) memcpy_to_float_from_i16(data, pcm.data(), pcm.size());
    }
    if (m->state == Module::STOPPING) {
        m->stopFrames += frames;
        if (r == -ENODATA || m->stopFrames >= m->config.inputCfg.samplingRate / 20) {
            engineCommand(m, EFFECT_CMD_RESET);
            m->state = Module::IDLE;
        }
    }
}

// the chains: insert effects of the playback's session, then of the output mix (auxiliary effects need the sends of
// AudioTrack.attachAuxEffect, which are not built); a record stream's session has its pre-processing
bool onPlayback(const Module* m, int session, bool outputMix) {
    if (isType(m->desc, EFFECT_FLAG_TYPE_AUXILIARY) || isType(m->desc, EFFECT_FLAG_TYPE_PRE_PROC)) return false;
    return outputMix ? m->session == AUDIO_SESSION_OUTPUT_MIX : session != AUDIO_SESSION_OUTPUT_MIX && m->session == session;
}
bool onRecord(const Module* m, int session) { return session != AUDIO_SESSION_OUTPUT_MIX && m->session == session; }

void toFloat(float* dst, const void* src, size_t n, int enc) {   // AudioFormat.ENCODING_*
    switch (enc) {
    case 3: memcpy_to_float_from_u8(dst, static_cast<const uint8_t*>(src), n); break;
    case 4: memcpy(dst, src, n * sizeof(float)); break;
    case 21: memcpy_to_float_from_p24(dst, static_cast<const uint8_t*>(src), n); break;
    case 22: memcpy_to_float_from_i32(dst, static_cast<const int32_t*>(src), n); break;
    default: memcpy_to_float_from_i16(dst, static_cast<const int16_t*>(src), n);
    }
}
void fromFloat(void* dst, const float* src, size_t n, int enc) {
    switch (enc) {
    case 3: memcpy_to_u8_from_float(static_cast<uint8_t*>(dst), src, n); break;
    case 4: memcpy(dst, src, n * sizeof(float)); break;
    case 21: memcpy_to_p24_from_float(static_cast<uint8_t*>(dst), src, n); break;
    case 22: memcpy_to_i32_from_float(static_cast<int32_t*>(dst), src, n); break;
    default: memcpy_to_i16_from_float(static_cast<int16_t*>(dst), src, n);
    }
}

void recordChain(int session, float* data, uint32_t frames, uint32_t rate, uint32_t channels, std::vector<int16_t>& pcm) {
    RecordSession& s = gRecord[session];
    const size_t chunk = static_cast<size_t>(rate / 100) * channels;
    if (s.rate != rate || s.channels != channels) {
        s = RecordSession();
        s.rate = rate;
        s.channels = channels;
        s.out.assign(chunk, 0.f);
    }
    s.in.insert(s.in.end(), data, data + static_cast<size_t>(frames) * channels);
    while (s.in.size() >= chunk) {
        for (Module* m : gModules)
            if (m->state != Module::IDLE && onRecord(m, session) && configure(m, rate, channels, true) == 0) run(m, s.in.data(), rate / 100, channels, pcm);
        s.out.insert(s.out.end(), s.in.begin(), s.in.begin() + chunk);
        s.in.erase(s.in.begin(), s.in.begin() + chunk);
    }
    const size_t n = std::min(s.out.size(), static_cast<size_t>(frames) * channels);
    std::copy(s.out.begin(), s.out.begin() + n, data);
    s.out.erase(s.out.begin(), s.out.begin() + n);
}

// the far end of the echo cancellers of the record sessions: the playback at their rate (no resampler here)
void farEnd(const float* data, uint32_t frames, uint32_t rate, uint32_t channels) {
    for (auto& [session, s] : gRecord) {
        Module* aec = nullptr;
        for (Module* m : gModules)
            if (m->session == session && isAec(m) && m->state == Module::ACTIVE && m->record) aec = m;
        if (aec == nullptr || aec->config.inputCfg.samplingRate != rate || (*aec->engine)->process_reverse == nullptr) continue;
        for (uint32_t i = 0; i < frames; i++) {
            float v = 0;
            for (uint32_t c = 0; c < channels; c++) v += data[i * channels + c];
            s.farEnd.push_back(clamp16_from_float(v / channels));
        }
        const size_t chunk = rate / 100;
        while (s.farEnd.size() >= chunk) {
            audio_buffer_t in = {}, out = {};
            in.frameCount = out.frameCount = chunk;
            in.s16 = out.s16 = s.farEnd.data();
            (*aec->engine)->process_reverse(aec->engine, &in, &out);
            s.farEnd.erase(s.farEnd.begin(), s.farEnd.begin() + chunk);
        }
    }
}

// the streams' side (audio_sys.h)
int effectsActive(int session, int record) {
    std::lock_guard l(gLock);
    for (const Module* m : gModules) {
        if (m->state == Module::IDLE) continue;
        if (record ? onRecord(m, session)
                   : onPlayback(m, session, false) || onPlayback(m, session, true) || (isAec(m) && m->record)) return 1;
    }
    return 0;
}
void effectsProcess(int session, int record, void* data, uint32_t frames, int enc, int rate, int channels) {
    std::lock_guard l(gLock);
    thread_local std::vector<float> buf;
    thread_local std::vector<int16_t> pcm;
    const size_t n = static_cast<size_t>(frames) * channels;
    buf.resize(n);
    toFloat(buf.data(), data, n, enc);
    if (record) {
        recordChain(session, buf.data(), frames, rate, channels, pcm);
    } else {
        for (bool outputMix : {false, true})
            for (Module* m : gModules)
                if (m->state != Module::IDLE && onPlayback(m, session, outputMix) && configure(m, rate, channels, false) == 0)
                    run(m, buf.data(), frames, channels, pcm);
        farEnd(buf.data(), frames, rate, channels);
    }
    fromFloat(data, buf.data(), n, enc);
}

__attribute__((constructor)) void registerEffects() {
    void* audiosys = dlopen("libwegc_audiosys.so", RTLD_NOW);
    auto hand = reinterpret_cast<void (*)(int (*)(int, int), void (*)(int, int, void*, uint32_t, int, int, int))>(
            audiosys != nullptr ? dlsym(audiosys, "wegc_audiosys_effects") : nullptr);
    if (hand != nullptr) hand(effectsActive, effectsProcess);
    else ALOGW("no libwegc_audiosys: the effects do not reach the streams");
}

// AudioFlinger::getEffectDescriptor
status_t findDescriptor(const effect_uuid_t* uuid, const effect_uuid_t* type, uint32_t preferredTypeFlag, effect_descriptor_t* descriptor) {
    if (uuid == nullptr || type == nullptr || descriptor == nullptr) return BAD_VALUE;
    if (!EffectIsNullUuid(uuid)) return EffectGetDescriptor(uuid, descriptor);
    if (EffectIsNullUuid(type)) return BAD_VALUE;
    uint32_t numEffects = 0;
    status_t status = EffectQueryNumberEffects(&numEffects);
    if (status < 0) return status;
    bool found = false;
    for (uint32_t i = 0; i < numEffects; i++) {
        effect_descriptor_t desc = {};
        if (EffectQueryEffect(i, &desc) < 0) continue;
        if (memcmp(&desc.type, type, sizeof(effect_uuid_t)) == 0) {
            found = true;
            *descriptor = desc;
            if (preferredTypeFlag == EFFECT_FLAG_TYPE_MASK || (desc.flags & EFFECT_FLAG_TYPE_MASK) == preferredTypeFlag) break;
        }
    }
    return found ? NO_ERROR : NAME_NOT_FOUND;
}

// EffectModule::command: checks of the parameter sizes, then the engine; the other handles hear of what was changed
status_t moduleCommand(Module* m, int32_t cmdCode, const std::vector<uint8_t>& cmdData, int32_t maxReplySize, std::vector<uint8_t>* reply) {
    if (maxReplySize < 0 || maxReplySize > EFFECT_PARAM_SIZE_MAX) return -EINVAL;
    const size_t cmdSize = cmdData.size();
    const effect_param_t* param = cmdSize >= sizeof(effect_param_t) ? reinterpret_cast<const effect_param_t*>(cmdData.data()) : nullptr;
    if (cmdCode == EFFECT_CMD_GET_PARAM && (param == nullptr || param->psize > cmdSize - sizeof(effect_param_t))) return -EINVAL;
    if (cmdCode == EFFECT_CMD_GET_PARAM &&
        (static_cast<size_t>(maxReplySize) < sizeof(effect_param_t) || param->psize > maxReplySize - sizeof(effect_param_t))) return -EINVAL;
    if ((cmdCode == EFFECT_CMD_SET_PARAM || cmdCode == EFFECT_CMD_SET_PARAM_DEFERRED) &&
        (param == nullptr || param->psize > cmdSize - sizeof(effect_param_t) || param->vsize > cmdSize - sizeof(effect_param_t) - param->psize ||
         (sizeof(int) - param->psize % sizeof(int)) % sizeof(int) > cmdSize - sizeof(effect_param_t) - param->psize - param->vsize)) return -EINVAL;
    uint32_t replySize = maxReplySize;
    reply->resize(replySize);
    const status_t status = (*m->engine)->command(m->engine, cmdCode, cmdSize, const_cast<uint8_t*>(cmdData.data()), &replySize, reply->data());
    reply->resize(status == NO_ERROR ? replySize : 0);
    if (cmdCode != EFFECT_CMD_GET_PARAM && status == NO_ERROR)
        for (size_t i = 1; i < m->handles.size(); i++) m->handles[i]->executed(cmdCode, cmdData, *reply);
    return status;
}

// EffectHandle::enable/disable with EffectModule::setEnabled; the other handles hear of it
status_t handleEnable(Module* m, Handle* h, bool enable) {
    if (!h->control) return INVALID_OPERATION;
    if (h->enabled == enable) return NO_ERROR;
    if (m->enabled != enable) {
        if (enable) {
            const int r = engineCommand(m, EFFECT_CMD_ENABLE);
            if (r != 0) return r;
            m->state = Module::ACTIVE;
        } else {
            engineCommand(m, EFFECT_CMD_DISABLE);
            m->state = Module::STOPPING;
        }
        m->stopFrames = 0;
        m->enabled = enable;
    }
    for (Handle* other : m->handles) {
        other->enabled = enable;
        if (other != h) other->enableChanged(enable);
    }
    return NO_ERROR;
}

// EffectHandle::command
status_t handleCommand(const AudioEffect* effect, int32_t cmdCode, const std::vector<uint8_t>& cmdData, int32_t maxResponseSize,
                       std::vector<uint8_t>* response) {
    std::lock_guard l(gLock);
    auto it = gClients.find(effect);
    if (it == gClients.end()) return DEAD_OBJECT;
    auto [m, h] = it->second;
    if (!h->control && cmdCode != EFFECT_CMD_GET_PARAM) return INVALID_OPERATION;   // only GET_PARAM without control
    if (cmdCode == EFFECT_CMD_SET_PARAM_COMMIT) {
        effect_param_cblk_t* cblk = h->cblk;
        Mutex::Autolock _l(cblk->lock);
        if (cblk->clientIndex > EFFECT_PARAM_BUFFER_SIZE || cblk->serverIndex > EFFECT_PARAM_BUFFER_SIZE) {
            cblk->serverIndex = 0;
            cblk->clientIndex = 0;
            return BAD_VALUE;
        }
        status_t status = NO_ERROR;
        std::vector<uint8_t> param, reply;
        for (uint32_t index = cblk->serverIndex; index < cblk->clientIndex;) {
            int* p = reinterpret_cast<int*>(cblk->buffer + index);
            const int size = *p++;
            if (size <= 0 || static_cast<uint32_t>(size) > (cblk->clientIndex - index) - sizeof(int) || size < static_cast<int>(sizeof(effect_param_t))) {
                ALOGW("command(): invalid parameter block size");
                break;
            }
            param.assign(reinterpret_cast<uint8_t*>(p), reinterpret_cast<uint8_t*>(p) + size);
            status_t ret = moduleCommand(m, EFFECT_CMD_SET_PARAM, param, sizeof(int), &reply);
            if (ret == NO_ERROR) ret = *reinterpret_cast<int*>(reply.data());
            if (ret != NO_ERROR && status == NO_ERROR) status = ret;   // the first error
            index += size;
        }
        cblk->serverIndex = 0;
        cblk->clientIndex = 0;
        return status;
    }
    if (cmdCode == EFFECT_CMD_ENABLE || cmdCode == EFFECT_CMD_DISABLE) {
        if (maxResponseSize < static_cast<int32_t>(sizeof(int))) return BAD_VALUE;
        const int32_t reply = handleEnable(m, h, cmdCode == EFFECT_CMD_ENABLE);
        response->resize(sizeof(int));
        memcpy(response->data(), &reply, sizeof(reply));
        return NO_ERROR;
    }
    return moduleCommand(m, cmdCode, cmdData, maxResponseSize, response);
}

}  // namespace

AudioEffect::AudioEffect(const android::content::AttributionSourceState& attributionSource)
    : mClientAttributionSource(attributionSource) {}

status_t AudioEffect::set(const effect_uuid_t* type, const effect_uuid_t* uuid, int32_t priority, const wp<IAudioEffectCallback>& callback,
                          audio_session_t sessionId, audio_io_handle_t io, const AudioDeviceTypeAddr&, bool probe, bool) {
    std::lock_guard l(gLock);
    if (gClients.count(this) != 0) {
        ALOGW("Effect already in use");
        return INVALID_OPERATION;
    }
    if (sessionId == AUDIO_SESSION_DEVICE && io != AUDIO_IO_HANDLE_NONE) return BAD_VALUE;
    if (type == nullptr && uuid == nullptr) return BAD_VALUE;
    mProbe = probe;
    mPriority = priority;
    mSessionId = sessionId;
    mCallback = callback;
    memset(&mDescriptor, 0, sizeof(effect_descriptor_t));
    mDescriptor.type = *(type != nullptr ? type : EFFECT_UUID_NULL);
    mDescriptor.uuid = *(uuid != nullptr ? uuid : EFFECT_UUID_NULL);

    // AudioFlinger::createEffect: permissions, the descriptor (auxiliary preferred on the output mix, insert elsewhere)
    status_t status = NO_ERROR;
    if (sessionId == AUDIO_SESSION_OUTPUT_STAGE) status = PERMISSION_DENIED;   // the audio policy's
    else if (sessionId == AUDIO_SESSION_OUTPUT_MIX && !granted("android.permission.MODIFY_AUDIO_SETTINGS")) status = PERMISSION_DENIED;
    else if (sessionId == AUDIO_SESSION_DEVICE && !granted("android.permission.MODIFY_DEFAULT_AUDIO_EFFECTS")) status = PERMISSION_DENIED;
    effect_descriptor_t desc = {};
    if (status == NO_ERROR)
        status = findDescriptor(&mDescriptor.uuid, &mDescriptor.type,
                                sessionId == AUDIO_SESSION_OUTPUT_MIX ? EFFECT_FLAG_TYPE_AUXILIARY : EFFECT_FLAG_TYPE_INSERT, &desc);
    if (status == NO_ERROR && sessionId != AUDIO_SESSION_OUTPUT_MIX && isType(desc, EFFECT_FLAG_TYPE_AUXILIARY)) status = INVALID_OPERATION;
    if (status == NO_ERROR && memcmp(&desc.type, SL_IID_VISUALIZATION, sizeof(effect_uuid_t)) == 0 && !granted("android.permission.RECORD_AUDIO"))
        status = PERMISSION_DENIED;
    if (status == NO_ERROR) mDescriptor = desc;
    if (probe || status != NO_ERROR) {
        char typeBuffer[64] = {}, uuidBuffer[64] = {};
        guidToString(type, typeBuffer, sizeof(typeBuffer));
        guidToString(uuid, uuidBuffer, sizeof(uuidBuffer));
        ALOGE_IF(!probe, "set(): AudioFlinger could not create effect %s / %s, status: %d", type != nullptr ? typeBuffer : "NULL",
                 uuid != nullptr ? uuidBuffer : "NULL", status);
        mStatus = probe ? status : NO_INIT;
        return mStatus;
    }

    // the session's engine of this effect, or a new one, configured as for the primary output (input for pre-processing)
    Module* m = nullptr;
    for (Module* e : gModules)
        if (e->session == sessionId && memcmp(&e->desc.uuid, &desc.uuid, sizeof(effect_uuid_t)) == 0) m = e;
    if (m == nullptr) {
        m = new Module();
        m->desc = desc;
        m->session = sessionId;
        if (EffectCreate(&desc.uuid, sessionId, io, &m->engine) != 0 || engineCommand(m, EFFECT_CMD_INIT) != 0) {
            ALOGE("set(): the effects factory could not create %s", desc.name);
            if (m->engine != nullptr) EffectRelease(m->engine);
            delete m;
            mStatus = NO_INIT;
            return mStatus;
        }
        m->id = newUniqueId();
        const bool pre = isType(desc, EFFECT_FLAG_TYPE_PRE_PROC);
        configure(m, 48000, pre ? 1 : 2, pre);
        gModules.push_back(m);
    }

    // EffectBase::addHandle: a handle of the same or a higher priority than the one in control takes control
    Handle* h = new Handle();
    h->priority = priority;
    h->enabled = m->enabled;
    h->controlChanged = [this](bool granted) { controlStatusChanged(granted); };
    h->enableChanged = [this](bool enabled) { enableStatusChanged(enabled); };
    h->executed = [this](int32_t code, const std::vector<uint8_t>& cmd, const std::vector<uint8_t>& reply) { commandExecuted(code, cmd, reply); };
    void* cblk = calloc(1, sizeof(effect_param_cblk_t) + sizeof(int) + EFFECT_PARAM_BUFFER_SIZE);
    h->cblk = new (cblk) effect_param_cblk_t();
    size_t i = 0;
    while (i < m->handles.size() && m->handles[i]->priority > priority) i++;
    if (i == 0) {
        if (!m->handles.empty()) {
            m->handles[0]->control = false;
            m->handles[0]->controlChanged(false);
        }
        h->control = true;
    }
    m->handles.insert(m->handles.begin() + i, h);
    gClients[this] = {m, h};

    mStatus = h->control ? NO_ERROR : ALREADY_EXISTS;
    mId = m->id;
    mEnabled = m->enabled;
    mCblk = h->cblk;
    int bufOffset = ((sizeof(effect_param_cblk_t) - 1) / sizeof(int) + 1) * sizeof(int);
    mCblk->buffer = (uint8_t *)mCblk + bufOffset;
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

// EffectHandle::disconnect, EffectBase::removeHandle: control passes to the next handle, the last one ends the engine
AudioEffect::~AudioEffect() {
    std::lock_guard l(gLock);
    auto it = gClients.find(this);
    if (it == gClients.end()) return;
    auto [m, h] = it->second;
    gClients.erase(it);
    const bool hadControl = h->control;
    m->handles.erase(std::find(m->handles.begin(), m->handles.end(), h));
    if (hadControl && !m->handles.empty()) {
        m->handles[0]->control = true;
        m->handles[0]->controlChanged(true);
    }
    if (m->handles.empty()) {
        gModules.erase(std::find(gModules.begin(), gModules.end(), m));
        EffectRelease(m->engine);
        delete m;
    }
    h->cblk->~effect_param_cblk_t();
    free(h->cblk);
    delete h;
}

// the client side from here: AOSP's AudioEffect.cpp, IEffect's calls made in the process (handleCommand)
status_t AudioEffect::setEnabled(bool enabled) {
    if (mProbe) return INVALID_OPERATION;
    if (mStatus != NO_ERROR) return (mStatus == ALREADY_EXISTS) ? (status_t)INVALID_OPERATION : mStatus;
    status_t status = NO_ERROR;
    AutoMutex lock(mLock);
    if (enabled != mEnabled) {
        std::vector<uint8_t> response;
        status = handleCommand(this, enabled ? EFFECT_CMD_ENABLE : EFFECT_CMD_DISABLE, {}, sizeof(int), &response);
        if (status == NO_ERROR) status = *reinterpret_cast<int32_t*>(response.data());
        if (status == NO_ERROR) mEnabled = enabled;
    }
    return status;
}

status_t AudioEffect::command(uint32_t cmdCode, uint32_t cmdSize, void* cmdData, uint32_t* replySize, void* replyData) {
    if (mProbe) return INVALID_OPERATION;
    if (mStatus != NO_ERROR && mStatus != ALREADY_EXISTS) return mStatus;
    std::unique_lock ul(mLock, std::defer_lock);
    if (cmdCode == EFFECT_CMD_ENABLE || cmdCode == EFFECT_CMD_DISABLE) {
        ul.lock();
        if (mEnabled == (cmdCode == EFFECT_CMD_ENABLE)) return NO_ERROR;
        if (replySize == nullptr || *replySize != sizeof(status_t) || replyData == nullptr) return BAD_VALUE;
    }
    std::vector<uint8_t> data;
    appendToBuffer(cmdData, cmdSize, &data);
    std::vector<uint8_t> response;
    status_t status = handleCommand(this, cmdCode, data, *replySize, &response);
    if (status == NO_ERROR) {
        memcpy(replyData, response.data(), response.size());
        *replySize = response.size();
    }
    if (cmdCode == EFFECT_CMD_ENABLE || cmdCode == EFFECT_CMD_DISABLE) {
        if (status == NO_ERROR) status = *(status_t*)replyData;
        if (status == NO_ERROR) mEnabled = (cmdCode == EFFECT_CMD_ENABLE);
    }
    return status;
}

status_t AudioEffect::setParameter(effect_param_t* param) {
    if (mProbe) return INVALID_OPERATION;
    if (mStatus != NO_ERROR) return (mStatus == ALREADY_EXISTS) ? (status_t)INVALID_OPERATION : mStatus;
    if (param == nullptr || param->psize == 0 || param->vsize == 0) return BAD_VALUE;
    uint32_t psize = ((param->psize - 1) / sizeof(int) + 1) * sizeof(int) + param->vsize;
    std::vector<uint8_t> cmd;
    appendToBuffer(param, sizeof(effect_param_t) + psize, &cmd);
    std::vector<uint8_t> response;
    status_t status = handleCommand(this, EFFECT_CMD_SET_PARAM, cmd, sizeof(int), &response);
    if (response.size() == sizeof(int)) memcpy(&param->status, response.data(), response.size());
    return status;
}

status_t AudioEffect::setParameterDeferred(effect_param_t* param) {
    if (mProbe) return INVALID_OPERATION;
    if (mStatus != NO_ERROR) return (mStatus == ALREADY_EXISTS) ? (status_t)INVALID_OPERATION : mStatus;
    if (param == nullptr || param->psize == 0 || param->vsize == 0) return BAD_VALUE;
    Mutex::Autolock _l(mCblk->lock);
    int psize = ((param->psize - 1) / sizeof(int) + 1) * sizeof(int) + param->vsize;
    int size = ((sizeof(effect_param_t) + psize - 1) / sizeof(int) + 1) * sizeof(int);
    if (mCblk->clientIndex + size > EFFECT_PARAM_BUFFER_SIZE) return NO_MEMORY;
    int* p = (int*)(mCblk->buffer + mCblk->clientIndex);
    *p++ = size;
    memcpy(p, param, sizeof(effect_param_t) + psize);
    mCblk->clientIndex += size;
    return NO_ERROR;
}

status_t AudioEffect::setParameterCommit() {
    if (mProbe) return INVALID_OPERATION;
    if (mStatus != NO_ERROR) return (mStatus == ALREADY_EXISTS) ? (status_t)INVALID_OPERATION : mStatus;
    {
        Mutex::Autolock _l(mCblk->lock);
        if (mCblk->clientIndex == 0) return INVALID_OPERATION;
    }
    std::vector<uint8_t> response;
    return handleCommand(this, EFFECT_CMD_SET_PARAM_COMMIT, {}, 0, &response);
}

status_t AudioEffect::getParameter(effect_param_t* param) {
    if (mProbe) return INVALID_OPERATION;
    if (mStatus != NO_ERROR && mStatus != ALREADY_EXISTS) return mStatus;
    if (param == nullptr || param->psize == 0 || param->vsize == 0) return BAD_VALUE;
    uint32_t psize = sizeof(effect_param_t) + ((param->psize - 1) / sizeof(int) + 1) * sizeof(int) + param->vsize;
    std::vector<uint8_t> cmd;
    appendToBuffer(param, sizeof(effect_param_t) + param->psize, &cmd);
    std::vector<uint8_t> response;
    status_t status = handleCommand(this, EFFECT_CMD_GET_PARAM, cmd, psize, &response);
    memcpy(param, response.data(), response.size());
    return status;
}

// EffectHandle::getConfig: the configuration of the engine
status_t AudioEffect::getConfigs(audio_config_base_t* inputCfg, audio_config_base_t* outputCfg) {
    if (mProbe) return INVALID_OPERATION;
    if (mStatus != NO_ERROR && mStatus != ALREADY_EXISTS) return mStatus;
    if (inputCfg == nullptr || outputCfg == nullptr) return BAD_VALUE;
    std::lock_guard l(gLock);
    auto it = gClients.find(this);
    if (it == gClients.end()) return DEAD_OBJECT;
    const effect_config_t& c = it->second.first->config;
    *inputCfg = {c.inputCfg.samplingRate, static_cast<audio_channel_mask_t>(c.inputCfg.channels), static_cast<audio_format_t>(c.inputCfg.format)};
    *outputCfg = {c.outputCfg.samplingRate, static_cast<audio_channel_mask_t>(c.outputCfg.channels), static_cast<audio_format_t>(c.outputCfg.format)};
    return NO_ERROR;
}

// AudioFlinger: the effects factory; AudioPolicyEffects: no default effects (no audio policy here)
status_t AudioEffect::queryNumberEffects(uint32_t* numEffects) {
    if (numEffects == nullptr) return BAD_VALUE;
    return EffectQueryNumberEffects(numEffects);
}
status_t AudioEffect::queryEffect(uint32_t index, effect_descriptor_t* descriptor) {
    if (descriptor == nullptr) return BAD_VALUE;
    return EffectQueryEffect(index, descriptor);
}
status_t AudioEffect::getEffectDescriptor(const effect_uuid_t* uuid, const effect_uuid_t* type, uint32_t preferredTypeFlag,
                                          effect_descriptor_t* descriptor) {
    return findDescriptor(uuid, type, preferredTypeFlag, descriptor);
}
status_t AudioEffect::queryDefaultPreProcessing(audio_session_t, effect_descriptor_t* descriptors, uint32_t* count) {
    if (descriptors == nullptr || count == nullptr) return BAD_VALUE;
    *count = 0;
    return OK;
}
status_t AudioEffect::newEffectUniqueId(audio_unique_id_t* id) {
    if (id == nullptr) return BAD_VALUE;
    *id = newUniqueId();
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
