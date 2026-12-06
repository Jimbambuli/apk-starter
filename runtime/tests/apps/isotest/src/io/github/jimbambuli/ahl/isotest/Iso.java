package io.github.jimbambuli.ahl.isotest;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;

/** An isolated service: "pid" answers its pid, "try" the results of Try.all. */
public class Iso extends android.app.Service {
    @Override public IBinder onBind(Intent i) {
        return new Messenger(new Handler(Looper.getMainLooper()) {
            @Override public void handleMessage(Message m) {
                Bundle r = new Bundle();
                r.putInt("pid", android.os.Process.myPid());
                r.putString("preload", Preload.done);
                if (m.what == 1) {
                    Bundle b = m.getData();
                    System.loadLibrary("iso");
                    try { r.putString("out", Try.all(b)); } catch (Throwable t) { r.putString("out", "FAILED " + t + "\n"); }
                }
                Message a = Message.obtain(null, m.what); a.setData(r);
                try { m.replyTo.send(a); } catch (android.os.RemoteException e) { }
            }
        }).getBinder();
    }
}
