package org.wegc.gamepad;

import android.app.Activity;
import android.hardware.input.InputManager;
import android.os.Bundle;
import android.os.Handler;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.widget.TextView;

/** Input test app (public SDK only): device list, hotplug callbacks, gamepad key and joystick events as an app sees them. */
public class Main extends Activity implements InputManager.InputDeviceListener {
    static void log(String s) { System.err.println("PAD " + s); }
    static final int[] AXES = {MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ, MotionEvent.AXIS_RX,
            MotionEvent.AXIS_RY, MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y};
    InputManager im;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        TextView t = new TextView(this); t.setText("gamepad test"); setContentView(t);
        im = getSystemService(InputManager.class);
        im.registerInputDeviceListener(this, new Handler(getMainLooper()));
        for (int id : im.getInputDeviceIds()) describe("list", InputDevice.getDevice(id));
    }

    static void describe(String what, InputDevice d) {
        if (d == null) { log(what + " null"); return; }
        StringBuilder r = new StringBuilder();
        for (InputDevice.MotionRange m : d.getMotionRanges())
            if (m.getSource() == InputDevice.SOURCE_JOYSTICK)
                r.append(String.format(" %s[%.3f..%.3f flat %.4f fuzz %.4f]", MotionEvent.axisToString(m.getAxis()).substring(5), m.getMin(), m.getMax(), m.getFlat(), m.getFuzz()));
        int s = d.getSources();
        log(String.format("%s id %d \"%s\" %04x:%04x desc %s sources 0x%x gamepad=%b joystick=%b controller %d external %b kbdtype %d A=%b%s",
                what, d.getId(), d.getName(), d.getVendorId(), d.getProductId(), d.getDescriptor(), s,
                (s & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD, (s & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK,
                d.getControllerNumber(), d.isExternal(), d.getKeyboardType(), d.hasKeys(KeyEvent.KEYCODE_BUTTON_A)[0], r));
    }

    @Override public void onInputDeviceAdded(int id) { describe("added", InputDevice.getDevice(id)); }
    @Override public void onInputDeviceRemoved(int id) { log("removed id " + id); }
    @Override public void onInputDeviceChanged(int id) { log("changed id " + id); }

    void key(KeyEvent e) {
        log(String.format("key %s %s scan %d dev %d source 0x%x flags 0x%x meta 0x%x repeat %d",
                e.getAction() == KeyEvent.ACTION_DOWN ? "down" : "up", KeyEvent.keyCodeToString(e.getKeyCode()), e.getScanCode(),
                e.getDeviceId(), e.getSource(), e.getFlags(), e.getMetaState(), e.getRepeatCount()));
    }
    @Override public boolean onKeyDown(int code, KeyEvent e) { key(e); return true; }
    @Override public boolean onKeyUp(int code, KeyEvent e) { key(e); return true; }

    @Override public boolean onGenericMotionEvent(MotionEvent e) {
        StringBuilder a = new StringBuilder();
        for (int x : AXES) if (Math.abs(e.getAxisValue(x)) >= 0.0005f) a.append(String.format(" %s=%.3f", MotionEvent.axisToString(x).substring(5), e.getAxisValue(x)));
        log(String.format("motion %s dev %d source 0x%x%s", MotionEvent.actionToString(e.getActionMasked()), e.getDeviceId(), e.getSource(), a));
        return false;   // not consumed: ViewRootImpl's SyntheticJoystickHandler turns stick/HAT into DPAD keys, as on a device
    }
}
