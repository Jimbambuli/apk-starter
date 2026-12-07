package ahl;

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
 * InputManagerService ("input"): AOSP's EventHub + InputReader run in the broker (libahl_input, the only process with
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
    /** Window layer of an app (java/src/ahl/BrokerInput): strong binder (event receiver), int 1 = focused / 0 = lost
     *  (the app's view; the broker decides by WlFocus, the receiver is kept per uid). */
    static final int FOCUS = IBinder.LAST_CALL_TRANSACTION;
    /** To the receiver, oneway: an InputEvent parcel (writeToParcel). */
    static final int EVENT = IBinder.FIRST_CALL_TRANSACTION;
    static final Input I = new Input();
    static volatile InputDevice[] devices = new InputDevice[0];
    static final java.util.List<IInputDevicesChangedListener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    static final java.util.Map<Integer, IBinder> receivers = new java.util.concurrent.ConcurrentHashMap<>();

    Input() { super(Broker.ENF); }

    /** The launcher's input nodes (box.sh: AHL_INPUT, the desktop's /dev/input) and the reader's /dev/input, a directory
     *  of the broker's own: in it only links to the nodes the reader is for, so EventHub never opens the desktop's
     *  keyboards and pointers (the compositor has them; their keys reach apps over Wayland, with the desktop's layout). */
    private static final java.io.File SRC = new java.io.File("/run/ahl/input"), DEV = new java.io.File("/dev/input");
    private static final android.os.FileObserver PLUGGED = new android.os.FileObserver(SRC,
            android.os.FileObserver.CREATE | android.os.FileObserver.MOVED_TO | android.os.FileObserver.ATTRIB
            | android.os.FileObserver.DELETE | android.os.FileObserver.MOVED_FROM) {
        @Override public void onEvent(int event, String path) { devices(); }
    };
    static Input start() {
        if (SRC.isDirectory() && DEV.isDirectory()) { PLUGGED.startWatching(); devices(); }
        else D.log("broker: input: no /dev/input, no input devices");
        return I;
    }
    /** Links the nodes the reader is for into DEV (once the desktop gives this user their rights: hotplug), removes links
     *  to nodes that are gone, and starts the reader (its own thread) with the first one. */
    private static boolean reads;
    private static final java.util.Map<String, String> seen = new java.util.HashMap<>();   // node -> rdev of its decision
    private static synchronized void devices() {
        String[] src = SRC.list((d, n) -> n.startsWith("event"));
        java.util.Set<String> now = new java.util.LinkedHashSet<>(java.util.Arrays.asList(src == null ? new String[0] : src));
        for (String n : DEV.list()) if (!now.contains(n)) new java.io.File(DEV, n).delete();   // EventHub closes it
        seen.keySet().retainAll(now);
        boolean any = false;
        for (String n : now) {
            java.io.File f = new java.io.File(SRC, n), l = new java.io.File(DEV, n);
            String rdev;
            try { long r = android.system.Os.stat(f.getPath()).st_rdev; rdev = (r >>> 8 & 0xfff) + ":" + ((r & 0xff) | (r >>> 12 & 0xfff00)); }
            catch (android.system.ErrnoException e) { continue; }
            boolean again = rdev.equals(seen.put(n, rdev));
            if (l.exists() && again) { any = true; continue; }
            l.delete();   // another device under the same name (plugged out and in)
            String[] d = device("/sys/dev/char/" + rdev + "/device/");
            boolean reader = d[1].equals(PAD) || d[1].equals(OTHER);
            if (!again) D.log("broker: input: " + n + " " + d[0] + ": " + d[1] + (reader ? ", for the reader" : ", not opened"));
            if (!reader || !f.canRead()) continue;
            try { android.system.Os.symlink(f.getPath(), l.getPath()); any = true; }
            catch (android.system.ErrnoException e) { D.log("broker: input: " + n + ": " + e); }
        }
        if (reads || !any) return;
        reads = true;
        try { D.hostLib("ahl_input", "Input: evdev reader"); nStart(); }
        catch (Throwable e) { D.log("broker: input: no reader: " + e); }
    }
    private static final String PAD = "game controller", OTHER = "switch, vibrator or sensor";
    /** Name and kind of an input device as the kernel describes it in sysfs (the node itself is not opened), sorted as
     *  udev's input_id does: pointers and touch devices (EV_REL, mouse or digitizer buttons, multitouch) and keyboards are
     *  the desktop's; game controllers (joystick, gamepad or trigger-happy buttons) and what Wayland does not pass on
     *  (switches, vibrators, sensors) are for the reader. Without sysfs: unknown, not opened. */
    static String[] device(String dir) {
        String name;
        java.util.BitSet ev, key, abs;
        try {
            name = "\"" + new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(dir + "name"))).trim() + "\"";
            ev = bits(dir + "capabilities/ev"); key = bits(dir + "capabilities/key"); abs = bits(dir + "capabilities/abs");
        } catch (java.io.IOException | RuntimeException e) { return new String[] {"?", "unknown (" + e + ")"}; }
        if (ev.get(2) || any(key, 0x110, 0x118) || any(key, 0x140, 0x150) || abs.get(0x35)) return new String[] {name, "the desktop's pointer"};
        if (any(key, 0x120, 0x140) || any(key, 0x2c0, 0x2e8)) return new String[] {name, PAD};
        return new String[] {name, key.isEmpty() ? OTHER : "the desktop's keyboard"};
    }
    /** A sysfs bitmap: hex words of the kernel's long, the highest first. */
    private static java.util.BitSet bits(String f) throws java.io.IOException {
        String[] w = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(f))).trim().split("\\s+");
        long[] l = new long[w.length];
        for (int i = 0; i < w.length; i++) l[w.length - 1 - i] = Long.parseUnsignedLong(w[i], 16);
        return java.util.BitSet.valueOf(l);
    }
    private static boolean any(java.util.BitSet b, int from, int to) { int i = b.nextSetBit(from); return i >= 0 && i < to; }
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
    static native Object[] nSensors(int deviceId);
    static native boolean nEnableSensor(int deviceId, int type, int samplingPeriodUs, int maxBatchReportLatencyUs);
    static native void nDisableSensor(int deviceId, int type);
    static native void nFlushSensor(int deviceId, int type);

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
        try { return deliver(injected(e, 0), uid, mode != 0); } finally { Binder.restoreCallingIdentity(id); }
    }
    /**
     * InputDispatcher.injectInputEvent: an injected event comes from the virtual keyboard's device id (VIRTUAL_KEYBOARD_ID;
     * no input filter here whose events keep theirs), with the flags given (FLAG_IS_ACCESSIBILITY_EVENT for accessibility's).
     */
    static InputEvent injected(InputEvent e, int flags) {
        if (e instanceof KeyEvent) {
            KeyEvent k = (KeyEvent) e;
            KeyEvent r = new KeyEvent(k.getDownTime(), k.getEventTime(), k.getAction(), k.getKeyCode(), k.getRepeatCount(), k.getMetaState(),
                    android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, k.getScanCode(), k.getFlags() | flags, k.getSource());
            r.setDisplayId(k.getDisplayId());
            return r;
        }
        MotionEvent m = (MotionEvent) e;
        int n = m.getPointerCount();
        MotionEvent.PointerProperties[] p = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] c = new MotionEvent.PointerCoords[n];
        for (int i = 0; i < n; i++) {
            p[i] = new MotionEvent.PointerProperties(); m.getPointerProperties(i, p[i]);
            c[i] = new MotionEvent.PointerCoords(); m.getPointerCoords(i, c[i]);
        }
        return MotionEvent.obtain(m.getDownTime(), m.getEventTime(), m.getAction(), n, p, c, m.getMetaState(), m.getButtonState(),
                m.getXPrecision(), m.getYPrecision(), android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, m.getEdgeFlags(), m.getSource(),
                m.getDisplayId(), m.getFlags() | flags);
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
    /** InputManagerService.setPointerIcon for a window under the pointer: apps set theirs in their window layer (the desktop's
     *  cursor); the broker's system windows (SystemWindows) are shown by an app, whose cursor stays: not applied */
    public boolean setPointerIcon(android.view.PointerIcon icon, int displayId, int deviceId, int pointerId, IBinder inputToken) { return false; }
    public String getVelocityTrackerStrategy() { return null; }

    // ---- vibrators, lights, battery of a device (Vibrations); a device is there only when the reader is (natives)
    public void vibrate(int device, android.os.VibrationEffect e, IBinder token) { Broker.who("input.vibrate"); if (getInputDevice(device) != null) Vibrations.vibrate(device, e, token); }
    public void vibrateCombined(int device, android.os.CombinedVibration v, IBinder token) { Broker.who("input.vibrateCombined"); if (getInputDevice(device) != null) Vibrations.vibrateCombined(device, v, token); }
    public void cancelVibrate(int device, IBinder token) { Vibrations.cancel(device, token); }
    /** InputManagerService's sensors of input devices (a game controller's motion sensors, InputReader's SensorInputMapper):
     *  the list, enabling and the events to one listener per process */
    public android.hardware.input.InputSensorInfo[] getSensorList(int device) {
        if (getInputDevice(device) == null) return new android.hardware.input.InputSensorInfo[0];
        Object[] r = nSensors(device);
        String[] s = (String[]) r[0]; int[] i = (int[]) r[1]; float[] f = (float[]) r[2];
        android.hardware.input.InputSensorInfo[] l = new android.hardware.input.InputSensorInfo[s.length / 3];
        for (int k = 0; k < l.length; k++)
            l[k] = new android.hardware.input.InputSensorInfo(s[3 * k], s[3 * k + 1], i[8 * k], 0, i[8 * k + 1], f[3 * k], f[3 * k + 1], f[3 * k + 2],
                    i[8 * k + 2], i[8 * k + 3], i[8 * k + 4], s[3 * k + 2], "", i[8 * k + 5], i[8 * k + 6], i[8 * k + 7]);
        return l;
    }
    public boolean enableSensor(int device, int type, int periodUs, int latencyUs) { return getInputDevice(device) != null && nEnableSensor(device, type, periodUs, latencyUs); }
    public void disableSensor(int device, int type) { if (getInputDevice(device) != null) nDisableSensor(device, type); }
    public boolean flushSensor(int device, int type) {
        if (getInputDevice(device) == null) return false;
        nFlushSensor(device, type);
        return true;   // InputDispatcher.flushSensor: the flush goes out with the next events
    }
    private static final java.util.Map<Integer, android.hardware.input.IInputSensorEventListener> SENSOR_LISTENERS = new java.util.concurrent.ConcurrentHashMap<>();
    public boolean registerSensorListener(android.hardware.input.IInputSensorEventListener l) {
        java.util.Objects.requireNonNull(l, "listener must not be null");
        int pid = Binder.getCallingPid();
        if (SENSOR_LISTENERS.putIfAbsent(pid, l) != null) return false;   // one per process
        try { l.asBinder().linkToDeath(() -> SENSOR_LISTENERS.remove(pid, l), 0); }
        catch (RemoteException e) { SENSOR_LISTENERS.remove(pid, l); throw new RuntimeException(e); }
        return true;
    }
    public void unregisterSensorListener(android.hardware.input.IInputSensorEventListener l) {
        java.util.Objects.requireNonNull(l, "listener must not be null");
        SENSOR_LISTENERS.values().removeIf(x -> x.asBinder() == l.asBinder());
    }
    /** reader thread (InputBridge notifySensor): to every listener, as notifySensorEvent */
    static void sensor(int device, int type, int accuracy, long timestamp, float[] values) {
        for (android.hardware.input.IInputSensorEventListener l : SENSOR_LISTENERS.values())
            try { l.onInputSensorChanged(device, type, accuracy, timestamp, values); } catch (RemoteException e) { /* gone */ }
    }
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

    // ---- from libahl_input (reader thread)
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
