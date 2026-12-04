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
 * contrast to UiModeManager's callbacks. The accent color (accent-color, sRGB 0..1) is the seed of Dynamic Color
 * (DesktopAccent), with the contrast level; a new overlay goes to every process as OMS/AMS send it (ApplicationInfo with
 * the overlay paths, then the configuration with a new assets sequence). Without a portal: AOSP's defaults (no night
 * mode, contrast 0, font scale 1, no dynamic color).
 */
final class DesktopLook {
    static final String SETTINGS = "org.freedesktop.portal.Settings", APPEARANCE = "org.freedesktop.appearance",
            GNOME = "org.gnome.desktop.interface", KDE = "org.kde.kdeglobals.General", GNOME_WM = "org.gnome.desktop.wm.preferences";
    static final float KDE_DEFAULT_PT = 10f;
    private static boolean read, night;
    private static Integer accent;   // ARGB, null: none or out of range
    private static float contrast, gnomeScale = -1f, kdeScale = -1f;
    private static String buttonLayout;   // GNOME button-layout ("appmenu:minimize,maximize,close"), null: none given
    private static Dbus bus;

    static synchronized boolean night() { ensure(); return night; }
    static synchronized float contrast() { ensure(); return contrast; }
    /** The order of the window buttons the desktop gives out (GNOME button-layout, 9d), null: none. */
    static synchronized String buttonLayout() { ensure(); return buttonLayout; }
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
                    List.of(APPEARANCE, GNOME, "org.kde.kdeglobals.*", GNOME_WM))[0];   // all of KDE's groups: the header's look (HeaderLook)
            for (Map.Entry<String, Map<String, Object>> n : all.entrySet())
                for (Map.Entry<String, Object> k : n.getValue().entrySet()) set(n.getKey(), k.getKey(), k.getValue());
            D.log("broker: look " + describe());
            DesktopAccent.update(accent, contrast);
        } catch (Dbus.Error | RuntimeException e) {
            D.log("broker: look: no settings portal (" + e.getMessage() + "), AOSP defaults");
            if (bus != null) { bus.close(); bus = null; }
        }
    }

    /** One key; true if it changed a value used here. */
    private static final Map<String, Map<String, Object>> ALL = new java.util.TreeMap<>();
    /** What the portal gave out of the namespaces read, by namespace and key (a copy). */
    static synchronized Map<String, Map<String, Object>> all() {
        ensure();
        Map<String, Map<String, Object>> c = new java.util.TreeMap<>();
        for (Map.Entry<String, Map<String, Object>> n : ALL.entrySet()) c.put(n.getKey(), new java.util.TreeMap<>(n.getValue()));
        return c;
    }

    private static boolean set(String ns, String key, Object v) {
        ALL.computeIfAbsent(ns, n -> new java.util.TreeMap<>()).put(key, v);
        boolean n0 = night; float c0 = contrast, g0 = gnomeScale, k0 = kdeScale; Integer a0 = accent;
        if (ns.equals(APPEARANCE) && key.equals("color-scheme") && v instanceof Number) night = ((Number) v).intValue() == 1;
        else if (ns.equals(APPEARANCE) && key.equals("contrast") && v instanceof Number) contrast = ((Number) v).intValue() == 1 ? 1f : 0f;
        else if (ns.equals(GNOME) && key.equals("text-scaling-factor") && v instanceof Number) gnomeScale = ((Number) v).floatValue();
        else if (ns.equals(KDE) && key.equals("font") && v instanceof String) kdeScale = kdePoints((String) v) / KDE_DEFAULT_PT;
        else if (ns.equals(APPEARANCE) && key.equals("accent-color") && v instanceof Object[]) accent = argb((Object[]) v);
        else if (ns.equals(GNOME_WM) && key.equals("button-layout") && v instanceof String) buttonLayout = (String) v;   // (new processes take it)
        return n0 != night || c0 != contrast || g0 != gnomeScale || k0 != kdeScale || !java.util.Objects.equals(a0, accent);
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
        boolean assets;
        synchronized (DesktopLook.class) { assets = DesktopAccent.update(accent, contrast); }
        if (assets) Am.applicationInfoChanged();
        if (assets || n0 != night() || f0 != fontScale()) Am.configurationChanged(assets);
        if (c0 != contrast()) Services.UiMode.contrastChanged(contrast());
    }

    /** accent-color: (ddd) sRGB, each 0..1; out of range means none (portal specification). */
    static Integer argb(Object[] v) {
        int c = 0xff;
        for (int i = 0; i < 3; i++) {
            double d = v.length > i && v[i] instanceof Number ? ((Number) v[i]).doubleValue() : -1;
            if (d < 0 || d > 1) return null;
            c = c << 8 | (int) Math.round(d * 255);
        }
        return c;
    }

    private static String describe() {
        return "night " + night + " contrast " + contrast + " accent " + (accent == null ? "none" : "#" + Integer.toHexString(accent)) + " fontScale " + (gnomeScale > 0 ? gnomeScale : kdeScale > 0 ? kdeScale : 1f) + (buttonLayout == null ? "" : " buttons " + buttonLayout);
    }
}
