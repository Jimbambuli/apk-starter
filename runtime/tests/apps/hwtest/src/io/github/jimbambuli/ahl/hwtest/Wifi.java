package io.github.jimbambuli.ahl.hwtest;

import android.content.*;
import android.net.*;
import android.net.wifi.*;

/** WifiManager. */
final class Wifi {
    static void start(Main m) {
        WifiManager w = m.getSystemService(WifiManager.class);
        Main.log("wifi feature " + m.getPackageManager().hasSystemFeature("android.hardware.wifi") + " manager " + (w != null));
        if (w == null) return;
        m.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                Main.log("wifi " + i.getAction() + " updated " + i.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false));
                results(w, "after scan");
            }
        }, new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), Context.RECEIVER_EXPORTED);
        m.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) { Main.log("wifi state changed " + i.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1) + " enabled " + w.isWifiEnabled()); }
        }, new IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION));
        Main.log("wifi enabled " + w.isWifiEnabled() + " state " + w.getWifiState());
        WifiInfo i = w.getConnectionInfo();
        Main.log("wifi info ssid " + i.getSSID() + " bssid " + i.getBSSID() + " rssi " + i.getRssi() + " freq " + i.getFrequency() + " speed " + i.getLinkSpeed() + " mac " + i.getMacAddress());
        results(w, "start");
        Main.log("wifi startScan " + w.startScan());
        ConnectivityManager cm = m.getSystemService(ConnectivityManager.class);
        NetworkCapabilities nc = cm.getNetworkCapabilities(cm.getActiveNetwork());
        TransportInfo ti = nc == null ? null : nc.getTransportInfo();
        Main.log("wifi transport " + (ti instanceof WifiInfo ? ((WifiInfo) ti).getSSID() + " " + ((WifiInfo) ti).getRssi() : ti));
        DhcpInfo d = w.getDhcpInfo();
        Main.log("wifi dhcp " + (d == null ? null : android.text.format.Formatter.formatIpAddress(d.ipAddress)));
    }
    static void results(WifiManager w, String when) {
        try {
            StringBuilder b = new StringBuilder();
            for (ScanResult r : w.getScanResults()) b.append(" [").append(r.SSID).append(' ').append(r.BSSID).append(' ').append(r.level).append(' ').append(r.frequency).append(' ').append(r.capabilities).append(" width ").append(r.channelWidth).append(']');
            Main.log("wifi results " + when + ":" + b);
        } catch (SecurityException e) { Main.log("wifi results " + when + " denied " + e.getMessage()); }
    }
}
