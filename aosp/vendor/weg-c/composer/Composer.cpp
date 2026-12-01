// The compositor as AOSP's libgui sees it (ISurfaceComposer), in the app's process: so far its vsync, from the window layer
// (libwlwin, native/vsync.c). DisplayEventReceiver, DisplayEventDispatcher and Choreographer are AOSP's. The connections are
// those of SurfaceFlinger's EventThread: a vsync once per request (or every Nth, setVsyncRate), events through a BitTube.
#include <android/gui/BnDisplayEventConnection.h>
#include <android/gui/BnScreenCaptureListener.h>
#include <android/gui/BnSurfaceComposer.h>
#include <android/gui/BnSurfaceComposerClient.h>
#include <android/gui/BnWindowInfosPublisher.h>
#include <android/gui/ISurfaceComposer.h>
#include <binder/Binder.h>
#include <dlfcn.h>
#include <gui/DisplayEventReceiver.h>
#include <gui/ISurfaceComposer.h>
#include <gui/SurfaceComposerClient.h>
#include <private/gui/BitTube.h>
#include <private/gui/ComposerService.h>
#include <private/gui/ComposerServiceAIDL.h>
#include <ui/DisplayId.h>
#include <utils/Timers.h>

#include <time.h>

#include "Layers.h"
#include "wegc_wl.h"

#include <algorithm>
#include <atomic>
#include <future>
#include <mutex>
#include <semaphore>
#include <thread>
#include <vector>

namespace android {
namespace {

using gui::VsyncEventData;

class Connection;
std::mutex sMutex;
std::vector<wp<Connection>> sConnections;
VsyncEventData sLast{};
uint32_t sCount;
int64_t sVsyncId;

// a process without the window layer (a service of an app in the background): 60 Hz, as a display would
void timerVsync(void (*fn)(int64_t ts, int64_t period, int64_t expected)) {
    static constexpr int64_t kPeriod = 16666667;
    static std::atomic<bool> pending = false;
    if (pending.exchange(true)) return;
    static std::binary_semaphore asked(0);
    static std::thread* thread = new std::thread([fn] {
        for (;;) {
            asked.acquire();
            const int64_t ts = (systemTime(SYSTEM_TIME_MONOTONIC) / kPeriod + 1) * kPeriod;
            const timespec t = {static_cast<time_t>(ts / 1000000000), static_cast<long>(ts % 1000000000)};
            clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &t, nullptr);
            pending = false;
            fn(ts, kPeriod, ts + kPeriod);
        }
    });
    (void)thread;
    asked.release();
}

using Request = void (*)(void (*)(int64_t ts, int64_t period, int64_t expected));
Request vsyncRequest() {
    static Request request = [] {
        void* lib = dlopen("libwlwin.so", RTLD_NOW | RTLD_NOLOAD);
        void* f = lib ? dlsym(lib, "wegc_vsync_request") : nullptr;
        return f ? reinterpret_cast<Request>(f) : timerVsync;
    }();
    return request;
}
void onVsync(int64_t ts, int64_t period, int64_t expected);

class Connection : public gui::BnDisplayEventConnection {
public:
    Connection() : mChannel(gui::BitTube::DefaultSize) {}
    ~Connection() override {
        std::scoped_lock lock(sMutex);
        std::erase_if(sConnections, [&](const wp<Connection>& c) { return c.unsafe_get() == this; });
    }
    binder::Status stealReceiveChannel(gui::BitTube* outChannel) override {
        std::scoped_lock lock(sMutex);
        if (mChannel.initCheck() != NO_ERROR) return binder::Status::fromStatusT(NAME_NOT_FOUND);
        outChannel->setReceiveFd(mChannel.moveReceiveFd());
        outChannel->setSendFd(base::unique_fd(dup(mChannel.getSendFd())));
        return binder::Status::ok();
    }
    binder::Status setVsyncRate(int32_t count) override {
        {
            std::scoped_lock lock(sMutex);
            mRate = std::max(count, 0);
        }
        if (count > 0) vsyncRequest()(onVsync);
        return binder::Status::ok();
    }
    binder::Status requestNextVsync() override {
        {
            std::scoped_lock lock(sMutex);
            mRequested = true;
        }
        vsyncRequest()(onVsync);
        return binder::Status::ok();
    }
    binder::Status getLatestVsyncEventData(gui::ParcelableVsyncEventData* out) override;
    binder::Status getSchedulingPolicy(gui::SchedulingPolicy*) override {
        return binder::Status::fromExceptionCode(binder::Status::EX_UNSUPPORTED_OPERATION);
    }

    gui::BitTube mChannel;
    int32_t mRate = 0;
    bool mRequested = false;
};

// as EventThread::generateFrameTimeline: the frame for `expected` and the later ones up to kEarlyLatchMaxThreshold (100 ms)
struct FrameTime {
    int64_t id;
    nsecs_t from;
} sFrameTimes[256];
VsyncEventData frameTimelines(int64_t period, int64_t expected, int64_t now) {
    VsyncEventData d{};
    d.frameInterval = period;
    d.preferredFrameTimelineIndex = 0;
    while (d.frameTimelinesLength < VsyncEventData::kFrameTimelinesCapacity) {
        const int64_t after = d.frameTimelinesLength * period;
        if (after >= ms2ns(100)) break;
        // what is committed before the interval it is shown after, is shown then; the compositor takes the frames a little earlier
        ++sVsyncId;
        sFrameTimes[sVsyncId % 256] = {sVsyncId, now + after};
        d.frameTimelines[d.frameTimelinesLength++] = {.vsyncId = sVsyncId,
                                                      .deadlineTimestamp = expected + after - std::min(period / 16, ms2ns(1)),
                                                      .expectedPresentationTime = expected + after};
    }
    return d;
}

void onVsync(int64_t ts, int64_t period, int64_t expected) {
    std::vector<sp<Connection>> all, to;   // none of them ends under the mutex (~Connection takes it)
    DisplayEventReceiver::Event event{};
    bool more = false;
    {
        std::scoped_lock lock(sMutex);
        sLast = frameTimelines(period, expected, ts);
        event.header = {DisplayEventType::DISPLAY_EVENT_VSYNC, PhysicalDisplayId::fromPort(0), ts};
        event.vsync.count = ++sCount;
        event.vsync.vsyncData = sLast;
        for (const wp<Connection>& w : sConnections) {
            sp<Connection> c = w.promote();
            if (!c) continue;
            all.push_back(c);
            more |= c->mRate > 0;
            if (c->mRequested || (c->mRate > 0 && sCount % c->mRate == 0)) to.push_back(c);
            c->mRequested = false;
        }
    }
    if (more) vsyncRequest()(onVsync);
    for (const sp<Connection>& c : to) DisplayEventReceiver::sendEvents(&c->mChannel, &event, 1);
}

binder::Status Connection::getLatestVsyncEventData(gui::ParcelableVsyncEventData* out) {
    std::scoped_lock lock(sMutex);
    const int64_t period = sLast.frameInterval > 0 ? sLast.frameInterval : 16666667;
    int64_t expected = sLast.frameTimelinesLength ? sLast.preferredExpectedPresentationTime() : 0;
    const int64_t now = systemTime(SYSTEM_TIME_MONOTONIC);
    if (expected <= now) expected += (now - expected) / period * period + period;   // the next one
    out->vsync = frameTimelines(period, expected, now);
    return binder::Status::ok();
}

// SurfaceComposerClient's side of one: SurfaceSession in Java
class Client : public gui::BnSurfaceComposerClient {
    binder::Status createSurface(const std::string& name, int32_t flags, const sp<IBinder>& parent, const gui::LayerMetadata&,
                                 gui::CreateSurfaceResult* out) override {
        out->layerName = String16(name.c_str());
        out->transformHint = 0;
        return binder::Status::fromStatusT(wegc::createLayer(name, static_cast<uint32_t>(flags), parent, &out->handle, &out->layerId));
    }
    binder::Status clearLayerFrameStats(const sp<IBinder>&) override { return binder::Status::ok(); }
    binder::Status getLayerFrameStats(const sp<IBinder>&, gui::FrameStats*) override { return unsupported(); }
    binder::Status mirrorSurface(const sp<IBinder>&, const sp<IBinder>&, gui::CreateSurfaceResult*) override { return unsupported(); }
    binder::Status mirrorDisplay(int64_t, gui::CreateSurfaceResult*) override { return unsupported(); }
    binder::Status getSchedulingPolicy(gui::SchedulingPolicy*) override { return unsupported(); }
    static binder::Status unsupported() { return binder::Status::fromExceptionCode(binder::Status::EX_UNSUPPORTED_OPERATION); }
};

struct NoWindowInfos : gui::BnWindowInfosPublisher {
    binder::Status ackWindowInfosReceived(int64_t, int64_t) override { return binder::Status::ok(); }
};

constexpr int32_t kColorModeSrgb = 7;

// the display is the desktop's output (libwlwin), without it one of 1280x800 at 60 Hz
class Composer : public gui::BnSurfaceComposer {
    using Status = binder::Status;
    Status no() { return Status::fromExceptionCode(Status::EX_UNSUPPORTED_OPERATION); }
    Status createDisplayEventConnection(VsyncSource, EventRegistration, const sp<IBinder>&,
                                        sp<gui::IDisplayEventConnection>* out) override {
        auto c = sp<Connection>::make();
        std::scoped_lock lock(sMutex);
        sConnections.push_back(c);
        *out = c;
        return Status::ok();
    }
    Status createConnection(sp<gui::ISurfaceComposerClient>* out) override {
        *out = sp<Client>::make();
        return Status::ok();
    }
    Status getPhysicalDisplayIds(std::vector<int64_t>* out) override {
        out->push_back(static_cast<int64_t>(PhysicalDisplayId::fromPort(0).value));
        return Status::ok();
    }
    Status getPhysicalDisplayToken(int64_t id, sp<IBinder>* out) override {
        if (id == static_cast<int64_t>(PhysicalDisplayId::fromPort(0).value)) *out = mDisplay;
        return Status::ok();
    }
    static void output(int32_t o[5]) {
        static auto get = reinterpret_cast<decltype(&wegc_output)>(dlsym(dlopen("libwlwin.so", RTLD_NOW | RTLD_NOLOAD), "wegc_output"));
        o[0] = 1280, o[1] = 800, o[2] = 60000, o[3] = 1, o[4] = 0;
        if (get) get(o);
    }
    static gui::Size size(const int32_t o[5]) {
        gui::Size s;
        s.width = o[0];
        s.height = o[1];
        return s;
    }
    static gui::Rotation rotation(const int32_t o[5]) { return static_cast<gui::Rotation>((4 - (o[4] & 3)) & 3); }
    Status getDisplayState(const sp<IBinder>& display, gui::DisplayState* out) override {
        if (display != mDisplay) return Status::fromStatusT(NAME_NOT_FOUND);
        int32_t o[5];
        output(o);
        out->layerStack = 0;
        out->orientation = rotation(o);
        out->layerStackSpaceRect = size(o);
        if (o[4] & 1) std::swap(out->layerStackSpaceRect.width, out->layerStackSpaceRect.height);
        return Status::ok();
    }
    Status getStaticDisplayInfo(int64_t, gui::StaticDisplayInfo* out) override {
        int32_t o[5];
        output(o);
        out->connectionType = gui::DisplayConnectionType::Internal;
        out->port = 0;
        out->density = static_cast<float>(o[3]);
        out->secure = false;
        out->installOrientation = gui::Rotation::Rotation0;
        return Status::ok();
    }
    Status dynamicInfo(gui::DynamicDisplayInfo* out) {
        int32_t o[5];
        output(o);
        gui::DisplayMode m;
        m.id = 0;
        m.resolution = size(o);
        m.xDpi = m.yDpi = 160.f * static_cast<float>(o[3]);
        m.peakRefreshRate = m.vsyncRate = static_cast<float>(o[2]) / 1000.f;
        m.presentationDeadline = static_cast<int64_t>(1e12 / o[2]);
        m.group = 0;
        out->supportedDisplayModes = {m};
        out->activeDisplayModeId = 0;
        out->renderFrameRate = m.peakRefreshRate;
        out->supportedColorModes = {kColorModeSrgb};
        out->activeColorMode = kColorModeSrgb;
        out->preferredBootDisplayMode = 0;
        out->autoLowLatencyModeSupported = out->gameContentTypeSupported = out->hasArrSupport = false;
        out->supportedRefreshRates = {m.peakRefreshRate};
        return Status::ok();
    }
    Status getDynamicDisplayInfoFromId(int64_t, gui::DynamicDisplayInfo* out) override { return dynamicInfo(out); }
    Status getDynamicDisplayInfoFromToken(const sp<IBinder>& display, gui::DynamicDisplayInfo* out) override {
        return display == mDisplay ? dynamicInfo(out) : Status::fromStatusT(NAME_NOT_FOUND);
    }
    Status getSupportedFrameTimestamps(std::vector<gui::FrameEvent>*) override { return Status::ok(); }
    Status getMaxAcquiredBufferCount(int32_t* out) override {
        *out = 2;
        return Status::ok();
    }
    Status getProtectedContentSupport(bool* out) override { return *out = false, Status::ok(); }
    Status isWideColorDisplay(const sp<IBinder>&, bool* out) override { return *out = false, Status::ok(); }
    Status getCompositionPreference(gui::CompositionPreference* out) override {
        out->defaultDataspace = out->wideColorGamutDataspace = HAL_DATASPACE_V0_SRGB;
        out->defaultPixelFormat = out->wideColorGamutPixelFormat = HAL_PIXEL_FORMAT_RGBA_8888;
        return Status::ok();
    }
    Status getDisplayBrightnessSupport(const sp<IBinder>&, bool* out) override { return *out = false, Status::ok(); }
    Status getOverlaySupport(gui::OverlayProperties* out) override {
        out->supportMixedColorSpaces = false;
        return Status::ok();
    }
    Status getGpuContextPriority(int32_t* out) override { return *out = 0, Status::ok(); }
    Status addWindowInfosListener(const sp<gui::IWindowInfosListener>& l, gui::WindowInfosListenerInfo* out) override {
        wegc::addWindowInfosListener(l);
        out->listenerId = 0;
        out->windowInfosPublisher = sp<NoWindowInfos>::make();
        return Status::ok();
    }
    Status removeWindowInfosListener(const sp<gui::IWindowInfosListener>& l) override { return wegc::removeWindowInfosListener(l), Status::ok(); }
    Status addJankListener(const sp<IBinder>&, const sp<gui::IJankListener>&) override { return Status::ok(); }
    Status flushJankData(int32_t) override { return Status::ok(); }
    Status removeJankListener(int32_t, const sp<gui::IJankListener>&, int64_t) override { return Status::ok(); }
    Status addTunnelModeEnabledListener(const sp<gui::ITunnelModeEnabledListener>&) override { return Status::ok(); }
    Status removeTunnelModeEnabledListener(const sp<gui::ITunnelModeEnabledListener>&) override { return Status::ok(); }
    Status addHdrLayerInfoListener(const sp<IBinder>&, const sp<gui::IHdrLayerInfoListener>&) override { return Status::ok(); }
    Status removeHdrLayerInfoListener(const sp<IBinder>&, const sp<gui::IHdrLayerInfoListener>&) override { return Status::ok(); }
    Status addActivePictureListener(const sp<gui::IActivePictureListener>&) override { return Status::ok(); }
    Status removeActivePictureListener(const sp<gui::IActivePictureListener>&) override { return Status::ok(); }
    Status addFpsListener(int32_t, const sp<gui::IFpsListener>&) override { return Status::ok(); }
    Status removeFpsListener(const sp<gui::IFpsListener>&) override { return Status::ok(); }
    Status getStalledTransactionInfo(int32_t, std::optional<gui::StalledTransactionInfo>*) override { return Status::ok(); }
    Status captureLayersSync(const gui::LayerCaptureArgs& args, gui::ScreenCaptureResults* out) override {
        struct Wait : gui::BnScreenCaptureListener {
            Status onScreenCaptureCompleted(const gui::ScreenCaptureResults& r) override {
                result.set_value(r);
                return Status::ok();
            }
            std::promise<gui::ScreenCaptureResults> result;
        };
        sp<Wait> wait = sp<Wait>::make();
        auto result = wait->result.get_future();
        if (Status s = wegc::captureLayers(args, wait); !s.isOk()) return s;
        if (result.wait_for(std::chrono::seconds(5)) != std::future_status::ready) return Status::fromStatusT(TIMED_OUT);
        *out = result.get();
        return Status::ok();
    }
    Status captureLayers(const gui::LayerCaptureArgs& args, const sp<gui::IScreenCaptureListener>& l) override { return wegc::captureLayers(args, l); }
    Status captureDisplay(const gui::DisplayCaptureArgs&, const sp<gui::IScreenCaptureListener>& l) override { return captured(l); }
    Status captureDisplayById(int64_t, const gui::CaptureArgs&, const sp<gui::IScreenCaptureListener>& l) override { return captured(l); }
    Status captured(const sp<gui::IScreenCaptureListener>& l) {   // an app does not see the desktop
        gui::ScreenCaptureResults r;
        r.fenceResult = base::unexpected(PERMISSION_DENIED);
        return l->onScreenCaptureCompleted(r);
    }
    // displays and the system's settings of SurfaceFlinger are the desktop's
    Status bootFinished() override { return no(); }
    Status createVirtualDisplay(const ::std::string&, bool, gui::ISurfaceComposer::OptimizationPolicy, const ::std::string&, float, sp<IBinder>*) override { return no(); }
    Status destroyVirtualDisplay(const sp<IBinder>&) override { return no(); }
    Status setPowerMode(const sp<IBinder>&, int32_t) override { return no(); }
    Status getDisplayStats(const sp<IBinder>&, gui::DisplayStatInfo*) override { return no(); }
    Status getDisplayNativePrimaries(const sp<IBinder>&, gui::DisplayPrimaries*) override { return no(); }
    Status setActiveColorMode(const sp<IBinder>&, int32_t) override { return no(); }
    Status setBootDisplayMode(const sp<IBinder>&, int32_t) override { return no(); }
    Status clearBootDisplayMode(const sp<IBinder>&) override { return no(); }
    Status getBootDisplayModeSupport(bool*) override { return no(); }
    Status getHdrConversionCapabilities(::std::vector<gui::HdrConversionCapability>*) override { return no(); }
    Status setHdrConversionStrategy(const gui::HdrConversionStrategy&, int32_t*) override { return no(); }
    Status getHdrOutputConversionSupport(bool*) override { return no(); }
    Status setAutoLowLatencyMode(const sp<IBinder>&, bool) override { return no(); }
    Status setGameContentType(const sp<IBinder>&, bool) override { return no(); }
    Status getMaxLayerPictureProfiles(const sp<IBinder>&, int32_t*) override { return no(); }
    Status clearAnimationFrameStats() override { return no(); }
    Status getAnimationFrameStats(gui::FrameStats*) override { return no(); }
    Status overrideHdrTypes(const sp<IBinder>&, const ::std::vector<int32_t>&) override { return no(); }
    Status onPullAtom(int32_t, gui::PullAtomData*) override { return no(); }
    Status getDisplayedContentSamplingAttributes(const sp<IBinder>&, gui::ContentSamplingAttributes*) override { return no(); }
    Status setDisplayContentSamplingEnabled(const sp<IBinder>&, bool, int8_t, int64_t) override { return no(); }
    Status getDisplayedContentSample(const sp<IBinder>&, int64_t, int64_t, gui::DisplayedFrameStats*) override { return no(); }
    Status addRegionSamplingListener(const gui::ARect&, const sp<IBinder>&, const sp<gui::IRegionSamplingListener>&) override { return no(); }
    Status addRegionSamplingListenerWithStopLayerId(const gui::ARect&, int32_t, const sp<gui::IRegionSamplingListener>&) override { return no(); }
    Status removeRegionSamplingListener(const sp<gui::IRegionSamplingListener>&) override { return no(); }
    Status getRegionSamplingListeners(::std::vector<gui::RegionSamplingDescriptor>*) override { return no(); }
    Status setDesiredDisplayModeSpecs(const sp<IBinder>&, const gui::DisplayModeSpecs&) override { return no(); }
    Status getDesiredDisplayModeSpecs(const sp<IBinder>&, gui::DisplayModeSpecs*) override { return no(); }
    Status setDisplayBrightness(const sp<IBinder>&, const gui::DisplayBrightness&) override { return no(); }
    Status notifyPowerBoost(int32_t) override { return no(); }
    Status setGlobalShadowSettings(const gui::Color&, const gui::Color&, float, float, float) override { return no(); }
    Status getDisplayDecorationSupport(const sp<IBinder>&, ::std::optional<gui::DisplayDecorationSupport>*) override { return no(); }
    Status setGameModeFrameRateOverride(int32_t, float) override { return no(); }
    Status setGameDefaultFrameRateOverride(int32_t, float) override { return no(); }
    Status updateSmallAreaDetection(const ::std::vector<int32_t>&, const ::std::vector<float>&) override { return no(); }
    Status setSmallAreaDetectionThreshold(int32_t, float) override { return no(); }
    Status enableRefreshRateOverlay(bool) override { return no(); }
    Status setDebugFlash(int32_t) override { return no(); }
    Status scheduleComposite() override { return no(); }
    Status scheduleCommit() override { return no(); }
    Status forceClientComposition(bool) override { return no(); }
    Status getSchedulingPolicy(gui::SchedulingPolicy*) override { return no(); }
    Status notifyShutdown() override { return no(); }
    Status forcePacesetter(int64_t) override { return no(); }
    Status resetForcedPacesetter() override { return no(); }
    const sp<IBinder> mDisplay = sp<BBinder>::make();
};

} // namespace
namespace wegc {
nsecs_t frameTime(int64_t vsyncId) {
    std::scoped_lock lock(sMutex);
    const FrameTime& f = sFrameTimes[static_cast<uint64_t>(vsyncId) % 256];
    return f.id == vsyncId && vsyncId > 0 ? f.from : 0;
}
} // namespace wegc
namespace {

class LegacyComposer : public BnSurfaceComposer {
    status_t setTransactionState(TransactionState&& state, const sp<IBinder>& applyToken) override {
        return wegc::setTransactionState(std::move(state), applyToken);
    }
};

} // namespace

// libgui's SurfaceComposerClient asks the service manager for these on a device
sp<IBinder> wegcComposer(const String16& name) {
    static const sp<Composer> composer = sp<Composer>::make();
    static const sp<LegacyComposer> legacy = sp<LegacyComposer>::make();
    if (name == String16("SurfaceFlinger")) return IInterface::asBinder(legacy);
    return IInterface::asBinder(composer);
}

} // namespace android
