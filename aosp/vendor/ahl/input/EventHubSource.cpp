// The reader's events from AHL's Wayland bridge instead of /dev/input (AHL draft §9): InputReader with all its mappers and the
// InputDispatcher stay AOSP's; this is the EventHubInterface below them (InputManager.cpp loads it by ro.input.event_hub_library,
// patch frameworks-native-0013). The bridge is the desktop's only Wayland client: it connects to a seqpacket socket
// (ro.input.event_hub_socket) and sends the seat's input as evdev events of two devices, a touch screen and a keyboard
// (wl_keyboard key codes are evdev codes). The desktop's pointer is a mouse tool on the touch screen (BTN_TOOL_MOUSE, as an
// absolute mouse or a tablet's puck): it hovers where the pointer is, its buttons are the mouse's (BTN_LEFT ...) and press
// there, its wheel (REL_WHEEL_HI_RES, REL_HWHEEL_HI_RES) scrolls there (patch frameworks-native-0029, §9). Like AOSP's EventHub it also reports the
// virtual keyboard (VIRTUAL_KEYBOARD_ID, Virtual.kcm) that KeyCharacterMap.load(VIRTUAL_KEYBOARD) and key injection use.
// Nothing here needs /dev/input, epoll wake ups or CAP_BLOCK_SUSPEND: AOSP's EventHub is never made.
#include <EventHub.h>
#include <android-base/logging.h>
#include <android-base/properties.h>
#include <android-base/unique_fd.h>
#include <input/InputDevice.h>
#include <input/KeyCharacterMap.h>
#include <input/KeyLayoutMap.h>
#include <input/Keyboard.h>
#include <linux/input.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>
#include <utils/Timers.h>

#include <mutex>

namespace android {
namespace {

// one event of the bridge (vendor/ahl/composer3, the same layout)
struct WireEvent {
    int64_t when;   // CLOCK_MONOTONIC ns
    int32_t device;
    int32_t type, code, value;
};

constexpr int32_t kTouch = 1, kKeyboard = 2, kVirtual = ReservedInputDeviceId::VIRTUAL_KEYBOARD_ID;

class EventHubSource : public EventHubInterface {
public:
    EventHubSource() {
        mWidth = base::GetIntProperty<int32_t>("ro.input.event_hub_width", 720);
        mHeight = base::GetIntProperty<int32_t>("ro.input.event_hub_height", 1280);
        const std::string path = base::GetProperty("ro.input.event_hub_socket", "/dev/socket/desktop/input");
        mWake.reset(eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC));
        mListen.reset(socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0));
        sockaddr_un a{.sun_family = AF_UNIX};
        strncpy(a.sun_path, path.c_str(), sizeof(a.sun_path) - 1);
        unlink(path.c_str());
        if (bind(mListen.get(), reinterpret_cast<sockaddr*>(&a), sizeof(a)) != 0 || listen(mListen.get(), 1) != 0)
            PLOG(FATAL) << "event hub source: " << path;
        mKeyboardId.name = "AHL Wayland keyboard";
        mKeyboardId.descriptor = "ahl-wayland-keyboard";
        mTouchId.name = "AHL Wayland pointer";
        mTouchId.descriptor = "ahl-wayland-pointer";
        if (mKeyMap.load(mKeyboardId, nullptr) != OK) LOG(ERROR) << "event hub source: no key map (Generic.kl/kcm)";
        // as EventHub::createVirtualKeyboardLocked
        mVirtualId.name = "Virtual";
        mVirtualId.uniqueId = "<virtual>";
        mVirtualId.descriptor = "ahl-virtual-keyboard";
        if (mVirtualMap.load(mVirtualId, nullptr) != OK) LOG(ERROR) << "event hub source: no key map (Virtual.kcm)";
        mTouchConfig.addProperty("touch.deviceType", "touchScreen");
        LOG(INFO) << "event hub source: " << path << ", touch screen " << mWidth << "x" << mHeight << " and a keyboard";
    }

    void setTracer(std::shared_ptr<InputReaderTracer>) override {}

    ftl::Flags<InputDeviceClass> getDeviceClasses(RawDeviceId id) const override {
        if (id == kTouch) return InputDeviceClass::TOUCH;
        if (id == kKeyboard) return ftl::Flags<InputDeviceClass>(InputDeviceClass::KEYBOARD) | InputDeviceClass::ALPHAKEY;
        if (id == kVirtual)
            return ftl::Flags<InputDeviceClass>(InputDeviceClass::KEYBOARD) | InputDeviceClass::ALPHAKEY | InputDeviceClass::DPAD |
                    InputDeviceClass::VIRTUAL;
        return {};
    }
    InputDeviceIdentifier getDeviceIdentifier(RawDeviceId id) const override {
        return id == kTouch ? mTouchId : id == kKeyboard ? mKeyboardId : id == kVirtual ? mVirtualId : InputDeviceIdentifier();
    }
    int32_t getDeviceControllerNumber(RawDeviceId) const override { return 0; }
    std::optional<PropertyMap> getConfiguration(RawDeviceId id) const override {
        if (id == kTouch) return mTouchConfig;
        return std::nullopt;
    }
    std::optional<RawAbsoluteAxisInfo> getAbsoluteAxisInfo(RawDeviceId id, int axis) const override {
        if (id != kTouch) return std::nullopt;
        if (axis == ABS_X) return RawAbsoluteAxisInfo{.minValue = 0, .maxValue = mWidth - 1};
        if (axis == ABS_Y) return RawAbsoluteAxisInfo{.minValue = 0, .maxValue = mHeight - 1};
        return std::nullopt;
    }
    bool hasRelativeAxis(RawDeviceId id, int axis) const override {   // the pointer's wheel (CursorScrollAccumulator)
        return id == kTouch && (axis == REL_WHEEL || axis == REL_HWHEEL || axis == REL_WHEEL_HI_RES || axis == REL_HWHEEL_HI_RES);
    }
    bool hasInputProperty(RawDeviceId id, int property) const override { return id == kTouch && property == INPUT_PROP_DIRECT; }
    bool hasMscEvent(RawDeviceId, int) const override { return false; }
    void setKeyRemapping(RawDeviceId, const std::map<int32_t, int32_t>&) const override {}
    status_t mapKey(RawDeviceId id, int32_t scanCode, int32_t usageCode, int32_t metaState, int32_t* outKeycode,
                    int32_t* outMetaState, uint32_t* outFlags) const override {
        // as EventHub::mapKey: the key layout, then the character map's key behavior
        const KeyMap* map = keyMap(id);
        if (map == nullptr || !map->haveKeyLayout()) return NAME_NOT_FOUND;
        if (map->keyLayoutMap->mapKey(scanCode, usageCode, outKeycode, outFlags) != OK) return NAME_NOT_FOUND;
        *outMetaState = metaState;
        if (map->keyCharacterMap) std::tie(*outKeycode, *outMetaState) = map->keyCharacterMap->applyKeyBehavior(*outKeycode, metaState);
        return OK;
    }
    status_t mapAxis(RawDeviceId, int32_t, AxisInfo*) const override { return NAME_NOT_FOUND; }
    void setExcludedDevices(const std::vector<std::string>&) override {}

    std::vector<RawEvent> getEvents(int timeoutMillis) override {
        std::vector<RawEvent> events;
        const nsecs_t now = systemTime(SYSTEM_TIME_MONOTONIC);
        if (!mAdded) {   // the devices exist from the start; the bridge may connect later
            mAdded = true;
            events.push_back({.when = now, .deviceId = kTouch, .type = DEVICE_ADDED});
            events.push_back({.when = now, .deviceId = kKeyboard, .type = DEVICE_ADDED});
            events.push_back({.when = now, .deviceId = kVirtual, .type = DEVICE_ADDED});
            return events;
        }
        pollfd p[3] = {{mWake.get(), POLLIN, 0}, {mListen.get(), POLLIN, 0}, {mClient.get(), POLLIN, 0}};
        if (poll(p, mClient.ok() ? 3 : 2, timeoutMillis) <= 0) return events;
        if (p[0].revents) { uint64_t v; (void)read(mWake.get(), &v, sizeof(v)); }
        if (p[1].revents & POLLIN) {
            mClient.reset(accept4(mListen.get(), nullptr, nullptr, SOCK_CLOEXEC | SOCK_NONBLOCK));
            LOG(INFO) << "event hub source: the bridge connected";
        }
        if (!mClient.ok() || !(p[2].revents & (POLLIN | POLLHUP))) return events;
        WireEvent w[64];
        const ssize_t n = recv(mClient.get(), w, sizeof(w), 0);
        if (n <= 0) {
            LOG(INFO) << "event hub source: the bridge went";
            mClient.reset();
            return events;
        }
        const nsecs_t read = systemTime(SYSTEM_TIME_MONOTONIC);
        for (size_t i = 0; i < static_cast<size_t>(n) / sizeof(WireEvent); i++) {
            if (w[i].device != kTouch && w[i].device != kKeyboard) continue;
            if (w[i].type == EV_KEY && w[i].device == kKeyboard) {
                std::scoped_lock l(mLock);
                if (w[i].value) mDown.insert(w[i].code); else mDown.erase(w[i].code);
            }
            events.push_back({.when = w[i].when, .readTime = read, .deviceId = w[i].device, .type = w[i].type,
                              .code = w[i].code, .value = w[i].value});
        }
        return events;
    }
    std::vector<TouchVideoFrame> getVideoFrames(RawDeviceId) override { return {}; }
    base::Result<std::pair<InputDeviceSensorType, int32_t>> mapSensor(RawDeviceId, int32_t) const override {
        return base::ResultError("no sensors", NAME_NOT_FOUND);
    }
    std::vector<int32_t> getRawBatteryIds(RawDeviceId) const override { return {}; }
    std::optional<RawBatteryInfo> getRawBatteryInfo(RawDeviceId, int32_t) const override { return std::nullopt; }
    std::vector<int32_t> getRawLightIds(RawDeviceId) const override { return {}; }
    std::optional<RawLightInfo> getRawLightInfo(RawDeviceId, int32_t) const override { return std::nullopt; }
    std::optional<int32_t> getLightBrightness(RawDeviceId, int32_t) const override { return std::nullopt; }
    void setLightBrightness(RawDeviceId, int32_t, int32_t) override {}
    std::optional<std::unordered_map<LightColor, int32_t>> getLightIntensities(RawDeviceId, int32_t) const override {
        return std::nullopt;
    }
    void setLightIntensities(RawDeviceId, int32_t, std::unordered_map<LightColor, int32_t>) override {}
    std::optional<RawLayoutInfo> getRawLayoutInfo(RawDeviceId) const override { return std::nullopt; }
    int32_t getScanCodeState(RawDeviceId id, int32_t scanCode) const override {
        std::scoped_lock l(mLock);
        return id == kKeyboard && mDown.count(scanCode) ? AKEY_STATE_DOWN : AKEY_STATE_UP;
    }
    int32_t getKeyCodeState(RawDeviceId id, int32_t keyCode) const override {
        if (id != kKeyboard || !mKeyMap.haveKeyLayout()) return AKEY_STATE_UNKNOWN;
        std::scoped_lock l(mLock);
        for (int32_t s : mKeyMap.keyLayoutMap->findScanCodesForKey(keyCode))
            if (mDown.count(s)) return AKEY_STATE_DOWN;
        return AKEY_STATE_UP;
    }
    int32_t getSwitchState(RawDeviceId, int32_t) const override { return AKEY_STATE_UNKNOWN; }
    std::optional<int32_t> getAbsoluteAxisValue(RawDeviceId, int32_t) const override { return std::nullopt; }
    base::Result<std::vector<int32_t>> getMtSlotValues(RawDeviceId, int32_t, size_t) const override {
        return base::ResultError("no multi-touch", NAME_NOT_FOUND);
    }
    int32_t getKeyCodeForKeyLocation(RawDeviceId, int32_t locationKeyCode) const override { return locationKeyCode; }
    bool markSupportedKeyCodes(RawDeviceId id, const std::vector<int32_t>& keyCodes, uint8_t* outFlags) const override {
        const KeyMap* map = keyMap(id);
        if (map == nullptr || !map->haveKeyLayout()) return false;
        for (size_t i = 0; i < keyCodes.size(); i++)
            if (!map->keyLayoutMap->findScanCodesForKey(keyCodes[i]).empty()) outFlags[i] = 1;
        return true;
    }
    bool hasScanCode(RawDeviceId id, int32_t scanCode) const override {
        // the touch screen's: BTN_TOUCH (SingleTouchInputMapper), the mouse tool and the mouse's buttons (TouchButtonAccumulator,
        // CursorButtonAccumulator)
        if (id == kTouch) return scanCode == BTN_TOUCH || scanCode == BTN_TOOL_MOUSE || (scanCode >= BTN_MOUSE && scanCode <= BTN_TASK);
        return id == kKeyboard && scanCode > 0 && scanCode < BTN_MISC;
    }
    bool hasKeyCode(RawDeviceId id, int32_t keyCode) const override {
        const KeyMap* map = keyMap(id);
        return map != nullptr && map->haveKeyLayout() && !map->keyLayoutMap->findScanCodesForKey(keyCode).empty();
    }
    bool hasLed(RawDeviceId, int32_t) const override { return false; }
    void setLedState(RawDeviceId, int32_t, bool) override {}
    void getVirtualKeyDefinitions(RawDeviceId, std::vector<VirtualKeyDefinition>&) const override {}
    const std::shared_ptr<KeyCharacterMap> getKeyCharacterMap(RawDeviceId id) const override {
        const KeyMap* map = keyMap(id);
        return map != nullptr ? map->keyCharacterMap : nullptr;
    }
    bool setKeyboardLayoutOverlay(RawDeviceId, std::shared_ptr<KeyCharacterMap>) override { return false; }
    void vibrate(RawDeviceId, const VibrationElement&) override {}
    void cancelVibrate(RawDeviceId) override {}
    std::vector<int32_t> getVibratorIds(RawDeviceId) const override { return {}; }
    std::optional<int32_t> getBatteryCapacity(RawDeviceId, int32_t) const override { return std::nullopt; }
    std::optional<int32_t> getBatteryStatus(RawDeviceId, int32_t) const override { return std::nullopt; }
    void requestReopenDevices() override {}
    void wake() override { uint64_t one = 1; (void)write(mWake.get(), &one, sizeof(one)); }
    void dump(std::string& dump) const override {
        dump += "Event Hub State (AHL Wayland bridge):\n";
        dump += mClient.ok() ? "  bridge connected\n" : "  bridge not connected\n";
    }
    void monitor() const override {}
    bool isDeviceEnabled(RawDeviceId id) const override { return id == kTouch || id == kKeyboard || id == kVirtual; }
    status_t enableDevice(RawDeviceId) override { return OK; }
    status_t disableDevice(RawDeviceId) override { return OK; }
    std::filesystem::path getSysfsRootPath(RawDeviceId) const override { return {}; }
    void sysfsNodeChanged(const std::string&) override {}
    bool setKernelWakeEnabled(RawDeviceId, bool) override { return false; }

private:
    const KeyMap* keyMap(RawDeviceId id) const {
        return id == kKeyboard ? &mKeyMap : id == kVirtual ? &mVirtualMap : nullptr;
    }

    int32_t mWidth, mHeight;
    base::unique_fd mWake, mListen, mClient;
    InputDeviceIdentifier mKeyboardId, mTouchId, mVirtualId;
    KeyMap mKeyMap, mVirtualMap;
    PropertyMap mTouchConfig;
    bool mAdded = false;
    mutable std::mutex mLock;
    std::set<int32_t> mDown;   // scan codes of keys held
};

} // namespace
} // namespace android

extern "C" __attribute__((visibility("default"))) android::EventHubInterface* createEventHub() {
    return new android::EventHubSource();
}
