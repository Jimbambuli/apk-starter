package com.android.server.wm;

import android.os.LocaleList;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What ActivityTaskManagerService keeps of an app's own configuration (PackageConfigPersister): its languages
 * (LocaleManagerService) and its grammatical gender (GrammaticalInflectionService). Kept in the user's system directory
 * ("PACKAGE locales TAGS", "PACKAGE gender N"); a commit hands the app's processes their configuration again (Host).
 * Night mode per app: not kept (nobody sets it here).
 * The compat scale providers (CompatModePackages): a system service's scale of an app's windows, handed to its process
 * as CompatibilityInfo when it starts (compatibilityInfo).
 */
public final class AhlPackageConfigs extends ActivityTaskManagerInternal {
    /** the broker's side: the processes of a package get their configuration (ahl.Am) */
    public interface Host { void packageConfigurationChanged(String pkg); }
    public static volatile Host host;

    private static final File FILE = new File(android.os.Environment.getDataSystemCeDirectory(0), "package-configs");
    private static final Map<String, PackageConfig> ALL = load();

    /** the app's own languages and grammatical gender over the global configuration c (ActivityRecord.applyAppSpecificConfig,
     *  LocaleOverlayHelper.combineLocalesIfOverlayExists: its languages first, then the system's) */
    public static void apply(String pkg, android.content.res.Configuration c) {
        PackageConfig p = pkg == null ? null : ALL.get(pkg);
        if (p == null) return;
        if (p.mLocales != null && !p.mLocales.isEmpty()) {
            java.util.Locale[] l = new java.util.Locale[p.mLocales.size() + c.getLocales().size()];
            for (int i = 0; i < p.mLocales.size(); i++) l[i] = p.mLocales.get(i);
            for (int i = 0; i < c.getLocales().size(); i++) l[p.mLocales.size() + i] = c.getLocales().get(i);
            c.setLocales(new LocaleList(l));   // drops the duplicates
        }
        if (p.mGrammaticalGender != null) c.setGrammaticalGender(p.mGrammaticalGender);
    }

    /** CompatModePackages.mProviders: ordered by id, the first with a scale for the package wins */
    private static final android.util.SparseArray<CompatScaleProvider> PROVIDERS = new android.util.SparseArray<>();
    @Override public void registerCompatScaleProvider(int id, CompatScaleProvider provider) {
        synchronized (PROVIDERS) {
            if (PROVIDERS.contains(id)) throw new IllegalArgumentException("Duplicate id provided: " + id);
            if (provider == null) throw new IllegalArgumentException("The passed CompatScaleProvider can not be null");
            if (!CompatScaleProvider.isValidOrderId(id))
                throw new IllegalArgumentException("Provided id " + id + " is not in range of valid ids for system services ["
                        + CompatScaleProvider.COMPAT_SCALE_MODE_SYSTEM_FIRST + "," + CompatScaleProvider.COMPAT_SCALE_MODE_SYSTEM_LAST + "]");
            PROVIDERS.put(id, provider);
        }
    }
    @Override public void unregisterCompatScaleProvider(int id) {
        synchronized (PROVIDERS) {
            if (!PROVIDERS.contains(id)) throw new IllegalArgumentException("CompatScaleProvider with id (" + id + ") is not registered");
            PROVIDERS.remove(id);
        }
    }
    /** CompatModePackages.compatibilityInfoForPackageLocked as far as the providers go (no size compat mode, no downscaling
     *  compat changes here): the app's scale from the first provider that has one, else the default */
    public static android.content.res.CompatibilityInfo compatibilityInfo(android.content.pm.ApplicationInfo ai, android.content.res.Configuration global) {
        android.content.res.CompatibilityInfo.CompatScale s = null;
        synchronized (PROVIDERS) {
            for (int i = 0; i < PROVIDERS.size() && s == null; i++) s = PROVIDERS.valueAt(i).getCompatScale(ai.packageName, ai.uid);
        }
        if (s == null) return android.content.res.CompatibilityInfo.DEFAULT_COMPATIBILITY_INFO;
        return new android.content.res.CompatibilityInfo(ai, global.screenLayout, global.smallestScreenWidthDp, false,
                s.mScaleFactor, s.mDensityScaleFactor, s.mOverrideDensityDisplayIds);
    }

    @Override public PackageConfigurationUpdater createPackageConfigurationUpdater() {
        throw new UnsupportedOperationException("only for a given package here");   // ATMS: the calling process' package
    }
    @Override public PackageConfigurationUpdater createPackageConfigurationUpdater(String pkg, int userId) { return new Updater(pkg); }
    @Override public PackageConfig getApplicationConfig(String pkg, int userId) { return ALL.get(pkg); }

    /** the broker's activities (ahl.Am): the activity of a token, or null once it is gone */
    public static volatile java.util.function.Function<android.os.IBinder, android.content.ComponentName> activities;
    /** ActivityRecord.getDisplayId: the desktop's windows are on the default display */
    /** ActivityStartInterceptor's callbacks (VirtualDeviceManagerService): they act on the displays of virtual devices, and
     *  activities start only on the desktop's display here */
    @Override public void registerActivityStartInterceptor(int id, com.android.server.wm.ActivityInterceptorCallback callback) { }
    @Override public int getDisplayId(android.os.IBinder token) { return android.view.Display.DEFAULT_DISPLAY; }
    @Override public android.content.ComponentName getActivityName(android.os.IBinder activityToken) { return activities.apply(activityToken); }

    private static final class Updater implements PackageConfigurationUpdater {
        final String pkg; Integer night, gender; LocaleList locales; boolean setLocales, setGender;
        Updater(String pkg) { this.pkg = pkg; }
        @Override public PackageConfigurationUpdater setNightMode(int n) { night = n; return this; }
        @Override public PackageConfigurationUpdater setLocales(LocaleList l) { locales = l; setLocales = true; return this; }
        @Override public PackageConfigurationUpdater setGrammaticalGender(int g) { gender = g; setGender = true; return this; }
        /** as PackageConfigPersister.updateFromImpl: an empty list or GRAMMATICAL_GENDER_NOT_SPECIFIED removes the value; true if something changed */
        @Override public boolean commit() {
            synchronized (ALL) {
                PackageConfig old = ALL.get(pkg);
                LocaleList l = old == null ? null : old.mLocales;
                Integer g = old == null ? null : old.mGrammaticalGender;
                if (setLocales) l = locales == null || locales.isEmpty() ? null : locales;
                if (setGender) g = gender == android.content.res.Configuration.GRAMMATICAL_GENDER_NOT_SPECIFIED ? null : gender;
                if (java.util.Objects.equals(l, old == null ? null : old.mLocales) && java.util.Objects.equals(g, old == null ? null : old.mGrammaticalGender)) return false;
                if (l == null && g == null) ALL.remove(pkg); else ALL.put(pkg, new PackageConfig(null, l, g));
                save();
            }
            Host h = host;
            if (h != null) h.packageConfigurationChanged(pkg);
            return true;
        }
    }

    private static Map<String, PackageConfig> load() {
        Map<String, PackageConfig> m = new ConcurrentHashMap<>();
        try {
            for (String line : new String(new AtomicFile(FILE).readFully(), StandardCharsets.UTF_8).split("\n")) {
                String[] f = line.split(" ", 3);
                if (f.length < 3) continue;
                PackageConfig p = m.get(f[0]);
                LocaleList l = p == null ? null : p.mLocales; Integer g = p == null ? null : p.mGrammaticalGender;
                if (f[1].equals("locales")) l = LocaleList.forLanguageTags(f[2]);
                else if (f[1].equals("gender")) g = Integer.valueOf(f[2]);
                m.put(f[0], new PackageConfig(null, l, g));
            }
        } catch (IOException | NumberFormatException e) { /* none yet */ }
        return m;
    }

    private static void save() {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, PackageConfig> e : new java.util.TreeMap<>(ALL).entrySet()) {
            if (e.getValue().mLocales != null) b.append(e.getKey()).append(" locales ").append(e.getValue().mLocales.toLanguageTags()).append('\n');
            if (e.getValue().mGrammaticalGender != null) b.append(e.getKey()).append(" gender ").append(e.getValue().mGrammaticalGender).append('\n');
        }
        AtomicFile f = new AtomicFile(FILE);
        FileOutputStream out = null;
        try {
            FILE.getParentFile().mkdirs();
            out = f.startWrite();
            out.write(b.toString().getBytes(StandardCharsets.UTF_8));
            f.finishWrite(out);
        } catch (IOException e) {
            if (out != null) f.failWrite(out);
            android.util.Slog.e("AhlPackageConfigs", "cannot write " + FILE, e);
        }
    }
}
