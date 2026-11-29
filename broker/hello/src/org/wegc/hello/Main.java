package org.wegc.hello;

import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Process;

/** Test app for the broker smoke test: logs its lifecycle and the broker's permission answers. */
public class Main extends Activity {
    static void log(String s) { System.err.println("HELLO " + s); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        log("onCreate " + getPackageName() + " uid " + Process.myUid() + " pid " + Process.myPid() + " app " + getApplication());
    }

    @Override protected void onStart() { super.onStart(); log("onStart"); }

    @Override protected void onResume() {
        super.onResume();
        for (String p : new String[] {"android.permission.CAMERA", "android.permission.RECORD_AUDIO", "android.permission.INTERNET"})
            log("checkSelfPermission(" + p + ") = " + (checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED ? "GRANTED" : "DENIED"));
        log("onResume wall " + System.currentTimeMillis());
    }
}
