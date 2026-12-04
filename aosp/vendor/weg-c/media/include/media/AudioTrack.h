// AudioTrack as ToneGenerator uses it (instead of libaudioclient's, whose other end is audioserver): the process's own
// android.media.AudioTrack, which plays on the desktop's sound server (AudioTrack.cpp). Only TRANSFER_CALLBACK of 16-bit mono PCM.
#pragma once
#include <android/content/AttributionSourceState.h>
#include <binder/IMemory.h>
#include <jni.h>
#include <system/audio.h>
#include <utils/RefBase.h>

#include <memory>
#include <string>

namespace android {

class AudioTrack : public virtual RefBase {
public:
    class Buffer {
        friend AudioTrack;

    public:
        size_t size() const { return mSize; }
        size_t getFrameCount() const { return frameCount; }
        uint8_t* data() const { return ui8; }
        size_t frameCount;

    private:
        size_t mSize;
        union {
            void* raw;
            int16_t* i16;
            uint8_t* ui8;
        };
    };
    class IAudioTrackCallback : public virtual RefBase {
        friend AudioTrack;

    protected:
        virtual size_t onMoreData([[maybe_unused]] const AudioTrack::Buffer& buffer) { return 0; }
        virtual void onUnderrun() {}
        virtual void onLoopEnd([[maybe_unused]] int32_t loopsRemaining) {}
        virtual void onMarker([[maybe_unused]] uint32_t markerPosition) {}
        virtual void onNewPos([[maybe_unused]] uint32_t newPos) {}
        virtual void onBufferEnd() {}
        virtual void onNewIAudioTrack() {}
        virtual void onStreamEnd() {}
        virtual size_t onCanWriteMoreData([[maybe_unused]] const AudioTrack::Buffer& buffer) { return 0; }
        virtual ~IAudioTrackCallback() = default;
    };
    enum transfer_type { TRANSFER_DEFAULT, TRANSFER_CALLBACK };

    explicit AudioTrack(const content::AttributionSourceState& attributionSource);
    status_t set(audio_stream_type_t streamType, uint32_t sampleRate, audio_format_t format, audio_channel_mask_t channelMask,
                 size_t frameCount = 0, audio_output_flags_t flags = AUDIO_OUTPUT_FLAG_NONE,
                 const wp<IAudioTrackCallback>& callback = nullptr, int32_t notificationFrames = 0,
                 const sp<IMemory>& sharedBuffer = 0, bool threadCanCallJava = false,
                 audio_session_t sessionId = AUDIO_SESSION_ALLOCATE, transfer_type transferType = TRANSFER_DEFAULT,
                 const audio_offload_info_t* offloadInfo = nullptr,
                 const content::AttributionSourceState& attributionSource = content::AttributionSourceState(),
                 const audio_attributes_t* pAttributes = nullptr);
    void setCallerName(const std::string&) {}
    status_t start();
    void stop();
    uint32_t getSampleRate() const { return mRate; }
    status_t setVolume(float volume);
    audio_session_t getSessionId() const { return mSession; }

protected:
    virtual ~AudioTrack();

private:
    struct Stream;   // what the callback thread uses: it may outlive this object (released by the callback)

    uint32_t mRate = 0;
    audio_session_t mSession = AUDIO_SESSION_NONE;
    std::shared_ptr<Stream> mStream;
};

}  // namespace android
