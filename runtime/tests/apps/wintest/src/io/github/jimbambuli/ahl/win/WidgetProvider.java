package io.github.jimbambuli.ahl.win;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.widget.RemoteViews;
/** The widget (W3): its text "widget ID", a click on it comes back here as a broadcast and turns the text into "clicked". */
public class WidgetProvider extends AppWidgetProvider {
    static final String CLICK = "io.github.jimbambuli.ahl.win.WIDGET_CLICK";
    static RemoteViews views(Context c, int id, String text) {
        RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget);
        v.setTextViewText(R.id.widget_text, text);
        Intent i = new Intent(CLICK).setComponent(new ComponentName(c, WidgetProvider.class)).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id);
        v.setOnClickPendingIntent(R.id.widget_text, PendingIntent.getBroadcast(c, id, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        return v;
    }
    @Override public void onEnabled(Context c) { Main.log("widget enabled"); }
    @Override public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
        for (int id : ids) { Main.log("widget update " + id); m.updateAppWidget(id, views(c, id, "widget " + id)); }
    }
    @Override public void onAppWidgetOptionsChanged(Context c, AppWidgetManager m, int id, Bundle o) {
        Main.log("widget options " + o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) + "x" + o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT));
    }
    @Override public void onReceive(Context c, Intent i) {
        super.onReceive(c, i);
        if (!CLICK.equals(i.getAction())) return;
        int id = i.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 0);
        Main.log("widget clicked " + id);
        AppWidgetManager.getInstance(c).updateAppWidget(id, views(c, id, "clicked"));
    }
    @Override public void onDeleted(Context c, int[] ids) { Main.log("widget deleted " + ids.length); }
    @Override public void onDisabled(Context c) { Main.log("widget disabled"); }
}
