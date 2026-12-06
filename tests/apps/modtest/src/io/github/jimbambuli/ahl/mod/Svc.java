package io.github.jimbambuli.ahl.mod;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;

public class Svc extends Service {
    /** A binder of another process handed over (Main.pass): its death has to come here as on a device. */
    static final int PASS = IBinder.FIRST_CALL_TRANSACTION + 1;
    /** "during": linked at once, the death comes as binderDied. "after": the binder was dead before it came: its obituary
     *  is here at once (isBinderAlive false), then linkToDeath says DEAD_OBJECT (DeadObjectException), as BpBinder after it. */
    static void passed(String tag, IBinder b) {
        // on a thread of its own: the binder thread that brought it is free for what comes next (the obituary)
        if (tag.equals("after")) new Thread(() -> {
            for (int i = 0; i < 40 && b.isBinderAlive(); i++) android.os.SystemClock.sleep(50);
            Main.log("pass after alive " + b.isBinderAlive());
            link(tag, b);
        }).start();
        else link(tag, b);
    }
    static void link(String tag, IBinder b) {
        try {
            b.linkToDeath(() -> Main.log("pass " + tag + " binderDied"), 0);
            Main.log("pass " + tag + " linked");
        } catch (android.os.RemoteException e) { Main.log("pass " + tag + " linkToDeath " + e.getClass().getSimpleName()); }
    }
    @Override public void onCreate() { Main.log(getPackageName() + " " + getClass().getSimpleName() + " onCreate pid " + Process.myPid()); }
    @Override public void onDestroy() { Main.log(getPackageName() + " " + getClass().getSimpleName() + " onDestroy"); }
    @Override public int onStartCommand(Intent i, int f, int id) { return START_NOT_STICKY; }
    @Override public IBinder onBind(Intent i) {
        return new Binder() {
            @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) {
                if (code == PASS) { passed(d.readString(), d.readStrongBinder()); return true; }
                Process.killProcess(Process.myPid());
                return true;
            }
        };
    }
}
