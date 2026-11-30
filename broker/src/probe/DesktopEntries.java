package probe;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * Desktop entries of installed apps (the launcher's job on Android; here the desktop's menu is the launcher): on
 * install DATA/applications/io.github.Jimbambuli.ApkStarter.PACKAGE.desktop and its icon in DATA/icons/hicolor
 * (256x256 PNG drawn from the app's icon, adaptive icons with their mask), removed on uninstall. DATA is
 * WEGC_DESKTOP_DATA (the desktop's XDG_DATA_HOME, bound into the broker's sandbox by box.sh); without it nothing is
 * written. The entry starts the app with the command line (WEGC_CLI, else apk-starter on PATH): "start PACKAGE".
 * StartupWMClass is the package: the window layer's xdg_toplevel app_id, so the desktop groups the windows with it.
 * Name follows the desktop's language (Am.desktopLocales): Name from the app's default resources, Name[ll] from the first desktop language's.
 */
final class DesktopEntries {
    static final String PREFIX = "io.github.Jimbambuli.ApkStarter.";

    static File data() { String d = System.getenv("WEGC_DESKTOP_DATA"); return d == null || d.isEmpty() ? null : new File(d); }
    static File entry(File data, String pkg) { return new File(data, "applications/" + PREFIX + pkg + ".desktop"); }
    static File icon(File data, String pkg) { return new File(data, "icons/hicolor/256x256/apps/" + PREFIX + pkg + ".png"); }

    /** Exec argument quoting of the Desktop Entry spec (reserved characters in double quotes, % doubled). */
    static String quote(String a) {
        if (a.matches("[A-Za-z0-9_./=:+-]+")) return a.replace("%", "%%");
        return "\"" + a.replaceAll("([\"`$\\\\])", "\\\\$1").replace("\\", "\\\\").replace("%", "%%") + "\"";
    }
    /** A value on one line (the spec's escapes for newline and backslash). */
    static String value(CharSequence s) { return s.toString().replace("\\", "\\\\").replace("\n", " ").replace("\r", " ").strip(); }

    static void installed(Pm.Pkg k) {
        File data = data();
        if (data == null) return;
        if (Broker.pm.query(new android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                        .setPackage(k.name), null, 0, 0).isEmpty()) {
            D.log("broker: " + k.name + " has no launcher activity: no desktop entry");   // as a launcher shows it
            removed(k.name);
            return;
        }
        try {
            Context ctx = D.systemContext().createPackageContext(k.name, 0);
            ApplicationInfo ai = ctx.getApplicationInfo();
            Configuration c = new Configuration(ctx.getResources().getConfiguration());
            c.setLocale(Locale.ROOT);
            CharSequence name = label(ctx.createConfigurationContext(c), ai, k.name);
            Locale desk = desktopLocale();
            CharSequence local = null;
            if (desk != null) { c.setLocale(desk); local = label(ctx.createConfigurationContext(c), ai, k.name); }
            // the icon: 256 px, as the launcher draws it (adaptive icons: foreground on background in the system mask)
            Drawable d = ai.loadIcon(ctx.getPackageManager());
            File ic = icon(data, k.name);
            ic.getParentFile().mkdirs();
            if (d != null) {
                Bitmap b = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
                d.setBounds(0, 0, 256, 256);
                d.draw(new Canvas(b));
                File t = new File(ic.getPath() + ".tmp");
                try (FileOutputStream o = new FileOutputStream(t)) { b.compress(Bitmap.CompressFormat.PNG, 100, o); }
                Files.move(t.toPath(), ic.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
            String cli = System.getenv("WEGC_CLI");
            StringBuilder e = new StringBuilder("[Desktop Entry]\nType=Application\n");
            e.append("Name=").append(value(name)).append('\n');
            if (local != null && !local.toString().equals(name.toString()))
                e.append("Name[").append(desk.getLanguage()).append("]=").append(value(local)).append('\n');
            e.append("Exec=").append(quote(cli != null && !cli.isEmpty() ? cli : "apk-starter")).append(" start ").append(quote(k.name)).append('\n');
            if (d != null) e.append("Icon=").append(PREFIX).append(k.name).append('\n');
            e.append("Terminal=false\nCategories=Utility;\nStartupWMClass=").append(k.name).append('\n');
            e.append("X-ApkStarter-Package=").append(k.name).append('\n');
            File f = entry(data, k.name), t = new File(f.getPath() + ".tmp");
            f.getParentFile().mkdirs();
            Files.write(t.toPath(), e.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(t.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            D.log("broker: desktop entry " + f + " (" + value(name) + (local != null ? " / " + value(local) : "") + ")");
        } catch (Throwable e) {
            D.log("broker: desktop entry of " + k.name + " not written: " + (e.getCause() != null ? e.getCause() : e));
        }
    }

    static CharSequence label(Context res, ApplicationInfo ai, String pkg) {
        if (ai.labelRes != 0) try { return res.getResources().getText(ai.labelRes); } catch (RuntimeException e) { /* below */ }
        return ai.nonLocalizedLabel != null ? ai.nonLocalizedLabel : pkg;
    }

    /** The desktop's first language (Am.desktopLocales), null for C/POSIX. */
    static Locale desktopLocale() {
        return Am.posixTag(System.getenv("LC_ALL")) == null && Am.posixTag(System.getenv("LC_MESSAGES")) == null
                && Am.posixTag(System.getenv("LANG")) == null ? null : Am.desktopLocales().get(0);
    }

    static void removed(String pkg) {
        File data = data();
        if (data == null) return;
        boolean a = entry(data, pkg).delete(), b = icon(data, pkg).delete();
        if (a || b) D.log("broker: desktop entry of " + pkg + " removed");
    }
}
