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
 * Not built: key repeat by the dispatcher, interceptKeyBeforeQueueing policy, vibrators, lights, batteries, sensors.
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

    /** Starts the reader (its own thread), once at broker start, if the sandbox has /dev/input (box.sh: WEGC_INPUT). */
    static Input start() {
        if (!new java.io.File("/dev/input").isDirectory()) { D.log("broker: input: no /dev/input, no input devices"); return I; }
        try { System.loadLibrary("wegc_input"); nStart(); }
        catch (Throwable e) { D.log("broker: input: no reader: " + e); }
        return I;
    }
    static native void nStart();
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
        return nHasKeys(deviceId, sourceMask, keyCodes, keyExists);
    }
    public void registerInputDevicesChangedListener(IInputDevicesChangedListener l) {
        if (l == null) throw new IllegalArgumentException("listener must not be null");
        listeners.add(l);
    }

    /** InputManagerService.injectInputEvent (the shell's `input`; INJECT_EVENTS: shell and system uids): to the
     *  focused window as the reader's events. The window's coordinates are the display's here (an app window is its
     *  own display stand-in). Modes are not waited for: delivery is oneway. */
    public boolean injectInputEvent(InputEvent e, int mode) {
        int u = Binder.getCallingUid();
        if (u != android.os.Process.SHELL_UID && u != android.os.Process.SYSTEM_UID && u != android.os.Process.ROOT_UID)
            throw new SecurityException("Injecting input events requires the caller (uid " + u + ") to have the INJECT_EVENTS permission.");
        deliver(e);
        return true;
    }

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
    static void deliver(InputEvent e) {
        int uid = WlFocus.focusedUid;
        IBinder b = uid < 0 ? null : receivers.get(uid);
        if (b == null) { D.log("broker: input: no focused app (uid " + uid + "), dropped " + e); return; }
        Parcel p = Parcel.obtain(b);   // RPC binder: a parcel made for that binder
        try { e.writeToParcel(p, 0); b.transact(EVENT, p, null, IBinder.FLAG_ONEWAY); }
        catch (RemoteException x) { receivers.remove(uid, b); D.log("broker: input: receiver gone: " + x); }
        finally { p.recycle(); }
    }
}
