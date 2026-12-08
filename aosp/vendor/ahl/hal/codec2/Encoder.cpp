// The c2.ahl.*.encoder components: AOSP's SimpleC2Component with the pictures encoded by the VA-API helper (Vaapi.h). The
// input blocks (gralloc buffers of the device world: from the client's buffers or from an input surface) stay here; the
// helper gets each block's dma-buf and its plane layout as the mapper reports it, copies the picture by the GPU's video
// processor into a picture of FFmpeg's VA-API encoder (converting RGB) and hands back the bitstream, which goes into
// linear blocks of the output pool. The parameters are those of AOSP's software encoder of the type (C2SoftAvcEnc.cpp,
// C2SoftHevcEnc.cpp) that VA-API takes: size, frame rate, bit rate and its mode, profile and level, the sync frame
// interval and a sync frame on request; no B frames (AOSP's software encoders have none by default either), so each
// picture's packet comes out with its work. Each stream (from the start or a flush to the end of the stream) has a session
// of its own: the helper runs every encoder session in a process of its own (native/vaapi.c, NAMED DEVIATION there).
#define LOG_TAG "ahl-c2-encoder"
#include "Encoder.h"

#include <C2AllocatorGralloc.h>
#include <C2PlatformSupport.h>
#include <SimpleC2Component.h>
#include <SimpleC2Interface.h>
#include <aidl/android/hardware/graphics/common/PlaneLayoutComponentType.h>
#include <android-C2Buffer.h>
#include <log/log.h>
#include <media/stagefright/foundation/MediaDefs.h>
#include <ui/GraphicBufferMapper.h>

#include <cerrno>
#include <cmath>
#include <memory>

#include "Vaapi.h"

namespace ahl::codec2 {

using namespace android;
using ::aidl::android::hardware::graphics::common::PlaneLayoutComponentType;

namespace {

constexpr uint32_t kMinSize = 128;    // the smallest picture the GPU's encoder takes (VCN: 96x96 refused, 128x128 encoded)
constexpr uint32_t kMaxWidth = 4096, kMaxHeight = 2160;

class Intf : public SimpleInterface<void>::BaseParams {
public:
    Intf(const std::shared_ptr<C2ReflectorHelper>& helper, const EncoderKind& kind)
        : SimpleInterface<void>::BaseParams(helper, kind.name, C2Component::KIND_ENCODER, C2Component::DOMAIN_VIDEO,
                                            kind.mediaType) {
        noPrivateBuffers();
        noInputReferences();
        noOutputReferences();
        noInputLatency();
        noTimeStretch();
        // the GPU reads the input: gralloc lays a flexible YUV buffer out for a video encoder (NV12)
        addParameter(DefineParam(mUsage, C2_PARAMKEY_INPUT_STREAM_USAGE)
                .withConstValue(new C2StreamUsageTuning::input(
                        0u, (uint64_t)C2MemoryUsage::CPU_READ | C2AndroidMemoryUsage::HW_CODEC_READ))
                .build());
        addParameter(DefineParam(mAttrib, C2_PARAMKEY_COMPONENT_ATTRIBUTES)
                .withConstValue(new C2ComponentAttributesSetting(C2Component::ATTRIB_IS_TEMPORAL))
                .build());
        addParameter(DefineParam(mSize, C2_PARAMKEY_PICTURE_SIZE)
                .withDefault(new C2StreamPictureSizeInfo::input(0u, 320, 240))
                .withFields({C2F(mSize, width).inRange(kMinSize, kMaxWidth, 2),
                             C2F(mSize, height).inRange(kMinSize, kMaxHeight, 2)})
                .withSetter(SizeSetter)
                .build());
        addParameter(DefineParam(mFrameRate, C2_PARAMKEY_FRAME_RATE)
                .withDefault(new C2StreamFrameRateInfo::output(0u, 30.))
                .withFields({C2F(mFrameRate, value).greaterThan(0.)})
                .withSetter(Setter<decltype(*mFrameRate)>::StrictValueWithNoDeps)
                .build());
        addParameter(DefineParam(mBitrateMode, C2_PARAMKEY_BITRATE_MODE)
                .withDefault(new C2StreamBitrateModeTuning::output(0u, C2Config::BITRATE_VARIABLE))
                .withFields({C2F(mBitrateMode, value).oneOf({C2Config::BITRATE_CONST, C2Config::BITRATE_VARIABLE,
                                                             C2Config::BITRATE_IGNORE})})
                .withSetter(Setter<decltype(*mBitrateMode)>::StrictValueWithNoDeps)
                .build());
        addParameter(DefineParam(mBitrate, C2_PARAMKEY_BITRATE)
                .withDefault(new C2StreamBitrateInfo::output(0u, 64000))
                .withFields({C2F(mBitrate, value).inRange(4096, 120000000)})
                .withSetter(BitrateSetter)
                .build());
        addParameter(DefineParam(mProfileLevel, C2_PARAMKEY_PROFILE_LEVEL)
                .withDefault(new C2StreamProfileLevelInfo::output(0u, kind.profiles.front(), kind.levels.front()))
                .withFields({C2F(mProfileLevel, profile).oneOf(std::vector<uint32_t>(kind.profiles.begin(),
                                                                                       kind.profiles.end())),
                             C2F(mProfileLevel, level).oneOf(std::vector<uint32_t>(kind.levels.begin(),
                                                                                     kind.levels.end()))})
                .withSetter(ProfileLevelSetter)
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
    }

    static C2R SizeSetter(bool, const C2P<C2StreamPictureSizeInfo::input>& oldMe, C2P<C2StreamPictureSizeInfo::input>& me) {
        C2R res = C2R::Ok();
        if (!me.F(me.v.width).supportsAtAll(me.v.width)) {
            res = res.plus(C2SettingResultBuilder::BadValue(me.F(me.v.width)));
            me.set().width = oldMe.v.width;
        }
        if (!me.F(me.v.height).supportsAtAll(me.v.height)) {
            res = res.plus(C2SettingResultBuilder::BadValue(me.F(me.v.height)));
            me.set().height = oldMe.v.height;
        }
        return res;
    }
    static C2R BitrateSetter(bool, C2P<C2StreamBitrateInfo::output>& me) {
        if (me.v.value <= 4096) me.set().value = 4096;   // as C2SoftAvcEnc
        return C2R::Ok();
    }
    // the encoder chooses the level for the size, frame rate and bit rate itself; the value set stays as asked
    static C2R ProfileLevelSetter(bool, C2P<C2StreamProfileLevelInfo::output>&) { return C2R::Ok(); }

    // the pictures from one sync frame to the next (0: only the first), as C2SoftAvcEnc counts them
    uint32_t syncFramePeriod_l() const {
        if (mSyncFramePeriod->value < 0 || mSyncFramePeriod->value == INT64_MAX) return 0;
        const double period = mSyncFramePeriod->value / 1e6 * mFrameRate->value;
        return (uint32_t)c2_max(c2_min(period + 0.5, double(UINT32_MAX)), 1.);
    }

    std::shared_ptr<C2StreamPictureSizeInfo::input> mSize;
    std::shared_ptr<C2StreamFrameRateInfo::output> mFrameRate;
    std::shared_ptr<C2StreamBitrateModeTuning::output> mBitrateMode;
    std::shared_ptr<C2StreamBitrateInfo::output> mBitrate;
    std::shared_ptr<C2StreamProfileLevelInfo::output> mProfileLevel;
    std::shared_ptr<C2StreamRequestSyncFrameTuning::output> mRequestSync;

private:
    std::shared_ptr<C2StreamUsageTuning::input> mUsage;
    std::shared_ptr<C2StreamSyncFrameIntervalTuning::output> mSyncFramePeriod;
};

// The dma-buf of an input block and its planes as the helper imports them (VaapiSession::Input): RGBA or RGBX (one plane,
// R, G, B in byte order), NV12 (Y, then Cb and Cr interleaved), planar YUV (Y, Cb, Cr in planes of their own, sent in
// that order whatever their order in memory)
bool inputLayout(const C2ConstGraphicBlock& block, VaapiSession::Input* in) {
    native_handle_t* raw = UnwrapNativeCodec2GrallocHandle(block.handle());
    if (raw == nullptr) return false;
    buffer_handle_t buffer = nullptr;
    GraphicBufferMapper& mapper = GraphicBufferMapper::get();
    bool ok = raw->numFds > 0 && mapper.importBufferNoValidate(raw, &buffer) == OK;
    std::vector<ui::PlaneLayout> planes;
    ok = ok && mapper.getPlaneLayouts(buffer, &planes) == OK;
    // the plane with component t and its bit offset there
    auto find = [&planes](PlaneLayoutComponentType t, int64_t* bits) -> int32_t {
        for (size_t i = 0; i < planes.size(); i++)
            for (const auto& c : planes[i].components)
                if (c.type.value == static_cast<int64_t>(t)) {
                    *bits = c.offsetInBits;
                    return static_cast<int32_t>(i);
                }
        return -1;
    };
    int64_t yb = 0, cbb = 0, crb = 0, rb = 0, gb = 0, bb = 0, ab = 0;
    const int32_t y = ok ? find(PlaneLayoutComponentType::Y, &yb) : -1;
    const int32_t cb = ok ? find(PlaneLayoutComponentType::CB, &cbb) : -1;
    const int32_t cr = ok ? find(PlaneLayoutComponentType::CR, &crb) : -1;
    const int32_t r = ok ? find(PlaneLayoutComponentType::R, &rb) : -1;
    const int32_t g = ok ? find(PlaneLayoutComponentType::G, &gb) : -1;
    const int32_t b = ok ? find(PlaneLayoutComponentType::B, &bb) : -1;
    const int32_t a = ok ? find(PlaneLayoutComponentType::A, &ab) : -1;
    std::vector<int32_t> order;
    if (!ok) {
    } else if (r == 0 && g == 0 && b == 0 && planes.size() == 1u && rb == 0 && gb == 8 && bb == 16 &&
               planes[0].sampleIncrementInBits == 32) {
        in->fourcc = a == 0 && ab == 24 ? AHL_VAAPI_FOURCC_ABGR8888 : AHL_VAAPI_FOURCC_XBGR8888;
        order = {0};
    } else if (y >= 0 && cb >= 0 && cb == cr && crb == cbb + 8 && planes[cb].sampleIncrementInBits == 16 &&
               planes[y].sampleIncrementInBits == 8) {
        in->fourcc = AHL_VAAPI_FOURCC_NV12;
        order = {y, cb};
    } else if (y >= 0 && cb >= 0 && cr >= 0 && cb != cr && planes[y].sampleIncrementInBits == 8 &&
               planes[cb].sampleIncrementInBits == 8 && planes[cr].sampleIncrementInBits == 8) {
        in->fourcc = AHL_VAAPI_FOURCC_YUV420;
        order = {y, cb, cr};
    }
    ok = ok && !order.empty();
    if (ok) {
        for (size_t i = 0; i < order.size(); i++) {
            const ui::PlaneLayout& p = planes[order[i]];
            // a plane's components may start inside it (minigbm: every plane in one buffer, offsetInBytes its start)
            in->offset[i] = static_cast<uint32_t>(p.offsetInBytes);
            in->pitch[i] = static_cast<uint32_t>(p.strideInBytes);
        }
        in->fd = dup(raw->data[0]);   // minigbm: every plane in this one buffer; the caller sends and closes the copy
        ok = in->fd >= 0;
    }
    if (buffer != nullptr) mapper.freeBuffer(buffer);
    native_handle_delete(raw);   // non-owning: the block keeps its descriptors
    return ok;
}

class Encoder : public SimpleC2Component {
public:
    Encoder(const EncoderKind& kind, c2_node_id_t id, const std::shared_ptr<Intf>& intf)
        : SimpleC2Component(std::make_shared<SimpleInterface<Intf>>(kind.name, id, intf)), mKind(kind), mIntf(intf) {}

protected:
    c2_status_t onInit() override { return openSession() ? C2_OK : C2_CORRUPTED; }
    c2_status_t onStop() override { return onFlush_sm(); }
    void onReset() override { (void)onFlush_sm(); }
    void onRelease() override { mSession.reset(); }
    c2_status_t onFlush_sm() override {
        mSignalledError = false;
        mSession.reset();   // the next picture starts a new stream in a new session
        return C2_OK;
    }

    void process(const std::unique_ptr<C2Work>& work, const std::shared_ptr<C2BlockPool>& pool) override {
        work->result = C2_OK;
        work->workletsProcessed = 0u;
        work->worklets.front()->output.flags = work->input.flags;
        if (mSignalledError) {
            work->result = C2_BAD_VALUE;
            return;
        }
        const bool eos = (work->input.flags & C2FrameData::FLAG_END_OF_STREAM) != 0;
        const uint64_t index = work->input.ordinal.frameIndex.peeku();
        VaapiSession::Input in;
        uint32_t flags = eos ? AHL_VAAPI_FLAG_EOS : 0u;
        const bool picture = !work->input.buffers.empty() && !work->input.buffers[0]->data().graphicBlocks().empty();
        if (picture) {
            if (!inputLayout(work->input.buffers[0]->data().graphicBlocks().front(), &in)) {
                ALOGE("the input block is no linear NV12, planar YUV or RGBA buffer");
                fail(work, C2_BAD_VALUE);
                return;
            }
            settings(&in, &flags);
        }
        std::vector<VaapiSession::Packet> packets;
        int32_t r = 0;
        if (picture && mSession == nullptr && !openSession()) r = -ENODEV;
        if (r == 0 && mSession != nullptr) r = mSession->encode(picture ? &in : nullptr, index, flags, &packets);
        if (in.fd >= 0) close(in.fd);
        if (eos) mSession.reset();
        if (r != 0) {
            ALOGE("encode: %s", strerror(-r));
            fail(work, C2_CORRUPTED);
            return;
        }
        for (VaapiSession::Packet& p : packets) {
            if (!output(p, work, pool)) return;
        }
        if (work->workletsProcessed == 0u) {   // no packet of its own: an empty work, the end of the stream
            work->worklets.front()->output.buffers.clear();
            work->worklets.front()->output.ordinal = work->input.ordinal;
            work->workletsProcessed = 1u;
        }
        if (eos) work->worklets.front()->output.flags = C2FrameData::FLAG_END_OF_STREAM;
    }

    c2_status_t drain(uint32_t drainMode, const std::shared_ptr<C2BlockPool>& pool) override {
        if (drainMode == NO_DRAIN) return C2_OK;
        if (drainMode == DRAIN_CHAIN) return C2_OMITTED;
        std::vector<VaapiSession::Packet> packets;
        if (mSession == nullptr) return C2_OK;
        const int32_t r = mSession->encode(nullptr, 0, AHL_VAAPI_FLAG_EOS, &packets);
        mSession.reset();
        if (r != 0) return C2_CORRUPTED;
        for (VaapiSession::Packet& p : packets) {
            if (!output(p, nullptr, pool)) return C2_CORRUPTED;
        }
        return C2_OK;
    }

private:
    bool openSession() {
        mSession = std::make_unique<VaapiSession>(mKind.kind, true);
        if (!mSession->ok()) mSession.reset();
        return mSession != nullptr;
    }

    void fail(const std::unique_ptr<C2Work>& work, c2_status_t err) {
        mSignalledError = true;
        work->workletsProcessed = 1u;
        work->result = err;
    }

    // the picture's size and the encoder's settings (the helper takes them at a stream's first picture), a sync frame
    // on request (cleared once taken, as C2SoftAvcEnc does)
    void settings(VaapiSession::Input* in, uint32_t* flags) {
        Intf::Lock lock = mIntf->lock();
        in->width = mIntf->mSize->width;
        in->height = mIntf->mSize->height;
        in->bitrate = mIntf->mBitrate->value;
        in->rate = mIntf->mBitrateMode->value == C2Config::BITRATE_CONST    ? AHL_VAAPI_RATE_CBR
                   : mIntf->mBitrateMode->value == C2Config::BITRATE_IGNORE ? AHL_VAAPI_RATE_CQP
                                                                            : AHL_VAAPI_RATE_VBR;
        in->gop = mIntf->syncFramePeriod_l();
        in->rateNum = static_cast<uint32_t>(std::lround(mIntf->mFrameRate->value * 1000.));
        in->rateDen = 1000u;
        in->profile = profileIdc(mIntf->mProfileLevel->profile);
        if (mIntf->mRequestSync->value) {
            *flags |= AHL_VAAPI_FLAG_SYNC;
            C2StreamRequestSyncFrameTuning::output clear(0u, C2_FALSE);
            std::vector<std::unique_ptr<C2SettingResult>> failures;
            lock.unlock();
            mIntf->config({&clear}, C2_MAY_BLOCK, &failures);
        }
    }

    // the profile's profile_idc (H.264: 66 constrained baseline, 77 main, 100 high; HEVC: 1 main)
    static uint32_t profileIdc(C2Config::profile_t profile) {
        switch (profile) {
            case C2Config::PROFILE_AVC_HIGH: return 100u;
            case C2Config::PROFILE_AVC_MAIN: return 77u;
            case C2Config::PROFILE_HEVC_MAIN: return 1u;
            default: return 66u;   // AOSP's baseline encoders write constrained baseline streams
        }
    }

    // a packet: the headers as the codec specific data of the work, else a buffer to the work of its picture
    bool output(VaapiSession::Packet& p, const std::unique_ptr<C2Work>& work, const std::shared_ptr<C2BlockPool>& pool) {
        if (p.flags & AHL_VAAPI_FLAG_PACKET_CONFIG) {
            std::unique_ptr<C2StreamInitDataInfo::output> csd = C2StreamInitDataInfo::output::AllocUnique(p.data.size(), 0u);
            if (!csd) {
                if (work) fail(work, C2_NO_MEMORY);
                return false;
            }
            memcpy(csd->m.value, p.data.data(), p.data.size());
            if (work) work->worklets.front()->output.configUpdate.push_back(std::move(csd));
            return true;
        }
        std::shared_ptr<C2LinearBlock> block;
        const C2MemoryUsage usage = {C2MemoryUsage::CPU_READ, C2MemoryUsage::CPU_WRITE};
        c2_status_t err = pool->fetchLinearBlock(static_cast<uint32_t>(p.data.size()), usage, &block);
        if (err == C2_OK) {
            C2WriteView view = block->map().get();
            err = view.error();
            if (err == C2_OK) memcpy(view.data(), p.data.data(), p.data.size());
        }
        if (err != C2_OK) {
            ALOGE("output block of %zu bytes: %d", p.data.size(), err);
            if (work) fail(work, err);
            return false;
        }
        std::shared_ptr<C2Buffer> buffer = createLinearBuffer(block, 0, static_cast<uint32_t>(p.data.size()));
        if (p.flags & AHL_VAAPI_FLAG_PACKET_KEY)
            buffer->setInfo(std::make_shared<C2StreamPictureTypeMaskInfo::output>(0u, C2Config::SYNC_FRAME));
        auto fill = [buffer](const std::unique_ptr<C2Work>& w) {
            w->worklets.front()->output.flags = (C2FrameData::flags_t)0;
            w->worklets.front()->output.buffers.clear();
            w->worklets.front()->output.buffers.push_back(buffer);
            w->worklets.front()->output.ordinal = w->input.ordinal;
            w->workletsProcessed = 1u;
        };
        if (work && work->input.ordinal.frameIndex.peeku() == p.tag) fill(work);
        else finish(p.tag, fill);
        return true;
    }

    const EncoderKind& mKind;
    const std::shared_ptr<Intf> mIntf;
    std::unique_ptr<VaapiSession> mSession;
    bool mSignalledError = false;
};

}  // namespace

const std::vector<EncoderKind>& encoderKinds() {
    using C = C2Config;
    static const std::vector<EncoderKind> kinds = {
            {"c2.ahl.avc.encoder", MEDIA_MIMETYPE_VIDEO_AVC, AHL_VAAPI_AVC,   // C2SoftAvcEnc.cpp, and High
             {C::PROFILE_AVC_CONSTRAINED_BASELINE, C::PROFILE_AVC_BASELINE, C::PROFILE_AVC_MAIN, C::PROFILE_AVC_HIGH},
             {C::LEVEL_AVC_4_1, C::LEVEL_AVC_1, C::LEVEL_AVC_1B, C::LEVEL_AVC_1_1, C::LEVEL_AVC_1_2, C::LEVEL_AVC_1_3,
              C::LEVEL_AVC_2, C::LEVEL_AVC_2_1, C::LEVEL_AVC_2_2, C::LEVEL_AVC_3, C::LEVEL_AVC_3_1, C::LEVEL_AVC_3_2,
              C::LEVEL_AVC_4, C::LEVEL_AVC_4_2, C::LEVEL_AVC_5, C::LEVEL_AVC_5_1}},
            {"c2.ahl.hevc.encoder", MEDIA_MIMETYPE_VIDEO_HEVC, AHL_VAAPI_HEVC,   // C2SoftHevcEnc.cpp
             {C::PROFILE_HEVC_MAIN},
             {C::LEVEL_HEVC_MAIN_5_1, C::LEVEL_HEVC_MAIN_1, C::LEVEL_HEVC_MAIN_2, C::LEVEL_HEVC_MAIN_2_1,
              C::LEVEL_HEVC_MAIN_3, C::LEVEL_HEVC_MAIN_3_1, C::LEVEL_HEVC_MAIN_4, C::LEVEL_HEVC_MAIN_4_1,
              C::LEVEL_HEVC_MAIN_5}},
    };
    return kinds;
}

std::shared_ptr<C2Component> createEncoder(const EncoderKind& kind, c2_node_id_t id,
                                           const std::shared_ptr<C2ReflectorHelper>& reflector) {
    return std::make_shared<Encoder>(kind, id, std::make_shared<Intf>(reflector, kind));
}

std::shared_ptr<C2ComponentInterface> createEncoderInterface(const EncoderKind& kind, c2_node_id_t id,
                                                             const std::shared_ptr<C2ReflectorHelper>& reflector) {
    return std::make_shared<SimpleInterface<Intf>>(kind.name, id, std::make_shared<Intf>(reflector, kind));
}

}  // namespace ahl::codec2
