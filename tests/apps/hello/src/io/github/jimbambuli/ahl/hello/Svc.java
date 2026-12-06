package io.github.jimbambuli.ahl.hello;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;

/** Bound service of io.github.jimbambuli.ahl.prov: its binder answers with the caller's uid and pid and its own pid. */
public class Svc extends Service {
    @Override public void onCreate() { System.err.println("SVC onCreate " + getPackageName()); }
    @Override public int onStartCommand(Intent in, int flags, int startId) {
        System.err.println("SVC onStartCommand " + startId + " " + in.getAction());
        stopSelf(startId);
        return START_NOT_STICKY;
    }
    @Override public void onDestroy() { System.err.println("SVC onDestroy"); }
    @Override public IBinder onBind(Intent in) {
        System.err.println("SVC onBind " + in.getAction());
        return new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (code != FIRST_CALL_TRANSACTION) return false;
                reply.writeString("uid " + getCallingUid() + " pid " + getCallingPid() + " (service pid " + android.os.Process.myPid() + ")");
                return true;
            }
        };
    }
}
