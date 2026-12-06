package io.github.jimbambuli.apkstarter;

import android.app.Activity;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.os.Bundle;
import android.util.SizeF;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** One widget in its own desktop window: the provider's views (AppWidgetHostView), the window's size reported to the
 *  provider as the widget's size. Closing the window removes the widget, as dragging it off a home screen does. */
public final class WidgetActivity extends Activity {
    private static final Set<Integer> OPEN = new HashSet<>();
    private int id;
    private AppWidgetHostView view;

    static synchronized boolean isOpen(int id) {
        return OPEN.contains(id);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        id = getIntent().getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID);
        AppWidgetProviderInfo info = AppWidgetManager.getInstance(this).getAppWidgetInfo(id);
        if (info == null) {
            finish();
            return;
        }
        synchronized (WidgetActivity.class) {
            OPEN.add(id);
        }
        Widgets.host(this).startListening();
        setTitle(info.loadLabel(getPackageManager()));
        view = Widgets.host(this).createView(this, id, info);
        view.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) {
                float dp = getResources().getDisplayMetrics().density;
                view.updateAppWidgetSize(new Bundle(), List.of(new SizeF((r - l) / dp, (b - t) / dp)));
            }
        });
        setContentView(view);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (view == null) return;
        boolean last;
        synchronized (WidgetActivity.class) {
            OPEN.remove(id);
            last = OPEN.isEmpty();
        }
        if (isFinishing() && !isChangingConfigurations()) Widgets.host(this).deleteAppWidgetId(id);
        if (last) Widgets.host(this).stopListening();
    }
}
