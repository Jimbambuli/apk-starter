package org.wegc.win;
import android.app.Dialog;
import android.os.Handler;
/** setTranslucent at run time (W14): an opaque activity (manifest) with a panel of 200x160 dp at the bottom right: a dialog (whose
 *  window info the composer gives), "turn" (setTranslucent(true), twice), "opaque" (setTranslucent(false)) and "end glass". */
public class Glass extends Main {
    @Override void content() {
        android.widget.FrameLayout f = new android.widget.FrameLayout(this);
        f.addView(column(0xffffeedd, block(0xff00ccff, "glass dialog", () -> infos(ask(0xffff8800, "in dialog", () -> { }))),
                block(0xff99cc00, "glass turn", this::turn),
                block(0xff006633, "glass opaque", () -> log("opaque " + setTranslucent(false))), block(0xff663366, "end glass", this::finish)),
                new android.widget.FrameLayout.LayoutParams(dp(200), dp(160), android.view.Gravity.BOTTOM | android.view.Gravity.END));
        setContentView(f);
    }
    void turn() {   // as an app that shows what is below it from now on: no background, then translucent
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        boolean a = setTranslucent(true), b = setTranslucent(true);
        log("translucent " + a + " again " + b);
    }
    /** The windows the composer gives a WindowInfosListener (WindowInfosListenerForTest), the newest list, from the start. */
    volatile java.util.List<?> windows = java.util.List.of();
    @Override protected void onCreate(android.os.Bundle b) {
        super.onCreate(b);
        try {
            Class<?> c = Class.forName("android.window.WindowInfosListenerForTest");
            java.util.function.Consumer<java.util.List<?>> k = list -> windows = list;
            c.getMethod("addWindowInfosListener", java.util.function.Consumer.class).invoke(c.getConstructor().newInstance(), k);
        } catch (ReflectiveOperationException e) { log("infos " + (e.getCause() != null ? e.getCause() : e)); }
    }
    /** A second after the dialog shows: its frame, and the frames the window infos have then. */
    void infos(Dialog d) {
        new Handler(getMainLooper()).postDelayed(() -> {
            android.view.View v = d.getWindow().getDecorView();
            log("dialog frame " + v.getWidth() + "x" + v.getHeight());
            for (Object i : windows) {
                try {
                    android.graphics.Rect r = (android.graphics.Rect) i.getClass().getField("bounds").get(i);
                    log("info " + i.getClass().getField("name").get(i) + " " + r.width() + "x" + r.height());
                } catch (ReflectiveOperationException e) { log("info " + e); }
            }
        }, 1000);
    }
}
