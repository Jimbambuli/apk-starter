package io.github.jimbambuli.ahl.evtest;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/**
 * Notification listener of the smoke test "events" (granted by the shell): once connected it posts a notification of
 * its own app, sees it posted, lists the active ones, asks for hints and the interruption filter, tries the privileged
 * calls (refused without a companion device) and cancels it again ("EV listener ..." lines).
 */
public class Listener extends NotificationListenerService {
    @Override public void onListenerConnected() {
        Main.log("listener connected");
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("ev", "Events", NotificationManager.IMPORTANCE_DEFAULT));
        nm.notify("t", 7, new Notification.Builder(this, "ev").setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("Ev title").build());
    }
    @Override public void onNotificationPosted(StatusBarNotification sbn, RankingMap ranking) {
        Ranking r = new Ranking();
        boolean ranked = ranking.getRanking(sbn.getKey(), r);
        Main.log("listener posted " + sbn.getKey() + " title " + sbn.getNotification().extras.getCharSequence(Notification.EXTRA_TITLE)
                + " ranked " + ranked + " channel " + (ranked ? r.getChannel().getId() : null) + " importance " + r.getImportance());
        StatusBarNotification[] all = getActiveNotifications();
        Main.log("listener active " + all.length + " first " + (all.length > 0 ? all[0].getId() : -1));
        requestListenerHints(HINT_HOST_DISABLE_EFFECTS);
        Main.log("listener hints " + getCurrentListenerHints());
        clearRequestedListenerHints();
        requestInterruptionFilter(INTERRUPTION_FILTER_PRIORITY);
        Main.log("listener filter " + getCurrentInterruptionFilter());
        requestInterruptionFilter(INTERRUPTION_FILTER_ALL);
        NotificationManager nm = getSystemService(NotificationManager.class);
        Main.log("listener matchesCallFilter " + nm.matchesCallFilter(android.net.Uri.parse("tel:123")));
        try { getNotificationChannels(getPackageName(), android.os.Process.myUserHandle()); Main.log("listener privileged allowed"); }
        catch (SecurityException e) { Main.log("listener privileged refused"); }
        setNotificationsShown(new String[] {sbn.getKey()});
        cancelNotification(sbn.getKey());
    }
    @Override public void onNotificationRemoved(StatusBarNotification sbn, RankingMap ranking, int reason) {
        Main.log("listener removed " + sbn.getId() + " reason " + reason + " active " + getActiveNotifications().length);
        android.app.StatusBarManager sb = getSystemService(android.app.StatusBarManager.class);
        sb.requestAddTileService(new android.content.ComponentName(this, Tile.class), "Ev", android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_dialog_info),
                getMainExecutor(), result -> Main.log("tile request " + result + " no status bar " + (result == android.app.StatusBarManager.TILE_ADD_REQUEST_ERROR_NO_STATUS_BAR_SERVICE)));
    }
}
