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
                + " system write " + w);
        log("onResume wall " + System.currentTimeMillis());
    }
}
