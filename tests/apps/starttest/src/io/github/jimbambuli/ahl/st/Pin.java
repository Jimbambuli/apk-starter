package io.github.jimbambuli.ahl.st;

import android.app.Activity;
import android.content.pm.LauncherApps;
import android.os.Bundle;

/** In the starter app's place (startertest.sh): the default launcher's confirmation of a pin request
 *  (ACTION_CONFIRM_PIN_SHORTCUT, ACTION_CONFIRM_PIN_APPWIDGET), accepted at once as a user would. */
public class Pin extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LauncherApps.PinItemRequest r = getSystemService(LauncherApps.class).getPinItemRequest(getIntent());
        if (r == null) { Starter.log("pin no request"); finish(); return; }
        String what = r.getRequestType() == LauncherApps.PinItemRequest.REQUEST_TYPE_SHORTCUT
                ? "shortcut " + r.getShortcutInfo().getId() + " " + r.getShortcutInfo().getShortLabel() : "appwidget";
        Starter.log("pin " + what + " valid " + r.isValid() + " accepted " + r.accept());
        finish();
    }
}
