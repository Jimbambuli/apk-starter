package io.github.jimbambuli.ahl.split;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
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
        try { Log.i("SPLIT", "SPLIT code " + Class.forName("io.github.jimbambuli.ahl.split.Extra").getMethod("hello").invoke(null)); }
        catch (ReflectiveOperationException e) { Log.i("SPLIT", "SPLIT code " + e); }
        libs("app");
        Log.i("SPLIT", "SPLIT files " + Arrays.toString(getApplicationInfo().sharedLibraryFiles) + " queried " + files(0) + " " + files(PackageManager.GET_SHARED_LIBRARY_FILES)
                + " system " + Arrays.asList(getPackageManager().getSystemSharedLibraryNames()).containsAll(Arrays.asList("org.apache.http.legacy", "android.test.base"))
                + " used by " + getPackageManager().getSharedLibraries(0).stream().filter(i -> i.getDependentPackages().stream().anyMatch(v -> v.getPackageName().equals(getPackageName())))
                .map(i -> i.getName()).sorted().collect(java.util.stream.Collectors.toList()));
        code("app");
        for (String f : new String[] {"/data/app/io.github.jimbambuli.ahl.split/oat/x86_64/x", "/data/app/io.github.jimbambuli.ahl.split/x", "/run/ahl/boot/x"}) {
            try { new FileOutputStream(f).close(); Log.i("SPLIT", "SPLIT wrote " + f); } catch (IOException e) { Log.i("SPLIT", "SPLIT refused " + f + " " + e.getMessage()); }
        }
        bindService(new Intent(this, Iso.class), new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName n, IBinder s) { }
            @Override public void onServiceDisconnected(ComponentName n) { }
        }, BIND_AUTO_CREATE);
    }

    /** What reaches its window: a key and the start of a touch (window coordinates). */
    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getAction() == KeyEvent.ACTION_DOWN) Log.i("SPLIT", "SPLIT key " + KeyEvent.keyCodeToString(e.getKeyCode()));
        return super.dispatchKeyEvent(e);
    }
    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) Log.i("SPLIT", "SPLIT touch " + Math.round(e.getX()) + " " + Math.round(e.getY()));
        return super.dispatchTouchEvent(e);
    }

    private String files(int flags) {
        try { return Arrays.toString(getPackageManager().getApplicationInfo(getPackageName(), flags).sharedLibraryFiles); }
        catch (PackageManager.NameNotFoundException e) { return e.toString(); }
    }

    /** Classes of shared libraries (and of a library's dependency) in this process. */
    static void libs(String who) {
        StringBuilder s = new StringBuilder();
        for (String c : new String[] {"org.apache.http.message.BasicNameValuePair", "android.test.InstrumentationTestRunner", "android.test.mock.MockContext", "junit.framework.TestCase"}) {
            try { s.append(Main.class.getClassLoader().loadClass(c).getClassLoader() == Main.class.getClassLoader() ? " own" : " lib"); }
            catch (ClassNotFoundException e) { s.append(" none"); }
        }
        Log.i("SPLIT", "SPLIT libs " + who + s);
    }

    /** Boot image and compiled code in this process. */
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
