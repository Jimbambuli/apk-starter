package io.github.jimbambuli.ahl.gamepad;

import android.app.Activity;
import android.hardware.input.InputManager;
import android.hardware.lights.*;
import android.os.*;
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
    LightsManager.LightsSession session;   // kept: its finalizer closes it

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        TextView t = new TextView(this); t.setText("gamepad test"); setContentView(t);
        im = getSystemService(InputManager.class);
        im.registerInputDeviceListener(this, new Handler(getMainLooper()));
        for (int id : im.getInputDeviceIds()) describe("list", InputDevice.getDevice(id));
        for (int id : im.getInputDeviceIds()) if (InputDevice.getDevice(id) != null && InputDevice.getDevice(id).supportsSource(InputDevice.SOURCE_GAMEPAD)) outputs(InputDevice.getDevice(id));
        for (int id : im.getInputDeviceIds()) if (InputDevice.getDevice(id) != null) sensors(InputDevice.getDevice(id));
        Vibrator v = getSystemService(Vibrator.class);
        log("system vibrator " + v.hasVibrator() + " amplitude " + v.hasAmplitudeControl());
        v.vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE));
    }

    /** Rumble, lights and battery of a pad (API 31). */
    void outputs(InputDevice d) {
        VibratorManager vm = d.getVibratorManager();
        log("vibrators id " + d.getId() + " " + java.util.Arrays.toString(vm.getVibratorIds()) + " default " + d.getVibrator().hasVibrator() + " amplitude " + d.getVibrator().hasAmplitudeControl());
        d.getVibrator().vibrate(VibrationEffect.createOneShot(300, 128));
        LightsManager lm = d.getLightsManager();
        StringBuilder b = new StringBuilder();
        LightsManager.LightsSession s = session = lm.openSession();
        for (Light l : lm.getLights()) {
            b.append(" [").append(l.getName()).append(" type ").append(l.getType()).append(" rgb ").append(l.hasRgbControl()).append(']');
            s.requestLights(new LightsRequest.Builder().addLight(l, l.getType() == Light.LIGHT_TYPE_PLAYER_ID ? new LightState.Builder().setPlayerId(2).build()
                    : new LightState.Builder().setColor(0xffff8000).build()).build());
        }
        log("lights" + b);
        android.hardware.BatteryState bs = d.getBatteryState();
        log(String.format("battery present %b capacity %.2f status %d", bs.isPresent(), bs.getCapacity(), bs.getStatus()));
        new Handler().postDelayed(() -> {
            vm.vibrate(CombinedVibration.startParallel().addVibrator(0, VibrationEffect.createOneShot(200, 255)).addVibrator(1, VibrationEffect.createOneShot(200, 64)).combine());
            d.getVibrator().vibrate(VibrationEffect.createWaveform(new long[] {500, 100}, 0));   // repeats until cancelled
            new Handler().postDelayed(() -> { d.getVibrator().cancel(); log("cancelled"); }, 700);
        }, 600);
    }

    /** the motion sensors of a controller (InputDevice.getSensorManager): listed, the accelerometer's events */
    static void sensors(InputDevice d) {
        android.hardware.SensorManager sm = d.getSensorManager();
        for (android.hardware.Sensor s : sm.getSensorList(android.hardware.Sensor.TYPE_ALL)) {
            log("sensor id " + d.getId() + " \"" + s.getName() + "\" type " + s.getType());
            if (s.getType() != android.hardware.Sensor.TYPE_ACCELEROMETER) continue;
            log("sensor listening " + sm.registerListener(new android.hardware.SensorEventListener() {
                @Override public void onSensorChanged(android.hardware.SensorEvent e) { log(String.format("sensor event type %d x %.1f y %.1f z %.1f", e.sensor.getType(), e.values[0], e.values[1], e.values[2])); }
                @Override public void onAccuracyChanged(android.hardware.Sensor s, int a) {}
            }, s, android.hardware.SensorManager.SENSOR_DELAY_GAME));
        }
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

    @Override public void onInputDeviceAdded(int id) {  describe("added", InputDevice.getDevice(id)); }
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
