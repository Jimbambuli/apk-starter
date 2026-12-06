package io.github.jimbambuli.ahl.st;

import android.app.Activity;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Bundle;

/** In the place of the starter's question before an install: yes to the first, no to the second. */
public class Confirm extends Activity {
    static int n;
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Bundle x = new Bundle();
        int id = getIntent().getIntExtra(PackageInstaller.EXTRA_SESSION_ID, 0);
        x.putInt("id", id);
        Bundle r = getContentResolver().call(Uri.parse("content://io.github.jimbambuli.apkstarter.config"), "session", null, x);
        Starter.log("confirm " + (r == null ? null : r.getString("package") + " " + r.getString("label") + " " + r.getString("version") + " from " + r.getString("installer")));
        try {
            PackageInstaller.class.getMethod("setPermissionsResult", int.class, boolean.class).invoke(getPackageManager().getPackageInstaller(), id, n++ == 0);
        } catch (ReflectiveOperationException e) { Starter.log("confirm " + e); }
        finish();
    }
}
