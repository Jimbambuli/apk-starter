package org.example.wegc.demo;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.TextView;

/** Demo for the window layer: a second activity (own toplevel), an activity dialog, a popup menu, text fields. */
public class MainActivity extends Activity {
    static void log(String s) { System.err.println("DEMO " + s); }
    TextView status;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setTitle("Weg C demo");
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(24, 24, 24, 24);
        status = new TextView(this);
        l.addView(status);
        Button second = new Button(this); second.setText("Second activity");
        second.setOnClickListener(v -> { log("start second"); startActivity(new Intent(this, SecondActivity.class)); });
        l.addView(second);
        Button dialog = new Button(this); dialog.setText("Show dialog");
        dialog.setOnClickListener(v -> {
            new AlertDialog.Builder(this).setTitle("Activity dialog").setMessage("Shown inside the app window")
                    .setPositiveButton("OK", (d, w) -> log("dialog OK"))
                    .setNegativeButton("Cancel", (d, w) -> log("dialog Cancel"))
                    .setOnDismissListener(d -> log("dialog dismissed")).show();
            log("dialog shown");
        });
        l.addView(dialog);
        Button menu = new Button(this); menu.setText("Show menu");
        menu.setOnClickListener(v -> {
            PopupMenu p = new PopupMenu(this, v);
            for (int i = 1; i <= 3; i++) p.getMenu().add("Menu item " + i);
            p.setOnMenuItemClickListener(i -> { log("menu " + i.getTitle()); return true; });
            p.setOnDismissListener(m -> log("menu dismissed"));
            p.show();
            log("menu shown");
        });
        l.addView(menu);
        EditText src = new EditText(this); src.setText("Primary selection text"); l.addView(src);
        EditText dst = new EditText(this); dst.setHint("Middle click pastes here");
        dst.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int c, int d) {}
            public void onTextChanged(CharSequence s, int a, int c, int d) {}
            public void afterTextChanged(android.text.Editable s) { log("dst text \"" + s + "\""); }
        });
        l.addView(dst);
        ProgressBar spin = new ProgressBar(this); spin.setIndeterminate(true); l.addView(spin);   // continuous frames
        setContentView(l);
        report("create", getResources().getConfiguration());
    }

    void report(String why, Configuration c) {
        String s = String.format("%s %dx%d dp, density %d, %s", why, c.screenWidthDp, c.screenHeightDp, c.densityDpi,
                c.orientation == Configuration.ORIENTATION_LANDSCAPE ? "landscape" : "portrait");
        status.setText(s);
        log("config " + s + " bounds " + c.windowConfiguration.getBounds());
    }

    @Override public void onConfigurationChanged(Configuration c) { super.onConfigurationChanged(c); report("changed", c); }
    @Override protected void onResume() { super.onResume(); log("resumed main"); }
    @Override public void onWindowFocusChanged(boolean f) { log("main focus " + f); }
}
