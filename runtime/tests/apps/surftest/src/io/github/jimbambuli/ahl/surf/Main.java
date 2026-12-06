package io.github.jimbambuli.ahl.surf;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import android.view.PixelCopy;
import android.view.SurfaceControl;
import android.view.SurfaceControlViewHost;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;

import java.util.ArrayDeque;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeUnit;

/** Surfaces and layers between processes: of this app (:remote) and of another (io.github.jimbambuli.ahl.surf2). Results: lines "SURF ...". */
public final class Main extends Activity {
    static final int W = 120, H = 80;
    SurfaceView[] views = new SurfaceView[5];
    final Handler back = new Handler(thread("back").getLooper());

    static HandlerThread thread(String n) { HandlerThread t = new HandlerThread(n); t.start(); return t; }
    static void log(String s) { System.err.println("SURF " + s); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        FrameLayout f = new FrameLayout(this);
        f.setBackgroundColor(0xff202020);
        for (int i = 0; i < views.length; i++) {
            views[i] = new SurfaceView(this);
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(W, H);
            p.leftMargin = 10 + i % 2 * 200; p.topMargin = 10 + i / 2 * 150;
            views[i].setZOrderOnTop(i == 3);
            views[i].getHolder().setFormat(android.graphics.PixelFormat.RGBA_8888);
            f.addView(views[i], p);
        }
        final int[] left = {views.length};
        for (SurfaceView v : views) v.getHolder().addCallback(new SurfaceHolder.Callback() {
            public void surfaceCreated(SurfaceHolder h) { if (--left[0] == 0) new Thread(Main.this::test).start(); }
            public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { }
            public void surfaceDestroyed(SurfaceHolder h) { }
        });
        setContentView(f);
    }

    final class Peer implements ServiceConnection {
        final SynchronousQueue<Messenger> up = new SynchronousQueue<>();
        final SynchronousQueue<Bundle> replies = new SynchronousQueue<>();
        final Messenger in = new Messenger(new Handler(thread("peer").getLooper()) {
            @Override public void handleMessage(Message m) {
                m.getData().setClassLoader(Main.class.getClassLoader());
                try { replies.offer(m.getData(), 5, TimeUnit.SECONDS); } catch (InterruptedException e) { }
            }
        });
        Messenger to;
        Peer(String pkg) throws Exception {
            bindService(new Intent().setComponent(new ComponentName(pkg, "io.github.jimbambuli.ahl.surf.Draw")), this, Context.BIND_AUTO_CREATE);
            to = up.poll(20, TimeUnit.SECONDS);
            to.getBinder().linkToDeath(() -> log("died " + pkg), 0);
        }
        public void onServiceConnected(ComponentName n, IBinder b) { back.post(() -> { try { up.offer(new Messenger(b), 5, TimeUnit.SECONDS); } catch (InterruptedException e) { } }); }
        public void onServiceDisconnected(ComponentName n) { log("gone " + n.getPackageName()); }
        Bundle ask(int what, Object... kv) throws Exception {
            Message m = Message.obtain(null, what);
            Bundle d = new Bundle();
            for (int i = 0; i < kv.length; i += 2) {
                if (kv[i + 1] instanceof Integer) d.putInt((String) kv[i], (Integer) kv[i + 1]);
                else if (kv[i + 1] instanceof IBinder) d.putBinder((String) kv[i], (IBinder) kv[i + 1]);
                else d.putParcelable((String) kv[i], (android.os.Parcelable) kv[i + 1]);
            }
            m.setData(d);
            m.replyTo = in;
            to.send(m);
            if (what == Draw.VANISH) return null;
            Bundle r = replies.poll(20, TimeUnit.SECONDS);
            return r;
        }
        String result(int what, Object... kv) throws Exception { Bundle r = ask(what, kv); return r == null ? "FAILED no answer" : r.getString("result"); }
    }

    /** The colour in the middle of what the view's Surface shows. */
    String pixel(SurfaceView v) throws Exception {
        for (int i = 0; ; i++) {
            Bitmap b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
            SynchronousQueue<Integer> q = new SynchronousQueue<>();
            PixelCopy.request(v, b, r -> { try { q.offer(r, 5, TimeUnit.SECONDS); } catch (InterruptedException e) { } }, back);
            Integer r = q.poll(5, TimeUnit.SECONDS);
            if (r != null && r == PixelCopy.SUCCESS) return Integer.toHexString(b.getPixel(W / 2, H / 2));
            if (i == 10) return "error " + r;
            Thread.sleep(100);
        }
    }
    SurfaceControl layer(SurfaceView v, String name) {
        SurfaceControl sc = new SurfaceControl.Builder().setName(name).setParent(v.getSurfaceControl()).setHidden(false).build();
        new SurfaceControl.Transaction().setLayer(sc, 5).setVisibility(sc, true).apply();
        return sc;
    }
    /** How many new buffers are not zero: memory that other buffers (and textures) of this process had. */
    static String stale() {
        final int n = 100, s = 256;
        java.util.ArrayList<android.hardware.HardwareBuffer> l = new java.util.ArrayList<>();
        for (int i = 0; i < n; i++) l.add(Draw.buffer(s, s, 0xffaa5511));
        for (android.hardware.HardwareBuffer h : l) h.close();
        l.clear();
        System.gc(); System.runFinalization();
        Draw.textures(n, s);
        int not = 0;
        for (int i = 0; i < n; i++) {
            android.hardware.HardwareBuffer h = android.hardware.HardwareBuffer.create(s, s, android.hardware.HardwareBuffer.RGBA_8888, 1,
                    android.hardware.HardwareBuffer.USAGE_CPU_READ_OFTEN | android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | android.hardware.HardwareBuffer.USAGE_GPU_COLOR_OUTPUT);
            l.add(h);
            Bitmap b = Bitmap.wrapHardwareBuffer(h, null).copy(Bitmap.Config.ARGB_8888, false);
            int[] px = new int[s * s];
            b.getPixels(px, 0, s, 0, 0, s, s);
            for (int p : px) if (p != 0) { not++; break; }
        }
        for (android.hardware.HardwareBuffer h : l) h.close();
        return not + " of " + n;
    }

    /** Input and focus of the embedded views (the driver taps them and types when asked): what they got, whether the host window
     *  has the window focus. */
    void input(Peer own) throws Exception {
        SurfaceView v = views[3];
        int[] at = new int[2];
        v.getLocationInWindow(at);
        float dp = getResources().getDisplayMetrics().density;
        own.result(Draw.EVENTS);
        log("embed at " + Math.round((at[0] + v.getWidth() / 2f) / dp) + " " + Math.round((at[1] + v.getHeight() / 2f) / dp));
        log("embedded tap: " + until(own, "ACTION_UP", 30) + " host " + v.hasWindowFocus());
        // as CtsSurfaceControlTestCases testFocusable: the SurfaceView focused (SurfaceView.requestEmbeddedFocus(true)), then
        // not focusable (... false): the window focus goes back to the host; focused again: to the embedded window
        runOnUiThread(() -> { v.setFocusable(true); v.requestFocus(); });
        Thread.sleep(500);
        runOnUiThread(() -> v.setFocusable(false));
        log("focus back: " + until(own, "focus", 5) + " host " + v.hasWindowFocus());
        runOnUiThread(() -> { v.setFocusable(true); v.requestFocus(); });
        log("focus granted: " + until(own, "focus", 5) + " host " + v.hasWindowFocus());
        log("type now");
        log("keys: " + until(own, "key 30 up", 30));
    }
    /** The embedded view's events until one has WHAT (at most SECONDS), half a second after it. */
    String until(Peer own, String what, int seconds) throws Exception {
        StringBuilder all = new StringBuilder();
        for (int i = 0; i < seconds * 10 && all.indexOf(what) < 0; i++) { all.append(' ').append(own.result(Draw.EVENTS)); Thread.sleep(100); }
        Thread.sleep(500);
        return all.append(' ').append(own.result(Draw.EVENTS)).toString().replaceAll("\\s+", " ").trim();
    }

    /** The middle of the view in the window's own picture (UI thread: PixelCopy of the window sees only its Surface). */
    void test() {
        try {
            log("uid " + Process.myUid() + " pid " + Process.myPid());
            log("new buffers not zero: " + stale());
            Peer own = new Peer(getPackageName());
            log("canvas " + own.result(Draw.CANVAS, "surface", views[0].getHolder().getSurface(), "color", 0xff11aa33) + " pixel " + pixel(views[0]));
            log("gl " + own.result(Draw.GL, "surface", views[1].getHolder().getSurface(), "color", 0xff3344cc, "frames", 60) + " pixel " + pixel(views[1]));
            SurfaceControl a = layer(views[2], "own");
            log("layer " + own.result(Draw.LAYER, "layer", a, "color", 0xffcc5500));
            final SurfaceControlViewHost.SurfacePackage[] pkg = new SurfaceControlViewHost.SurfacePackage[1];
            Bundle e = own.ask(Draw.EMBED, "token", views[3].getHostToken(), "color", 0xff7722dd);
            pkg[0] = e == null ? null : e.getParcelable("package");
            log("embed " + (e == null ? "FAILED no answer" : e.getString("result")) + " package " + (pkg[0] != null));
            if (pkg[0] != null) runOnUiThread(() -> views[3].setChildSurfacePackage(pkg[0]));
            if (pkg[0] != null) {   // a SurfaceSyncGroup across processes (the window manager's group: the broker's)
                Thread.sleep(500);
                android.window.SurfaceSyncGroup g = new android.window.SurfaceSyncGroup("surf test");
                java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                SurfaceControl.Transaction t = new SurfaceControl.Transaction();   // applied with the group's: committed when it is
                t.addTransactionCommittedListener(Runnable::run, done::countDown);
                g.addTransaction(t);
                long t0 = android.os.SystemClock.uptimeMillis();
                boolean added = g.add(pkg[0], () -> { try { own.result(Draw.RECOLOR, "color", 0xff7733ee); } catch (Exception x) { log("FAILED recolor " + x); } });
                g.markSyncReady();
                boolean complete = done.await(5, TimeUnit.SECONDS);
                log("sync group added " + added + " complete " + complete + " in " + (android.os.SystemClock.uptimeMillis() - t0) + " ms");
            }
            Peer other = new Peer("io.github.jimbambuli.ahl.surf2");
            SurfaceControl b = layer(views[2], "other");
            new SurfaceControl.Transaction().setLayer(b, 6).setPosition(b, 64, 0).apply();
            log("other " + other.result(Draw.LAYER, "layer", b, "color", 0xff00bbaa));
            log("attack " + other.result(Draw.ATTACK, "layer", b));
            log("other canvas " + other.result(Draw.CANVAS, "surface", views[4].getHolder().getSurface(), "color", 0xffddcc11) + " pixel " + pixel(views[4]));
            Thread.sleep(1000);
            log("shown");
            Thread.sleep(3000);
            // the other goes while it has a Surface and a layer of ours
            try { other.ask(Draw.VANISH); } catch (Throwable t) { }
            Thread.sleep(2000);
            log("after " + own.result(Draw.LAYER, "layer", a, "color", 0xff445566) + " pixel " + pixel(views[0]));
            if (pkg[0] != null) input(own);
            log("done");
        } catch (Throwable t) { log("FAILED " + t); t.printStackTrace(); }
    }
}
