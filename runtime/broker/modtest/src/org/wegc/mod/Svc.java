package org.wegc.mod;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;

public class Svc extends Service {
    @Override public void onCreate() { Main.log(getPackageName() + " " + getClass().getSimpleName() + " onCreate pid " + Process.myPid()); }
    @Override public void onDestroy() { Main.log(getPackageName() + " " + getClass().getSimpleName() + " onDestroy"); }
    @Override public int onStartCommand(Intent i, int f, int id) { return START_NOT_STICKY; }
    @Override public IBinder onBind(Intent i) {
        return new Binder() {
            @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) { Process.killProcess(Process.myPid()); return true; }
        };
    }
}
