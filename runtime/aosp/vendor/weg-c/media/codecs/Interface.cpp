#define LOG_TAG "wegc-codecs"
#include "Interface.h"

#include <media/stagefright/foundation/MediaDefs.h>
#include <string.h>

using namespace android;

namespace wegc {

namespace {

template <typename T>
using C2P = C2InterfaceHelper::C2P<T>;

constexpr uint32_t kMaxPicture = 8192;
constexpr size_t kMinInputBufferSize = 2 * 1024 * 1024;

// pictures a component may hold back (B pictures)
uint32_t outputDelay(const wegc_codec_desc& d) { return strstr(d.mime, "avc") || strstr(d.mime, "hevc") ? 16 : 2; }

template <typename T, typename P>
C2R sizeSetter(bool, const C2P<P>& old, C2P<P>& me) {
    C2R res = C2R::Ok();
    if (!me.F(me.v.width).supportsAtAll(me.v.width)) {
        res = res.plus(C2SettingResultBuilder::BadValue(me.F(me.v.width)));
        me.set().width = old.v.width;
    }
    if (!me.F(me.v.height).supportsAtAll(me.v.height)) {
        res = res.plus(C2SettingResultBuilder::BadValue(me.F(me.v.height)));
        me.set().height = old.v.height;
    }
    return res;
}

C2R maxSizeSetter(bool, C2P<C2StreamMaxPictureSizeTuning::output>& me, const C2P<C2StreamPictureSizeInfo::output>& size) {
    me.set().width = c2_min(c2_max(me.v.width, size.v.width), kMaxPicture);
    me.set().height = c2_min(c2_max(me.v.height, size.v.height), kMaxPicture);
    return C2R::Ok();
}

C2R maxInputSizeSetter(bool, C2P<C2StreamMaxBufferSizeInfo::input>& me, const C2P<C2StreamMaxPictureSizeTuning::output>& max) {
    me.set().value = c2_max(((max.v.width + 63) / 64) * ((max.v.height + 63) / 64) * 3072, kMinInputBufferSize);
    return C2R::Ok();
}

template <typename P>
C2R aspectsSetter(bool, C2P<P>& me) {
    if (me.v.range > C2Color::RANGE_OTHER) me.set().range = C2Color::RANGE_OTHER;
    if (me.v.primaries > C2Color::PRIMARIES_OTHER) me.set().primaries = C2Color::PRIMARIES_OTHER;
    if (me.v.transfer > C2Color::TRANSFER_OTHER) me.set().transfer = C2Color::TRANSFER_OTHER;
    if (me.v.matrix > C2Color::MATRIX_OTHER) me.set().matrix = C2Color::MATRIX_OTHER;
    return C2R::Ok();
}

// the stream's, else the default
C2R mergedAspectsSetter(bool, C2P<C2StreamColorAspectsInfo::output>& me, const C2P<C2StreamColorAspectsTuning::output>& def,
                        const C2P<C2StreamColorAspectsInfo::input>& coded) {
    me.set().range = coded.v.range == C2Color::RANGE_UNSPECIFIED ? def.v.range : coded.v.range;
    me.set().primaries = coded.v.primaries == C2Color::PRIMARIES_UNSPECIFIED ? def.v.primaries : coded.v.primaries;
    me.set().transfer = coded.v.transfer == C2Color::TRANSFER_UNSPECIFIED ? def.v.transfer : coded.v.transfer;
    me.set().matrix = coded.v.matrix == C2Color::MATRIX_UNSPECIFIED ? def.v.matrix : coded.v.matrix;
    return C2R::Ok();
}

C2R codedAspectsSetter(bool, C2P<C2StreamColorAspectsInfo::output>& me, const C2P<C2StreamColorAspectsInfo::input>& in) {
    me.set().range = in.v.range;
    me.set().primaries = in.v.primaries;
    me.set().transfer = in.v.transfer;
    me.set().matrix = in.v.matrix;
    return C2R::Ok();
}

C2R intraRefreshSetter(bool, C2P<C2StreamIntraRefreshTuning::output>& me) {   // as AOSP's
    if (me.v.period < 1) {
        me.set().mode = C2Config::INTRA_REFRESH_DISABLED;
        me.set().period = 0;
    } else {
        me.set().mode = C2Config::INTRA_REFRESH_ARBITRARY;
    }
    return C2R::Ok();
}

// the level asked for (0: none, or too low for the pictures): level_idc of C2Config::LEVEL_AVC_1 on, with MaxFS and MaxMBPS of table A-1
int avcLevel(C2Config::level_t asked, int width, int height, float fps) {
    static const int table[][3] = {{10, 99, 1485}, {9, 99, 1485}, {11, 396, 3000}, {12, 396, 6000}, {13, 396, 11880}, {20, 396, 11880}, {21, 792, 19800},
            {22, 1620, 20250}, {30, 1620, 40500}, {31, 3600, 108000}, {32, 5120, 216000}, {40, 8192, 245760}, {41, 8192, 245760}, {42, 8704, 522240},
            {50, 22080, 589824}, {51, 36864, 983040}};   // 5.2 is the default, which nobody asked for
    const size_t i = static_cast<size_t>(asked) - C2Config::LEVEL_AVC_1;
    if (i >= sizeof table / sizeof *table) return 0;
    const int blocks = (width + 15) / 16 * ((height + 15) / 16);
    return blocks <= table[i][1] && blocks * fps <= table[i][2] ? table[i][0] : 0;
}

template <typename P>
C2R profileSetter(bool, const C2P<P>& old, C2P<P>& me) {
    if (!me.F(me.v.profile).supportsAtAll(me.v.profile)) me.set().profile = old.v.profile;
    if (!me.F(me.v.level).supportsAtAll(me.v.level)) me.set().level = old.v.level;
    return C2R::Ok();
}

struct Profiles {
    const char* mime;
    std::vector<C2Config::profile_t> decode, encode;
    C2Config::level_t first, last;   // the levels of a codec are numbered in order
};

const Profiles* profilesOf(const char* mime) {
    static const std::vector<Profiles> all = {
            {"video/avc",
             {C2Config::PROFILE_AVC_CONSTRAINED_BASELINE, C2Config::PROFILE_AVC_BASELINE, C2Config::PROFILE_AVC_MAIN, C2Config::PROFILE_AVC_CONSTRAINED_HIGH,
              C2Config::PROFILE_AVC_PROGRESSIVE_HIGH, C2Config::PROFILE_AVC_HIGH},
             {C2Config::PROFILE_AVC_CONSTRAINED_BASELINE, C2Config::PROFILE_AVC_BASELINE, C2Config::PROFILE_AVC_MAIN, C2Config::PROFILE_AVC_HIGH}, C2Config::LEVEL_AVC_1, C2Config::LEVEL_AVC_5_2},
            {"video/hevc", {C2Config::PROFILE_HEVC_MAIN, C2Config::PROFILE_HEVC_MAIN_STILL, C2Config::PROFILE_HEVC_MAIN_10}, {C2Config::PROFILE_HEVC_MAIN}, C2Config::LEVEL_HEVC_MAIN_1, C2Config::LEVEL_HEVC_MAIN_5_2},
            {"video/x-vnd.on2.vp9", {C2Config::PROFILE_VP9_0, C2Config::PROFILE_VP9_2}, {C2Config::PROFILE_VP9_0}, C2Config::LEVEL_VP9_1, C2Config::LEVEL_VP9_5_2},
            {"video/av01", {C2Config::PROFILE_AV1_0}, {}, C2Config::LEVEL_AV1_2, C2Config::LEVEL_AV1_5_3},
            {"video/mp4v-es", {C2Config::PROFILE_MP4V_SIMPLE}, {C2Config::PROFILE_MP4V_SIMPLE}, C2Config::LEVEL_MP4V_0, C2Config::LEVEL_MP4V_5},
            {"video/3gpp", {C2Config::PROFILE_H263_BASELINE}, {}, C2Config::LEVEL_H263_10, C2Config::LEVEL_H263_70},
            {"audio/mp4a-latm", {C2Config::PROFILE_AAC_LC, C2Config::PROFILE_AAC_HE, C2Config::PROFILE_AAC_HE_PS}, {C2Config::PROFILE_AAC_LC}, C2Config::LEVEL_UNUSED, C2Config::LEVEL_UNUSED},
    };
    for (const Profiles& p : all)
        if (strcmp(p.mime, mime) == 0) return &p;
    return nullptr;
}

int isoRange(C2Color::range_t r) { return r == C2Color::RANGE_FULL ? 1 : r == C2Color::RANGE_LIMITED ? 0 : -1; }
int isoPrimaries(C2Color::primaries_t p) {
    switch (p) {
        case C2Color::PRIMARIES_BT709: return 1;
        case C2Color::PRIMARIES_BT601_625: return 5;
        case C2Color::PRIMARIES_BT601_525: return 6;
        case C2Color::PRIMARIES_BT2020: return 9;
        default: return -1;
    }
}
int isoTransfer(C2Color::transfer_t t) {
    switch (t) {
        case C2Color::TRANSFER_170M: return 6;
        case C2Color::TRANSFER_LINEAR: return 8;
        case C2Color::TRANSFER_SRGB: return 13;
        case C2Color::TRANSFER_ST2084: return 16;
        case C2Color::TRANSFER_HLG: return 18;
        default: return -1;
    }
}
int isoMatrix(C2Color::matrix_t m) {
    switch (m) {
        case C2Color::MATRIX_BT709: return 1;
        case C2Color::MATRIX_BT601: return 6;
        case C2Color::MATRIX_BT2020: return 9;
        default: return -1;
    }
}

}  // namespace

// C2F and C2R of C2InterfaceHelper
Interface::Interface(const std::shared_ptr<C2ReflectorHelper>& helper, const wegc_codec_desc& d)
      : BaseParams(helper, d.name, d.encoder ? C2Component::KIND_ENCODER : C2Component::KIND_DECODER,
                   d.video ? C2Component::DOMAIN_VIDEO : C2Component::DOMAIN_AUDIO, d.mime),
        desc(d) {
    noPrivateBuffers();
    noInputReferences();
    noOutputReferences();
    noInputLatency();
    noTimeStretch();
    setDerivedInstance(this);
    addParameter(DefineParam(mAttrib, C2_PARAMKEY_COMPONENT_ATTRIBUTES)
                         .withConstValue(new C2ComponentAttributesSetting(C2Component::ATTRIB_IS_TEMPORAL))
                         .build());
    if (d.video && d.encoder) videoEncoder();
    else if (d.video) videoDecoder(helper);
    else if (d.encoder) audioEncoder();
    else audioDecoder();
    profiles();
}

void Interface::profiles() {
    const Profiles* p = profilesOf(desc.mime);
    if (p == nullptr) return;
    std::vector<uint32_t> levels;
    for (uint32_t l = p->first; l <= static_cast<uint32_t>(p->last); l++) levels.push_back(l);
    std::vector<uint32_t> names;
    for (C2Config::profile_t x : encoder() ? p->encode : p->decode) names.push_back(x);
    if (names.empty()) return;
    if (encoder()) {
        addParameter(DefineParam(mOutputProfileLevel, C2_PARAMKEY_PROFILE_LEVEL)
                             .withDefault(new C2StreamProfileLevelInfo::output(0u, C2Config::profile_t(names[0]), p->last))
                             .withFields({C2F(mOutputProfileLevel, profile).oneOf(names), C2F(mOutputProfileLevel, level).oneOf(levels)})
                             .withSetter(profileSetter<C2StreamProfileLevelInfo::output>)
                             .build());
    } else {
        addParameter(DefineParam(mProfileLevel, C2_PARAMKEY_PROFILE_LEVEL)
                             .withDefault(new C2StreamProfileLevelInfo::input(0u, C2Config::profile_t(names[0]), p->last))
                             .withFields({C2F(mProfileLevel, profile).oneOf(names), C2F(mProfileLevel, level).oneOf(levels)})
                             .withSetter(profileSetter<C2StreamProfileLevelInfo::input>)
                             .build());
    }
}

void Interface::videoDecoder(const std::shared_ptr<C2ReflectorHelper>& helper) {
    const uint32_t delay = outputDelay(desc);
    addParameter(DefineParam(mActualOutputDelay, C2_PARAMKEY_OUTPUT_DELAY)
                         .withConstValue(new C2PortActualDelayTuning::output(delay))
                         .build());
    addParameter(DefineParam(mSize, C2_PARAMKEY_PICTURE_SIZE)
                         .withDefault(new C2StreamPictureSizeInfo::output(0u, 320, 240))
                         .withFields({C2F(mSize, width).inRange(1, kMaxPicture), C2F(mSize, height).inRange(1, kMaxPicture)})
                         .withSetter(sizeSetter<void, C2StreamPictureSizeInfo::output>)
                         .build());
    addParameter(DefineParam(mMaxSize, C2_PARAMKEY_MAX_PICTURE_SIZE)
                         .withDefault(new C2StreamMaxPictureSizeTuning::output(0u, 320, 240))
                         .withFields({C2F(mSize, width).inRange(1, kMaxPicture), C2F(mSize, height).inRange(1, kMaxPicture)})
                         .withSetter(maxSizeSetter, mSize)
                         .build());
    addParameter(DefineParam(mMaxInputSize, C2_PARAMKEY_INPUT_MAX_BUFFER_SIZE)
                         .withDefault(new C2StreamMaxBufferSizeInfo::input(0u, kMinInputBufferSize))
                         .withFields({C2F(mMaxInputSize, value).any()})
                         .calculatedAs(maxInputSizeSetter, mMaxSize)
                         .build());
    std::shared_ptr<C2StreamColorInfo::output> color = C2StreamColorInfo::output::AllocShared(
            {C2ChromaOffsetStruct::ITU_YUV_420_0()}, 0u, 8u /* bitDepth */, C2Color::YUV_420);
    helper->addStructDescriptors<C2ChromaOffsetStruct>();
    addParameter(DefineParam(mColorInfo, C2_PARAMKEY_CODED_COLOR_INFO).withConstValue(color).build());
    addParameter(DefineParam(mDefaultColorAspects, C2_PARAMKEY_DEFAULT_COLOR_ASPECTS)
                         .withDefault(new C2StreamColorAspectsTuning::output(0u, C2Color::RANGE_UNSPECIFIED, C2Color::PRIMARIES_UNSPECIFIED,
                                                                             C2Color::TRANSFER_UNSPECIFIED, C2Color::MATRIX_UNSPECIFIED))
                         .withFields({C2F(mDefaultColorAspects, range).inRange(C2Color::RANGE_UNSPECIFIED, C2Color::RANGE_OTHER),
                                      C2F(mDefaultColorAspects, primaries).inRange(C2Color::PRIMARIES_UNSPECIFIED, C2Color::PRIMARIES_OTHER),
                                      C2F(mDefaultColorAspects, transfer).inRange(C2Color::TRANSFER_UNSPECIFIED, C2Color::TRANSFER_OTHER),
                                      C2F(mDefaultColorAspects, matrix).inRange(C2Color::MATRIX_UNSPECIFIED, C2Color::MATRIX_OTHER)})
                         .withSetter(aspectsSetter<C2StreamColorAspectsTuning::output>)
                         .build());
    addParameter(DefineParam(mCodedColorAspects, C2_PARAMKEY_VUI_COLOR_ASPECTS)
                         .withDefault(new C2StreamColorAspectsInfo::input(0u, C2Color::RANGE_LIMITED, C2Color::PRIMARIES_UNSPECIFIED,
                                                                          C2Color::TRANSFER_UNSPECIFIED, C2Color::MATRIX_UNSPECIFIED))
                         .withFields({C2F(mCodedColorAspects, range).inRange(C2Color::RANGE_UNSPECIFIED, C2Color::RANGE_OTHER),
                                      C2F(mCodedColorAspects, primaries).inRange(C2Color::PRIMARIES_UNSPECIFIED, C2Color::PRIMARIES_OTHER),
                                      C2F(mCodedColorAspects, transfer).inRange(C2Color::TRANSFER_UNSPECIFIED, C2Color::TRANSFER_OTHER),
                                      C2F(mCodedColorAspects, matrix).inRange(C2Color::MATRIX_UNSPECIFIED, C2Color::MATRIX_OTHER)})
                         .withSetter(aspectsSetter<C2StreamColorAspectsInfo::input>)
                         .build());
    addParameter(DefineParam(mColorAspects, C2_PARAMKEY_COLOR_ASPECTS)
                         .withDefault(new C2StreamColorAspectsInfo::output(0u, C2Color::RANGE_UNSPECIFIED, C2Color::PRIMARIES_UNSPECIFIED,
                                                                           C2Color::TRANSFER_UNSPECIFIED, C2Color::MATRIX_UNSPECIFIED))
                         .withFields({C2F(mColorAspects, range).inRange(C2Color::RANGE_UNSPECIFIED, C2Color::RANGE_OTHER),
                                      C2F(mColorAspects, primaries).inRange(C2Color::PRIMARIES_UNSPECIFIED, C2Color::PRIMARIES_OTHER),
                                      C2F(mColorAspects, transfer).inRange(C2Color::TRANSFER_UNSPECIFIED, C2Color::TRANSFER_OTHER),
                                      C2F(mColorAspects, matrix).inRange(C2Color::MATRIX_UNSPECIFIED, C2Color::MATRIX_OTHER)})
                         .withSetter(mergedAspectsSetter, mDefaultColorAspects, mCodedColorAspects)
                         .build());
    std::vector<uint32_t> formats = {HAL_PIXEL_FORMAT_YCBCR_420_888, HAL_PIXEL_FORMAT_YCBCR_P010};
    if (!strstr(desc.mime, "hevc") && !strstr(desc.mime, "vp9") && !strstr(desc.mime, "av01")) formats.pop_back();
    addParameter(DefineParam(mPixelFormat, C2_PARAMKEY_PIXEL_FORMAT)
                         .withDefault(new C2StreamPixelFormatInfo::output(0u, HAL_PIXEL_FORMAT_YCBCR_420_888))
                         .withFields({C2F(mPixelFormat, value).oneOf(formats)})
                         .withSetter(Setter<decltype(*mPixelFormat)>::StrictValueWithNoDeps)
                         .build());
}

void Interface::videoEncoder() {
    addParameter(DefineParam(mActualOutputDelay, C2_PARAMKEY_OUTPUT_DELAY).withConstValue(new C2PortActualDelayTuning::output(0u)).build());
    addParameter(DefineParam(mUsage, C2_PARAMKEY_INPUT_STREAM_USAGE)
                         .withConstValue(new C2StreamUsageTuning::input(0u, static_cast<uint64_t>(C2MemoryUsage::CPU_READ)))
                         .build());
    const bool odd = strstr(desc.mime, "vp8") || strstr(desc.mime, "vp9");   // libvpx takes odd sizes (media_codecs.xml: alignment 1x1)
    addParameter(DefineParam(mInputSize, C2_PARAMKEY_PICTURE_SIZE)
                         .withDefault(new C2StreamPictureSizeInfo::input(0u, 320, 240))
                         .withFields({C2F(mInputSize, width).inRange(2, 4096, odd ? 1 : 2), C2F(mInputSize, height).inRange(2, 4096, odd ? 1 : 2)})
                         .withSetter(sizeSetter<void, C2StreamPictureSizeInfo::input>)
                         .build());
    addParameter(DefineParam(mFrameRate, C2_PARAMKEY_FRAME_RATE)
                         .withDefault(new C2StreamFrameRateInfo::output(0u, 30.))
                         .withFields({C2F(mFrameRate, value).greaterThan(0.)})
                         .withSetter(Setter<decltype(*mFrameRate)>::StrictValueWithNoDeps)
                         .build());
    const bool quality = !desc.hw && (strstr(desc.mime, "avc") || strstr(desc.mime, "hevc"));
    std::vector<uint32_t> modes = {C2Config::BITRATE_CONST, C2Config::BITRATE_VARIABLE};
    if (quality) modes.push_back(C2Config::BITRATE_IGNORE);
    addParameter(DefineParam(mBitrateMode, C2_PARAMKEY_BITRATE_MODE)
                         .withDefault(new C2StreamBitrateModeTuning::output(0u, C2Config::BITRATE_VARIABLE))
                         .withFields({C2F(mBitrateMode, value).oneOf(modes)})
                         .withSetter(Setter<decltype(*mBitrateMode)>::StrictValueWithNoDeps)
                         .build());
    if (quality) {
        addParameter(DefineParam(mQuality, C2_PARAMKEY_QUALITY)
                             .withDefault(new C2StreamQualityTuning::output(0u, 80))
                             .withFields({C2F(mQuality, value).inRange(0, 100)})
                             .withSetter(Setter<decltype(*mQuality)>::NonStrictValueWithNoDeps)
                             .build());
    }
    if (!desc.hw && strstr(desc.mime, "avc")) {
        addParameter(DefineParam(mIntraRefresh, C2_PARAMKEY_INTRA_REFRESH)
                             .withDefault(new C2StreamIntraRefreshTuning::output(0u, C2Config::INTRA_REFRESH_DISABLED, 0.))
                             .withFields({C2F(mIntraRefresh, mode).oneOf({C2Config::INTRA_REFRESH_DISABLED, C2Config::INTRA_REFRESH_ARBITRARY}),
                                          C2F(mIntraRefresh, period).any()})
                             .withSetter(intraRefreshSetter)
                             .build());
    }
    addParameter(DefineParam(mBitrate, C2_PARAMKEY_BITRATE)
                         .withDefault(new C2StreamBitrateInfo::output(0u, 2000000))
                         .withFields({C2F(mBitrate, value).inRange(4096, 240000000)})
                         .withSetter(Setter<decltype(*mBitrate)>::NonStrictValueWithNoDeps)
                         .build());
    addParameter(DefineParam(mRequestSync, C2_PARAMKEY_REQUEST_SYNC_FRAME)
                         .withDefault(new C2StreamRequestSyncFrameTuning::output(0u, C2_FALSE))
                         .withFields({C2F(mRequestSync, value).oneOf({C2_FALSE, C2_TRUE})})
                         .withSetter(Setter<decltype(*mRequestSync)>::NonStrictValueWithNoDeps)
                         .build());
    addParameter(DefineParam(mSyncFramePeriod, C2_PARAMKEY_SYNC_FRAME_INTERVAL)
                         .withDefault(new C2StreamSyncFrameIntervalTuning::output(0u, 1000000))
                         .withFields({C2F(mSyncFramePeriod, value).any()})
                         .withSetter(Setter<decltype(*mSyncFramePeriod)>::StrictValueWithNoDeps)
                         .build());
    addParameter(DefineParam(mInputColorAspects, C2_PARAMKEY_COLOR_ASPECTS)
                         .withDefault(new C2StreamColorAspectsInfo::input(0u, C2Color::RANGE_UNSPECIFIED, C2Color::PRIMARIES_UNSPECIFIED,
                                                                          C2Color::TRANSFER_UNSPECIFIED, C2Color::MATRIX_UNSPECIFIED))
                         .withFields({C2F(mInputColorAspects, range).inRange(C2Color::RANGE_UNSPECIFIED, C2Color::RANGE_OTHER),
                                      C2F(mInputColorAspects, primaries).inRange(C2Color::PRIMARIES_UNSPECIFIED, C2Color::PRIMARIES_OTHER),
                                      C2F(mInputColorAspects, transfer).inRange(C2Color::TRANSFER_UNSPECIFIED, C2Color::TRANSFER_OTHER),
                                      C2F(mInputColorAspects, matrix).inRange(C2Color::MATRIX_UNSPECIFIED, C2Color::MATRIX_OTHER)})
                         .withSetter(aspectsSetter<C2StreamColorAspectsInfo::input>)
                         .build());
    addParameter(DefineParam(mOutputColorAspects, C2_PARAMKEY_VUI_COLOR_ASPECTS)
                         .withDefault(new C2StreamColorAspectsInfo::output(0u, C2Color::RANGE_UNSPECIFIED, C2Color::PRIMARIES_UNSPECIFIED,
                                                                           C2Color::TRANSFER_UNSPECIFIED, C2Color::MATRIX_UNSPECIFIED))
                         .withFields({C2F(mOutputColorAspects, range).inRange(C2Color::RANGE_UNSPECIFIED, C2Color::RANGE_OTHER),
                                      C2F(mOutputColorAspects, primaries).inRange(C2Color::PRIMARIES_UNSPECIFIED, C2Color::PRIMARIES_OTHER),
                                      C2F(mOutputColorAspects, transfer).inRange(C2Color::TRANSFER_UNSPECIFIED, C2Color::TRANSFER_OTHER),
                                      C2F(mOutputColorAspects, matrix).inRange(C2Color::MATRIX_UNSPECIFIED, C2Color::MATRIX_OTHER)})
                         .withSetter(codedAspectsSetter, mInputColorAspects)
                         .build());
}

void Interface::audioDecoder() {
    addParameter(DefineParam(mActualOutputDelay, C2_PARAMKEY_OUTPUT_DELAY).withConstValue(new C2PortActualDelayTuning::output(2u)).build());
    addParameter(DefineParam(mSampleRate, C2_PARAMKEY_SAMPLE_RATE)
                         .withDefault(new C2StreamSampleRateInfo::output(0u, strstr(desc.mime, "amr-wb") ? 16000 : strstr(desc.mime, "3gpp") || strstr(desc.mime, "g711") || strstr(desc.mime, "gsm") ? 8000 : 44100))
                         .withFields({C2F(mSampleRate, value).inRange(4000, 192000)})
                         .withSetter(Setter<decltype(*mSampleRate)>::NonStrictValueWithNoDeps)
                         .build());
    addParameter(DefineParam(mChannels, C2_PARAMKEY_CHANNEL_COUNT)
                         .withDefault(new C2StreamChannelCountInfo::output(0u, 1))
                         .withFields({C2F(mChannels, value).inRange(1, 8)})
                         .withSetter(Setter<decltype(*mChannels)>::NonStrictValueWithNoDeps)
                         .build());
    addParameter(DefineParam(mInputBitrate, C2_PARAMKEY_BITRATE)
                         .withDefault(new C2StreamBitrateInfo::input(0u, 64000))
                         .withFields({C2F(mInputBitrate, value).inRange(1, 25000000)})
                         .withSetter(Setter<decltype(*mInputBitrate)>::NonStrictValueWithNoDeps)
                         .build());
    addParameter(DefineParam(mMaxInputSize, C2_PARAMKEY_INPUT_MAX_BUFFER_SIZE)
                         .withConstValue(new C2StreamMaxBufferSizeInfo::input(0u, strstr(desc.mime, "flac") ? 256 * 1024 : 64 * 1024))
                         .build());
    std::vector<uint32_t> encodings = {C2Config::PCM_16, C2Config::PCM_FLOAT};
    if (strstr(desc.mime, "audio/raw")) {
        encodings.push_back(C2Config::PCM_8);
        encodings.push_back(C2Config::PCM_24);
        encodings.push_back(C2Config::PCM_32);
    }
    addParameter(DefineParam(mPcmEncoding, C2_PARAMKEY_PCM_ENCODING)
                         .withDefault(new C2StreamPcmEncodingInfo::output(0u, C2Config::PCM_16))
                         .withFields({C2F(mPcmEncoding, value).oneOf(encodings)})
                         .withSetter(Setter<decltype(*mPcmEncoding)>::StrictValueWithNoDeps)
                         .build());
    if (strstr(desc.mime, "mp4a")) {
        addParameter(DefineParam(mAacFormat, C2_PARAMKEY_AAC_PACKAGING)
                             .withDefault(new C2StreamAacFormatInfo::input(0u, C2Config::AAC_PACKAGING_RAW))
                             .withFields({C2F(mAacFormat, value).oneOf({C2Config::AAC_PACKAGING_RAW, C2Config::AAC_PACKAGING_ADTS})})
                             .withSetter(Setter<decltype(*mAacFormat)>::StrictValueWithNoDeps)
                             .build());
    }
}

void Interface::audioEncoder() {
    addParameter(DefineParam(mActualOutputDelay, C2_PARAMKEY_OUTPUT_DELAY).withConstValue(new C2PortActualDelayTuning::output(2u)).build());
    const bool amr = strstr(desc.mime, "3gpp") || strstr(desc.mime, "amr"), wide = strstr(desc.mime, "amr-wb");
    const bool opus = strstr(desc.mime, "opus"), aac = strstr(desc.mime, "mp4a");
    std::vector<uint32_t> rates = aac ? std::vector<uint32_t>{8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000, 64000, 88200, 96000}
            : opus ? std::vector<uint32_t>{8000, 12000, 16000, 24000, 48000} : std::vector<uint32_t>{wide ? 16000u : 8000u};
    if (strstr(desc.mime, "flac")) rates = {8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000, 88200, 96000, 176400, 192000};
    addParameter(DefineParam(mInputSampleRate, C2_PARAMKEY_SAMPLE_RATE)
                         .withDefault(new C2StreamSampleRateInfo::input(0u, rates[rates.size() / 2]))
                         .withFields({C2F(mInputSampleRate, value).oneOf(rates)})
                         .withSetter(Setter<decltype(*mInputSampleRate)>::StrictValueWithNoDeps)
                         .build());
    addParameter(DefineParam(mInputChannels, C2_PARAMKEY_CHANNEL_COUNT)
                         .withDefault(new C2StreamChannelCountInfo::input(0u, 1))
                         .withFields({C2F(mInputChannels, value).inRange(1, amr ? 1 : opus || !aac ? 2 : 6)})
                         .withSetter(Setter<decltype(*mInputChannels)>::StrictValueWithNoDeps)
                         .build());
    addParameter(DefineParam(mBitrate, C2_PARAMKEY_BITRATE)
                         .withDefault(new C2StreamBitrateInfo::output(0u, wide ? 23850 : amr ? 12200 : 64000))
                         .withFields({C2F(mBitrate, value).inRange(amr ? 4750 : 6000, amr ? 23850 : 960000)})
                         .withSetter(Setter<decltype(*mBitrate)>::NonStrictValueWithNoDeps)
                         .build());
    addParameter(DefineParam(mMaxInputSize, C2_PARAMKEY_INPUT_MAX_BUFFER_SIZE)
                         .withConstValue(new C2StreamMaxBufferSizeInfo::input(0u, 64 * 1024))
                         .build());
    std::vector<uint32_t> encodings = {C2Config::PCM_16};
    if (aac || opus || strstr(desc.mime, "flac")) encodings.push_back(C2Config::PCM_FLOAT);
    addParameter(DefineParam(mInputPcmEncoding, C2_PARAMKEY_PCM_ENCODING)
                         .withDefault(new C2StreamPcmEncodingInfo::input(0u, C2Config::PCM_16))
                         .withFields({C2F(mInputPcmEncoding, value).oneOf(encodings)})
                         .withSetter(Setter<decltype(*mInputPcmEncoding)>::StrictValueWithNoDeps)
                         .build());
}

wegc_codec_config Interface::settings() const {
    wegc_codec_config c = {.width = 0, .height = 0, .bitrate = 0, .fps = 0, .key_interval_s = 1, .profile = -1, .constant_quality = -1};
    c.color_range = c.color_primaries = c.color_transfer = c.color_matrix = -1;
    if (mSize) {
        c.width = mSize->width;
        c.height = mSize->height;
    }
    if (mInputSize) {
        c.width = mInputSize->width;
        c.height = mInputSize->height;
        c.fps = mFrameRate->value;
        const int64_t period = mSyncFramePeriod->value;
        c.key_interval_s = period < 0 || period == INT64_MAX ? -1 : static_cast<float>(period) / 1e6f;
        c.constant_bitrate = mBitrateMode->value == C2Config::BITRATE_CONST;
        if (mBitrateMode->value == C2Config::BITRATE_IGNORE && mQuality) c.constant_quality = mQuality->value;
        c.color_range = isoRange(mOutputColorAspects->range);
        c.color_primaries = isoPrimaries(mOutputColorAspects->primaries);
        c.color_transfer = isoTransfer(mOutputColorAspects->transfer);
        c.color_matrix = isoMatrix(mOutputColorAspects->matrix);
        if (mOutputProfileLevel) {
            switch (mOutputProfileLevel->profile) {   // FFmpeg's numbers
                case C2Config::PROFILE_AVC_MAIN: c.profile = 77; break;
                case C2Config::PROFILE_AVC_HIGH: c.profile = 100; break;
                default: break;
            }
            if (strstr(desc.mime, "avc")) c.level = avcLevel(mOutputProfileLevel->level, c.width, c.height, c.fps);
        }
        if (mIntraRefresh) c.intra_refresh = static_cast<int>(mIntraRefresh->period + 0.5f);
    }
    if (mBitrate) c.bitrate = mBitrate->value;
    if (mSampleRate) {
        c.rate = mSampleRate->value;
        c.channels = mChannels->value;
        c.pcm_float = mPcmEncoding->value == C2Config::PCM_FLOAT;
        c.adts = mAacFormat && mAacFormat->value == C2Config::AAC_PACKAGING_ADTS;
    }
    if (mInputSampleRate) {
        c.rate = mInputSampleRate->value;
        c.channels = mInputChannels->value;
        c.pcm_float = mInputPcmEncoding->value == C2Config::PCM_FLOAT;
    }
    return c;
}

}  // namespace wegc
