package io.github.jimbambuli.ahl.evtest;

/** Manifest receiver of the system broadcasts that reach apps targeting O or later (POWER_CONNECTED must not). */
public class Manifest extends android.content.BroadcastReceiver {
    @Override public void onReceive(android.content.Context c, android.content.Intent in) {
        Main.log("manifest " + in.getAction() + " zone " + java.util.TimeZone.getDefault().getID() + " locale " + java.util.Locale.getDefault().toLanguageTag());
    }
}
