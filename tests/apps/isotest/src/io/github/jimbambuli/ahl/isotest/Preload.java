package io.github.jimbambuli.ahl.isotest;

import android.content.pm.ApplicationInfo;

/** android:zygotePreloadName */
public class Preload implements android.app.ZygotePreload {
    static String done = "no";
    @Override public void doPreload(ApplicationInfo a) { done = a.packageName + " uid " + android.os.Process.myUid(); System.loadLibrary("iso"); }
}
