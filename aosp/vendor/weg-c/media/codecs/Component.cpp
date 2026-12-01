// A component on the codec layer (wegc_codec.h), in the frame of AOSP's software components (SimpleC2Component: its thread,
// its queue, flush and drain)
#define LOG_TAG "wegc-codecs"
#include "Component.h"

#include <C2AllocatorGralloc.h>
#include <Codec2Mapper.h>
#include <SimpleC2Component.h>
#include <android/hardware_buffer.h>
#include <log/log.h>
#include <media/stagefright/foundation/ColorUtils.h>

#include <set>

#include "wegc_gralloc.h"

using namespace android;

namespace wegc {

namespace {

constexpr int kFormatP010 = 0x36;   // HAL_PIXEL_FORMAT_YCBCR_P010

void fill(const std::unique_ptr<C2Work>& work, uint32_t flags, const std::shared_ptr<C2Buffer>& buffer) {
    work->worklets.front()->output.flags = static_cast<C2FrameData::flags_t>(flags);
    work->worklets.front()->output.buffers.clear();
    work->worklets.front()->output.ordinal = work->input.ordinal;
    if (buffer) work->worklets.front()->output.buffers.push_back(buffer);
    work->workletsProcessed = 1u;
    work->result = C2_OK;
}

class Component : public SimpleC2Component {
public:
    Component(c2_node_id_t id, const std::shared_ptr<Interface>& interface)
          : SimpleC2Component(std::make_shared<SimpleInterface<Interface>>(interface->desc.name, id, interface)),
            mIntf(interface),
            mDesc(interface->desc) {}
    ~Component() override { close(); }

protected:
    c2_status_t onInit() override { return C2_OK; }
    c2_status_t onStop() override {
        close();
        return C2_OK;
    }
    void onReset() override { close(); }
    void onRelease() override { close(); }
    c2_status_t onFlush_sm() override {
        if (mCodec) codecs().flush(mCodec);
        mPending.clear();
        mPcm.clear();
        mAnchor = -1;
        return C2_OK;
    }

    void process(const std::unique_ptr<C2Work>& work, const std::shared_ptr<C2BlockPool>& pool) override {
        work->result = C2_OK;
        work->workletsProcessed = 0u;
        work->worklets.front()->output.flags = work->input.flags;
        work->worklets.front()->output.configUpdate.clear();
        if (mFailed || !open()) {
            mFailed = true;
            work->workletsProcessed = 1u;
            work->result = C2_CORRUPTED;
            return;
        }
        mWork = &work;
        mIndex = work->input.ordinal.frameIndex.peeku();
        mPool = pool;
        mBuffer = nullptr;
        mCurrentDone = false;
        const bool eos = work->input.flags & C2FrameData::FLAG_END_OF_STREAM;
        bool ok = true;
        if (mDesc.video && mDesc.encoder) ok = encodePicture(work);
        else {
            C2ReadView view = mDummyReadView;
            if (!work->input.buffers.empty() && work->input.buffers[0] && !work->input.buffers[0]->data().linearBlocks().empty()) {
                view = work->input.buffers[0]->data().linearBlocks().front().map().get();
                if (view.error()) {
                    work->workletsProcessed = 1u;
                    work->result = view.error();
                    return;
                }
            }
            const bool config = work->input.flags & C2FrameData::FLAG_CODEC_CONFIG;
            if (view.capacity() > 0 || eos) {
                if (mDesc.video && !config && view.capacity() > 0) mPending.insert(mIndex);
                if (!mDesc.video && mDesc.encoder && mAnchor < 0 && view.capacity() > 0) mAnchor = work->input.ordinal.timestamp.peekll();
                if (mRaw) pcm(view.data(), static_cast<int>(view.capacity()), mRate, mChannels);
                else if (view.capacity() > 0) ok = codecs().process(mCodec, view.data(), static_cast<int>(view.capacity()), mIndex, config ? WEGC_CODEC_CONFIG : 0) == 0;
            }
        }
        if (!ok) {
            mFailed = true;
            work->workletsProcessed = 1u;
            work->result = C2_CORRUPTED;
            return;
        }
        if (eos) codecs().drain(mCodec);
        end(work, eos);
        work->input.buffers.clear();
        mWork = nullptr;
        mPool = nullptr;
        mBuffer = nullptr;
    }

    c2_status_t drain(uint32_t mode, const std::shared_ptr<C2BlockPool>& pool) override {
        if (mode == NO_DRAIN) return C2_OK;
        if (mode == DRAIN_CHAIN) return C2_OMITTED;
        if (!mCodec) return C2_OK;
        mWork = nullptr;
        mIndex = ~0ull;
        mPool = pool;
        codecs().drain(mCodec);
        finishAll();
        mPool = nullptr;
        return C2_OK;
    }

private:
    const std::shared_ptr<Interface> mIntf;
    const wegc_codec_desc& mDesc;
    wegc_codec* mCodec = nullptr;
    bool mFailed = false;
    const bool mRaw = strcmp(mDesc.mime, "audio/raw") == 0;   // passes through
    std::set<uint64_t> mPending;   // video decoders: inputs without their picture
    // during process()
    const std::unique_ptr<C2Work>* mWork = nullptr;
    uint64_t mIndex = 0;
    std::shared_ptr<C2BlockPool> mPool;
    std::shared_ptr<C2Buffer> mBuffer;   // of the current work
    bool mCurrentDone = false;           // it went out before the work
    std::vector<uint8_t> mPcm;
    int mRate = 0, mChannels = 0, mBitrate = 0;
    struct Packet {
        std::shared_ptr<C2Buffer> buffer;
        uint64_t time;
    };
    std::vector<Packet> mPackets;        // audio encoders
    std::vector<uint8_t> mHeader;        // encoders: codec specific data not sent yet
    int64_t mAnchor = -1;                // audio encoders: time of the first input
    int mColors[4] = {-1, -1, -1, -1};

    bool open() {
        if (mCodec) return true;
        wegc_codec_config config;
        {
            Interface::Lock lock = mIntf->lock();
            config = mIntf->settings();
        }
        mBitrate = config.bitrate;
        if (mRaw) {
            mRate = config.rate;
            mChannels = config.channels;
        }
        const wegc_codec_sink sink = {
                .u = this,
                .picture = [](void* u, const wegc_frame* f) { static_cast<Component*>(u)->picture(*f); },
                .pcm = [](void* u, const uint8_t* data, int size, int rate, int channels, uint64_t) {
                    static_cast<Component*>(u)->pcm(data, size, rate, channels);
                },
                .packet = [](void* u, const uint8_t* data, int size, uint64_t tag, int flags) {
                    static_cast<Component*>(u)->packet(data, size, tag, flags);
                },
        };
        mCodec = codecs().open(&mDesc, &config, &sink);
        return mCodec != nullptr;
    }
    void close() {
        if (mCodec) codecs().close(mCodec);
        mCodec = nullptr;
        mFailed = false;
        mPending.clear();
        mPcm.clear();
        mPackets.clear();
        mHeader.clear();
        mAnchor = -1;
        mRate = mChannels = 0;
        mColors[0] = mColors[1] = mColors[2] = mColors[3] = -1;
    }

    // what the current work has got
    void end(const std::unique_ptr<C2Work>& work, bool eos) {
        uint32_t flags = eos ? C2FrameData::FLAG_END_OF_STREAM : 0;
        if (mDesc.video && !mDesc.encoder) {
            if (eos) {
                mPending.erase(mIndex);
                finishAll();
                fill(work, flags, mBuffer);
            } else if (mBuffer || mCurrentDone || mPending.count(mIndex) == 0) {
                fill(work, flags, mBuffer);
            }   // else it waits for its picture
            // those whose picture did not come (hidden, broken)
            uint32_t delay;
            {
                Interface::Lock lock = mIntf->lock();
                delay = mIntf->mActualOutputDelay->value;
            }
            while (mPending.size() > delay) {
                const uint64_t oldest = *mPending.begin();
                if (oldest == mIndex) break;
                mPending.erase(mPending.begin());
                finish(oldest, [](const std::unique_ptr<C2Work>& w) { fill(w, 0, nullptr); });
            }
        } else if (mDesc.video) {
            if (!mHeader.empty()) work->worklets.front()->output.configUpdate.push_back(header());
            if (mBuffer || mPending.count(mIndex) == 0 || eos) {
                mPending.erase(mIndex);
                if (eos) finishAll();
                fill(work, flags, mBuffer);
            }
        } else if (mDesc.encoder) {
            if (!mHeader.empty()) work->worklets.front()->output.configUpdate.push_back(header());
            for (size_t i = 0; i + 1 < mPackets.size(); i++) sendAhead(work, mPackets[i]);
            fill(work, flags, mPackets.empty() ? nullptr : mPackets.back().buffer);
            if (!mPackets.empty()) work->worklets.front()->output.ordinal.timestamp = mPackets.back().time;
            mPackets.clear();
        } else {
            fill(work, flags, pcmBuffer());
        }
    }

    std::unique_ptr<C2StreamInitDataInfo::output> header() {
        std::unique_ptr<C2StreamInitDataInfo::output> csd = C2StreamInitDataInfo::output::AllocUnique(mHeader.size(), 0u);
        memcpy(csd->m.value, mHeader.data(), mHeader.size());
        mHeader.clear();
        return csd;
    }
    void sendAhead(const std::unique_ptr<C2Work>& work, const Packet& p) {
        auto update = std::move(work->worklets.front()->output.configUpdate);
        work->worklets.front()->output.configUpdate.clear();
        cloneAndSend(mIndex, work, [&](const std::unique_ptr<C2Work>& w) {
            fill(w, C2FrameData::FLAG_INCOMPLETE, p.buffer);
            w->worklets.front()->output.ordinal.timestamp = p.time;
            w->worklets.front()->output.configUpdate = std::move(update);
        });
    }
    void finishAll() {
        for (uint64_t index : mPending)
            if (index != mIndex) finish(index, [](const std::unique_ptr<C2Work>& w) { fill(w, 0, nullptr); });
        mPending.clear();
    }

    // ---- decoded pictures ----
    std::shared_ptr<C2GraphicBlock> block(const wegc_frame& f, int format) {
        std::shared_ptr<C2GraphicBlock> b;
        const uint32_t w = static_cast<uint32_t>(f.width + 1) & ~1u, h = static_cast<uint32_t>(f.height + 1) & ~1u;
        const c2_status_t s = mPool->fetchGraphicBlock(w, h, static_cast<uint32_t>(format), {C2MemoryUsage::CPU_READ, C2MemoryUsage::CPU_WRITE}, &b);
        if (s != C2_OK) ALOGE("%s: no buffer for a picture (%d)", mDesc.name, s);
        return s == C2_OK ? b : nullptr;
    }
    bool draw(const wegc_frame& f, const std::shared_ptr<C2GraphicBlock>& b, int format) {
        if (f.hw) {
            native_handle_t* h = UnwrapNativeCodec2GrallocHandle(b->handle());
            const wegc_buffer* g = wegc_buffer_of(h);
            const bool done = g && g->dmabuf && g->planes >= 2 &&
                    codecs().blit(&f, wegc_buffer_fd(h), g->fourcc, static_cast<uint32_t>(g->size), g->offset, g->pitch,
                                  static_cast<int>(b->width()), static_cast<int>(b->height())) == 0;
            native_handle_delete(h);
            if (done) return true;
        }
        C2GraphicView view = b->map().get();
        if (view.error()) return false;
        const C2PlanarLayout& l = view.layout();
        uint8_t* u = view.data()[C2PlanarLayout::PLANE_U];
        uint8_t* v = view.data()[C2PlanarLayout::PLANE_V];
        return codecs().copy(&f, view.data()[C2PlanarLayout::PLANE_Y], u < v ? u : v, l.planes[C2PlanarLayout::PLANE_Y].rowInc,
                             l.planes[C2PlanarLayout::PLANE_U].rowInc, format == kFormatP010) == 0;
    }
    void picture(const wegc_frame& f) {
        if (f.width <= 0 || f.height <= 0 || !mPool) return;
        std::vector<std::unique_ptr<C2Param>> updates;
        bool resized, ten;   // ten bits only if the client asked for P010, as AOSP's decoders
        {
            Interface::Lock lock = mIntf->lock();
            ten = f.ten_bit && mIntf->mPixelFormat->value == kFormatP010;
            resized = mIntf->mSize->width != static_cast<uint32_t>(f.width) || mIntf->mSize->height != static_cast<uint32_t>(f.height);
        }
        if (resized) {
            C2StreamPictureSizeInfo::output size(0u, static_cast<uint32_t>(f.width), static_cast<uint32_t>(f.height));
            std::vector<std::unique_ptr<C2SettingResult>> failures;
            if (mIntf->config({&size}, C2_MAY_BLOCK, &failures) != C2_OK) return;
            updates.push_back(C2Param::Copy(size));
        }
        colors(f);
        const int format = ten ? kFormatP010 : WEGC_FORMAT_NV12;
        std::shared_ptr<C2GraphicBlock> b = block(f, format);
        if (!b || !draw(f, b, format)) return;
        std::shared_ptr<C2Buffer> buffer = createGraphicBuffer(b, C2Rect(static_cast<uint32_t>(f.width), static_cast<uint32_t>(f.height)));
        {
            Interface::Lock lock = mIntf->lock();
            buffer->setInfo(mIntf->mColorAspects);
        }
        // in the order of presentation: the current one's goes out when another comes
        if (mWork && mBuffer) {
            std::shared_ptr<C2Buffer> first = std::move(mBuffer);
            mBuffer = nullptr;
            mCurrentDone = true;
            auto update = std::move((*mWork)->worklets.front()->output.configUpdate);
            (*mWork)->worklets.front()->output.configUpdate.clear();
            cloneAndSend(mIndex, *mWork, [&](const std::unique_ptr<C2Work>& w) {
                fill(w, C2FrameData::FLAG_INCOMPLETE, first);
                w->worklets.front()->output.configUpdate = std::move(update);
            });
        }
        if (mWork && f.tag == mIndex) {
            mPending.erase(mIndex);
            mBuffer = buffer;
            for (auto& u : updates) (*mWork)->worklets.front()->output.configUpdate.push_back(std::move(u));
        } else if (mPending.erase(f.tag)) {
            finish(f.tag, [&](const std::unique_ptr<C2Work>& w) {
                fill(w, 0, buffer);
                for (auto& u : updates) w->worklets.front()->output.configUpdate.push_back(std::move(u));
            });
        }
    }
    void colors(const wegc_frame& f) {
        const int c[4] = {f.full_range, f.primaries, f.transfer, f.matrix};
        if (memcmp(c, mColors, sizeof c) == 0) return;
        memcpy(mColors, c, sizeof c);
        ColorAspects a;
        C2StreamColorAspectsInfo::input coded = {0u};
        ColorUtils::convertIsoColorAspectsToCodecAspects(f.primaries, f.transfer, f.matrix, f.full_range, a);
        if (!C2Mapper::map(a.mPrimaries, &coded.primaries)) coded.primaries = C2Color::PRIMARIES_UNSPECIFIED;
        if (!C2Mapper::map(a.mRange, &coded.range)) coded.range = C2Color::RANGE_UNSPECIFIED;
        if (!C2Mapper::map(a.mMatrixCoeffs, &coded.matrix)) coded.matrix = C2Color::MATRIX_UNSPECIFIED;
        if (!C2Mapper::map(a.mTransfer, &coded.transfer)) coded.transfer = C2Color::TRANSFER_UNSPECIFIED;
        std::vector<std::unique_ptr<C2SettingResult>> failures;
        (void)mIntf->config({&coded}, C2_MAY_BLOCK, &failures);
    }

    // ---- decoded sound ----
    void pcm(const uint8_t* data, int size, int rate, int channels) {
        mPcm.insert(mPcm.end(), data, data + size);
        if (!mWork || (rate == mRate && channels == mChannels)) return;
        mRate = rate;
        mChannels = channels;
        C2StreamSampleRateInfo::output r(0u, static_cast<uint32_t>(rate));
        C2StreamChannelCountInfo::output c(0u, static_cast<uint32_t>(channels));
        std::vector<std::unique_ptr<C2SettingResult>> failures;
        (void)mIntf->config({&r, &c}, C2_MAY_BLOCK, &failures);
        (*mWork)->worklets.front()->output.configUpdate.push_back(C2Param::Copy(r));
        (*mWork)->worklets.front()->output.configUpdate.push_back(C2Param::Copy(c));
    }
    std::shared_ptr<C2Buffer> linear(const uint8_t* data, size_t size) {
        std::shared_ptr<C2LinearBlock> b;
        if (mPool->fetchLinearBlock(static_cast<uint32_t>(size), {C2MemoryUsage::CPU_READ, C2MemoryUsage::CPU_WRITE}, &b) != C2_OK) return nullptr;
        C2WriteView view = b->map().get();
        if (view.error()) return nullptr;
        memcpy(view.data(), data, size);
        return createLinearBuffer(b, 0, size);
    }
    std::shared_ptr<C2Buffer> pcmBuffer() {
        if (mPcm.empty()) return nullptr;
        std::shared_ptr<C2Buffer> b = linear(mPcm.data(), mPcm.size());
        mPcm.clear();
        return b;
    }

    // ---- encoders ----
    bool encodePicture(const std::unique_ptr<C2Work>& work) {
        std::shared_ptr<C2StreamRequestSyncFrameTuning::output> sync;
        uint32_t bitrate;
        {
            Interface::Lock lock = mIntf->lock();
            sync = mIntf->mRequestSync;
            bitrate = mIntf->mBitrate->value;
        }
        if (sync->value) {
            codecs().requestKey(mCodec);
            C2StreamRequestSyncFrameTuning::output clear(0u, C2_FALSE);
            std::vector<std::unique_ptr<C2SettingResult>> failures;
            (void)mIntf->config({&clear}, C2_MAY_BLOCK, &failures);
        }
        if (static_cast<int>(bitrate) != mBitrate) codecs().setBitrate(mCodec, mBitrate = static_cast<int>(bitrate));
        if (work->input.buffers.empty() || !work->input.buffers[0]) return true;
        const std::vector<C2ConstGraphicBlock> blocks = work->input.buffers[0]->data().graphicBlocks();
        if (blocks.empty()) return true;
        const C2GraphicView view = blocks[0].map().get();
        if (view.error()) {
            ALOGE("%s: input buffer not readable (%d)", mDesc.name, view.error());
            return false;
        }
        const C2PlanarLayout& l = view.layout();
        const C2Rect crop = blocks[0].crop();
        wegc_picture p = {.width = static_cast<int>(crop.width), .height = static_cast<int>(crop.height)};
        switch (l.type) {
            case C2PlanarLayout::TYPE_RGB:
            case C2PlanarLayout::TYPE_RGBA:
                p.y = view.data()[C2PlanarLayout::PLANE_R];
                p.y_stride = l.planes[C2PlanarLayout::PLANE_R].rowInc;
                p.ten_bit = l.planes[C2PlanarLayout::PLANE_R].bitDepth == 10;
                break;
            case C2PlanarLayout::TYPE_YUV:
            case C2PlanarLayout::TYPE_YUVA:
                p.y = view.data()[C2PlanarLayout::PLANE_Y];
                p.u = view.data()[C2PlanarLayout::PLANE_U];
                p.v = view.data()[C2PlanarLayout::PLANE_V];
                p.y_stride = l.planes[C2PlanarLayout::PLANE_Y].rowInc;
                p.uv_stride = l.planes[C2PlanarLayout::PLANE_U].rowInc;
                p.uv_step = l.planes[C2PlanarLayout::PLANE_U].colInc;
                break;
            default: return false;
        }
        mPending.insert(mIndex);
        return codecs().encode(mCodec, &p, mIndex, work->input.ordinal.timestamp.peekll()) == 0;
    }
    void packet(const uint8_t* data, int size, uint64_t tag, int flags) {
        if (flags & WEGC_CODEC_CONFIG) {
            mHeader.assign(data, data + size);
            return;
        }
        if (!mPool) return;
        std::shared_ptr<C2Buffer> b = linear(data, static_cast<size_t>(size));
        if (!b) return;
        if (!mDesc.video) {
            mPackets.push_back({b, static_cast<uint64_t>((mAnchor < 0 ? 0 : mAnchor)) + tag});
            return;
        }
        if (flags & WEGC_CODEC_KEY) b->setInfo(std::make_shared<C2StreamPictureTypeMaskInfo::output>(0u, C2Config::SYNC_FRAME));
        if (mWork && tag == mIndex) mBuffer = b;
        else if (mPending.erase(tag)) finish(tag, [&](const std::unique_ptr<C2Work>& w) { fill(w, 0, b); });
    }
};

}  // namespace

std::shared_ptr<C2Component> createComponent(c2_node_id_t id, const std::shared_ptr<Interface>& interface) {
    return std::make_shared<Component>(id, interface);
}

}  // namespace wegc
