package io.github.jimbambuli.apkstarter;

import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.text.Collator;
import java.util.ArrayList;
import java.util.List;

/**
 * The list of widgets the installed apps offer. From the starter's menu: the chosen widget is bound to the starter's
 * host, configured with the provider's configuration activity if it has one, and opened in its window. As the system's
 * AppWidgetManager.ACTION_APPWIDGET_PICK (Settings AppWidgetPickActivity) for another host: the chosen provider is
 * bound to that host's EXTRA_APPWIDGET_ID, the caller gets RESULT_OK with it.
 */
public final class AddWidgetActivity extends AppCompatActivity {
    private static final int CONFIGURE = 1;
    private int id = AppWidgetManager.INVALID_APPWIDGET_ID;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setResult(RESULT_CANCELED);
        if (state != null) {   // recreated while the configuration activity is open
            id = state.getInt("id", id);
            return;
        }
        boolean pick = AppWidgetManager.ACTION_APPWIDGET_PICK.equals(getIntent().getAction());
        int picked = getIntent().getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID);
        if (pick && picked == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish();
            return;
        }
        AppWidgetManager m = AppWidgetManager.getInstance(this);
        PackageManager pm = getPackageManager();
        List<AppWidgetProviderInfo> all = new ArrayList<>(m.getInstalledProviders());
        Collator c = Collator.getInstance();
        all.sort((a, b) -> c.compare(a.loadLabel(pm), b.loadLabel(pm)));
        String[] names = new String[all.size()];
        for (int i = 0; i < names.length; i++) {
            AppWidgetProviderInfo p = all.get(i);
            CharSequence app = p.getActivityInfo().applicationInfo.loadLabel(pm);
            names[i] = p.loadLabel(pm) + (app.toString().equals(p.loadLabel(pm)) ? "" : " (" + app + ")");
        }
        MaterialAlertDialogBuilder d = new MaterialAlertDialogBuilder(this).setTitle(R.string.widget_add)
                .setOnCancelListener(x -> finish());
        if (names.length == 0) {
            d.setMessage(R.string.widget_none).setPositiveButton(android.R.string.ok, (x, w) -> finish());
        } else {
            d.setItems(names, (x, w) -> {
                if (pick) picked(picked, all.get(w));
                else add(all.get(w));
            });
        }
        d.show();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("id", id);
    }

    private void picked(int appWidgetId, AppWidgetProviderInfo p) {
        if (AppWidgetManager.getInstance(this).bindAppWidgetIdIfAllowed(appWidgetId, p.getProfile(), p.provider, null)) {
            setResult(RESULT_OK, new Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId));
        }
        finish();
    }

    private void add(AppWidgetProviderInfo p) {
        id = Widgets.host(this).allocateAppWidgetId();
        if (!AppWidgetManager.getInstance(this).bindAppWidgetIdIfAllowed(id, p.getProfile(), p.provider, null)) {
            Widgets.host(this).deleteAppWidgetId(id);
            finish();
            return;
        }
        if (p.configure != null && (p.widgetFeatures & AppWidgetProviderInfo.WIDGET_FEATURE_CONFIGURATION_OPTIONAL) == 0) {
            Widgets.host(this).startAppWidgetConfigureActivityForResult(this, id, 0, CONFIGURE, null);
            return;
        }
        Widgets.open(this, id);
        finish();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != CONFIGURE) return;
        if (result == RESULT_OK) Widgets.open(this, id);
        else Widgets.host(this).deleteAppWidgetId(id);   // the user backed out of the configuration
        finish();
    }
}
