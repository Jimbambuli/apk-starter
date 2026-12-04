package io.github.jimbambuli.apkstarter;

import android.content.ContentResolver;
import android.net.Uri;
import android.os.Bundle;

/** The per-app settings and menu entries that Android has no place for: the system's content provider keeps them and
 *  takes them over at the app's next start (only for this app and the shell). Blocks. */
final class AppSettingsStore {
    private static final Uri PROVIDER = Uri.parse("content://io.github.jimbambuli.apkstarter.config");
    private final ContentResolver resolver;

    AppSettingsStore(ContentResolver resolver) {
        this.resolver = resolver;
    }

    /** null: not here (an Android that has no such provider, or the app is gone). */
    AppSettings get(String pkg) {
        Bundle b = call("get", pkg, null);
        if (b == null) return null;
        String sdk = b.getString("sdk"), debug = b.getString("debug");
        return new AppSettings(sdk == null ? 0 : Integer.parseInt(sdk), "debug".equals(debug), "full".equals(debug),
                b.getString("mouse") != null, (Boolean) b.get("menu_entry"), b.getBoolean("preparing"), b.getString("bar"));
    }

    /** value null: the default. */
    void put(String pkg, String key, String value) {
        Bundle b = new Bundle();
        b.putString(key, value);
        call("put", pkg, b);
    }

    /** The Android services are kept ready, also with nothing to do (they start with the desktop session); null: not here. */
    Boolean background(String starter) {
        Bundle b = call("get", starter, null);
        return b == null ? null : (Boolean) (b.getString("background") != null);
    }

    void background(String starter, boolean on) {
        put(starter, "background", on ? "1" : null);
    }

    /** Adds or removes the menu entry; whether there is one then (null: the desktop asks the user, or it is not known). */
    Boolean menu(String pkg, boolean on) {
        Bundle b = new Bundle();
        b.putBoolean("on", on);
        Bundle r = call("menu", pkg, b);
        return r == null ? null : (Boolean) r.get("menu_entry");
    }

    /** What an app that may not install by itself wants to install: package, label, version, installer; null: nothing. */
    Bundle session(int id) {
        Bundle b = new Bundle();
        b.putInt("id", id);
        return call("session", null, b);
    }

    private Bundle call(String method, String pkg, Bundle args) {
        try {
            return resolver.call(PROVIDER, method, pkg, args);
        } catch (IllegalArgumentException | SecurityException e) {
            return null;
        }
    }
}
