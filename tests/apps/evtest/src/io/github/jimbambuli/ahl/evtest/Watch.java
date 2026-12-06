package io.github.jimbambuli.ahl.evtest;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.IBinder;
import android.os.PowerManager;

/** Started service of the test app: registers the receivers for the system's broadcasts and keeps the process. */
public class Watch extends Service {
    static final String[] ACTIONS = {Intent.ACTION_TIME_TICK, Intent.ACTION_TIME_CHANGED, Intent.ACTION_DATE_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_BATTERY_CHANGED, Intent.ACTION_BATTERY_LOW, Intent.ACTION_BATTERY_OKAY, Intent.ACTION_POWER_CONNECTED,
            Intent.ACTION_POWER_DISCONNECTED, Intent.ACTION_DEVICE_STORAGE_LOW, Intent.ACTION_DEVICE_STORAGE_OK, Intent.ACTION_LOCALE_CHANGED,
            Intent.ACTION_CONFIGURATION_CHANGED, Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF, Intent.ACTION_USER_PRESENT};

    @Override public void onCreate() {
        PowerManager pm = getSystemService(PowerManager.class);
        Main.log("start zone " + java.util.TimeZone.getDefault().getID() + " interactive " + pm.isInteractive());
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent in) {
                String a = in.getAction(), more = "";
                if (Intent.ACTION_BATTERY_CHANGED.equals(a))
                    more = " level " + in.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) + " status " + in.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                            + " plugged " + in.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) + " present " + in.getBooleanExtra(BatteryManager.EXTRA_PRESENT, false)
                            + " low " + in.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false);
                if (Intent.ACTION_TIMEZONE_CHANGED.equals(a)) more = " extra " + in.getStringExtra(Intent.EXTRA_TIMEZONE) + " default " + java.util.TimeZone.getDefault().getID();
                if (Intent.ACTION_SCREEN_OFF.equals(a) || Intent.ACTION_SCREEN_ON.equals(a)) more = " interactive " + pm.isInteractive();
                if (Intent.ACTION_CONFIGURATION_CHANGED.equals(a)) more = " night " + ((getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_YES) != 0);
                Main.log("registered " + a + more + (isInitialStickyBroadcast() ? " sticky" : ""));
            }
        };
        IntentFilter f = new IntentFilter();
        for (String a : ACTIONS) f.addAction(a);
        registerReceiver(r, f);
        Main.log("ready");
    }
    @Override public int onStartCommand(Intent i, int flags, int id) { return START_STICKY; }
    @Override public IBinder onBind(Intent i) { return null; }
}
