package io.github.jimbambuli.apkstarter;

import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Bundle;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** As the system's package installer: asks for an app that may not install by itself (PackageInstaller
 *  ACTION_CONFIRM_INSTALL) or uninstall (ACTION_UNINSTALL_PACKAGE, ACTION_DELETE). An installer without
 *  INSTALL_PACKAGES is an unknown source: unless the user allowed it (the app op REQUEST_INSTALL_PACKAGES), the
 *  install is blocked first and the user can allow it in the settings (InstallRepository.handleUnknownSources). */
public final class ConfirmActivity extends AppCompatActivity {
    /** PackageInstaller.ACTION_CONFIRM_INSTALL (system API) */
    private static final String ACTION_CONFIRM_INSTALL = "android.content.pm.action.CONFIRM_INSTALL";
    private static final int REQUEST_TRUST_EXTERNAL_SOURCE = 1;
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private int sessionId;
    private Bundle session;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent i = getIntent();
        if (ACTION_CONFIRM_INSTALL.equals(i.getAction())) {
            int id = i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, 0);
            work.execute(() -> {
                Bundle s = new AppSettingsStore(getContentResolver()).session(id);
                runOnUiThread(() -> {
                    if (!isDestroyed()) install(id, s);     // relaunched: the new one asks
                });
            });
        } else if (i.getData() != null && "package".equals(i.getData().getScheme())) {
            uninstall(i.getData().getSchemeSpecificPart());
        } else {
            finish();
        }
    }

    private void install(int id, Bundle s) {
        if (s == null || isFinishing()) {
            finish();
            return;
        }
        String source = s.getString("installer");
        if (getPackageManager().checkPermission(android.Manifest.permission.INSTALL_PACKAGES, source)
                != PackageManager.PERMISSION_GRANTED && !UnknownSources.noteAllowed(this, source)) {
            sessionId = id;
            session = s;
            blocked(id, source);
            return;
        }
        confirm(id, s);
    }

    /** The source may not install unknown apps (ExternalSourcesBlockedDialog): to the settings, or cancel. */
    private void blocked(int id, String source) {
        MaterialAlertDialogBuilder d = new MaterialAlertDialogBuilder(this)
                .setTitle(label(source))
                .setMessage(R.string.untrusted_external_source_warning)
                .setPositiveButton(R.string.external_sources_settings, (x, w) -> {
                    try {
                        startActivityForResult(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                android.net.Uri.fromParts("package", source, null)), REQUEST_TRUST_EXTERNAL_SOURCE);
                    } catch (android.content.ActivityNotFoundException e) {   // no settings page in the system: not trusted
                        answer(id, false);
                    }
                })
                .setNegativeButton(android.R.string.cancel, (x, w) -> answer(id, false))
                .setOnCancelListener(x -> answer(id, false));
        try {
            d.setIcon(getPackageManager().getApplicationIcon(source));
        } catch (PackageManager.NameNotFoundException e) {
            // no icon
        }
        d.show();
    }

    /** Back from the settings (reattemptInstall): allowed now, the install question; else the install ends. */
    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != REQUEST_TRUST_EXTERNAL_SOURCE || session == null) return;
        if (UnknownSources.noteAllowed(this, session.getString("installer"))) confirm(sessionId, session);
        else answer(sessionId, false);
    }

    private void confirm(int id, Bundle s) {
        String installer = label(s.getString("installer")), version = s.getString("version");
        boolean update = label(s.getString("package")) != null;
        String app = s.getString("label");
        new MaterialAlertDialogBuilder(this)
                .setTitle(getString(update ? R.string.update_q : R.string.install_q, app))
                .setMessage(getString(R.string.install_from, installer == null ? getString(R.string.an_app) : installer,
                        version == null ? "" : version))
                .setPositiveButton(update ? R.string.update : R.string.install, (d, w) -> answer(id, true))
                .setNegativeButton(android.R.string.cancel, (d, w) -> answer(id, false))
                .setOnCancelListener(d -> answer(id, false)).show();
    }

    /** PackageInstaller.setPermissionsResult (hidden; INSTALL_PACKAGES). */
    private void answer(int id, boolean yes) {
        work.execute(() -> {
            try {
                PackageInstaller.class.getMethod("setPermissionsResult", int.class, boolean.class)
                        .invoke(getPackageManager().getPackageInstaller(), id, yes);
            } catch (ReflectiveOperationException e) {
                android.util.Log.e("ConfirmActivity", "session " + id, e);
            }
            runOnUiThread(this::finish);
        });
    }

    private void uninstall(String pkg) {
        String label = label(pkg);
        if (label == null) {
            finish();
            return;
        }
        MainActivity.askUninstall(this, pkg, label, this::finish);
    }

    private String label(String pkg) {
        try {
            return pkg == null ? null
                    : getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(pkg, 0)).toString();
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    @Override
    protected void onDestroy() {
        work.shutdown();
        super.onDestroy();
    }
}
