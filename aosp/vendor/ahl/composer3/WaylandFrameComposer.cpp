#include "WaylandFrameComposer.h"

#include <android-base/properties.h>
#include <fcntl.h>
#include <inttypes.h>
#include <android-base/unique_fd.h>
#include <cros_gralloc_handle.h>
#include <drm_fourcc.h>
#include <linux/dma-buf.h>
#include <linux/input-event-codes.h>
#include <log/log.h>
#include <poll.h>
#include <stdarg.h>
#include <stdio.h>
#include <string.h>
#include <sync/sync.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>
#include <wayland-client.h>

#include <algorithm>
#include <cstdlib>
#include <array>
#include <cmath>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <map>
#include <mutex>
#include <set>
#include <string>
#include <thread>
#include <vector>

#include "Display.h"
#include "Layer.h"
#include "Time.h"
#include "linux-dmabuf-unstable-v1-client-protocol.h"
#include "presentation-time-client-protocol.h"
#include "viewporter-client-protocol.h"
#include "xdg-activation-v1-client-protocol.h"
#include "xdg-decoration-unstable-v1-client-protocol.h"
#include "xdg-output-unstable-v1-client-protocol.h"
#include "xdg-shell-client-protocol.h"

#ifndef DMA_BUF_IOCTL_EXPORT_SYNC_FILE   // Linux 6.0 uapi, if the headers are older
struct dma_buf_export_sync_file {
    __u32 flags;
    __s32 fd;
};
#define DMA_BUF_IOCTL_EXPORT_SYNC_FILE _IOWR(DMA_BUF_BASE, 2, struct dma_buf_export_sync_file)
#endif

namespace aidl::android::hardware::graphics::composer3::impl {
namespace {

constexpr int64_t kGoneAfterNs = 500000000;   // a task without layers for this long is gone (not between two of its frames)
// a task with layers waits for the broker's word on it (ahl.DesktopTasks tells "app" or "home" as soon as Android knows the
// task's kind, and every task when the bridge connects); none in this time is an error in the log, the task stays without a
// window until it comes. The bridge connects every 500 ms (loop), the broker tells within milliseconds; one second covers a
// connection made after the task's first frame and a broker busy at boot
constexpr int64_t kToldWithinNs = 1000000000;
constexpr int32_t kTouch = 1, kKeyboard = 2;   // devices of the EventHub source (vendor/ahl/input/EventHubSource.cpp)
constexpr int32_t kNoOpWidth = 720, kNoOpHeight = 1280, kNoOpDpi = 320;   // as findNoOpDisplays (DisplayFinder.cpp)
constexpr uint32_t kNoOpHz = 30;
// WindowManager's types of the system's dialogs (WindowManager.LayoutParams): a window of no task of one of them is a
// window of the desktop of its own, as on a device it lies over the apps for the user to answer (the crash and ANR dialogs,
// BaseErrorDialog: TYPE_SYSTEM_ALERT, of a persistent process TYPE_SYSTEM_ERROR; TYPE_SYSTEM_DIALOG, TYPE_KEYGUARD_DIALOG)
constexpr int32_t kTypeSystemAlert = 2003, kTypeSystemDialog = 2008, kTypeKeyguardDialog = 2009, kTypeSystemError = 2010;

// the window of the desktop a layer belongs to: its task's (the task id, > 0), a system dialog's of no task (minus the id
// of the layer that carries the dialog's window, < 0; frameworks-native-0022), or none (0: a layer of the display)
int32_t windowOf(const Layer* layer) {
    if (layer->getTaskId() != 0) return layer->getTaskId();
    switch (layer->getWindowType()) {
        case kTypeSystemAlert:
        case kTypeSystemDialog:
        case kTypeKeyguardDialog:
        case kTypeSystemError:
            return -static_cast<int32_t>(layer->getWindowId() & 0x7fffffff);
        default:
            return 0;
    }
}

// the logical size and the refresh period (ns, 0: unknown) of the desktop's output (init), for the display finder
std::atomic<int32_t> gOutputWidth{0}, gOutputHeight{0};
std::atomic<int64_t> gOutputPeriod{0};

struct WireEvent {   // as EventHubSource.cpp reads it
    int64_t when;
    int32_t device;
    int32_t type, code, value;
};

int64_t nowNs() {
    timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return static_cast<int64_t>(t.tv_sec) * 1000000000 + t.tv_nsec;
}

// the DRM format of the same pixels without their alpha (a layer with BlendMode NONE)
uint32_t opaqueFormat(uint32_t format) {
    switch (format) {
        case DRM_FORMAT_ABGR8888: return DRM_FORMAT_XBGR8888;
        case DRM_FORMAT_ARGB8888: return DRM_FORMAT_XRGB8888;
        case DRM_FORMAT_ABGR2101010: return DRM_FORMAT_XBGR2101010;
        case DRM_FORMAT_ABGR16161616F: return DRM_FORMAT_XBGR16161616F;
        default: return format;
    }
}

int32_t connectUnix(const std::string& path, int32_t type) {
    ::android::base::unique_fd fd(socket(AF_UNIX, type | SOCK_CLOEXEC, 0));
    sockaddr_un a{};
    a.sun_family = AF_UNIX;
    strncpy(a.sun_path, path.c_str(), sizeof(a.sun_path) - 1);
    if (!fd.ok() || connect(fd.get(), reinterpret_cast<sockaddr*>(&a), sizeof(a)) != 0) return -1;
    return fd.release();
}

}  // namespace

struct WaylandFrameComposer::State {
    struct Buffer {
        State* st = nullptr;
        wl_buffer* wl = nullptr;
        ::android::base::unique_fd fd;   // the dma-buf, for the present fence
        bool busy = false;               // attached and not yet released by the compositor
    };
    // one pixel of a colour (wl_shm, premultiplied ARGB8888), as large as its surface's viewport makes it
    struct Pixel {
        wl_buffer* wl = nullptr;
        uint32_t* at = nullptr;
    };
    // a layer of a task that the desktop composes (Composition DEVICE or SOLID_COLOR, validateDisplay): a wl_subsurface of
    // its task's toplevel, below the toplevel's own surface, showing the layer's buffer (the app's dma-buf, no copy) or its
    // colour. What SurfaceFlinger gave last is kept here, so a window configured after its app's only frame shows it
    struct Plane {
        int32_t task = 0;
        wl_surface* surface = nullptr;   // made when its task's window is committed (commit)
        wl_subsurface* sub = nullptr;
        wp_viewport* viewport = nullptr;
        std::map<ino_t, std::unique_ptr<Buffer>> buffers;   // one wl_buffer per buffer of the layer's queue
        Buffer* current = nullptr;    // the buffer SurfaceFlinger gave last
        Buffer* attached = nullptr;   // the one its surface shows
        bool colour = false, opaque = false;   // a colour instead of a buffer; a buffer without alpha (BlendMode NONE)
        uint32_t argb = 0;
        Pixel pixel;
        common::Rect frame{0, 0, 0, 0};       // on the display
        common::FRect crop{0, 0, 0, 0};       // of its buffer
        int32_t z = 0;
        bool dirty = true;    // something of it is not committed yet
        uint64_t seen = 0;    // the last frame that had it
    };
    // a window of the desktop: a task's (id > 0), or a system dialog's of no task (id < 0, windowOf): the broker knows no
    // such window (it is told nothing of it), and its size is Android's (the desktop's sizes are not asked for)
    struct Task {
        State* st = nullptr;
        int32_t id = 0, x = 0, y = 0, w = 0, h = 0;
        bool system() const { return id < 0; }
        wl_surface* surface = nullptr;
        xdg_surface* xsurface = nullptr;
        xdg_toplevel* toplevel = nullptr;
        wp_viewport* viewport = nullptr;
        zxdg_toplevel_decoration_v1* decoration = nullptr;
        bool configured = false, activated = false, shown = false;
        int32_t z = 0;           // the highest z of its layers in the last frame
        int64_t missingSince = 0;   // the first frame without layers of it, 0 while it has some
        int64_t seenAt = 0;         // its first frame with layers; it has no toplevel until the broker told its app
        bool overdue = false;       // not told within kToldWithinNs (logged once)
        std::string appId;          // its xdg_toplevel's
        // the desktop's last configure that asks for another size (xdg_surface serial, 0: none open): acknowledged with the
        // commit that shows the task at a new size (the size asked for, or the one Android gave it), or when the broker kept
        // the task's size ("kept"), so the compositor places the window by the size it shows (xdg-shell: ack, then commit)
        uint32_t configureSerial = 0;
        int32_t askedW = 0, askedH = 0;   // the size it asked for (logical)
        int32_t sinceW = 0, sinceH = 0;   // the task's size (pixels) when it came
        uint32_t inputSerial = 0;   // the serial of the desktop's last button or key release on its window (0: none yet)
        bool client = false;        // layers of it are in the client target (validateDisplay): its surface shows its part of it
        bool dirty = true;          // its window has something to commit (commit)
        std::vector<int64_t> order;   // its planes as they are stacked, bottom to top
    };
    // how a task's window may be activated (xdg-activation-v1), as the broker told it: a token of the desktop's launcher
    // (apk-starter's XDG_ACTIVATION_TOKEN), or "by" the app of the task the desktop had active, whose window got the user's
    // input (a token asked for with that input's serial); used when its window is configured
    struct Asked {
        std::string token;
        int32_t by = 0;
    };

    wl_display* dpy = nullptr;
    wl_compositor* compositor = nullptr;
    wl_subcompositor* subcompositor = nullptr;
    wl_shm* shm = nullptr;
    xdg_wm_base* wm = nullptr;
    wp_viewporter* viewporter = nullptr;
    zwp_linux_dmabuf_v1* dmabuf = nullptr;
    zxdg_decoration_manager_v1* decorations = nullptr;
    xdg_activation_v1* activation = nullptr;
    wl_seat* seat = nullptr;
    wl_pointer* pointer = nullptr;
    wl_keyboard* keyboard = nullptr;
    wp_presentation* presentation = nullptr;
    zxdg_output_manager_v1* xdgOutputs = nullptr;
    struct Output {
        State* st = nullptr;
        wl_output* wl = nullptr;
        int32_t width = 0, height = 0, scale = 1, mhz = 0;   // its current mode (refresh in mHz, 0: unknown) and scale
        int32_t logicalWidth = 0, logicalHeight = 0;         // its size in the desktop's logical pixels (xdg-output)
    };
    std::vector<std::unique_ptr<Output>> outputs;   // as the compositor announced them; the first gives the display's size
    int32_t displayWidth = kNoOpWidth, displayHeight = kNoOpHeight;   // the display (findWaylandDisplays)
    int32_t touchWidth = kNoOpWidth, touchHeight = kNoOpHeight;   // the touch screen's axes (EventHubSource)
    // the desktop's scale of the first output: its mode's pixels per logical pixel (xdg-output, so also a fractional one;
    // without xdg-output wl_output's integer scale). The display has the mode's pixels; a window shows its part of the
    // client target at its logical size (wp_viewport), so the compositor shows the buffer's pixels one to one
    double scale = 1.0;

    std::mutex mu;   // buffers, tasks, last; the event thread dispatches without it
    std::condition_variable released;
    std::map<ino_t, std::unique_ptr<Buffer>> buffers;
    Buffer* last = nullptr;   // the client target of the last frame; none if that frame had no layer in it
    std::map<int32_t, std::unique_ptr<Task>> tasks;
    std::map<int64_t, std::unique_ptr<Plane>> planes;   // by layer
    Pixel clear;   // a transparent pixel: a window's own surface while none of its layers is in the client target
    std::set<std::pair<uint32_t, uint64_t>> formats;   // the dma-buf formats and modifiers the compositor takes
    // the last validateDisplay's result: the layers the desktop composes, the tasks with layers in the client target, and
    // why a layer of a task is in the client target (logged when it changes)
    std::set<int64_t> deviceLayers;
    std::set<int32_t> clientTasks;
    std::map<int64_t, const char*> why;
    std::set<int32_t> removed;   // tasks the broker removed or named home: their layers make no (new) window
    std::map<int32_t, std::pair<std::string, std::string>> told;   // app id and title of tasks told before their first layers
    std::map<int32_t, Asked> asked;   // activations of windows not yet configured
    std::string systemAppId, systemTitle;   // the system dialogs' windows' (the broker's "system APPID TITLE")

    std::string tasksPath, inputPath, lines;
    int32_t tasksFd = -1, inputFd = -1;
    int32_t wake[2] = {-1, -1};
    std::atomic<bool> running{true};
    std::thread thread;
    std::vector<WireEvent> pending;

    // the pointer: a mouse tool on the touch screen (EventHubSource): it hovers over the task under it, its buttons press
    Task* pointerTask = nullptr;
    double px = 0, py = 0;
    uint32_t buttons = 0;           // bits of the buttons held (index: code - BTN_MOUSE)
    int32_t wheel120[2] = {0, 0};   // the wheel's motion of the pointer frame being read, in 1/120 detents (vertical, horizontal)
    bool wheelValue120 = false;     // the frame had axis_value120 events (wl_seat 8): its axis events are not counted again
    // tasks whose app takes the pointer as a finger (the starter's setting "mouse as touch", DesktopTasks "pointer ID touch"):
    // its left button touches, no hover, no other button, no wheel (the loop's thread, as the pointer's events)
    std::set<int32_t> fingers;
    bool finger() const { return pointerTask != nullptr && fingers.count(pointerTask->id) != 0; }
    int32_t keyboardTask = 0;   // the task whose window has the keyboard (wl_keyboard.enter)

    // an activation asked for (xdg_activation_v1.activate): whether the compositor grants it is known after a while
    // (Wayland is right, §9)
    int32_t activateId = 0, topTask = 0;
    int64_t activateDeadline = 0;

    uint64_t frames = 0, acquireFences = 0, acquireSignaled = 0, presentFences = 0, releasedInTime = 0;
    uint64_t clientFrames = 0;   // frames with a task's layer in the client target

    // the display's vsyncs from the desktop (wp_presentation): the feedback of a frame of the window that has the
    // keyboard (else of the first shown one) gives the time it was shown and the refresh of the output it is on; the
    // display's vsync thread follows that grid (Display::setVsyncTimeline). One feedback is asked for at a time.
    Display* display = nullptr;   // mu
    int32_t displayPeriod = 0;    // its active config's vsync period (mu; read when it is made or its config changes,
                                  // as the display holds its own lock then)
    uint32_t presentationClock = CLOCK_MONOTONIC;   // wp_presentation.clock_id
    struct wp_presentation_feedback* feedback = nullptr;   // the one asked for (presentDisplay, mu); the event thread ends it
    Output* feedbackOutput = nullptr;               // its sync_output
    int64_t phase = 0, lastPresented = 0;           // the grid's vsync (CLOCK_MONOTONIC); the previous presentation
    uint64_t lastSeq = 0;
    int64_t offRate = 0;   // the output period that differs from the display's (logged once per value)
    uint64_t presented = 0, discarded = 0, anchored = 0;
    int64_t measured = 0;   // the period between the last two presentations, from their times and MSC

    void tell(const char* fmt, ...) __attribute__((format(printf, 2, 3))) {
        char line[256];
        va_list ap;
        va_start(ap, fmt);
        vsnprintf(line, sizeof(line), fmt, ap);
        va_end(ap);
        ALOGI("hwc3-wayland: -> broker: %s", line);
        if (tasksFd < 0) return;
        const std::string l = std::string(line) + "\n";
        (void)send(tasksFd, l.data(), l.size(), MSG_NOSIGNAL);
    }
    void input(int32_t device, int32_t type, int32_t code, int32_t value) {
        pending.push_back({nowNs(), device, type, code, value});
    }
    void sync(int32_t device) {
        input(device, EV_SYN, SYN_REPORT, 0);
        if (inputFd >= 0) (void)send(inputFd, pending.data(), pending.size() * sizeof(WireEvent), MSG_NOSIGNAL);
        pending.clear();
    }
    Task* taskOf(wl_surface* s) {
        std::scoped_lock l(mu);
        for (auto& [id, t] : tasks)
            if (t->surface == s) return t.get();
        return nullptr;
    }
    int32_t logical(int32_t pixels) const { return std::max(1, static_cast<int32_t>(std::lround(pixels / scale))); }
    void touchAt() {   // the pointer's logical position on its window -> display pixels -> the touch screen's axes
        if (pointerTask == nullptr) return;
        const double x = pointerTask->x + px * scale, y = pointerTask->y + py * scale;
        input(kTouch, EV_ABS, ABS_X, static_cast<int32_t>(x * touchWidth / displayWidth));
        input(kTouch, EV_ABS, ABS_Y, static_cast<int32_t>(y * touchHeight / displayHeight));
    }

    void taskLine(const std::string& line);
    std::map<int32_t, std::array<int32_t, 5>> bounds(Display* display) const;
    void layout(Display* display, int64_t now);
    const char* clientReason(Layer* layer, const std::array<int32_t, 5>& task, const std::vector<common::Rect>& below) const;
    bool makePixel(Pixel* p);
    Buffer* import(std::map<ino_t, std::unique_ptr<Buffer>>* cache, const cros_gralloc_handle* ch, bool opaque);
    void update(Plane* p, Layer* layer, std::vector<std::pair<int64_t, Buffer*>>* replaced);
    void dropSurface(Plane* p);
    void dropBuffers(Plane* p);
    void commit(Task* t);
    void createToplevel(Task* t, const std::string& title, const std::string& appId);
    void createSystemToplevel(Task* t);
    void destroyToplevel(Task* t);
    void activateWith(Task* t);
    void refuse(int32_t id);
    void loop();
};

namespace {

using State = WaylandFrameComposer::State;

// ---- xdg_wm_base, xdg_surface, xdg_toplevel, decoration

void wmPing(void*, xdg_wm_base* wm, uint32_t serial) { xdg_wm_base_pong(wm, serial); }
const xdg_wm_base_listener kWm = {wmPing};

void surfaceConfigure(void* data, xdg_surface* xs, uint32_t serial) {
    auto* t = static_cast<State::Task*>(data);
    std::scoped_lock l(t->st->mu);
    if (t->configured) {   // a new size: acknowledged with the commit that shows it (commit), else now
        const bool resize = !t->system() && t->askedW > 0 && t->askedH > 0 &&
                (t->askedW != t->st->logical(t->w) || t->askedH != t->st->logical(t->h));
        if (!resize) {
            t->configureSerial = 0;
            xdg_surface_ack_configure(xs, serial);
            return;
        }
        if (t->configureSerial == 0) t->sinceW = t->w, t->sinceH = t->h;
        t->configureSerial = serial;
        return;
    }
    xdg_surface_ack_configure(xs, serial);   // the first: before the first buffer
    ALOGI("hwc3-wayland: task %d: toplevel configured", t->id);
    t->configured = true;
    t->st->activateWith(t);   // before its first buffer: the compositor decides with it when it maps the window
    // the frame with its first layers came before this: it is shown now, from what that frame gave (its layers' buffers,
    // which SurfaceFlinger keeps until their next ones). An app that draws once gives no later frame to show it with
    if (t->missingSince == 0) {
        t->st->commit(t);
        wl_display_flush(t->st->dpy);
    }
}
const xdg_surface_listener kSurface = {surfaceConfigure};

void toplevelConfigure(void* data, xdg_toplevel*, int32_t width, int32_t height, wl_array* states) {
    auto* t = static_cast<State::Task*>(data);
    bool activated = false;
    const uint32_t* s = static_cast<const uint32_t*>(states->data);
    for (size_t i = 0; i < states->size / sizeof(uint32_t); i++)
        if (s[i] == XDG_TOPLEVEL_STATE_ACTIVATED) activated = true;
    if (activated != t->activated) {
        t->activated = activated;
        if (!t->system()) t->st->tell("%s %d", activated ? "focus" : "blur", t->id);
        else ALOGI("hwc3-wayland: task %d: %s", t->id, activated ? "activated" : "not activated");
    }
    {
        std::scoped_lock l(t->st->mu);
        t->askedW = width, t->askedH = height;
    }
    // the desktop's size is logical; the task's is in the display's pixels
    if (!t->system() && width > 0 && height > 0 && (width != t->st->logical(t->w) || height != t->st->logical(t->h)))
        t->st->tell("resize %d %ld %ld", t->id, std::lround(width * t->st->scale), std::lround(height * t->st->scale));
}
void toplevelClose(void* data, xdg_toplevel*) {
    auto* t = static_cast<State::Task*>(data);
    if (t->system()) {   // a dialog of the system is answered in it (its buttons), as on a device
        ALOGI("hwc3-wayland: task %d: the desktop's close of a system dialog: answered in the dialog", t->id);
        return;
    }
    t->st->tell("close %d", t->id);
}
const xdg_toplevel_listener kToplevel = {.configure = toplevelConfigure, .close = toplevelClose};   // xdg_wm_base v3

void decorationConfigure(void* data, zxdg_toplevel_decoration_v1*, uint32_t mode) {
    auto* t = static_cast<State::Task*>(data);
    ALOGI("hwc3-wayland: task %d: decoration %s", t->id,
          mode == ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE ? "server side (the compositor's)" : "client side");
    if (!t->system()) t->st->tell("decoration %d %s", t->id, mode == ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE ? "server" : "client");
}
const zxdg_toplevel_decoration_v1_listener kDecoration = {decorationConfigure};

// ---- buffers

void bufferRelease(void* data, wl_buffer*) {
    auto* b = static_cast<State::Buffer*>(data);
    {
        std::scoped_lock l(b->st->mu);
        b->busy = false;
    }
    b->st->released.notify_all();
}
const wl_buffer_listener kBuffer = {bufferRelease};

// ---- seat

void pointerEnter(void* data, wl_pointer*, uint32_t, wl_surface* s, wl_fixed_t x, wl_fixed_t y) {
    auto* st = static_cast<State*>(data);
    st->pointerTask = st->taskOf(s);
    st->px = wl_fixed_to_double(x);
    st->py = wl_fixed_to_double(y);
    if (st->pointerTask == nullptr || st->finger()) return;
    st->touchAt();
    st->input(kTouch, EV_KEY, BTN_TOOL_MOUSE, 1);   // the mouse is over a window: it hovers there
    st->sync(kTouch);
}
void pointerLeave(void* data, wl_pointer*, uint32_t, wl_surface*) {
    auto* st = static_cast<State*>(data);
    if (st->pointerTask == nullptr) return;
    if (st->finger()) {   // a touch ends where the pointer left
        if (st->buttons) st->input(kTouch, EV_KEY, BTN_TOUCH, 0);
    } else {   // a drag ends where the pointer left
        for (uint32_t i = 0; i < 32; i++)
            if (st->buttons & (1u << i)) st->input(kTouch, EV_KEY, static_cast<int32_t>(BTN_MOUSE + i), 0);
        st->input(kTouch, EV_KEY, BTN_TOOL_MOUSE, 0);
    }
    st->buttons = 0;
    st->sync(kTouch);
    st->pointerTask = nullptr;
}
void pointerMotion(void* data, wl_pointer*, uint32_t, wl_fixed_t x, wl_fixed_t y) {
    auto* st = static_cast<State*>(data);
    st->px = wl_fixed_to_double(x);
    st->py = wl_fixed_to_double(y);
    if (st->pointerTask == nullptr || (st->finger() && st->buttons == 0)) return;
    st->touchAt();
    st->sync(kTouch);
}
void pointerButton(void* data, wl_pointer*, uint32_t serial, uint32_t, uint32_t button, uint32_t state) {
    auto* st = static_cast<State*>(data);
    if (st->pointerTask == nullptr || button < BTN_MOUSE || button >= BTN_MOUSE + 32) return;
    // the user's input on this window: its serial is what an activation it causes carries (xdg_activation_token_v1.set_serial;
    // Mutter takes the last button event's serial, KWin any serial since the last press)
    st->pointerTask->inputSerial = serial;
    const bool pressed = state == WL_POINTER_BUTTON_STATE_PRESSED;
    if (st->finger()) {   // the left button is a finger
        if (button != BTN_LEFT) return;
        st->buttons = pressed ? 1 : 0;
        if (pressed) st->touchAt();
        st->input(kTouch, EV_KEY, BTN_TOUCH, pressed ? 1 : 0);
        st->sync(kTouch);
        ALOGI("hwc3-wayland: pointer touch %s on task %d", pressed ? "down" : "up", st->pointerTask->id);
        return;
    }
    const uint32_t bit = 1u << (button - BTN_MOUSE);
    st->buttons = pressed ? st->buttons | bit : st->buttons & ~bit;
    st->touchAt();
    st->input(kTouch, EV_KEY, static_cast<int32_t>(button), pressed ? 1 : 0);   // the mouse's buttons (CursorButtonAccumulator)
    st->sync(kTouch);
    ALOGI("hwc3-wayland: pointer button %u %s on task %d at %d,%d", button, pressed ? "down" : "up", st->pointerTask->id,
          st->pointerTask->x + static_cast<int32_t>(st->px * st->scale), st->pointerTask->y + static_cast<int32_t>(st->py * st->scale));
}
// the wheel: the axis events of a pointer frame, as one event of the wheel's high resolution axes (1/120 detent, evdev's
// REL_WHEEL_HI_RES: up is positive, Wayland's vertical axis: down is positive). A wheel's detents come as axis_value120
// (wl_seat 8); a continuous axis (touchpad, or a compositor without axis_value120) as a distance, 10 logical pixels a detent
// (libinput's and Weston's convention)
void pointerAxis(void* data, wl_pointer*, uint32_t, uint32_t axis, wl_fixed_t value) {
    auto* st = static_cast<State*>(data);
    if (st->wheelValue120 || axis > WL_POINTER_AXIS_HORIZONTAL_SCROLL) return;
    st->wheel120[axis] += static_cast<int32_t>(std::lround(wl_fixed_to_double(value) * 12));
}
void pointerAxisValue120(void* data, wl_pointer*, uint32_t axis, int32_t value120) {
    auto* st = static_cast<State*>(data);
    if (axis > WL_POINTER_AXIS_HORIZONTAL_SCROLL) return;
    if (!st->wheelValue120) st->wheel120[0] = st->wheel120[1] = 0;   // the frame's axis events counted it already
    st->wheelValue120 = true;
    st->wheel120[axis] += value120;
}
void pointerFrame(void* data, wl_pointer*) {
    auto* st = static_cast<State*>(data);
    const int32_t v = st->wheel120[0], h = st->wheel120[1];
    st->wheel120[0] = st->wheel120[1] = 0;
    st->wheelValue120 = false;
    if (st->pointerTask == nullptr || st->finger() || (v == 0 && h == 0)) return;
    if (v != 0) st->input(kTouch, EV_REL, REL_WHEEL_HI_RES, -v);
    if (h != 0) st->input(kTouch, EV_REL, REL_HWHEEL_HI_RES, h);
    st->sync(kTouch);
    ALOGI("hwc3-wayland: wheel %d %d (1/120) on task %d", -v, h, st->pointerTask->id);
}
void pointerAxisSource(void*, wl_pointer*, uint32_t) {}
void pointerAxisStop(void*, wl_pointer*, uint32_t, uint32_t) {}
void pointerAxisDiscrete(void*, wl_pointer*, uint32_t, int32_t) {}
void pointerAxisRelativeDirection(void*, wl_pointer*, uint32_t, uint32_t) {}
const wl_pointer_listener kPointer = {pointerEnter, pointerLeave, pointerMotion, pointerButton, pointerAxis,
                                      pointerFrame, pointerAxisSource, pointerAxisStop, pointerAxisDiscrete,
                                      pointerAxisValue120, pointerAxisRelativeDirection};

void keyboardKeymap(void*, wl_keyboard*, uint32_t, int32_t fd, uint32_t) { close(fd); }
void keyboardEnter(void* data, wl_keyboard*, uint32_t, wl_surface* s, wl_array*) {
    auto* st = static_cast<State*>(data);
    State::Task* t = st->taskOf(s);
    st->keyboardTask = t ? t->id : 0;
    ALOGI("hwc3-wayland: keyboard focus on task %d", t ? t->id : -1);
}
void keyboardLeave(void* data, wl_keyboard*, uint32_t, wl_surface*) { static_cast<State*>(data)->keyboardTask = 0; }
void keyboardKey(void* data, wl_keyboard*, uint32_t serial, uint32_t, uint32_t key, uint32_t state) {
    auto* st = static_cast<State*>(data);
    if (state == WL_KEYBOARD_KEY_STATE_RELEASED) {   // as a button (Mutter takes the last key release's serial)
        std::scoped_lock l(st->mu);
        auto it = st->tasks.find(st->keyboardTask);
        if (it != st->tasks.end()) it->second->inputSerial = serial;
    }
    st->input(kKeyboard, EV_KEY, static_cast<int32_t>(key), state == WL_KEYBOARD_KEY_STATE_PRESSED ? 1 : 0);
    st->sync(kKeyboard);
    ALOGI("hwc3-wayland: key %u %s", key, state == WL_KEYBOARD_KEY_STATE_PRESSED ? "down" : "up");
}
void keyboardModifiers(void*, wl_keyboard*, uint32_t, uint32_t, uint32_t, uint32_t, uint32_t) {}
void keyboardRepeat(void*, wl_keyboard*, int32_t, int32_t) {}
const wl_keyboard_listener kKeyboardL = {keyboardKeymap, keyboardEnter, keyboardLeave, keyboardKey, keyboardModifiers,
                                         keyboardRepeat};

void seatCapabilities(void* data, wl_seat* seat, uint32_t caps) {
    auto* st = static_cast<State*>(data);
    if ((caps & WL_SEAT_CAPABILITY_POINTER) && st->pointer == nullptr) {
        st->pointer = wl_seat_get_pointer(seat);
        wl_pointer_add_listener(st->pointer, &kPointer, st);
    }
    if ((caps & WL_SEAT_CAPABILITY_KEYBOARD) && st->keyboard == nullptr) {
        st->keyboard = wl_seat_get_keyboard(seat);
        wl_keyboard_add_listener(st->keyboard, &kKeyboardL, st);
    }
}
void seatName(void*, wl_seat*, const char*) {}
const wl_seat_listener kSeat = {seatCapabilities, seatName};

// ---- outputs: the first one's current mode and scale give the display's size and its first refresh rate; every one's
// rate is the vsync period of a window on it when the compositor's feedback has none

void outputGeometry(void*, wl_output*, int32_t, int32_t, int32_t, int32_t, int32_t, const char*, const char*, int32_t) {}
void outputMode(void* data, wl_output*, uint32_t flags, int32_t width, int32_t height, int32_t mhz) {
    auto* o = static_cast<State::Output*>(data);
    if (flags & WL_OUTPUT_MODE_CURRENT) o->width = width, o->height = height, o->mhz = std::max(mhz, 0);
}
void outputDone(void*, wl_output*) {}
void outputScale(void* data, wl_output*, int32_t factor) { static_cast<State::Output*>(data)->scale = std::max(factor, 1); }
const wl_output_listener kOutput = {outputGeometry, outputMode, outputDone, outputScale};

void xdgOutputPosition(void*, zxdg_output_v1*, int32_t, int32_t) {}
void xdgOutputLogicalSize(void* data, zxdg_output_v1*, int32_t width, int32_t height) {
    auto* o = static_cast<State::Output*>(data);
    o->logicalWidth = width, o->logicalHeight = height;
}
void xdgOutputDone(void*, zxdg_output_v1*) {}
void xdgOutputName(void*, zxdg_output_v1*, const char*) {}
void xdgOutputDescription(void*, zxdg_output_v1*, const char*) {}
const zxdg_output_v1_listener kXdgOutput = {xdgOutputPosition, xdgOutputLogicalSize, xdgOutputDone, xdgOutputName,
                                            xdgOutputDescription};

// ---- presentation: the display's vsyncs on the grid of the output the window is shown on

int64_t periodOfMhz(int32_t mhz) { return mhz > 0 ? 1000000000000LL / mhz : 0; }

void presentationClockId(void* data, wp_presentation*, uint32_t clock) {
    static_cast<State*>(data)->presentationClock = clock;
}
const wp_presentation_listener kPresentation = {presentationClockId};

void feedbackSyncOutput(void* data, struct wp_presentation_feedback*, wl_output* output) {
    auto* st = static_cast<State*>(data);
    st->feedbackOutput = output ? static_cast<State::Output*>(wl_output_get_user_data(output)) : nullptr;
}
void feedbackPresented(void* data, struct wp_presentation_feedback* f, uint32_t secHi, uint32_t secLo, uint32_t nsec,
                       uint32_t refresh, uint32_t seqHi, uint32_t seqLo, uint32_t flags) {
    auto* st = static_cast<State*>(data);
    wp_presentation_feedback_destroy(f);
    int64_t shownAt = static_cast<int64_t>((static_cast<uint64_t>(secHi) << 32) | secLo) * 1000000000 + nsec;
    if (st->presentationClock != CLOCK_MONOTONIC) {   // the compositor's clock, mapped to Android's (CLOCK_MONOTONIC)
        timespec c;
        if (clock_gettime(static_cast<clockid_t>(st->presentationClock), &c) != 0) {
            std::scoped_lock l(st->mu);
            st->feedback = nullptr;
            return;
        }
        shownAt += nowNs() - (static_cast<int64_t>(c.tv_sec) * 1000000000 + c.tv_nsec);
    }
    const uint64_t seq = (static_cast<uint64_t>(seqHi) << 32) | seqLo;
    // the period: the compositor's refresh of the output; without one (0: unknown or variable), that output's mode
    const int64_t period = refresh > 0 ? refresh : st->feedbackOutput ? periodOfMhz(st->feedbackOutput->mhz) : 0;
    std::scoped_lock l(st->mu);
    st->feedback = nullptr;
    st->presented++;
    if (st->lastPresented != 0 && seq > st->lastSeq && shownAt > st->lastPresented)
        st->measured = (shownAt - st->lastPresented) / static_cast<int64_t>(seq - st->lastSeq);
    st->lastPresented = shownAt, st->lastSeq = seq;
    const int32_t displayPeriod = st->displayPeriod;
    if (period <= 0 || st->display == nullptr || displayPeriod <= 0) return;
    if (std::llabs(period - displayPeriod) > displayPeriod / 200) {
        // another rate than the display's mode (a window on another output, the output's mode changed): the display's
        // vsyncs stay as they are; changing the display's mode is not built
        if (st->offRate != period)
            ALOGW("hwc3-wayland: vsync: the window's output refreshes every %" PRId64 " ns, the display's mode every %d ns:"
                  " the display's vsyncs keep its mode", period, displayPeriod);
        st->offRate = period;
        return;
    }
    st->offRate = 0;
    // the grid: snapped to a presentation that is off by more than a quarter period, else moved an eighth of the way
    // (the times of one output are on its grid; a single late one does not move it)
    const int64_t off = st->phase == 0 ? period : (shownAt - st->phase) % period;
    const int64_t error = off > period / 2 ? off - period : off < -period / 2 ? off + period : off;
    if (st->phase == 0 || std::llabs(error) > period / 4) {
        st->phase = shownAt;
    } else {
        st->phase = shownAt - error + error / 8;
    }
    if (st->display->setVsyncTimeline(st->phase, period) == HWC3::Error::None) st->anchored++;
    if (st->anchored == 1)
        ALOGI("hwc3-wayland: vsync from the desktop: presentation clock %u, refresh %u ns (output mode %d mHz), flags 0x%x:"
              " the display's vsyncs every %" PRId64 " ns on the output's grid",
              st->presentationClock, refresh, st->feedbackOutput ? st->feedbackOutput->mhz : 0, flags, period);
    if (st->presented % 300 == 1)
        ALOGI("hwc3-wayland: vsync: presented %" PRIu64 " (discarded %" PRIu64 "), anchored %" PRIu64 ", period %" PRId64
              " ns, measured %" PRId64 " ns, phase error %" PRId64 " ns",
              st->presented, st->discarded, st->anchored, period, st->measured, error);
}
void feedbackDiscarded(void* data, struct wp_presentation_feedback* f) {
    auto* st = static_cast<State*>(data);
    wp_presentation_feedback_destroy(f);
    std::scoped_lock l(st->mu);
    st->feedback = nullptr;
    st->discarded++;
}
const wp_presentation_feedback_listener kFeedback = {feedbackSyncOutput, feedbackPresented, feedbackDiscarded};

// ---- the dma-buf formats the compositor takes (zwp_linux_dmabuf_v1 version 3: told at the bind)

void dmabufFormat(void*, zwp_linux_dmabuf_v1*, uint32_t) {}
void dmabufModifier(void* data, zwp_linux_dmabuf_v1*, uint32_t format, uint32_t hi, uint32_t lo) {
    static_cast<State*>(data)->formats.emplace(format, (static_cast<uint64_t>(hi) << 32) | lo);
}
const zwp_linux_dmabuf_v1_listener kDmabuf = {dmabufFormat, dmabufModifier};

// ---- registry

void global(void* data, wl_registry* r, uint32_t name, const char* iface, uint32_t version) {
    auto* st = static_cast<State*>(data);
    auto bind = [&](const wl_interface* i, uint32_t v) { return wl_registry_bind(r, name, i, std::min(version, v)); };
    if (!strcmp(iface, wl_compositor_interface.name)) {
        st->compositor = static_cast<wl_compositor*>(bind(&wl_compositor_interface, 4));
    } else if (!strcmp(iface, xdg_wm_base_interface.name)) {
        st->wm = static_cast<xdg_wm_base*>(bind(&xdg_wm_base_interface, 3));
        xdg_wm_base_add_listener(st->wm, &kWm, st);
    } else if (!strcmp(iface, wp_viewporter_interface.name)) {
        st->viewporter = static_cast<wp_viewporter*>(bind(&wp_viewporter_interface, 1));
    } else if (!strcmp(iface, zwp_linux_dmabuf_v1_interface.name)) {
        st->dmabuf = static_cast<zwp_linux_dmabuf_v1*>(bind(&zwp_linux_dmabuf_v1_interface, 3));
        zwp_linux_dmabuf_v1_add_listener(st->dmabuf, &kDmabuf, st);
    } else if (!strcmp(iface, wl_subcompositor_interface.name)) {
        st->subcompositor = static_cast<wl_subcompositor*>(bind(&wl_subcompositor_interface, 1));
    } else if (!strcmp(iface, wl_shm_interface.name)) {
        st->shm = static_cast<wl_shm*>(bind(&wl_shm_interface, 1));
    } else if (!strcmp(iface, zxdg_decoration_manager_v1_interface.name)) {
        st->decorations = static_cast<zxdg_decoration_manager_v1*>(bind(&zxdg_decoration_manager_v1_interface, 1));
    } else if (!strcmp(iface, xdg_activation_v1_interface.name)) {
        st->activation = static_cast<xdg_activation_v1*>(bind(&xdg_activation_v1_interface, 1));
    } else if (!strcmp(iface, wp_presentation_interface.name)) {
        st->presentation = static_cast<wp_presentation*>(bind(&wp_presentation_interface, 1));
        wp_presentation_add_listener(st->presentation, &kPresentation, st);
    } else if (!strcmp(iface, zxdg_output_manager_v1_interface.name)) {
        st->xdgOutputs = static_cast<zxdg_output_manager_v1*>(bind(&zxdg_output_manager_v1_interface, 2));
    } else if (!strcmp(iface, wl_output_interface.name)) {
        auto o = std::make_unique<State::Output>();
        o->st = st;
        o->wl = static_cast<wl_output*>(bind(&wl_output_interface, 2));
        wl_output_add_listener(o->wl, &kOutput, o.get());
        st->outputs.push_back(std::move(o));
    } else if (!strcmp(iface, wl_seat_interface.name) && st->seat == nullptr) {
        st->seat = static_cast<wl_seat*>(bind(&wl_seat_interface, 8));   // 8: axis_value120
        wl_seat_add_listener(st->seat, &kSeat, st);
    }
}
void globalRemove(void*, wl_registry*, uint32_t) {}
const wl_registry_listener kRegistry = {global, globalRemove};

// a token the bridge asked for (the task's id): the task's window is activated with it, if it is still there
struct TokenFor {
    State* st;
    int32_t id;
};
void activationDone(void* data, xdg_activation_token_v1* token, const char* value) {
    std::unique_ptr<TokenFor> f(static_cast<TokenFor*>(data));
    xdg_activation_token_v1_destroy(token);
    std::scoped_lock l(f->st->mu);
    auto it = f->st->tasks.find(f->id);
    if (it == f->st->tasks.end() || it->second->surface == nullptr) return;
    ALOGI("hwc3-wayland: task %d: activation with the compositor's token %s", f->id, value);
    xdg_activation_v1_activate(f->st->activation, value, it->second->surface);
    f->st->activateId = f->id;
    f->st->activateDeadline = nowNs() + 1000000000;
}
const xdg_activation_token_v1_listener kActivationToken = {activationDone};

}  // namespace

void State::createToplevel(Task* t, const std::string& title, const std::string& appId) {
    t->surface = wl_compositor_create_surface(compositor);
    t->xsurface = xdg_wm_base_get_xdg_surface(wm, t->surface);
    xdg_surface_add_listener(t->xsurface, &kSurface, t);
    t->toplevel = xdg_surface_get_toplevel(t->xsurface);
    t->appId = appId;
    xdg_toplevel_add_listener(t->toplevel, &kToplevel, t);
    xdg_toplevel_set_title(t->toplevel, title.c_str());
    xdg_toplevel_set_app_id(t->toplevel, appId.c_str());
    if (decorations != nullptr) {   // the compositor's decoration where it has one (§8)
        t->decoration = zxdg_decoration_manager_v1_get_toplevel_decoration(decorations, t->toplevel);
        zxdg_toplevel_decoration_v1_add_listener(t->decoration, &kDecoration, t);
        zxdg_toplevel_decoration_v1_set_mode(t->decoration, ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
    }
    t->viewport = wp_viewporter_get_viewport(viewporter, t->surface);
    if (t->system()) {   // Android's size: the desktop is asked not to change it
        xdg_toplevel_set_min_size(t->toplevel, logical(t->w), logical(t->h));
        xdg_toplevel_set_max_size(t->toplevel, logical(t->w), logical(t->h));
    }
    wl_surface_commit(t->surface);   // no buffer: asks for the first configure
    ALOGI("hwc3-wayland: task %d: xdg_toplevel \"%s\" app id %s for %d,%d %dx%d, %.1f ms after its first layers", t->id,
          title.c_str(), appId.c_str(), t->x, t->y, t->w, t->h, static_cast<double>(nowNs() - t->seenAt) / 1e6);
}

// A dialog of the system (no task) asks the user, over the app the user works in, as on a device: while a window of an
// app of the world is active, it is activated with a token for the user's last input there (xdg-activation-v1, as an
// app's start from the active window, §9); otherwise the compositor decides (it may show that the window wants attention)
void State::createSystemToplevel(Task* t) {
    if (systemAppId.empty()) return;   // until the broker told the system's app id
    for (auto& [id, other] : tasks)
        if (id > 0 && other->activated) asked[t->id].by = id;
    createToplevel(t, systemTitle, systemAppId);
}

void State::destroyToplevel(Task* t) {
    if (pointerTask == t) pointerTask = nullptr;
    for (auto& [id, p] : planes)
        if (p->task == t->id) dropSurface(p.get());
    t->order.clear();
    if (t->decoration) zxdg_toplevel_decoration_v1_destroy(t->decoration);
    wp_viewport_destroy(t->viewport);
    xdg_toplevel_destroy(t->toplevel);
    xdg_surface_destroy(t->xsurface);
    wl_surface_destroy(t->surface);
    ALOGI("hwc3-wayland: task %d: xdg_toplevel destroyed", t->id);
}

// xdg-activation-v1 (Wayland is right, §9): the bridge asks the compositor to activate a window only with what shows that
// the user wants it: the desktop launcher's token, or a token for the user's input in the window of the app that started
// it (its serial, the seat, that window: what the protocol asks for, xdg_activation_token_v1.set_serial/set_surface).
// Without either it asks for nothing: whether a new window takes the focus is then the compositor's policy (KWin: focus
// stealing prevention; Mutter: focus-new-windows). Called with mu held, once the task's window is configured.
void State::activateWith(Task* t) {
    auto a = asked.find(t->id);
    if (a == asked.end() || activation == nullptr) return;
    const Asked how = a->second;
    asked.erase(a);
    if (!how.token.empty()) {
        ALOGI("hwc3-wayland: task %d: activation with the launcher's token %s", t->id, how.token.c_str());
        xdg_activation_v1_activate(activation, how.token.c_str(), t->surface);
        activateId = t->id;
        activateDeadline = nowNs() + 1000000000;
        return;
    }
    auto by = tasks.find(how.by);
    if (by == tasks.end() || by->second->surface == nullptr || by->second->inputSerial == 0 || seat == nullptr) {
        ALOGI("hwc3-wayland: task %d: started by task %d, no input of the user there: no activation", t->id, how.by);
        return;
    }
    xdg_activation_token_v1* token = xdg_activation_v1_get_activation_token(activation);
    xdg_activation_token_v1_add_listener(token, &kActivationToken, new TokenFor{this, t->id});
    xdg_activation_token_v1_set_serial(token, by->second->inputSerial, seat);
    xdg_activation_token_v1_set_surface(token, by->second->surface);
    xdg_activation_token_v1_set_app_id(token, t->appId.c_str());
    xdg_activation_token_v1_commit(token);
    ALOGI("hwc3-wayland: task %d: started by task %d: a token for its input (serial %u)", t->id, how.by, by->second->inputSerial);
}

// Android focused a task whose window the desktop did not activate: the active window keeps the focus (DesktopTasks)
void State::refuse(int32_t id) {
    int32_t active = 0;
    for (auto& [other, t] : tasks)
        if (t->activated && !t->system()) active = other;
    if (id > 0 && active != 0 && active != id) tell("refused %d %d", id, active);
}

// the broker's lines (ahl.DesktopTasks), told as soon as Android knows a task, before or after its first layers: "app ID APPID
// TITLE", the task's window is made named as its app (again: a new title); "home ID", the home task is no window of the
// desktop (draft 7.2 §8): it gets none, its layers make none; "removed ID", the task is gone (its window goes without
// waiting for a frame without its layers); "activate ID TOKEN", an activity was started into the task from the desktop's
// launcher with this token; "launched ID BY", an activity was started into the task by the app of task BY, the task the
// desktop had active (xdg-activation-v1, activateWith); "kept ID", the broker left the task's size as it was after the desktop's
// "resize" (the open configure is acknowledged now); "pointer ID touch|mouse", the pointer over the task's window is a finger
// (the app's setting "mouse as touch") or the mouse
void State::taskLine(const std::string& line) {
    int32_t id = 0, n = 0;
    char appId[256];
    if (sscanf(line.c_str(), "system %255s %n", appId, &n) == 1) {   // the system dialogs' windows' app id and title
        std::unique_lock l(mu);
        systemAppId = appId;
        systemTitle = n > 0 ? line.c_str() + n : "";
        for (auto& [w, t] : tasks)
            if (t->system() && t->toplevel == nullptr) createSystemToplevel(t.get());
        return;
    }
    if (sscanf(line.c_str(), "removed %d", &id) == 1 || sscanf(line.c_str(), "home %d", &id) == 1) {
        std::unique_lock l(mu);
        told.erase(id);
        asked.erase(id);
        fingers.erase(id);
        auto it = tasks.find(id);
        if (!removed.insert(id).second && it == tasks.end()) return;   // told twice (the desktop's close, onTaskRemoved)
        if (it == tasks.end()) {
            ALOGI("hwc3-wayland: task %d: %s before its first layers", id, line.c_str());
            return;
        }
        if (it->second->toplevel != nullptr) {   // a removed task's window
            destroyToplevel(it->second.get());
            tell("gone %d", id);
        } else {
            ALOGI("hwc3-wayland: task %d: %s, no window", id, line.c_str());
        }
        if (topTask == id) topTask = 0;
        tasks.erase(it);
        return;
    }
    char how[16];
    if (sscanf(line.c_str(), "pointer %d %15s", &id, how) == 2) {   // the app's pointer: "touch" (a finger) or "mouse"
        if (!strcmp(how, "touch")) fingers.insert(id); else fingers.erase(id);
        return;
    }
    if (sscanf(line.c_str(), "kept %d", &id) == 1) {   // the broker left the task's size as it was: the configure's answer
        std::unique_lock l(mu);
        auto it = tasks.find(id);
        if (it == tasks.end() || it->second->configureSerial == 0) return;
        xdg_surface_ack_configure(it->second->xsurface, it->second->configureSerial);
        it->second->configureSerial = 0;
        if (it->second->shown) commit(it->second.get());
        return;
    }
    char token[256];
    int32_t by = 0;
    const bool withToken = sscanf(line.c_str(), "activate %d %255s", &id, token) == 2;
    if (withToken || sscanf(line.c_str(), "launched %d %d", &id, &by) == 2) {
        std::unique_lock l(mu);
        if (removed.count(id) != 0) return;
        Asked& a = asked[id];
        if (withToken) a.token = token; else if (a.token.empty()) a.by = by;   // the launcher's token is the stronger word
        auto it = tasks.find(id);
        if (it != tasks.end() && it->second->configured) activateWith(it->second.get());   // a task brought to the front
        return;
    }
    if (sscanf(line.c_str(), "app %d %255s %n", &id, appId, &n) == 2) {
        std::unique_lock l(mu);
        auto it = tasks.find(id);
        const std::string title = n > 0 ? line.c_str() + n : "";
        if (removed.count(id) != 0) return;
        if (it == tasks.end()) {   // its window is made with its first layers (layout)
            ALOGI("hwc3-wayland: task %d: app %s \"%s\" before its first layers, at monotonic %" PRId64 " ms", id, appId,
                  title.c_str(), nowNs() / 1000000);
            told[id] = {appId, title};
            return;
        }
        Task* t = it->second.get();
        ALOGI("hwc3-wayland: task %d: app %s \"%s\" %.1f ms after its first layers", id, appId, title.c_str(),
              static_cast<double>(nowNs() - t->seenAt) / 1e6);
        if (t->toplevel == nullptr) {
            createToplevel(t, title, appId);
        } else {   // a new title (its task description)
            xdg_toplevel_set_app_id(t->toplevel, appId);
            t->appId = appId;
            xdg_toplevel_set_title(t->toplevel, title.c_str());
        }
    }
}

// which task is where: SurfaceFlinger's layers carry their task's id (frameworks-native-0022, Layer::getTaskId), a system
// dialog's layers their window (windowOf); a task is the bounds of its layers' display frames on the display (left, top, right, bottom, and the highest z of its layers)
std::map<int32_t, std::array<int32_t, 5>> State::bounds(Display* display) const {
    std::map<int32_t, std::array<int32_t, 5>> seen;
    for (Layer* layer : display->getOrderedLayers()) {
        const int32_t id = windowOf(layer);
        if (id == 0 || removed.count(id) != 0) continue;
        common::Rect f = layer->getDisplayFrame();   // within the display: wp_viewport's source must be
        f.left = std::max(f.left, 0), f.top = std::max(f.top, 0), f.right = std::min(f.right, displayWidth), f.bottom = std::min(f.bottom, displayHeight);
        if (f.right <= f.left || f.bottom <= f.top) continue;
        auto [it, fresh] = seen.try_emplace(id, std::array<int32_t, 5>{f.left, f.top, f.right, f.bottom, layer->getZOrder()});
        if (fresh) continue;
        auto& b = it->second;
        b = {std::min(b[0], f.left), std::min(b[1], f.top), std::max(b[2], f.right), std::max(b[3], f.bottom),
             std::max(b[4], layer->getZOrder())};
    }
    return seen;
}

// A task seen the first time gets its toplevel once the broker told its app (now, or later in taskLine), one without layers
// in the frames of kGoneAfterNs loses it (loop). Android's top task is the one with the highest layer.
void State::layout(Display* display, int64_t now) {
    const std::map<int32_t, std::array<int32_t, 5>> seen = bounds(display);
    for (auto& [id, t] : tasks)
        if (seen.count(id) == 0 && t->missingSince == 0) t->missingSince = now;
    int32_t top = 0, topZ = INT32_MIN;
    for (auto& [id, b] : seen) {
        auto& t = tasks[id];
        const bool fresh = t == nullptr;
        if (fresh) {
            t = std::make_unique<Task>();
            t->st = this;
            t->id = id;
            t->seenAt = now;
        }
        const int32_t x = b[0], y = b[1];
        if (fresh || x != t->x || y != t->y || b[2] - x != t->w || b[3] - y != t->h) {
            ALOGI("hwc3-wayland: task %d at %d,%d %dx%d", id, x, y, b[2] - x, b[3] - y);
            t->dirty = true;
            for (auto& [layer, p] : planes)   // their places are relative to the task's
                if (p->task == id) p->dirty = true;
        }
        const bool resized = b[2] - x != t->w || b[3] - y != t->h;
        t->x = x, t->y = y, t->w = b[2] - x, t->h = b[3] - y, t->z = b[4], t->missingSince = 0;
        if (t->system() && t->toplevel != nullptr && resized) {   // Android's new size (createToplevel)
            xdg_toplevel_set_min_size(t->toplevel, logical(t->w), logical(t->h));
            xdg_toplevel_set_max_size(t->toplevel, logical(t->w), logical(t->h));
        }
        if (fresh) {   // no window before the broker told its app: the home task gets none (draft 7.2 §8)
            auto named = told.find(id);
            if (t->system()) {   // a dialog of the system: no broker's word on it, the system's app id
                ALOGI("hwc3-wayland: task %d: a system dialog of no task, first layers at monotonic %" PRId64 " ms", id,
                      now / 1000000);
                createSystemToplevel(t.get());
            } else if (named != told.end()) {
                ALOGI("hwc3-wayland: task %d: first layers at monotonic %" PRId64 " ms, its app told before", id, now / 1000000);
                createToplevel(t.get(), named->second.second, named->second.first);
                told.erase(named);
            } else {
                ALOGI("hwc3-wayland: task %d: first layers at monotonic %" PRId64 " ms, waiting for the broker to tell its app",
                      id, now / 1000000);
            }
        }
        if (id > 0 && b[4] > topZ) topZ = b[4], top = id;
    }
    if (top != 0 && top != topTask) {   // Android brought a task to the front: the desktop decides (activation, §9)
        topTask = top;
        Task* t = tasks[top].get();
        // without a word from the broker how (activateWith), nothing shows that the user wants it: no activation
        if (t->configured && !t->activated && activateId != top && asked.count(top) == 0) refuse(top);
    }
}

// Which of a task's layers the desktop composes (AHL draft 7.3 §8, decision 9.12.2026): each as a wl_subsurface of its task's
// window, so a window shows the layers of its task and nothing else, wherever the tasks lie on the display. A layer stays
// in SurfaceFlinger's client target (the reason, else nullptr) when SurfaceFlinger composes it itself (shadows, blur and
// the like), when a subsurface cannot show it the same on every desktop (core Wayland, wp_viewporter and linux-dmabuf only:
// no plane alpha, no coverage blending, no buffer transform, no colour transform, a place off the desktop's logical
// pixels at a fractional scale, a format the compositor does not take), or when it lies over such a layer of its task
// (the client target is the window's top surface).
const char* State::clientReason(Layer* layer, const std::array<int32_t, 5>& task, const std::vector<common::Rect>& below) const {
    const Composition type = layer->getCompositionType();
    if (type == Composition::CLIENT) return "SurfaceFlinger composes it";
    if (subcompositor == nullptr || shm == nullptr || clear.wl == nullptr) return "the compositor has no subsurfaces or wl_shm";
    const common::Rect f = layer->getDisplayFrame();
    for (const common::Rect& c : below)
        if (f.left < c.right && c.left < f.right && f.top < c.bottom && c.top < f.bottom) return "over a layer in the client target";
    const auto whole = [this](int32_t pixels) { return std::fabs(pixels / scale - std::round(pixels / scale)) < 1e-3; };
    const int32_t w = f.right - f.left, h = f.bottom - f.top;
    if (!whole(f.left - task[0]) || !whole(f.top - task[1]) || (w != task[2] - task[0] && !whole(w)) ||
        (h != task[3] - task[1] && !whole(h)))
        return "off the desktop's logical pixels";
    if (type == Composition::SOLID_COLOR) return nullptr;
    if (type != Composition::DEVICE) return "its composition type";
    if (layer->getPlaneAlpha() < 1.0f) return "a plane alpha";
    if (layer->getBlendMode() == common::BlendMode::COVERAGE) return "coverage blending";
    if (layer->getTransform() != common::Transform::NONE) return "a buffer transform";
    if (const auto& m = layer->getColorTransform()) {
        for (size_t i = 0; i < 16; i++)
            if (std::fabs((*m)[i] - (i % 5 == 0 ? 1.0f : 0.0f)) > 1e-6f) return "a colour transform";
    }
    const buffer_handle_t handle = layer->getBuffer().getBuffer();
    if (handle == nullptr) return "no buffer";
    const auto* ch = reinterpret_cast<const cros_gralloc_handle*>(handle);
    const uint32_t format = layer->getBlendMode() == common::BlendMode::NONE ? opaqueFormat(ch->format) : ch->format;
    if (formats.count({format, ch->format_modifier}) == 0) return "a format the compositor does not take";
    const common::FRect c = layer->getSourceCrop();
    if (c.left < 0 || c.top < 0 || c.right > ch->width || c.bottom > ch->height || c.right - c.left < 1 || c.bottom - c.top < 1)
        return "a source crop outside its buffer";
    return nullptr;
}

bool State::makePixel(Pixel* p) {
    ::android::base::unique_fd fd(memfd_create("ahl-pixel", MFD_CLOEXEC));
    if (!fd.ok() || ftruncate(fd.get(), sizeof(uint32_t)) != 0) return false;
    void* at = mmap(nullptr, sizeof(uint32_t), PROT_READ | PROT_WRITE, MAP_SHARED, fd.get(), 0);
    if (at == MAP_FAILED) return false;
    wl_shm_pool* pool = wl_shm_create_pool(shm, fd.get(), sizeof(uint32_t));
    p->wl = wl_shm_pool_create_buffer(pool, 0, 1, 1, sizeof(uint32_t), WL_SHM_FORMAT_ARGB8888);
    wl_shm_pool_destroy(pool);
    p->at = static_cast<uint32_t*>(at);
    *p->at = 0;
    return true;
}

// the wl_buffer of a gralloc buffer (its dma-buf, by inode: the handle of a buffer differs between imports), made once
State::Buffer* State::import(std::map<ino_t, std::unique_ptr<Buffer>>* cache, const cros_gralloc_handle* ch, bool opaque) {
    struct stat st{};
    if (fstat(ch->fds[0], &st) != 0) return nullptr;
    auto& b = (*cache)[st.st_ino];
    if (b != nullptr) return b.get();
    b = std::make_unique<Buffer>();
    b->st = this;
    b->fd.reset(dup(ch->fds[0]));   // keeps the inode, and gives the buffer's fences
    zwp_linux_buffer_params_v1* params = zwp_linux_dmabuf_v1_create_params(dmabuf);
    for (uint32_t i = 0; i < ch->num_planes; i++)
        zwp_linux_buffer_params_v1_add(params, ch->fds[i], i, ch->offsets[i], ch->strides[i],
                                       static_cast<uint32_t>(ch->format_modifier >> 32),
                                       static_cast<uint32_t>(ch->format_modifier & 0xffffffff));
    b->wl = zwp_linux_buffer_params_v1_create_immed(params, static_cast<int32_t>(ch->width), static_cast<int32_t>(ch->height),
                                                    opaque ? opaqueFormat(ch->format) : ch->format, 0);
    zwp_linux_buffer_params_v1_destroy(params);
    wl_buffer_add_listener(b->wl, &kBuffer, b.get());
    return b.get();
}

void State::dropSurface(Plane* p) {
    if (p->surface == nullptr) return;
    wp_viewport_destroy(p->viewport);
    wl_subsurface_destroy(p->sub);
    wl_surface_destroy(p->surface);
    p->surface = nullptr, p->sub = nullptr, p->viewport = nullptr, p->attached = nullptr;
    p->dirty = true;
}

void State::dropBuffers(Plane* p) {
    for (auto& [inode, b] : p->buffers) wl_buffer_destroy(b->wl);
    p->buffers.clear();
    p->current = p->attached = nullptr;
}

// what SurfaceFlinger gave for a layer the desktop composes, into its plane (mu held); a buffer that another one replaced
// goes to `replaced` (its release fence, presentDisplay)
void State::update(Plane* p, Layer* layer, std::vector<std::pair<int64_t, Buffer*>>* replaced) {
    const int32_t task = windowOf(layer);
    if (p->task != task) {   // a subsurface belongs to one window
        dropSurface(p);
        for (int32_t id : {p->task, task}) {
            auto it = tasks.find(id);
            if (it != tasks.end()) it->second->dirty = true;
        }
        p->task = task;
    }
    const common::Rect f = layer->getDisplayFrame();
    if (f != p->frame || layer->getZOrder() != p->z) p->frame = f, p->z = layer->getZOrder(), p->dirty = true;
    if (layer->getCompositionType() == Composition::SOLID_COLOR) {
        const Color c = layer->getColor();
        const float a = std::clamp(c.a * layer->getPlaneAlpha(), 0.0f, 1.0f);
        const auto part = [a](float v) { return static_cast<uint32_t>(std::lround(std::clamp(v, 0.0f, 1.0f) * a * 255)); };
        const uint32_t argb = (part(1.0f) << 24) | (part(c.r) << 16) | (part(c.g) << 8) | part(c.b);
        if (!p->colour || argb != p->argb) p->dirty = true;
        if (!p->colour) dropBuffers(p);
        p->colour = true, p->argb = argb;
    } else {
        const auto* ch = reinterpret_cast<const cros_gralloc_handle*>(layer->getBuffer().getBuffer());
        const bool opaque = layer->getBlendMode() == common::BlendMode::NONE;
        if (p->colour || opaque != p->opaque) dropBuffers(p);
        p->colour = false, p->opaque = opaque;
        Buffer* b = import(&p->buffers, ch, opaque);
        if (b != nullptr && b != p->current) {
            if (p->current != nullptr) replaced->emplace_back(layer->getId(), p->current);
            p->current = b, p->dirty = true;
        }
        const common::FRect c = layer->getSourceCrop();
        if (c != p->crop) p->crop = c, p->dirty = true;
    }
    if (p->dirty) {
        auto it = tasks.find(task);
        if (it != tasks.end()) it->second->dirty = true;
    }
}

// a task's window as the last frame has it, in one commit of its toplevel (mu held; the window is configured): its planes
// (subsurfaces, synchronised: their state applies with the toplevel's commit), below the toplevel's own surface, which
// shows the task's part of the client target while layers of the task are in it, else nothing (a transparent pixel)
void State::commit(Task* t) {
    if (t->configureSerial != 0 && (t->w != t->sinceW || t->h != t->sinceH)) {   // the configure's answer
        xdg_surface_ack_configure(t->xsurface, t->configureSerial);
        t->configureSerial = 0;
    }
    std::vector<std::pair<int64_t, Plane*>> order;
    for (auto& [id, p] : planes)
        if (p->task == t->id && (p->colour || p->current != nullptr)) order.emplace_back(id, p.get());
    std::stable_sort(order.begin(), order.end(), [](const auto& a, const auto& b) { return a.second->z < b.second->z; });
    for (auto& [id, p] : order) {
        if (p->surface == nullptr) {
            p->surface = wl_compositor_create_surface(compositor);
            p->sub = wl_subcompositor_get_subsurface(subcompositor, p->surface, t->surface);
            p->viewport = wp_viewporter_get_viewport(viewporter, p->surface);
            wl_region* none = wl_compositor_create_region(compositor);   // the pointer is on the toplevel's surface
            wl_surface_set_input_region(p->surface, none);
            wl_region_destroy(none);
            p->dirty = true;
        }
        if (!p->dirty) continue;
        if (p->colour) {
            if (p->pixel.wl == nullptr && !makePixel(&p->pixel)) continue;
            *p->pixel.at = p->argb;
            wl_surface_attach(p->surface, p->pixel.wl, 0, 0);
            wl_surface_damage_buffer(p->surface, 0, 0, 1, 1);
            wp_viewport_set_source(p->viewport, wl_fixed_from_int(-1), wl_fixed_from_int(-1), wl_fixed_from_int(-1), wl_fixed_from_int(-1));
        } else {
            if (p->attached != p->current) {
                wl_surface_attach(p->surface, p->current->wl, 0, 0);
                wl_surface_damage_buffer(p->surface, 0, 0, INT32_MAX, INT32_MAX);
                p->current->busy = true;
                p->attached = p->current;
            }
            wp_viewport_set_source(p->viewport, wl_fixed_from_double(p->crop.left), wl_fixed_from_double(p->crop.top),
                                   wl_fixed_from_double(p->crop.right - p->crop.left), wl_fixed_from_double(p->crop.bottom - p->crop.top));
        }
        wp_viewport_set_destination(p->viewport, logical(p->frame.right - p->frame.left), logical(p->frame.bottom - p->frame.top));
        wl_subsurface_set_position(p->sub, static_cast<int32_t>(std::lround((p->frame.left - t->x) / scale)),
                                   static_cast<int32_t>(std::lround((p->frame.top - t->y) / scale)));
        wl_surface_commit(p->surface);
        p->dirty = false;
    }
    std::vector<int64_t> ids;
    for (auto& [id, p] : order)
        if (p->surface != nullptr) ids.push_back(id);
    if (ids != t->order) {   // top to bottom, each below the one before; the top one below the toplevel's surface
        wl_surface* above = t->surface;
        for (auto it = order.rbegin(); it != order.rend(); ++it) {
            if (it->second->surface == nullptr) continue;
            wl_subsurface_place_below(it->second->sub, above);
            above = it->second->surface;
        }
        t->order = ids;
    }
    Buffer* target = t->client ? last : nullptr;
    if (target != nullptr) {
        wl_surface_attach(t->surface, target->wl, 0, 0);
        wp_viewport_set_source(t->viewport, wl_fixed_from_int(t->x), wl_fixed_from_int(t->y), wl_fixed_from_int(t->w),
                               wl_fixed_from_int(t->h));
        target->busy = true;
    } else {
        wl_surface_attach(t->surface, clear.wl, 0, 0);
        wp_viewport_set_source(t->viewport, wl_fixed_from_int(-1), wl_fixed_from_int(-1), wl_fixed_from_int(-1), wl_fixed_from_int(-1));
    }
    wp_viewport_set_destination(t->viewport, logical(t->w), logical(t->h));
    xdg_surface_set_window_geometry(t->xsurface, 0, 0, logical(t->w), logical(t->h));
    wl_surface_damage_buffer(t->surface, 0, 0, INT32_MAX, INT32_MAX);
    wl_surface_commit(t->surface);
    t->dirty = false;
    if (t->shown) return;
    t->shown = true;
    ALOGI("hwc3-wayland: task %d: first frame %.1f ms after its first layers", t->id,
          static_cast<double>(nowNs() - t->seenAt) / 1e6);
    if (t->system()) return;   // the broker knows no such window
    tell("shown %d", t->id);
    // a new window the compositor did not activate (yet): Android's focus, which its start moved there, goes back to
    // the active window; the compositor's activation of it (configure, "focus") moves it again (§9)
    if (!t->activated) refuse(t->id);
}

void State::loop() {
    int64_t nextConnect = 0;
    for (;;) {
        if (!running) return;
        const int64_t now = nowNs();
        if ((tasksFd < 0 || inputFd < 0) && now >= nextConnect) {   // the broker's desktop tasks and the EventHub source start later
            if (tasksFd < 0 && (tasksFd = connectUnix(tasksPath, SOCK_STREAM)) >= 0) {
                ALOGI("hwc3-wayland: the broker's desktop tasks %s (they tell every task now)", tasksPath.c_str());
                tell("scale %ld", std::lround(scale * 120));   // the desktop's scale, in 1/120 (as wp_fractional_scale_v1)
            }
            if (inputFd < 0 && (inputFd = connectUnix(inputPath, SOCK_SEQPACKET)) >= 0) ALOGI("hwc3-wayland: EventHub source %s", inputPath.c_str());
            nextConnect = now + 500000000;
        }
        {
            std::unique_lock l(mu);
            for (auto it = tasks.begin(); it != tasks.end();) {
                if (it->second->missingSince == 0 || now - it->second->missingSince < kGoneAfterNs) {
                    ++it;
                    continue;
                }
                if (it->second->toplevel != nullptr) {
                    destroyToplevel(it->second.get());
                    if (!it->second->system()) tell("gone %d", it->first);
                } else {
                    ALOGI("hwc3-wayland: task %d: gone before the broker told its app, no window", it->first);
                }
                if (topTask == it->first) topTask = 0;
                asked.erase(it->first);
                it = tasks.erase(it);
            }
            for (auto& [id, t] : tasks) {   // not told in time: no window (no makeshift one), a loud error
                if (t->toplevel != nullptr || t->overdue || t->missingSince != 0 || now - t->seenAt < kToldWithinNs) continue;
                t->overdue = true;
                ALOGE("hwc3-wayland: task %d: the broker's desktop tasks (%s) did not tell its app in %" PRId64
                      " ms: no window until they do", id, tasksFd >= 0 ? "connected" : "not connected",
                      (now - t->seenAt) / 1000000);
            }
        }
        if (activateId != 0 && now >= activateDeadline) {   // Wayland is right: what the compositor did is what holds
            std::unique_lock l(mu);
            auto it = tasks.find(activateId);
            if (it != tasks.end() && it->second->system()) {   // the broker knows no such window
                ALOGI("hwc3-wayland: task %d: %s", activateId, it->second->activated ? "activated" : "activation refused");
            } else if (it != tasks.end()) {
                if (it->second->activated) {
                    tell("focus %d", activateId);
                } else {
                    int32_t active = 0;
                    for (auto& [id, t] : tasks)
                        if (t->activated) active = id;
                    tell("refused %d %d", activateId, active);
                }
            }
            activateId = 0;
        }
        while (wl_display_prepare_read(dpy) != 0) wl_display_dispatch_pending(dpy);
        wl_display_flush(dpy);
        pollfd p[3] = {{wl_display_get_fd(dpy), POLLIN, 0}, {wake[0], POLLIN, 0}, {tasksFd, POLLIN, 0}};
        const int32_t r = poll(p, static_cast<nfds_t>(tasksFd >= 0 ? 3 : 2), 100);
        if (r > 0 && (p[0].revents & POLLIN)) {
            wl_display_read_events(dpy);
        } else {
            wl_display_cancel_read(dpy);
        }
        if (wl_display_dispatch_pending(dpy) < 0) {
            ALOGE("hwc3-wayland: the compositor's connection broke");
            return;
        }
        if (r > 0 && (p[1].revents & POLLIN)) {
            char c[16];
            (void)read(wake[0], c, sizeof(c));
        }
        if (r > 0 && tasksFd >= 0 && (p[2].revents & (POLLIN | POLLHUP))) {
            char buf[1024];
            const ssize_t n = read(tasksFd, buf, sizeof(buf));
            if (n <= 0) {
                close(tasksFd);
                tasksFd = -1;
                continue;
            }
            lines.append(buf, static_cast<size_t>(n));
            for (size_t e; (e = lines.find('\n')) != std::string::npos; lines.erase(0, e + 1)) taskLine(lines.substr(0, e));
            wl_display_flush(dpy);
        }
    }
}

WaylandFrameComposer::WaylandFrameComposer() : mState(std::make_unique<State>()) {}

WaylandFrameComposer::~WaylandFrameComposer() {
    State& s = *mState;
    s.running = false;
    if (s.wake[1] >= 0) (void)write(s.wake[1], "x", 1);
    if (s.thread.joinable()) s.thread.join();
    if (s.dpy) wl_display_disconnect(s.dpy);
}

HWC3::Error WaylandFrameComposer::init() {
    State& s = *mState;
    // WAYLAND_DISPLAY: the desktop's socket (an absolute path in AHL's sandbox). Without a desktop the display works as one
    // that is not connected: SurfaceFlinger composes, nothing is shown (as the no-op frame composer)
    s.dpy = wl_display_connect(nullptr);
    if (s.dpy == nullptr) {
        ALOGW("hwc3-wayland: no Wayland connection (WAYLAND_DISPLAY %s): no windows", getenv("WAYLAND_DISPLAY") ?: "unset");
        return HWC3::Error::None;
    }
    wl_registry_add_listener(wl_display_get_registry(s.dpy), &kRegistry, &s);
    wl_display_roundtrip(s.dpy);
    wl_display_roundtrip(s.dpy);
    if (!s.compositor || !s.wm || !s.viewporter || !s.dmabuf) {
        ALOGE("hwc3-wayland: the compositor lacks wl_compositor, xdg_wm_base, wp_viewporter or linux-dmabuf: no windows");
        wl_display_disconnect(s.dpy);
        s.dpy = nullptr;
        return HWC3::Error::None;
    }
    if (s.shm != nullptr && !s.makePixel(&s.clear)) ALOGE("hwc3-wayland: no wl_shm pixel: every layer stays in the client target");
    if (s.xdgOutputs != nullptr) {   // the outputs' logical sizes
        for (auto& o : s.outputs) zxdg_output_v1_add_listener(zxdg_output_manager_v1_get_xdg_output(s.xdgOutputs, o->wl), &kXdgOutput, o.get());
        wl_display_roundtrip(s.dpy);
    }
    const State::Output* first = s.outputs.empty() ? nullptr : s.outputs.front().get();
    if (first != nullptr && first->width > 0 && first->height > 0) {   // the display has the output's pixels
        s.displayWidth = first->width, s.displayHeight = first->height;
        s.scale = first->logicalWidth > 0 ? static_cast<double>(first->width) / first->logicalWidth : first->scale;
    }
    gOutputWidth = s.displayWidth, gOutputHeight = s.displayHeight;
    gOutputPeriod = first != nullptr ? periodOfMhz(first->mhz) : 0;
    s.touchWidth = ::android::base::GetIntProperty<int32_t>("ro.input.event_hub_width", kNoOpWidth);
    s.touchHeight = ::android::base::GetIntProperty<int32_t>("ro.input.event_hub_height", kNoOpHeight);
    ALOGI("hwc3-wayland: connected; decoration %s, activation %s, seat %s, presentation %s (clock %u); outputs %zu, the"
          " first %dx%d scale %d %d mHz: display %dx%d, logical %dx%d, scale %.3f",
          s.decorations ? "yes" : "no", s.activation ? "yes" : "no", s.seat ? "yes" : "no", s.presentation ? "yes" : "no",
          s.presentationClock, s.outputs.size(), first ? first->width : 0, first ? first->height : 0,
          first ? first->scale : 1, first ? first->mhz : 0, s.displayWidth, s.displayHeight, first ? first->logicalWidth : 0,
          first ? first->logicalHeight : 0, s.scale);
    s.tasksPath = ::android::base::GetProperty("ro.vendor.hwcomposer.wayland.tasks", "/dev/socket/desktop/tasks");
    s.inputPath = ::android::base::GetProperty("ro.input.event_hub_socket", "/dev/socket/desktop/input");
    if (pipe2(s.wake, O_CLOEXEC | O_NONBLOCK) != 0) return HWC3::Error::NoResources;
    s.thread = std::thread([&s] { s.loop(); });
    return HWC3::Error::None;
}

HWC3::Error findWaylandDisplays(std::vector<DisplayMultiConfigs>* outDisplays) {
    const int32_t w = gOutputWidth > 0 ? gOutputWidth.load() : kNoOpWidth, h = gOutputHeight > 0 ? gOutputHeight.load() : kNoOpHeight;
    // the vsync period of the output's mode; without a desktop (or a rate of its output) the no-op display's
    const int64_t period = gOutputPeriod > 0 ? gOutputPeriod.load() : HertzToPeriodNanos(kNoOpHz);
    outDisplays->push_back(DisplayMultiConfigs{
        .displayId = 0,
        .activeConfigId = 0,
        .configs = {DisplayConfig(0, w, h, kNoOpDpi, kNoOpDpi, static_cast<int32_t>(period))},
    });
    ALOGI("hwc3-wayland: display %dx%d, vsync period %" PRId64 " ns (%s)", w, h, period,
          gOutputPeriod > 0 ? "the output's mode" : "no rate of an output: the no-op display's");
    return HWC3::Error::None;
}

HWC3::Error WaylandFrameComposer::registerOnHotplugCallback(const HotplugCallback&) { return HWC3::Error::None; }
HWC3::Error WaylandFrameComposer::unregisterOnHotplugCallback() { return HWC3::Error::None; }
HWC3::Error WaylandFrameComposer::onDisplayCreate(Display* display) {
    ALOGI("hwc3-wayland: display %" PRId64, display->getId());
    int32_t period = 0;
    (void)display->getDisplayVsyncPeriod(&period);
    std::scoped_lock l(mState->mu);
    mState->display = display;
    mState->displayPeriod = period;
    return HWC3::Error::None;
}
HWC3::Error WaylandFrameComposer::onDisplayDestroy(Display* display) {
    std::scoped_lock l(mState->mu);
    if (mState->display == display) mState->display = nullptr;
    return HWC3::Error::None;
}
HWC3::Error WaylandFrameComposer::onDisplayClientTargetSet(Display*) { return HWC3::Error::None; }
HWC3::Error WaylandFrameComposer::onActiveConfigChange(Display* display) {
    int32_t period = 0;
    (void)display->getDisplayVsyncPeriod(&period);
    std::scoped_lock l(mState->mu);
    if (mState->display == display) mState->displayPeriod = period;
    return HWC3::Error::None;
}

// The desktop composes: a task's layers stay DEVICE (or SOLID_COLOR) and become subsurfaces of the task's window; those
// that cannot (clientReason) go to SurfaceFlinger's client target. A system dialog of no task is a window of its own the
// same way (windowOf). Other layers of no task and those of the home task belong to the display, not to a window: they
// are left as SurfaceFlinger asked for them and shown in no window.
HWC3::Error WaylandFrameComposer::validateDisplay(Display* display, DisplayChanges* outChanges) {
    State& s = *mState;
    std::scoped_lock l(s.mu);
    s.deviceLayers.clear();
    s.clientTasks.clear();
    const auto bounds = s.bounds(display);
    std::map<int32_t, std::vector<common::Rect>> client;   // the frames of a task's layers in the client target so far
    std::map<int64_t, const char*> why;
    for (Layer* layer : display->getOrderedLayers()) {
        const int32_t id = windowOf(layer);
        const auto task = bounds.find(id);
        if (task == bounds.end()) continue;
        const char* reason = s.clientReason(layer, task->second, client[id]);
        const auto before = s.why.find(layer->getId());
        if (before == s.why.end() || before->second != reason)
            ALOGI("hwc3-wayland: layer %" PRId64 " of task %d: %s%s", layer->getId(), id,
                  reason ? "in the client target: " : "a subsurface of its window", reason ? reason : "");
        why[layer->getId()] = reason;
        if (reason == nullptr) {
            s.deviceLayers.insert(layer->getId());
            continue;
        }
        client[id].push_back(layer->getDisplayFrame());
        s.clientTasks.insert(id);
        if (layer->getCompositionType() != Composition::CLIENT)
            outChanges->addLayerCompositionChange(display->getId(), layer->getId(), Composition::CLIENT);
    }
    s.why = std::move(why);
    return HWC3::Error::None;
}

HWC3::Error WaylandFrameComposer::presentDisplay(
    Display* display, ::android::base::unique_fd* outDisplayFence,
    std::unordered_map<int64_t, ::android::base::unique_fd>* outLayerFences) {
    State& s = *mState;
    if (s.dpy == nullptr) return HWC3::Error::None;
    // the compositor gets buffers finished (no explicit sync protocol here): the layers' and the client target's
    for (Layer* layer : display->getOrderedLayers()) {
        if (layer->getCompositionType() != Composition::DEVICE) continue;
        ::android::base::unique_fd acquire = layer->getBuffer().getFence();
        if (acquire.ok()) (void)sync_wait(acquire.get(), 1000);
    }
    std::unique_lock l(s.mu);
    s.frames++;
    State::Buffer* target = nullptr;   // the client target, if a task has layers in it
    buffer_handle_t handle = display->getClientTarget().getBuffer();
    if (!s.clientTasks.empty() && handle != nullptr) {
        ::android::base::unique_fd acquire = display->getClientTarget().getFence();
        if (acquire.ok()) {
            s.acquireFences++;
            l.unlock();
            const bool signaled = sync_wait(acquire.get(), 1000) == 0;
            l.lock();
            if (signaled) s.acquireSignaled++;
        }
        const auto* ch = reinterpret_cast<const cros_gralloc_handle*>(handle);
        const size_t known = s.buffers.size();
        target = s.import(&s.buffers, ch, false);   // one wl_buffer per client target buffer: the same for every task's surface
        if (target == nullptr) return HWC3::Error::BadParameter;
        if (s.buffers.size() != known)
            ALOGI("hwc3-wayland: client target buffer %ux%u fourcc %.4s modifier %" PRIx64 " stride %u", ch->width,
                  ch->height, reinterpret_cast<const char*>(&ch->format), ch->format_modifier, ch->strides[0]);
        s.clientFrames++;
    }
    s.layout(display, nowNs());
    std::vector<std::pair<int64_t, State::Buffer*>> replaced;   // layers' previous buffers
    for (Layer* layer : display->getOrderedLayers()) {
        if (s.deviceLayers.count(layer->getId()) == 0) continue;
        auto& p = s.planes[layer->getId()];
        if (p == nullptr) p = std::make_unique<State::Plane>();
        p->seen = s.frames;
        s.update(p.get(), layer, &replaced);
    }
    for (auto it = s.planes.begin(); it != s.planes.end();) {   // layers that are gone, or in the client target now
        State::Plane* p = it->second.get();
        if (p->seen == s.frames) {
            ++it;
            continue;
        }
        auto t = s.tasks.find(p->task);
        if (t != s.tasks.end()) t->second->dirty = true, t->second->order.clear();
        s.dropSurface(p);
        s.dropBuffers(p);
        if (p->pixel.wl != nullptr) {
            wl_buffer_destroy(p->pixel.wl);
            munmap(p->pixel.at, sizeof(uint32_t));
        }
        replaced.erase(std::remove_if(replaced.begin(), replaced.end(), [&](const auto& r) { return r.first == it->first; }),
                       replaced.end());
        it = s.planes.erase(it);
    }
    State::Buffer* prev = s.last;
    s.last = target;
    uint32_t shown = 0;
    for (auto& [id, t] : s.tasks) {
        const bool client = s.clientTasks.count(id) != 0;
        if (client != t->client || client) t->dirty = true;   // the client target is new with every frame that has one
        t->client = client;
    }
    // the window whose frame tells the display's vsyncs: the one with the keyboard, else the first one shown, when this
    // frame has something for it
    State::Task* paced = nullptr;
    for (auto& [id, t] : s.tasks)
        if (t->configured && t->dirty && (paced == nullptr || id == s.keyboardTask)) paced = t.get();
    if (paced != nullptr && s.presentation != nullptr && s.feedback == nullptr) {
        s.feedback = wp_presentation_feedback(s.presentation, paced->surface);
        wp_presentation_feedback_add_listener(s.feedback, &kFeedback, &s);
    }
    for (auto& [id, t] : s.tasks) {
        if (!t->configured || !t->dirty) continue;
        s.commit(t.get());
        shown++;
    }
    wl_display_flush(s.dpy);
    // the fences: a buffer that this frame replaced is given back (wl_buffer.release) and the compositor's reads of it are
    // done (the dma-buf's implicit fences as a sync_file): a layer's previous buffer as the layer's release fence, the
    // previous client target as the present fence; SurfaceFlinger releases the buffers with them
    if (prev != nullptr && prev != target) replaced.emplace_back(-1, prev);
    if (!replaced.empty()) {
        const auto idle = [&replaced] {
            return std::none_of(replaced.begin(), replaced.end(), [](const auto& r) { return r.second->busy; });
        };
        if (s.released.wait_for(l, std::chrono::milliseconds(50), idle)) s.releasedInTime++;
        for (auto& [layer, b] : replaced) {
            dma_buf_export_sync_file e{.flags = DMA_BUF_SYNC_WRITE, .fd = -1};
            if (ioctl(b->fd.get(), DMA_BUF_IOCTL_EXPORT_SYNC_FILE, &e) != 0 || e.fd < 0) continue;
            if (layer < 0) outDisplayFence->reset(e.fd); else (*outLayerFences)[layer].reset(e.fd);
            s.presentFences++;
        }
    }
    for (auto& [id, p] : s.planes) {   // a layer's queue changed its buffers (a new size): the ones no longer used go
        if (p->buffers.size() <= 8) continue;
        for (auto it = p->buffers.begin(); it != p->buffers.end();) {
            State::Buffer* b = it->second.get();
            if (b == p->current || b == p->attached || b->busy) {
                ++it;
                continue;
            }
            wl_buffer_destroy(b->wl);
            it = p->buffers.erase(it);
        }
    }
    if (s.frames % 300 == 1)
        ALOGI("hwc3-wayland: frames %" PRIu64 " (%" PRIu64 " with layers of a task in the client target), planes %zu, acquire"
              " fences %" PRIu64 " (signaled %" PRIu64 "), release fences %" PRIu64 ", previous buffers released in time %"
              PRIu64 ", tasks %zu, committed %u",
              s.frames, s.clientFrames, s.planes.size(), s.acquireFences, s.acquireSignaled, s.presentFences,
              s.releasedInTime, s.tasks.size(), shown);
    return HWC3::Error::None;
}

}  // namespace aidl::android::hardware::graphics::composer3::impl
