package io.github.jimbambuli.apkstarter;

import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.VersionedPackage;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.DragEvent;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.widget.TextView;

import androidx.activity.EdgeToEdge;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.slidingpanelayout.widget.SlidingPaneLayout;

import com.google.android.material.checkbox.MaterialCheckBox;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.snackbar.Snackbar;

import java.io.File;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The app list (search, sort) and the details of the selected app: side by side on wide windows, one after the
 *  other on narrow ones (SlidingPaneLayout). */
public class MainActivity extends AppCompatActivity {
    private static final int SORT_NAME = 0, SORT_STARTED = 1, SORT_INSTALLED = 2, SORT_SIZE = 3;

    // of the process, not of one activity: it is relaunched (another density, language ...) while work runs, and the work
    // begun before ends after that
    static final ExecutorService work = Executors.newSingleThreadExecutor();
    // the calls to the system's provider of the per-app settings (AppSettingsStore): it may wait for the desktop (its
    // portal: menu entries), and the list, data sizes and permissions do not wait behind that
    static final ExecutorService config = Executors.newSingleThreadExecutor();
    private static MainActivity shown;  // the newest
    final Handler ui = new Handler(Looper.getMainLooper());
    AppSettingsStore settings;
    private Boolean background;         // the services are kept ready; null: not here, or not known yet
    private String bar;                 // this app's own window bar (back, system, nav); null: not here, or not known yet
    private SlidingPaneLayout panes;
    private DetailPane detail;
    private final Adapter adapter = new Adapter();
    private TextView empty;
    private List<Apps.App> all = List.of();
    private boolean loaded;     // the list was read at least once (before that, the selection is left alone)
    private String query = "";
    private int sort = SORT_NAME;
    private String selected;
    private android.content.SharedPreferences remembered;    // what the window remembers: sort order and selected app
    private OnBackPressedCallback closeDetail;
    private static final java.util.ArrayDeque<File> setupQueue = new java.util.ArrayDeque<>();
    private static File setupDir;      // the downloaded setup APKs while they are installed
    private static String openAfter;   // installed from outside (VIEW): Open is offered once it is installed

    private final ActivityResultLauncher<String[]> pick =
            registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), this::install);

    private final BroadcastReceiver installStatus = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            onInstallStatus(i);
        }
    };

    /** The broker tells that an app's process ended other than normally (exit code, or the signal that ended it) and
     *  may hand over a PendingIntent that opens the folder with the app's logs. */
    static final String ACTION_APP_ENDED = "io.github.jimbambuli.apkstarter.APP_ENDED";
    static final String EXTRA_PACKAGE = "package", EXTRA_EXIT_CODE = "exit_code", EXTRA_SIGNAL = "signal",
            EXTRA_OPEN_LOGS = "open_logs";

    private final BroadcastReceiver appEnded = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            crashed(i.getStringExtra(EXTRA_PACKAGE), i.getIntExtra(EXTRA_EXIT_CODE, -1), i.getIntExtra(EXTRA_SIGNAL, 0),
                    i.getParcelableExtra(EXTRA_OPEN_LOGS, android.app.PendingIntent.class));
        }
    };

    private final BroadcastReceiver packages = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            reload();
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        EdgeToEdge.enable(this);   // status and navigation bar icons follow light/dark
        super.onCreate(state);
        shown = this;
        remembered = getSharedPreferences("window-state", MODE_PRIVATE);
        sort = Math.max(0, Math.min(SORT_SIZE, remembered.getInt("sort", SORT_NAME)));
        selected = state != null ? state.getString("selected") : remembered.getString("selected", null);
        settings = new AppSettingsStore(getContentResolver());
        setContentView(R.layout.activity_main);
        if (state == null) Widgets.restore(this);   // the widgets of the last session, each in its window
        panes = findViewById(R.id.panes);
        ViewCompat.setOnApplyWindowInsetsListener(panes, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
        detail = new DetailPane(this, findViewById(R.id.detail));
        findViewById(R.id.back).setOnClickListener(v -> panes.closePane());

        RecyclerView list = findViewById(R.id.list);
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setAdapter(adapter);
        empty = findViewById(R.id.empty);
        ((EditText) findViewById(R.id.search)).addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                query = s.toString().trim().toLowerCase(Locale.ROOT);
                show();
            }
        });
        findViewById(R.id.fab).setOnClickListener(v -> {
            try {
                pick.launch(new String[]{"*/*"});
            } catch (android.content.ActivityNotFoundException e) {   // no file picker (DocumentsUI) in the system
                message(getString(R.string.no_file_picker));
            }
        });
        findViewById(R.id.menu_button).setOnClickListener(this::menu);
        panes.setOnDragListener(this::onDrag);

        closeDetail = new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                panes.closePane();
            }
        };
        getOnBackPressedDispatcher().addCallback(this, closeDetail);
        panes.addPanelSlideListener(new SlidingPaneLayout.SimplePanelSlideListener() {
            @Override
            public void onPanelOpened(@NonNull View p) {
                updateBack();
            }

            @Override
            public void onPanelClosed(@NonNull View p) {
                updateBack();
            }
        });
        panes.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updateBack());

        IntentFilter st = new IntentFilter(Installer.ACTION_STATUS);
        st.addAction(ACTION_UNINSTALL_STATUS);
        registerReceiver(installStatus, st, RECEIVER_NOT_EXPORTED);
        registerReceiver(appEnded, new IntentFilter(ACTION_APP_ENDED), RECEIVER_NOT_EXPORTED);
        IntentFilter pf = new IntentFilter();
        pf.addAction(Intent.ACTION_PACKAGE_ADDED);
        pf.addAction(Intent.ACTION_PACKAGE_CHANGED);
        pf.addAction(Intent.ACTION_PACKAGE_REMOVED);
        pf.addAction(Intent.ACTION_PACKAGE_DATA_CLEARED);
        pf.addDataScheme("package");
        registerReceiver(packages, pf, RECEIVER_EXPORTED);
        if (state != null && selected != null) panes.openPane();    // recreated (e.g. light/dark switch): details stay open
        handleView(getIntent());
    }

    /** Back closes the details only when they lie over the list (narrow window). */
    private void updateBack() {
        boolean over = panes.isSlideable();
        closeDetail.setEnabled(over && panes.isOpen());
        findViewById(R.id.back).setVisibility(over ? View.VISIBLE : View.INVISIBLE);
    }

    @Override
    protected void onNewIntent(@NonNull Intent intent) {
        super.onNewIntent(intent);
        handleView(intent);
    }

    /** Opened from the file manager («double-click»): ask, then install that file; or to set up Aurora Store or microG (the command
     *  line, the activity alias Setup: only for holders of INSTALL_PACKAGES). */
    private void handleView(Intent intent) {
        if (intent.getComponent() != null && intent.getComponent().getClassName().endsWith(".Setup")) {
            boolean microg = "microg".equals(intent.getStringExtra("setup"));
            setup(microg ? "microG" : "Aurora Store", microg);
            intent.setComponent(getComponentName());
            return;
        }
        if (Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null) {
            confirmView(intent.getData());
            intent.setAction(Intent.ACTION_MAIN);
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("selected", selected);
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();       // usage access or permissions may have been changed in the system settings
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(installStatus);
        unregisterReceiver(packages);
        unregisterReceiver(appEnded);
        if (shown == this) shown = null;
        super.onDestroy();
    }

    void reload() {
        work.execute(() -> {
            List<Apps.App> apps = Apps.load(this);
            ui.post(() -> {
                if (isDestroyed()) return;
                all = apps;
                loaded = true;
                show();
            });
        });
        config.execute(() -> {
            AppSettings own = settings.get(getPackageName());
            Boolean kept = settings.background(getPackageName());
            ui.post(() -> {
                if (isDestroyed()) return;
                background = kept;
                bar = own == null ? null : own.bar() == null ? "back" : own.bar();   // none chosen: the runtime's default, with Back
            });
        });
    }

    private void show() {
        List<Apps.App> shown = new ArrayList<>();
        for (Apps.App a : all) {
            if (query.isEmpty() || a.label().toLowerCase(Locale.ROOT).contains(query) || a.pkg().contains(query)) {
                shown.add(a);
            }
        }
        Collator byName = Collator.getInstance();
        Comparator<Apps.App> name = (x, y) -> byName.compare(x.label(), y.label());
        shown.sort(switch (sort) {
            case SORT_INSTALLED -> Comparator.comparingLong((Apps.App a) -> -a.info().lastUpdateTime).thenComparing(name);
            case SORT_STARTED -> Comparator.comparingLong((Apps.App a) -> -a.lastStarted()).thenComparing(name);
            case SORT_SIZE -> Comparator.comparingLong((Apps.App a) -> -Math.max(0, a.size())).thenComparing(name);
            default -> name;
        });
        adapter.set(shown);
        empty.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        empty.setText(all.isEmpty() ? getString(R.string.empty) + "\n\n" + getString(R.string.empty_drop)
                : getString(R.string.no_match));
        if (!loaded) return;
        Apps.App sel = null;
        for (Apps.App a : all) if (a.pkg().equals(selected)) sel = a;
        if (sel == null && !all.isEmpty() && !panes.isSlideable()) sel = shown.isEmpty() ? null : shown.get(0);
        selected = sel == null ? null : sel.pkg();
        remembered.edit().putString("selected", selected).apply();
        detail.show(sel);
        if (sel == null && panes.isSlideable()) panes.closePane();
    }

    private void select(Apps.App a) {
        selected = a.pkg();
        adapter.notifyDataSetChanged();
        detail.show(a);
        panes.openPane();
    }

    private void menu(View anchor) {
        PopupMenu m = new PopupMenu(this, anchor);
        m.inflate(R.menu.main);
        int[] ids = {R.id.sort_name, R.id.sort_started, R.id.sort_installed, R.id.sort_size};
        m.getMenu().findItem(ids[sort]).setChecked(true);
        m.getMenu().findItem(R.id.background).setVisible(background != null);
        m.getMenu().findItem(R.id.window_bar).setTitle(getString(R.string.window_bar) + "…").setVisible(bar != null);
        m.setOnMenuItemClickListener(this::onMenu);
        m.show();
    }

    private boolean onMenu(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.sort_name || id == R.id.sort_installed || id == R.id.sort_started || id == R.id.sort_size) {
            sort = id == R.id.sort_name ? SORT_NAME : id == R.id.sort_started ? SORT_STARTED
                    : id == R.id.sort_installed ? SORT_INSTALLED : SORT_SIZE;
            remembered.edit().putInt("sort", sort).apply();
            show();
        } else if (id == R.id.add_widget) {
            startActivity(new Intent(this, AddWidgetActivity.class));
        } else if (id == R.id.get_apps) {
            confirmSetup(R.string.setup_aurora_q, R.string.setup_aurora_text, "Aurora Store", false);
        } else if (id == R.id.microg) {
            confirmSetup(R.string.setup_microg_q, R.string.setup_microg_text, "microG", true);
        } else if (id == R.id.autofill) {
            startActivity(new Intent(this, AutofillActivity.class));
        } else if (id == R.id.background) {
            background();
        } else if (id == R.id.window_bar) {
            windowBar();
        } else if (id == R.id.about) {
            new MaterialAlertDialogBuilder(this).setTitle(R.string.app_name)
                    .setMessage(getString(R.string.about_text) + "\n\n" + versions())
                    .setPositiveButton(android.R.string.ok, null).show();
        } else {
            return false;
        }
        return true;
    }

    /** What this app and the runtime are built from: the app's version and commit, the runtime's system properties
     *  ro.ahl.build.* (its build: commit, Digitalis, the AOSP revision of ART) and the AOSP build id (Build.ID). */
    private String versions() {
        String version;
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            version = getString(R.string.unknown);
        }
        String digitalis = prop("digitalis"), bt = prop("binary_translation");
        return getString(R.string.about_versions, version, getString(R.string.build_commit), prop("runtime"),
                bt.equals(getString(R.string.unknown)) ? digitalis : digitalis + " (binary_translation " + bt + ")",
                Build.ID + " (art " + prop("art") + ")");
    }

    /** A runtime system property ro.ahl.build.NAME (android.os.SystemProperties, hidden), else «unknown». */
    private String prop(String name) {
        try {
            String v = (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class)
                    .invoke(null, "ro.ahl.build." + name);
            if (v != null && !v.isEmpty()) return v;
        } catch (ReflectiveOperationException e) {
            // not this runtime
        }
        return getString(R.string.unknown);
    }

    /** The switch that keeps the Android services ready (off unless the user wants it). */
    private void background() {
        MaterialSwitch s = new MaterialSwitch(this);
        s.setText(R.string.background);
        s.setChecked(background);
        s.setOnCheckedChangeListener((x, on) -> {
            background = on;
            config.execute(() -> settings.background(getPackageName(), on));
        });
        FrameLayout f = new FrameLayout(this);
        int p = Math.round(24 * getResources().getDisplayMetrics().density);
        f.setPadding(p, p / 3, p, 0);
        f.addView(s, new FrameLayout.LayoutParams(-1, -2));
        new MaterialAlertDialogBuilder(this).setTitle(R.string.app_name).setMessage(R.string.background_hint).setView(f)
                .setPositiveButton(R.string.close, null).show();
    }

    /** This app's own window bar, the same setting as an app's in its details (taken over at the next start). */
    private void windowBar() {
        android.widget.RadioGroup g = new android.widget.RadioGroup(this);
        int[] labels = {R.string.bar_back, R.string.bar_system, R.string.bar_nav};
        for (int i = 0; i < labels.length; i++) {
            com.google.android.material.radiobutton.MaterialRadioButton b = new com.google.android.material.radiobutton.MaterialRadioButton(this);
            b.setId(View.generateViewId());
            b.setText(labels[i]);
            g.addView(b);
            String v = AppSettings.BARS[i];
            if (v.equals(bar)) g.check(b.getId());
            b.setOnCheckedChangeListener((x, on) -> {
                if (!on) return;
                bar = v;
                config.execute(() -> settings.put(getPackageName(), "bar", v));
            });
        }
        FrameLayout f = new FrameLayout(this);
        int p = Math.round(24 * getResources().getDisplayMetrics().density);
        f.setPadding(p, p / 3, p, 0);
        f.addView(g, new FrameLayout.LayoutParams(-1, -2));
        new MaterialAlertDialogBuilder(this).setTitle(R.string.window_bar).setMessage(R.string.bar_next_start).setView(f)
                .setPositiveButton(R.string.close, null).show();
    }

    private void confirmSetup(int title, int text, String name, boolean microg) {
        new MaterialAlertDialogBuilder(this).setTitle(title).setMessage(text)
                .setNegativeButton(R.string.not_now, null)
                .setPositiveButton(R.string.set_up, (d, w) -> setup(name, microg)).show();
    }

    /** Downloads and checks Aurora Store or the missing microG packages, then installs them one after the other:
     *  the next session is committed only when the previous one has its result (two open confirmations at once
     *  leave one of them unanswered, seen on the emulator 29.11.2026). */
    private void setup(String name, boolean microg) {
        if (setupDir != null) return;           // a setup is still running
        message(getString(R.string.setting_up));
        File dir = new File(getCacheDir(), "setup-" + System.nanoTime());
        setupDir = dir;
        work.execute(() -> {
            try {
                if (!dir.mkdirs()) throw new java.io.IOException("cannot create " + dir);
                List<File> apks = new ArrayList<>();
                if (microg) {
                    byte[] index = Setup.microgIndex();
                    for (String pkg : Setup.MICROG) if (!installed(pkg)) apks.add(Setup.microg(this, pkg, index, dir));
                } else {
                    apks.add(Setup.aurora(this, dir));
                }
                ui.post(() -> {
                    setupQueue.addAll(apks);
                    commitNextSetup();
                });
            } catch (java.io.IOException | RuntimeException e) {
                ui.post(() -> {
                    message(getString(R.string.cannot_setup, name, e.getMessage()));
                    endSetup();
                });
            }
        });
    }

    private void commitNextSetup() {
        File apk = setupQueue.poll();
        if (apk == null) {
            endSetup();
            return;
        }
        String pkg = apk.getName().replaceFirst("\\.apk$", "");
        work.execute(() -> {
            try {
                Installer.commit(this, List.of(apk), pkg, true, false);
            } catch (java.io.IOException | RuntimeException e) {
                ui.post(() -> {
                    message(getString(R.string.cannot_install, pkg, e.getMessage()));
                    commitNextSetup();
                });
            }
        });
    }

    private void endSetup() {
        setupQueue.clear();
        if (setupDir != null) {
            File dir = setupDir;
            work.execute(() -> Installer.deleteTree(dir));
        }
        setupDir = null;
    }

    private boolean installed(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private boolean onDrag(View v, DragEvent e) {
        switch (e.getAction()) {
            case DragEvent.ACTION_DRAG_STARTED:
                return e.getClipDescription() != null && e.getClipDescription().getMimeTypeCount() > 0;
            case DragEvent.ACTION_DROP:
                if (requestDragAndDropPermissions(e) == null) return false;
                ClipData clip = e.getClipData();
                List<Uri> uris = new ArrayList<>();
                for (int i = 0; clip != null && i < clip.getItemCount(); i++) {
                    if (clip.getItemAt(i).getUri() != null) uris.add(clip.getItemAt(i).getUri());
                }
                install(uris);
                return !uris.isEmpty();
            default:
                return true;
        }
    }

    /** Installs the picked or dropped files: one APK, split APKs together, or one bundle. */
    void install(List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return;
        String name = Installer.displayName(getContentResolver(), uris.get(0));
        message(getString(R.string.installing));
        work.execute(() -> {
            File dir = new File(getCacheDir(), "install-" + System.nanoTime());
            boolean asking = false;
            try {
                List<File> apks = Installer.prepare(this, uris, dir);
                PackageInfo p = Installer.base(getPackageManager(), apks);
                String label = p != null ? getPackageManager().getApplicationLabel(p.applicationInfo).toString() : name;
                if (Installer.only32Bit(apks)) {
                    ui.post(() -> message(getString(R.string.only_32bit, label)));
                } else if (p != null && Installer.old(p)) {
                    asking = true;
                    ui.post(() -> askOld(apks, dir, label));
                } else {
                    Installer.commit(this, apks, name, false, false);
                    ui.post(() -> message(getString(R.string.preparing)));
                }
            } catch (java.io.IOException | RuntimeException e) {
                ui.post(() -> message(getString(R.string.cannot_install, name, e.getMessage())));
            } finally {
                if (!asking) Installer.deleteTree(dir);
            }
        });
    }

    /** Built for an old Android version: installed only when the user says so. */
    private void askOld(List<File> apks, File dir, String label) {
        boolean[] yes = {false};
        new MaterialAlertDialogBuilder(this).setTitle(getString(R.string.old_target_q, label)).setMessage(R.string.old_target_text)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.install_anyway, (d, w) -> {
                    yes[0] = true;
                    commitAsked(apks, dir, label, true);
                })
                .setOnDismissListener(d -> {
                    if (!yes[0]) work.execute(() -> Installer.deleteTree(dir));
                }).show();
    }

    /** After the user said yes: the parts go to Android, then the copies go. */
    private void commitAsked(List<File> apks, File dir, String label, boolean old) {
        message(getString(R.string.installing));
        work.execute(() -> {
            try {
                Installer.commit(this, apks, label, false, old);
            } catch (java.io.IOException | RuntimeException e) {
                ui.post(() -> message(getString(R.string.cannot_install, label, e.getMessage())));
            } finally {
                Installer.deleteTree(dir);
            }
        });
    }

    /** An APK opened from outside (VIEW, a double click in the file manager), as Android's PackageInstaller: first the
     *  question with the app's name, icon and version (Install, or Update when it is installed), afterwards Open. */
    private void confirmView(Uri uri) {
        String name = Installer.displayName(getContentResolver(), uri);
        work.execute(() -> {
            File dir = new File(getCacheDir(), "install-" + System.nanoTime());
            try {
                List<File> apks = Installer.prepare(this, List.of(uri), dir);
                PackageManager pm = getPackageManager();
                PackageInfo info = Installer.base(pm, apks);
                if (info == null) throw new java.io.IOException("not an APK");
                CharSequence label = pm.getApplicationLabel(info.applicationInfo);
                if (Installer.only32Bit(apks)) {
                    Installer.deleteTree(dir);
                    ui.post(() -> message(getString(R.string.only_32bit, label)));
                    return;
                }
                android.graphics.drawable.Drawable icon = pm.getApplicationIcon(info.applicationInfo);
                boolean update = installed(info.packageName);
                ui.post(() -> askInstall(apks, dir, info, label.toString(), icon, update));
            } catch (java.io.IOException | RuntimeException e) {
                Installer.deleteTree(dir);
                ui.post(() -> message(getString(R.string.cannot_install, name, e.getMessage())));
            }
        });
    }

    private void askInstall(List<File> apks, File dir, PackageInfo p, String label, android.graphics.drawable.Drawable icon,
            boolean update) {
        boolean[] yes = {false};
        boolean old = Installer.old(p);   // built for an old Android version: said in the same question
        String version = p.versionName != null ? p.versionName : String.valueOf(p.getLongVersionCode());
        new MaterialAlertDialogBuilder(this).setIcon(icon)
                .setTitle(getString(update ? R.string.update_q : R.string.install_q, label))
                .setMessage(getString(R.string.version) + " " + version + (old ? "\n\n" + getString(R.string.old_target_text) : ""))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(old ? R.string.install_anyway : update ? R.string.update : R.string.install, (d, w) -> {
                    yes[0] = true;
                    openAfter = p.packageName;
                    commitAsked(apks, dir, label, old);
                })
                .setOnDismissListener(d -> {
                    if (!yes[0]) work.execute(() -> Installer.deleteTree(dir));
                }).show();
    }

    /** After an install from outside: Done or Open (Android's InstallSuccess). */
    private void offerOpen(String pkg, String label, Runnable then) {
        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        MaterialAlertDialogBuilder d = new MaterialAlertDialogBuilder(this).setTitle(getString(R.string.installed_app, label))
                .setNegativeButton(R.string.done, null).setOnDismissListener(x -> then.run());
        if (launch != null) d.setPositiveButton(R.string.open, (x, w) -> startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
        d.show();
    }

    /** PackageManager.DELETE_KEEP_DATA (hidden constant, public flag argument of PackageInstaller.uninstall). */
    private static final int DELETE_KEEP_DATA = 0x1;
    static final String ACTION_UNINSTALL_STATUS = "io.github.jimbambuli.apkstarter.UNINSTALL_STATUS";

    /** Uninstall: as the system's installer (DELETE_PACKAGES) after asking here; otherwise the system asks. */
    void uninstall(String pkg, CharSequence label) {
        if (checkSelfPermission(android.Manifest.permission.DELETE_PACKAGES) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            openSystemPage(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg)));
            return;
        }
        askUninstall(this, pkg, label, () -> { });
    }

    static void askUninstall(android.app.Activity a, String pkg, CharSequence label, Runnable done) {
        MaterialCheckBox purge = new MaterialCheckBox(a);
        purge.setText(R.string.uninstall_purge);
        FrameLayout box = new FrameLayout(a);
        int pad = Math.round(24 * a.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(purge);
        new MaterialAlertDialogBuilder(a).setTitle(a.getString(R.string.uninstall_q, label)).setMessage(R.string.uninstall_text)
                .setView(box)
                .setPositiveButton(R.string.uninstall_ok, (d, w) -> {
                    Intent status = new Intent(ACTION_UNINSTALL_STATUS).setPackage(a.getPackageName())
                            .putExtra(Installer.EXTRA_NAME, label.toString());
                    android.app.PendingIntent p = android.app.PendingIntent.getBroadcast(a, pkg.hashCode(), status,
                            android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_MUTABLE);
                    // the app's data stays unless asked for (as «apk-starter uninstall» without --purge)
                    a.getPackageManager().getPackageInstaller().uninstall(
                            new VersionedPackage(pkg, PackageManager.VERSION_CODE_HIGHEST),
                            purge.isChecked() ? 0 : DELETE_KEEP_DATA, p.getIntentSender());
                })
                .setNegativeButton(R.string.not_now, null).setOnDismissListener(d -> done.run()).show();
    }

    private void onInstallStatus(Intent i) {
        int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String name = i.getStringExtra(Installer.EXTRA_NAME);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
            if (confirm != null) startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return;
        }
        if (ACTION_UNINSTALL_STATUS.equals(i.getAction())) {
            if (status == PackageInstaller.STATUS_SUCCESS) {
                message(getString(R.string.uninstalled_app, name));
                reload();           // an uninstall that keeps the data sends no FULLY_REMOVED
            } else if (status != PackageInstaller.STATUS_FAILURE_ABORTED) {
                String reason = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                message(getString(R.string.cannot_uninstall, name, reason == null ? "status " + status : reason));
            }
            return;
        }
        if (i.getBooleanExtra(Installer.EXTRA_SETUP, false)) ui.post(this::commitNextSetup);
        if (status == PackageInstaller.STATUS_SUCCESS) {
            String pkg = i.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME);
            selected = pkg;
            String label = name;
            try {
                label = getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(pkg, 0)).toString();
            } catch (android.content.pm.PackageManager.NameNotFoundException | NullPointerException ignored) {
                // fall back to the file name
            }
            message(getString(R.string.installed_app, label));
            reload();
            if (pkg != null && pkg.equals(openAfter)) {
                openAfter = null;
                offerOpen(pkg, label, () -> offerMicrog(pkg));
            } else if (!i.getBooleanExtra(Installer.EXTRA_SETUP, false)) offerMicrog(pkg);
            return;
        }
        String reason = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        if (status == PackageInstaller.STATUS_FAILURE_ABORTED) return;      // the user said no
        if (reason != null && reason.contains("INSTALL_FAILED_MISSING_SPLIT")) {
            message(getString(R.string.missing_split, name));
        } else {
            message(getString(R.string.cannot_install, name, reason == null ? "status " + status : reason));
        }
    }

    /** Asked once, after a new app built with Google Play Services was installed and microG is missing. */
    private void offerMicrog(String pkg) {
        try {
            PackageInfo p = getPackageManager().getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_META_DATA));
            boolean gms = p.applicationInfo != null && p.applicationInfo.metaData != null
                    && p.applicationInfo.metaData.containsKey("com.google.android.gms.version");
            if (!gms || p.firstInstallTime != p.lastUpdateTime || Setup.MICROG.contains(pkg) || installed(Setup.GMS)) return;
        } catch (PackageManager.NameNotFoundException e) {
            return;
        }
        new MaterialAlertDialogBuilder(this).setTitle(R.string.microg_offer_q).setMessage(R.string.microg_offer_text)
                .setNegativeButton(R.string.not_now, null)
                .setPositiveButton(R.string.set_up, (d, w) -> setup("microG", true)).show();
    }

    /** What the end of an app means; null for a normal end (exit code 0, or ended by SIGTERM). Android's runtime ends an
     *  app with an uncaught exception with exit code 10. */
    String crashMeaning(int exitCode, int signal) {
        if (signal == 0 && exitCode > 128 && exitCode < 128 + 65) signal = exitCode - 128;
        if ((signal == 0 && exitCode == 0) || signal == 15) return null;
        if (signal == 0 && exitCode < 0) return null;       // nothing known about the end
        if (signal == 0) {
            return exitCode == 10 ? getString(R.string.exit_10) : getString(R.string.exit_other, exitCode);
        }
        switch (signal) {
            case 11: return getString(R.string.sig_segv);
            case 6: return getString(R.string.sig_abrt);
            case 9: return getString(R.string.sig_kill);
            default: return getString(R.string.sig_other, signal);
        }
    }

    private void crashed(String pkg, int exitCode, int signal, android.app.PendingIntent openLogs) {
        String meaning = crashMeaning(exitCode, signal);
        if (meaning == null || pkg == null) return;
        String label = pkg;
        try {
            label = getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(pkg, 0)).toString();
        } catch (PackageManager.NameNotFoundException ignored) {
            // the package name stands for the app
        }
        MaterialAlertDialogBuilder d = new MaterialAlertDialogBuilder(this).setTitle(getString(R.string.crashed, label))
                .setMessage(meaning).setNegativeButton(R.string.close, null);
        if (openLogs != null) {
            d.setPositiveButton(R.string.open_logs, (x, w) -> {
                try {
                    openLogs.send();
                } catch (android.app.PendingIntent.CanceledException e) {
                    message(getString(R.string.cannot_open_logs));
                }
            });
        }
        d.show();
    }

    /** A page of the system (Settings, the package installer): a message, not a crash, when no activity of the system
     *  handles it. */
    void openSystemPage(Intent page) {
        try {
            startActivity(page);
        } catch (android.content.ActivityNotFoundException e) {
            message(getString(R.string.no_system_page));
        }
    }

    void message(String text) {
        if (shown != null) Snackbar.make(shown.panes, text, Snackbar.LENGTH_LONG).show();
    }

    private final class Adapter extends RecyclerView.Adapter<Adapter.Row> {
        private List<Apps.App> apps = List.of();

        void set(List<Apps.App> a) {
            apps = a;
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public Row onCreateViewHolder(@NonNull ViewGroup parent, int type) {
            return new Row(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_app, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull Row r, int pos) {
            Apps.App a = apps.get(pos);
            r.icon.setImageDrawable(a.icon());
            r.label.setText(a.label());
            r.sub.setText(a.info().versionName == null ? a.pkg() : a.info().versionName);
            r.itemView.setActivated(a.pkg().equals(selected) && !panes.isSlideable());
            r.itemView.setOnClickListener(v -> select(a));
        }

        @Override
        public int getItemCount() {
            return apps.size();
        }

        final class Row extends RecyclerView.ViewHolder {
            final ImageView icon;
            final TextView label, sub;

            Row(View v) {
                super(v);
                icon = v.findViewById(R.id.icon);
                label = v.findViewById(R.id.label);
                sub = v.findViewById(R.id.sub);
            }
        }
    }
}
