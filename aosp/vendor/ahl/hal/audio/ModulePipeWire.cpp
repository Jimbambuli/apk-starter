#define LOG_TAG "AHAL_ModulePipeWire"
#include <android-base/logging.h>
#include <cutils/ashmem.h>
#include <Utils.h>

#include "ModulePipeWire.h"
#include "StreamPipeWire.h"
#include "core-impl/StreamMmapStub.h"
#include "core-impl/StreamOffloadStub.h"
#include "core-impl/Telephony.h"

using aidl::android::hardware::audio::common::areAllBitPositionFlagsSet;
using aidl::android::hardware::audio::common::hasMmapFlag;
using aidl::android::hardware::audio::common::SinkMetadata;
using aidl::android::hardware::audio::common::SourceMetadata;
using aidl::android::media::audio::common::AudioFormatDescription;
using aidl::android::media::audio::common::AudioFormatType;
using aidl::android::media::audio::common::AudioIoFlags;
using aidl::android::media::audio::common::AudioOffloadInfo;
using aidl::android::media::audio::common::AudioOutputFlags;
using aidl::android::media::audio::common::AudioPortConfig;
using aidl::android::media::audio::common::AudioPortExt;
using aidl::android::media::audio::common::MicrophoneInfo;

namespace aidl::android::hardware::audio::core {

// as ModulePrimary
ndk::ScopedAStatus ModulePipeWire::getTelephony(std::shared_ptr<ITelephony>* _aidl_return) {
    if (!mTelephony) mTelephony = ndk::SharedRefBase::make<Telephony>();
    *_aidl_return = mTelephony.getInstance();
    return ndk::ScopedAStatus::ok();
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

// as ModulePrimary (85 ms: 4096 frames at 48 kHz, what passes CTS on a virtual device)
int32_t ModulePipeWire::getNominalLatencyMs(const AudioPortConfig& portConfig) {
    static constexpr int32_t kLowLatencyMs = 10;
    static constexpr int32_t kStandardLatencyMs = 85;
    return hasMmapFlag(portConfig.flags.value()) ? kLowLatencyMs : kStandardLatencyMs;
}

}  // namespace aidl::android::hardware::audio::core
