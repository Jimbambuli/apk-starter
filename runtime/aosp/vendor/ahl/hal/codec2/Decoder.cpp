// The c2.ahl.*.decoder components: AOSP's SimpleC2Component with the bitstream decoded by the VA-API helper (Vaapi.h) into
// the graphic blocks of the output pool. The block pool, its gralloc buffers (IAllocator and mapper.minigbm of the device
// world) and the work stay here; the helper gets each block's dma-buf and its plane layout as the mapper reports it.
#define LOG_TAG "ahl-c2-decoder"
#include "Decoder.h"

#include <C2AllocatorGralloc.h>
#include <C2PlatformSupport.h>
#include <SimpleC2Component.h>
#include <SimpleC2Interface.h>
#include <aidl/android/hardware/graphics/common/PlaneLayoutComponentType.h>
#include <log/log.h>
#include <media/stagefright/foundation/MediaDefs.h>
#include <ui/GraphicBufferMapper.h>

#include <memory>

#include "Vaapi.h"

namespace ahl::codec2 {

using namespace android;
using ::aidl::android::hardware::graphics::common::PlaneLayoutComponentType;

namespace {

constexpr size_t kMinInputBufferSize = 2 * 1024 * 1024;
constexpr uint32_t kDefaultOutputDelay = 8;
constexpr uint32_t kMaxOutputDelay = 34;   // as c2.android.avc.decoder: 16 frames as 32 fields, and 2 more

// The parameters of AOSP's software decoder of the type (c2.android.avc.decoder, C2SoftAvcDec.cpp, and its siblings for
// HEVC, VP9 and AV1), the size up to what VA-API decodes
class Intf : public SimpleInterface<void>::BaseParams {
public:
    Intf(const std::shared_ptr<C2ReflectorHelper>& helper, const DecoderKind& kind)
        : SimpleInterface<void>::BaseParams(helper, kind.name, C2Component::KIND_DECODER, C2Component::DOMAIN_VIDEO,
                                            kind.mediaType) {
        noPrivateBuffers();
        noInputReferences();
        noOutputReferences();
        noInputLatency();
        noTimeStretch();
        addParameter(DefineParam(mActualOutputDelay, C2_PARAMKEY_OUTPUT_DELAY)
                .withDefault(new C2PortActualDelayTuning::output(kDefaultOutputDelay))
                .withFields({C2F(mActualOutputDelay, value).inRange(0, kMaxOutputDelay)})
                .withSetter(Setter<decltype(*mActualOutputDelay)>::StrictValueWithNoDeps)
                .build());
        addParameter(DefineParam(mAttrib, C2_PARAMKEY_COMPONENT_ATTRIBUTES)
                .withConstValue(new C2ComponentAttributesSetting(C2Component::ATTRIB_IS_TEMPORAL))
                .build());
        addParameter(DefineParam(mSize, C2_PARAMKEY_PICTURE_SIZE)
                .withDefault(new C2StreamPictureSizeInfo::output(0u, 320, 240))
                .withFields({C2F(mSize, width).inRange(2, 4096, 2), C2F(mSize, height).inRange(2, 4096, 2)})
                .withSetter(SizeSetter)
                .build());
        addParameter(DefineParam(mMaxSize, C2_PARAMKEY_MAX_PICTURE_SIZE)
                .withDefault(new C2StreamMaxPictureSizeTuning::output(0u, 320, 240))
                .withFields({C2F(mSize, width).inRange(2, 4096, 2), C2F(mSize, height).inRange(2, 4096, 2)})
                .withSetter(MaxPictureSizeSetter, mSize)
                .build());
        addParameter(DefineParam(mProfileLevel, C2_PARAMKEY_PROFILE_LEVEL)
                .withDefault(new C2StreamProfileLevelInfo::input(0u, kind.profiles.front(), kind.levels.front()))
                // the values as the fields' underlying type
                .withFields({C2F(mProfileLevel, profile).oneOf(std::vector<uint32_t>(kind.profiles.begin(),
                                                                                       kind.profiles.end())),
                             C2F(mProfileLevel, level).oneOf(std::vector<uint32_t>(kind.levels.begin(),
                                                                                     kind.levels.end()))})
                .withSetter(ProfileLevelSetter)
                .build());
        addParameter(DefineParam(mMaxInputSize, C2_PARAMKEY_INPUT_MAX_BUFFER_SIZE)
                .withDefault(new C2StreamMaxBufferSizeInfo::input(0u, kMinInputBufferSize))
                .withFields({C2F(mMaxInputSize, value).any()})
                .calculatedAs(MaxInputSizeSetter, mMaxSize)
                .build());
        std::shared_ptr<C2StreamColorInfo::output> colorInfo = C2StreamColorInfo::output::AllocShared(
                {C2ChromaOffsetStruct::ITU_YUV_420_0()}, 0u, 8u /* bitDepth */, C2Color::YUV_420);
        helper->addStructDescriptors<C2ChromaOffsetStruct>();
        addParameter(DefineParam(mColorInfo, C2_PARAMKEY_CODED_COLOR_INFO).withConstValue(colorInfo).build());
        addParameter(DefineParam(mPixelFormat, C2_PARAMKEY_PIXEL_FORMAT)
                .withConstValue(new C2StreamPixelFormatInfo::output(0u, HAL_PIXEL_FORMAT_YCBCR_420_888))
                .build());
    }

    static C2R SizeSetter(bool, const C2P<C2StreamPictureSizeInfo::output>& oldMe, C2P<C2StreamPictureSizeInfo::output>& me) {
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
    static C2R MaxPictureSizeSetter(bool, C2P<C2StreamMaxPictureSizeTuning::output>& me,
                                    const C2P<C2StreamPictureSizeInfo::output>& size) {
        me.set().width = c2_min(c2_max(me.v.width, size.v.width), 4096u);
        me.set().height = c2_min(c2_max(me.v.height, size.v.height), 4096u);
        return C2R::Ok();
    }
    static C2R MaxInputSizeSetter(bool, C2P<C2StreamMaxBufferSizeInfo::input>& me,
                                  const C2P<C2StreamMaxPictureSizeTuning::output>& maxSize) {
        // a compression ratio of 2, as c2.android.avc.decoder assumes (the others assume more)
        me.set().value = c2_max((((maxSize.v.width + 15) / 16) * ((maxSize.v.height + 15) / 16) * 192), kMinInputBufferSize);
        return C2R::Ok();
    }
    static C2R ProfileLevelSetter(bool, C2P<C2StreamProfileLevelInfo::input>&) { return C2R::Ok(); }

private:
    std::shared_ptr<C2StreamProfileLevelInfo::input> mProfileLevel;
    std::shared_ptr<C2StreamPictureSizeInfo::output> mSize;
    std::shared_ptr<C2StreamMaxPictureSizeTuning::output> mMaxSize;
    std::shared_ptr<C2StreamMaxBufferSizeInfo::input> mMaxInputSize;
    std::shared_ptr<C2StreamColorInfo::output> mColorInfo;
    std::shared_ptr<C2StreamPixelFormatInfo::output> mPixelFormat;
};

// The dma-buf of a graphic block and the plane layout of its gralloc buffer, if it is linear NV12 (what the helper writes)
bool nv12Layout(const C2GraphicBlock& block, int32_t* fd, uint32_t offset[2], uint32_t pitch[2]) {
    native_handle_t* raw = UnwrapNativeCodec2GrallocHandle(block.handle());
    if (raw == nullptr) return false;
    buffer_handle_t buffer = nullptr;
    GraphicBufferMapper& mapper = GraphicBufferMapper::get();
    bool ok = raw->numFds > 0 && mapper.importBufferNoValidate(raw, &buffer) == OK;
    std::vector<ui::PlaneLayout> planes;
    ok = ok && mapper.getPlaneLayouts(buffer, &planes) == OK && planes.size() == 2u;
    auto has = [](const ui::PlaneLayout& p, PlaneLayoutComponentType t, int64_t bits) {
        for (const auto& c : p.components)
            if (c.type.value == static_cast<int64_t>(t) && c.offsetInBits == bits) return true;
        return false;
    };
    ok = ok && has(planes[0], PlaneLayoutComponentType::Y, 0) && has(planes[1], PlaneLayoutComponentType::CB, 0) &&
         has(planes[1], PlaneLayoutComponentType::CR, 8) && planes[1].sampleIncrementInBits == 16;
    if (ok) {
        *fd = raw->data[0];   // minigbm: every plane in this one buffer (the udmabuf backend's single memfd)
        for (uint32_t i = 0; i < 2u; i++) {
            offset[i] = static_cast<uint32_t>(planes[i].offsetInBytes);
            pitch[i] = static_cast<uint32_t>(planes[i].strideInBytes);
        }
    }
    if (buffer != nullptr) mapper.freeBuffer(buffer);
    // the block's own descriptor stays the block's: the caller sends and closes a copy
    if (ok) {
        *fd = dup(*fd);
        ok = *fd >= 0;
    }
    native_handle_delete(raw);   // non-owning: the block keeps its descriptors
    return ok;
}

class Decoder : public SimpleC2Component {
public:
    Decoder(const DecoderKind& kind, c2_node_id_t id, const std::shared_ptr<Intf>& intf)
        : SimpleC2Component(std::make_shared<SimpleInterface<Intf>>(kind.name, id, intf)), mKind(kind), mIntf(intf) {}

protected:
    c2_status_t onInit() override {
        mSession = std::make_unique<VaapiSession>(mKind.kind);
        return mSession->ok() ? C2_OK : C2_CORRUPTED;
    }
    c2_status_t onStop() override { return onFlush_sm(); }
    void onReset() override { (void)onFlush_sm(); }
    void onRelease() override { mSession.reset(); }
    c2_status_t onFlush_sm() override {
        mSignalledError = false;
        if (mSession == nullptr) return C2_OK;
        return mSession->flush() == 0 ? C2_OK : C2_CORRUPTED;
    }

    void process(const std::unique_ptr<C2Work>& work, const std::shared_ptr<C2BlockPool>& pool) override {
        work->result = C2_OK;
        work->workletsProcessed = 0u;
        work->worklets.front()->output.flags = work->input.flags;
        if (mSignalledError) {
            work->result = C2_BAD_VALUE;
            return;
        }
        if (mKind.skipsCodecConfig && (work->input.flags & C2FrameData::FLAG_CODEC_CONFIG) != 0) {
            fillEmpty(work);
            return;
        }
        const uint8_t* data = nullptr;
        uint32_t size = 0;
        C2ReadView view = mDummyReadView;
        if (!work->input.buffers.empty()) {
            view = work->input.buffers[0]->data().linearBlocks().front().map().get();
            if (view.capacity() > 0 && view.error() != C2_OK) {
                fail(work, view.error());
                return;
            }
            data = view.data();
            size = view.capacity();
        }
        const bool eos = (work->input.flags & C2FrameData::FLAG_END_OF_STREAM) != 0;
        const uint64_t index = work->input.ordinal.frameIndex.peeku();
        std::vector<VaapiSession::Picture> pictures;
        if (int32_t r = mSession->decode(data, size, index, eos, &pictures); r != 0) {
            ALOGE("decode: %s", strerror(-r));
            fail(work, C2_CORRUPTED);
            return;
        }
        for (const VaapiSession::Picture& p : pictures) {
            if (!output(p, work, pool)) return;
        }
        // a work with no picture of its own: codec specific data, an empty buffer, the end of the stream
        if (work->workletsProcessed == 0u &&
            (size == 0 || eos || (work->input.flags & C2FrameData::FLAG_CODEC_CONFIG) != 0)) {
            fillEmpty(work);
        }
    }

    c2_status_t drain(uint32_t drainMode, const std::shared_ptr<C2BlockPool>& pool) override {
        if (drainMode == NO_DRAIN) return C2_OK;
        if (drainMode == DRAIN_CHAIN) return C2_OMITTED;
        std::vector<VaapiSession::Picture> pictures;
        if (mSession->decode(nullptr, 0, 0, true, &pictures) != 0) return C2_CORRUPTED;
        for (const VaapiSession::Picture& p : pictures) {
            if (!output(p, nullptr, pool)) return C2_CORRUPTED;
        }
        return C2_OK;
    }

private:
    void fail(const std::unique_ptr<C2Work>& work, c2_status_t err) {
        mSignalledError = true;
        work->workletsProcessed = 1u;
        work->result = err;
    }

    static void fillEmpty(const std::unique_ptr<C2Work>& work) {
        work->worklets.front()->output.flags =
                (C2FrameData::flags_t)(work->input.flags & C2FrameData::FLAG_END_OF_STREAM);
        work->worklets.front()->output.buffers.clear();
        work->worklets.front()->output.ordinal = work->input.ordinal;
        work->workletsProcessed = 1u;
    }

    // picture p into a block of the pool, to the work of its input (the current one, or a pending one)
    bool output(const VaapiSession::Picture& p, const std::unique_ptr<C2Work>& work,
                const std::shared_ptr<C2BlockPool>& pool) {
        if (p.width != mWidth || p.height != mHeight) {
            mWidth = p.width;
            mHeight = p.height;
            C2StreamPictureSizeInfo::output size(0u, mWidth, mHeight);
            std::vector<std::unique_ptr<C2SettingResult>> failures;
            if (mIntf->config({&size}, C2_MAY_BLOCK, &failures) != C2_OK) {
                ALOGE("cannot set the picture size %ux%u", mWidth, mHeight);
                mSession->drop(p);
                if (work) fail(work, C2_CORRUPTED);
                return false;
            }
            if (work) work->worklets.front()->output.configUpdate.push_back(C2Param::Copy(size));
        }
        std::shared_ptr<C2GraphicBlock> block;
        const C2MemoryUsage usage = {C2MemoryUsage::CPU_READ, C2MemoryUsage::CPU_WRITE};
        c2_status_t err = pool->fetchGraphicBlock(mWidth, mHeight, HAL_PIXEL_FORMAT_YCBCR_420_888, usage, &block);
        int32_t fd = -1;
        uint32_t offset[2], pitch[2];
        if (err == C2_OK && !nv12Layout(*block, &fd, offset, pitch)) {
            ALOGE("the output block is no linear NV12 buffer");
            err = C2_CORRUPTED;
        }
        if (err == C2_OK && mSession->output(p, fd, offset, pitch) != 0) err = C2_CORRUPTED;
        if (fd >= 0) close(fd);
        if (err != C2_OK) {
            ALOGE("output of picture %u: %d", p.id, err);
            if (block == nullptr) mSession->drop(p);
            if (work) fail(work, err);
            return false;
        }
        std::shared_ptr<C2Buffer> buffer = createGraphicBuffer(std::move(block), C2Rect(mWidth, mHeight));
        auto fill = [buffer](const std::unique_ptr<C2Work>& w) {
            w->worklets.front()->output.flags = (C2FrameData::flags_t)0;
            w->worklets.front()->output.buffers.clear();
            w->worklets.front()->output.buffers.push_back(buffer);
            w->worklets.front()->output.ordinal = w->input.ordinal;
            w->workletsProcessed = 1u;
        };
        if (work && work->input.ordinal.frameIndex.peeku() == p.tag) {
            if ((work->input.flags & C2FrameData::FLAG_END_OF_STREAM) != 0) {
                // the picture of the last input: sent ahead, the work itself ends the stream (C2SoftAvcDec does so)
                const C2WorkOrdinalStruct ordinal = work->input.ordinal;
                cloneAndSend(p.tag, work, [buffer, ordinal](const std::unique_ptr<C2Work>& w) {
                    w->worklets.front()->output.flags = C2FrameData::FLAG_INCOMPLETE;
                    w->worklets.front()->output.buffers.clear();
                    w->worklets.front()->output.buffers.push_back(buffer);
                    w->worklets.front()->output.ordinal = ordinal;
                    w->workletsProcessed = 1u;
                    w->result = C2_OK;
                });
            } else {
                fill(work);
            }
        } else {
            finish(p.tag, fill);
        }
        return true;
    }

    const DecoderKind& mKind;
    const std::shared_ptr<Intf> mIntf;
    std::unique_ptr<VaapiSession> mSession;
    bool mSignalledError = false;
    uint32_t mWidth = 0, mHeight = 0;
};

}  // namespace

const std::vector<DecoderKind>& decoderKinds() {
    using C = C2Config;
    static const std::vector<DecoderKind> kinds = {
            {"c2.ahl.avc.decoder", MEDIA_MIMETYPE_VIDEO_AVC, AHL_VAAPI_AVC,
             {C::PROFILE_AVC_CONSTRAINED_BASELINE, C::PROFILE_AVC_BASELINE, C::PROFILE_AVC_MAIN,
              C::PROFILE_AVC_CONSTRAINED_HIGH, C::PROFILE_AVC_PROGRESSIVE_HIGH, C::PROFILE_AVC_HIGH},
             {C::LEVEL_AVC_5_2, C::LEVEL_AVC_1, C::LEVEL_AVC_1B, C::LEVEL_AVC_1_1, C::LEVEL_AVC_1_2, C::LEVEL_AVC_1_3,
              C::LEVEL_AVC_2, C::LEVEL_AVC_2_1, C::LEVEL_AVC_2_2, C::LEVEL_AVC_3, C::LEVEL_AVC_3_1, C::LEVEL_AVC_3_2,
              C::LEVEL_AVC_4, C::LEVEL_AVC_4_1, C::LEVEL_AVC_4_2, C::LEVEL_AVC_5, C::LEVEL_AVC_5_1},
             false},
            {"c2.ahl.hevc.decoder", MEDIA_MIMETYPE_VIDEO_HEVC, AHL_VAAPI_HEVC,   // C2SoftHevcDec.cpp
             {C::PROFILE_HEVC_MAIN, C::PROFILE_HEVC_MAIN_STILL},
             {C::LEVEL_HEVC_MAIN_5_1, C::LEVEL_HEVC_MAIN_1, C::LEVEL_HEVC_MAIN_2, C::LEVEL_HEVC_MAIN_2_1,
              C::LEVEL_HEVC_MAIN_3, C::LEVEL_HEVC_MAIN_3_1, C::LEVEL_HEVC_MAIN_4, C::LEVEL_HEVC_MAIN_4_1,
              C::LEVEL_HEVC_MAIN_5, C::LEVEL_HEVC_MAIN_5_2, C::LEVEL_HEVC_HIGH_4, C::LEVEL_HEVC_HIGH_4_1,
              C::LEVEL_HEVC_HIGH_5, C::LEVEL_HEVC_HIGH_5_1, C::LEVEL_HEVC_HIGH_5_2},
             false},
            {"c2.ahl.vp9.decoder", MEDIA_MIMETYPE_VIDEO_VP9, AHL_VAAPI_VP9,   // C2SoftVpxDec.cpp
             {C::PROFILE_VP9_0},
             {C::LEVEL_VP9_5, C::LEVEL_VP9_1, C::LEVEL_VP9_1_1, C::LEVEL_VP9_2, C::LEVEL_VP9_2_1, C::LEVEL_VP9_3,
              C::LEVEL_VP9_3_1, C::LEVEL_VP9_4, C::LEVEL_VP9_4_1},
             true},
            {"c2.ahl.av1.decoder", MEDIA_MIMETYPE_VIDEO_AV1, AHL_VAAPI_AV1,   // C2SoftGav1Dec.cpp
             {C::PROFILE_AV1_0},
             {C::LEVEL_AV1_2_1, C::LEVEL_AV1_2, C::LEVEL_AV1_2_2, C::LEVEL_AV1_2_3, C::LEVEL_AV1_3, C::LEVEL_AV1_3_1,
              C::LEVEL_AV1_3_2, C::LEVEL_AV1_3_3, C::LEVEL_AV1_4, C::LEVEL_AV1_4_1, C::LEVEL_AV1_4_2,
              C::LEVEL_AV1_4_3, C::LEVEL_AV1_5, C::LEVEL_AV1_5_1, C::LEVEL_AV1_5_2, C::LEVEL_AV1_5_3},
             true},
    };
    return kinds;
}

std::shared_ptr<C2Component> createDecoder(const DecoderKind& kind, c2_node_id_t id,
                                           const std::shared_ptr<C2ReflectorHelper>& reflector) {
    return std::make_shared<Decoder>(kind, id, std::make_shared<Intf>(reflector, kind));
}

std::shared_ptr<C2ComponentInterface> createDecoderInterface(const DecoderKind& kind, c2_node_id_t id,
                                                             const std::shared_ptr<C2ReflectorHelper>& reflector) {
    return std::make_shared<SimpleInterface<Intf>>(kind.name, id, std::make_shared<Intf>(reflector, kind));
}

}  // namespace ahl::codec2
