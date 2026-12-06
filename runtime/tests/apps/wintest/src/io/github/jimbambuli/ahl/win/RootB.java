package io.github.jimbambuli.ahl.win;
/** W1 "client": over Root in its task, same affinity: finishAffinity ends both. */
public class RootB extends Main {
    @Override void content() { setContentView(column(0xffeeeeee, block(0xff444444, "rootb", () -> { }))); }
    @Override protected void onResume() {
        super.onResume();
        if (Up.phase == 7) { Up.phase = 8; log("client finishAffinity"); finishAffinity(); }
    }
}
