// The composer3 HAL of AHL's Wayland bridge (AHL draft §8): AOSP's reference composer3 service (device/generic/goldfish
// hals/hwc3: IComposer, IComposerClient, displays, layers, vsync) with this frame composer behind it, chosen by
// ro.vendor.hwcomposer.mode=wayland (patch device-generic-goldfish-0001). One display; SurfaceFlinger composes all layers
// into the client target (CLIENT); every task of the display is its own xdg_toplevel showing its part of the client target
// through wp_viewporter, without a copy. composer3 carries no task id: which part is which task comes from the task list
// (ATMS's role), a line protocol on a Unix socket. The seat's input goes to InputFlinger's reader (EventHub source, §9).
#pragma once

#include <memory>

#include "FrameComposer.h"

namespace aidl::android::hardware::graphics::composer3::impl {

class WaylandFrameComposer : public FrameComposer {
   public:
    WaylandFrameComposer();
    ~WaylandFrameComposer() override;

    HWC3::Error init() override;
    HWC3::Error registerOnHotplugCallback(const HotplugCallback& cb) override;
    HWC3::Error unregisterOnHotplugCallback() override;
    HWC3::Error onDisplayCreate(Display* display) override;
    HWC3::Error onDisplayDestroy(Display* display) override;
    HWC3::Error onDisplayClientTargetSet(Display* display) override;
    HWC3::Error validateDisplay(Display* display, DisplayChanges* outChanges) override;
    HWC3::Error presentDisplay(
        Display* display, ::android::base::unique_fd* outDisplayFence,
        std::unordered_map<int64_t, ::android::base::unique_fd>* outLayerFences) override;
    HWC3::Error onActiveConfigChange(Display* display) override;

    struct State;

   private:
    std::unique_ptr<State> mState;
};

}  // namespace aidl::android::hardware::graphics::composer3::impl
