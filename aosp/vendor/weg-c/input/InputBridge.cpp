// probe.Input (broker): the native half of InputManagerService. AOSP's EventHub + InputReader read /dev/input (the broker
// is the only process with device access, as system_server); this file is the reader's policy and its listener, the
// roles NativeInputManager (com_android_server_input_InputManagerService.cpp) and InputDispatcher::notify* play on a
// device. InputDevice objects are made as android_view_InputDevice_create does; events go to probe.Input, which hands
// them to the focused app (InputDispatcher's job).
#include <EventHub.h>
#include <InputReader.h>
#include <InputListener.h>
#include <android-base/logging.h>
#include <binder/Parcel.h>
#include <input/KeyCharacterMap.h>
#include <jni.h>

using namespace android;

namespace {
JavaVM* gVm;
jclass gInput, gInputDevice;
jmethodID gDevices, gKey, gMotion, gKcm, gCtor, gAddRange;

JNIEnv* env() {
    JNIEnv* e = nullptr;
    gVm->GetEnv(reinterpret_cast<void**>(&e), JNI_VERSION_1_6);   // reader thread: attached by InputThread (env passed)
    return e;
}

void check(JNIEnv* e) {
    if (e->ExceptionCheck()) { LOG(ERROR) << "probe.Input callback threw"; e->ExceptionDescribe(); e->ExceptionClear(); }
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

class Bridge : public InputReaderPolicyInterface, public InputListenerInterface {
public:
    // ---- InputReaderPolicyInterface (NativeInputManager): defaults of InputReaderConfiguration, no displays here
    void getReaderConfiguration(InputReaderConfiguration*) override {}
    void notifyInputDevicesChanged(const std::vector<InputDeviceInfo>& devices) override {
        JNIEnv* e = env();
        jobjectArray a = e->NewObjectArray(devices.size(), gInputDevice, nullptr);
        for (size_t i = 0; i < devices.size(); i++) {
            jobject o = inputDevice(e, devices[i]);
            check(e);
            if (o) { e->SetObjectArrayElement(a, i, o); e->DeleteLocalRef(o); }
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
        int32_t flags = a.flags, meta = a.metaState;
        if ((a.policyFlags & POLICY_FLAG_VIRTUAL) || (flags & AKEY_EVENT_FLAG_VIRTUAL_HARD_KEY)) flags |= AKEY_EVENT_FLAG_VIRTUAL_HARD_KEY;
        if (a.policyFlags & POLICY_FLAG_FUNCTION) meta |= AMETA_FUNCTION_ON;
        JNIEnv* e = env();
        e->CallStaticVoidMethod(gInput, gKey, a.deviceId, static_cast<jint>(a.source), a.displayId.val(), a.action, flags,
                                a.keyCode, a.scanCode, meta, static_cast<jlong>(a.downTime), static_cast<jlong>(a.eventTime));
        check(e);
    }
    void notifyMotion(const NotifyMotionArgs& a) override {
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
    void notifySensor(const NotifySensorArgs&) override {}
    void notifyVibratorState(const NotifyVibratorStateArgs&) override {}
    void notifyDeviceReset(const NotifyDeviceResetArgs&) override {}
    void notifyPointerCaptureChanged(const NotifyPointerCaptureChangedArgs&) override {}
};

sp<Bridge> gBridge;
std::unique_ptr<InputReader> gReader;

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
} // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    gVm = vm;
    JNIEnv* e = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&e), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    gInput = static_cast<jclass>(e->NewGlobalRef(e->FindClass("probe/Input")));
    gInputDevice = static_cast<jclass>(e->NewGlobalRef(e->FindClass("android/view/InputDevice")));
    if (!gInput || !gInputDevice) return JNI_ERR;
    gDevices = e->GetStaticMethodID(gInput, "devicesChanged", "([Landroid/view/InputDevice;)V");
    gKey = e->GetStaticMethodID(gInput, "key", "(IIIIIIIIJJ)V");
    gMotion = e->GetStaticMethodID(gInput, "motion", "(IIIIIIIIFFJJ[I[I[J[F)V");
    gKcm = e->GetStaticMethodID(gInput, "kcm", "([B)Landroid/view/KeyCharacterMap;");
    gCtor = e->GetMethodID(gInputDevice, "<init>",
                           "(IIILjava/lang/String;IIILjava/lang/String;ZZIILandroid/view/KeyCharacterMap;Ljava/lang/String;"
                           "Ljava/lang/String;ZZZZIIIZ)V");
    gAddRange = e->GetMethodID(gInputDevice, "addMotionRange", "(IIFFFFF)V");
    if (!gDevices || !gKey || !gMotion || !gKcm || !gCtor || !gAddRange) return JNI_ERR;
    const JNINativeMethod m[] = {{"nStart", "()V", (void*)start}, {"nHasKeys", "(II[I[Z)Z", (void*)hasKeys}};
    if (e->RegisterNatives(gInput, m, 2) != 0) return JNI_ERR;
    return JNI_VERSION_1_6;
}
