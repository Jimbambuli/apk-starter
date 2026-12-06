package io.github.jimbambuli.ahl.pim;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** EVENT_REMINDER of the calendar provider's alarm: logged, and Main.calwait is told. */
public class Reminder extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        Main.log("reminder " + i.getData() + " alarmTime " + i.getLongExtra(android.provider.CalendarContract.CalendarAlerts.ALARM_TIME, -1));
        Main.REMINDED.countDown();
    }
}
