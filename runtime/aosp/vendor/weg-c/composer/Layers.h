// SurfaceControls of this process and what is applied to them (SurfaceFlinger's front end), on Wayland: the layers below a
// window are its wl_surface and wl_subsurfaces of it. A layer is reached by its handle only: who was given the handle may
// change the layer and put children below it, from whatever process; nothing else names a layer.
#pragma once
#include <android/gui/IScreenCaptureListener.h>
#include <android/gui/IWindowInfosListener.h>
#include <android/gui/LayerCaptureArgs.h>
#include <gui/Surface.h>
#include <gui/TransactionState.h>

struct wl_surface;

namespace android::wegc {

// SurfaceControl.Builder.build: a layer below `parent` (the process of the parent has it; null: no parent)
status_t createLayer(const std::string& name, uint32_t flags, const sp<IBinder>& parent, sp<IBinder>* handle, int32_t* id);
status_t setTransactionState(TransactionState&& state, const sp<IBinder>& applyToken);

// when a frame of this vsync id (Choreographer's) may be committed (Composer.cpp); 0: unknown
nsecs_t frameTime(int64_t vsyncId);

void addWindowInfosListener(const sp<gui::IWindowInfosListener>& listener);
void removeWindowInfosListener(const sp<gui::IWindowInfosListener>& listener);

// ScreenCapture of a layer and those below it; the result goes to the listener
binder::Status captureLayers(const gui::LayerCaptureArgs& args, const sp<gui::IScreenCaptureListener>& listener);

// the window layer: the layer of a window (main thread)
bool bindWindow(const sp<IBinder>& handle, int32_t window, int32_t scale120);
void scaleWindow(int32_t window, int32_t scale120);
void unbindWindow(int32_t window);
bool shownSize(int32_t window, int32_t* w, int32_t* h);   // logical, as last committed

// what is below the layer drawn into the Surface (a virtual display), null: no more
bool bindVirtual(const sp<IBinder>& handle, const sp<Surface>& target, int32_t width, int32_t height);

// a producer that commits its frames itself (a Vulkan swapchain): the layer's wl_surface; null: not a layer of this process
wl_surface* externalSurface(const sp<IBinder>& handle, const sp<Surface>& window);

} // namespace android::wegc
