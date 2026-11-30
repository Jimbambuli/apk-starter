package io.github.jimbambuli.apkstarter;

/** The settings of one app; menuEntry null: not known. */
record AppSettings(int sdk, boolean debug, boolean debugFull, boolean mouseAsTouch, Boolean menuEntry, boolean preparing) {
    /** The Android versions (SDK levels) an app can be pinned to; 0 = the system's own. */
    static final int[] SDK_CHOICES = {36, 35, 34};
}
