// The compositor as AOSP's libgui sees it (ISurfaceComposer), in the app's process: so far its vsync, from the window layer
// (libwlwin, native/vsync.c). DisplayEventReceiver, DisplayEventDispatcher and Choreographer are AOSP's. The connections are
// those of SurfaceFlinger's EventThread: a vsync once per request (or every Nth, setVsyncRate), events through a BitTube.
#include <android/gui/BnDisplayEventConnection.h>
#include <android/gui/ISurfaceComposer.h>
#include <binder/Binder.h>
#include <dlfcn.h>
#include <gui/DisplayEventReceiver.h>
#include <gui/ScreenCaptureResults.h>
#include <private/gui/BitTube.h>
#include <private/gui/ComposerServiceAIDL.h>
#include <ui/DisplayId.h>
#include <utils/Timers.h>

#include <time.h>

#include <algorithm>
#include <atomic>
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
VsyncEventData frameTimelines(int64_t period, int64_t expected) {
    VsyncEventData d{};
    d.frameInterval = period;
    d.preferredFrameTimelineIndex = 0;
    while (d.frameTimelinesLength < VsyncEventData::kFrameTimelinesCapacity) {
        const int64_t after = d.frameTimelinesLength * period;
        if (after >= ms2ns(100)) break;
        // what is committed before the interval it is shown after, is shown then
        d.frameTimelines[d.frameTimelinesLength++] = {.vsyncId = ++sVsyncId,
                                                      .deadlineTimestamp = expected + after,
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
        sLast = frameTimelines(period, expected);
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
    out->vsync = frameTimelines(period, expected);
    return binder::Status::ok();
}

class Composer : public gui::ISurfaceComposerDefault {
    binder::Status createDisplayEventConnection(VsyncSource, EventRegistration, const sp<IBinder>&,
                                                sp<gui::IDisplayEventConnection>* out) override {
        auto c = sp<Connection>::make();
        std::scoped_lock lock(sMutex);
        sConnections.push_back(c);
        *out = c;
        return binder::Status::ok();
    }
    IBinder* onAsBinder() override { return mBinder.get(); }
    const sp<IBinder> mBinder = sp<BBinder>::make();   // local: alive
};

} // namespace

// libgui's ComposerServiceAIDL (SurfaceComposerClient.cpp) asks the service manager for SurfaceFlingerAIDL
sp<gui::ISurfaceComposer> ComposerServiceAIDL::getComposerService() {
    static const sp<gui::ISurfaceComposer> composer = sp<Composer>::make();
    return composer;
}

// part of the interface's parcelables; there are no screen captures (libgui's needs libui's GraphicBuffer)
namespace gui {
status_t ScreenCaptureResults::writeToParcel(Parcel*) const { return INVALID_OPERATION; }
status_t ScreenCaptureResults::readFromParcel(const Parcel*) { return INVALID_OPERATION; }
} // namespace gui

} // namespace android
