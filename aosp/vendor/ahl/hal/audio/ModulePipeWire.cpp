#define LOG_TAG "AHAL_ModulePipeWire"
#include <android-base/logging.h>
#include <cutils/ashmem.h>
#include <Utils.h>

#include <aidl/android/media/audio/common/Int.h>

#include "AppBuses.h"
#include "HalAdapterVendorExtension.h"
#include "ModulePipeWire.h"
#include "StreamPipeWire.h"
#include "core-impl/StreamMmapStub.h"
#include "core-impl/StreamOffloadStub.h"
#include "core-impl/Telephony.h"

using aidl::android::hardware::audio::common::areAllBitPositionFlagsSet;
using aidl::android::hardware::audio::common::hasMmapFlag;
using aidl::android::hardware::audio::common::SinkMetadata;
using aidl::android::hardware::audio::common::SourceMetadata;
using aidl::android::media::audio::common::AudioDeviceAddress;
using aidl::android::media::audio::common::AudioDeviceType;
using aidl::android::media::audio::common::AudioFormatDescription;
using aidl::android::media::audio::common::AudioFormatType;
using aidl::android::media::audio::common::AudioIoFlags;
using aidl::android::media::audio::common::AudioOffloadInfo;
using aidl::android::media::audio::common::AudioOutputFlags;
using aidl::android::media::audio::common::AudioPort;
using aidl::android::media::audio::common::AudioPortConfig;
using aidl::android::media::audio::common::AudioPortDeviceExt;
using aidl::android::media::audio::common::AudioPortExt;
using aidl::android::media::audio::common::AudioPortMixExt;
using aidl::android::media::audio::common::Int;
using aidl::android::media::audio::common::MicrophoneInfo;

namespace aidl::android::hardware::audio::core {

// as ModulePrimary
ndk::ScopedAStatus ModulePipeWire::getTelephony(std::shared_ptr<ITelephony>* _aidl_return) {
    if (!mTelephony) mTelephony = ndk::SharedRefBase::make<Telephony>();
    *_aidl_return = mTelephony.getInstance();
    return ndk::ScopedAStatus::ok();
}

// the reference HAL keeps the state only; the input streams record silence while it is set (on a device the codec's
// capture switch does that, default/alsa/Mixer's setMicMute)
ndk::ScopedAStatus ModulePipeWire::setMicMute(bool in_mute) {
    setInputMuted(in_mute);
    return Module::setMicMute(in_mute);
}

// as ModulePrimary
ndk::ScopedAStatus ModulePipeWire::calculateBufferSizeFrames(const AudioFormatDescription& format, int32_t latencyMs,
                                                             int32_t sampleRateHz, int32_t* bufferSizeFrames) {
    if (format.type != AudioFormatType::PCM && StreamOffloadStub::getSupportedEncodings().count(format.encoding)) {
        *bufferSizeFrames = sampleRateHz / 2;   // 1/2 of a second
        return ndk::ScopedAStatus::ok();
    }
    return Module::calculateBufferSizeFrames(format, latencyMs, sampleRateHz, bufferSizeFrames);
}

ndk::ScopedAStatus ModulePipeWire::createInputStream(StreamContext&& context, const SinkMetadata& sinkMetadata,
                                                     const std::vector<MicrophoneInfo>& microphones,
                                                     std::shared_ptr<StreamIn>* result) {
    if (context.isMmap()) {
        return createStreamInstance<StreamInMmapStub>(result, std::move(context), sinkMetadata, microphones);
    }
    return createStreamInstance<StreamInPipeWire>(result, std::move(context), sinkMetadata, microphones);
}

ndk::ScopedAStatus ModulePipeWire::createOutputStream(StreamContext&& context, const SourceMetadata& sourceMetadata,
                                                      const std::optional<AudioOffloadInfo>& offloadInfo,
                                                      std::shared_ptr<StreamOut>* result) {
    if (context.isMmap()) {
        return createStreamInstance<StreamOutMmapStub>(result, std::move(context), sourceMetadata, offloadInfo);
    } else if (areAllBitPositionFlagsSet(context.getFlags().get<AudioIoFlags::output>(),
                                         {AudioOutputFlags::COMPRESS_OFFLOAD, AudioOutputFlags::NON_BLOCKING})) {
        return createStreamInstance<StreamOutOffloadStub>(result, std::move(context), sourceMetadata, offloadInfo);
    }
    return createStreamInstance<StreamOutPipeWire>(result, std::move(context), sourceMetadata, offloadInfo);
}

// as ModulePrimary: the MMAP streams are the reference HAL's stubs
ndk::ScopedAStatus ModulePipeWire::createMmapBuffer(const AudioPortConfig& portConfig, int32_t bufferSizeFrames,
                                                    int32_t frameSizeBytes, MmapBufferDescriptor* desc) {
    const size_t bufferSizeBytes = static_cast<size_t>(bufferSizeFrames) * frameSizeBytes;
    const std::string regionName =
            std::string("mmap-sim-o-") + std::to_string(portConfig.ext.get<AudioPortExt::Tag::mix>().handle);
    int fd = ashmem_create_region(regionName.c_str(), bufferSizeBytes);
    if (fd < 0) {
        PLOG(ERROR) << __func__ << ": failed to create shared memory region of " << bufferSizeBytes << " bytes";
        return ndk::ScopedAStatus::fromExceptionCode(EX_ILLEGAL_STATE);
    }
    desc->sharedMemory.fd = ndk::ScopedFileDescriptor(fd);
    desc->sharedMemory.size = bufferSizeBytes;
    desc->burstSizeFrames = bufferSizeFrames / 4;
    desc->flags = 1 << MmapBufferDescriptor::FLAG_INDEX_APPLICATION_SHAREABLE;
    return ndk::ScopedAStatus::ok();
}

// The period of a stream: the buffer AudioFlinger's mixer writes per cycle, and with it the step of an AudioTrack's position.
// ModulePrimary takes 85 ms for a virtual device without a clock of its own; here the sound server paces the stream (its
// transfer waits for the graph), as a sound card does, so the period is that of a hardware output: 20 ms, AudioFlinger's
// normal sink buffer (kMinNormalSinkBufferSizeMs), which Module rounds to 1024 frames at 44.1 and 48 kHz, PipeWire's
// default quantum. With 85 ms (4096 frames) an app's audio clock advanced in steps of 170 to 210 ms.
int32_t ModulePipeWire::getNominalLatencyMs(const AudioPortConfig& portConfig) {
    static constexpr int32_t kLowLatencyMs = 10;
    static constexpr int32_t kStandardLatencyMs = 20;
    return hasMmapFlag(portConfig.flags.value()) ? kLowLatencyMs : kStandardLatencyMs;
}

// The app buses as Automotive's configurations declare theirs: per bus a mix port with the primary output's PCM
// profiles, an attached OUT_BUS device (no connection: attached, AudioPolicyConfig::loadFromAidl) with the address
// "bus<i>" and the same profiles, and the route between them. Audio policy opens one output per bus at its start.
std::unique_ptr<Module::Configuration> ModulePipeWire::withAppBuses(std::unique_ptr<Configuration>&& config) {
    if (config == nullptr) return std::move(config);
    Configuration& c = *config;
    std::vector<::aidl::android::media::audio::common::AudioProfile> profiles;
    for (const auto& p : c.ports) {
        if (p.name == "primary output") profiles = p.profiles;
    }
    for (int32_t i = 0; i < ahl::kAppBusCount; ++i) {
        const std::string address = ahl::appBusAddress(i);
        AudioPort mix;
        mix.id = c.nextPortId++;
        mix.name = address + " output";
        mix.profiles = profiles;
        mix.flags = AudioIoFlags::make<AudioIoFlags::Tag::output>(0);
        mix.ext = AudioPortExt::make<AudioPortExt::Tag::mix>(AudioPortMixExt{});
        AudioPort bus;
        bus.id = c.nextPortId++;
        bus.name = address;
        bus.profiles = profiles;
        bus.flags = AudioIoFlags::make<AudioIoFlags::Tag::output>(0);
        AudioPortDeviceExt deviceExt;
        deviceExt.device.type.type = AudioDeviceType::OUT_BUS;
        deviceExt.device.address = AudioDeviceAddress::make<AudioDeviceAddress::Tag::id>(address);
        bus.ext = AudioPortExt::make<AudioPortExt::Tag::device>(deviceExt);
        AudioRoute route;
        route.sourcePortIds = {mix.id};
        route.sinkPortId = bus.id;
        c.ports.push_back(std::move(mix));
        c.ports.push_back(std::move(bus));
        c.routes.push_back(std::move(route));
    }
    return std::move(config);
}

// "ahl.app.<bus>" (HalAdapterVendorExtension): the app the broker routes to the bus now; the others as Module has them
ndk::ScopedAStatus ModulePipeWire::setVendorParameters(const std::vector<VendorParameter>& in_parameters,
                                                       bool in_async) {
    constexpr std::string_view kPrefix = ahl::HalAdapterVendorExtension::kAppParameterPrefix;
    std::vector<VendorParameter> others;
    for (const auto& p : in_parameters) {
        if (p.id.compare(0, kPrefix.size(), kPrefix) != 0) {
            others.push_back(p);
            continue;
        }
        std::optional<Int> uid;
        if (p.ext.getParcelable(&uid) != STATUS_OK || !uid.has_value()) {
            return ndk::ScopedAStatus::fromExceptionCode(EX_ILLEGAL_ARGUMENT);
        }
        ahl::setAppOfBus(p.id.substr(kPrefix.size()), uid->value);
        LOG(INFO) << __func__ << ": " << p.id.substr(kPrefix.size()) << " is app uid " << uid->value;
    }
    return others.empty() ? ndk::ScopedAStatus::ok() : Module::setVendorParameters(others, in_async);
}

}  // namespace aidl::android::hardware::audio::core
