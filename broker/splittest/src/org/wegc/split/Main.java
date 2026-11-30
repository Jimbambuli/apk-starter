package org.wegc.split;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.util.Arrays;
import java.util.TreeSet;

/** Shows its label (from the language split when the desktop speaks German) and logs it with its splits. */
public class Main extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        CharSequence label = getApplicationInfo().loadLabel(getPackageManager());
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(32);
        setContentView(t);
        Log.i("SPLIT", "SPLIT label " + label + " locale " + getResources().getConfiguration().getLocales()
                + " splits " + Arrays.toString(getApplicationInfo().splitNames));
        try { Log.i("SPLIT", "SPLIT code " + Class.forName("org.wegc.split.Extra").getMethod("hello").invoke(null)); }
        catch (ReflectiveOperationException e) { Log.i("SPLIT", "SPLIT code " + e); }
        code("app");
        for (String f : new String[] {"/data/app/org.wegc.split/oat/x86_64/x", "/data/app/org.wegc.split/x", "/run/wegc/boot/x"}) {
            try { new FileOutputStream(f).close(); Log.i("SPLIT", "SPLIT wrote " + f); } catch (IOException e) { Log.i("SPLIT", "SPLIT refused " + f + " " + e.getMessage()); }
        }
        bindService(new Intent(this, Iso.class), new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName n, IBinder s) { }
            @Override public void onServiceDisconnected(ComponentName n) { }
        }, BIND_AUTO_CREATE);
    }

    /** Boot image and compiled code in this process (broker/dexopttest.sh). */
    static void code(String who) {
        TreeSet<String> l = new TreeSet<>();
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/self/maps"))) {
            for (String s; (s = r.readLine()) != null; ) {
                String[] w = s.split(" +", 6);
                if (w.length == 6 && w[5].matches(".*(boot(-framework)?\\.(art|oat)|/(base|split_[^/]*)\\.(odex|vdex))")) l.add(w[1].substring(0, 3) + " " + w[5].replaceAll(".*/", ""));
            }
        } catch (IOException e) { l.add(e.toString()); }
        Log.i("SPLIT", "SPLIT maps " + who + " " + l);
    }
}
