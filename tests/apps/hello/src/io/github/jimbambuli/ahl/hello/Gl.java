package io.github.jimbambuli.ahl.hello;

import android.app.Activity;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/** GLSurfaceView test (SurfaceView content on its own surface, EGL10 + GLES20 of the framework): clears to a colour that
 *  changes per frame, reads back the centre pixel, logs the renderer and frames. */
public final class Gl extends Activity {
    GLSurfaceView view;
    String root;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        view = new GLSurfaceView(this);
        view.setEGLContextClientVersion(2);
        view.setRenderer(new GLSurfaceView.Renderer() {
            int frames;
            public void onSurfaceCreated(GL10 g, EGLConfig c) { Main.log("gl renderer " + GLES20.glGetString(GLES20.GL_RENDERER)); }
            public void onSurfaceChanged(GL10 g, int w, int h) { GLES20.glViewport(0, 0, w, h); Main.log("gl size " + w + "x" + h); }
            public void onDrawFrame(GL10 g) {
                frames++;
                GLES20.glClearColor(0f, (frames % 64) / 63f, 1f, 1f);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                if (frames == 30) {
                    java.nio.ByteBuffer px = java.nio.ByteBuffer.allocateDirect(4);
                    GLES20.glReadPixels(view.getWidth() / 2, view.getHeight() / 2, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px);
                    Main.log("gl frame 30 pixel " + (px.get(0) & 255) + "," + (px.get(1) & 255) + "," + (px.get(2) & 255));
                }
                // partly out of the window: that part is not shown, the window stays as it is
                if (frames == 40) view.post(() -> { root = view.getRootView().getWidth() + "x" + view.getRootView().getHeight(); view.setTranslationX(-40); view.setTranslationY(100); });
                if (frames == 160) view.post(() -> Main.log("gl moved window " + root + " then " + view.getRootView().getWidth() + "x" + view.getRootView().getHeight()));
            }
        });
        setContentView(view);
    }
    @Override protected void onPause() { super.onPause(); view.onPause(); }
    @Override protected void onResume() { super.onResume(); view.onResume(); }
}
