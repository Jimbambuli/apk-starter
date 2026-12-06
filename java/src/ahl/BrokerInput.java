package ahl;

import android.hardware.input.IInputDevicesChangedListener;
import android.hardware.input.IInputManager;
import android.os.IBinder;
import android.os.Parcel;
import android.view.InputDevice;
import android.view.InputEvent;

/**
 * The window layer's side of the broker's InputManagerService (broker/src/ahl/Input.java: EventHub + InputReader):
 * this process's "input" stand-in (A3.StandIn) lists the desktop's keyboard/pointer (Wayland, local) together with the
 * broker's devices (game controllers), and passes device changes on. While one of this process's windows has the
 * desktop's keyboard focus (WindowLayer.refocus), the broker sends this process the events of its devices; they go to
 * the focused window as InputDispatcher delivers them (ViewRootImpl.dispatchInputEvent).
 */
final class BrokerInput {
    static final int FOCUS = IBinder.LAST_CALL_TRANSACTION, EVENT = IBinder.FIRST_CALL_TRANSACTION;   // as Input.java
    static IBinder broker;
    static boolean focus, sent;

    static final android.os.Binder RECEIVER = new android.os.Binder() {
        @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) {
            if (code != EVENT) return false;
            InputEvent e = InputEvent.CREATOR.createFromParcel(d);
            if ((f & FLAG_ONEWAY) != 0) { WindowLayer.main.post(() -> dispatch(e)); return true; }
            // an injection that waits (WAIT_FOR_RESULT/FINISHED): answered once the window's ViewRootImpl has
            // processed it (its MSG_DISPATCH_INPUT_EVENT runs before what is posted after it), 0 without a window;
            // the dispatcher's timeout for injections is 10 s
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            boolean[] to = new boolean[1];
            WindowLayer.main.post(() -> { to[0] = dispatch(e); WindowLayer.main.post(done::countDown); });
            try { done.await(10, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException x) { }
            r.writeInt(to[0] ? 1 : 0);
            return true;
        }
    };

    static WindowLayer.Wnd touchTarget;   // the window of the current touch gesture (from its ACTION_DOWN)

    static boolean dispatch(InputEvent e) {
        WindowLayer.Wnd w = WindowLayer.focused;
        // touches (the shell's `input tap`): as InputDispatcher, to the window at the point in the focused task, in that
        // window's coordinates (the event's are the task's: its toplevel is the display stand-in), the whole gesture
        if (e instanceof android.view.MotionEvent && ((android.view.MotionEvent) e).isFromSource(InputDevice.SOURCE_CLASS_POINTER) && w != null) {
            android.view.MotionEvent m = (android.view.MotionEvent) e;
            if (m.getActionMasked() == android.view.MotionEvent.ACTION_DOWN || touchTarget == null) touchTarget = touched(w.task, m.getX(), m.getY());
            if (m.getActionMasked() == android.view.MotionEvent.ACTION_DOWN && touchTarget != null) outside(touchTarget, m.getX(), m.getY(), m.getEventTime());
            w = touchTarget;
            if (m.getActionMasked() == android.view.MotionEvent.ACTION_UP || m.getActionMasked() == android.view.MotionEvent.ACTION_CANCEL) touchTarget = null;
            if (w != null) m.offsetLocation(-w.frame.left, -w.frame.top);
        }
        A3.log("INPUT device " + e.getDeviceId() + " -> " + (w == null ? "no focused window" : w.name()) + ": " + e);
        if (w == null || w.vri == null) return false;
        if (e instanceof android.view.KeyEvent) WindowLayer.deliverKey(w, (android.view.KeyEvent) e); else w.vri.dispatchInputEvent(e);   // Escape: Back as fallback
        return true;
    }

    /** As InputDispatcher's outside targets of a down on w: the windows above it in its toplevel that watch outside touches
     *  (FLAG_WATCH_OUTSIDE_TOUCH) and do not hold the point get ACTION_OUTSIDE (a non-modal popup closes; the touch goes on to w). */
    static void outside(WindowLayer.Wnd w, float x, float y, long t) {
        java.util.ArrayList<WindowLayer.Wnd> all = WindowLayer.stack(w.task);
        for (int i = all.size() - 1; i > all.indexOf(w); i--) {
            WindowLayer.Wnd o = all.get(i);
            if (!o.visible || (o.attrs.flags & android.view.WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH) == 0 || o.frame.contains((int) x, (int) y)) continue;
            A3.log("INPUT outside " + o.name());
            WindowLayer.send(o, android.view.MotionEvent.ACTION_OUTSIDE, 0, 0, 0, 0, 0, t, t);
        }
    }

    /** The top-most touchable window of the task at x, y (task pixels), or a touch-modal focusable one above it (it gets the
     *  touches outside its frame too, as without FLAG_NOT_TOUCH_MODAL on Android). */
    static WindowLayer.Wnd touched(WindowLayer.Task t, float x, float y) {
        java.util.ArrayList<WindowLayer.Wnd> all = WindowLayer.stack(t);
        for (int i = all.size() - 1; i >= 0; i--) {
            WindowLayer.Wnd w = all.get(i);
            int f = w.attrs.flags;
            if (!w.visible || (f & android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0) continue;
            // touch-modal as InputDispatcher has it: neither NOT_TOUCH_MODAL nor NOT_FOCUSABLE
            if (w.frame.contains((int) x, (int) y) || (f & (android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)) == 0) return w;
        }
        return t.root;
    }

    /** ahl.D, after the broker connection: its "input" service. */
    static synchronized void connected(IBinder b) { broker = b; sync(); }

    /** WindowLayer.refocus: whether a window of this process has the keyboard focus. */
    static synchronized void focus(boolean has) { focus = has; sync(); }

    static void sync() {
        if (broker == null || sent == focus) return;
        Parcel p = Parcel.obtain(broker);   // RPC binder: a parcel made for that binder
        try { p.writeStrongBinder(RECEIVER); p.writeInt(focus ? 1 : 0); broker.transact(FOCUS, p, null, IBinder.FLAG_ONEWAY); sent = focus; }
        catch (android.os.RemoteException e) { A3.log("INPUT broker: " + e); }
        finally { p.recycle(); }
    }

    /** Calls about a device that go to the broker as they are. */
    static final java.util.Set<String> FORWARD = java.util.Set.of("vibrate", "vibrateCombined", "cancelVibrate", "getVibratorIds", "isVibrating",
            "registerVibratorStateListener", "unregisterVibratorStateListener", "getBatteryState", "registerBatteryListener", "unregisterBatteryListener",
            "getLights", "getLightState", "setLightStates", "openLightSession", "closeLightSession",
            // injection (Instrumentation.sendKeySync/sendPointerSync): the broker checks the instrumentation's source
            // and delivers to the focused window as it does for the shell
            "injectInputEvent", "injectInputEventToTarget",
            // sensors of the broker's devices (a game controller's motion sensors)
            "getSensorList", "enableSensor", "disableSensor", "flushSensor", "registerSensorListener", "unregisterSensorListener");

    static IInputManager im() { return broker == null ? null : IInputManager.Stub.asInterface(broker); }

    /** getInputDeviceIds: the local devices, then the broker's (its own virtual keyboard -1 is the local one here). */
    static int[] ids(int[] local) throws android.os.RemoteException {
        java.util.LinkedHashSet<Integer> a = new java.util.LinkedHashSet<>();
        for (int i : local) a.add(i);
        if (im() != null) for (int i : im().getInputDeviceIds()) a.add(i);
        int[] r = new int[a.size()]; int k = 0;
        for (int i : a) r[k++] = i;
        return r;
    }

    /** hasKeys of a broker device (deviceId -1, all devices: the broker's reader, which has its own virtual keyboard). */
    static Boolean hasKeys(Object[] a) throws android.os.RemoteException {
        return im() == null ? Boolean.FALSE : (Boolean) im().hasKeys((Integer) a[0], (Integer) a[1], (int[]) a[2], (boolean[]) a[3]);
    }

    static InputDevice device(int id) throws android.os.RemoteException { return im() == null ? null : im().getInputDevice(id); }

    /** registerInputDevicesChangedListener: the broker's (id, generation) pairs, the local devices in front. */
    static void register(IInputDevicesChangedListener app, java.util.function.Supplier<InputDevice[]> local) throws android.os.RemoteException {
        appListener = app; appLocal = local;
        if (im() == null) return;
        im().registerInputDevicesChangedListener(new IInputDevicesChangedListener.Stub() {
            @Override public void onInputDevicesChanged(int[] pairs) throws android.os.RemoteException { changed(pairs); }
        });
    }
    static IInputDevicesChangedListener appListener;
    static java.util.function.Supplier<InputDevice[]> appLocal;
    static int[] brokerPairs = new int[0];
    static synchronized void changed(int[] pairs) throws android.os.RemoteException {
        brokerPairs = pairs;
        java.util.List<Integer> a = new java.util.ArrayList<>();
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        for (InputDevice d : appLocal.get()) if (d != null) { a.add(d.getId()); a.add(d.getGeneration()); seen.add(d.getId()); }
        for (int i = 0; i < pairs.length; i += 2) if (seen.add(pairs[i])) { a.add(pairs[i]); a.add(pairs[i + 1]); }
        int[] r = new int[a.size()];
        for (int i = 0; i < r.length; i++) r[i] = a.get(i);
        appListener.onInputDevicesChanged(r);
    }
    /** A local device changed (the desktop's keyboard layout): the app's InputManagerGlobal sees its new generation. */
    static void localChanged() {
        if (appListener == null) return;
        try { changed(brokerPairs); } catch (android.os.RemoteException e) { throw e.rethrowAsRuntimeException(); }
    }
}
