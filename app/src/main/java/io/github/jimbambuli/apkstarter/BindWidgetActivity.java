package io.github.jimbambuli.apkstarter;

import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.UserHandle;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * The system's AppWidgetManager.ACTION_APPWIDGET_BIND (Settings AllowBindAppWidgetActivity): a widget host without
 * BIND_APPWIDGET asks the user to let it create a widget of the given provider. On «Create» the widget is bound for
 * it (the starter holds BIND_APPWIDGET) and the caller gets RESULT_OK with EXTRA_APPWIDGET_ID.
 */
public final class BindWidgetActivity extends AppCompatActivity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setResult(RESULT_CANCELED);
        Intent in = getIntent();
        int id = in.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID);
        ComponentName provider = in.getParcelableExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, ComponentName.class);
        UserHandle profile = in.getParcelableExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER_PROFILE, UserHandle.class);
        Bundle options = in.getBundleExtra(AppWidgetManager.EXTRA_APPWIDGET_OPTIONS);
        String caller = getCallingPackage();
        CharSequence label;
        try {
            ApplicationInfo ai = getPackageManager().getApplicationInfo(caller == null ? "" : caller, 0);
            label = ai.loadLabel(getPackageManager());
        } catch (PackageManager.NameNotFoundException e) {
            label = null;
        }
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID || provider == null || label == null || state != null) {
            finish();   // as Settings: without the extras or a known caller nothing to ask
            return;
        }
        UserHandle user = profile != null ? profile : android.os.Process.myUserHandle();
        new MaterialAlertDialogBuilder(this)
                .setMessage(getString(R.string.widget_bind_q, label))
                .setPositiveButton(R.string.widget_bind_create, (d, w) -> {
                    if (AppWidgetManager.getInstance(this).bindAppWidgetIdIfAllowed(id, user, provider, options)) {
                        setResult(RESULT_OK, new Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id));
                    }
                    finish();
                })
                .setNegativeButton(android.R.string.cancel, (d, w) -> finish())
                .setOnCancelListener(d -> finish()).show();
    }
}
