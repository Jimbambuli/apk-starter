package io.github.jimbambuli.ahl.win;
/** Translucent: a panel of 200x120 dp over the activity below, which shows around it. */
public class Over extends Main {
    @Override void content() {
        android.widget.FrameLayout f = new android.widget.FrameLayout(this);
        f.addView(column(0xffddeeff, block(0xff8800ff, "in over", this::popup), block(0xff663300, "end over", this::finish)),
                new android.widget.FrameLayout.LayoutParams(dp(200), dp(120), android.view.Gravity.BOTTOM | android.view.Gravity.END));
        setContentView(f);
    }
}
