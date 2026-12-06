package io.github.jimbambuli.ahl.win;
/** W1 "client": started by Up for a result, ended by Up (Activity.finishActivity). */
public class UpSub extends Main {
    @Override void content() { setContentView(column(0xffeeeeee, block(0xff444444, "sub", () -> { }))); }
}
