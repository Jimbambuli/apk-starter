package io.github.jimbambuli.apkstarter;

/** The settings of one app; menuEntry null: not known; bar: the window bar (back, system, nav), null: none chosen. */
record AppSettings(int sdk, boolean debug, boolean debugFull, boolean mouseAsTouch, Boolean menuEntry, boolean preparing,
                   String bar) {
    /** The window bar's values (the runtime's app config "bar"): with Back, from the system, + navigation bar. */
    static final String[] BARS = {"back", "system", "nav"};
    /** The Android versions (SDK levels) an app can be pinned to; 0 = the system's own. */
    static final int[] SDK_CHOICES = {36, 35, 34};
}
