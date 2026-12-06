package io.github.jimbambuli.ahl.hello;

/** Not exported: only the app itself may start it (also the target of the test notification's PendingIntent). */
public class Hidden extends android.app.Activity {
    @Override protected void onCreate(android.os.Bundle b) {
        super.onCreate(b);
        System.err.println("HELLO Hidden onCreate from " + getIntent());
        android.widget.TextView t = new android.widget.TextView(this);
        t.setText("Opened from the notification");
        setContentView(t);
    }
}
