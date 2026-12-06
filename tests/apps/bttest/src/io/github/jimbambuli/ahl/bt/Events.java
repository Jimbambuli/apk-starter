package io.github.jimbambuli.ahl.bt;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Manifest receiver. */
public class Events extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        Main.log("manifest " + c.getPackageName() + " " + i.getAction() + " " + ((BluetoothDevice) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)).getAddress());
    }
}
