package io.github.jimbambuli.ahl.win;
import android.app.Activity;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.util.SizeF;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
/**
 * A widget host as a launcher is one (W3): finds this app's provider, allocates an id, binds it once the shell granted
 * binding (`appwidget grantbind`, as CTS does), runs the configuration activity, shows the widget, reports a size,
 * clicks it, then deletes it. Log "WINT widget ...".
 */
public class WidgetHost extends Activity {
    static final int HOST_ID = 7;
    AppWidgetHost host;
    AppWidgetManager mgr;
    AppWidgetProviderInfo info;
    AppWidgetHostView view;
    int id, tries;
    final Handler h = new Handler();

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        mgr = AppWidgetManager.getInstance(this);
        host = new AppWidgetHost(this, HOST_ID);
        host.startListening();
        ComponentName me = new ComponentName(this, WidgetProvider.class);
        for (AppWidgetProviderInfo i : mgr.getInstalledProviders()) if (i.provider.equals(me)) info = i;
        Main.log("widget feature " + getPackageManager().hasSystemFeature("android.software.app_widgets") + " provider "
                + (info == null ? "none" : info.minWidth + "x" + info.minHeight + " configure " + (info.configure != null)));
        if (info == null) return;
        id = host.allocateAppWidgetId();
        Main.log("widget bind allowed " + mgr.bindAppWidgetIdIfAllowed(id, me));
        h.postDelayed(this::bind, 500);
    }
    void bind() {
        if (!mgr.bindAppWidgetIdIfAllowed(id, info.provider)) {
            if (++tries < 120) h.postDelayed(this::bind, 500); else Main.log("widget never bound");
            return;
        }
        Main.log("widget bound ids " + mgr.getAppWidgetIds(info.provider).length + " host ids " + host.getAppWidgetIds().length);
        host.startAppWidgetConfigureActivityForResult(this, id, 0, 5, null);
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (request != 5) return;
        Main.log("widget configured " + (result == RESULT_OK));
        view = host.createView(this, id, mgr.getAppWidgetInfo(id));
        setContentView(view);
        h.postDelayed(this::shown, 2000);
    }
    static TextView text(View v) {
        if (v instanceof TextView) return (TextView) v;
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) { TextView t = text(((ViewGroup) v).getChildAt(i)); if (t != null) return t; }
        return null;
    }
    void shown() {
        TextView t = text(view);
        Main.log("widget shows " + (t == null ? null : t.getText()));
        Bundle o = new Bundle();
        view.updateAppWidgetSize(o, java.util.List.of(new SizeF(200, 100)));
        if (t != null) t.performClick();
        h.postDelayed(this::clicked, 2000);
    }
    void clicked() {
        TextView t = text(view);
        Main.log("widget shows " + (t == null ? null : t.getText()) + " after click");
        host.deleteAppWidgetId(id);
        h.postDelayed(() -> Main.log("widget ids after delete " + mgr.getAppWidgetIds(info.provider).length), 1000);
    }
    @Override protected void onDestroy() { host.stopListening(); super.onDestroy(); }
}
