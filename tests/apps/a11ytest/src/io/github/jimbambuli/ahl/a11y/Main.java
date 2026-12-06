package io.github.jimbambuli.ahl.a11y;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.os.Bundle;
import android.view.accessibility.AccessibilityManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** The window the service works on: a text and a button that counts its clicks; back finishes it. */
public class Main extends Activity {
    static void log(String s) { System.err.println("A11Y " + s); }
    private int clicks;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText("Hello a11y");
        t.setContentSensitivity(android.view.View.CONTENT_SENSITIVITY_SENSITIVE);   // ViewRootImpl tells the sensitive content protection
        l.addView(t);
        Button p = new Button(this);
        p.setText("Press me");
        p.setOnClickListener(v -> log("clicked " + ++clicks));
        l.addView(p, new LinearLayout.LayoutParams(400, 200));
        setContentView(l);
        AccessibilityManager am = getSystemService(AccessibilityManager.class);
        for (AccessibilityServiceInfo i : am.getInstalledAccessibilityServiceList())
            log("installed " + i.getId() + " capabilities " + i.getCapabilities());
        log("enabled " + am.isEnabled() + " services " + am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).size());
        am.addAccessibilityStateChangeListener(on -> log("state " + on + " services "
                + am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_GENERIC).size()));
    }
    @Override public void onBackPressed() { log("back"); super.onBackPressed(); }
}
