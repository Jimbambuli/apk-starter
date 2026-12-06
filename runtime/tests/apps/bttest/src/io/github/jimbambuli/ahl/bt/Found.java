package io.github.jimbambuli.ahl.bt;

import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanResult;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import java.util.ArrayList;

/** Results of a scan with a PendingIntent. */
public class Found extends BroadcastReceiver {
    static boolean seen;
    @Override public void onReceive(Context c, Intent i) {
        ArrayList<ScanResult> l = i.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT);
        if (!seen && l != null) Main.log("pending scan pid " + android.os.Process.myPid() + " " + l.get(0).getDevice().getAddress() + " rssi " + l.get(0).getRssi());
        seen = true;
    }
}
