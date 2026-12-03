package probe;

import android.util.Pair;
import android.util.TypedValue;
import com.android.systemui.monet.ColorScheme;
import com.android.systemui.monet.DynamicColors;
import com.google.ux.material.libmonet.dynamiccolor.DynamicColor;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Dynamic Color from the desktop's accent color, as SystemUI's ThemeOverlayController makes it from the wallpaper or the
 * chosen seed: AOSP's monet (ColorScheme, DynamicColors; style TONAL_SPOT, the contrast level of UiModeManager) fills the
 * fabricated overlays "accent", "neutral" and "dynamic" of com.android.systemui on target "android" (createOverlays,
 * assignColorsToOverlay). What OverlayManagerService and idmap2d then do is done here: the overlay is written as idmap2d
 * writes it (libidmap2 FabricatedOverlay::ToBinaryStream: magic, version 3, crc, no binary data, string pool, the proto of
 * fabricated_v1.proto) to /data/resource-cache, the unchanged idmap2 writes its idmap with the policies OMS gives
 * SystemUI's overlays (public, system, signature), and Pm puts the paths first into every package's
 * ApplicationInfo.overlayPaths (OMS.updatePackageManagerLocked: framework overlays for all targets). No accent color:
 * no overlays (the device's default palette).
 */
final class DesktopAccent {
    static final String DIR = "/data/resource-cache", ACTOR = "com.android.systemui";
    static final int MAGIC = 0x4f525246, VERSION = 3;   // kFabricatedOverlayMagic "FRRO", kFabricatedOverlayCurrentVersion
    private static int seed; private static float contrast; private static boolean made;

    /** The overlays for this seed (ARGB, null: none) and contrast level; true if the enabled paths changed. */
    static synchronized boolean update(Integer argb, float contrastLevel) {
        int s = argb == null ? 0 : argb;
        if (made && s == seed && contrastLevel == contrast) return false;
        made = true; seed = s; contrast = contrastLevel;
        String[] old = Pm.frameworkOverlays, paths = new String[0];
        if (argb != null) {
            try {
                paths = create(s, contrastLevel);
                D.log("broker: dynamic color from seed #" + Integer.toHexString(s) + " contrast " + contrastLevel + ": " + String.join(" ", paths));
            } catch (Exception e) { D.log("broker: dynamic color #" + Integer.toHexString(s) + ": " + e); paths = new String[0]; }
        }
        Pm.setFrameworkOverlays(paths);
        for (String p : old) if (!java.util.Arrays.asList(paths).contains(p)) { new File(p).delete(); new File(idmapPath(p)).delete(); }
        return !java.util.Arrays.equals(old, paths);
    }

    /** ThemeOverlayController.createOverlays with both schemes; one file per overlay, named by seed and contrast so that
     *  a change is a new path (as idmap2d names a fabricated overlay's file anew). */
    private static String[] create(int s, float c) throws Exception {
        ColorScheme light = new ColorScheme(s, false, android.content.theming.ThemeStyle.TONAL_SPOT, c);
        ColorScheme dark = new ColorScheme(s, true, android.content.theming.ThemeStyle.TONAL_SPOT, c);
        Map<String, Integer> accent = new LinkedHashMap<>(), neutral = new LinkedHashMap<>(), dynamic = new LinkedHashMap<>();
        assign(accent, DynamicColors.getAllAccentPalette(), false, light, dark);
        assign(neutral, DynamicColors.getAllNeutralPalette(), false, light, dark);
        assign(dynamic, DynamicColors.getAllDynamicColorsMapped(), false, light, dark);
        assign(dynamic, DynamicColors.getFixedColorsMapped(), true, light, dark);
        assign(dynamic, DynamicColors.getCustomColorsMapped(), false, light, dark);
        new File(DIR).mkdirs();
        String tag = String.format("%08x-%d", s, Math.round(c * 100));
        String[] r = new String[3];
        r[0] = write("accent", tag, accent); r[1] = write("neutral", tag, neutral); r[2] = write("dynamic", tag, dynamic);
        return r;
    }

    private static void assign(Map<String, Integer> o, List<Pair<String, DynamicColor>> colors, boolean fixed, ColorScheme light, ColorScheme dark) {
        for (Pair<String, DynamicColor> p : colors) {
            String name = "system_" + p.first;
            if (fixed) { o.put(name, p.second.getArgb(light.getMaterialScheme())); continue; }
            o.put(name + "_light", p.second.getArgb(light.getMaterialScheme()));
            o.put(name + "_dark", p.second.getArgb(dark.getMaterialScheme()));
        }
    }

    /** The .frro of one overlay (android:color/NAME = TYPE_INT_COLOR_ARGB8), then its idmap; the overlay's path. */
    private static String write(String name, String tag, Map<String, Integer> colors) throws Exception {
        String path = DIR + "/" + ACTOR + "-" + name + "-" + tag + ".frro";
        ByteArrayOutputStream entries = new ByteArrayOutputStream();
        for (Map.Entry<String, Integer> e : colors.entrySet()) {
            ByteArrayOutputStream v = new ByteArrayOutputStream(), en = new ByteArrayOutputStream();
            varint(v, 1 << 3, TypedValue.TYPE_INT_COLOR_ARGB8); varint(v, 2 << 3, e.getValue() & 0xffffffffL);   // ResourceValue
            bytes(en, 1, e.getKey().getBytes("UTF-8")); bytes(en, 2, v.toByteArray());                           // ResourceEntry
            bytes(entries, 2, en.toByteArray());
        }
        ByteArrayOutputStream type = new ByteArrayOutputStream(), pkg = new ByteArrayOutputStream(), pb = new ByteArrayOutputStream();
        bytes(type, 1, "color".getBytes("UTF-8")); entries.writeTo(type);                                         // ResourceType
        bytes(pkg, 1, "android".getBytes("UTF-8")); bytes(pkg, 2, type.toByteArray());                           // ResourcePackage
        bytes(pb, 1, pkg.toByteArray()); bytes(pb, 2, name.getBytes("UTF-8"));                                   // FabricatedOverlay
        bytes(pb, 3, ACTOR.getBytes("UTF-8")); bytes(pb, 4, "android".getBytes("UTF-8"));
        byte[] proto = pb.toByteArray();
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();   // crc32 of the version (little endian) and the proto
        crc.update(le(VERSION)); crc.update(proto);
        try (FileOutputStream f = new FileOutputStream(path)) {
            f.write(le(MAGIC)); f.write(le(VERSION)); f.write(le((int) crc.getValue())); f.write(le(0));   // no binary data
            f.write(le(0));   // string pool: none (no string values)
            f.write(proto);
        }
        Process p = new ProcessBuilder(System.getenv("WEGC_A") + "/bin/idmap2", "create", "--target-apk-path",
                "/system/framework/framework-res.apk", "--overlay-apk-path", path, "--overlay-name", name, "--idmap-path", idmapPath(path),
                "--policy", "public", "--policy", "system", "--policy", "signature").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes()).trim();
        if (p.waitFor() != 0) throw new java.io.IOException("idmap2 " + name + ": " + out);
        return path;
    }

    /** ResourcesManager.overlayPathToIdmapPath */
    static String idmapPath(String p) { return DIR + "/" + p.substring(1).replace('/', '@') + "@idmap"; }

    private static byte[] le(int v) { return new byte[] {(byte) v, (byte) (v >> 8), (byte) (v >> 16), (byte) (v >> 24)}; }
    private static void varint(ByteArrayOutputStream o, int tag, long v) { raw(o, tag); raw(o, v); }
    private static void raw(ByteArrayOutputStream o, long v) { while ((v & ~0x7fL) != 0) { o.write((int) (v & 0x7f) | 0x80); v >>>= 7; } o.write((int) v); }
    private static void bytes(ByteArrayOutputStream o, int field, byte[] b) { raw(o, (field << 3) | 2); raw(o, b.length); o.write(b, 0, b.length); }
}
