package io.github.jimbambuli.ahl.mod;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class Boot extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) { Main.log("manifest " + c.getPackageName() + " " + i.getAction()); }
}
