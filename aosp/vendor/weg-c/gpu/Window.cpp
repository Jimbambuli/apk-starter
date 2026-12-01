// Natives of probe.Gpu: the window layer (probe.WindowLayer) gives a SurfaceControl the wl_surface of its window. And the
// Surfaces of libgui for EGL (libwegc_gl), Vulkan, media and camera, which have their C types only.
#include <binder/Parcel.h>
#include <gui/Surface.h>
#include <gui/SurfaceControl.h>
#include <jni.h>
#include <ui/GraphicBuffer.h>

#include <chrono>
#include <condition_variable>
#include <mutex>

#include "Layers.h"
#include "wegc_gralloc.h"
#include "wegc_wl.h"

native_handle_t* wegc_wrap(const wegc_planes* p, uint64_t usage);   // Gralloc.cpp

using namespace android;

namespace {
jboolean nBind(JNIEnv*, jclass, jlong sc, jint id, jint scale120) {
    auto* c = reinterpret_cast<SurfaceControl*>(sc);
    return c && wegc::bindWindow(c->getHandle(), id, scale120);
}
void nScale(JNIEnv*, jclass, jint id, jint scale120) { wegc::scaleWindow(id, scale120); }
void nUnbind(JNIEnv*, jclass, jint id) { wegc::unbindWindow(id); }
jlong nShown(JNIEnv*, jclass, jint id) {
    int32_t w = 0, h = 0;
    return wegc::shownSize(id, &w, &h) ? static_cast<jlong>(w) << 32 | h : 0;
}
} // namespace

// a producer of frames that it has itself (Mesa's, of EGL): each is attached to the queue, queued, and comes back detached
struct wegc_producer : SurfaceListener {
    explicit wegc_producer(const sp<Surface>& s) : surface(s) {}
    void onBufferReleased() override {
        std::lock_guard l(mutex);
        cond.notify_all();
    }
    bool needsReleaseNotify() override { return true; }
    void onBuffersDiscarded(const std::vector<sp<GraphicBuffer>>&) override {}
    void onBufferDetached(int) override {}
    sp<Surface> surface;   // (it keeps its listener)
    std::mutex mutex;
    std::condition_variable cond;
};

extern "C" {
#define EXPORT __attribute__((visibility("default")))
EXPORT wegc_producer* wegc_producer_open(ANativeWindow* window) {
    sp<Surface> s = sp<Surface>::fromExisting(static_cast<Surface*>(window));
    auto* p = new wegc_producer(s);
    p->incStrong(nullptr);
    if (s->connect(NATIVE_WINDOW_API_EGL, sp<SurfaceListener>::fromExisting(p)) == OK) return p;
    p->surface = nullptr;
    p->decStrong(nullptr);
    return nullptr;
}
EXPORT void wegc_producer_close(wegc_producer* p) {
    p->surface->disconnect(NATIVE_WINDOW_API_EGL);
    p->surface = nullptr;
    p->decStrong(nullptr);
}
EXPORT int wegc_producer_queue(wegc_producer* p, ANativeWindowBuffer* b, int fence) {
    if (p->surface->attachBuffer(b) != OK) {
        if (fence >= 0) close(fence);
        return -1;
    }
    ANativeWindow* w = p->surface.get();
    return w->queueBuffer(w, b, fence);
}
// a frame that is free again, with a reference, or null after ms
EXPORT ANativeWindowBuffer* wegc_producer_reclaim(wegc_producer* p, int ms) {
    const auto end = std::chrono::steady_clock::now() + std::chrono::milliseconds(ms);
    for (;;) {
        sp<GraphicBuffer> b;
        sp<Fence> fence;
        std::unique_lock l(p->mutex);
        l.unlock();
        if (p->surface->detachNextBuffer(&b, &fence) == OK && b) {
            if (fence) fence->wait(3000);
            b->incStrong(nullptr);
            return b->getNativeBuffer();
        }
        if (ms <= 0) return nullptr;
        l.lock();
        // (a release between the two is seen a little later)
        const auto now = std::chrono::steady_clock::now();
        if (now >= end) return nullptr;
        p->cond.wait_for(l, std::min<std::chrono::steady_clock::duration>(end - now, std::chrono::milliseconds(8)));
    }
}
EXPORT ANativeWindowBuffer* wegc_buffer_make(const wegc_planes* planes) {
    const uint64_t usage = GRALLOC_USAGE_HW_RENDER | GRALLOC_USAGE_HW_TEXTURE | GRALLOC_USAGE_HW_COMPOSER;
    native_handle_t* h = wegc_wrap(planes, usage);
    if (!h) return nullptr;
    const wegc_buffer* b = wegc_buffer_of(h);
    sp<GraphicBuffer> g = sp<GraphicBuffer>::make(h, GraphicBuffer::CLONE_HANDLE, b->width, b->height, static_cast<PixelFormat>(b->format), 1u, usage, b->stride);
    native_handle_close(h);
    native_handle_delete(h);
    if (g->initCheck() != OK) return nullptr;
    g->incStrong(nullptr);
    return g->getNativeBuffer();
}
EXPORT void wegc_buffer_unref(ANativeWindowBuffer* b) { GraphicBuffer::from(b)->decStrong(nullptr); }

// a layer of this process shows the window's frames: the wl_surface, for a producer that commits them itself (Vulkan)
EXPORT wl_surface* wegc_window_surface(ANativeWindow* window) {
    sp<Surface> s = sp<Surface>::fromExisting(static_cast<Surface*>(window));
    const sp<IBinder> handle = s->getSurfaceControlHandle();
    return handle ? wegc::externalSurface(handle, s) : nullptr;
}

EXPORT ANativeWindowBuffer* wegc_native_buffer(const AHardwareBuffer* b) {
    return b ? GraphicBuffer::fromAHardwareBuffer(const_cast<AHardwareBuffer*>(b))->getNativeBuffer() : nullptr;
}
EXPORT int wegc_buffer_lock(ANativeWindowBuffer* b, uint64_t usage, void** pixels) {
    return GraphicBuffer::from(b)->lock(static_cast<uint32_t>(usage), pixels);
}
EXPORT int wegc_buffer_lock_ycbcr(ANativeWindowBuffer* b, uint64_t usage, android_ycbcr* out) {
    return GraphicBuffer::from(b)->lockYCbCr(static_cast<uint32_t>(usage), out);
}
// as Surface::dequeueBuffer: the size the next buffer has
EXPORT void wegc_window_size(ANativeWindow* w, int* width, int* height) {
    struct Request : Surface {
        static uint32_t width(Surface* s) { return s->*(&Request::mReqWidth) ? s->*(&Request::mReqWidth) : s->*(&Request::mUserWidth); }
        static uint32_t height(Surface* s) { return s->*(&Request::mReqHeight) ? s->*(&Request::mReqHeight) : s->*(&Request::mUserHeight); }
    };
    auto* s = static_cast<Surface*>(w);
    *width = static_cast<int>(Request::width(s));
    *height = static_cast<int>(Request::height(s));
    if (*width > 0 && *height > 0) return;
    w->query(w, NATIVE_WINDOW_WIDTH, width);
    w->query(w, NATIVE_WINDOW_HEIGHT, height);
}
EXPORT void wegc_buffer_unlock(ANativeWindowBuffer* b) { GraphicBuffer::from(b)->unlock(); }
}

// libnativewindow finds these by name (libgui.so, Gui.cpp)
extern "C" status_t android_view_Surface_writeToParcel(ANativeWindow* window, Parcel* parcel);
extern "C" status_t android_view_Surface_readFromParcel(const Parcel* parcel, ANativeWindow** window);
extern "C" __attribute__((visibility("default"), used)) const void* const wegc_surface_parcel[] = {
        reinterpret_cast<const void*>(android_view_Surface_writeToParcel), reinterpret_cast<const void*>(android_view_Surface_readFromParcel)};

extern "C" __attribute__((visibility("default"))) jint wegc_window_register(JNIEnv* env) {
    const JNINativeMethod m[] = {{"nBind", "(JII)Z", (void*)nBind}, {"nScale", "(II)V", (void*)nScale},
                                 {"nUnbind", "(I)V", (void*)nUnbind}, {"nShown", "(I)J", (void*)nShown}};
    jclass c = env->FindClass("probe/Gpu");
    return c ? env->RegisterNatives(c, m, 4) : JNI_ERR;
}
