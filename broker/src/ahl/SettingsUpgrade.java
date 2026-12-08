package ahl;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.UserInfo;
import android.content.res.Resources;
import android.os.Environment;
import android.os.UserManager;
import android.provider.Settings;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The product's upgrade steps of Android's settings (AHL draft 7.3 §4 Energie): a world set up with an earlier version keeps
 * its settings, and SettingsProvider applies a changed default of the product's overlay only to a new settings database. As
 * SettingsProvider's own steps (UpgradeController.onUpgradeLocked): per user, each step once and in order, the world's
 * version of these steps in /data/system/users/USER/ahl_settings_version (beside SettingsProvider's files, which carry its
 * own version). A step updates a setting that still has the default of before, as AOSP's step 129 does with the long-press
 * timeout ("If unchanged from the old default, update to the new default"): a value the user chose stays.
 */
final class SettingsUpgrade {
    static final String PROVIDER = "com.android.providers.settings";
    static final int VERSION = 1;

    static void run(Context ctx) throws Exception {
        Resources res = ctx.getPackageManager().getResourcesForApplication(PROVIDER);
        for (UserInfo u : ctx.getSystemService(UserManager.class).getAliveUsers()) upgrade(ctx.getContentResolver(), res, u.id);
    }

    private static void upgrade(ContentResolver cr, Resources res, int user) throws Exception {
        File f = new File(Environment.getUserSystemDirectory(user), "ahl_settings_version");
        int version = f.exists() ? Integer.parseInt(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim()) : 0;
        if (version >= VERSION) return;
        if (version < 1) {
            // 1: the screen-off timeout of the product (def_screen_off_timeout: the desktop decides when the user is away,
            // ahl.DesktopIdle) instead of AOSP's default before it
            update(cr, res, user, Settings.System.SCREEN_OFF_TIMEOUT, "60000", "def_screen_off_timeout");
        }
        Files.write(f.toPath(), (VERSION + "\n").getBytes(StandardCharsets.UTF_8));
        D.log("broker: settings of user " + user + " upgraded from version " + version + " to " + VERSION);
    }

    /** system setting name: the value of the integer resource def of SettingsProvider, if it is still old */
    private static void update(ContentResolver cr, Resources res, int user, String name, String old, String def) {
        String value = Settings.System.getStringForUser(cr, name, user);
        if (!old.equals(value)) { D.log("broker: settings of user " + user + ": " + name + "=" + value + " stays"); return; }
        String now = Integer.toString(res.getInteger(res.getIdentifier(def, "integer", PROVIDER)));
        Settings.System.putStringForUser(cr, name, now, user);
        D.log("broker: settings of user " + user + ": " + name + " " + old + " -> " + now + " (" + def + ")");
    }
}
