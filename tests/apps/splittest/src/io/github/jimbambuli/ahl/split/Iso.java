package io.github.jimbambuli.ahl.split;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;

/** Isolated process: what compiled code it has. */
public class Iso extends Service {
    @Override public IBinder onBind(Intent i) { Main.libs("iso"); Main.code("iso"); return new Binder(); }
}
