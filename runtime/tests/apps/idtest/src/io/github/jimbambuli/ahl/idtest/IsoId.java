package io.github.jimbambuli.ahl.idtest;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;

/** An isolated process: its uid as each way of asking answers it, and who calls it. */
public class IsoId extends Service {
    @Override public IBinder onBind(Intent i) {
        return new Binder() {
            @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) {
                if (code != 1) return false;
                r.writeString("caller uid " + getCallingUid() + " pid " + getCallingPid() + ", own pid " + Process.myPid() + " " + N.describe(null));
                return true;
            }
        };
    }
}
