package io.github.jimbambuli.ahl.win;
/** Translucent, with nothing but a dialog (shown in onCreate). */
public class Asks extends Main {
    @Override void content() {
        getWindow().setLayout(-2, -2);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        ask(0xffff00ff, "in asks", this::finish);
    }
}
