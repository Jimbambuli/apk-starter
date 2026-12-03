#define LOG_TAG "wegc_composer"
#include "Layers.h"
#include "Capture.h"

#include <android_runtime/AndroidRuntime.h>
#include <binder/Binder.h>
#include <binder/IPCThreadState.h>
#include <binder/Parcel.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <gui/BufferReleaseChannel.h>
#include <gui/IProducerListener.h>
#include <gui/ISurfaceComposer.h>
#include <gui/ITransactionCompletedListener.h>
#include <gui/Surface.h>
#include <gui/SurfaceComposerClient.h>
#include <gui/SurfaceControl.h>
#include <linux/types.h>
#include <log/log.h>
#include <private/android_filesystem_config.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <ui/GraphicBuffer.h>
#include <ui/Transform.h>
#include <unistd.h>

#include <algorithm>
#include <condition_variable>
#include <deque>
#include <limits>
#include <map>
#include <mutex>
#include <set>
#include <thread>

#include "wegc_gralloc.h"
#include "wegc_wl.h"

// linux/dma-buf.h (6.0), which the host toolchain's headers lack
struct dma_buf_import_sync_file { __u32 flags; __s32 fd; };
#define DMA_BUF_IOCTL_IMPORT_SYNC_FILE _IOW('b', 3, struct dma_buf_import_sync_file)
#define DMA_BUF_SYNC_WRITE (2 << 0)

namespace android::wegc {
static void showVirtualLocked();
namespace {

constexpr uint32_t kMaxAcquired = 2;   // as Composer::getMaxAcquiredBufferCount
constexpr nsecs_t kHidden = ms2ns(100);   // a surface whose frame callback stays out so long is not shown
constexpr nsecs_t kTick = 16666667;       // a frame of a layer that no window shows
constexpr size_t kMaxLayers = 4096;
constexpr int kMaxDepth = 64;

template <typename T> T wlwin(const char* name) {
    void* lib = dlopen("libwlwin.so", RTLD_NOW | RTLD_NOLOAD);
    return lib ? reinterpret_cast<T>(dlsym(lib, name)) : nullptr;
}
const wegc_wl* wl() {
    static const wegc_wl* w = nullptr;
    if (!w) {
        static auto open = wlwin<decltype(&wegc_wl_open)>("wegc_wl_open");
        if (!open) open = wlwin<decltype(&wegc_wl_open)>("wegc_wl_open");
        if (open) w = open();
    }
    return w;
}

// ---- callbacks of the clients: on a thread of their own, in order ----
class Callbacks {
public:
    void post(std::function<void()>&& f) {
        std::lock_guard l(mMutex);
        mQueue.push_back(std::move(f));
        if (!mStarted) {
            mStarted = true;
            std::thread([this] { run(); }).detach();
        }
        mCond.notify_one();
    }

private:
    void run() {
        pthread_setname_np(pthread_self(), "composer-cb");
        JNIEnv* env = nullptr;   // SurfaceControl's listeners in Java
        JavaVMAttachArgs args = {JNI_VERSION_1_6, "composer-cb", nullptr};
        if (JavaVM* vm = AndroidRuntime::getJavaVM()) vm->AttachCurrentThreadAsDaemon(&env, &args);
        std::unique_lock l(mMutex);
        for (;;) {
            mCond.wait(l, [&] { return !mQueue.empty(); });
            auto f = std::move(mQueue.front());
            mQueue.pop_front();
            l.unlock();
            f();
            f = nullptr;
            l.lock();
        }
    }
    std::mutex mMutex;
    std::condition_variable mCond;
    std::deque<std::function<void()>> mQueue;
    bool mStarted = false;
};
Callbacks& callbacks() {
    static auto* c = new Callbacks();
    return *c;
}

struct Layer;
struct Window;

// a buffer as the compositor has it, for one layer
struct WlBuffer {
    wegc_wl_buffer* b = nullptr;
    bool busy = false;    // attached and not released
    int copyFd = -1;      // memory in a format that the compositor takes, the frame is copied to it
    uint32_t* copy = nullptr;
    size_t size = 0;
    ~WlBuffer() {
        if (copy) munmap(copy, size);
        if (copyFd >= 0) close(copyFd);
    }
};
struct Frame {
    std::shared_ptr<BufferData> data;
    std::shared_ptr<gui::BufferReleaseChannel::ProducerEndpoint> channel;
    std::shared_ptr<WlBuffer> wl;
    sp<GraphicBuffer> drawn;   // of a YUV buffer the compositor does not take
    bool released = false;
    int32_t readers = 0;       // drawings of virtual displays
};

// the handle: its life is the layer's (with the parent's)
class LayerHandle : public BBinder {
public:
    LayerHandle(int32_t id) : mId(id) {}
    ~LayerHandle() override;
    const String16& getInterfaceDescriptor() const override {
        return descriptor();
    }
    static const String16& descriptor();
    const int32_t mId;

protected:
    status_t onTransact(uint32_t code, const Parcel& data, Parcel* reply, uint32_t flags) override;
};

struct Layer {
    int32_t id;
    std::string name;
    uint32_t kind;
    wp<LayerHandle> handle;
    bool handleAlive = true, backgroundOf = false;
    Layer* parent = nullptr;
    Layer* relative = nullptr;                 // z is relative to this one
    std::vector<Layer*> children, relatives;   // relatives: layers whose z is relative to this one
    layer_state_t state;
    sp<IBinder> forward;                       // the layer of another process that shows this one (embedded hierarchy)
    std::shared_ptr<Frame> frame;              // newest
    std::vector<std::shared_ptr<Frame>> held;  // replaced, the compositor still has them
    uint64_t lastNumber = 0;
    std::map<uint64_t, std::shared_ptr<WlBuffer>> buffers;
    // on Wayland
    Window* window = nullptr;                  // its root
    Window* shownIn = nullptr;
    wegc_surface* surface = nullptr;
    std::shared_ptr<Frame> committed;
    wegc_wl_buffer* color = nullptr;
    uint32_t colorValue = 0;
    wegc_place placed{};
    int32_t px = INT32_MIN, py = INT32_MIN;
    bool mapped = false, pending = false;      // pending: a frame callback is out
    bool latched = false;                      // has a new frame that is not committed yet
    nsecs_t pendingSince = 0, latchedAt = 0;
    uint64_t frames = 0, asked = 0, shown = 0; // new frames, of them when the frame callback was asked for, when it last came
    int32_t missed = 0;                        // frames that were not waited for to the end
    Region damage;
    bool damageAll = true;
    wp<Surface> external;                      // its producer commits on the surface itself
    bool isEffect() const { return (kind & gui::ISurfaceComposerClient::eFXSurfaceMask) == gui::ISurfaceComposerClient::eFXSurfaceEffect; }
    bool hidden() const { return state.flags & layer_state_t::eLayerHidden; }
};
struct Window {
    int32_t id;
    int32_t scale120;
    wegc_surface* surface;
    Layer* root;
    int32_t w = 0, h = 0;                      // logical size of the last frame
    ui::Size buffer;
    std::vector<int32_t> stack;                // layers as they are stacked
};

// a virtual display: a layer and those below it, drawn into a Surface whenever they change
struct Virtual {
    wp<IBinder> handle;
    sp<Surface> target;
    int32_t width, height;
    std::vector<Drawn> last;
    bool drawing = false;
};

struct Pending {
    TransactionState state;
    nsecs_t queued;
};
// callbacks of an applied transaction: when what its frames replaced is free and they are shown
struct Completion {
    sp<IBinder> listener;
    std::vector<CallbackId> ids;
    nsecs_t latch;
    std::vector<SurfaceStats> stats;
    std::vector<std::shared_ptr<Frame>> replaced;
    std::vector<std::pair<int32_t, uint64_t>> layers;   // with a new frame: which (Layer.frames)
};

std::mutex sMutex;
std::map<int32_t, std::unique_ptr<Layer>> sLayers;
std::map<int32_t, std::unique_ptr<Window>> sWindows;
std::map<IBinder*, Virtual> sVirtual;
std::map<sp<IBinder>, std::deque<Pending>> sPending;
std::deque<Completion> sCompletions;
std::vector<std::shared_ptr<Frame>> sGrave;   // the end of a buffer calls setTransactionState (libgui's BufferCache): not under sMutex
std::map<std::pair<wp<IBinder>, uint64_t>, wp<GraphicBuffer>> sLocalBuffers;   // the clients' BufferCache
std::map<std::pair<wp<IBinder>, uint64_t>, sp<GraphicBuffer>> sRemoteBuffers;
std::map<wp<IBinder>, sp<IBinder>> sAdopted;   // layers of other processes that are shown here -> the layer here
bool sDirty;
int32_t sNextId = 1;
int sWake = -1;

std::mutex sGoneMutex;   // handles end wherever their last reference goes
std::vector<int32_t> sGone;

void wake() {
    uint64_t one = 1;
    if (sWake >= 0 && write(sWake, &one, sizeof one) < 0) ALOGW("wake: %s", strerror(errno));
}
void startLocked();

// ---- layers of other processes: the handle takes what is for its layer ----
const StaticString16 kHandle(u"android.Layer.LayerHandle");
enum : uint32_t {
    CREATE = IBinder::FIRST_CALL_TRANSACTION,   // a layer below this one
    TRANSACT,                                   // a transaction on layers of this process
    COMPOSER,                                   // which process that is
    ADOPT,                                      // shown as a layer of another process from now on
    CAPTURE,                                    // a picture of it: for the app itself and the shell only
};
// Layers show in the process that has the window: a hierarchy that another process shows takes its buffers there, where they can be
// read (on a device SurfaceFlinger has them). So that is for processes of the same app only; which app the other is it proves
// with a call, whose uid the broker vouches for.
std::mutex sProofMutex;
std::map<sp<IBinder>, uid_t> sProof;
class Identity : public BBinder {
    const String16& getInterfaceDescriptor() const override {
        static const StaticString16 kIdentity(u"wegc.Composer");
        return kIdentity;
    }
    status_t onTransact(uint32_t code, const Parcel& data, Parcel* reply, uint32_t flags) override {
        if (code != FIRST_CALL_TRANSACTION) return BBinder::onTransact(code, data, reply, flags);
        sp<IBinder> who;
        if (!data.enforceInterface(kHandle) || data.readStrongBinder(&who) != OK || !who || who->localBinder()) return BAD_VALUE;
        std::lock_guard l(sProofMutex);
        if (sProof.size() > 256) sProof.clear();
        sProof[who] = IPCThreadState::self()->getCallingUid();
        return OK;
    }
};
const sp<IBinder>& identity() {
    static const sp<IBinder> me = sp<Identity>::make();
    return me;
}
bool ofThisApp() { return IPCThreadState::self()->getCallingUid() == getuid(); }   // the caller of a call to a handle
struct Remote {
    sp<IBinder> handle;             // one of its layers, to talk to it
    bool sameApp = false;
    std::set<uint64_t> sent;        // buffers it has (of our clients' cache)
};
std::mutex sRemoteMutex;            // the order of what goes to others; before sMutex
std::map<sp<IBinder>, Remote> sRemotes;

status_t call(const sp<IBinder>& handle, uint32_t code, const std::function<status_t(Parcel&)>& in, Parcel* reply) {
    Parcel data;
    data.markForBinder(handle);
    data.writeInterfaceToken(kHandle);
    if (in)
        if (status_t e = in(data); e != OK) return e;
    const status_t e = handle->transact(code, data, reply, reply ? 0 : IBinder::FLAG_ONEWAY);
    ALOGW_IF(e != OK, "layer of another process: call %u: %s", code, statusToString(e).c_str());
    return e;
}
status_t createRemote(const sp<IBinder>& parent, const std::string& name, uint32_t flags, sp<IBinder>* handle, int32_t* id) {
    Parcel reply;
    status_t e = call(parent, CREATE, [&](Parcel& p) { p.writeUtf8AsUtf16(name); return p.writeUint32(flags); }, &reply);
    if (e == OK) e = reply.readStrongBinder(handle);
    if (e == OK) e = reply.readInt32(id);
    return e == OK && !*handle ? UNKNOWN_ERROR : e;
}
Remote* remoteOf(const sp<IBinder>& handle) {   // sRemoteMutex
    Parcel reply;
    sp<IBinder> who;
    if (call(handle, COMPOSER, [](Parcel& p) { return p.writeStrongBinder(identity()); }, &reply) != OK || reply.readStrongBinder(&who) != OK || !who)
        return nullptr;
    Remote& r = sRemotes[who];
    r.handle = handle;
    std::lock_guard l(sProofMutex);
    if (auto i = sProof.find(who); i != sProof.end()) r.sameApp = i->second == getuid();
    return &r;
}
void sendTo(Remote& to, TransactionState&& t, const sp<IBinder>& applyToken) {   // sRemoteMutex
    for (ComposerState& c : t.mComposerStates) {
        if (!(c.state.what & layer_state_t::eBufferChanged) || !c.state.bufferData || !c.state.bufferData->buffer) continue;
        BufferData& d = *c.state.bufferData;
        if (!d.flags.test(BufferData::BufferDataChange::cachedBufferChanged)) continue;
        if (!to.sent.insert(d.cachedBuffer.id).second) d.buffer = nullptr;
    }
    call(to.handle, TRANSACT, [&](Parcel& p) { const status_t e = t.writeToParcel(&p); return e != OK ? e : p.writeStrongBinder(applyToken); }, nullptr);
}

const String16& LayerHandle::descriptor() { return kHandle; }
LayerHandle::~LayerHandle() {
    {
        std::lock_guard l(sGoneMutex);
        sGone.push_back(mId);
    }
    wake();
}

Layer* layerOf(const sp<IBinder>& handle) {   // sMutex
    if (!handle || !handle->localBinder()) return nullptr;
    if (handle->getInterfaceDescriptor() != kHandle) return nullptr;
    auto i = sLayers.find(static_cast<LayerHandle*>(handle->localBinder())->mId);
    return i != sLayers.end() && i->second->handle == handle.get() ? i->second.get() : nullptr;
}

// ---- release ----
void sendRelease(const std::shared_ptr<Frame>& f) {
    sGrave.push_back(f);
    if (f->released) return;
    f->released = true;
    if (!f->data->releaseBufferListener && !f->channel) return;
    callbacks().post([f] {
        const ReleaseCallbackId id = f->data->generateReleaseCallbackId();
        if (f->data->releaseBufferListener) f->data->releaseBufferListener->onReleaseBuffer(id, Fence::NO_FENCE, kMaxAcquired, false);
        if (f->channel) f->channel->writeReleaseFence(id, Fence::NO_FENCE, kMaxAcquired);
    });
}
// the frame is not the layer's any more: free as soon as the compositor does not read it
void replace(Layer* l, std::shared_ptr<Frame>&& f) {
    if (!f) return;
    if (f->readers || (f->wl && f->wl->busy)) l->held.push_back(std::move(f));
    else sendRelease(f);
}
void checkHeld(Layer* l) {
    std::erase_if(l->held, [](const std::shared_ptr<Frame>& f) {
        if (f->readers || (f->wl && f->wl->busy)) return false;
        sendRelease(f);
        return true;
    });
}

// ---- Wayland objects of a layer ----
void hideLocked(Layer* l) {
    if (!l->surface || !l->mapped) return;
    wl()->attach(l->surface, nullptr);
    wl()->commit(l->surface, 0);
    l->mapped = l->pending = false;
    l->committed = nullptr;
}
void dropSurface(Layer* l) {
    if (l->surface && !l->window) wl()->surface_free(l->surface);
    l->surface = nullptr;
    l->shownIn = nullptr;
    l->committed = nullptr;
    l->mapped = l->pending = false;
    l->px = l->py = INT32_MIN;
    for (auto& [id, b] : l->buffers) b->busy = false;
}
void freeBuffers(Layer* l) {
    for (auto& [id, b] : l->buffers)
        if (b->b) wl()->buffer_free(b->b);
    for (auto& [id, b] : l->buffers) {
        b->b = nullptr;
        b->busy = false;
    }
    l->buffers.clear();
    if (l->color) wl()->buffer_free(l->color);
    l->color = nullptr;
}

void unlink(std::vector<Layer*>& v, Layer* l) { std::erase(v, l); }
void setParent(Layer* l, Layer* p) {
    for (Layer* a = p; a; a = a->parent)
        if (a == l) return;   // a loop
    if (l->parent) unlink(l->parent->children, l);
    l->parent = p;
    if (p) p->children.push_back(l);
}
void setRelative(Layer* l, Layer* r) {
    if (l->relative) unlink(l->relative->relatives, l);
    l->relative = r;
    if (r) r->relatives.push_back(l);
}
void destroyLocked(Layer* l);
void maybeDestroy(Layer* l) {
    if (!l->handleAlive && !l->parent) destroyLocked(l);
}
void destroyLocked(Layer* l) {
    for (Layer* c : std::vector<Layer*>(l->children)) {
        setParent(c, nullptr);
        maybeDestroy(c);
    }
    for (Layer* r : std::vector<Layer*>(l->relatives)) setRelative(r, nullptr);
    setRelative(l, nullptr);
    setParent(l, nullptr);
    if (l->window) l->window->root = nullptr;
    dropSurface(l);
    if (l->frame) sendRelease(l->frame);
    for (auto& f : l->held) sendRelease(f);
    freeBuffers(l);
    sDirty = true;
    sLayers.erase(l->id);
}

nsecs_t period() {   // of the display
    static nsecs_t p = kTick, at = 0;
    if (const nsecs_t now = systemTime(); now > at + s2ns(1)) {
        at = now;
        static auto get = wlwin<decltype(&wegc_output)>("wegc_output");
        int32_t o[5] = {};
        if (get) get(o);
        if (o[2] > 0) p = 1000000000000LL / o[2];
    }
    return p;
}
// how long a frame waits for the one before: until that is shown, but not for a compositor that is late once
nsecs_t patience(const Layer* l) { return l->missed ? kHidden : period() * 3 / 2; }

void bufferReleased(void* d) { static_cast<WlBuffer*>(d)->busy = false; }   // in dispatch, sMutex
void frameDone(void* d) {
    auto i = sLayers.find(static_cast<int32_t>(reinterpret_cast<intptr_t>(d)));
    if (i == sLayers.end()) return;
    i->second->pending = false;
    i->second->shown = i->second->asked;
    i->second->missed = 0;
}

constexpr uint32_t opaqueFourcc(uint32_t f) {
    switch (f) {
        case 0x34324241: return 0x34324258;   // AB24 XB24
        case 0x34325241: return 0x34325258;   // AR24 XR24
        case 0x30334241: return 0x30334258;   // AB30 XB30
        case 0x30335241: return 0x30335258;   // AR30 XR30
        case 0x48344241: return 0x48344258;   // AB4H XB4H
        default: return f;
    }
}
// ARGB8888, which every compositor takes
bool makeCopy(WlBuffer& b, const GraphicBuffer& g, bool opaque) {
    b.size = size_t{g.getWidth()} * 4 * g.getHeight();
    b.copyFd = static_cast<int>(syscall(SYS_memfd_create, "wegc-copy", 1u /* MFD_CLOEXEC */));
    if (b.copyFd < 0 || ftruncate(b.copyFd, static_cast<off_t>(b.size)) != 0) return false;
    void* m = mmap(nullptr, b.size, PROT_READ | PROT_WRITE, MAP_SHARED, b.copyFd, 0);
    if (m == MAP_FAILED) return false;
    b.copy = static_cast<uint32_t*>(m);
    wegc_planes p = {.fd = b.copyFd, .width = g.getWidth(), .height = g.getHeight(), .fourcc = opaque ? 0x34325258u : 0x34325241u, .planes = 1,
                     .size = b.size, .pitch = {g.getWidth() * 4}};
    b.b = wl()->shm(&p, bufferReleased, &b);
    return b.b != nullptr;
}
bool copyable(PixelFormat f) { return f == PIXEL_FORMAT_RGBA_8888 || f == PIXEL_FORMAT_RGBX_8888 || f == PIXEL_FORMAT_BGRA_8888 || f == PIXEL_FORMAT_RGB_565; }
void copyFrame(WlBuffer& b, GraphicBuffer& g) {
    void* pixels = nullptr;
    if (g.lock(GRALLOC_USAGE_SW_READ_OFTEN, &pixels) != OK) return;
    const PixelFormat f = g.getPixelFormat();
    const uint32_t w = g.getWidth();
    for (uint32_t y = 0; y < g.getHeight(); y++) {
        uint32_t* d = b.copy + size_t{w} * y;
        if (f == PIXEL_FORMAT_RGB_565) {
            const uint16_t* s = static_cast<uint16_t*>(pixels) + size_t{g.getStride()} * y;
            for (uint32_t x = 0; x < w; x++) {
                const uint32_t v = s[x], red = v >> 11, green = v >> 5 & 63, blue = v & 31;
                d[x] = 0xff000000u | (red << 3 | red >> 2) << 16 | (green << 2 | green >> 4) << 8 | (blue << 3 | blue >> 2);
            }
            continue;
        }
        const uint32_t* s = static_cast<uint32_t*>(pixels) + size_t{g.getStride()} * y;
        if (f == PIXEL_FORMAT_BGRA_8888) memcpy(d, s, size_t{w} * 4);
        else for (uint32_t x = 0; x < w; x++) d[x] = (s[x] & 0xff00ff00) | (s[x] & 0xff) << 16 | (s[x] >> 16 & 0xff);
    }
    g.unlock();
}
std::shared_ptr<WlBuffer> wlBuffer(Layer* l, const sp<GraphicBuffer>& g, bool opaque) {
    const uint64_t key = g->getId() << 1 | opaque;
    auto& b = l->buffers[key];
    if (!b) {
        // those of earlier sizes
        for (auto i = l->buffers.begin(); l->buffers.size() > 12 && i != l->buffers.end();) {
            if (i->first == key || !i->second || i->second->busy || (l->frame && i->second == l->frame->wl)) { ++i; continue; }
            if (i->second->b) wl()->buffer_free(i->second->b);
            i = l->buffers.erase(i);
        }
        b = std::make_shared<WlBuffer>();
        const wegc_buffer* w = wegc_buffer_of(g->handle);
        if (w && w->fourcc) {
            wegc_planes p = {.fd = wegc_buffer_fd(g->handle), .width = w->width, .height = w->height,
                             .fourcc = opaque ? opaqueFourcc(w->fourcc) : w->fourcc, .planes = w->planes, .modifier = w->modifier, .size = w->size};
            for (uint32_t i = 0; i < w->planes && i < 4; i++) {
                p.offset[i] = w->offset[i];
                p.pitch[i] = w->pitch[i];
            }
            auto make = w->dmabuf ? wl()->dmabuf : wl()->shm;
            b->b = make(&p, bufferReleased, b.get());
            if (!b->b && p.fourcc != w->fourcc) {
                p.fourcc = w->fourcc;
                b->b = make(&p, bufferReleased, b.get());
            }
        }
        if (!b->b && copyable(g->getPixelFormat()) && (g->getUsage() & GRALLOC_USAGE_SW_READ_MASK || !(w && w->modifier))) makeCopy(*b, *g, opaque);
        if (!b->b) ALOGW("%s: the compositor does not take buffers of format %d (%s)", l->name.c_str(), g->getPixelFormat(), w && w->dmabuf ? "dmabuf" : "memory");
    }
    return b;
}

// ---- what is shown: the layers below a window's, bottom to top ----
struct Item {
    Layer* layer;
    ui::Transform t;    // layer -> window, device pixels
    FloatRect clip;
    bool clipped;
    float alpha;
};
ui::Size bufferSize(const Layer* l) {
    if (const sp<Surface> x = l->external.promote()) {
        int w = 0, h = 0;
        const ANativeWindow* n = x.get();
        n->query(n, NATIVE_WINDOW_WIDTH, &w);
        n->query(n, NATIVE_WINDOW_HEIGHT, &h);
        return {w, h};
    }
    if (!l->frame) return {0, 0};
    const sp<GraphicBuffer>& b = l->frame->data->buffer;
    int32_t w = static_cast<int32_t>(b->getWidth()), h = static_cast<int32_t>(b->getHeight());
    return l->state.bufferTransform & ui::Transform::ROT_90 ? ui::Size{h, w} : ui::Size{w, h};
}
// as RequestedLayerState::getTransform
ui::Transform transformOf(const Layer* l) {
    const layer_state_t& s = l->state;
    ui::Transform t;
    if ((s.flags & layer_state_t::eIgnoreDestinationFrame) || s.destinationFrame.isEmpty() || l->external != nullptr) {
        if (s.what & layer_state_t::eMatrixChanged) t.set(s.matrix.dsdx, s.matrix.dtdy, s.matrix.dtdx, s.matrix.dsdy);
        if (s.what & layer_state_t::ePositionChanged) t.set(s.x, s.y);
        return t;
    }
    const float left = static_cast<float>(std::max(0, s.destinationFrame.left)), top = static_cast<float>(std::max(0, s.destinationFrame.top));
    const ui::Size b = bufferSize(l);
    if (b.width > 0 && b.height > 0)
        t.set(static_cast<float>(s.destinationFrame.width()) / static_cast<float>(b.width), 0, 0,
              static_cast<float>(s.destinationFrame.height()) / static_cast<float>(b.height));
    t.set(left, top);
    return t;
}
// what may be shown of the layers below l, and of it (LayerSnapshotBuilder::updateLayerBounds)
void bound(const Layer* l, const ui::Transform& t, FloatRect& clip, bool& clipped) {
    auto cut = [&](const FloatRect& r) {
        clip = clipped ? clip.intersect(r) : r;
        clipped = true;
    };
    if (!l->window && (l->state.what & layer_state_t::eCropChanged) && !l->state.crop.isEmpty()) cut(t.transform(l->state.crop));
    if (const ui::Size b = bufferSize(l); b.width > 0 && !l->isEffect()) cut(t.transform(FloatRect(0, 0, static_cast<float>(b.width), static_cast<float>(b.height))));
}
void collect(Layer* l, const ui::Transform& parent, FloatRect clip, bool clipped, float alpha, std::vector<Item>& out, int depth) {
    if (l->hidden() || depth > kMaxDepth) return;
    const layer_state_t& s = l->state;
    ui::Transform t = l->window ? ui::Transform() : parent * transformOf(l);
    bound(l, t, clip, clipped);
    if (clipped && clip.isEmpty()) return;
    if (s.what & layer_state_t::eAlphaChanged) alpha *= l->isEffect() ? 1.f : static_cast<float>(s.color.a);
    std::vector<Layer*> below;
    for (Layer* c : l->children)
        if (!c->relative) below.push_back(c);
    below.insert(below.end(), l->relatives.begin(), l->relatives.end());
    std::stable_sort(below.begin(), below.end(), [](const Layer* a, const Layer* b) { return a->state.z != b->state.z ? a->state.z < b->state.z : a->id < b->id; });
    bool self = false;
    auto me = [&] {
        self = true;
        out.push_back({l, t, clip, clipped, alpha});
    };
    for (Layer* c : below) {
        if (!self && c->state.z >= 0) me();
        if (c->parent == l) {
            collect(c, t, clip, clipped, alpha, out, depth + 1);
            continue;
        }
        // z relative to this layer, geometry of its own parents
        std::vector<Layer*> up;
        Layer* p = c->parent;
        for (int d = 0; p && !p->window && d < kMaxDepth; d++, p = p->parent) up.push_back(p);
        ui::Transform ct;
        FloatRect cc;
        bool cd = false, shown = p != nullptr;
        float ca = 1;
        for (auto i = up.rbegin(); i != up.rend(); ++i) {
            shown &= !(*i)->hidden();
            ct = ct * transformOf(*i);
            bound(*i, ct, cc, cd);
            if ((*i)->state.what & layer_state_t::eAlphaChanged) ca *= (*i)->state.color.a;
        }
        if (shown) collect(c, ct, cc, cd, ca, out, depth + 1);
    }
    if (!self) me();
}

int32_t wlTransform(uint32_t t) {   // HAL_TRANSFORM_* (flips, then 90 degrees clockwise) -> wl_output.transform
    switch (t & 7) {
        case ui::Transform::ROT_90: return 1;
        case ui::Transform::ROT_180: return 2;
        case ui::Transform::ROT_270: return 3;
        case ui::Transform::FLIP_H: return 4;
        case ui::Transform::FLIP_H | ui::Transform::ROT_90: return 5;
        case ui::Transform::FLIP_V: return 6;
        case ui::Transform::FLIP_V | ui::Transform::ROT_90: return 7;
        default: return 0;
    }
}

bool same(const wegc_place& a, const wegc_place& b) {
    return a.sx == b.sx && a.sy == b.sy && a.sw == b.sw && a.sh == b.sh && a.w == b.w && a.h == b.h && a.transform == b.transform &&
            a.alpha == b.alpha && a.opaque == b.opaque;
}
// the content of a layer, on its surface; false: there is none. parent: its commit is due, too
bool showLocked(Layer* l, Window* w, const Item& item, float lw, float lh, bool& parent) {
    const bool external = l->external != nullptr && l->external.promote() != nullptr;
    const float scale = 120.f / static_cast<float>(w->scale120);
    const layer_state_t& s = l->state;
    wegc_place p{.alpha = std::clamp(item.alpha, 0.f, 1.f)};
    FloatRect r;
    const ui::Size size = bufferSize(l);
    uint32_t argb = 0;
    if (l->isEffect()) {
        if (!(s.what & layer_state_t::eColorChanged) || s.color.r < 0) return false;
        if (!item.clipped) return false;
        r = item.clip;
        const float a = (s.what & layer_state_t::eAlphaChanged ? static_cast<float>(s.color.a) : 1.f) * p.alpha;
        auto c = [&](float v) { return static_cast<uint32_t>(std::clamp(v * a, 0.f, 1.f) * 255.f + .5f); };
        argb = static_cast<uint32_t>(std::clamp(a, 0.f, 1.f) * 255.f + .5f) << 24 | c(s.color.r) << 16 | c(s.color.g) << 8 | c(s.color.b);
        p.alpha = 1;
        if (!(argb >> 24)) return false;
    } else {
        if (size.width <= 0 || size.height <= 0 || p.alpha <= 0) return false;
        r = item.t.transform(FloatRect(0, 0, static_cast<float>(size.width), static_cast<float>(size.height)));
    }
    if (r.right < r.left) std::swap(r.left, r.right);
    if (r.bottom < r.top) std::swap(r.top, r.bottom);
    if (l->window) {
        p.w = std::max(1, static_cast<int32_t>(std::lround(r.getWidth() * scale)));
        p.h = std::max(1, static_cast<int32_t>(std::lround(r.getHeight() * scale)));
        if (size != w->buffer) ALOGI("WIN %d buffer %dx%d", w->id, size.width, size.height);
        w->buffer = size;
        w->w = p.w;
        w->h = p.h;
    } else {
        // what lies outside the window is not shown
        FloatRect all = r;
        FloatRect clip(0, 0, lw / scale, lh / scale);
        if (item.clipped) clip = clip.intersect(item.clip);
        r = r.intersect(clip);
        if (r.isEmpty()) return false;
        int32_t x = static_cast<int32_t>(std::lround(r.left * scale)), y = static_cast<int32_t>(std::lround(r.top * scale));
        p.w = std::max(1, static_cast<int32_t>(std::lround(r.right * scale)) - x);
        p.h = std::max(1, static_cast<int32_t>(std::lround(r.bottom * scale)) - y);
        if (!l->isEffect() && !external) {
            const FloatRect crop = s.bufferCrop.isEmpty() ? FloatRect(0, 0, static_cast<float>(size.width), static_cast<float>(size.height))
                                                          : s.bufferCrop.toFloatRect().intersect(FloatRect(0, 0, static_cast<float>(size.width), static_cast<float>(size.height)));
            const float kx = crop.getWidth() / all.getWidth(), ky = crop.getHeight() / all.getHeight();
            p.sx = crop.left + (r.left - all.left) * kx;
            p.sy = crop.top + (r.top - all.top) * ky;
            p.sw = r.getWidth() * kx;
            p.sh = r.getHeight() * ky;
            if (p.sx <= 0 && p.sy <= 0 && p.sw >= static_cast<float>(size.width) && p.sh >= static_cast<float>(size.height)) p.sw = 0;
            // (a source beyond the buffer is the end of the connection)
            p.sw = std::floor(std::min(p.sw, static_cast<float>(size.width) - p.sx) * 256.f) / 256.f;
            p.sh = std::floor(std::min(p.sh, static_cast<float>(size.height) - p.sy) * 256.f) / 256.f;
            p.sx = std::floor(p.sx * 256.f) / 256.f;
            p.sy = std::floor(p.sy * 256.f) / 256.f;
            if (p.sw < 0 || (p.sw > 0 && p.sh <= 0)) return false;
        }
        if (!l->surface) {
            if (!w->surface || !(l->surface = wl()->child(w->surface))) return false;
            l->shownIn = w;
            l->placed = {.alpha = 1};
        }
        if (x != l->px || y != l->py) {
            wl()->position(l->surface, x, y);
            l->px = x;
            l->py = y;
            parent = true;
        }
    }
    p.transform = l->isEffect() || external ? 0 : wlTransform(s.bufferTransform);
    if (external) {   // with its next commit
        wl()->place(l->surface, &p);
        l->mapped = true;
        return true;
    }
    const bool moved = !l->mapped || !same(p, l->placed);
    if (l->isEffect()) {
        bool commit = moved;
        if (!l->color || l->colorValue != argb || !l->mapped) {
            if (l->color) wl()->buffer_free(l->color);
            l->color = wl()->color(argb);
            l->colorValue = argb;
            if (!l->color) return false;
            wl()->attach(l->surface, l->color);
            wl()->damage(l->surface, 0, 0, 0, 0);
            commit = true;
        }
        if (commit) {
            wl()->place(l->surface, &p);
            wl()->commit(l->surface, 0);
        }
        l->placed = p;
        l->mapped = true;
        return true;
    }
    const PixelFormat format = l->frame->data->buffer->getPixelFormat();
    const bool opaque = (s.flags & layer_state_t::eLayerOpaque) || format == PIXEL_FORMAT_RGBX_8888 || format == PIXEL_FORMAT_RGB_565;
    const bool fresh = l->committed != l->frame || !l->mapped;
    if (fresh) {
        sp<GraphicBuffer> g = l->frame->data->buffer;
        const wegc_buffer* w = wegc_buffer_of(g->handle);
        uint8_t full = 0;
        uint8_t matrix = w ? wegc_buffer_yuv(w, static_cast<int32_t>(s.dataspace), &full) : 0;
        if (matrix && !(w->dmabuf && wl()->takes(w->fourcc, w->modifier))) {
            const float gw = static_cast<float>(g->getWidth()), gh = static_cast<float>(g->getHeight());
            if (!l->frame->drawn)
                l->frame->drawn = drawLayers({Drawn{.buffer = g, .corner = {vec2(0, 0), vec2(gw, 0), vec2(0, gh), vec2(gw, gh)}, .clip = FloatRect(0, 0, gw, gh),
                                                    .source = FloatRect(0, 0, 1, 1), .opaque = true}}, static_cast<int32_t>(gw), static_cast<int32_t>(gh));
            if (l->frame->drawn) g = l->frame->drawn;
            matrix = full = 0;
        }
        wl()->yuv(l->surface, matrix, full);   // a compositor that cannot be told shows it as it thinks
        auto b = wlBuffer(l, g, opaque);
        if (!b->b) return false;
        l->frame->wl = b;
        if (b->copy) copyFrame(*b, *g);
        wl()->attach(l->surface, b->b);
        b->busy = true;
        if (l->damageAll || l->damage.isEmpty()) {
            wl()->damage(l->surface, 0, 0, 0, 0);
        } else {
            for (const Rect& d : l->damage) wl()->damage(l->surface, d.left, d.top, d.getWidth(), d.getHeight());
        }
        l->damageAll = false;
        l->damage.clear();
    }
    p.opaque = opaque && p.alpha >= 1;
    const bool changed = fresh || !same(p, l->placed);
    if (changed) wl()->place(l->surface, &p);
    if (p.sw > 0 && (p.sw != l->placed.sw || p.sh != l->placed.sh))
        ALOGI("SURFACE %s cropped to %.0fx%.0f+%.0f+%.0f", l->name.c_str(), p.sw, p.sh, p.sx, p.sy);
    l->placed = p;
    if (fresh) {
        wl()->frame(l->surface, frameDone, reinterpret_cast<void*>(static_cast<intptr_t>(l->id)));
        l->pending = true;
        l->pendingSince = systemTime();
        l->asked = l->frames;
        l->committed = l->frame;
        l->mapped = true;
    }
    if (!changed) return true;
    if (l->window) parent = true;
    else wl()->commit(l->surface, fresh);
    return true;
}

// the windows with an input channel, for WindowInfosListener: of this app, as everything here
std::vector<sp<gui::IWindowInfosListener>> sWindowInfosListeners;
std::vector<gui::WindowInfo> sWindowInfos;
bool sWindowInfosChanged;
void updateWindowInfos(std::vector<Item>& items, std::vector<gui::WindowInfo>& out) {   // bottom to top
    for (const Item& i : items) {
        gui::WindowInfo w;
        if (i.layer->state.what & layer_state_t::eInputInfoChanged) {
            w = i.layer->state.getWindowInfo();
        } else {   // as Layer::fillInputInfo: what covers others
            if (!i.layer->frame) continue;
            w.displayId = ui::LogicalDisplayId::DEFAULT;
            w.ownerUid = gui::Uid(getuid());
            w.ownerPid = gui::Pid(getpid());
            w.setInputConfig(gui::WindowInfo::InputConfig::NO_INPUT_CHANNEL, true);
        }
        w.id = i.layer->id;
        // as LayerSnapshotBuilder::updateInput: trusted overlay if the layer or one above it is (Transaction.setTrustedOverlay;
        // WMShell's window decorations): a test's "window on top" (CtsWindowInfoUtils) does not count these
        for (const Layer* p = i.layer; p; p = p->parent)
            if ((p->state.what & layer_state_t::eTrustedOverlayChanged) && p->state.trustedOverlay == gui::TrustedOverlay::ENABLED) {
                w.setInputConfig(gui::WindowInfo::InputConfig::TRUSTED_OVERLAY, true);
                break;
            }
        if (w.name.empty()) w.name = i.layer->name;
        w.alpha = i.alpha;
        w.transform = i.t.inverse();
        const ui::Size b = bufferSize(i.layer);
        // as LayerSnapshotBuilder::fillInputFrameInfo: the frame is the layer's bounds inset by the surface insets (a shadow)
        const float sx = std::clamp(static_cast<float>(w.surfaceInset), 0.f, b.width / 2.f), sy = std::clamp(static_cast<float>(w.surfaceInset), 0.f, b.height / 2.f);
        FloatRect r = i.t.transform(FloatRect(sx, sy, static_cast<float>(b.width) - sx, static_cast<float>(b.height) - sy));
        if (i.clipped) r = b.width > 0 ? r.intersect(i.clip) : i.clip;
        w.frame = Rect(r);
        w.setInputConfig(gui::WindowInfo::InputConfig::NOT_VISIBLE, r.isEmpty());
        out.push_back(w);
    }
}
void tellWindowInfos() {
    if (sWindowInfosListeners.empty()) return;
    const nsecs_t now = systemTime();
    gui::DisplayInfo display;
    display.displayId = ui::LogicalDisplayId::DEFAULT;
    callbacks().post([to = sWindowInfosListeners, u = gui::WindowInfosUpdate({sWindowInfos.rbegin(), sWindowInfos.rend()}, {display}, 0, now)] {
        for (const auto& l : to) l->onWindowInfosChanged(u);
    });
}

void composeLocked() {
    std::vector<gui::WindowInfo> infos;
    std::set<Layer*> shown;
    for (auto& [id, wp] : sWindows) {
        Window* w = wp.get();
        if (!w->root) continue;
        std::vector<Item> items;
        collect(w->root, ui::Transform(), FloatRect(), false, 1, items, 0);
        if (!sWindowInfosListeners.empty()) updateWindowInfos(items, infos);
        const auto root = std::find_if(items.begin(), items.end(), [&](const Item& i) { return i.layer == w->root; });
        if (root == items.end()) {   // hidden: the window layer decides about windows; its content stays
            continue;
        }
        w->root->surface = w->surface;
        const bool fresh = w->root->committed != w->root->frame || !w->root->mapped;
        bool commit = false;
        showLocked(w->root, w, *root, 0, 0, commit);
        std::vector<int32_t> stack;
        for (const Item& i : items) {
            if (i.layer == w->root) { stack.push_back(i.layer->id); continue; }
            if (i.layer->shownIn && i.layer->shownIn != w) dropSurface(i.layer);
            if (!shown.insert(i.layer).second) continue;
            if (showLocked(i.layer, w, i, static_cast<float>(w->w), static_cast<float>(w->h), commit)) stack.push_back(i.layer->id);
            else shown.erase(i.layer);
        }
        if (stack != w->stack) {
            const size_t me = static_cast<size_t>(std::find(stack.begin(), stack.end(), w->root->id) - stack.begin());
            wegc_surface* ref = w->surface;
            for (size_t i = me; i-- > 0;) { wl()->stack(sLayers[stack[i]]->surface, ref, 0); ref = sLayers[stack[i]]->surface; }
            ref = w->surface;
            for (size_t i = me + 1; i < stack.size(); i++) { wl()->stack(sLayers[stack[i]]->surface, ref, 1); ref = sLayers[stack[i]]->surface; }
            w->stack = stack;
            commit = true;
        }
        if (commit) wl()->commit(w->surface, fresh && w->root->mapped);
    }
    for (auto& [id, l] : sLayers) {
        if (l->surface && !l->window && !shown.count(l.get())) {
            hideLocked(l.get());
        }
        checkHeld(l.get());
    }
    if (!sWindowInfosListeners.empty() && (sWindowInfosChanged || infos != sWindowInfos)) {
        sWindowInfosChanged = false;
        sWindowInfos = std::move(infos);
        tellWindowInfos();
    }
}

// ---- transactions ----
void import(std::shared_ptr<BufferData>& d) {   // sMutex: the client's cache
    const client_cache_t& c = d->cachedBuffer;
    const bool cached = d->flags.test(BufferData::BufferDataChange::cachedBufferChanged) && c.token != nullptr;
    if (!cached) return;
    const sp<IBinder> token = c.token.promote();
    const bool local = token && token->localBinder();
    const auto key = std::make_pair(c.token, c.id);
    if (d->buffer) {
        if (local) sLocalBuffers[key] = d->buffer;
        else if (sRemoteBuffers.size() < 1024) sRemoteBuffers[key] = d->buffer;
        return;
    }
    if (local) {
        auto i = sLocalBuffers.find(key);
        if (i != sLocalBuffers.end()) d->buffer = i->second.promote();
    } else {
        auto i = sRemoteBuffers.find(key);
        if (i != sRemoteBuffers.end()) d->buffer = i->second;
    }
    if (!d->buffer) ALOGE("buffer %" PRIu64 " is not in the cache", c.id);
}

// may this transaction be applied now? -1 or a descriptor to wait for; until: look again then
bool readyLocked(Pending& p, std::vector<int32_t>& fds, nsecs_t& until) {
    const nsecs_t now = systemTime();
    TransactionState& s = p.state;
    if (const nsecs_t at = frameTime(s.mFrameTimelineInfo.vsyncId); at > now) {   // a later frame of Choreographer's
        until = std::min(until, at);
        return false;
    }
    if (!s.mIsAutoTimestamp && s.mDesiredPresentTime > now + ms2ns(1) && s.mDesiredPresentTime < now + s2ns(1)) {
        until = std::min(until, s.mDesiredPresentTime);
        return false;
    }
    for (ComposerState& c : s.mComposerStates) {
        if (!(c.state.what & layer_state_t::eBufferChanged) || !c.state.bufferData || !c.state.bufferData->buffer) continue;
        Layer* l = layerOf(c.state.surface);
        if (!l) continue;
        const BufferData& d = *c.state.bufferData;
        if (d.hasBarrier && l->lastNumber < d.barrierFrameNumber && now < p.queued + s2ns(4)) {
            until = std::min(until, p.queued + s2ns(4));
            return false;
        }
        const layer_state_t& x = c.state;   // (BLASTBufferQueue asks for it) one frame at a time
        if ((x.what & layer_state_t::eFlagsChanged && x.mask & layer_state_t::eEnableBackpressure ? x.flags : l->state.flags) & layer_state_t::eEnableBackpressure) {
            if (l->latched) {
                until = std::min(until, now);
                return false;
            }
            if (l->pending && l->mapped) {
                const nsecs_t end = l->pendingSince + patience(l);
                if (now < end) {
                    until = std::min(until, end);
                    return false;
                }
                l->missed++;
            }
            if (!l->mapped && now < l->latchedAt + kTick) {
                until = std::min(until, l->latchedAt + kTick);
                return false;
            }
        }
        if (d.acquireFence && d.acquireFence->isValid() && d.acquireFence->getStatus() == Fence::Status::Unsignaled) {
            const wegc_buffer* w = wegc_buffer_of(d.buffer->handle);
            dma_buf_import_sync_file f = {DMA_BUF_SYNC_WRITE, -1};
            base::unique_fd fd(d.acquireFence->dup());
            f.fd = fd.get();
            // the compositor's GPU waits for it
            if (w && w->dmabuf && fd.ok() && ioctl(wegc_buffer_fd(d.buffer->handle), DMA_BUF_IOCTL_IMPORT_SYNC_FILE, &f) == 0) {
                c.state.bufferData->acquireFence = Fence::NO_FENCE;
                continue;
            }
            fds.push_back(d.acquireFence->get());
            return false;
        }
    }
    return true;
}

// as LayerLifecycleManager: a color layer below all
void setBackground(Layer* l) {
    const half4 c = l->state.bgColor;
    auto i = std::find_if(l->children.begin(), l->children.end(), [](const Layer* x) { return x->backgroundOf; });
    Layer* bg = i == l->children.end() ? nullptr : *i;
    if (!bg && c.a > 0) {
        auto n = std::make_unique<Layer>();
        bg = n.get();
        bg->id = sNextId++;
        bg->name = l->name + "BackgroundColorLayer";
        bg->kind = gui::ISurfaceComposerClient::eFXSurfaceEffect;
        bg->handleAlive = false;
        bg->backgroundOf = true;
        bg->state.z = std::numeric_limits<int32_t>::min();
        setParent(bg, l);
        sLayers[bg->id] = std::move(n);
    }
    if (!bg) return;
    bg->state.color = c;
    bg->state.what |= layer_state_t::eColorChanged | layer_state_t::eAlphaChanged;
}

void applyLocked(TransactionState& t) {
    const nsecs_t now = systemTime();
    std::map<std::pair<IBinder*, int64_t>, size_t> at;
    std::vector<Completion> all;
    auto completion = [&](const ListenerCallbacks& cb) -> Completion& {
        const auto key = std::make_pair(cb.transactionCompletedListener.get(), cb.callbackIds.empty() ? -1 : cb.callbackIds.front().id);
        auto i = at.find(key);
        if (i == at.end()) {
            i = at.emplace(key, all.size()).first;
            all.push_back({cb.transactionCompletedListener, cb.callbackIds, now, {}, {}, {}});
        }
        return all[i->second];
    };
    for (const ListenerCallbacks& cb : t.mCallbacks.mFlattenedListenerCallbacks) completion(cb);
    for (ComposerState& c : t.mComposerStates) {
        layer_state_t& s = c.state;
        Layer* l = layerOf(s.surface);
        if (!l) {
            for (const ListenerCallbacks& cb : s.listeners) completion(cb);
            continue;
        }
        std::vector<ListenerCallbacks> listeners = std::move(s.listeners);
        s.listeners.clear();
        s.what &= ~layer_state_t::eHasListenerCallbacksChanged;
        std::shared_ptr<Frame> replaced;
        uint64_t previousNumber = l->lastNumber;
        bool buffer = false;
        std::variant<nsecs_t, sp<Fence>> acquired = now;
        if (s.what & layer_state_t::eBufferReleaseChannelChanged) l->state.bufferReleaseChannel = s.bufferReleaseChannel;
        if (s.what & layer_state_t::eBufferChanged) {
            replaced = std::move(l->frame);
            l->frame = nullptr;
            if (s.bufferData && s.bufferData->buffer) {
                buffer = true;
                l->latched = true;
                l->latchedAt = now;
                l->frames++;
                l->frame = std::make_shared<Frame>(Frame{s.bufferData, l->state.bufferReleaseChannel, nullptr});
                l->lastNumber = s.bufferData->frameNumber;
                if (s.bufferData->acquireFence) acquired = s.bufferData->acquireFence;
                if (s.what & layer_state_t::eSurfaceDamageRegionChanged) l->damage.orSelf(s.getSurfaceDamageRegion());
                else l->damageAll = true;
            }
            replace(l, std::shared_ptr<Frame>(replaced));
        }
        l->state.merge(s);
        l->state.bufferData = nullptr;
        if (s.what & layer_state_t::eBackgroundColorChanged) setBackground(l);
        if (s.what & layer_state_t::eReparent) {
            const sp<SurfaceControl> p = s.getParentSurfaceControlForChild();
            Layer* to = p ? layerOf(p->getHandle()) : nullptr;
            if (!p || to) setParent(l, to);
            l->state.updateParentLayer(nullptr);
        }
        if (s.what & layer_state_t::eRelativeLayerChanged) {
            const sp<SurfaceControl> p = s.getRelativeLayerSurfaceControl();
            setRelative(l, p ? layerOf(p->getHandle()) : nullptr);
            l->state.updateRelativeLayer(nullptr, s.z);
        } else if (s.what & layer_state_t::eLayerChanged) {
            setRelative(l, nullptr);
        }
        for (const ListenerCallbacks& cb : listeners) {
            Completion& k = completion(cb);
            FrameEventHistoryStats ev(buffer ? l->lastNumber : 0, previousNumber, Fence::NO_FENCE, CompositorTiming(), now, now);
            k.stats.emplace_back(s.surface, acquired, Fence::NO_FENCE, 0u, kMaxAcquired, std::nullopt, ev, ReleaseCallbackId::INVALID_ID);
            if (buffer) k.layers.emplace_back(l->id, l->frames);
            if (replaced && buffer) k.replaced.push_back(replaced);
        }
        maybeDestroy(l);
    }
    for (Completion& k : all) sCompletions.push_back(std::move(k));
    sDirty = true;
}

// what is complete, of every listener in the order of its transactions
void completeLocked(nsecs_t& until) {
    const nsecs_t now = systemTime();
    std::set<IBinder*> blocked;
    std::map<sp<IBinder>, ListenerStats> send;
    for (auto i = sCompletions.begin(); i != sCompletions.end();) {
        Completion& k = *i;
        const bool commit = !k.ids.empty() && k.ids.front().type == CallbackId::Type::ON_COMMIT;
        bool done = !blocked.count(k.listener.get());
        if (done && !commit) {
            for (const auto& f : k.replaced) done &= f->released || !f->wl || !f->wl->busy;
            for (auto [id, frame] : k.layers) {
                auto l = sLayers.find(id);
                if (l == sLayers.end() || !l->second->pending || !l->second->mapped || frame <= l->second->shown) continue;
                const nsecs_t end = k.latch + kHidden;
                if (now >= end) continue;
                until = std::min(until, end);
                done = false;
            }
        }
        if (!done) {
            if (!commit) blocked.insert(k.listener.get());
            ++i;
            continue;
        }
        ListenerStats& s = send[k.listener];
        s.listener = k.listener;
        s.transactionStats.emplace_back(k.ids, k.latch, commit ? nullptr : Fence::NO_FENCE, k.stats);
        sGrave.insert(sGrave.end(), k.replaced.begin(), k.replaced.end());
        i = sCompletions.erase(i);
    }
    for (auto& [listener, stats] : send)
        callbacks().post([stats = std::move(stats)] {
            if (stats.listener->isBinderAlive()) interface_cast<ITransactionCompletedListener>(stats.listener)->onTransactionCompleted(stats);
        });
}

void run() {
    pthread_setname_np(pthread_self(), "composer");
    // a layer may hold the last reference to a binder of this process's Java side (the input window token of a
    // SurfaceControlViewHost, released before its layer): JavaBBinder's destructor needs a JNIEnv on this thread
    JNIEnv* env = nullptr;
    JavaVMAttachArgs args = {JNI_VERSION_1_6, "composer", nullptr};
    if (JavaVM* vm = AndroidRuntime::getJavaVM()) vm->AttachCurrentThreadAsDaemon(&env, &args);
    std::vector<int32_t> fds = {sWake};
    nsecs_t until = -1;
    for (;;) {
        const wegc_wl* w = wl();
        if (w) {
            w->wait(fds.data(), static_cast<int32_t>(fds.size()), until);
        } else {
            std::vector<pollfd> p;
            for (int32_t fd : fds) p.push_back({fd, POLLIN, 0});
            const nsecs_t left = until < 0 ? -1 : std::max<nsecs_t>(until - systemTime(), 0);
            poll(p.data(), p.size(), left < 0 ? -1 : static_cast<int>((left + 999999) / 1000000));
        }
        uint64_t n;
        if (read(sWake, &n, sizeof n) < 0 && errno != EAGAIN) ALOGW("wake: %s", strerror(errno));
        std::vector<TransactionState> applied;   // its binders end without sMutex
        std::vector<int32_t> gone;
        std::vector<std::shared_ptr<Frame>> grave;
        {
            std::lock_guard l(sGoneMutex);
            gone.swap(sGone);
        }
        {
            std::lock_guard l(sMutex);
            if (w) w->dispatch();
            for (int32_t id : gone) {
                auto i = sLayers.find(id);
                if (i == sLayers.end()) continue;
                i->second->handleAlive = false;
                maybeDestroy(i->second.get());
            }
            for (auto& [id, layer] : sLayers) checkHeld(layer.get());
            fds.resize(1);
            nsecs_t next = INT64_MAX;
            for (auto q = sPending.begin(); q != sPending.end();) {
                while (!q->second.empty() && readyLocked(q->second.front(), fds, next)) {
                    applyLocked(q->second.front().state);
                    applied.push_back(std::move(q->second.front().state));
                    q->second.pop_front();
                }
                q = q->second.empty() ? sPending.erase(q) : std::next(q);
            }
            if (sDirty && wl()) {
                sDirty = false;
                composeLocked();
                wl()->flush();
                if (sDirty) next = 0;
            }
            showVirtualLocked();
            for (auto& [id, layer] : sLayers) layer->latched = false;
            completeLocked(next);
            until = next == INT64_MAX ? -1 : next;
            grave.swap(sGrave);
        }
    }
}
void startLocked() {
    if (sWake >= 0) return;
    sWake = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    std::thread(run).detach();
}

sp<SurfaceControl> controlOf(const sp<IBinder>& handle, const sp<SurfaceControl>& like) {
    return sp<SurfaceControl>::make(like->getClient(), handle, 0, "", 0u, 0u, 0);
}

// the state of a layer, as it is, for the layer in another process that takes its place; set, mask: what that one has been told
void hand(Layer* l, const sp<IBinder>& to, TransactionState& t, uint64_t set, uint32_t mask) {   // sRemoteMutex, sMutex
    ComposerState c;
    c.state = l->state;
    c.state.surface = to;
    c.state.what &= ~(layer_state_t::eReparent | layer_state_t::eRelativeLayerChanged | layer_state_t::eHasListenerCallbacksChanged |
                      layer_state_t::eBufferReleaseChannelChanged | layer_state_t::eBufferChanged | layer_state_t::eInputInfoChanged);
    c.state.what &= ~(set & ~layer_state_t::eFlagsChanged);
    c.state.mask = l->state.flags & ~mask;
    if (c.state.mask) c.state.what |= layer_state_t::eFlagsChanged;
    else c.state.what &= ~layer_state_t::eFlagsChanged;
    if (l->state.bufferReleaseChannel) c.state.what |= layer_state_t::eBufferReleaseChannelChanged;
    if (l->frame) {
        c.state.bufferData = l->frame->data;
        c.state.what |= layer_state_t::eBufferChanged;
        l->frame->released = true;   // the other does that
        sGrave.push_back(std::move(l->frame));
        l->frame = nullptr;
    }
    t.mComposerStates.push_back(std::move(c));
    l->forward = to;
}
void applyAllLocked() {
    for (auto& [token, q] : sPending)
        for (Pending& p : q) applyLocked(p.state);
    sPending.clear();
}
// l and what is below it are shown by another process, as `to` there
void adoptBy(int32_t id, const sp<IBinder>& to, uint64_t set, uint32_t mask) {
    std::lock_guard o(sRemoteMutex);
    Remote* r = remoteOf(to);
    if (!r || !r->sameApp) {
        ALOGW("a layer stays here: the other process is not of this app");
        return;
    }
    std::vector<std::pair<int32_t, sp<IBinder>>> todo = {{id, to}};
    for (size_t i = 0; i < todo.size(); i++) {
        std::vector<std::tuple<int32_t, std::string, uint32_t>> children;
        TransactionState t;
        {
            std::lock_guard l(sMutex);
            applyAllLocked();
            auto x = sLayers.find(todo[i].first);
            if (x == sLayers.end()) continue;
            hand(x->second.get(), todo[i].second, t, i ? 0 : set, i ? 0 : mask);
            for (Layer* c : x->second->children) children.emplace_back(c->id, c->name, c->kind);
        }
        sendTo(*r, std::move(t), identity());
        for (auto& [cid, name, kind] : children) {
            sp<IBinder> h;
            int32_t there;
            // (flags as it has them now, in its state)
            if (createRemote(todo[i].second, name, kind & gui::ISurfaceComposerClient::eFXSurfaceMask, &h, &there) == OK) todo.emplace_back(cid, h);
        }
    }
}

status_t LayerHandle::onTransact(uint32_t code, const Parcel& data, Parcel* reply, uint32_t flags) {
    if (code < CREATE || code > CAPTURE) return BBinder::onTransact(code, data, reply, flags);
    if (!data.enforceInterface(kHandle)) return PERMISSION_DENIED;
    switch (code) {
        case CREATE: {
            std::string name;
            uint32_t f;
            sp<IBinder> h;
            int32_t id;
            if (status_t e = data.readUtf8FromUtf16(&name); e != OK) return e;
            if (status_t e = data.readUint32(&f); e != OK) return e;
            if (status_t e = createLayer(name, f, sp<LayerHandle>::fromExisting(this), &h, &id); e != OK) return e;
            reply->writeStrongBinder(h);
            return reply->writeInt32(id);
        }
        case TRANSACT: {
            TransactionState t;
            sp<IBinder> token;
            if (status_t e = t.readFromParcel(&data); e != OK) return ALOGW("transaction of another process: %s", statusToString(e).c_str()), e;
            if (status_t e = data.readStrongBinder(&token); e != OK) return e;
            if (!token || t.mComposerStates.size() > kMaxLayers) return BAD_VALUE;
            t.mDisplayStates.clear();
            t.mInputWindowCommands.clear();
            // the buffers that are no buffers here, and layers of others, are nothing
            std::erase_if(t.mComposerStates, [](const ComposerState& c) { return !c.state.surface || !c.state.surface->localBinder(); });
            for (ComposerState& c : t.mComposerStates) c.state.sanitize(0);   // what is for the system (in this process: the window layer)
            if (!ofThisApp())
                for (ComposerState& c : t.mComposerStates) {
                    const sp<SurfaceControl> p = c.state.what & layer_state_t::eReparent ? c.state.getParentSurfaceControlForChild() : nullptr;
                    if (p && !p->getHandle()->localBinder()) c.state.what &= ~layer_state_t::eReparent;
                }
            return setTransactionState(std::move(t), token);
        }
        case COMPOSER: {
            sp<IBinder> who;
            if (status_t e = data.readStrongBinder(&who); e != OK) return e;
            if (who && !who->localBinder()) {
                Parcel r;
                call(who, IBinder::FIRST_CALL_TRANSACTION, [](Parcel& p) { return p.writeStrongBinder(identity()); }, &r);
            }
            return reply->writeStrongBinder(identity());
        }
        case ADOPT: {
            if (!ofThisApp()) return PERMISSION_DENIED;
            sp<IBinder> to;
            uint64_t set;
            uint32_t mask;
            if (status_t e = data.readStrongBinder(&to); e != OK) return e;
            if (status_t e = data.readUint64(&set); e != OK) return e;
            if (status_t e = data.readUint32(&mask); e != OK) return e;
            if (!to || to->localBinder()) return BAD_VALUE;
            adoptBy(mId, to, set, mask);
            return OK;
        }
        case CAPTURE: {
            // who was given the handle may change the layer, not see it (READ_FRAME_BUFFER on a device)
            const uid_t uid = IPCThreadState::self()->getCallingUid();
            if (uid != getuid() && uid != AID_SHELL && uid != AID_ROOT) return PERMISSION_DENIED;
            gui::LayerCaptureArgs args;
            if (status_t e = args.readFromParcel(&data); e != OK) return e;
            sp<IBinder> listener;
            if (status_t e = data.readStrongBinder(&listener); e != OK) return e;
            if (!listener) return BAD_VALUE;
            args.layerHandle = sp<LayerHandle>::fromExisting(this);
            return captureLayers(args, interface_cast<gui::IScreenCaptureListener>(listener)).transactionError();
        }
    }
    return UNKNOWN_TRANSACTION;
}

} // namespace

status_t createLayer(const std::string& name, uint32_t flags, const sp<IBinder>& parent, sp<IBinder>* handle, int32_t* id) {
    if (parent && !parent->localBinder()) return createRemote(parent, name, flags, handle, id);
    {
        sp<IBinder> forward;
        {
            std::lock_guard l(sMutex);
            if (Layer* p = layerOf(parent)) forward = p->forward;
        }
        if (forward) return createRemote(forward, name, flags, handle, id);
    }
    std::lock_guard l(sMutex);
    if (sLayers.size() >= kMaxLayers) return NO_MEMORY;
    startLocked();
    Layer* p = layerOf(parent);
    if (parent && !p) return BAD_VALUE;
    auto layer = std::make_unique<Layer>();
    layer->id = sNextId++;
    layer->name = name + "#" + std::to_string(layer->id);
    layer->kind = flags;
    if (flags & gui::ISurfaceComposerClient::eHidden) layer->state.flags |= layer_state_t::eLayerHidden;
    if (flags & gui::ISurfaceComposerClient::eOpaque) layer->state.flags |= layer_state_t::eLayerOpaque;
    layer->state.z = 0;
    layer->state.what = 0;
    sp<LayerHandle> h = sp<LayerHandle>::make(layer->id);
    layer->handle = h;
    *id = layer->id;
    *handle = h;
    if (p) setParent(layer.get(), p);
    sLayers[layer->id] = std::move(layer);
    return OK;
}

// the callbacks of a transaction that another process applies name its layer: here it is the client's
class Relay : public BnTransactionCompletedListener {
public:
    explicit Relay(const sp<IBinder>& to) : mTo(to) {}
    void onTransactionCompleted(ListenerStats stats) override {
        {
            std::lock_guard l(sMutex);
            for (TransactionStats& t : stats.transactionStats)
                for (SurfaceStats& s : t.surfaceStats)
                    for (auto& [id, layer] : sLayers)
                        if (layer->forward && layer->forward == s.surfaceControl) s.surfaceControl = layer->handle.promote();
        }
        stats.listener = mTo;
        interface_cast<ITransactionCompletedListener>(mTo)->onTransactionCompleted(stats);
    }
    void onReleaseBuffer(ReleaseCallbackId, sp<Fence>, uint32_t, bool) override {}
    void onTransactionQueueStalled(const String8&) override {}
    void onTrustedPresentationChanged(int, bool) override {}
    static sp<IBinder> of(const sp<IBinder>& listener) {   // sRemoteMutex
        static auto* all = new std::map<sp<IBinder>, sp<Relay>>();
        auto& r = (*all)[listener];
        if (!r) r = sp<Relay>::make(listener);
        return IInterface::asBinder(r);
    }

private:
    const sp<IBinder> mTo;
};

status_t setTransactionState(TransactionState&& state, const sp<IBinder>& applyToken) {
    bool others = false;
    {
        std::lock_guard l(sMutex);
        startLocked();
        for (const client_cache_t& c : state.mUncacheBuffers) {
            sLocalBuffers.erase({c.token, c.id});
            sRemoteBuffers.erase({c.token, c.id});
        }
        for (ComposerState& c : state.mComposerStates) {
            layer_state_t& x = c.state;
            if ((x.what & layer_state_t::eBufferChanged) && x.bufferData) import(x.bufferData);
            auto a = sAdopted.find(x.surface);   // of another process, shown as a layer here
            if (a != sAdopted.end()) x.surface = a->second;
            Layer* own = layerOf(x.surface);
            const sp<SurfaceControl> p = x.what & layer_state_t::eReparent ? x.getParentSurfaceControlForChild() : nullptr;
            Layer* parent = p ? layerOf(p->getHandle()) : nullptr;
            others |= !own || own->forward || (parent && parent->forward) || (p && !parent);
        }
        if (!others && sRemotes.empty()) {
            sPending[applyToken].push_back({std::move(state), systemTime()});
            wake();
            return OK;
        }
    }
    // with layers of other processes, or that they show
    std::lock_guard o(sRemoteMutex);
    for (auto& [who, r] : sRemotes)
        for (const client_cache_t& c : state.mUncacheBuffers)
            if (r.sent.erase(c.id)) {
                TransactionState t;
                t.mUncacheBuffers.push_back(c);
                sendTo(r, std::move(t), applyToken);
            }
    std::map<Remote*, std::vector<ComposerState>> send;
    std::vector<ComposerState> here;
    std::vector<std::pair<int32_t, sp<IBinder>>> adopt;   // layers of ours that get a parent in another process
    for (ComposerState& c : state.mComposerStates) {
        layer_state_t& x = c.state;
        const sp<SurfaceControl> p = x.what & layer_state_t::eReparent ? x.getParentSurfaceControlForChild() : nullptr;
        sp<IBinder> to, remoteParent;
        bool take = false;
        {
            std::lock_guard l(sMutex);
            Layer* own = layerOf(x.surface);
            Layer* parent = p ? layerOf(p->getHandle()) : nullptr;
            if (p) remoteParent = parent ? parent->forward : p->getHandle()->localBinder() ? nullptr : p->getHandle();
            if (!own) {
                to = x.surface;
                take = parent && !parent->forward && to && !to->localBinder();   // it comes to us
            } else if (own->forward) {
                to = own->forward;
            }
        }
        if (take) {
            sp<IBinder> h;
            int32_t id;
            if (createLayer("embedded", gui::ISurfaceComposerClient::eFXSurfaceBufferState, nullptr, &h, &id) == OK) {
                {
                    std::lock_guard l(sMutex);
                    sAdopted[x.surface] = h;
                }
                call(x.surface, ADOPT, [&](Parcel& q) {
                    q.writeStrongBinder(h);
                    q.writeUint64(x.what);
                    return q.writeUint32(x.what & layer_state_t::eFlagsChanged ? x.mask : 0);
                }, nullptr);
                x.surface = h;
                here.push_back(c);
            }
            continue;
        }
        if (!to) {
            if (Remote* r = remoteParent ? remoteOf(remoteParent) : nullptr; r && r->sameApp) {   // a layer of ours below one of another process: there is one for it there
                sp<IBinder> h;
                int32_t id, own = 0;
                if (createRemote(remoteParent, "embedded", gui::ISurfaceComposerClient::eFXSurfaceBufferState, &h, &id) == OK) {
                    {
                        std::lock_guard l(sMutex);
                        if (Layer* o = layerOf(x.surface)) own = o->id;
                    }
                    x.what &= ~layer_state_t::eReparent;
                    adopt.emplace_back(own, h);
                }
            }
            here.push_back(c);
            continue;
        }
        if (to->localBinder()) continue;   // of a layer that ended
        if (p && remoteParent && remoteParent != p->getHandle()) x.updateParentLayer(controlOf(remoteParent, p));
        if (x.surface != to)
            for (ListenerCallbacks& cb : x.listeners)
                if (cb.transactionCompletedListener->localBinder()) cb.transactionCompletedListener = Relay::of(cb.transactionCompletedListener);
        x.surface = to;
        if (Remote* r = remoteOf(to)) send[r].push_back(c);
    }
    for (auto& [r, states] : send) {
        TransactionState t(state.mId, state.mFlags, state.mDesiredPresentTime, state.mIsAutoTimestamp);
        t.mFrameTimelineInfo = state.mFrameTimelineInfo;
        t.mComposerStates = std::move(states);
        sendTo(*r, std::move(t), applyToken);
    }
    {
        std::lock_guard l(sMutex);
        state.mComposerStates = std::move(here);
        if (!state.mComposerStates.empty() || send.empty()) sPending[applyToken].push_back({std::move(state), systemTime()});
    }
    wake();
    if (!adopt.empty())
        callbacks().post([adopt] {
            for (auto& [id, to] : adopt) adoptBy(id, to, 0, 0);
        });
    return OK;
}

void addWindowInfosListener(const sp<gui::IWindowInfosListener>& l) {
    std::lock_guard lock(sMutex);
    startLocked();
    sWindowInfosListeners.push_back(l);
    sWindowInfosChanged = sDirty = true;
    wake();
}
void removeWindowInfosListener(const sp<gui::IWindowInfosListener>& l) {
    std::lock_guard lock(sMutex);
    std::erase_if(sWindowInfosListeners, [&](const auto& x) { return IInterface::asBinder(x) == IInterface::asBinder(l); });
}

// sMutex: what there is to draw of a layer and those below it, bottom to top; the size of the picture
static bool listLocked(Layer* root, const gui::LayerCaptureArgs& args, std::vector<Drawn>& drawn, int32_t& width, int32_t& height, std::vector<std::shared_ptr<Frame>>* frames) {
    const gui::CaptureArgs& a = args.captureArgs;
    std::vector<Item> items;
    Window* window = root->window;
    Window none{};
    root->window = &none;   // in its own coordinates
    const bool hidden = root->hidden();
    root->state.flags &= ~layer_state_t::eLayerHidden;
    collect(root, ui::Transform(), FloatRect(), false, 1, items, 0);
    root->window = window;
    if (hidden) root->state.flags |= layer_state_t::eLayerHidden;
    FloatRect crop(static_cast<float>(a.sourceCrop.left), static_cast<float>(a.sourceCrop.top), static_cast<float>(a.sourceCrop.right), static_cast<float>(a.sourceCrop.bottom));
    if (crop.isEmpty()) {
        const ui::Size b = bufferSize(root);
        crop = b.width > 0 ? FloatRect(0, 0, static_cast<float>(b.width), static_cast<float>(b.height))
                : (root->state.what & layer_state_t::eCropChanged) ? root->state.crop : FloatRect();
        if (crop.isEmpty())
            for (const Item& i : items)
                if (const ui::Size s = bufferSize(i.layer); s.width > 0) {
                    FloatRect r = i.t.transform(FloatRect(0, 0, static_cast<float>(s.width), static_cast<float>(s.height)));
                    if (i.clipped) r = r.intersect(i.clip);
                    crop = crop.isEmpty() ? r : FloatRect(std::min(crop.left, r.left), std::min(crop.top, r.top), std::max(crop.right, r.right), std::max(crop.bottom, r.bottom));
                }
    }
    const float kx = a.frameScaleX > 0 ? a.frameScaleX : 1, ky = a.frameScaleY > 0 ? a.frameScaleY : 1;
    width = static_cast<int32_t>(std::lround(crop.getWidth() * kx));
    height = static_cast<int32_t>(std::lround(crop.getHeight() * ky));
    if (width <= 0 || height <= 0 || width > 16384 || height > 16384) return false;
    auto out = [&](const FloatRect& r) { return FloatRect((r.left - crop.left) * kx, (r.top - crop.top) * ky, (r.right - crop.left) * kx, (r.bottom - crop.top) * ky); };
    for (const Item& i : items) {
        Layer* layer = i.layer;
        if (args.childrenOnly && layer == root) continue;
        if (std::any_of(a.excludeHandles.begin(), a.excludeHandles.end(), [&](const sp<IBinder>& h) { return h == layer->handle.promote(); })) continue;
        const layer_state_t& s = layer->state;
        Drawn d;
        d.alpha = std::clamp(i.alpha, 0.f, 1.f);
        d.clip = i.clipped ? out(i.clip) : FloatRect(0, 0, static_cast<float>(width), static_cast<float>(height));
        FloatRect r;
        if (layer->isEffect()) {
            if (!(s.what & layer_state_t::eColorChanged) || s.color.r < 0 || !i.clipped) continue;
            d.alpha *= s.what & layer_state_t::eAlphaChanged ? static_cast<float>(s.color.a) : 1.f;
            d.r = s.color.r;
            d.g = s.color.g;
            d.b = s.color.b;
            d.source = FloatRect(0, 0, 1, 1);
            const FloatRect c = out(i.clip);
            d.corner[0] = {c.left, c.top};
            d.corner[1] = {c.right, c.top};
            d.corner[2] = {c.left, c.bottom};
            d.corner[3] = {c.right, c.bottom};
            drawn.push_back(d);
            continue;
        }
        const ui::Size size = bufferSize(layer);
        if (!layer->frame || size.width <= 0) continue;
        d.buffer = layer->frame->data->buffer;
        d.fence = layer->frame->data->acquireFence;
            if (frames) frames->push_back(layer->frame);
        d.transform = s.bufferTransform & 7;
        const PixelFormat f = d.buffer->getPixelFormat();
        d.opaque = (s.flags & layer_state_t::eLayerOpaque) || f == PIXEL_FORMAT_RGBX_8888 || f == PIXEL_FORMAT_RGB_565;
        const auto bw = static_cast<float>(d.buffer->getWidth()), bh = static_cast<float>(d.buffer->getHeight());
        FloatRect c = s.bufferCrop.isEmpty() ? FloatRect(0, 0, bw, bh) : s.bufferCrop.toFloatRect().intersect(FloatRect(0, 0, bw, bh));
        d.source = FloatRect(c.left / bw, c.top / bh, c.right / bw, c.bottom / bh);
        const auto w = static_cast<float>(size.width), h = static_cast<float>(size.height);
        const vec2 corners[4] = {{0, 0}, {w, 0}, {0, h}, {w, h}};
        for (int k = 0; k < 4; k++) {
            const vec2 q = i.t.transform(corners[k]);
            d.corner[k] = {(q.x - crop.left) * kx, (q.y - crop.top) * ky};
        }
        r = FloatRect(d.corner[0].x, d.corner[0].y, d.corner[3].x, d.corner[3].y);
        d.filter = std::abs(r.getWidth() - c.getWidth()) > .5f || std::abs(r.getHeight() - c.getHeight()) > .5f;
        drawn.push_back(d);
    }
    return true;
}

binder::Status captureLayers(const gui::LayerCaptureArgs& args, const sp<gui::IScreenCaptureListener>& listener) {
    if (!args.layerHandle || !listener) return binder::Status::fromStatusT(BAD_VALUE);
    if (!args.layerHandle->localBinder())
        return binder::Status::fromStatusT(call(args.layerHandle, CAPTURE, [&](Parcel& p) {
            const status_t e = args.writeToParcel(&p);
            return e != OK ? e : p.writeStrongBinder(IInterface::asBinder(listener));
        }, nullptr));
    auto drawn = std::make_shared<std::vector<Drawn>>();
    int32_t width = 0, height = 0;
    {
        std::lock_guard l(sMutex);
        Layer* root = layerOf(args.layerHandle);
        if (!root) return binder::Status::fromStatusT(NAME_NOT_FOUND);
        if (!listLocked(root, args, *drawn, width, height, nullptr)) return binder::Status::fromStatusT(BAD_VALUE);
    }
    callbacks().post([drawn, width, height, listener] {
        gui::ScreenCaptureResults r;
        r.buffer = drawLayers(*drawn, width, height);
        if (!r.buffer) r.fenceResult = base::unexpected(UNKNOWN_ERROR);
        listener->onScreenCaptureCompleted(r);
    });
    return binder::Status::ok();
}

// ---- virtual displays ----
// any thread: the picture into the Surface (its consumer may be in another process)
static void show(const sp<Surface>& target, const sp<GraphicBuffer>& picture, int32_t width, int32_t height) {
    ANativeWindow* w = target.get();
    native_window_set_buffers_dimensions(w, width, height);
    native_window_set_buffers_format(w, PIXEL_FORMAT_RGBA_8888);
    ANativeWindow_Buffer out;
    void* px = nullptr;
    if (target->lock(&out, nullptr) != OK) return;
    if (picture->lock(GRALLOC_USAGE_SW_READ_OFTEN, &px) == OK) {
        for (int32_t y = 0; y < std::min(height, out.height); y++)
            memcpy(static_cast<uint32_t*>(out.bits) + size_t{static_cast<uint32_t>(out.stride)} * static_cast<size_t>(y),
                   static_cast<uint32_t*>(px) + size_t{picture->getStride()} * static_cast<size_t>(y), size_t{static_cast<uint32_t>(std::min(width, out.width))} * 4);
        picture->unlock();
    }
    target->unlockAndPost();
}
static void showVirtualLocked() {
    static auto* drawing = new Callbacks();
    for (auto i = sVirtual.begin(); i != sVirtual.end();) {
        Virtual& v = i->second;
        Layer* root = layerOf(v.handle.promote());
        if (!root) { i = sVirtual.erase(i); continue; }
        IBinder* key = (i++)->first;
        if (v.drawing) continue;
        gui::LayerCaptureArgs args;
        args.captureArgs.sourceCrop.right = v.width;
        args.captureArgs.sourceCrop.bottom = v.height;
        std::vector<Drawn> drawn;
        std::vector<std::shared_ptr<Frame>> frames;
        int32_t w, h;
        if (!listLocked(root, args, drawn, w, h, &frames) || drawn == v.last) continue;
        v.last = drawn;
        v.drawing = true;
        for (auto& f : frames) f->readers++;
        drawing->post([drawn = std::move(drawn), frames = std::move(frames), target = v.target, key, w, h]() mutable {
            if (const sp<GraphicBuffer> picture = drawLayers(drawn, w, h)) show(target, picture, w, h);
            std::lock_guard l(sMutex);
            for (auto& f : frames) f->readers--;
            sGrave.insert(sGrave.end(), frames.begin(), frames.end());
            frames.clear();
            if (auto i = sVirtual.find(key); i != sVirtual.end()) i->second.drawing = false;
            wake();
        });
    }
}

bool bindVirtual(const sp<IBinder>& handle, const sp<Surface>& target, int32_t width, int32_t height) {
    std::lock_guard l(sMutex);
    if (!layerOf(handle)) return false;
    sVirtual.erase(handle.get());
    if (target) sVirtual[handle.get()] = Virtual{.handle = handle, .target = target, .width = width, .height = height};
    startLocked();
    wake();
    return true;
}

bool bindWindow(const sp<IBinder>& handle, int32_t window, int32_t scale120) {
    std::lock_guard l(sMutex);
    Layer* layer = layerOf(handle);
    if (!layer || !wl() || sWindows.count(window)) return false;
    wegc_surface* s = wl()->window(window);
    if (!s) return false;
    auto w = std::make_unique<Window>(Window{window, scale120, s, layer});
    layer->window = w.get();
    layer->surface = s;
    layer->mapped = false;
    layer->committed = nullptr;
    sWindows[window] = std::move(w);
    sDirty = true;
    wake();
    return true;
}
void scaleWindow(int32_t window, int32_t scale120) {
    std::lock_guard l(sMutex);
    auto i = sWindows.find(window);
    if (i == sWindows.end() || i->second->scale120 == scale120) return;
    i->second->scale120 = scale120;
    sDirty = true;
    wake();
}
void unbindWindow(int32_t window) {
    std::lock_guard l(sMutex);
    auto i = sWindows.find(window);
    if (i == sWindows.end()) return;
    Window* w = i->second.get();
    for (auto& [id, l] : sLayers)
        if (l->shownIn == w) dropSurface(l.get());
    if (w->root) {
        dropSurface(w->root);
        w->root->window = nullptr;
    }
    wl()->surface_free(w->surface);
    wl()->flush();
    sWindows.erase(i);
}
bool shownSize(int32_t window, int32_t* w, int32_t* h) {
    std::lock_guard l(sMutex);
    auto i = sWindows.find(window);
    if (i == sWindows.end() || !i->second->w) return false;
    *w = i->second->w;
    *h = i->second->h;
    return true;
}

wl_surface* externalSurface(const sp<IBinder>& handle, const sp<Surface>& window) {
    std::lock_guard l(sMutex);
    Layer* layer = layerOf(handle);
    if (!layer || !wl()) return nullptr;
    if (!layer->surface) {
        Layer* p = layer;
        for (int d = 0; p && !p->window && d < kMaxDepth; d++) p = p->parent;
        if (!p) return nullptr;
        layer->surface = wl()->child(p->window->surface);
        layer->shownIn = p->window;
        layer->placed = {.alpha = 1};
    }
    layer->external = window;
    sDirty = true;
    wake();
    return wl()->native(layer->surface);
}

} // namespace android::wegc
