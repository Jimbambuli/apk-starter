package io.github.jimbambuli.ahl.systest;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

/**
 * Started service of the step "hold": the process has work while the test drives the network changes. A headless run
 * finishes its activity at once; without a started service the process is cached and may end at any time (as on a
 * device), and the callbacks of the network changes would have no receiver. Released when the default network is back
 * after it was lost (the last change of the smoke test), or after LIMIT_MS at the latest.
 */
public class Hold extends Service {
    static final long LIMIT_MS = 150000;
    static volatile Context app;

    static void start(Context c) {
        app = c;
        c.startService(new Intent(c, Hold.class));
        Thread t = new Thread(() -> { try { Thread.sleep(LIMIT_MS); } catch (InterruptedException e) { return; } release("limit"); }, "hold-limit");
        t.setDaemon(true);
        t.start();
    }

    static synchronized void release(String why) {
        Context c = app;
        if (c == null) return;
        app = null;
        c.stopService(new Intent(c, Hold.class));
        Main.log("hold released " + why);
    }

    @Override public int onStartCommand(Intent i, int flags, int id) { Main.log("hold started"); return START_NOT_STICKY; }
    @Override public IBinder onBind(Intent i) { return null; }
}
