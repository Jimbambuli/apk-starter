package io.github.jimbambuli.ahl.idtest;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Identity of the app's processes (tests/smoke/id.sh), log lines "ID ...": the uid as each way of asking answers it;
 * two processes of the app (who calls whom, a callback, a descriptor, the end of one); a session descriptor inherited
 * by a forked child and one handed to another process (SCM_RIGHTS), and what the broker sees of both; an isolated
 * process; the zygote's control connection taken by the app; the WebView renderer's crash and a new renderer.
 */
public class Main extends Activity {
    static void log(String s) { System.err.println("ID " + s); }

    @Override public void onCreate(Bundle s) {
        super.onCreate(s);
        android.widget.TextView v = new android.widget.TextView(this); v.setText("Identity"); setContentView(v);
        new Thread(this::run, "idtest").start();
    }

    void run() {
        try {
            log("uid app pid " + Process.myPid() + " " + N.describe(this));
            IBinder two = bind(Two.class);
            log("b2 main pid " + Process.myPid() + ", two: " + call(two, 1, null));
            Binder cb = new Binder() {
                @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) {
                    log("b2 callback from uid " + getCallingUid() + " pid " + getCallingPid());
                    r.writeInt(Process.myPid());
                    return true;
                }
            };
            log("b2 two: " + call(two, 2, p -> p.writeStrongBinder(cb)));
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            try (FileOutputStream o = new FileOutputStream(pipe[1].getFileDescriptor())) { o.write(("id-fd-" + Process.myPid()).getBytes(StandardCharsets.UTF_8)); }
            pipe[1].close();
            log("b2 fd two: " + call(two, 3, p -> p.writeFileDescriptor(pipe[0].getFileDescriptor())));
            pipe[0].close();

            String mine = N.sessions();
            log("session main " + mine);

            // the second process hands its session descriptors over, then ends
            String name = "ahl-idtest-" + Process.myPid();
            LocalServerSocket srv = new LocalServerSocket(name);
            log("scm two: " + call(two, 4, p -> p.writeString(name)));
            LocalSocket l = srv.accept();
            byte[] b = new byte[2048];
            int n = l.getInputStream().read(b);
            FileDescriptor[] got = l.getAncillaryFileDescriptors();
            int[] held = new int[got == null ? 0 : got.length];
            for (int k = 0; k < held.length; k++) held[k] = ParcelFileDescriptor.dup(got[k]).detachFd();
            log("scm got " + held.length + " descriptors from " + new String(b, 0, Math.max(n, 0), StandardCharsets.UTF_8));
            CountDownLatch dead = new CountDownLatch(1);
            two.linkToDeath(() -> { log("b2 two died: death notification"); dead.countDown(); }, 0);
            long t0 = System.nanoTime();
            log("b2 end call: " + timed(() -> call(two, 9, null)));
            log("b2 death notification " + (dead.await(10, TimeUnit.SECONDS) ? "after " + (System.nanoTime() - t0) / 1000000 + " ms" : "none in 10 s"));
            log("b2 call after its end: " + timed(() -> "answered " + call(two, 1, null)));
            Thread.sleep(2000);
            StringBuilder st = new StringBuilder();
            for (int fd : held) st.append(' ').append(fd).append('=').append(N.state(fd, 1000));
            log("scm after the connector's end:" + st);
            int child = N.fork();
            if (child == 0) { inChild("scm child", held, N.fds(mine)); }
            log("scm child " + child + " exit " + N.wait(child, 20000));

            // an isolated process
            log("iso: " + call(bind(IsoId.class), 1, null));

            // the zygote's control connection (fd 6 of the sandbox's pid 1, ZF1): what the app gets with it
            String yama = "?";
            try { yama = new String(java.nio.file.Files.readAllBytes(new java.io.File("/proc/sys/kernel/yama/ptrace_scope").toPath())).trim(); } catch (Exception e) { }
            int g = N.grab(1, 6);
            String what = "";
            try { if (g >= 0) what = " -> " + java.nio.file.Files.readSymbolicLink(new java.io.File("/proc/self/fd/" + g).toPath()); } catch (Exception e) { what = " " + e; }
            log("zf1 yama " + yama + " pidfd_getfd(1, 6) " + g + what);
            if (g >= 0) {
                int[] fds = {-1, -1};
                String[] cmd = {""};
                Thread rd = new Thread(() -> cmd[0] = N.recvCmd(g, 15000, fds));
                rd.start();
                bindAsync(IsoId2.class);
                rd.join(16000);
                log("zf1 read '" + cmd[0] + "' descriptors " + fds[0] + "," + fds[1]);
                if (fds[1] >= 0) log("zf1 connect to the isolated process' socket " + N.connectFd(fds[1]));
            }

            // the WebView renderer (an isolated process): it crashes, a new WebView gets a new one
            CountDownLatch web = new CountDownLatch(1);
            runOnUiThread(() -> web(1, web));
            log("web " + (web.await(90, TimeUnit.SECONDS) ? "done" : "FAILED not done in 90 s"));

            log("done");
            // a forked child calls with the session it inherited: refused there (as AOSP after fork), this process' stays
            child = N.fork();
            if (child == 0) { inChild("inherit child", null, null); }
            log("inherit child " + child + " exit " + N.wait(child, 20000));
            Thread.sleep(1000);
            try { log("inherit main afterwards memstate pid " + memPid()); } catch (Exception e) { log("inherit main afterwards " + e.getClass().getSimpleName()); }
        } catch (Throwable t) {
            log("FAILED " + t);
            log("done");
        }
    }

    /** In a forked child (one thread): with HELD over OWN (the descriptors of another session over its own), what the broker answers. */
    static void inChild(String what, int[] held, int[] own) {
        try {
            if (held != null) for (int k = 0; k < Math.min(held.length, own.length); k++) N.dup2(held[k], own[k]);
            log(what + " pid " + Process.myPid() + " memstate pid " + memPid());
        } catch (Throwable t) {
            log(what + " pid " + Process.myPid() + " " + t);
        }
        N.exit(0);
    }

    static int memPid() {
        ActivityManager.RunningAppProcessInfo i = new ActivityManager.RunningAppProcessInfo();
        ActivityManager.getMyMemoryState(i);
        return i.pid;
    }

    void web(int n, CountDownLatch done) {
        try {
            WebView w = new WebView(this);
            setContentView(w);
            w.setWebViewClient(new WebViewClient() {
                @Override public void onPageFinished(WebView v, String url) {
                    log("web page " + n + " finished");
                    if (n == 1) v.loadUrl("chrome://crash"); else done.countDown();
                }
                @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                    log("web renderer of page " + n + " gone, crashed " + d.didCrash());
                    setContentView(new android.widget.TextView(Main.this));
                    v.destroy();
                    if (n == 1) web(2, done); else done.countDown();
                    return true;
                }
            });
            w.loadData("<html><body>page " + n + "</body></html>", "text/html", null);
        } catch (Throwable t) {
            log("web FAILED " + t);
            done.countDown();
        }
    }

    IBinder bind(Class<?> c) throws InterruptedException {
        IBinder[] r = new IBinder[1];
        CountDownLatch l = new CountDownLatch(1);
        bindService(new Intent(this, c), new ServiceConnection() {
            public void onServiceConnected(ComponentName n, IBinder b) { r[0] = b; l.countDown(); }
            public void onServiceDisconnected(ComponentName n) { log("disconnected " + n.getShortClassName()); }
        }, Context.BIND_AUTO_CREATE);
        if (!l.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("no connection to " + c.getSimpleName());
        return r[0];
    }

    void bindAsync(Class<?> c) {
        bindService(new Intent(this, c), new ServiceConnection() {
            public void onServiceConnected(ComponentName n, IBinder b) { log("zf1 " + c.getSimpleName() + " connected"); }
            public void onServiceDisconnected(ComponentName n) { }
        }, Context.BIND_AUTO_CREATE);
    }

    /** C's result, or the exception it ended with, or that it did not end within 10 s */
    static String timed(java.util.concurrent.Callable<String> c) {
        java.util.concurrent.FutureTask<String> f = new java.util.concurrent.FutureTask<>(c);
        Thread t = new Thread(f);
        t.setDaemon(true);
        t.start();
        try { return f.get(10, TimeUnit.SECONDS); }
        catch (java.util.concurrent.TimeoutException e) { return "no answer in 10 s"; }
        catch (Exception e) { return (e.getCause() != null ? e.getCause() : e).getClass().getSimpleName(); }
    }

    static String call(IBinder b, int code, Consumer<Parcel> w) throws android.os.RemoteException {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            if (w != null) w.accept(d);
            b.transact(code, d, r, 0);
            return r.dataAvail() > 0 ? r.readString() : "";
        } finally { d.recycle(); r.recycle(); }
    }
}
