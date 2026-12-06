package io.github.jimbambuli.ahl.dev;

import android.app.Activity;
import android.os.Bundle;

/** Started for a tag by the manifest. */
public class Tags extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Nfc.intent("manifest " + getPackageName(), getIntent());
        finish();
    }
}
