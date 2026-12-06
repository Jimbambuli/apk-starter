package io.github.jimbambuli.apkstarter;

import android.app.ActivityOptions;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.net.Uri;

/** The starter as the desktop's widget host (a launcher's role): every widget is a desktop window of its own
 *  (WidgetActivity, one task per widget). Widgets stay until their window is closed; those of an ended session are
 *  shown again when the starter starts. */
final class Widgets {
    /** the starter's AppWidgetHost id (one host, as a launcher has) */
    static final int HOST_ID = 1024;
    private static AppWidgetHost host;

    private Widgets() {
    }

    static synchronized AppWidgetHost host(Context c) {
        if (host == null) host = new AppWidgetHost(c.getApplicationContext(), HOST_ID);
        return host;
    }

    /** the window of widget id, sized to the provider's minimum (or its default size where it gives one) */
    static void open(Context c, int id) {
        AppWidgetProviderInfo info = AppWidgetManager.getInstance(c).getAppWidgetInfo(id);
        if (info == null) {
            host(c).deleteAppWidgetId(id);   // its provider is gone (uninstalled)
            return;
        }
        Intent i = new Intent(c, WidgetActivity.class).setData(Uri.parse("appwidget:" + id))
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        float dp = c.getResources().getDisplayMetrics().density;
        int w = info.targetCellWidth > 0 ? Math.max(info.minWidth, info.targetCellWidth * 80) : info.minWidth;   // 80 dp per cell, as a phone's grid
        int h = info.targetCellHeight > 0 ? Math.max(info.minHeight, info.targetCellHeight * 80) : info.minHeight;
        ActivityOptions o = ActivityOptions.makeBasic().setLaunchBounds(new Rect(0, 0, Math.round(Math.max(w, 40) * dp), Math.round(Math.max(h, 40) * dp)));
        c.startActivity(i, o.toBundle());
    }

    /** the widgets of an earlier session, each in its window again */
    static void restore(Context c) {
        for (int id : host(c).getAppWidgetIds()) {
            if (!WidgetActivity.isOpen(id)) open(c, id);
        }
    }
}
