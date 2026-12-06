package ahl;

import android.content.Context;
import android.content.res.Resources;
import android.os.Build;
import android.os.Looper;
import android.content.Intent;
import android.view.View;

import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * Process start of the AHL runtime (the class name is fixed by libahl_a3_rt): unchanged AOSP 16 framework.jar on
 * the AOSP 16 host ART with the host libandroid_runtime (hwui + Skia CPU); system services as in-process stand-ins
 * (until the Vermittler, step 4); windows through the window layer (WindowLayer, native/wlwin.c); the app's
 * activities through the unchanged ActivityThread (Apps).
 * args: outdir apk package activity   (mode "nb": native bridge test instead, args: outdir nb libpath)
 */
public final class A3 {
    static final long T0 = System.nanoTime();

    static void log(String s) { System.err.printf("A3 %7.1f ms %s%n", (System.nanoTime() - T0) / 1e6, s); }

    /** Called from libahl_a3_rt before AndroidRuntime::onStarted: what init/build.prop provide on a device. */
    static void setSystemProperties() throws ReflectiveOperationException {
        java.lang.reflect.Method set = Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class);
        try {
            for (String l : Files.readAllLines(Paths.get("/system/build.prop"))) {
                int e = l.indexOf('=');
                if (!l.startsWith("#") && e > 0) set.invoke(null, l.substring(0, e), l.substring(e + 1));
            }
        } catch (java.io.IOException e) { throw new RuntimeException(e); }
        set.invoke(null, "ro.sf.lcd_density", "160"); // baseline; the real density follows the desktop scale (WindowLayer)
    }

    /**
     * In-process stand-ins for system services (what the Vermittler would serve): ServiceManager answers every name
     * with a local Binder; Stub.asInterface() asks it for its AIDL descriptor, and it hands out a java.lang.reflect.Proxy
     * of exactly that unchanged interface. Every method is logged once; one without an answer of its own gets the Java
     * default (0/false/null) only if StandInDefaults lists it, else it is UNIMPLEMENTED (unknown).
     */
    static final Object NONE = new Object();   // hook result: no special answer
    static android.os.ParcelFileDescriptor epPfd;

    static Object defaults(Class<?> r) {
        if (r == java.util.List.class) return new java.util.ArrayList<>(); // services answer empty lists, not null
        if (r == com.android.internal.inputmethod.InputMethodInfoSafeList.class) return com.android.internal.inputmethod.InputMethodInfoSafeList.empty();
        if (r == boolean.class) return false;
        if (r == int.class) return 0;
        if (r == long.class) return 0L;
        if (r == float.class) return 0f;
        if (r == double.class) return 0d;
        if (r == short.class) return (short) 0;
        if (r == byte.class) return (byte) 0;
        if (r == char.class) return (char) 0;
        return null;
    }

    static final class StandIn extends android.os.Binder {
        final String name; android.os.IInterface itf;
        StandIn(String n) { name = n; }
        @Override public android.os.IInterface queryLocalInterface(String descriptor) {
            if (itf == null) try {
                Class<?> c = Class.forName(descriptor);
                itf = (android.os.IInterface) java.lang.reflect.Proxy.newProxyInstance(c.getClassLoader(), new Class<?>[] {c}, (o, m, args) -> {
                    if (m.getName().equals("asBinder")) return this;
                    if (SEEN.add(name + "." + m.getName())) log("IPC " + name + "." + m.getName());
                    // InputMethodManager: the broker's InputMethodManagerService, and the desktop's input method (text-input-v3)
                    if (name.equals("input_method")) return WlIme.call(m, args);
                    // result receivers (e.g. AutofillManager's SyncResultReceiver waits 5 s): answered at once, empty
                    if (args != null) for (Object x : args)
                        if (x instanceof com.android.internal.os.IResultReceiver) ((com.android.internal.os.IResultReceiver) x).send(0, null);
                    if (name.equals("display")) { Object v = VirtualDisplays.answer(m.getName(), args); if (v != NONE) return v; }
                    if (m.getName().equals("getDisplayInfo")) return (Integer) args[0] == 0 ? displayInfo() : null;
                    if (m.getName().equals("getDisplayIds")) return new int[] {0};
                    if (name.equals("display") && m.getName().startsWith("registerCallback")) {   // also WithEventMask: one callback per process
                        android.hardware.display.IDisplayManagerCallback cb = (android.hardware.display.IDisplayManagerCallback) args[0];
                        if (!WindowLayer.displayCallbacks.contains(cb)) WindowLayer.displayCallbacks.add(cb);
                        return null;
                    }
                    if (m.getName().equals("getOverlaySupport")) return android.hardware.OverlayProperties.getDefault(); // no HW overlays
                    if (name.equals("display")) { Object v = brightness(m.getName(), args); if (v != NONE) return v; }
                    // DisplayManagerService without a Wi-Fi display adapter: an empty status (feature state unavailable)
                    if (name.equals("display") && m.getName().equals("getWifiDisplayStatus")) return new android.hardware.display.WifiDisplayStatus();
                    // a3: animator duration scale 1 (device default; 0 would end every ValueAnimator at once)
                    if (m.getName().equals("getCurrentAnimatorScale")) return 1f;
                    // a3: the input devices InputManagerGlobal asks for (KeyEvent.getUnicodeChar -> KeyCharacterMap.load)
                    if (m.getName().equals("getInputDeviceIds")) return BrokerInput.ids(WindowLayer.seatStylus ? new int[] {android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, MOUSE_ID, TOUCH_ID, STYLUS_ID, Win.KEYBOARD_ID} : WindowLayer.setting("ahl_mouse_touch", 0) != 0 || WindowLayer.seatTouch
                            ? new int[] {android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, MOUSE_ID, TOUCH_ID, Win.KEYBOARD_ID}
                            : new int[] {android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, MOUSE_ID, Win.KEYBOARD_ID});
                    // the broker's devices (game controllers: EventHub/InputReader there) and their changes
                    if (name.equals("input") && m.getName().equals("hasKeys") && inputDevice((Integer) args[0]) == null) return BrokerInput.hasKeys(args);
                    if (name.equals("input") && m.getName().equals("registerInputDevicesChangedListener")) {
                        BrokerInput.register((android.hardware.input.IInputDevicesChangedListener) args[0], () -> new android.view.InputDevice[] {kbd, mouse, Win.keyboard});
                        return null;
                    }
                    if (name.equals("window") && m.getName().equals("notifyScreenshotListeners")) return BrokerWindows.notifyScreenshotListeners((Integer) args[0]);
                    if (name.equals("input") && m.getName().equals("getKeyCodeForKeyLocation")) return Win.keyCodeForKeyLocation((Integer) args[0], (Integer) args[1]);
                    if (name.equals("input") && m.getName().equals("setPointerIcon")) { Cursor.set((android.view.PointerIcon) args[0]); return true; }
                    if (name.equals("input") && m.getName().equals("requestPointerCapture")) {    // mode: UNCAPTURED, ABSOLUTE (touchpads), RELATIVE; a mouse is relative in both (CursorInputMapper)
                        WindowLayer.requestCapture((android.os.IBinder) args[0], (Integer) args[1] != android.view.View.POINTER_CAPTURE_MODE_UNCAPTURED); return null; }
                    // vibrators, lights and batteries of the broker's devices
                    if (name.equals("input") && BrokerInput.FORWARD.contains(m.getName()) && BrokerInput.im() != null)
                        try { return m.invoke(BrokerInput.im(), args); } catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
                    // without the broker there is no shell that started an instrumentation (InputManagerService's check)
                    if (name.equals("input") && m.getName().startsWith("injectInputEvent"))
                        throw new SecurityException("Injecting input events requires the caller (or the source of the instrumentation, if any) to have the INJECT_EVENTS permission.");
                    // clipboard = Wayland selection
                    if (name.equals("clipboard")) { Object r = WlClipboard.call(m.getName(), args); return r != null ? r : defaults(m.getReturnType()); }
                    if (m.getName().equals("getInputDevice")) { android.view.InputDevice d = inputDevice((Integer) args[0]); return d != null ? d : BrokerInput.device((Integer) args[0]); }
                    // window layer: the IWindowSession of this process
                    if (name.equals("window") && m.getName().equals("openSession")) return WindowLayer.session();
                    // InputMethodService: the display of its window; the input method shows on the one display
                    if (name.equals("window") && m.getName().equals("getImeDisplayId")) return android.view.Display.DEFAULT_DISPLAY;
                    // WindowContext (also InputMethodService, a WindowProviderService): attached as WMS attaches it, with the
                    // configuration of its display (the process's: no display areas of their own here)
                    if (name.equals("window") && (m.getName().equals("attachWindowContextToDisplayArea") || m.getName().equals("attachWindowContextToWindowToken")))
                        return windowContext(m.getName().equals("attachWindowContextToDisplayArea") ? (Integer) args[3] : android.view.Display.DEFAULT_DISPLAY);
                    if (name.equals("window") && m.getName().equals("getWindowInsets")) { WindowLayer.metricsInsets((android.os.IBinder) args[1], (android.view.InsetsState) args[2]); return null; }
                    if (name.equals("window")) { Object v = rotation(m.getName(), args); if (v != NONE) return v; }
                    Object h = Apps.answer(name, m, args);
                    if (h != NONE) return h;
                    // AIDL sub-interfaces (e.g. getActivityClientController): a stand-in of that interface, not null
                    Class<?> rt = m.getReturnType();
                    if (android.os.IInterface.class.isAssignableFrom(rt) && rt.isInterface()) {
                        String sub = m.getName().equals("getActivityClientController") ? "activity_client" : name + "/" + m.getName();
                        return SUBS.computeIfAbsent(sub, StandIn::new).queryLocalInterface(rt.getName());
                    }
                    return unknown(name, m);
                });
            } catch (ClassNotFoundException e) { log("IPC " + name + ": no interface " + descriptor); return null; }
            return itf;
        }
    }

    static String OUT;

    /** Cursor rectangle of the focused TextView in window coordinates (text-input-v3 set_cursor_rectangle). */
    static int[] cursorRect() {
        View f = WindowLayer.focusedView();
        if (!(f instanceof android.widget.TextView) || ((android.widget.TextView) f).getLayout() == null) return new int[] {0, 0, 0, 0};
        android.widget.TextView tv = (android.widget.TextView) f;
        android.text.Layout l = tv.getLayout();
        int off = Math.max(0, tv.getSelectionEnd()), line = l.getLineForOffset(off);
        int[] loc = new int[2]; tv.getLocationInWindow(loc);
        int x = loc[0] + tv.getTotalPaddingLeft() - tv.getScrollX() + (int) l.getPrimaryHorizontal(off);
        int y = loc[1] + tv.getTotalPaddingTop() - tv.getScrollY() + l.getLineTop(line);
        return new int[] {x, y, 1, l.getLineBottom(line) - l.getLineTop(line)};
    }

    /** Time since the process (dalvikvm) started: /proc/uptime minus starttime from /proc/self/stat (clock ticks, 100 Hz). */
    static double processAgeMs() throws java.io.IOException {
        String st = new String(Files.readAllBytes(Paths.get("/proc/self/stat")));
        String[] f = st.substring(st.lastIndexOf(')') + 2).split(" ");
        double up = Double.parseDouble(new String(Files.readAllBytes(Paths.get("/proc/uptime"))).split(" ")[0]);
        return (up - Long.parseLong(f[19]) / 100.0) * 1000;
    }

    /** The one display, as the display stand-in reports it: the Wayland output, density 160 * its (fractional) scale, 60 Hz. */
    static android.view.DisplayInfo displayInfo() {
        android.view.DisplayInfo d = new android.view.DisplayInfo();
        int W = WindowLayer.outW, H = WindowLayer.outH, dens = WindowLayer.globalDensity();
        d.displayId = 0; d.type = android.view.Display.TYPE_INTERNAL; d.name = "wayland"; d.uniqueId = "wayland";
        d.state = android.view.Display.STATE_ON; d.rotation = WindowLayer.outRotation;
        d.logicalWidth = d.appWidth = d.largestNominalAppWidth = d.smallestNominalAppWidth = W;
        d.logicalHeight = d.appHeight = d.largestNominalAppHeight = d.smallestNominalAppHeight = H;
        d.logicalDensityDpi = dens; d.physicalXDpi = d.physicalYDpi = dens;
        d.hdrCapabilities = new android.view.Display.HdrCapabilities();   // none
        d.supportedModes = new android.view.Display.Mode[] {new android.view.Display.Mode(1, W, H, WindowLayer.outHz)};
        d.modeId = d.defaultModeId = d.userPreferredModeId = 1; d.renderFrameRate = WindowLayer.outHz;
        if (WindowLayer.divisor > 1) d.refreshRateOverride = WindowLayer.outHz / WindowLayer.divisor;   // the uid's frame rate override
        return d;
    }

    static void services() throws ReflectiveOperationException {
        java.util.Map<String, StandIn> all = new java.util.concurrent.ConcurrentHashMap<>();
        Object sm = java.lang.reflect.Proxy.newProxyInstance(A3.class.getClassLoader(), new Class<?>[] {android.os.IServiceManager.class}, (o, m, args) -> {
            String n = m.getName();
            if (n.equals("getService") || n.equals("checkService")) return all.computeIfAbsent((String) args[0], StandIn::new);
            if (n.equals("getService2") || n.equals("checkService2")) {
                android.os.ServiceWithMetadata w = new android.os.ServiceWithMetadata();
                w.service = all.computeIfAbsent((String) args[0], StandIn::new);
                return android.os.Service.serviceWithMetadata(w);
            }
            if (n.equals("asBinder")) return null;
            if (SEEN.add("servicemanager." + n)) log("IPC servicemanager." + n);
            return defaults(m.getReturnType());
        });
        java.lang.reflect.Field f = Class.forName("android.os.ServiceManager").getDeclaredField("sServiceManager");
        f.setAccessible(true); f.set(null, sm);
    }

    static final java.util.Map<String, StandIn> SUBS = new java.util.concurrent.ConcurrentHashMap<>();
    static final java.util.Set<String> SEEN = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    /** A method of a stand-in without an answer of its own: the Java default only where that is the right answer
     *  (StandInDefaults: what a device without that part answers); anything else is logged once as UNIMPLEMENTED and fails
     *  as the broker's methods do (UnsupportedOperationException). */
    /**
     * DisplayManagerService's brightness calls with their permission checks, and the HDR types the user turned off. The desktop has no light sensor, so there is no
     * BrightnessTracker and no automatic brightness: DisplayPowerController answers null for slider events, ambient
     * statistics and the default curve. A configuration set is kept for this process only (AOSP keeps it per user).
     */
    private static android.hardware.display.BrightnessConfiguration brightnessConfig;
    static Object brightness(String method, Object[] args) {
        android.content.Context c = android.app.ActivityThread.currentApplication();
        switch (method) {
            case "getBrightnessEvents":
                c.enforceCallingOrSelfPermission(android.Manifest.permission.BRIGHTNESS_SLIDER_USAGE, "getBrightnessEvents"); return null;
            case "getAmbientBrightnessStats":
                c.enforceCallingOrSelfPermission(android.Manifest.permission.ACCESS_AMBIENT_LIGHT_STATS, "getAmbientBrightnessStats"); return null;
            case "getDefaultBrightnessConfiguration":
                c.enforceCallingOrSelfPermission(android.Manifest.permission.CONFIGURE_DISPLAY_BRIGHTNESS, "getDefaultBrightnessConfiguration"); return null;
            case "setBrightnessConfigurationForUser": case "setBrightnessConfigurationForDisplay":
                c.enforceCallingOrSelfPermission(android.Manifest.permission.CONFIGURE_DISPLAY_BRIGHTNESS, "Permission required to change the display brightness");
                brightnessConfig = (android.hardware.display.BrightnessConfiguration) args[0]; return null;
            case "getBrightnessConfigurationForUser": case "getBrightnessConfigurationForDisplay":
                c.enforceCallingOrSelfPermission(android.Manifest.permission.CONFIGURE_DISPLAY_BRIGHTNESS, "Permission required to read the display brightness");
                return brightnessConfig;
            // HDR types the user turned off: DisplayManagerService keeps them in Settings.Global (are_user_disabled_hdr_formats_allowed,
            // default 1, and user_disabled_hdr_formats, a comma list); writing needs WRITE_SECURE_SETTINGS, which the provider checks
            case "areUserDisabledHdrTypesAllowed":
                return android.provider.Settings.Global.getInt(c.getContentResolver(), android.provider.Settings.Global.ARE_USER_DISABLED_HDR_FORMATS_ALLOWED, 1) != 0;
            case "setAreUserDisabledHdrTypesAllowed":
                android.provider.Settings.Global.putInt(c.getContentResolver(), android.provider.Settings.Global.ARE_USER_DISABLED_HDR_FORMATS_ALLOWED, (Boolean) args[0] ? 1 : 0); return null;
            case "getUserDisabledHdrTypes": {
                String s = android.provider.Settings.Global.getString(c.getContentResolver(), android.provider.Settings.Global.USER_DISABLED_HDR_FORMATS);
                return s == null || s.isEmpty() ? new int[0] : java.util.Arrays.stream(s.split(",")).mapToInt(Integer::parseInt).toArray();
            }
            // DisplayManagerService: brightness of a display only with CONTROL_DISPLAY_BRIGHTNESS (signature); the desktop's
            // brightness is not Android's, so a holder gets no brightness (PowerManager.BRIGHTNESS_INVALID_FLOAT) and sets none
            case "getBrightness": case "getBrightnessByUnit":
                c.enforceCallingOrSelfPermission(android.Manifest.permission.CONTROL_DISPLAY_BRIGHTNESS, "Permission required to read the display brightness");
                return android.os.PowerManager.BRIGHTNESS_INVALID_FLOAT;
            case "setBrightness": case "setBrightnessByUnit":
                c.enforceCallingOrSelfPermission(android.Manifest.permission.CONTROL_DISPLAY_BRIGHTNESS, "Permission required to set the display brightness");
                return null;
            // DisplayDeviceConfig of the one display without HDR brightness data: ratio 1; another display has no config
            case "getHighestHdrSdrRatio":
                if ((Integer) args[0] != 0) throw new IllegalArgumentException("Display ID does not have a config: " + args[0]);
                return 1f;
            case "setUserDisabledHdrTypes": {
                StringBuilder b = new StringBuilder();
                for (int t : (int[]) args[0]) b.append(b.length() > 0 ? "," : "").append(t);
                android.provider.Settings.Global.putString(c.getContentResolver(), android.provider.Settings.Global.USER_DISABLED_HDR_FORMATS, b.toString()); return null;
            }
            default: return NONE;
        }
    }

    /** WindowManagerService for the one display (the Wayland output): its rotation and who watches it (watchRotation,
     *  RotationWatcherController), and where the options panel goes (DisplayContent.getPreferredOptionsPanelGravity: by
     *  the rotation and the natural orientation, which is that of the output untransformed). */
    static final java.util.Set<android.os.IBinder> keyguardDisablers = new java.util.HashSet<>();   // disableKeyguard tokens of this process
    static final java.util.List<android.view.IRotationWatcher> rotationWatchers = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** WindowManagerService.attachWindowContextToDisplayArea/-WindowToken: the context's display and its configuration,
     *  null for a display that is not there */
    static android.window.WindowContextInfo windowContext(int displayId) {
        if (displayId != android.view.Display.DEFAULT_DISPLAY && VirtualDisplays.of(displayId) == null) return null;
        return new android.window.WindowContextInfo(new android.content.res.Configuration(android.app.ActivityThread.currentActivityThread().getConfiguration()), displayId);
    }

    static Object rotation(String method, Object[] args) throws android.os.RemoteException {
        switch (method) {
            case "watchRotation":
                if ((Integer) args[1] != 0) throw new IllegalArgumentException("Trying to register rotation event for invalid display: " + args[1]);
                rotationWatchers.add((android.view.IRotationWatcher) args[0]);
                return WindowLayer.outRotation;
            // KeyguardManager.KeyguardLock (DISABLE_KEYGUARD): the lock screen is never shown here, so disabling it hides
            // nothing; who holds it disabled is kept (KeyguardDisableHandler) for exitKeyguardSecurely
            case "disableKeyguard": case "reenableKeyguard":
                android.app.ActivityThread.currentApplication().enforceCallingOrSelfPermission(android.Manifest.permission.DISABLE_KEYGUARD, method);
                synchronized (keyguardDisablers) { if (method.equals("disableKeyguard")) keyguardDisablers.add((android.os.IBinder) args[0]); else keyguardDisablers.remove((android.os.IBinder) args[0]); }
                return null;
            // exitKeyguardSecurely as KeyguardViewMediator.verifyUnlock without a secure lock screen: success only while the
            // app holds the keyguard disabled ("verifyUnlock called when not externally disabled": false)
            case "exitKeyguardSecurely": {
                android.app.ActivityThread.currentApplication().enforceCallingOrSelfPermission(android.Manifest.permission.DISABLE_KEYGUARD, "exitKeyguardSecurely");
                if (args[0] == null) throw new IllegalArgumentException("callback == null");
                boolean ok; synchronized (keyguardDisablers) { ok = !keyguardDisablers.isEmpty(); }
                try { ((android.view.IOnKeyguardExitResult) args[0]).onKeyguardExitResult(ok); } catch (android.os.RemoteException e) { /* gone */ }
                return null;
            }
            // WindowManager.addScreenRecordingCallback (DETECT_SCREEN_RECORDING): whether a MediaProjection records an activity of
            // this uid (ScreenRecordingCallbackController); a recording of the desktop is the desktop's and not told to apps, so not
            case "registerScreenRecordingCallback": case "unregisterScreenRecordingCallback":
                android.app.ActivityThread.currentApplication().enforceCallingOrSelfPermission(android.Manifest.permission.DETECT_SCREEN_RECORDING, method);
                return method.startsWith("register") ? (Object) false : null;
            // SurfaceSyncGroups across processes (SyncGroups)
            case "addToSurfaceSyncGroup":
                return SyncGroups.add((android.os.IBinder) args[0], (Boolean) args[1], (android.window.ISurfaceSyncGroupCompletedListener) args[2],
                        (android.window.AddToSurfaceSyncGroupResult) args[3]);
            case "markSurfaceSyncGroupReady": SyncGroups.markReady((android.os.IBinder) args[0]); return null;
            case "removeRotationWatcher":
                rotationWatchers.removeIf(w -> w.asBinder() == ((android.view.IRotationWatcher) args[0]).asBinder()); return null;
            case "getPreferredOptionsPanelGravity": {
                if ((Integer) args[0] != 0) return android.view.Gravity.CENTER | android.view.Gravity.BOTTOM;
                int r = WindowLayer.outRotation, bottom = android.view.Gravity.BOTTOM;
                boolean portrait = (r & 1) == 0 ? WindowLayer.outW < WindowLayer.outH : WindowLayer.outH < WindowLayer.outW;
                if (portrait) return r == android.view.Surface.ROTATION_90 ? android.view.Gravity.RIGHT | bottom
                        : r == android.view.Surface.ROTATION_270 ? android.view.Gravity.START | bottom : android.view.Gravity.CENTER_HORIZONTAL | bottom;
                return r == android.view.Surface.ROTATION_0 ? android.view.Gravity.RIGHT | bottom
                        : r == android.view.Surface.ROTATION_180 ? android.view.Gravity.START | bottom : android.view.Gravity.CENTER_HORIZONTAL | bottom;
            }
            default: return NONE;
        }
    }

    static Object unknown(String service, java.lang.reflect.Method m) {
        String what = service + "." + m.getName();
        if (StandInDefaults.OK.contains(what)) return defaults(m.getReturnType());
        // the stand-ins of a headless run (A3.services: every service, the broker's are not there) keep answering the
        // default: not a gap of the app-local stand-ins, so not logged as UNIMPLEMENTED (bau's check counts those)
        String base = service.contains("/") ? service.substring(0, service.indexOf('/')) : service;
        if (!AppUi.LOCAL.contains(base) && !base.equals("session")) {
            if (SEEN.add("default/" + what)) log("IPC " + what + " (headless: default)");
            return defaults(m.getReturnType());
        }
        if (SEEN.add("unimpl/" + what)) log("UNIMPLEMENTED " + what);
        throw new UnsupportedOperationException("ahl: " + what + " not implemented");
    }

    static android.content.IContentProvider provider(String auth) {
        final android.os.Binder b = new android.os.Binder();
        return (android.content.IContentProvider) java.lang.reflect.Proxy.newProxyInstance(A3.class.getClassLoader(),
                new Class<?>[] {android.content.IContentProvider.class}, (o, m, args) -> {
                    if (m.getName().equals("asBinder")) return b;
                    if (SEEN.add(auth + "." + m.getName())) log("IPC provider " + auth + "." + m.getName());
                    Class<?> r = m.getReturnType();
                    return r == boolean.class ? (Object) false : r == int.class ? (Object) 0 : r == long.class ? (Object) 0L : null;
                });
    }

    static native byte[] nKcmParcel(String path); // libahl_a3_rt: KeyCharacterMap::load + writeToParcel

    static android.view.InputDevice kbd, mouse, touch, stylus;
    static final int TOUCH_ID = 0x40000003;   // the seat's fingers (wl_touch, WindowLayer.touchscreen) or «Mouse as touch» (WindowLayer.touch)
    static final int STYLUS_ID = 0x40000004;  // the seat's tablet tools (tablet-v2, WindowLayer.stylus), a stylus on a touchscreen
    static final int MOUSE_ID = 0x40000001;   // local (Wayland) device ids: outside the ids of the broker's InputReader (2, 3, ...)

    static android.view.InputDevice inputDevice(int id) {
        return id == android.view.KeyCharacterMap.VIRTUAL_KEYBOARD ? kbd : id == MOUSE_ID ? mouse : id == TOUCH_ID ? touch : id == STYLUS_ID ? stylus : id == Win.KEYBOARD_ID ? Win.keyboard : null;
    }

    /** What InputReader reports to apps for the virtual keyboard (-1, Virtual.kcm) and one mouse. */
    static void inputDevices() {
        byte[] b = nKcmParcel("/system/usr/keychars/Virtual.kcm");
        android.os.Parcel p = android.os.Parcel.obtain();
        p.unmarshall(b, 0, b.length); p.setDataPosition(0);
        android.view.KeyCharacterMap kcm = android.view.KeyCharacterMap.CREATOR.createFromParcel(p);
        p.recycle();
        kbd = new android.view.InputDevice.Builder().setId(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD).setName("Virtual")
                .setDescriptor("virtual").setSources(android.view.InputDevice.SOURCE_KEYBOARD)
                .setKeyboardType(android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC).setKeyCharacterMap(kcm).build();
        mouse = new android.view.InputDevice.Builder().setId(MOUSE_ID).setName("wayland-pointer").setDescriptor("wayland-pointer")
                .setSources(android.view.InputDevice.SOURCE_MOUSE).build();
        touch = new android.view.InputDevice.Builder().setId(TOUCH_ID).setName("wayland-pointer as touch").setDescriptor("wayland-pointer-touch")
                .setSources(android.view.InputDevice.SOURCE_TOUCHSCREEN).build();
        stylus = new android.view.InputDevice.Builder().setId(STYLUS_ID).setName("wayland-tablet-tool").setDescriptor("wayland-tablet-tool")
                .setSources(android.view.InputDevice.SOURCE_TOUCHSCREEN | android.view.InputDevice.SOURCE_STYLUS).build();
        log("KeyCharacterMap Virtual.kcm: type=" + kcm.getKeyboardType() + " 'a'=" + (char) kcm.get(android.view.KeyEvent.KEYCODE_A, 0)
                + " shift+'a'=" + (char) kcm.get(android.view.KeyEvent.KEYCODE_A, android.view.KeyEvent.META_SHIFT_ON));
    }

    static double pct(long[] v, int n, double q) {
        long[] c = java.util.Arrays.copyOf(v, n); java.util.Arrays.sort(c);
        return n == 0 ? 0 : c[Math.min(n - 1, (int) (q * n))] / 1e6;
    }

    static String stats(String name, long[] v, int n) {
        return String.format("%s n=%d median=%.2f p5=%.2f p95=%.2f max=%.2f ms", name, n, pct(v, n, .5), pct(v, n, .05), pct(v, n, .95), pct(v, n, 1));
    }

    static void rss() throws java.io.IOException {
        for (String l : Files.readAllLines(Paths.get("/proc/self/status")))
            if (l.startsWith("VmRSS") || l.startsWith("VmHWM") || l.startsWith("Threads")) log("RSS " + l.replaceAll("\\s+", " "));
    }

    public static void main(String[] a) throws Throwable {
        String out = a[0]; OUT = out;
        if ("nb".equals(a[1])) { Nb.run(a[2]); Runtime.getRuntime().halt(0); }
        String apk = a[1], pkg = a[2], activity = a[3];
        String[] jni = (System.getProperty("core_native_classes") + "," + System.getProperty("graphics_native_classes")).split(",");
        for (String n : jni) try { Class.forName(n, false, A3.class.getClassLoader()); } catch (Throwable e) { log("LOAD " + n + ": " + e); }
        System.loadLibrary("android_runtime");   // with -Duse_base_native_hostruntime=false: registers nothing yet
        System.loadLibrary("ahl_a3_rt");       // AndroidRuntime start: JNI registration, setSystemProperties(), ICU
        System.loadLibrary("wlwin");             // window layer + DisplayEventReceiver natives (before any Choreographer)
        Natives.install();                       // SurfaceControl, BLASTBufferQueue, InputChannel, ... (before their <clinit>)
        for (String n : jni) try { Class.forName(n, true, A3.class.getClassLoader()); }
            catch (Throwable e) { log("INIT " + n + ": " + e + (e.getCause() != null ? " / cause " + e.getCause() : "")); }
        log("libandroid_runtime loaded, sdk=" + Build.VERSION.SDK_INT + " " + Build.ID);
        Looper.prepareMainLooper();
        WindowLayer.open();                      // Wayland connection: output size/scale (display), keymap
        services();
        inputDevices();
        Win.loadKeyLayout("/system/usr/keylayout/Generic.kl");
        java.lang.reflect.Constructor<?> atk = android.app.ActivityThread.class.getDeclaredConstructor(); atk.setAccessible(true);
        android.app.ActivityThread at = (android.app.ActivityThread) atk.newInstance();
        java.lang.reflect.Field cur = android.app.ActivityThread.class.getDeclaredField("sCurrentActivityThread"); cur.setAccessible(true); cur.set(null, at);
        java.lang.reflect.Method csc = Class.forName("android.app.ContextImpl").getDeclaredMethod("createSystemContext", android.app.ActivityThread.class);
        csc.setAccessible(true);
        Context sys = (Context) csc.invoke(null, at);
        java.lang.reflect.Field sc = android.app.ActivityThread.class.getDeclaredField("mSystemContext"); sc.setAccessible(true); sc.set(at, sys);
        java.lang.reflect.Method lf = android.graphics.Typeface.class.getDeclaredMethod("loadPreinstalledSystemFontMap");
        lf.setAccessible(true); lf.invoke(null);
        android.content.pm.SystemFeaturesCache.setInstance(new android.content.pm.SystemFeaturesCache(new android.util.ArrayMap<>()));
        // global configuration: density of the output scale (tasks override it with their fractional scale)
        android.content.res.Configuration g = new android.content.res.Configuration(sys.getResources().getConfiguration());
        g.densityDpi = WindowLayer.globalDensity();
        android.app.ResourcesManager.getInstance().applyConfigurationToResources(g, null);
        // as ActivityThread.attach: the ConfigurationController holding the process-global configuration
        java.lang.reflect.Field fcc = android.app.ActivityThread.class.getDeclaredField("mConfigurationController"); fcc.setAccessible(true);
        Object ccl = fcc.get(at);
        if (ccl == null) {
            Class<?> ccc = Class.forName("android.app.ConfigurationController");
            java.lang.reflect.Constructor<?> cck = ccc.getDeclaredConstructor(Class.forName("android.app.ActivityThreadInternal")); cck.setAccessible(true);
            ccl = cck.newInstance(at); fcc.set(at, ccl);
        }
        java.lang.reflect.Method sgc = ccl.getClass().getDeclaredMethod("setConfiguration", android.content.res.Configuration.class);
        sgc.setAccessible(true); sgc.invoke(ccl, g);
        java.lang.reflect.Method scc = ccl.getClass().getDeclaredMethod("setCompatConfiguration", android.content.res.Configuration.class);
        scc.setAccessible(true); scc.invoke(ccl, g);   // as handleBindApplication (compat = global without compat scaling)
        // as handleBindApplication: the profiler record (ActivityThread.Idler reads it)
        Class<?> prc = Class.forName("android.app.ActivityThread$Profiler");
        java.lang.reflect.Constructor<?> prk = prc.getDeclaredConstructor(); prk.setAccessible(true);
        java.lang.reflect.Field mpr = android.app.ActivityThread.class.getDeclaredField("mProfiler"); mpr.setAccessible(true);
        mpr.set(at, prk.newInstance());
        android.app.Application app = Apps.init(at, apk, pkg);
        java.lang.reflect.Field ia = android.app.ActivityThread.class.getDeclaredField("mInitialApplication"); ia.setAccessible(true); ia.set(at, app);
        // the bound application (Application.getProcessName())
        Class<?> abd = Class.forName("android.app.ActivityThread$AppBindData");
        java.lang.reflect.Constructor<?> abk = abd.getDeclaredConstructor(); abk.setAccessible(true);
        Object bd = abk.newInstance();
        java.lang.reflect.Field pn = abd.getDeclaredField("processName"); pn.setAccessible(true); pn.set(bd, pkg);
        java.lang.reflect.Field bai = abd.getDeclaredField("appInfo"); bai.setAccessible(true); bai.set(bd, Apps.app);
        java.lang.reflect.Field mb = android.app.ActivityThread.class.getDeclaredField("mBoundApplication"); mb.setAccessible(true); mb.set(at, bd);
        log(String.format("TIME runtime_ready_ms=%.0f", (System.nanoTime() - T0) / 1e6));

        // frame statistics of the first window (smoke test): interval between presented frames once N frames are in
        final int N = 4096; final long[] gap = new long[N]; final int[] n = {0}; final long[] last = {0};
        WindowLayer.frameListener = (w, avail, copy) -> {
            if (w.id != 1) return;
            if (w.frames == 1) {
                log(String.format("TIME first_frame_ms=%.0f process_age_ms=%.0f", (System.nanoTime() - T0) / 1e6, processAgeMsSafe()));
                touch(out, "ready");
            }
            if (last[0] != 0 && n[0] < N) gap[n[0]++] = avail - last[0];
            last[0] = avail;
        };
        // debug hook: OUTDIR/stack -> Java stack of the main thread into the log (also when the main thread is busy)
        final Thread mainThread = Thread.currentThread();
        Thread wd = new Thread(() -> {
            while (true) {
                try { Thread.sleep(200); } catch (InterruptedException e) { return; }
                if (!Files.exists(Paths.get(out, "stack"))) continue;
                try { Files.delete(Paths.get(out, "stack")); } catch (java.io.IOException e) { }
                StringBuilder sb = new StringBuilder("STACK main\n");
                for (StackTraceElement e : mainThread.getStackTrace()) sb.append("    at ").append(e).append('\n');
                System.err.print(sb);
            }
        }, "ahl-watchdog");
        wd.setDaemon(true); wd.start();
        Apps.start(new Intent().setComponent(new android.content.ComponentName(pkg, activity)));
        android.os.Handler hd = new android.os.Handler(Looper.getMainLooper());
        Runnable poll = new Runnable() { public void run() {
            if (Files.exists(Paths.get(out, "dump"))) {
                try { Files.delete(Paths.get(out, "dump")); Files.write(Paths.get(out, "views.tmp"), WindowLayer.dump().getBytes());
                      Files.move(Paths.get(out, "views.tmp"), Paths.get(out, "views.txt"), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
                catch (java.io.IOException e) { log("DUMP " + e); }
            }
            if (Files.exists(Paths.get(out, "quit"))) {
                int[] st = Win.nStats();
                WindowLayer.Wnd w1 = WindowLayer.byId.get(1);
                log(String.format("FRAMES window1 presented=%d ui_draws=%d vsyncs=%d presentation_feedback=%d unpaced=%d refresh_mHz=%d",
                        n[0] + 1, w1 != null ? w1.uiDraws : -1, st[0], st[1], st[2], st[3]));
                log(stats("FRAMEGAP window1 present-to-present", gap, n[0]));
                log("END windows=" + WindowLayer.byId.size() + " activities=" + Apps.records.size());
                try { rss(); } catch (java.io.IOException e) { }
                System.out.flush(); Runtime.getRuntime().halt(0);
            }
            hd.postDelayed(this, 50);
        }};
        hd.post(poll);
        Looper.loop();
    }

    static double processAgeMsSafe() { try { return processAgeMs(); } catch (java.io.IOException e) { return -1; } }

    static void touch(String out, String name) {
        try { Files.write(Paths.get(out, name), new byte[0]); } catch (java.io.IOException e) { throw new RuntimeException(e); }
    }
}
