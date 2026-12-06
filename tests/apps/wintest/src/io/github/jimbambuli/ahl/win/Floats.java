package io.github.jimbambuli.ahl.win;
/** Dialog-themed. */
public class Floats extends Main {
    @Override void content() {
        setContentView(column(android.graphics.Color.WHITE, block(0xff00ff88, "in floats", this::finish)), new android.view.ViewGroup.LayoutParams(dp(200), dp(120)));
    }
}
