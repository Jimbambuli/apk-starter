package io.github.jimbambuli.ahl.permtest;

import android.app.Activity;
import android.content.res.Configuration;
import android.os.Bundle;
import android.widget.TextView;

/** Declares configChanges for size and density: gets onConfigurationChanged instead of a relaunch. */
public class Handles extends Activity {
    TextView t;
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Main.log("Handles create " + Main.cfg(getResources().getConfiguration()));
        t = new TextView(this); t.setText("Handles " + Main.cfg(getResources().getConfiguration()));
        setContentView(t);
    }
    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        Main.log("Handles configChanged " + Main.cfg(c));
        t.setText("Handles " + Main.cfg(c));
    }
    @Override protected void onDestroy() { super.onDestroy(); Main.log("Handles destroy"); }
}
