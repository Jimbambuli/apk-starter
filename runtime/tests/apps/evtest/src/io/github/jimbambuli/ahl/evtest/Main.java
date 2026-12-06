package io.github.jimbambuli.ahl.evtest;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * Test app of the smoke test "events" (system broadcasts): its service Watch registers receivers for the system's
 * broadcasts and logs what arrives ("EV ..." lines on stderr), with the state an app reads then (default time zone,
 * battery extras, interactive). Public SDK only; started without a desktop (headless) the activity only starts it.
 */
public class Main extends Activity {
    static void log(String s) { System.err.println("EV " + s); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        startService(new Intent(this, Watch.class));
        if (getIntent().getBooleanExtra("io.github.jimbambuli.ahl.headless", false)) finish();
    }
}
