package org.wegc.split;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;
import java.util.Arrays;

/** Shows its label (from the language split when the desktop speaks German) and logs it with its splits. */
public class Main extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        CharSequence label = getApplicationInfo().loadLabel(getPackageManager());
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(32);
        setContentView(t);
        Log.i("SPLIT", "SPLIT label " + label + " locale " + getResources().getConfiguration().getLocales()
                + " splits " + Arrays.toString(getApplicationInfo().splitNames));
    }
}
