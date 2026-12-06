// ahl.Input (broker): the native half of InputManagerService. AOSP's EventHub + InputReader read /dev/input (the broker
// is the only process with device access, as system_server); this file is the reader's policy and its listener, the
// roles NativeInputManager (com_android_server_input_InputManagerService.cpp) and InputDispatcher::notify* play on a
// device. InputDevice objects are made as android_view_InputDevice_create does; events go to ahl.Input, which hands
// them to the focused app (InputDispatcher's job).
#include <EventHub.h>
#include <InputReader.h>
#include <InputListener.h>
#include <android-base/logging.h>
#include <binder/Parcel.h>
#include <input/KeyCharacterMap.h>
#include <jni.h>

#include <mutex>
#include <set>

using namespace android;

namespace {
JavaVM* gVm;
jclass gInput, gInputDevice;
jmethodID gDevices, gKey, gMotion, gKcm, gSensor, gCtor, gAddRange;
std::unique_ptr<InputReader> gReader;

JNIEnv* env() {
    JNIEnv* e = nullptr;
    gVm->GetEnv(reinterpret_cast<void**>(&e), JNI_VERSION_1_6);   // reader thread: attached by InputThread (env passed)
    return e;
}

void check(JNIEnv* e) {
    if (e->ExceptionCheck()) { LOG(ERROR) << "ahl.Input callback threw"; e->ExceptionDescribe(); e->ExceptionClear(); }
}

// android_view_InputDevice_create; the KeyCharacterMap as its parcel form (KeyCharacterMap.CREATOR, nativeReadFromParcel)
jobject inputDevice(JNIEnv* e, const InputDeviceInfo& d) {
    Parcel p;
    p.writeInt32(d.getId());
    p.writeBool(d.getKeyCharacterMap() != nullptr);
    if (d.getKeyCharacterMap() != nullptr) d.getKeyCharacterMap()->writeToParcel(&p);
    jbyteArray b = e->NewByteArray(p.dataSize());
    e->SetByteArrayRegion(b, 0, p.dataSize(), reinterpret_cast<const jbyte*>(p.data()));
    jobject kcm = e->CallStaticObjectMethod(gInput, gKcm, b);
    e->DeleteLocalRef(b);
    if (kcm == nullptr) return nullptr;
    const InputDeviceIdentifier& id = d.getIdentifier();
    const auto layout = d.getKeyboardLayoutInfo();
    const auto usi = d.getUsiVersion().value_or(InputDeviceUsiVersion{-1, -1});
    jstring name = e->NewStringUTF(d.getDisplayName().c_str()), desc = e->NewStringUTF(id.descriptor.c_str());
    jstring lang = layout ? e->NewStringUTF(layout->languageTag.c_str()) : nullptr;
    jstring type = layout ? e->NewStringUTF(layout->layoutType.c_str()) : nullptr;
    jobject o = e->NewObject(gInputDevice, gCtor, d.getId(), d.getGeneration(), d.getControllerNumber(), name,
                             static_cast<jint>(id.vendor), static_cast<jint>(id.product), static_cast<jint>(id.bus), desc,
                             d.isExternal(), d.isVirtualDevice(), static_cast<jint>(d.getSources()), d.getKeyboardType(),
                             kcm, lang, type, d.hasVibrator(), d.hasMic(), d.hasSensor(), d.hasBattery(),
                             usi.majorVersion, usi.minorVersion, d.getAssociatedDisplayId().val(), d.isEnabled());
    for (const auto& r : d.getMotionRanges())
        e->CallVoidMethod(o, gAddRange, r.axis, static_cast<jint>(r.source), r.min, r.max, r.flat, r.fuzz, r.resolution);
    return o;
}

// The desktop's own keyboards and pointers (keyboard without gamepad buttons, mouse, touchpad, touch screen, stylus):
// the compositor has them and gives their input to the app's window with the desktop's layout (wl_keyboard keymap).
// When the user may read every /dev/input node (group input), the reader would pass each key a second time, with
// Generic.kcm. Game controllers, joysticks, vibrators and switches stay with the reader.
bool desktopDevice(const InputDeviceInfo& d) {
    const uint32_t s = d.getSources();
    if (s & (AINPUT_SOURCE_CLASS_POINTER | AINPUT_SOURCE_CLASS_NAVIGATION | AINPUT_SOURCE_CLASS_POSITION)) return true;
    return (s & AINPUT_SOURCE_KEYBOARD) == AINPUT_SOURCE_KEYBOARD && (s & AINPUT_SOURCE_GAMEPAD) != AINPUT_SOURCE_GAMEPAD;
}

class Bridge : public InputReaderPolicyInterface, public InputListenerInterface {
    std::mutex mLock;
    std::set<DeviceId> mDesktop;   // InputReaderConfiguration::disabledDevices (InputManagerService.disableInputDevice)
    bool desktop(DeviceId id) { std::scoped_lock l(mLock); return mDesktop.count(id) != 0; }

public:
    // ---- InputReaderPolicyInterface (NativeInputManager): defaults of InputReaderConfiguration, no displays here;
    // the desktop's keyboards and pointers disabled (EventHub closes them) and not listed
    void getReaderConfiguration(InputReaderConfiguration* c) override { std::scoped_lock l(mLock); c->disabledDevices = mDesktop; }
    void notifyInputDevicesChanged(const std::vector<InputDeviceInfo>& devices) override {
        std::set<DeviceId> skip;
        for (const auto& d : devices) if (desktopDevice(d)) skip.insert(d.getId());
        bool changed;
        {
            std::scoped_lock l(mLock);
            for (const auto& d : devices)
                if (skip.count(d.getId()) && !mDesktop.count(d.getId()))
                    LOG(INFO) << "desktop's device, not read: id=" << d.getId() << " " << d.getDisplayName();
            changed = skip != mDesktop;
            mDesktop = skip;
        }
        if (changed && gReader) gReader->requestRefreshConfiguration(InputReaderConfiguration::Change::ENABLED_STATE);
        JNIEnv* e = env();
        jobjectArray a = e->NewObjectArray(devices.size() - skip.size(), gInputDevice, nullptr);
        for (size_t i = 0, n = 0; i < devices.size(); i++) {
            if (skip.count(devices[i].getId())) continue;
            jobject o = inputDevice(e, devices[i]);
            check(e);
            if (o) { e->SetObjectArrayElement(a, n, o); e->DeleteLocalRef(o); }
            n++;
        }
        e->CallStaticVoidMethod(gInput, gDevices, a);
        check(e);
        e->DeleteLocalRef(a);
    }
    void notifyTouchpadHardwareState(const SelfContainedHardwareState&, DeviceId) override {}
    void notifyTouchpadGestureInfo(GestureType, DeviceId) override {}
    void notifyTouchpadThreeFingerTap() override {}
    std::shared_ptr<KeyCharacterMap> getKeyboardLayoutOverlay(const InputDeviceIdentifier&,
                                                              const std::optional<KeyboardLayoutInfo>) override { return nullptr; }
    std::string getDeviceAlias(const InputDeviceIdentifier&) override { return ""; }
    TouchAffineTransformation getTouchAffineTransformation(const std::string&, ui::Rotation) override { return {}; }
    void notifyStylusGestureStarted(DeviceId, nsecs_t) override {}
    bool isInputMethodConnectionActive() override { return false; }
    std::optional<DisplayViewport> getPointerViewportForAssociatedDisplay(ui::LogicalDisplayId) override { return std::nullopt; }

    // ---- InputListenerInterface (InputDispatcher::notifyKey/notifyMotion up to the KeyEvent/MotionEvent)
    void notifyInputDevicesChanged(const NotifyInputDevicesChangedArgs&) override {}
    void notifyKey(const NotifyKeyArgs& a) override {
        if (desktop(a.deviceId)) return;   // read before the device was disabled
        int32_t flags = a.flags, meta = a.metaState;
        if ((a.policyFlags & POLICY_FLAG_VIRTUAL) || (flags & AKEY_EVENT_FLAG_VIRTUAL_HARD_KEY)) flags |= AKEY_EVENT_FLAG_VIRTUAL_HARD_KEY;
        if (a.policyFlags & POLICY_FLAG_FUNCTION) meta |= AMETA_FUNCTION_ON;
        JNIEnv* e = env();
        e->CallStaticVoidMethod(gInput, gKey, a.deviceId, static_cast<jint>(a.source), a.displayId.val(), a.action, flags,
                                a.keyCode, a.scanCode, meta, static_cast<jlong>(a.downTime), static_cast<jlong>(a.eventTime));
        check(e);
    }
    void notifyMotion(const NotifyMotionArgs& a) override {
        if (desktop(a.deviceId)) return;
        JNIEnv* e = env();
        const jsize n = a.pointerProperties.size();
        std::vector<jint> ids(n), tools(n);
        std::vector<jlong> bits(n);
        std::vector<jfloat> values;
        for (jsize i = 0; i < n; i++) {
            ids[i] = a.pointerProperties[i].id;
            tools[i] = static_cast<jint>(a.pointerProperties[i].toolType);
            const PointerCoords& c = a.pointerCoords[i];
            bits[i] = static_cast<jlong>(c.bits);
            for (uint32_t k = 0; k < static_cast<uint32_t>(__builtin_popcountll(c.bits)); k++) values.push_back(c.values[k]);
        }
        jintArray jids = e->NewIntArray(n), jtools = e->NewIntArray(n);
        jlongArray jbits = e->NewLongArray(n);
        jfloatArray jvalues = e->NewFloatArray(values.size());
        e->SetIntArrayRegion(jids, 0, n, ids.data());
        e->SetIntArrayRegion(jtools, 0, n, tools.data());
        e->SetLongArrayRegion(jbits, 0, n, bits.data());
        e->SetFloatArrayRegion(jvalues, 0, values.size(), values.data());
        e->CallStaticVoidMethod(gInput, gMotion, a.deviceId, static_cast<jint>(a.source), a.displayId.val(), a.action,
                                a.actionButton, a.flags, a.metaState, a.buttonState, a.xPrecision, a.yPrecision,
                                static_cast<jlong>(a.downTime), static_cast<jlong>(a.eventTime), jids, jtools, jbits, jvalues);
        check(e);
        e->DeleteLocalRef(jids); e->DeleteLocalRef(jtools); e->DeleteLocalRef(jbits); e->DeleteLocalRef(jvalues);
    }
    void notifySwitch(const NotifySwitchArgs&) override {}
    // InputDispatcher::dispatchSensorLocked -> NativeInputManager::notifySensorEvent
    void notifySensor(const NotifySensorArgs& a) override {
        if (desktop(a.deviceId)) return;
        JNIEnv* e = env();
        jfloatArray v = e->NewFloatArray(a.values.size());
        e->SetFloatArrayRegion(v, 0, a.values.size(), a.values.data());
        e->CallStaticVoidMethod(gInput, gSensor, a.deviceId, static_cast<jint>(a.sensorType), static_cast<jint>(a.accuracy),
                                static_cast<jlong>(a.hwTimestamp), v);
        check(e);
        e->DeleteLocalRef(v);
    }
    void notifyVibratorState(const NotifyVibratorStateArgs&) override {}
    void notifyDeviceReset(const NotifyDeviceResetArgs&) override {}
    void notifyPointerCaptureChanged(const NotifyPointerCaptureChangedArgs&) override {}
};

sp<Bridge> gBridge;

void start(JNIEnv* e, jclass) {
    gBridge = sp<Bridge>::make();
    gReader = std::make_unique<InputReader>(std::make_shared<EventHub>(), gBridge, *gBridge, e, nullptr);
    status_t s = gReader->start();
    LOG(INFO) << "InputReader started: " << s;
}

// nativeHasKeys (com_android_server_input_InputManagerService.cpp)
jboolean hasKeys(JNIEnv* e, jclass, jint deviceId, jint sourceMask, jintArray keyCodes, jbooleanArray outFlags) {
    const jsize n = e->GetArrayLength(keyCodes);
    std::vector<int32_t> codes(n);
    e->GetIntArrayRegion(keyCodes, 0, n, codes.data());
    if (!gReader || e->GetArrayLength(outFlags) != n) return JNI_FALSE;
    jboolean* flags = e->GetBooleanArrayElements(outFlags, nullptr);
    bool r = gReader->hasKeys(deviceId, static_cast<uint32_t>(sourceMask), codes, flags);
    e->ReleaseBooleanArrayElements(outFlags, flags, 0);
    return r ? JNI_TRUE : JNI_FALSE;
}

// ---- vibrators, lights, battery (the natives of com_android_server_input_InputManagerService.cpp)
constexpr size_t kChannels = 2, kMaxPattern = 100;
constexpr std::chrono::milliseconds kMaxDelay = std::chrono::seconds(100);

// amplitudes: one array per vibrator in ids (nativeVibrateCombined), or a single one for all vibrators (nativeVibrate: ids null)
void vibrate(JNIEnv* e, jclass, jint deviceId, jlongArray jpattern, jintArray jids, jobjectArray jamplitudes, jint repeat, jint token) {
    const size_t n = e->GetArrayLength(jpattern), channels = e->GetArrayLength(jamplitudes);
    if (!gReader || n > kMaxPattern || channels > kChannels) return;
    std::vector<int32_t> ids = jids ? std::vector<int32_t>(channels) : gReader->getVibratorIds(deviceId);
    if (jids) e->GetIntArrayRegion(jids, 0, channels, ids.data());
    std::vector<jlong> pattern(n);
    e->GetLongArrayRegion(jpattern, 0, n, pattern.data());
    std::vector<std::vector<jint>> amplitudes(channels, std::vector<jint>(n));
    for (size_t c = 0; c < channels; c++) {
        jintArray a = static_cast<jintArray>(e->GetObjectArrayElement(jamplitudes, c));
        if (static_cast<size_t>(e->GetArrayLength(a)) != n) return;
        e->GetIntArrayRegion(a, 0, n, amplitudes[c].data());
        e->DeleteLocalRef(a);
    }
    VibrationSequence sequence(n);
    for (size_t i = 0; i < n; i++) {
        VibrationElement element(kChannels);
        element.duration = std::min(std::chrono::milliseconds(pattern[i]), kMaxDelay);
        for (size_t c = 0; c < ids.size(); c++) element.addChannel(ids[c], static_cast<uint8_t>(amplitudes[jids ? c : 0][i]));
        sequence.addElement(element);
    }
    gReader->vibrate(deviceId, sequence, repeat, token);
}
void cancelVibrate(JNIEnv*, jclass, jint deviceId, jint token) { if (gReader) gReader->cancelVibrate(deviceId, token); }
jboolean isVibrating(JNIEnv*, jclass, jint deviceId) { return gReader && gReader->isVibrating(deviceId); }
jintArray intArray(JNIEnv* e, const std::vector<int32_t>& v) {
    jintArray a = e->NewIntArray(v.size());
    e->SetIntArrayRegion(a, 0, v.size(), v.data());
    return a;
}
jintArray vibratorIds(JNIEnv* e, jclass, jint deviceId) { return intArray(e, gReader ? gReader->getVibratorIds(deviceId) : std::vector<int32_t>()); }
// per light: id, InputDeviceLightType, ordinal, capabilities (BRIGHTNESS 1, RGB 2)
jintArray lights(JNIEnv* e, jclass, jint deviceId) {
    std::vector<int32_t> v;
    if (gReader) for (const auto& l : gReader->getLights(deviceId)) {
        int32_t caps = (l.capabilityFlags.test(InputDeviceLightCapability::BRIGHTNESS) ? 1 : 0) | (l.capabilityFlags.test(InputDeviceLightCapability::RGB) ? 2 : 0);
        v.insert(v.end(), {l.id, static_cast<int32_t>(l.type), l.ordinal, caps});
    }
    return intArray(e, v);
}
jstring lightName(JNIEnv* e, jclass, jint deviceId, jint lightId) {
    for (const auto& l : gReader->getLights(deviceId)) if (l.id == lightId) return e->NewStringUTF(l.name.c_str());
    return nullptr;
}
void setLight(JNIEnv*, jclass, jint deviceId, jint lightId, jboolean player, jint value) {
    if (player) gReader->setLightPlayerId(deviceId, lightId, value); else gReader->setLightColor(deviceId, lightId, value);
}
jint getLight(JNIEnv*, jclass, jint deviceId, jint lightId, jboolean player) {
    return (player ? gReader->getLightPlayerId(deviceId, lightId) : gReader->getLightColor(deviceId, lightId)).value_or(0);
}
// nativeGetSensorList: per sensor its strings (name, vendor, string type), ints (version, type, min delay, FIFO reserved and
// max events, max delay, flags, id) and floats (max range, resolution, power); ahl.Input makes the InputSensorInfos
jobjectArray sensors(JNIEnv* e, jclass, jint deviceId) {
    std::vector<InputDeviceSensorInfo> l = gReader ? gReader->getSensors(deviceId) : std::vector<InputDeviceSensorInfo>();
    const jsize n = l.size();
    jobjectArray strings = e->NewObjectArray(n * 3, e->FindClass("java/lang/String"), nullptr);
    std::vector<jint> ints;
    std::vector<jfloat> floats;
    for (jsize i = 0; i < n; i++) {
        const InputDeviceSensorInfo& s = l[i];
        const std::string text[] = {s.name, s.vendor, s.stringType};
        for (jsize k = 0; k < 3; k++) {
            jstring t = e->NewStringUTF(text[k].c_str());
            e->SetObjectArrayElement(strings, i * 3 + k, t);
            e->DeleteLocalRef(t);
        }
        ints.insert(ints.end(), {static_cast<jint>(s.version), static_cast<jint>(s.type), static_cast<jint>(s.minDelay),
                                 static_cast<jint>(s.fifoReservedEventCount), static_cast<jint>(s.fifoMaxEventCount),
                                 static_cast<jint>(s.maxDelay), static_cast<jint>(s.flags), static_cast<jint>(s.id)});
        floats.insert(floats.end(), {s.maxRange, s.resolution, s.power});
    }
    jintArray ji = e->NewIntArray(ints.size());
    e->SetIntArrayRegion(ji, 0, ints.size(), ints.data());
    jfloatArray jf = e->NewFloatArray(floats.size());
    e->SetFloatArrayRegion(jf, 0, floats.size(), floats.data());
    jobjectArray r = e->NewObjectArray(3, e->FindClass("java/lang/Object"), nullptr);
    e->SetObjectArrayElement(r, 0, strings); e->SetObjectArrayElement(r, 1, ji); e->SetObjectArrayElement(r, 2, jf);
    return r;
}
// nativeEnableSensor, nativeDisableSensor, nativeFlushSensor (the reader's part)
jboolean enableSensor(JNIEnv*, jclass, jint deviceId, jint type, jint periodUs, jint latencyUs) {
    return gReader && gReader->enableSensor(deviceId, static_cast<InputDeviceSensorType>(type), std::chrono::microseconds(periodUs),
                                            std::chrono::microseconds(latencyUs));
}
void disableSensor(JNIEnv*, jclass, jint deviceId, jint type) {
    if (gReader) gReader->disableSensor(deviceId, static_cast<InputDeviceSensorType>(type));
}
void flushSensor(JNIEnv*, jclass, jint deviceId, jint type) {
    if (gReader) gReader->flushSensor(deviceId, static_cast<InputDeviceSensorType>(type));
}
// capacity (percent, -1: none) and BatteryManager status
jintArray battery(JNIEnv* e, jclass, jint deviceId) {
    return intArray(e, {gReader ? gReader->getBatteryCapacity(deviceId).value_or(-1) : -1, gReader ? gReader->getBatteryStatus(deviceId).value_or(1) : 1});
}
} // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    gVm = vm;
    JNIEnv* e = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&e), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    gInput = static_cast<jclass>(e->NewGlobalRef(e->FindClass("ahl/Input")));
    gInputDevice = static_cast<jclass>(e->NewGlobalRef(e->FindClass("android/view/InputDevice")));
    if (!gInput || !gInputDevice) return JNI_ERR;
    gDevices = e->GetStaticMethodID(gInput, "devicesChanged", "([Landroid/view/InputDevice;)V");
    gKey = e->GetStaticMethodID(gInput, "key", "(IIIIIIIIJJ)V");
    gMotion = e->GetStaticMethodID(gInput, "motion", "(IIIIIIIIFFJJ[I[I[J[F)V");
    gKcm = e->GetStaticMethodID(gInput, "kcm", "([B)Landroid/view/KeyCharacterMap;");
    gSensor = e->GetStaticMethodID(gInput, "sensor", "(IIIJ[F)V");
    gCtor = e->GetMethodID(gInputDevice, "<init>",
                           "(IIILjava/lang/String;IIILjava/lang/String;ZZIILandroid/view/KeyCharacterMap;Ljava/lang/String;"
                           "Ljava/lang/String;ZZZZIIIZ)V");
    gAddRange = e->GetMethodID(gInputDevice, "addMotionRange", "(IIFFFFF)V");
    if (!gDevices || !gKey || !gMotion || !gKcm || !gSensor || !gCtor || !gAddRange) return JNI_ERR;
    const JNINativeMethod m[] = {
        {"nStart", "()V", (void*)start}, {"nHasKeys", "(II[I[Z)Z", (void*)hasKeys}, {"nVibrate", "(I[J[I[[III)V", (void*)vibrate},
        {"nCancelVibrate", "(II)V", (void*)cancelVibrate}, {"nIsVibrating", "(I)Z", (void*)isVibrating}, {"nVibratorIds", "(I)[I", (void*)vibratorIds},
        {"nLights", "(I)[I", (void*)lights}, {"nLightName", "(II)Ljava/lang/String;", (void*)lightName}, {"nSetLight", "(IIZI)V", (void*)setLight},
        {"nGetLight", "(IIZ)I", (void*)getLight}, {"nBattery", "(I)[I", (void*)battery},
        {"nSensors", "(I)[Ljava/lang/Object;", (void*)sensors}, {"nEnableSensor", "(IIII)Z", (void*)enableSensor},
        {"nDisableSensor", "(II)V", (void*)disableSensor}, {"nFlushSensor", "(II)V", (void*)flushSensor}};
    if (e->RegisterNatives(gInput, m, sizeof(m) / sizeof(*m)) != 0) return JNI_ERR;
    return JNI_VERSION_1_6;
}
