// The composer3 HAL of AHL's Wayland bridge (AHL draft §8): AOSP's reference composer3 service (device/generic/goldfish
// hals/hwc3: IComposer, IComposerClient, displays, layers, vsync) with this frame composer behind it, chosen by
// ro.vendor.hwcomposer.mode=wayland (patch device-generic-goldfish-0001). One display; every task of the display is its own
// xdg_toplevel, and the desktop composes: each layer of a task is a wl_subsurface of the task's window showing the layer's
// buffer without a copy (Composition DEVICE), so a window shows the layers of its task only, wherever the tasks lie on the
// display. Which layer is which task's: SurfaceFlinger's layers carry the task id WMS sets on a task's surface
// (frameworks-native-0022, Layer::getTaskId). Layers a subsurface cannot show, and those SurfaceFlinger composes itself
// (shadows, blur), are in the client target, which is the top surface of their task's window (its part of it, through
// wp_viewporter); layers of no task belong to the display and are in no window (AHL draft 7.3 §8, decision 9.12.2026). What the desktop does with a window (close, activate) goes to
// the broker (ahl.DesktopTasks), a line protocol on a Unix socket; the seat's input to InputFlinger's reader (EventHub
// source, §9). The display is as large as the desktop's output (findWaylandDisplays, the display finder of
// ro.vendor.hwcomposer.mode=wayland): the tasks lie side by side on it, each shown as its own window.
#pragma once

#include <memory>
#include <vector>

#include "DisplayFinder.h"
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

// The display of the Wayland bridge: one, the logical size and the refresh rate of the desktop's (first) output as init()
// found it, with the density of the no-op display (density per output: not yet); without a desktop the no-op display's
// size and rate. Its vsyncs follow the output a window is shown on (wp_presentation, Display::setVsyncTimeline).
HWC3::Error findWaylandDisplays(std::vector<DisplayMultiConfigs>* outDisplays);

}  // namespace aidl::android::hardware::graphics::composer3::impl
