package io.github.jimbambuli.ahl.hwtest;

import android.app.Activity;
import android.content.res.Configuration;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener2;
import android.hardware.SensorManager;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.widget.TextView;

/** Hardware bridges as an app sees them (public SDK only): sensors, display rotation, and one class per further bridge.
 *  The steps that need a partner (hw.sh: fake services, turned output) are waited for by the log. */
public class Main extends Activity implements SensorEventListener2 {
    static void log(String s) { System.err.println("HW " + s); }
    static native String ndkStart();
    static native String ndkEvents();
    final Handler h = new Handler();
    SensorManager sm;
    final java.util.Map<Integer, String> seen = new java.util.HashMap<>();

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        TextView t = new TextView(this); t.setText("hardware test"); setContentView(t);
        sensors();
        display();
        for (Runnable r : new Runnable[] {() -> Place.start(this), () -> Wifi.start(this), () -> Media.start(this), () -> Usb.start(this), () -> Midi.start(this), Main::cas})
            try { r.run(); } catch (RuntimeException e) { log("FAILED " + android.util.Log.getStackTraceString(e)); }
    }

    /** MediaCas with the CAS HAL of base_vendor.mk: its ClearKey plugin (system id 0xF6D8), a session of it; an id no plugin has refused */
    static void cas() {
        android.media.MediaCas.PluginDescriptor[] p = android.media.MediaCas.enumeratePlugins();
        String plugins = p == null ? "null" : String.valueOf(p.length);
        if (p != null) for (android.media.MediaCas.PluginDescriptor d : p) plugins += String.format(" %x %s", d.getSystemId(), d.getName());
        String made, other;
        try (android.media.MediaCas c = new android.media.MediaCas(0xF6D8)) { made = "session " + (c.openSession() != null); }
        catch (Exception e) { made = e.getClass().getSimpleName(); }
        try { new android.media.MediaCas(0x1234).close(); other = "made"; } catch (android.media.MediaCasException.UnsupportedCasException e) { other = "UnsupportedCasException"; }
        log("cas plugins " + plugins + " supported " + android.media.MediaCas.isSystemIdSupported(0xF6D8) + " " + made + " other " + other);
    }

    void sensors() {
        sm = getSystemService(SensorManager.class);
        for (Sensor s : sm.getSensorList(Sensor.TYPE_ALL))
            log("sensor " + s.getType() + " " + s.getStringType() + " \"" + s.getName() + "\" range " + s.getMaximumRange() + " delay " + s.getMinDelay()
                    + ".." + s.getMaxDelay() + " mode " + s.getReportingMode() + " wakeup " + s.isWakeUpSensor());
        log("sensor gyroscope " + sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) + " feature accelerometer "
                + getPackageManager().hasSystemFeature("android.hardware.sensor.accelerometer") + " gyroscope "
                + getPackageManager().hasSystemFeature("android.hardware.sensor.gyroscope"));
        for (int type : new int[] {Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_LIGHT, Sensor.TYPE_PROXIMITY}) {
            Sensor s = sm.getDefaultSensor(type);
            log("register " + type + " " + (s != null && sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)));
        }
        log("flush " + sm.flush(this));
        try { System.loadLibrary("hwtest"); log("ndk " + ndkStart()); } catch (UnsatisfiedLinkError e) { log("ndk " + e); }
        h.postDelayed(() -> log("ndk " + ndkEvents()), 1500);
    }
    @Override public void onSensorChanged(SensorEvent e) {
        String v = e.values.length >= 3 ? String.format("%.2f %.2f %.2f", e.values[0], e.values[1], e.values[2]) : String.format("%.1f", e.values[0]);
        if (v.equals(seen.put(e.sensor.getType(), v))) return;
        log("event " + e.sensor.getType() + " " + v + " accuracy " + e.accuracy);
        if (e.sensor.getType() == Sensor.TYPE_PROXIMITY && e.values[0] == 0) { sm.unregisterListener(this); log("unregistered"); }
    }
    @Override public void onAccuracyChanged(Sensor s, int a) {}
    @Override public void onFlushCompleted(Sensor s) { log("flushed " + s.getType()); }

    void display() {
        log("display rotation " + getDisplay().getRotation() + " size " + getDisplay().getMode().getPhysicalWidth() + "x" + getDisplay().getMode().getPhysicalHeight());
        getSystemService(DisplayManager.class).registerDisplayListener(new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) {}
            @Override public void onDisplayRemoved(int id) {}
            @Override public void onDisplayChanged(int id) {
                log("display changed " + id + " rotation " + getDisplay().getRotation() + " size " + getDisplay().getMode().getPhysicalWidth() + "x" + getDisplay().getMode().getPhysicalHeight());
            }
        }, h);
    }
    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        log("configuration orientation " + c.orientation + " " + c.screenWidthDp + "x" + c.screenHeightDp);
    }
}
