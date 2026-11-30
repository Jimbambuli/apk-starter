package org.wegc.hello;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Manifest receiver of org.wegc.prov: logs what it gets; in an ordered broadcast it sets the result data. */
public class Rcv extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent in) {
        System.err.println("RCV " + c.getPackageName() + " got " + in.getAction() + " ordered " + isOrderedBroadcast());
        if (isOrderedBroadcast()) setResultData("from " + c.getPackageName());
    }
}
