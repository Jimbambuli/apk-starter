package probe;

import android.os.Bundle;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The app header "with Back" in the desktop's style (W2b, decision A3 "as 0.9.5": there ATL's GTK header bar with a back
 * button took the desktop's look, as GTK does with client-side decorations). What it takes, from the Settings portal
 * (DesktopLook reads it) and the desktop's icon theme:
 * - KDE (kde backend, org.kde.kdeglobals.*): the colors KWin's Breeze decoration paints its title bar in (the color
 *   scheme's Colors:Header, active and [Inactive]; without them [WM] active/inactiveBackground/Foreground), the title font
 *   ([WM] activeFont, else [General] font; Plasma's default Noto Sans 10), the icon theme ([Icons] Theme, default breeze);
 *   the height is KWin's (Breeze: computed from that font in the app, Caption), the buttons in the order GTK has from
 *   KDE (button-layout, see below; else KWin's default).
 * - GNOME (gtk/gnome backend, org.gnome.desktop.interface): libadwaita's header bar (its colors light and dark, 47 px,
 *   the title bold in font-name), the icon theme (icon-theme, default Adwaita), button-layout (9d): as GTK 4 on Wayland
 *   reads it in a GNOME session, from the Settings portal (gdksettings-wayland.c: org.gnome.desktop.wm.preferences).
 * Icons by the Freedesktop icon theme specification (16 px, symbolic first as GTK's header bar asks for them, then the
 * plain name; Inherits, hicolor last) in the desktop's data dirs (in a Flatpak also the host's, /run/host), drawn by
 * librsvg (libwegc_look) and handed to the app as pixels (tinted there with the header's text color, as GTK colors
 * symbolic icons). Fonts by fontconfig. Neither KDE nor GNOME given out: none, the app keeps WMShell's header.
 */
final class HeaderLook {
    static final String[] ICONS = {"go-previous", "window-minimize", "window-maximize", "window-restore", "window-close"};
    static final int ICON_PX = 48;   // drawn for a scale up to 3 (16 logical px), scaled down in the app
    private static String key;
    private static Bundle made;
    private static boolean lib;

    static native int[] nRenderSvg(String path, int size);
    static native String nFontFile(String family, int weight);

    /** Its values for an app's core settings (Am.coreSettings); nothing if the desktop gives no style. */
    static synchronized void put(Bundle d) {
        Map<String, Map<String, Object>> all = DesktopLook.all();
        String k = all.toString() + DesktopLook.night();
        if (!k.equals(key)) { key = k; made = make(all, DesktopLook.night()); }
        if (made != null) d.putAll(made);
    }

    private static Bundle make(Map<String, Map<String, Object>> all, boolean night) {
        Map<String, Object> general = ns(all, "org.kde.kdeglobals.General"), wm = ns(all, "org.kde.kdeglobals.WM"),
                header = ns(all, "org.kde.kdeglobals.Colors:Header"), inactive = ns(all, "org.kde.kdeglobals.Colors:Header][Inactive"),
                icons = ns(all, "org.kde.kdeglobals.Icons"), gnome = ns(all, DesktopLook.GNOME);
        boolean kde = all.keySet().stream().anyMatch(n -> n.startsWith("org.kde.kdeglobals."));
        Bundle b = new Bundle();
        String family, theme; float pt; boolean bold;
        if (kde) {
            Integer bg = rgb(header.get("BackgroundNormal")), fg = rgb(header.get("ForegroundNormal"));
            Integer bg2 = rgb(inactive.get("BackgroundNormal")), fg2 = rgb(inactive.get("ForegroundNormal"));
            if (bg == null || fg == null) { bg = rgb(wm.get("activeBackground")); fg = rgb(wm.get("activeForeground")); bg2 = fg2 = null; }
            if (bg2 == null || fg2 == null) { bg2 = rgb(wm.get("inactiveBackground")); fg2 = rgb(wm.get("inactiveForeground")); }
            if (bg == null || fg == null) { D.log("broker: header look: KDE without title bar colors, WMShell's header"); return null; }
            b.putString("wegc_look", "kde");
            b.putInt("wegc_look_bg", bg); b.putInt("wegc_look_fg", fg);
            // unfocused: KWin's Breeze keeps title and symbols in the focused color (measured on KCalc, Breeze light and dark,
            // W2c), only the bar takes the inactive background
            b.putInt("wegc_look_bg2", bg2 != null ? bg2 : bg); b.putInt("wegc_look_fg2", fg);
            // W2c: the window as KWin's Breeze shows KCalc (measured on white): corners of 6 px, a shadow 12 px down, blur
            // 43 px (a Gaussian of sigma 21.5), 79 % black focused and 42 % unfocused; a 1 px outline of the bar's color
            // with 20 % of the title color; the band to resize from 8 px (not measured)
            b.putString("wegc_look_window", "6,8, 12,43,0,201, 0,0,0,0, 0,0,0,0, 12,43,0,107, 0,0,0,0, 0,0,0,0, "
                    + mix(bg, fg, 0.2f) + "," + mix(bg2 != null ? bg2 : bg, fg, 0.2f));
            String font = str(wm.get("activeFont"), str(general.get("font"), "Noto Sans,10"));
            family = font.split(",")[0]; pt = DesktopLook.kdePoints(font) > 0 ? DesktopLook.kdePoints(font) : 10f; bold = false;
            theme = str(icons.get("Theme"), "breeze");
            // the order as GTK's programs (Firefox) take it under KDE: kde-gtk-config writes KWin's order (kwinrc, not in the
            // portal) as GTK's gtk-decoration-layout and GSettings' button-layout; the latter the Settings portal gives out
            // (kde-portals.conf: Settings=kde;gtk). Not given: KWin's default
            String layout = DesktopLook.buttonLayout();
            b.putString("wegc_look_buttons", layout != null ? layout : ":minimize,maximize,close");
        } else if (!gnome.isEmpty()) {   // GNOME, and any desktop whose Settings portal is GTK's (Xfce, Cinnamon, ...): as GTK 4's windows look there
            // as GNOME's own programs: libadwaita's header bar (W2c; 0.9.5 had GTK 3's), measured on a libadwaita 1.10 window
            // (AdwHeaderBar) under mutter: flat, no line below it (AdwToolbarView's default), light #fafafb with the text
            // color rgb(0 0 6 / 80 %), dark #222226 with white; unfocused the same background, its contents at half opacity
            b.putString("wegc_look", "gnome");
            b.putInt("wegc_look_bg", night ? 0xff222226 : 0xfffafafb); b.putInt("wegc_look_fg", night ? 0xffffffff : 0xcc000006);
            b.putInt("wegc_look_bg2", night ? 0xff222226 : 0xfffafafb); b.putInt("wegc_look_fg2", night ? 0x80ffffff : 0x66000006);
            b.putInt("wegc_look_h", 47); b.putInt("wegc_look_back", 32);   // libadwaita's style sheet: 47 px; Back measured 32 px
            String font = str(gnome.get("font-name"), "Adwaita Sans 11");
            int sp = font.lastIndexOf(' ');
            family = sp > 0 ? font.substring(0, sp) : font; bold = true;
            try { pt = Float.parseFloat(font.substring(sp + 1)); } catch (NumberFormatException | StringIndexOutOfBoundsException e) { pt = 11f; }
            theme = str(gnome.get("icon-theme"), "Adwaita");
            String layout = DesktopLook.buttonLayout();
            b.putString("wegc_look_buttons", layout != null ? layout : "appmenu:close");   // GNOME's default
            // W2c: the window as libadwaita's window.csd (its style sheet, libadwaita 1.10): radius 15 px, box-shadows
            // 0 0 14px 5px 15 %, 0 0 5px 2px 10 %, 0 0 0 1px 5 % black; unfocused 0 0 10px 5px 8 %, 0 0 0 1px 5 %;
            // the band to resize from 12 px (GTK 4's resize handle, not looked up in its source)
            b.putString("wegc_look_window", "15,12, 0,14,5,38, 0,5,2,26, 0,0,1,13, 0,10,5,20, 0,0,1,13, 0,0,0,0, 0,0");
        } else return null;
        b.putInt("wegc_look_pt10", Math.round(pt * 10)); b.putInt("wegc_look_bold", bold ? 1 : 0);
        if (!lib) { try { System.loadLibrary("wegc_look"); lib = true; } catch (Throwable e) { D.log("broker: header look: " + e); } }
        String file = lib ? nFontFile(family, bold ? 700 : 400) : null;
        if (file != null) b.putString("wegc_look_font", file);
        StringBuilder found = new StringBuilder();
        List<File> chain = themes(theme);
        for (String name : ICONS) {
            String path = find(chain, name);
            int[] px = path != null && path.endsWith(".svg") && lib ? nRenderSvg(path, ICON_PX) : null;
            if (px == null) { found.append(' ').append(name).append(" -"); continue; }
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(px.length * 4);
            bb.asIntBuffer().put(px);
            b.putString("wegc_icon_" + name, ICON_PX + ":" + java.util.Base64.getEncoder().encodeToString(bb.array()));
            found.append(' ').append(name).append(' ').append(path);
        }
        D.log("broker: header look " + b.getString("wegc_look") + String.format(" bg #%08x fg #%08x, inactive #%08x #%08x", b.getInt("wegc_look_bg"),
                b.getInt("wegc_look_fg"), b.getInt("wegc_look_bg2"), b.getInt("wegc_look_fg2")) + ", font " + family + " " + pt + (bold ? " bold" : "")
                + " (" + file + "), icon theme " + theme + " (" + chain + "):" + found);
        return b;
    }

    /** A in B by F, opaque (KColorUtils::mix). */
    private static int mix(int a, int b, float f) {
        int r = Math.round(((a >> 16) & 255) * (1 - f) + ((b >> 16) & 255) * f), g = Math.round(((a >> 8) & 255) * (1 - f) + ((b >> 8) & 255) * f);
        return 0xff000000 | r << 16 | g << 8 | Math.round((a & 255) * (1 - f) + (b & 255) * f);
    }

    private static Map<String, Object> ns(Map<String, Map<String, Object>> all, String n) { Map<String, Object> m = all.get(n); return m != null ? m : Map.of(); }
    private static String str(Object v, String def) { return v instanceof String && !((String) v).isEmpty() ? (String) v : def; }
    /** A KDE color "r,g,b" (or "r,g,b,a"): ARGB. */
    static Integer rgb(Object v) {
        if (!(v instanceof String)) return null;
        String[] p = ((String) v).split(",");
        try {
            int a = p.length > 3 ? Integer.parseInt(p[3].trim()) : 255;
            return p.length >= 3 ? a << 24 | Integer.parseInt(p[0].trim()) << 16 | Integer.parseInt(p[1].trim()) << 8 | Integer.parseInt(p[2].trim()) : null;
        } catch (NumberFormatException e) { return null; }
    }

    // ---- the Freedesktop icon theme specification (lookup at 16 px, scale 1)

    /** The base directories: $XDG_DATA_HOME/icons, ~/.icons, $XDG_DATA_DIRS/icons, in a Flatpak the host's too. */
    static List<File> bases() {
        List<File> l = new ArrayList<>();
        String home = System.getenv("HOME"), dh = System.getenv("XDG_DATA_HOME"), dd = System.getenv("XDG_DATA_DIRS");
        if (dh != null) l.add(new File(dh, "icons")); else if (home != null) l.add(new File(home, ".local/share/icons"));
        if (home != null) l.add(new File(home, ".icons"));
        for (String d : (dd != null && !dd.isEmpty() ? dd : "/usr/local/share:/usr/share").split(":")) if (!d.isEmpty()) l.add(new File(d, "icons"));
        l.add(new File("/run/host/user-share/icons")); l.add(new File("/run/host/share/icons"));   // Flatpak: the host's icons
        l.removeIf(f -> !f.isDirectory());
        return l;
    }

    /** The theme and what it inherits, hicolor last: each as the first base directory that has its index.theme. */
    static List<File> themes(String name) {
        List<File> bases = bases(), out = new ArrayList<>();
        List<String> todo = new ArrayList<>(List.of(name));
        for (int i = 0; i < todo.size() && i < 20; i++) {
            for (File base : bases) {
                File t = new File(base, todo.get(i));
                if (!new File(t, "index.theme").isFile() || out.contains(t)) continue;
                out.add(t);
                String inh = index(t).getOrDefault("Icon Theme", Map.of()).get("Inherits");
                if (inh != null) for (String n : inh.split(",")) if (!n.isBlank() && !todo.contains(n.trim())) todo.add(n.trim());
                break;
            }
            if (i == todo.size() - 1 && !todo.contains("hicolor")) todo.add("hicolor");
        }
        return out;
    }

    private static final Map<File, Map<String, Map<String, String>>> INDEX = new LinkedHashMap<>();
    /** index.theme: group -> key -> value. */
    static Map<String, Map<String, String>> index(File theme) {
        return INDEX.computeIfAbsent(theme, t -> {
            Map<String, Map<String, String>> g = new LinkedHashMap<>();
            Map<String, String> cur = null;
            try {
                for (String l : java.nio.file.Files.readAllLines(new File(t, "index.theme").toPath())) {
                    l = l.trim();
                    if (l.startsWith("[") && l.endsWith("]")) g.put(l.substring(1, l.length() - 1), cur = new LinkedHashMap<>());
                    else if (cur != null && l.indexOf('=') > 0) cur.put(l.substring(0, l.indexOf('=')).trim(), l.substring(l.indexOf('=') + 1).trim());
                }
            } catch (java.io.IOException | RuntimeException e) { /* unreadable: no directories */ }
            return g;
        });
    }

    /** LookupIcon of the specification for the symbolic name, then the plain one, through the chain; null: none. */
    static String find(List<File> chain, String name) {
        for (String n : new String[] {name + "-symbolic", name})
            for (File t : chain) { String p = lookup(t, n, 16); if (p != null) return p; }
        return null;
    }

    private static String lookup(File theme, String name, int size) {
        Map<String, Map<String, String>> idx = index(theme);
        String dirs = idx.getOrDefault("Icon Theme", Map.of()).getOrDefault("Directories", "");
        String best = null; int bestDist = Integer.MAX_VALUE;
        for (String d : dirs.split(",")) {
            d = d.trim();
            Map<String, String> g = idx.get(d);
            if (d.isEmpty() || g == null || "2".equals(g.get("Scale")) || "3".equals(g.get("Scale"))) continue;
            for (String ext : new String[] {".svg", ".png"}) {
                File f = new File(new File(theme, d), name + ext);
                if (!f.isFile()) continue;
                int dist = distance(g, size);
                if (dist == 0) return f.getPath();
                if (dist < bestDist) { bestDist = dist; best = f.getPath(); }
            }
        }
        return best;
    }

    /** DirectorySizeDistance of the specification (0: DirectoryMatchesSize). */
    private static int distance(Map<String, String> g, int size) {
        int s = num(g.get("Size"), 0), min = num(g.get("MinSize"), s), max = num(g.get("MaxSize"), s), th = num(g.get("Threshold"), 2);
        switch (g.getOrDefault("Type", "Threshold")) {
            case "Fixed": return Math.abs(s - size);
            case "Scalable": return size < min ? min - size : size > max ? size - max : 0;
            default: return size < s - th ? s - th - size : size > s + th ? size - s - th : 0;
        }
    }
    private static int num(String v, int def) { try { return v != null ? Integer.parseInt(v.trim()) : def; } catch (NumberFormatException e) { return def; } }
}
