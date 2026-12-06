package ahl;

import android.content.pm.LauncherApps;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutServiceInternal;
import android.os.IBinder;
import com.android.server.LocalServices;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * ShortcutManager's service ("shortcut"): AOSP's ShortcutService (services.jar) unchanged, as SystemServer starts it
 * (ShortcutService.Lifecycle): dynamic, manifest, cached and pinned shortcuts per package with AOSP's limits, kept in
 * /data/system_ce/0 as there, pin requests (requestPinShortcut, requestPinAppWidget) to the default launcher's
 * confirmation activity (ShortcutRequestPinProcessor). The default launcher is the HOME role's holder, the starter app,
 * and the desktop's menu is where it shows what it pinned: each shortcut it pinned has a desktop entry of its own
 * (DesktopEntries.shortcut) that starts it through LauncherApps (the command line's `shortcut PACKAGE ID`); an entry
 * goes when the shortcut is no longer pinned.
 */
final class Shortcuts {
    private Shortcuts() {}

    static IBinder start() {
        IBinder b = SystemServices.start(() -> new com.android.server.pm.ShortcutService.Lifecycle(SystemServices.onMain(Broker.context)), "shortcut");
        LocalServices.getService(ShortcutServiceInternal.class).addListener(Shortcuts::changed);
        return b;
    }

    /** the keys (DesktopEntries.shortcutKey) of the entries written, one per line */
    private static final Path ENTRIES = Paths.get("/data/system/shortcut_entries");

    /** ShortcutChangeListener: the shortcuts of pkg changed; the entries of those the launcher pinned follow them. */
    static synchronized void changed(String pkg, int userId) {
        if (userId != 0) return;
        String launcher = ((Roles) Broker.service("role")).first(Roles.HOME);
        Pm.Pkg l = launcher == null ? null : Broker.pm.byName.get(launcher);
        Set<String> keys = new LinkedHashSet<>(), now = new LinkedHashSet<>();
        try { if (Files.exists(ENTRIES)) keys.addAll(Files.readAllLines(ENTRIES)); }
        catch (java.io.IOException e) { D.log("broker: " + ENTRIES + ": " + e); }
        ShortcutServiceInternal s = LocalServices.getService(ShortcutServiceInternal.class);
        if (l != null) {
            for (ShortcutInfo si : s.getShortcuts(0, launcher, 0, pkg, null, null, null, LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED, 0,
                    android.os.Process.myPid(), l.uid)) {
                if (!si.isEnabled()) continue;
                String key = DesktopEntries.shortcutKey(pkg, si.getId());
                now.add(key);
                if (keys.add(key)) DesktopEntries.shortcut(pkg, si.getId(), si.getShortLabel(), icon(s, launcher, pkg, si.getId()));
            }
        }
        String mine = pkg + ".shortcut.";
        for (java.util.Iterator<String> i = keys.iterator(); i.hasNext(); ) {
            String k = i.next();
            if (k.startsWith(mine) && !now.contains(k)) { DesktopEntries.removed(k); i.remove(); }
        }
        try { Files.createDirectories(ENTRIES.getParent()); Files.write(ENTRIES, keys); }
        catch (java.io.IOException e) { D.log("broker: " + ENTRIES + ": " + e); }
    }

    /** The shortcut's icon as the launcher gets it (a resource of the app or the saved bitmap), null: none */
    private static android.graphics.drawable.Drawable icon(ShortcutServiceInternal s, String launcher, String pkg, String id) {
        try {
            int res = s.getShortcutIconResId(0, launcher, pkg, id, 0);
            if (res != 0) return Broker.context.getPackageManager().getResourcesForApplication(pkg).getDrawable(res, null);
            try (android.os.ParcelFileDescriptor fd = s.getShortcutIconFd(0, launcher, pkg, id, 0)) {
                if (fd == null) return null;
                android.graphics.Bitmap b = android.graphics.BitmapFactory.decodeFileDescriptor(fd.getFileDescriptor());
                return b == null ? null : new android.graphics.drawable.BitmapDrawable(Broker.context.getResources(), b);
            }
        } catch (Exception e) {
            D.log("broker: icon of shortcut " + pkg + "/" + id + ": " + e);
            return null;
        }
    }
}
