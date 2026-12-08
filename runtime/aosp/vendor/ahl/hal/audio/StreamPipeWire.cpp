#define LOG_TAG "AHAL_StreamPipeWire"
#include <android-base/logging.h>
#include <dlfcn.h>
#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstring>

#include "AppBuses.h"
#include "StreamPipeWire.h"

using aidl::android::hardware::audio::common::SinkMetadata;
using aidl::android::hardware::audio::common::SourceMetadata;
using aidl::android::media::audio::common::AudioDeviceAddress;
using aidl::android::media::audio::common::AudioDeviceType;
using aidl::android::media::audio::common::AudioFormatType;
using aidl::android::media::audio::common::MicrophoneInfo;
using aidl::android::media::audio::common::PcmType;

namespace aidl::android::hardware::audio::core {

namespace {
std::atomic<bool> gInputMuted{false};

// libahl_pipewire, once per process: NULL functions if it is not there (then every stream fails to start, as an ALSA
// stream without its card)
struct PipeWire {
    ahl_pw_open_fn open = nullptr;
    ahl_pw_transfer_fn transfer = nullptr;
    ahl_pw_delay_fn delay = nullptr;
    ahl_pw_period_fn period = nullptr;
    ahl_pw_position_fn position = nullptr;
    ahl_pw_set_active_fn setActive = nullptr;
    ahl_pw_flush_fn flush = nullptr;
    ahl_pw_close_fn close = nullptr;
    PipeWire() {
        void* l = dlopen("libahl_pipewire.so", RTLD_NOW | RTLD_LOCAL);
        if (l == nullptr) { LOG(ERROR) << "libahl_pipewire: " << dlerror(); return; }
        open = reinterpret_cast<ahl_pw_open_fn>(dlsym(l, "ahl_pw_open"));
        transfer = reinterpret_cast<ahl_pw_transfer_fn>(dlsym(l, "ahl_pw_transfer"));
        delay = reinterpret_cast<ahl_pw_delay_fn>(dlsym(l, "ahl_pw_delay"));
        period = reinterpret_cast<ahl_pw_period_fn>(dlsym(l, "ahl_pw_period"));
        position = reinterpret_cast<ahl_pw_position_fn>(dlsym(l, "ahl_pw_position"));
        setActive = reinterpret_cast<ahl_pw_set_active_fn>(dlsym(l, "ahl_pw_set_active"));
        flush = reinterpret_cast<ahl_pw_flush_fn>(dlsym(l, "ahl_pw_flush"));
        close = reinterpret_cast<ahl_pw_close_fn>(dlsym(l, "ahl_pw_close"));
        if (!open || !transfer || !delay || !period || !position || !setActive || !flush || !close) { LOG(ERROR) << "libahl_pipewire incomplete"; open = nullptr; }
    }
};
const PipeWire& pw() {
    static const PipeWire p;
    return p;
}

uint32_t pipeWireFormat(const StreamContext& c) {
    const auto& f = c.getFormat();
    if (f.type != AudioFormatType::PCM) return 0;
    switch (f.pcm) {
        case PcmType::INT_16_BIT: return AHL_PW_S16;
        case PcmType::INT_24_BIT: return AHL_PW_S24_PACKED;
        case PcmType::INT_32_BIT: return AHL_PW_S32;
        case PcmType::FLOAT_32_BIT: return AHL_PW_F32;
        default: return 0;
    }
}

uint32_t bytesPerSample(uint32_t format) {
    return format == AHL_PW_S16 ? 2 : format == AHL_PW_S24_PACKED ? 3 : 4;
}
}  // namespace

int32_t soundServerPeriodFrames(int32_t sampleRateHz) {
    uint32_t frames = 0;
    if (pw().open == nullptr || sampleRateHz <= 0 || pw().period(static_cast<uint32_t>(sampleRateHz), &frames) != 0) return 0;
    return static_cast<int32_t>(frames);
}

void setInputMuted(bool muted) {
    gInputMuted.store(muted);
}

StreamPipeWire::StreamPipeWire(StreamContext* context, const Metadata& metadata)
    : StreamCommonImpl(context, metadata),
      mIsInput(isInput(metadata)),
      mSampleRate(getContext().getSampleRate()),
      mFormat(pipeWireFormat(getContext())),
      mChannels(static_cast<uint32_t>(getContext().getFrameSize()) / bytesPerSample(mFormat)),
      mBufferSizeFrames(getContext().getBufferSizeInFrames()) {}

StreamPipeWire::~StreamPipeWire() {
    cleanupWorker();
}

::android::status_t StreamPipeWire::init(DriverCallbackInterface*) {
    return mFormat != 0 ? ::android::OK : ::android::BAD_VALUE;
}

::android::status_t StreamPipeWire::drain(StreamDescriptor::DrainMode) {
    // the data written is played by the sound server; the stream's buffer is small (one HAL buffer), as an ALSA stream's
    return ::android::OK;
}

::android::status_t StreamPipeWire::flush() {
    if (mStream != nullptr) pw().flush(mStream);
    return ::android::OK;
}

::android::status_t StreamPipeWire::pause() {
    if (mStream != nullptr) pw().setActive(mStream, 0);
    return ::android::OK;
}

::android::status_t StreamPipeWire::standby() {
    shutdown();
    return ::android::OK;
}

::android::status_t StreamPipeWire::start() {
    if (mStream != nullptr) return pw().setActive(mStream, 1) == 0 ? ::android::OK : ::android::NO_INIT;
    if (pw().open == nullptr) return ::android::NO_INIT;
    // on an app bus: the node of the app the broker routes there, "UID:PACKAGE"
    std::string app;
    for (const auto& d : getConnectedDevices()) {
        if (d.type.type != AudioDeviceType::OUT_BUS || d.address.getTag() != AudioDeviceAddress::Tag::id) continue;
        if (const int32_t uid = ahl::appOfBus(d.address.get<AudioDeviceAddress::Tag::id>()); uid >= 0) {
            app = std::to_string(uid) + ":" + ahl::packageOfUid(uid);
        }
    }
    mStream = pw().open(mIsInput, mSampleRate, mChannels, mFormat, static_cast<uint32_t>(mBufferSizeFrames),
                        mIsInput ? "Android input" : "Android output", app.empty() ? nullptr : app.c_str());
    if (mStream == nullptr) {
        LOG(ERROR) << __func__ << ": no stream of the sound server";
        return ::android::NO_INIT;
    }
    return ::android::OK;
}

::android::status_t StreamPipeWire::transfer(void* buffer, size_t frameCount, size_t* actualFrameCount,
                                             int32_t* latencyMs) {
    if (mStream == nullptr) return ::android::NO_INIT;
    int32_t n = pw().transfer(mStream, buffer, static_cast<uint32_t>(frameCount));
    if (n < 0) {
        LOG(ERROR) << __func__ << ": " << strerror(-n);
        return ::android::INVALID_OPERATION;
    }
    *actualFrameCount = static_cast<size_t>(n);
    if (mIsInput && gInputMuted.load()) memset(buffer, 0, static_cast<size_t>(n) * getContext().getFrameSize());
    *latencyMs = static_cast<int32_t>(pw().delay(mStream) * 1000 / mSampleRate);
    return ::android::OK;
}

// as StreamAlsa's: the position at the device (playback: presented, capture: captured) and its time, from the sound server's
// clock (its graph's last cycle and its delay to the device) instead of the frames transferred at the time of the reply
::android::status_t StreamPipeWire::refinePosition(StreamDescriptor::Position* position) {
    if (mStream == nullptr) return ::android::NO_INIT;
    int64_t pending = 0, nowNs = 0;
    if (pw().position(mStream, &pending, &nowNs) != 0) return ::android::INVALID_OPERATION;
    position->frames = mIsInput ? position->frames + pending : std::max<int64_t>(position->frames - pending, 0);
    position->timeNs = nowNs;
    return ::android::OK;
}

void StreamPipeWire::shutdown() {
    if (mStream != nullptr) {
        pw().close(mStream);
        mStream = nullptr;
    }
}

StreamInPipeWire::StreamInPipeWire(StreamContext&& context, const SinkMetadata& sinkMetadata,
                                   const std::vector<MicrophoneInfo>& microphones)
    : StreamIn(std::move(context), microphones), StreamPipeWire(&mContextInstance, sinkMetadata) {}

StreamOutPipeWire::StreamOutPipeWire(StreamContext&& context, const SourceMetadata& sourceMetadata,
                                     const std::optional<::aidl::android::media::audio::common::AudioOffloadInfo>& offloadInfo)
    : StreamOut(std::move(context), offloadInfo), StreamPipeWire(&mContextInstance, sourceMetadata) {}

}  // namespace aidl::android::hardware::audio::core
