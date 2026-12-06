package io.github.jimbambuli.ahl.hwtest;

import android.location.*;

/** LocationManager. */
final class Place {
    static void start(Main m) {
        LocationManager lm = m.getSystemService(LocationManager.class);
        Main.log("location enabled " + lm.isLocationEnabled() + " providers " + lm.getAllProviders() + " enabled " + lm.getProviders(true)
                + " feature " + m.getPackageManager().hasSystemFeature("android.hardware.location"));
        m.registerReceiver(new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, android.content.Intent i) {
                Main.log("location mode changed: enabled " + lm.isLocationEnabled() + " network " + lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER));
                try { Wifi.results(m.getSystemService(android.net.wifi.WifiManager.class), "mode changed"); } catch (RuntimeException e) { Main.log("wifi " + e); }
            }
        }, new android.content.IntentFilter(LocationManager.MODE_CHANGED_ACTION));
        try {
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 0, 0, l -> {
                Main.log(String.format("location %s %.5f %.5f accuracy %.0f altitude %b", l.getProvider(), l.getLatitude(), l.getLongitude(), l.getAccuracy(), l.hasAltitude()));
                Location last = lm.getLastKnownLocation(LocationManager.FUSED_PROVIDER);
                if (last != null) Main.log(String.format("location last fused %.5f", last.getLatitude()));
            });
            lm.getCurrentLocation(LocationManager.FUSED_PROVIDER, null, m.getMainExecutor(), l -> Main.log("location current " + (l == null ? null : l.getProvider())));
        } catch (SecurityException e) { Main.log("location denied " + e.getMessage()); }
        try { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0, 0, l -> {}); Main.log("location gps accepted"); }
        catch (IllegalArgumentException | SecurityException e) { Main.log("location gps " + e); }
    }
}
