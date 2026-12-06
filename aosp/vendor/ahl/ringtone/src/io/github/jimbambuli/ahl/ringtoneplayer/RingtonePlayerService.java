package io.github.jimbambuli.ahl.ringtoneplayer;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import com.android.systemui.media.RingtonePlayer;

/** Starts SystemUI's RingtonePlayer, which registers itself with the audio service; bound by the system while it runs. */
public final class RingtonePlayerService extends Service {
    private final IBinder mBinder = new Binder();

    @Override
    public void onCreate() {
        new RingtonePlayer(this).start();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return mBinder;
    }
}
