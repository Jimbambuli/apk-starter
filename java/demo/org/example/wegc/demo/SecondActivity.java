package org.example.wegc.demo;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class SecondActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setTitle("Weg C second");
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this); t.setText("Second activity, own toplevel"); l.addView(t);
        Button close = new Button(this); close.setText("Finish");
        close.setOnClickListener(v -> { MainActivity.log("second finish"); finish(); });
        l.addView(close);
        setContentView(l);
    }
    @Override protected void onResume() { super.onResume(); MainActivity.log("resumed second"); }
    @Override protected void onDestroy() { super.onDestroy(); MainActivity.log("second destroyed"); }
}
