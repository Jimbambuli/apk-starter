/*
 * The primary module of the audio HAL on the desktop's sound server: the reference HAL's ModulePrimary
 * (default/ModulePrimary.cpp) with PipeWire streams where it has its primary (ALSA) streams. Its telephony, MMAP and
 * offload are the reference HAL's stubs, as on Cuttlefish.
 * On top of the primary configuration: the app buses (AppBuses.h), each an attached bus device with a mix port of its own.
 */
#pragma once

#include "core-impl/Module.h"

namespace aidl::android::hardware::audio::core {

class ModulePipeWire final : public Module {
  public:
    explicit ModulePipeWire(std::unique_ptr<Configuration>&& config)
        : Module(Type::DEFAULT, withAppBuses(std::move(config))) {}

  protected:
    ndk::ScopedAStatus getTelephony(std::shared_ptr<ITelephony>* _aidl_return) override;
    ndk::ScopedAStatus setMicMute(bool in_mute) override;
    ndk::ScopedAStatus calculateBufferSizeFrames(
            const ::aidl::android::media::audio::common::AudioFormatDescription& format, int32_t latencyMs,
            int32_t sampleRateHz, int32_t* bufferSizeFrames) override;
    ndk::ScopedAStatus createInputStream(
            StreamContext&& context, const ::aidl::android::hardware::audio::common::SinkMetadata& sinkMetadata,
            const std::vector<::aidl::android::media::audio::common::MicrophoneInfo>& microphones,
            std::shared_ptr<StreamIn>* result) override;
    ndk::ScopedAStatus createOutputStream(
            StreamContext&& context, const ::aidl::android::hardware::audio::common::SourceMetadata& sourceMetadata,
            const std::optional<::aidl::android::media::audio::common::AudioOffloadInfo>& offloadInfo,
            std::shared_ptr<StreamOut>* result) override;
    ndk::ScopedAStatus createMmapBuffer(const ::aidl::android::media::audio::common::AudioPortConfig& portConfig,
                                       int32_t bufferSizeFrames, int32_t frameSizeBytes,
                                       MmapBufferDescriptor* desc) override;
    int32_t getNominalLatencyMs(const ::aidl::android::media::audio::common::AudioPortConfig& portConfig) override;
    ndk::ScopedAStatus setVendorParameters(const std::vector<VendorParameter>& in_parameters, bool in_async) override;

  private:
    static std::unique_ptr<Configuration> withAppBuses(std::unique_ptr<Configuration>&& config);

    ChildInterface<ITelephony> mTelephony;
};

}  // namespace aidl::android::hardware::audio::core
