package io.github.jimbambuli.ahl.share;

import android.app.Activity;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import android.widget.*;

/** Choosers and desktop targets (public SDK): open a link (two candidates), open and share a file of its provider. */
public class Main extends Activity {
    static void log(String s) { System.err.println("SH " + s); }
    static final Uri FILE = Uri.parse("content://io.github.jimbambuli.ahl.share.files/note.txt"), PIC = Uri.parse("content://io.github.jimbambuli.ahl.share.files/bild.png");
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.VERTICAL);
        button(l, "Open link", new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.org/a?b=c")));
        button(l, "Open file", new Intent(Intent.ACTION_VIEW).setDataAndType(PIC, "image/png").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        button(l, "Open without grant", new Intent(Intent.ACTION_VIEW).setDataAndType(PIC, "image/png"));
        button(l, "Share text", Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Hallo Welt").putExtra(Intent.EXTRA_SUBJECT, "Betreff"), "Teilen"));
        button(l, "Share file", Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, PIC).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null));
        button(l, "Write mail", new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:a@example.org?subject=Gruss")).putExtra(Intent.EXTRA_TEXT, "Text"));
        setContentView(l);
        log("resolve https " + getPackageManager().resolveActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.org/")), 0).activityInfo.name);
    }
    void button(LinearLayout l, String t, Intent i) {
        Button b = new Button(this); b.setText(t); b.setAllCaps(false);
        b.setOnClickListener(v -> { try { startActivity(i); log("started " + t); } catch (RuntimeException e) { log("FAILED " + t + " " + e); } });
        l.addView(b);
    }
    public static class Viewer extends Activity {
        @Override protected void onCreate(Bundle b) { super.onCreate(b); log("viewer " + getIntent().getData() + " referrer " + getReferrer()); finish(); }
    }
    public static class Receiver extends Activity {
        @Override protected void onCreate(Bundle b) { super.onCreate(b); log("receiver " + getIntent().getStringExtra(Intent.EXTRA_TEXT)); finish(); }
    }
}
