package probe;

import java.util.List;
import java.util.Map;

/**
 * The desktop's look as AOSP's settings have it: dark mode (UiModeManagerService's night mode -> Configuration.uiMode),
 * contrast (Settings.Secure.CONTRAST_LEVEL, UiModeManager.getContrast) and text size (Settings.System.FONT_SCALE ->
 * Configuration.fontScale), from the Settings portal, read when the configuration is first needed:
 * org.freedesktop.appearance color-scheme (1 prefers dark) and contrast (1 higher: contrast level 1). The text size is no
 * key of the portal; it comes from the desktop's own namespace that the portal backends give out: GNOME (gtk/gnome
 * backend) org.gnome.desktop.interface text-scaling-factor, KDE (kde backend) the point size of org.kde.kdeglobals.General
 * font against the default of Plasma's font settings, 10 pt. A change (SettingChanged) goes to every process as
 * ATMS.updateConfigurationLocked sends it (ConfigurationChangeItem; the activities follow in their window layer), the
 * contrast to UiModeManager's callbacks. Without a portal: AOSP's defaults (no night mode, contrast 0, font scale 1).
 */
final class DesktopLook {
    static final String SETTINGS = "org.freedesktop.portal.Settings", APPEARANCE = "org.freedesktop.appearance",
            GNOME = "org.gnome.desktop.interface", KDE = "org.kde.kdeglobals.General";
    static final float KDE_DEFAULT_PT = 10f;
    private static boolean read, night;
    private static float contrast, gnomeScale = -1f, kdeScale = -1f;
    private static Dbus bus;

    static synchronized boolean night() { ensure(); return night; }
    static synchronized float contrast() { ensure(); return contrast; }
    static synchronized float fontScale() { ensure(); return gnomeScale > 0 ? gnomeScale : kdeScale > 0 ? kdeScale : 1f; }

    /** Once: ReadAll of the three namespaces, and SettingChanged from then on (no portal: an error at once, defaults). */
    @SuppressWarnings("unchecked")
    private static void ensure() {
        if (read) return;
        read = true;
        try {
            bus = Dbus.session();
            bus.subscribe(Portal.NAME, Portal.PATH, SETTINGS, "SettingChanged", (p, i, m, a) -> changed((String) a[0], (String) a[1], a[2]));
            Map<String, Map<String, Object>> all = (Map<String, Map<String, Object>>) bus.call(Portal.NAME, Portal.PATH, SETTINGS, "ReadAll", "as",
                    List.of(APPEARANCE, GNOME, KDE))[0];
            for (Map.Entry<String, Map<String, Object>> n : all.entrySet())
                for (Map.Entry<String, Object> k : n.getValue().entrySet()) set(n.getKey(), k.getKey(), k.getValue());
            D.log("broker: look " + describe());
        } catch (Dbus.Error | RuntimeException e) {
            D.log("broker: look: no settings portal (" + e.getMessage() + "), AOSP defaults");
            if (bus != null) { bus.close(); bus = null; }
        }
    }

    /** One key; true if it changed a value used here. */
    private static boolean set(String ns, String key, Object v) {
        boolean n0 = night; float c0 = contrast, g0 = gnomeScale, k0 = kdeScale;
        if (ns.equals(APPEARANCE) && key.equals("color-scheme") && v instanceof Number) night = ((Number) v).intValue() == 1;
        else if (ns.equals(APPEARANCE) && key.equals("contrast") && v instanceof Number) contrast = ((Number) v).intValue() == 1 ? 1f : 0f;
        else if (ns.equals(GNOME) && key.equals("text-scaling-factor") && v instanceof Number) gnomeScale = ((Number) v).floatValue();
        else if (ns.equals(KDE) && key.equals("font") && v instanceof String) kdeScale = kdePoints((String) v) / KDE_DEFAULT_PT;
        return n0 != night || c0 != contrast || g0 != gnomeScale || k0 != kdeScale;
    }

    /** QFont::toString: "family,pointSize,pixelSize,...": the point size, -1 if there is none. */
    static float kdePoints(String font) {
        String[] f = font.split(",");
        try { return f.length > 1 ? Float.parseFloat(f[1]) : -1f; } catch (NumberFormatException e) { return -1f; }
    }

    private static void changed(String ns, String key, Object v) {
        float c0, f0; boolean n0;
        synchronized (DesktopLook.class) {
            c0 = contrast; n0 = night; f0 = fontScale();
            if (!set(ns, key, v)) return;
            D.log("broker: look changed " + ns + " " + key + ": " + describe());
        }
        if (n0 != night() || f0 != fontScale()) Am.configurationChanged();
        if (c0 != contrast()) Services.UiMode.contrastChanged(contrast());
    }

    private static String describe() {
        return "night " + night + " contrast " + contrast + " fontScale " + (gnomeScale > 0 ? gnomeScale : kdeScale > 0 ? kdeScale : 1f);
    }
}
