// AudioRecord as AudioSource uses it (instead of libaudioclient's, whose other end is audioserver): the process's own
// android.media.AudioRecord, which records from the desktop's sound server (AudioRecord.cpp)
#pragma once
#include <android/content/AttributionSourceState.h>
#include <jni.h>
#include <media/AudioSystem.h>
#include <media/AudioTimestamp.h>
#include <android/media/MicrophoneInfoFw.h>
#include <media/stagefright/foundation/ADebug.h>
#include <system/audio.h>
#include <utils/RefBase.h>

#include <atomic>
#include <thread>
#include <vector>

namespace android {

class AudioRecord : public virtual RefBase {
public:
    class Buffer {
    public:
        Buffer(void* data, size_t size) : mData(data), mSize(size) {}
        size_t size() const { return mSize; }
        uint8_t* data() const { return static_cast<uint8_t*>(mData); }

    private:
        void* mData;
        size_t mSize;
    };
    class IAudioRecordCallback : public virtual RefBase {
    public:
        virtual size_t onMoreData(const Buffer&) { return 0; }
        virtual void onOverrun() {}

    protected:
        virtual ~IAudioRecordCallback() {}
    };
    enum transfer_type { TRANSFER_DEFAULT };

    static status_t getMinFrameCount(size_t* frameCount, uint32_t sampleRate, audio_format_t format, audio_channel_mask_t channelMask);
    AudioRecord(audio_source_t source, uint32_t sampleRate, audio_format_t format, audio_channel_mask_t channelMask,
                const content::AttributionSourceState& client, size_t frameCount, const wp<IAudioRecordCallback>& callback,
                uint32_t notificationFrames, audio_session_t, transfer_type, audio_input_flags_t, const audio_attributes_t* attributes,
                audio_port_handle_t device, audio_microphone_direction_t direction, float fieldDimension);

    void setCallerName(const std::string&) {}
    status_t initCheck() const { return mStatus; }
    status_t start();
    void stop();
    uint32_t channelCount() const { return mChannels; }
    size_t frameSize() const { return 2 * mChannels; }
    uint32_t latency() const { return 0; }   // asked without a timestamp only
    uint32_t getInputFramesLost() const { return 0; }
    status_t getTimestamp(ExtendedTimestamp* timestamp);
    status_t setInputDevice(audio_port_handle_t device);
    DeviceIdVector getRoutedDeviceIds();
    status_t addAudioDeviceCallback(const sp<AudioSystem::AudioDeviceCallback>&) { return OK; }
    status_t removeAudioDeviceCallback(const sp<AudioSystem::AudioDeviceCallback>&) { return OK; }
    status_t getActiveMicrophones(std::vector<media::MicrophoneInfoFw>*) { return OK; }   // none known by their properties: that of the routed device
    status_t setPreferredMicrophoneDirection(audio_microphone_direction_t direction);
    status_t setPreferredMicrophoneFieldDimension(float zoom);
    audio_port_handle_t getPortId();

protected:
    virtual ~AudioRecord();

private:
    void run();
    jint intMethod(const char* name, const char* signature, ...);

    const uint32_t mChannels, mNotificationFrames;
    const wp<IAudioRecordCallback> mCallback;
    status_t mStatus = NO_INIT;
    jobject mRecord = nullptr, mTimestamp = nullptr;
    std::atomic<bool> mRunning{false};
    std::thread mThread;
};

}  // namespace android
