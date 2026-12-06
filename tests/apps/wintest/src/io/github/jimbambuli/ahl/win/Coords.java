package io.github.jimbambuli.ahl.win;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;

/** Coordinates an app sees under our header (W2d): a block and a SurfaceView at fixed places in the content; a second after
 *  the first frame their places in the window and on the screen, the window's insets and metrics, and what PixelCopy reads of
 *  the window, the SurfaceView and its Surface. A press on the block: the event's coordinates and raw coordinates. */
public class Coords extends Main {
    static final int MARK = 0xffcc6600, SURF = 0xff0066cc;
    View mark;
    SurfaceView surface;
    @Override void content() {
        FrameLayout f = new FrameLayout(this);
        f.setBackgroundColor(0xffffffff);
        mark = new View(this);
        mark.setBackgroundColor(MARK);
        mark.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() != MotionEvent.ACTION_DOWN) return true;
            int[] s = new int[2]; v.getLocationOnScreen(s);
            log(String.format(java.util.Locale.ROOT, "coords touch at %.0f,%.0f raw %.0f,%.0f block on screen %d,%d", e.getX(), e.getY(), e.getRawX(), e.getRawY(), s[0], s[1]));
            return true;
        });
        f.addView(mark, place(30, 20, 60, 40));
        surface = new SurfaceView(this);
        surface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) {}
            @Override public void surfaceChanged(SurfaceHolder h, int format, int w, int ht) {
                android.graphics.Canvas c = h.lockCanvas();
                c.drawColor(SURF);
                h.unlockCanvasAndPost(c);
            }
            @Override public void surfaceDestroyed(SurfaceHolder h) {}
        });
        f.addView(surface, place(30, 80, 100, 60));
        setContentView(f);
    }
    FrameLayout.LayoutParams place(int x, int y, int w, int h) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(dp(w), dp(h));
        p.leftMargin = dp(x); p.topMargin = dp(y);
        return p;
    }
    static String at(View v) {
        int[] w = new int[2], s = new int[2]; v.getLocationInWindow(w); v.getLocationOnScreen(s);
        return "in window " + w[0] + "," + w[1] + " on screen " + s[0] + "," + s[1] + " size " + v.getWidth() + "x" + v.getHeight();
    }
    boolean shown;
    @Override protected void onResume() {
        super.onResume();
        if (shown) return;
        shown = true;
        getWindow().getDecorView().postDelayed(this::report, 1000);
    }
    void report() {
        View d = getWindow().getDecorView();
        log("coords dp " + dp(1000));
        log("coords decor " + at(d));
        log("coords content " + at(findViewById(android.R.id.content)));
        log("coords block " + at(mark));
        log("coords surfaceview " + at(surface) + " frame " + surface.getHolder().getSurfaceFrame().toShortString());
        WindowInsets in = d.getRootWindowInsets();
        log("coords insets caption " + in.getInsets(WindowInsets.Type.captionBar()) + " visible " + in.isVisible(WindowInsets.Type.captionBar())
                + " systemBars " + in.getInsets(WindowInsets.Type.systemBars()));
        android.view.WindowManager wm = getWindowManager();
        android.view.WindowMetrics m = wm.getCurrentWindowMetrics();
        log("coords metrics current " + m.getBounds().toShortString() + " caption " + m.getWindowInsets().getInsets(WindowInsets.Type.captionBar())
                + " maximum " + wm.getMaximumWindowMetrics().getBounds().toShortString());
        android.graphics.Point p = new android.graphics.Point(); getDisplay().getRealSize(p);
        log("coords display real " + p.x + "x" + p.y);
        int[] b = new int[2]; mark.getLocationInWindow(b);
        int bx = b[0] + mark.getWidth() / 2, by = b[1] + mark.getHeight() / 2;
        Bitmap win = Bitmap.createBitmap(d.getWidth(), d.getHeight(), Bitmap.Config.ARGB_8888);
        PixelCopy.request(getWindow(), win, r -> {
            log("coords pixelcopy window " + r + " " + win.getWidth() + "x" + win.getHeight() + " block #" + Integer.toHexString(win.getPixel(bx, by))
                    + " above block #" + Integer.toHexString(win.getPixel(bx, Math.max(0, b[1] - dp(4)))));
            Bitmap sv = Bitmap.createBitmap(surface.getWidth(), surface.getHeight(), Bitmap.Config.ARGB_8888);
            PixelCopy.request(surface, sv, r2 -> {
                log("coords pixelcopy surfaceview " + r2 + " " + sv.getWidth() + "x" + sv.getHeight() + " centre #" + Integer.toHexString(sv.getPixel(sv.getWidth() / 2, sv.getHeight() / 2)));
                Bitmap s = Bitmap.createBitmap(surface.getWidth(), surface.getHeight(), Bitmap.Config.ARGB_8888);
                PixelCopy.request(surface.getHolder().getSurface(), s, r3 -> log("coords pixelcopy surface " + r3 + " centre #"
                        + Integer.toHexString(s.getPixel(s.getWidth() / 2, s.getHeight() / 2))), d.getHandler());
            }, d.getHandler());
        }, d.getHandler());
    }
}
