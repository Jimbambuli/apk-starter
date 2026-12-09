package io.github.jimbambuli.apkstarter;

import android.app.Activity;

/**
 * The home screen (role android.app.role.HOME), kept apart from the starter's own window: the desktop shows no window for
 * the home task (its launcher and its windows are the desktop's), so the starter's MainActivity is an ordinary task with a
 * window of its own. As a device's FallbackHome beside Settings: it shows nothing and stays.
 */
public class HomeActivity extends Activity {
}
