/*
 * Streams of the audio HAL on the desktop's sound server (PipeWire), in the place of the reference HAL's ALSA streams
 * (default/alsa/StreamAlsa): the same DriverInterface of StreamCommonImpl, the I/O through libahl_pipewire.
 */
#pragma once

#include "core-impl/Stream.h"
#include "pipewire.h"

namespace aidl::android::hardware::audio::core {

// the sound server's period in frames at sampleRateHz, 0 if it is not reached
int32_t soundServerPeriodFrames(int32_t sampleRateHz);

// the module's microphone mute (IModule::setMicMute): input streams deliver silence while it is set
void setInputMuted(bool muted);

class StreamPipeWire : public StreamCommonImpl {
  public:
    StreamPipeWire(StreamContext* context, const Metadata& metadata);
    ~StreamPipeWire();

    // Methods of 'DriverInterface'.
    ::android::status_t init(DriverCallbackInterface* callback) override;
    ::android::status_t drain(StreamDescriptor::DrainMode) override;
    ::android::status_t flush() override;
    ::android::status_t pause() override;
    ::android::status_t standby() override;
    ::android::status_t start() override;
    ::android::status_t transfer(void* buffer, size_t frameCount, size_t* actualFrameCount,
                                 int32_t* latencyMs) override;
    ::android::status_t refinePosition(StreamDescriptor::Position* position) override;
    void shutdown() override;

  private:
    const bool mIsInput;
    const uint32_t mSampleRate;
    const uint32_t mFormat;   // AHL_PW_*, 0 if not PCM the sound server takes
    const uint32_t mChannels;
    const size_t mBufferSizeFrames;
    ahl_pw_stream* mStream = nullptr;   // only used on the worker thread
};

class StreamInPipeWire final : public StreamIn, public StreamPipeWire {
  public:
    friend class ndk::SharedRefBase;
    StreamInPipeWire(StreamContext&& context,
                     const ::aidl::android::hardware::audio::common::SinkMetadata& sinkMetadata,
                     const std::vector<::aidl::android::media::audio::common::MicrophoneInfo>& microphones);

  private:
    void onClose(StreamDescriptor::State) override { defaultOnClose(); }
};

class StreamOutPipeWire final : public StreamOut, public StreamPipeWire {
  public:
    friend class ndk::SharedRefBase;
    StreamOutPipeWire(StreamContext&& context,
                      const ::aidl::android::hardware::audio::common::SourceMetadata& sourceMetadata,
                      const std::optional<::aidl::android::media::audio::common::AudioOffloadInfo>& offloadInfo);

  private:
    void onClose(StreamDescriptor::State) override { defaultOnClose(); }
};

}  // namespace aidl::android::hardware::audio::core
