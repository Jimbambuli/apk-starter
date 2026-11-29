package io.github.jimbambuli.apkstarter;

import android.content.Context;
import android.content.SharedPreferences;

/** Where the per-app settings live. For now in the starter's own data (SharedPreferences); later an implementation
 *  that talks to the broker replaces {@link Local} without changes to the UI. */
public interface AppSettingsStore {
    AppSettings get(String pkg);

    void put(String pkg, AppSettings settings);

    void remove(String pkg);

    final class Local implements AppSettingsStore {
        private final SharedPreferences prefs;

        public Local(Context context) {
            prefs = context.getSharedPreferences("app-settings", Context.MODE_PRIVATE);
        }

        @Override
        public AppSettings get(String pkg) {
            AppSettings d = AppSettings.DEFAULT;
            String bar = prefs.getString(pkg + "/bar", d.windowBar());
            if (!bar.equals(AppSettings.BAR_SYSTEM) && !bar.equals(AppSettings.BAR_SYSTEM_NAVIGATION)) {
                bar = AppSettings.BAR_ATL;
            }
            int sdk = prefs.getInt(pkg + "/sdk", 0);
            boolean known = false;
            for (int s : AppSettings.SDK_CHOICES) known |= s == sdk;
            return new AppSettings(bar, known ? sdk : 0, prefs.getBoolean(pkg + "/debug", false),
                    prefs.getBoolean(pkg + "/debug_full", false), prefs.getBoolean(pkg + "/mouse_as_touch", false));
        }

        @Override
        public void put(String pkg, AppSettings s) {
            prefs.edit().putString(pkg + "/bar", s.windowBar()).putInt(pkg + "/sdk", s.sdk())
                    .putBoolean(pkg + "/debug", s.debug()).putBoolean(pkg + "/debug_full", s.debugFull())
                    .putBoolean(pkg + "/mouse_as_touch", s.mouseAsTouch()).apply();
        }

        @Override
        public void remove(String pkg) {
            prefs.edit().remove(pkg + "/bar").remove(pkg + "/sdk").remove(pkg + "/debug").remove(pkg + "/debug_full")
                    .remove(pkg + "/mouse_as_touch").apply();
        }
    }
}
