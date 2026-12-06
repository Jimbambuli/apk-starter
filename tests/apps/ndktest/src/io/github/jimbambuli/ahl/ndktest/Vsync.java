package io.github.jimbambuli.ahl.ndktest;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.view.Choreographer;
import android.view.View;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;

/** The display's vsync: Java's Choreographer on the main thread (a view that draws every frame) and on a thread of its own, the
 *  NDK's on a native thread; frame times against the refresh rate, how regular the wake-ups are, CPU time when nobody waits. */
final class Vsync {
    static final int N = 300;
    static native long[] frames(int n);   // frame time, wake-up, ... of n frames of AChoreographer; last: refresh period of its callback

    /** one line: period (median interval of the frame times), frames left out, deviation of the frame times from the grid and of the wake-ups (us) */
    static void report(String who, long[] frame, long[] wake, int n, double hz) {
        long[] d = new long[n - 1], w = new long[n - 1];
        for (int i = 1; i < n; i++) d[i - 1] = frame[i] - frame[i - 1];
        double p = 1e9 / hz;
        int left = 0;
        long[] off = new long[n - 1];
        for (int i = 0; i < n - 1; i++) {
            long k = Math.max(1, Math.round(d[i] / p));
            left += k - 1;
            off[i] = Math.abs(Math.round(d[i] - k * p));
            w[i] = Math.abs(Math.round(wake[i + 1] - wake[i] - k * p));
        }
        long[] s = d.clone(); Arrays.sort(s); Arrays.sort(off); Arrays.sort(w);
        Main.log(String.format("vsync %s: frames %d period %d left out %d; frame times off by median %.1f p95 %.1f max %.1f us, wake-ups by median %.1f p95 %.1f max %.1f us",
                who, n, s[s.length / 2], left, off[off.length / 2] / 1e3, off[off.length * 95 / 100] / 1e3, off[off.length - 1] / 1e3, w[w.length / 2] / 1e3, w[w.length * 95 / 100] / 1e3, w[w.length - 1] / 1e3));
    }

    static void java(String who, Handler h, double hz) throws InterruptedException {
        long[] frame = new long[N], wake = new long[N];
        CountDownLatch done = new CountDownLatch(1);
        h.post(() -> Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
            int n = -20;   // the first frames: until the animation is steady
            @Override public void doFrame(long t) {
                if (n >= 0) { wake[n] = System.nanoTime(); frame[n] = t; }
                if (++n < N) Choreographer.getInstance().postFrameCallback(this); else done.countDown();
            }
        }));
        done.await();
        report(who, frame, wake, N, hz);
    }

    /** part "draw": a view that draws every frame, for good */
    static void draw(Activity a) {
        a.runOnUiThread(() -> a.setContentView(new View(a) {
            int n;
            @Override protected void onDraw(Canvas c) {
                c.drawColor(n++ % 2 == 0 ? Color.WHITE : Color.LTGRAY);
                if (n % 120 == 0) Main.log("drawn " + n);
                invalidate();
            }
        }));
    }

    static void run(Activity a) throws Throwable {
        Handler main = new Handler(a.getMainLooper());
        boolean[] move = {true};
        int[] draws = {0};
        CountDownLatch shown = new CountDownLatch(1);
        main.post(() -> a.setContentView(new View(a) {
            @Override protected void onDraw(Canvas c) {
                c.drawColor(draws[0]++ % 2 == 0 ? Color.WHITE : Color.LTGRAY);
                shown.countDown();
                if (move[0]) invalidate();
            }
        }));
        shown.await();
        Thread.sleep(1000);
        double hz = a.getDisplay().getRefreshRate();
        Main.log("vsync display " + hz + " Hz mode " + a.getDisplay().getMode().getRefreshRate());
        long c0 = Process.getElapsedCpuTime(), t0 = System.nanoTime();
        int d0 = draws[0];
        java("main", main, hz);
        long c1 = Process.getElapsedCpuTime(), t1 = System.nanoTime();
        Main.log(String.format("vsync drawing: %.1f frames/s, cpu %.1f ms/s", (draws[0] - d0) * 1e9 / (t1 - t0), (c1 - c0) * 1e9 / (t1 - t0)));
        HandlerThread ht = new HandlerThread("frames"); ht.start();
        java("thread", new Handler(ht.getLooper()), hz);
        ht.quit();
        long[] r = frames(N);
        long[] frame = new long[N], wake = new long[N];
        for (int i = 0; i < N; i++) { frame[i] = r[2 * i]; wake[i] = r[2 * i + 1]; }
        report("native", frame, wake, N, hz);
        Main.log("vsync native refresh period " + r[2 * N]);
        main.post(() -> {
            // a busy main thread does not hold up the others
            long end = System.nanoTime() + 1_500_000_000L;
            while (System.nanoTime() < end) { }
        });
        Thread.sleep(200);
        r = frames(60);
        Main.log(String.format("vsync native, main thread busy: 60 frames in %.1f periods", (r[118] - r[0]) * hz / 1e9));
        move[0] = false;
        Thread.sleep(2000);
        c0 = Process.getElapsedCpuTime(); t0 = System.nanoTime();
        Thread.sleep(5000);
        c1 = Process.getElapsedCpuTime(); t1 = System.nanoTime();
        Main.log(String.format("vsync idle: cpu %.1f ms/s", (c1 - c0) * 1e9 / (t1 - t0)));
    }
}
