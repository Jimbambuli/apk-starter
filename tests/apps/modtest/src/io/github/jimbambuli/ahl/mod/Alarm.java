package io.github.jimbambuli.ahl.mod;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class Alarm extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) { Main.log("alarm fired " + i.getAction() + " pid " + android.os.Process.myPid()); }
}
