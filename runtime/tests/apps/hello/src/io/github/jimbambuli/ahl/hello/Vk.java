package io.github.jimbambuli.ahl.hello;

import android.app.Activity;
import android.os.Bundle;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

/** Vulkan test: a SurfaceView whose window the native code (jni/hello_vk.c) renders 30 frames into. */
public final class Vk extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        SurfaceView v = new SurfaceView(this);
        v.getHolder().addCallback(new SurfaceHolder.Callback() {
            public void surfaceCreated(SurfaceHolder h) {
                new Thread(() -> Main.log(Native.vulkan(h.getSurface())), "vk").start();
            }
            public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { Main.log("vk surface " + w + "x" + hh); }
            public void surfaceDestroyed(SurfaceHolder h) {}
        });
        setContentView(v);
    }
}
