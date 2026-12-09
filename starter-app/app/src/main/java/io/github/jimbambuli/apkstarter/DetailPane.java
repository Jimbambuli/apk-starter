package io.github.jimbambuli.apkstarter;

import android.app.ActivityManager;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.Settings;
import android.text.format.DateUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioGroup;
import android.widget.TextView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.divider.MaterialDivider;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.radiobutton.MaterialRadioButton;

import java.util.Map;

/** The details of one app: start, uninstall, facts, permissions, appearance, debug, data. */
final class DetailPane {
    private final MainActivity a;
    private final LinearLayout root;
    private LinearLayout into;      // where the helpers add
    private final float dp;

    DetailPane(MainActivity activity, LinearLayout root) {
        a = activity;
        this.root = into = root;
        dp = activity.getResources().getDisplayMetrics().density;
    }

    void show(Apps.App app) {
        root.removeAllViews();
        into = root;
        if (app == null) return;
        PackageInfo p = app.info();
        ApplicationInfo ai = p.applicationInfo;

        LinearLayout head = new LinearLayout(a);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(a);
        icon.setImageDrawable(app.icon());
        head.addView(icon, new LinearLayout.LayoutParams(px(64), px(64)));
        LinearLayout names = new LinearLayout(a);
        names.setOrientation(LinearLayout.VERTICAL);
        names.setPadding(px(16), 0, 0, 0);
        names.addView(text(app.label(), com.google.android.material.R.attr.textAppearanceHeadlineSmall));
        names.addView(secondary(app.pkg()));
        head.addView(names, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(head);

        LinearLayout buttons = new LinearLayout(a);
        buttons.setPadding(0, px(16), 0, px(8));
        MaterialButton start = new MaterialButton(a);
        start.setText(R.string.start);
        start.setOnClickListener(v -> start(app));
        buttons.addView(start);
        MaterialButton uninstall = new MaterialButton(a, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        uninstall.setText(R.string.uninstall);
        uninstall.setOnClickListener(v -> a.uninstall(app.pkg(), app.label()));
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(-2, -2);
        gap.setMarginStart(px(8));
        buttons.addView(uninstall, gap);
        root.addView(buttons);

        row(R.string.version, p.versionName + " (" + p.getLongVersionCode() + ")");
        row(R.string.target_sdk, String.valueOf(ai.targetSdkVersion));
        row(R.string.architecture, Apps.architecture(a, ai));
        row(R.string.installed, date(p.lastUpdateTime));
        boolean usage = Apps.usageAccess(a);
        row(R.string.last_started, !usage ? a.getString(R.string.unknown)
                : app.lastStarted() > 0 ? date(app.lastStarted()) : a.getString(R.string.never));
        TextView size = row(R.string.data_size, usage ? "…" : a.getString(R.string.unknown));
        if (usage) {
            a.work.execute(() -> {
                long bytes = Apps.dataBytes(a, app.pkg());
                a.ui.post(() -> size.setText(bytes < 0 ? a.getString(R.string.unknown) : Formatter.formatShortFileSize(a, bytes)));
            });
        } else {
            Intent settingsPage = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:" + a.getPackageName()));
            if (settingsPage.resolveActivity(a.getPackageManager()) != null) {      // no button without a page behind it
                MaterialButton grant = textButton(R.string.usage_access);
                grant.setOnClickListener(v -> a.openSystemPage(settingsPage));
                root.addView(grant);
            }
        }
        String status = a.getString(ai.enabled ? R.string.status_enabled : R.string.status_disabled);
        if ((ai.flags & ApplicationInfo.FLAG_STOPPED) != 0) status += ", " + a.getString(R.string.status_stopped);
        TextView state = row(R.string.status, status);

        // Permissions: Android keeps them (PermissionController); the switches show the state, changing opens the
        // system's page for the app
        section(R.string.permissions);
        LinearLayout permBox = new LinearLayout(a);
        permBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(permBox);
        a.work.execute(() -> {
            Map<String, Apps.Group> perms = Apps.permissions(a, app.pkg());
            a.ui.post(() -> permissions(permBox, app.pkg(), perms));
        });
        // an app that may ask to install apps: the system's "install unknown apps" for it (the starter installs anyway)
        if (UnknownSources.requests(p) && !app.pkg().equals(a.getPackageName()))
            toggle(R.string.install_other_apps, UnknownSources.allowed(a, ai.uid, app.pkg()),
                    on -> UnknownSources.set(a, ai.uid, app.pkg(), on));

        // what the system keeps for this app besides Android; nothing of it is shown where it does not exist
        LinearLayout own = new LinearLayout(a);
        own.setOrientation(LinearLayout.VERTICAL);
        root.addView(own);
        section(R.string.data);
        MaterialButton delete = new MaterialButton(a, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        delete.setText(R.string.delete_data);
        delete.setOnClickListener(v -> deleteData(app));
        root.addView(delete, new LinearLayout.LayoutParams(-2, -2));
        a.config.execute(() -> {
            AppSettings s = a.settings.get(app.pkg());
            if (s != null) {
                a.ui.post(() -> {
                    if (s.preparing()) state.setText(R.string.preparing);
                    LinearLayout page = into;
                    into = own;
                    settings(app, s);
                    into = page;
                });
            }
        });
    }

    private void settings(Apps.App app, AppSettings s) {
        if (s.menuEntry() != null) {
            label(R.string.menu_entry);
            MaterialButton entry = new MaterialButton(a, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
            entry.setText(s.menuEntry() ? R.string.menu_remove : R.string.menu_add);
            entry.setOnClickListener(v -> {
                entry.setEnabled(false);
                a.message(a.getString(R.string.menu_updating));
                a.config.execute(() -> {
                    Boolean now = a.settings.menu(app.pkg(), !s.menuEntry());
                    a.ui.post(() -> {
                        if (now == null) a.message(a.getString(R.string.menu_failed, app.label()));
                        show(app);
                    });
                });
            });
            into.addView(entry, new LinearLayout.LayoutParams(-2, -2));
        }
        section(R.string.appearance);   // as 0.9.5: the window bar, then the Android version
        label(R.string.window_bar);
        radio(new String[] {a.getString(R.string.bar_back), a.getString(R.string.bar_system), a.getString(R.string.bar_nav)},
                AppSettings.BARS, s.bar() == null ? "back" : s.bar(), v -> save(app.pkg(), "bar", v));   // none chosen: the runtime's default, with Back
        label(R.string.android_version);
        String[] sdkValues = new String[AppSettings.SDK_CHOICES.length + 1];
        String[] sdkLabels = new String[sdkValues.length];
        sdkValues[0] = "0";
        sdkLabels[0] = a.getString(R.string.sdk_standard);
        for (int i = 0; i < AppSettings.SDK_CHOICES.length; i++) {
            int sdk = AppSettings.SDK_CHOICES[i];
            sdkValues[i + 1] = String.valueOf(sdk);
            sdkLabels[i + 1] = "Android " + (sdk - 20) + " (SDK " + sdk + ")";
        }
        radio(sdkLabels, sdkValues, String.valueOf(s.sdk()), v -> save(app.pkg(), "sdk", v.equals("0") ? null : v));

        section(R.string.input);
        toggle(R.string.mouse_as_touch, s.mouseAsTouch(), on -> save(app.pkg(), "mouse", on ? "1" : null));

        section(R.string.debug);
        into.addView(secondary(a.getString(R.string.debug_hint)));
        MaterialSwitch[] both = new MaterialSwitch[2];      // one at a time
        both[0] = toggle(R.string.debug, s.debug(), on -> {
            if (on) both[1].setChecked(false);
            save(app.pkg(), "debug", on ? "debug" : both[1].isChecked() ? "full" : null);
        });
        both[1] = toggle(R.string.debug_full, s.debugFull(), on -> {
            if (on) both[0].setChecked(false);
            save(app.pkg(), "debug", on ? "full" : both[0].isChecked() ? "debug" : null);
        });
    }

    private void deleteData(Apps.App app) {
        new MaterialAlertDialogBuilder(a).setTitle(a.getString(R.string.delete_data_q, app.label()))
                .setMessage(R.string.delete_data_text).setNegativeButton(R.string.not_now, null)
                .setPositiveButton(R.string.delete_data_ok, (d, w) -> a.work.execute(() -> {
                    try {       // hidden; CLEAR_APP_USER_DATA. ACTION_PACKAGE_DATA_CLEARED follows (the list reloads)
                        ActivityManager.class.getMethod("clearApplicationUserData", String.class,
                                        Class.forName("android.content.pm.IPackageDataObserver"))
                                .invoke(a.getSystemService(ActivityManager.class), app.pkg(), null);
                    } catch (ReflectiveOperationException e) {
                        a.ui.post(() -> a.message(a.getString(R.string.delete_data_failed, app.label())));
                    }
                })).show();
    }

    private void permissions(LinearLayout box, String pkg, Map<String, Apps.Group> perms) {
        if (perms.isEmpty()) box.addView(secondary(a.getString(R.string.no_permissions)));
        boolean own = a.checkSelfPermission("android.permission.GRANT_RUNTIME_PERMISSIONS") == PackageManager.PERMISSION_GRANTED;
        for (Map.Entry<String, Apps.Group> e : perms.entrySet()) {
            MaterialSwitch s = new MaterialSwitch(a);
            s.setText(e.getKey());
            s.setChecked(e.getValue().granted());
            s.setOnClickListener(v -> {
                if (own) {
                    boolean on = s.isChecked();
                    s.setEnabled(false);
                    a.work.execute(() -> {
                        boolean done = Apps.grant(a, pkg, e.getValue().permissions(), on);
                        Map<String, Apps.Group> now = Apps.permissions(a, pkg);   // the state the system keeps now
                        a.ui.post(() -> {
                            if (!done) a.message(a.getString(R.string.permission_failed, e.getKey()));
                            box.removeAllViews();
                            permissions(box, pkg, now);
                        });
                    });
                } else {
                    s.setChecked(e.getValue().granted());
                    appInfo(pkg);
                }
            });
            box.addView(s, new LinearLayout.LayoutParams(-1, -2));
        }
        if (!perms.isEmpty() && !own) {
            MaterialButton change = textButton(R.string.change_permissions);
            change.setOnClickListener(v -> appInfo(pkg));
            box.addView(change);
        }
    }

    private void start(Apps.App app) {
        Intent launch = a.getPackageManager().getLaunchIntentForPackage(app.pkg());
        if (launch == null) {
            a.message(a.getString(R.string.cannot_start, app.label()));
            return;
        }
        a.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void appInfo(String pkg) {
        a.openSystemPage(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg)));
    }

    private void save(String pkg, String key, String value) {
        a.config.execute(() -> a.settings.put(pkg, key, value));
    }

    private void radio(String[] labels, String[] values, String current, java.util.function.Consumer<String> chosen) {
        RadioGroup g = new RadioGroup(a);
        for (int i = 0; i < labels.length; i++) {
            MaterialRadioButton b = new MaterialRadioButton(a);
            b.setId(View.generateViewId());
            b.setText(labels[i]);
            g.addView(b);
            if (values[i].equals(current)) g.check(b.getId());
            String v = values[i];
            b.setOnCheckedChangeListener((x, on) -> {
                if (on) chosen.accept(v);
            });
        }
        into.addView(g);
    }

    private MaterialSwitch toggle(int label, boolean on, java.util.function.Consumer<Boolean> changed) {
        MaterialSwitch s = new MaterialSwitch(a);
        s.setText(label);
        s.setChecked(on);
        s.setOnCheckedChangeListener((x, v) -> changed.accept(v));
        into.addView(s, new LinearLayout.LayoutParams(-1, -2));
        return s;
    }

    private void section(int title) {
        MaterialDivider d = new MaterialDivider(a);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = px(16);
        into.addView(d, lp);
        TextView t = text(a.getString(title), com.google.android.material.R.attr.textAppearanceTitleMedium);
        t.setPadding(0, px(16), 0, px(8));
        into.addView(t);
    }

    private void label(int title) {
        TextView t = text(a.getString(title), com.google.android.material.R.attr.textAppearanceLabelLarge);
        t.setPadding(0, px(8), 0, 0);
        into.addView(t);
    }

    private TextView row(int label, String value) {
        LinearLayout r = new LinearLayout(a);
        r.setPadding(0, px(6), 0, px(6));
        TextView l = secondary(a.getString(label));
        r.addView(l, new LinearLayout.LayoutParams(px(140), -2));
        TextView v = text(value, com.google.android.material.R.attr.textAppearanceBodyLarge);
        v.setTextIsSelectable(true);
        r.addView(v, new LinearLayout.LayoutParams(0, -2, 1));
        into.addView(r);
        return v;
    }

    private MaterialButton textButton(int label) {
        MaterialButton b = new MaterialButton(a, null, com.google.android.material.R.attr.borderlessButtonStyle);
        b.setText(label);
        return b;
    }

    private TextView text(String s, int appearanceAttr) {
        TextView t = new TextView(a);
        t.setText(s);
        android.util.TypedValue tv = new android.util.TypedValue();
        a.getTheme().resolveAttribute(appearanceAttr, tv, true);
        t.setTextAppearance(tv.resourceId);
        return t;
    }

    private TextView secondary(String s) {
        TextView t = text(s, com.google.android.material.R.attr.textAppearanceBodyMedium);
        android.util.TypedValue tv = new android.util.TypedValue();
        a.getTheme().resolveAttribute(com.google.android.material.R.attr.colorOnSurfaceVariant, tv, true);
        t.setTextColor(tv.data);
        return t;
    }

    private String date(long millis) {
        return DateUtils.formatDateTime(a, millis,
                DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_YEAR | DateUtils.FORMAT_SHOW_TIME);
    }

    private int px(int dpValue) {
        return Math.round(dpValue * dp);
    }
}
