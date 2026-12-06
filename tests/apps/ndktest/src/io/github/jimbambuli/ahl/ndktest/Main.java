package io.github.jimbambuli.ahl.ndktest;

import android.app.Activity;
import android.os.Bundle;

/** Prints what is missing (tests/smoke/ndk.sh compares it with data/*-exceptions.txt); extra "url": the part to run. */
public class Main extends Activity {
    static void log(String s) { System.err.println("NDKT " + s); }

    static native String[] missing(String lib);   // names of a table library that the linker did not find; [0]: "N names" or the error
    static native long entry(java.lang.reflect.Method m);   // ArtMethod::data_ (the registered function)
    static native void unregistered();

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        String part = getIntent().getStringExtra("url");
        new Thread(() -> {
            try {
                System.loadLibrary("ndktest");
                if ("ndk".equals(part)) ndk();
                else if ("jni".equals(part)) Jni.run(this);
                else if ("services".equals(part)) Services.run(this);
                else if ("works".equals(part)) Works.run(this);
                else if ("vsync".equals(part)) Vsync.run(this);
                else if ("draw".equals(part)) { Vsync.draw(this); return; }
                log("done " + part);
            } catch (Throwable t) { t.printStackTrace(); log("FAILED " + part + " " + t); }
        }).start();
    }

    private void ndk() {
        java.io.File[] libs = new java.io.File(getApplicationInfo().nativeLibraryDir).listFiles();
        java.util.Arrays.sort(libs);
        for (java.io.File f : libs) {
            if (!f.getName().startsWith("libt_")) continue;
            String lib = f.getName().substring(5, f.getName().length() - 3);
            String[] m = missing(f.getPath());
            log("library " + lib + " " + m[0] + ", missing " + (m.length - 1));
            for (int i = 1; i < m.length; i++) log("missing " + lib + " " + m[i]);
        }
    }
}
