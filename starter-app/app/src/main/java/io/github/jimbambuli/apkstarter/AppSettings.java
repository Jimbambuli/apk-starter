package io.github.jimbambuli.apkstarter;

/** The Weg-C-specific settings of one app (what the GTK starter keeps in settings.json). Android itself has no
 *  place for them; the broker will read them later through {@link AppSettingsStore}. */
public record AppSettings(String windowBar, int sdk, boolean debug, boolean debugFull, boolean mouseAsTouch) {
    /** Window bar: the app's own bar with a back button, the desktop's, the desktop's plus a navigation bar. */
    public static final String BAR_ATL = "atl", BAR_SYSTEM = "system", BAR_SYSTEM_NAVIGATION = "system-navigation";
    /** The Android versions (SDK levels) an app can be pinned to; 0 = its target SDK. */
    public static final int[] SDK_CHOICES = {36, 35, 34};
    public static final AppSettings DEFAULT = new AppSettings(BAR_ATL, 0, false, false, false);
}
