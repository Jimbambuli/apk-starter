package io.github.jimbambuli.apkstarter;

import android.app.Application;

import com.google.android.material.color.DynamicColors;

/** Follows the desktop theme: Material You colours from the system's accent colour (in Weg C from the desktop's,
 *  via the settings portal), light or dark from the system's night mode (Theme.Material3.DayNight). */
public class StarterApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        DynamicColors.applyToActivitiesIfAvailable(this);
    }
}
