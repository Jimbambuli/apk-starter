// Parameters of the components (Codec2's C2ComponentInterface), as AOSP's software components have them
#pragma once
#include <C2PlatformSupport.h>
#include <SimpleC2Interface.h>

#include "wegc_codec.h"

namespace wegc {

class Interface : public android::SimpleInterface<void>::BaseParams {
public:
    Interface(const std::shared_ptr<C2ReflectorHelper>& helper, const wegc_codec_desc& desc);

    const wegc_codec_desc& desc;
    bool video() const { return desc.video; }
    bool encoder() const { return desc.encoder; }
    // the configuration of the codec; the lock is held
    wegc_codec_config settings() const;

    std::shared_ptr<C2StreamPictureSizeInfo::output> mSize;             // video decoders
    std::shared_ptr<C2StreamColorAspectsInfo::output> mColorAspects;
    std::shared_ptr<C2StreamPixelFormatInfo::output> mPixelFormat;
    std::shared_ptr<C2StreamPictureSizeInfo::input> mInputSize;         // video encoders
    std::shared_ptr<C2StreamRequestSyncFrameTuning::output> mRequestSync;
    std::shared_ptr<C2StreamBitrateInfo::output> mBitrate;              // encoders
    std::shared_ptr<C2StreamSampleRateInfo::output> mSampleRate;        // audio decoders
    std::shared_ptr<C2StreamChannelCountInfo::output> mChannels;
    std::shared_ptr<C2StreamPcmEncodingInfo::output> mPcmEncoding;
    std::shared_ptr<C2StreamSampleRateInfo::input> mInputSampleRate;    // audio encoders
    std::shared_ptr<C2StreamChannelCountInfo::input> mInputChannels;
    std::shared_ptr<C2StreamPcmEncodingInfo::input> mInputPcmEncoding;

private:
    void profiles();
    void videoDecoder(const std::shared_ptr<C2ReflectorHelper>& helper);
    void videoEncoder();
    void audioDecoder();
    void audioEncoder();

    std::shared_ptr<C2StreamProfileLevelInfo::input> mProfileLevel;
    std::shared_ptr<C2StreamProfileLevelInfo::output> mOutputProfileLevel;
    std::shared_ptr<C2StreamMaxPictureSizeTuning::output> mMaxSize;
    std::shared_ptr<C2StreamMaxBufferSizeInfo::input> mMaxInputSize;
    std::shared_ptr<C2StreamColorInfo::output> mColorInfo;
    std::shared_ptr<C2StreamColorAspectsInfo::input> mCodedColorAspects;
    std::shared_ptr<C2StreamColorAspectsTuning::output> mDefaultColorAspects;
    std::shared_ptr<C2StreamUsageTuning::input> mUsage;
    std::shared_ptr<C2StreamFrameRateInfo::output> mFrameRate;
    std::shared_ptr<C2StreamBitrateModeTuning::output> mBitrateMode;
    std::shared_ptr<C2StreamIntraRefreshTuning::output> mIntraRefresh;
    std::shared_ptr<C2StreamQualityTuning::output> mQuality;
    std::shared_ptr<C2StreamSyncFrameIntervalTuning::output> mSyncFramePeriod;
    std::shared_ptr<C2StreamColorAspectsInfo::input> mInputColorAspects;
    std::shared_ptr<C2StreamColorAspectsInfo::output> mOutputColorAspects;
    std::shared_ptr<C2StreamBitrateInfo::input> mInputBitrate;
    std::shared_ptr<C2StreamAacFormatInfo::input> mAacFormat;
};

}  // namespace wegc
