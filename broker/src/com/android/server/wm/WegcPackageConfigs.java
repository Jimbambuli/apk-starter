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
 */
public final class WegcPackageConfigs extends ActivityTaskManagerInternal {
    /** the broker's side: the processes of a package get their configuration (probe.Am) */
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

    @Override public PackageConfigurationUpdater createPackageConfigurationUpdater() {
        throw new UnsupportedOperationException("only for a given package here");   // ATMS: the calling process' package
    }
    @Override public PackageConfigurationUpdater createPackageConfigurationUpdater(String pkg, int userId) { return new Updater(pkg); }
    @Override public PackageConfig getApplicationConfig(String pkg, int userId) { return ALL.get(pkg); }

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
            android.util.Slog.e("WegcPackageConfigs", "cannot write " + FILE, e);
        }
    }
}
