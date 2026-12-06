package io.github.jimbambuli.ahl.systest;

/** Receiver of the AlarmManager alarm of the system test. */
public class AlarmRcv extends android.content.BroadcastReceiver {
    @Override public void onReceive(android.content.Context c, android.content.Intent in) {
        Main.log("jobs alarm fired count " + in.getIntExtra(android.content.Intent.EXTRA_ALARM_COUNT, -1));
    }
}
