// probe.Gpu.nCreate(id, w, h): native object of an android.view.Surface on libwlwin's wl_surface (a window, or a SurfaceView's
// layer). EGL and Vulkan draw on the wl_surface themselves (Mesa, no copy): perform() hands out its wl_egl_window
// (HWUI_HOST_PERFORM_GET_EGL_WINDOW). Any other producer (ANativeWindow_lock, lockCanvas, ImageWriter) has the surface's
// BufferQueue, whose frames are copied to the wl_surface here.
#include <binder/Parcel.h>
#include <dlfcn.h>
#include <errno.h>
#include <gui/BufferItemConsumer.h>
#include <gui/BufferQueue.h>
#include <gui/Surface.h>
#include <jni.h>
#include <stdio.h>
#include <ui/GraphicBuffer.h>

#include <mutex>

#include "wegc_gralloc.h"

// also in libwegc_gl, libwegc_vulkan and libwegc_media
#define HWUI_HOST_PERFORM_GET_EGL_WINDOW 0x57430001

using namespace android;

namespace {
struct wl_display;
struct wl_surface;
struct wl_egl_window;

template <typename T> T sym(void* lib, const char* name) {
    void* p = lib ? dlsym(lib, name) : nullptr;
    if (!p) fprintf(stderr, "wegc_gpu: %s missing\n", name);
    return reinterpret_cast<T>(p);
}
void* wlwin() {
    static void* lib = dlopen("libwlwin.so", RTLD_NOW | RTLD_NOLOAD);
    return lib;
}

// a row of `n` pixels as RGBA
bool toRgba(PixelFormat format, const uint8_t* s, uint32_t* d, int32_t n, int32_t from) {
    switch (format) {
        case PIXEL_FORMAT_RGBA_8888: case PIXEL_FORMAT_RGBX_8888: case PIXEL_FORMAT_BGRA_8888: {
            const auto* p = reinterpret_cast<const uint32_t*>(s);
            const uint32_t opaque = format == PIXEL_FORMAT_RGBX_8888 ? 0xff000000 : 0;
            for (int32_t x = 0; x < n; x++) {
                uint32_t v = p[int64_t{x} * from / n];
                if (format == PIXEL_FORMAT_BGRA_8888) v = (v & 0xff00ff00) | (v & 0xff) << 16 | (v >> 16 & 0xff);
                d[x] = v | opaque;
            }
            return true;
        }
        case PIXEL_FORMAT_RGB_888:
            for (int32_t x = 0; x < n; x++) {
                const uint8_t* p = s + int64_t{x} * from / n * 3;
                d[x] = 0xff000000u | p[0] | p[1] << 8 | p[2] << 16;
            }
            return true;
        case PIXEL_FORMAT_RGB_565: {
            const auto* p = reinterpret_cast<const uint16_t*>(s);
            for (int32_t x = 0; x < n; x++) {
                uint32_t v = p[int64_t{x} * from / n], r = v >> 11, g = v >> 5 & 63, b = v & 31;
                d[x] = 0xff000000u | (r << 3 | r >> 2) | (g << 2 | g >> 4) << 8 | (b << 3 | b >> 2) << 16;
            }
            return true;
        }
        default: return false;
    }
}

// the consumer of a surface's BufferQueue
class Frames : public ConsumerBase::FrameAvailableListener {
public:
    Frames(wl_surface* s, int32_t w, int32_t h) : mSurface(s), mW(w), mH(h) {}
    void attach(const sp<BufferItemConsumer>& c) { mConsumer = c; }
    void resize(int32_t w, int32_t h) {
        std::lock_guard l(mMutex);
        mW = w;
        mH = h;
    }
    void end() {   // before the wl_surface goes
        std::lock_guard l(mMutex);
        mSurface = nullptr;
        if (mPosted) sym<void (*)(wl_surface*)>(wlwin(), "wlwin_post_end")(mPosted);
        mPosted = nullptr;
    }
    void onFrameAvailable(const BufferItem&) override {
        sp<BufferItemConsumer> c = mConsumer.promote();
        BufferItem item;
        if (!c || c->acquireBuffer(&item, 0, true) != OK) return;
        post(*item.mGraphicBuffer, item.mCrop);
        c->releaseBuffer(item);
    }

private:
    void post(GraphicBuffer& b, const Rect& c) {
        static auto begin = sym<uint32_t* (*)(wl_surface*, int32_t, int32_t)>(wlwin(), "wlwin_post_begin");
        static auto commit = sym<void (*)(wl_surface*)>(wlwin(), "wlwin_post_commit");
        std::lock_guard l(mMutex);
        if (!mSurface || !begin || !commit) return;
        const Rect crop = c.isEmpty() ? Rect(b.getWidth(), b.getHeight()) : c;
        void* pixels = nullptr;
        if (b.lock(GRALLOC_USAGE_SW_READ_OFTEN, &pixels) != OK) return;
        // scaled to the window, as a layer's buffer is (a frame in the size of the window: copied)
        if (uint32_t* to = begin(mSurface, mW, mH)) {
            mPosted = mSurface;
            const uint32_t bpp = bytesPerPixel(b.getPixelFormat());
            bool ok = true;
            for (int32_t y = 0; ok && y < mH; y++) {
                const int64_t from = crop.top + int64_t{y} * crop.height() / mH;
                ok = toRgba(b.getPixelFormat(), static_cast<uint8_t*>(pixels) + (from * b.getStride() + crop.left) * bpp,
                            to + int64_t{y} * mW, mW, crop.width());
            }
            commit(mSurface);
        }
        b.unlock();
    }
    std::mutex mMutex;
    wl_surface *mSurface, *mPosted = nullptr;
    int32_t mW, mH;
    wp<BufferItemConsumer> mConsumer;
};

class EglWindow : public Surface {
public:
    EglWindow(wl_egl_window* w, const sp<IGraphicBufferProducer>& producer, const sp<BufferItemConsumer>& consumer,
              const sp<Frames>& frames, void (*resize)(wl_egl_window*, int, int, int, int), void (*destroy)(wl_egl_window*))
          : Surface(producer), mWin(w), mConsumer(consumer), mFrames(frames), mResize(resize), mDestroy(destroy) {}
    ~EglWindow() override {
        mFrames->end();
        mConsumer->abandon();
        if (mDestroy) mDestroy(mWin);
    }
    // window layer: new buffer size (device pixels); the next buffer has it
    void resize(int32_t width, int32_t height) {
        mConsumer->setDefaultBufferSize(static_cast<uint32_t>(width), static_cast<uint32_t>(height));
        mFrames->resize(width, height);
        if (mResize) mResize(mWin, width, height, 0, 0);
    }

protected:
    int perform(int operation, va_list args) override {
        if (operation == HWUI_HOST_PERFORM_GET_EGL_WINDOW) {
            *va_arg(args, void**) = mWin;
            return 0;
        }
        return Surface::perform(operation, args);
    }

private:
    wl_egl_window* mWin;
    sp<BufferItemConsumer> mConsumer;
    sp<Frames> mFrames;
    void (*mResize)(wl_egl_window*, int, int, int, int);
    void (*mDestroy)(wl_egl_window*);
};

jlong nCreate(JNIEnv*, jclass, jint id, jint w, jint h) {
    void* wlegl = dlopen("libwayland-egl.so.1", RTLD_NOW);
    auto display = sym<wl_display* (*)()>(wlwin(), "wlwin_display");
    auto surface = sym<wl_surface* (*)(int32_t)>(wlwin(), "wlwin_surface");
    auto create = sym<wl_egl_window* (*)(wl_surface*, int, int)>(wlegl, "wl_egl_window_create");
    if (!display || !surface || !create || !display() || !surface(id)) return 0;
    auto resize = sym<void (*)(wl_egl_window*, int, int, int, int)>(wlegl, "wl_egl_window_resize");
    auto destroy = sym<void (*)(wl_egl_window*)>(wlegl, "wl_egl_window_destroy");
    sp<IGraphicBufferProducer> producer;
    sp<IGraphicBufferConsumer> queue;
    BufferQueue::createBufferQueue(&producer, &queue);
    sp<BufferItemConsumer> consumer = sp<BufferItemConsumer>::make(queue, GRALLOC_USAGE_SW_READ_OFTEN, 1);
    consumer->setName(String8("window"));
    consumer->setDefaultBufferSize(static_cast<uint32_t>(w), static_cast<uint32_t>(h));
    consumer->setDefaultBufferFormat(PIXEL_FORMAT_RGBA_8888);
    sp<Frames> frames = sp<Frames>::make(surface(id), w, h);
    frames->attach(consumer);
    consumer->setFrameAvailableListener(frames);
    sp<EglWindow> win = sp<EglWindow>::make(create(surface(id), w, h), producer, consumer, frames, resize, destroy);
    win->incStrong(nullptr); // the reference of the Java Surface (released by Surface.nativeRelease)
    return reinterpret_cast<jlong>(static_cast<Surface*>(win.get()));
}
void nResize(JNIEnv*, jclass, jlong p, jint w, jint h) {
    static_cast<EglWindow*>(reinterpret_cast<Surface*>(p))->resize(w, h);
}
} // namespace

// libnativewindow finds these by name (libgui.so, Gui.cpp)
extern "C" status_t android_view_Surface_writeToParcel(ANativeWindow* window, Parcel* parcel);
extern "C" status_t android_view_Surface_readFromParcel(const Parcel* parcel, ANativeWindow** window);
extern "C" __attribute__((visibility("default"), used)) const void* const wegc_surface_parcel[] = {
        reinterpret_cast<const void*>(android_view_Surface_writeToParcel), reinterpret_cast<const void*>(android_view_Surface_readFromParcel)};

// for libwegc_gl (EGL) and the media and camera libraries, which have the C types of a buffer only
extern "C" {
#define EXPORT __attribute__((visibility("default")))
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

extern "C" __attribute__((visibility("default"))) jint wegc_window_register(JNIEnv* env) {
    const JNINativeMethod m[] = {{"nCreate", "(III)J", (void*)nCreate}, {"nResize", "(JII)V", (void*)nResize}};
    jclass c = env->FindClass("probe/Gpu");
    return c ? env->RegisterNatives(c, m, 2) : JNI_ERR;
}
