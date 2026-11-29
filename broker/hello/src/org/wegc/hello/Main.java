package org.wegc.hello;

import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Process;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Test app for the broker smoke test: logs its lifecycle and the broker's permission answers; a small window
 *  (label, text field, button) for the windowed test (broker/gui.sh). */
public class Main extends Activity {
    static void log(String s) { System.err.println("HELLO " + s); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        log("onCreate " + getPackageName() + " uid " + Process.myUid() + " pid " + Process.myPid() + " app " + getApplication());
        if (getIntent().getBooleanExtra("org.wegc.headless", false)) return;   // broker smoke test without a desktop
        setTitle("Hello Weg C");
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        final TextView label = new TextView(this);
        label.setText("Hello from the broker");
        label.setTextSize(24);
        EditText edit = new EditText(this);
        edit.setHint("Type here");
        edit.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable e) { log("text \"" + e + "\""); }
        });
        Button button = new Button(this);
        button.setText("Press me");
        final int[] n = {0};
        button.setOnClickListener(v -> { n[0]++; label.setText("Pressed " + n[0]); log("click " + n[0]); });
        l.addView(label); l.addView(edit); l.addView(button);
        setContentView(l);
    }

    interface Probe { Object get() throws Exception; }
    void probe(String what, Probe p) {
        String r;
        try { Object o = p.get(); r = String.valueOf(o instanceof int[] ? java.util.Arrays.toString((int[]) o) : o); }
        catch (Throwable e) { r = e.getClass().getSimpleName(); }
        log("service " + what + " = " + r);
    }
    /** Typical first calls of apps on system services (services without hardware must not make them fail). */
    void probeServices() {
        probe("uimode.getCurrentModeType", () -> ((android.app.UiModeManager) getSystemService(UI_MODE_SERVICE)).getCurrentModeType());
        probe("uimode.getNightMode", () -> ((android.app.UiModeManager) getSystemService(UI_MODE_SERVICE)).getNightMode());
        probe("vibrator.hasVibrator", () -> ((android.os.Vibrator) getSystemService(VIBRATOR_SERVICE)).hasVibrator());
        probe("vibrator.vibrate", () -> { ((android.os.Vibrator) getSystemService(VIBRATOR_SERVICE)).vibrate(android.os.VibrationEffect.createOneShot(20, 255)); return "ok"; });
        probe("vibrator_manager.getVibratorIds", () -> ((android.os.VibratorManager) getSystemService(VIBRATOR_MANAGER_SERVICE)).getVibratorIds());
        probe("connectivity.getActiveNetwork", () -> ((android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE)).getActiveNetwork());
        probe("connectivity.getActiveNetworkInfo", () -> ((android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE)).getActiveNetworkInfo());
        probe("connectivity.registerDefaultNetworkCallback", () -> { ((android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE))
                .registerDefaultNetworkCallback(new android.net.ConnectivityManager.NetworkCallback()); return "ok"; });
        probe("connectivity.isActiveNetworkMetered", () -> ((android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE)).isActiveNetworkMetered());
        probe("accessibility.isEnabled", () -> ((android.view.accessibility.AccessibilityManager) getSystemService(ACCESSIBILITY_SERVICE)).isEnabled());
        probe("accessibility.isTouchExplorationEnabled", () -> ((android.view.accessibility.AccessibilityManager) getSystemService(ACCESSIBILITY_SERVICE)).isTouchExplorationEnabled());
        probe("autofill.isEnabled", () -> ((android.view.autofill.AutofillManager) getSystemService(android.view.autofill.AutofillManager.class)).isEnabled());
        probe("textservices", () -> getSystemService(TEXT_SERVICES_MANAGER_SERVICE));
        probe("content_capture", () -> getSystemService(android.view.contentcapture.ContentCaptureManager.class));
        probe("netstats", () -> getSystemService(NETWORK_STATS_SERVICE));
    }

    @Override protected void onStart() { super.onStart(); log("onStart"); }

    @Override protected void onResume() {
        super.onResume();
        for (String p : new String[] {"android.permission.CAMERA", "android.permission.RECORD_AUDIO", "android.permission.INTERNET"})
            log("checkSelfPermission(" + p + ") = " + (checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED ? "GRANTED" : "DENIED"));
        android.content.ContentResolver cr = getContentResolver();
        String w;
        try { android.provider.Settings.System.putInt(cr, android.provider.Settings.System.SCREEN_OFF_TIMEOUT, 1); w = "allowed"; }
        catch (SecurityException e) { w = "SecurityException"; }
        log("settings screen_off_timeout=" + android.provider.Settings.System.getString(cr, android.provider.Settings.System.SCREEN_OFF_TIMEOUT)
                + " window_animation_scale=" + android.provider.Settings.Global.getString(cr, android.provider.Settings.Global.WINDOW_ANIMATION_SCALE)
                + " android_id=" + (android.provider.Settings.Secure.getString(cr, android.provider.Settings.Secure.ANDROID_ID) != null ? "set" : "null")
                + " (" + android.provider.Settings.Secure.getString(cr, android.provider.Settings.Secure.ANDROID_ID) + ")"
                + " system write " + w);
        // a provider of another app (org.wegc.prov, own process and uid), started by the broker on demand
        android.net.Uri pu = android.net.Uri.parse("content://org.wegc.prov/answer");
        probe("provider getType", () -> cr.getType(pu));
        probe("provider query", () -> { try (android.database.Cursor c = cr.query(pu, null, null, null, null)) {
            return c != null && c.moveToFirst() ? c.getString(0) + "=" + c.getInt(1) + " caller " + c.getInt(2) : "none"; } });
        probe("provider call", () -> { Bundle r = cr.call(android.net.Uri.parse("content://org.wegc.prov"), "ping", "x", null);
            return r != null ? r.getString("reply") : null; });
        log("own pid " + android.os.Process.myPid() + " uid " + android.os.Process.myUid() + " processes visible "
                + new java.io.File("/proc").list((d, n) -> n.matches("[0-9]+")).length);
        // latency: call() on a provider in the broker (settings, one hop) and on the other app's (forwarded, two hops)
        try (android.content.ContentProviderClient sc = cr.acquireContentProviderClient("settings");
             android.content.ContentProviderClient pc = cr.acquireContentProviderClient("org.wegc.prov")) {
            for (int round = 0; round < 2; round++) {   // round 0 warms up
                long t0 = System.nanoTime();
                for (int i = 0; i < 500; i++) sc.call("GET_system", "screen_off_timeout", null);
                long t1 = System.nanoTime();
                for (int i = 0; i < 500; i++) pc.call("ping", "x", null);
                long t2 = System.nanoTime();
                if (round == 1) log("latency call us: broker " + (t1 - t0) / 500000 + "." + (t1 - t0) / 50000 % 10
                        + " forwarded " + (t2 - t1) / 500000 + "." + (t2 - t1) / 50000 % 10);
            }
        } catch (Exception e) { log("latency: " + e); }
        try { cr.query(android.net.Uri.parse("content://org.wegc.prov.private/x"), null, null, null, null); log("provider private: opened (unexpected)"); }
        catch (SecurityException e) { log("provider private: SecurityException"); }
        probeServices();
        log("onResume wall " + System.currentTimeMillis());
    }
}
