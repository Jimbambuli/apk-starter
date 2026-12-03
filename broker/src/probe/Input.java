package probe;

import android.hardware.input.IInputDevicesChangedListener;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;

/**
 * InputManagerService ("input"): AOSP's EventHub + InputReader run in the broker (libwegc_input, the only process with
 * access to /dev/input, as system_server), so device classification, .kl/.kcm/.idc files and the mappers
 * (KeyboardInputMapper, JoystickInputMapper: axes, flat, fuzz, HAT) are AOSP's own. Here: the device list for
 * getInputDeviceIds/getInputDevice and IInputDevicesChangedListener (pairs of id and generation, as
 * deliverInputDevicesChanged), and InputDispatcher's delivery to the focused window: the broker itself sees which app
 * has the desktop's keyboard focus (WlFocus: the compositor's wl_keyboard events on the app's Wayland connection, read
 * along in the broker), and only that app gets each KeyEvent/MotionEvent; an app's own FOCUS transaction only names
 * its event receiver.
 * Keyboards and pointers of the desktop reach apps through the compositor (Wayland), not through this reader.
 * Vibrators, lights and batteries: Vibrations. Not built: key repeat by the dispatcher, interceptKeyBeforeQueueing policy, sensors.
 */
final class Input extends android.hardware.input.IInputManager.Stub {
    /** Window layer of an app (java/src/probe/BrokerInput): strong binder (event receiver), int 1 = focused / 0 = lost
     *  (the app's view; the broker decides by WlFocus, the receiver is kept per uid). */
    static final int FOCUS = IBinder.LAST_CALL_TRANSACTION;
    /** To the receiver, oneway: an InputEvent parcel (writeToParcel). */
    static final int EVENT = IBinder.FIRST_CALL_TRANSACTION;
    static final Input I = new Input();
    static volatile InputDevice[] devices = new InputDevice[0];
    static final java.util.List<IInputDevicesChangedListener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    static final java.util.Map<Integer, IBinder> receivers = new java.util.concurrent.ConcurrentHashMap<>();

    Input() { super(Broker.ENF); }

    private static final java.io.File DEV = new java.io.File("/dev/input");   // if the sandbox has it (box.sh: WEGC_INPUT)
    private static final android.os.FileObserver PLUGGED = new android.os.FileObserver(DEV,
            android.os.FileObserver.CREATE | android.os.FileObserver.MOVED_TO | android.os.FileObserver.ATTRIB) {
        @Override public void onEvent(int event, String path) { devices(); }
    };
    static Input start() {
        if (DEV.isDirectory()) { PLUGGED.startWatching(); devices(); }
        else D.log("broker: input: no /dev/input, no input devices");
        return I;
    }
    /** Starts the reader (its own thread) with the first device this user may read (game controllers, as the desktop sets
     *  their nodes' rights when they are plugged in; not its keyboards and pointers). */
    private static boolean reads;
    private static synchronized void devices() {
        String[] l = reads ? null : DEV.list((d, n) -> n.startsWith("event") && new java.io.File(d, n).canRead());
        if (l == null || l.length == 0) return;
        reads = true;
        try { System.loadLibrary("wegc_input"); nStart(); }
        catch (Throwable e) { D.log("broker: input: no reader: " + e); }
    }
    static native void nStart();
    static native void nVibrate(int deviceId, long[] pattern, int[] ids, int[][] amplitudes, int repeat, int token);
    static native void nCancelVibrate(int deviceId, int token);
    static native boolean nIsVibrating(int deviceId);
    static native int[] nVibratorIds(int deviceId);
    static native int[] nLights(int deviceId);
    static native String nLightName(int deviceId, int lightId);
    static native void nSetLight(int deviceId, int lightId, boolean player, int value);
    static native int nGetLight(int deviceId, int lightId, boolean player);
    static native int[] nBattery(int deviceId);
    static native boolean nHasKeys(int deviceId, int sourceMask, int[] keyCodes, boolean[] keyExists);

    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        if (code == FOCUS) {
            IBinder b = d.readStrongBinder(); boolean has = d.readInt() != 0;
            if (b != null) receivers.put(Binder.getCallingUid(), b);
            D.log("broker: input: receiver of uid " + Binder.getCallingUid() + " pid " + Binder.getCallingPid() + " (says focus " + has
                    + ", broker sees focused uid " + WlFocus.focusedUid + ")");
            return true;
        }
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    public InputDevice getInputDevice(int id) {
        for (InputDevice d : devices) if (d.getId() == id) return d;
        return null;
    }
    public int[] getInputDeviceIds() {
        InputDevice[] a = devices; int[] ids = new int[a.length];
        for (int i = 0; i < a.length; i++) ids[i] = a[i].getId();
        return ids;
    }
    public boolean hasKeys(int deviceId, int sourceMask, int[] keyCodes, boolean[] keyExists) {
        java.util.Objects.requireNonNull(keyCodes, "keyCodes must not be null");
        java.util.Objects.requireNonNull(keyExists, "keyExists must not be null");
        if (keyExists.length < keyCodes.length) throw new IllegalArgumentException("keyExists must be at least as large as keyCodes");
        return devices.length > 0 && nHasKeys(deviceId, sourceMask, keyCodes, keyExists);
    }
    public void registerInputDevicesChangedListener(IInputDevicesChangedListener l) {
        if (l == null) throw new IllegalArgumentException("listener must not be null");
        listeners.add(l);
    }

    public boolean injectInputEvent(InputEvent e, int mode) { return injectInputEventToTarget(e, mode, android.os.Process.INVALID_UID); }
    /**
     * InputManagerService.injectInputEventToTarget: INJECT_EVENTS of the caller or of the source of its instrumentation
     * (checkInstrumentationSource): the shell's `input`, UiAutomation, and Instrumentation.sendKeySync/sendPointerSync of
     * a test the shell started; every other app gets the SecurityException, also for its own windows. To the focused
     * window as the reader's events; a targeted one (sendPointerSync: the test's own uid) must land in a window of that
     * uid (TARGET_MISMATCH). The window's coordinates are the display's here (an app window is its own display
     * stand-in), so a targeted touch goes to the target's window at that point. WAIT_FOR_RESULT/FINISHED: until the
     * window has handled it (the app answers after its ViewRootImpl dispatched it).
     */
    public boolean injectInputEventToTarget(InputEvent e, int mode, int targetUid) {
        int u = Binder.getCallingUid();
        if (u != android.os.Process.SHELL_UID && u != android.os.Process.SYSTEM_UID && u != android.os.Process.ROOT_UID && !Instrument.fromShell(u))
            throw new SecurityException("Injecting input events requires the caller (or the source of the instrumentation, if any) to have the INJECT_EVENTS permission.");
        java.util.Objects.requireNonNull(e, "event must not be null");
        if (mode != 0 && mode != 1 && mode != 2) throw new IllegalArgumentException("mode is invalid");   // InputEventInjectionSync
        int pid = Binder.getCallingPid();
        // PhoneWindowManager.interceptKeyBeforeQueueing: power, wakeup and sleep keys are the policy's (the screen is on
        // here), never passed to an app
        if (e instanceof KeyEvent) switch (((KeyEvent) e).getKeyCode()) {
            case KeyEvent.KEYCODE_POWER: case KeyEvent.KEYCODE_WAKEUP: case KeyEvent.KEYCODE_SLEEP: return true;
        }
        boolean touch = e instanceof MotionEvent && ((MotionEvent) e).isFromSource(InputDevice.SOURCE_CLASS_POINTER);
        int uid = targetUid != android.os.Process.INVALID_UID && touch ? targetUid : WlFocus.focusedUid;
        if (targetUid != android.os.Process.INVALID_UID && uid != targetUid)
            throw new IllegalArgumentException("Targeted input event injection from pid " + pid + " was not directed at a window owned by uid " + targetUid + ".");
        long id = Binder.clearCallingIdentity();
        try { return deliver(e, uid, mode != 0); } finally { Binder.restoreCallingIdentity(id); }
    }
    /** `input tap|swipe|keyevent ...` (InputShellCommand) for the shell, as its command line (Shell.input). */
    @Override public void onShellCommand(java.io.FileDescriptor in, java.io.FileDescriptor out, java.io.FileDescriptor err, String[] a,
            android.os.ShellCallback cb, android.os.ResultReceiver rr) {
        ShellCmd.shellOnly();
        String[] b = new String[a.length + 1]; b[0] = "input"; System.arraycopy(a, 0, b, 1, a.length);
        int rc;
        try { rc = Shell.input(this, b); }
        catch (Exception e) { new java.io.PrintWriter(new java.io.FileOutputStream(err), true).println("Error: " + e); rc = -1; }
        if (rr != null) rr.send(rc, null);
    }
    /** No strategy set (InputManagerService: the input_native_boot flag, unset): VelocityTracker's default. */
    public String getVelocityTrackerStrategy() { return null; }

    // ---- vibrators, lights, battery of a device (Vibrations); a device is there only when the reader is (natives)
    public void vibrate(int device, android.os.VibrationEffect e, IBinder token) { Broker.who("input.vibrate"); if (getInputDevice(device) != null) Vibrations.vibrate(device, e, token); }
    public void vibrateCombined(int device, android.os.CombinedVibration v, IBinder token) { Broker.who("input.vibrateCombined"); if (getInputDevice(device) != null) Vibrations.vibrateCombined(device, v, token); }
    public void cancelVibrate(int device, IBinder token) { Vibrations.cancel(device, token); }
    public int[] getVibratorIds(int device) { return getInputDevice(device) == null ? new int[0] : nVibratorIds(device); }
    public boolean isVibrating(int device) { return getInputDevice(device) != null && nIsVibrating(device); }
    public boolean registerVibratorStateListener(int device, android.os.IVibratorStateListener l) { return false; }
    public boolean unregisterVibratorStateListener(int device, android.os.IVibratorStateListener l) { return false; }
    public java.util.List<android.hardware.lights.Light> getLights(int device) {
        return getInputDevice(device) == null ? new java.util.ArrayList<>() : Vibrations.lights(device);
    }
    public android.hardware.lights.LightState getLightState(int device, int light) {
        if (getInputDevice(device) == null) return new android.hardware.lights.LightState(0, 0);
        return new android.hardware.lights.LightState(nGetLight(device, light, false), nGetLight(device, light, true));
    }
    public void setLightStates(int device, int[] ids, android.hardware.lights.LightState[] states, IBinder token) { if (getInputDevice(device) != null) Vibrations.set(device, ids, states, token); }
    public void openLightSession(int device, String pkg, IBinder token) throws RemoteException { if (getInputDevice(device) != null) Vibrations.open(device, token); }
    public void closeLightSession(int device, IBinder token) { Vibrations.close(device, token); }
    public android.hardware.input.IInputDeviceBatteryState getBatteryState(int device) {
        if (getInputDevice(device) != null) return Vibrations.battery(device);
        android.hardware.input.IInputDeviceBatteryState s = new android.hardware.input.IInputDeviceBatteryState();   // the desktop's keyboard, pointer
        s.deviceId = device; s.status = android.os.BatteryManager.BATTERY_STATUS_UNKNOWN; s.capacity = Float.NaN;
        return s;
    }
    public void registerBatteryListener(int device, android.hardware.input.IInputDeviceBatteryListener l) throws RemoteException {
        if (getInputDevice(device) == null) throw new IllegalArgumentException("Device " + device + " does not exist");
        Vibrations.addBattery(device, l);
    }
    public void unregisterBatteryListener(int device, android.hardware.input.IInputDeviceBatteryListener l) { Vibrations.removeBattery(device, l); }

    // ---- from libwegc_input (reader thread)
    static android.view.KeyCharacterMap kcm(byte[] b) {
        Parcel p = Parcel.obtain();
        try { p.unmarshall(b, 0, b.length); p.setDataPosition(0); return android.view.KeyCharacterMap.CREATOR.createFromParcel(p); }
        finally { p.recycle(); }
    }

    static void devicesChanged(InputDevice[] a) {
        devices = a;
        int[] pairs = new int[a.length * 2];
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < a.length; i++) {
            pairs[2 * i] = a[i].getId(); pairs[2 * i + 1] = a[i].getGeneration();
            s.append(String.format(" [%d \"%s\" %04x:%04x sources 0x%x]", a[i].getId(), a[i].getName(), a[i].getVendorId(), a[i].getProductId(), a[i].getSources()));
        }
        D.log("broker: input: devices" + s);
        for (IInputDevicesChangedListener l : listeners)
            try { l.onInputDevicesChanged(pairs); } catch (RemoteException e) { listeners.remove(l); }
    }

    static void key(int deviceId, int source, int displayId, int action, int flags, int keyCode, int scanCode, int meta, long downNs, long eventNs) {
        KeyEvent e = new KeyEvent(downNs / 1000000, eventNs / 1000000, action, keyCode, 0, meta, deviceId, scanCode, flags, source);
        e.setDisplayId(displayId);
        deliver(e);
    }

    static void motion(int deviceId, int source, int displayId, int action, int actionButton, int flags, int meta, int buttons,
            float xPrecision, float yPrecision, long downNs, long eventNs, int[] ids, int[] tools, long[] bits, float[] values) {
        int n = ids.length, v = 0;
        MotionEvent.PointerProperties[] pp = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] pc = new MotionEvent.PointerCoords[n];
        for (int i = 0; i < n; i++) {
            pp[i] = new MotionEvent.PointerProperties(); pp[i].id = ids[i]; pp[i].toolType = tools[i];
            pc[i] = new MotionEvent.PointerCoords();
            // PointerCoords.bits is a BitSet64: axis n is bit 63 - n; values in axis order
            for (int axis = 0; axis < 64; axis++) if ((bits[i] & (Long.MIN_VALUE >>> axis)) != 0) pc[i].setAxisValue(axis, values[v++]);
        }
        MotionEvent e = MotionEvent.obtain(downNs / 1000000, eventNs / 1000000, action, n, pp, pc, meta, buttons, xPrecision, yPrecision,
                deviceId, 0, source, displayId, flags);
        if (actionButton != 0) e.setActionButton(actionButton);
        deliver(e);
        e.recycle();
    }

    /** InputDispatcher: to the focused window only (none: dropped, as without a focused window). */
    static void deliver(InputEvent e) { deliver(e, WlFocus.focusedUid, false); }
    /** wait: the receiver answers when the window has handled the event (1) or the app has no window for it (0). */
    static boolean deliver(InputEvent e, int uid, boolean wait) {
        IBinder b = uid < 0 ? null : receivers.get(uid);
        if (b == null) { D.log("broker: input: no focused app (uid " + uid + "), dropped " + e); return false; }
        Parcel p = Parcel.obtain(b), r = wait ? Parcel.obtain() : null;   // RPC binder: a parcel made for that binder
        try {
            e.writeToParcel(p, 0);
            b.transact(EVENT, p, r, wait ? 0 : IBinder.FLAG_ONEWAY);
            return !wait || r.readInt() != 0;
        } catch (RemoteException x) { receivers.remove(uid, b); D.log("broker: input: receiver gone: " + x); return false; }
        finally { p.recycle(); if (r != null) r.recycle(); }
    }
}
