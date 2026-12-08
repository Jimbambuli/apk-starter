package ahl;

import android.app.ActivityManager;
import android.app.ActivityTaskManager;
import android.app.WindowConfiguration;
import android.content.ComponentName;
import android.graphics.Rect;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Binder;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * The desktop's side of the tasks' windows (AHL draft 7.2 §8, §9). The Wayland bridge (composer3 with its Wayland frame
 * composer, a HAL process) shows every task SurfaceFlinger names in its layers (the task id WMS sets on a task's surface,
 * frameworks-native-0022) as an xdg_toplevel and tells this class what the desktop does with the window; this is the part
 * of WMShell's window decoration on a device with a caption: closing the window removes the task
 * (ActivityTaskManagerService.removeTask, as the caption's close button), activating it focuses the task (setFocusedTask),
 * resizing it resizes the task (resizeTask, as the caption's drag); and of WMShell's desktop mode: a new freeform task goes
 * to a free place of the display (as large as the desktop's output, the bridge's display), because the bridge shows each
 * window's part of one composed display;
 * the desktop is right (§9): a task Android brought to the front whose activation the desktop refused gives the focus back
 * to the active one. For a new task's window it names the app: the desktop's app id (the package, in a Flatpak with the
 * launcher's prefix, as the desktop entries name it: DesktopEntries) and the title (the app's label).
 * The home task is no window of the desktop (draft 7.2 §8): its window is taken back ("home ID").
 * Lines on /dev/socket/desktop/tasks (the bridge's connection): in "task ID", "close ID", "focus ID", "refused ID ACTIVE",
 * "resize ID W H" (others are only reported: "gone", "blur", "shown", "decoration"); out "app ID APPID TITLE", "removed ID",
 * "home ID".
 */
final class DesktopTasks {
    private DesktopTasks() {}

    static final String SOCKET = "/dev/socket/desktop/tasks";   // device-world.sh makes the directory; box.sh hal gives it the composer

    private static LocalSocket listening;   // kept: its descriptor is the server socket's (a collected LocalSocket closes it)

    static void serve(com.android.server.wm.ActivityTaskManagerService atm, android.content.Context ctx) throws java.io.IOException {
        LocalSocket l = listening = new LocalSocket(LocalSocket.SOCKET_STREAM);
        l.bind(new LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.FILESYSTEM));
        LocalServerSocket srv = new LocalServerSocket(l.getFileDescriptor());
        Thread t = new Thread(() -> {
            for (;;) try {
                LocalSocket c = srv.accept();
                D.log("desktop tasks: the Wayland bridge connected");
                connection(c, atm, ctx);
            } catch (java.io.IOException e) { D.log("desktop tasks: " + e); return; }
        }, "desktop-tasks");
        t.setDaemon(true);
        t.start();
    }

    private static void connection(LocalSocket c, com.android.server.wm.ActivityTaskManagerService atm, android.content.Context ctx) {
        try (c; BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            OutputStream out = c.getOutputStream();
            for (String line; (line = in.readLine()) != null; ) {
                String[] w = line.split(" ");
                int id;
                try { id = w.length > 1 ? Integer.parseInt(w[1]) : -1; } catch (NumberFormatException e) { id = -1; }
                D.log("desktop tasks: " + line);
                long token = Binder.clearCallingIdentity();
                try {
                    if (w[0].equals("task") && home(info(atm, id))) {
                        // the home task (the starter app's) is Android's, not the desktop's: no window (draft 7.2 §8)
                        D.log("desktop tasks: task " + id + " is the home task: no window of the desktop");
                        out.write(("home " + id + "\n").getBytes(StandardCharsets.UTF_8));
                    } else if (w[0].equals("task")) {
                        place(atm, id);
                        String app = app(atm, ctx, id);
                        if (app != null) out.write(("app " + id + " " + app + "\n").getBytes(StandardCharsets.UTF_8));
                    } else if (w[0].equals("close")) {
                        boolean removed = atm.removeTask(id);
                        D.log("desktop tasks: task " + id + " removed: " + removed);
                        // its window goes now: after the last task's layers SurfaceFlinger may compose no further frame
                        if (removed) out.write(("removed " + id + "\n").getBytes(StandardCharsets.UTF_8));
                    } else if (w[0].equals("resize") && w.length > 3) {
                        resize(atm, id, Integer.parseInt(w[2]), Integer.parseInt(w[3]));
                    } else if (w[0].equals("focus")) {
                        atm.setFocusedTask(id);
                    } else if (w[0].equals("refused") && w.length > 2 && w[2].matches("[1-9][0-9]*")) {
                        // the desktop did not activate the task Android brought to the front: the active window keeps the focus
                        atm.setFocusedTask(Integer.parseInt(w[2]));
                    }
                } catch (RuntimeException e) {   // NumberFormatException among them
                    D.log("desktop tasks: " + line + ": " + e);
                } finally {
                    Binder.restoreCallingIdentity(token);
                }
            }
        } catch (java.io.IOException e) {
            D.log("desktop tasks: the Wayland bridge's connection: " + e);
        }
    }

    private static ActivityManager.RunningTaskInfo info(com.android.server.wm.ActivityTaskManagerService atm, int id) {
        for (ActivityManager.RunningTaskInfo i : atm.getTasks(Integer.MAX_VALUE)) if (i.taskId == id) return i;
        return null;
    }

    private static boolean home(ActivityManager.RunningTaskInfo i) {
        return i != null && i.configuration.windowConfiguration.getActivityType() == WindowConfiguration.ACTIVITY_TYPE_HOME;
    }

    private static boolean freeform(ActivityManager.RunningTaskInfo i) {
        return i != null && i.configuration.windowConfiguration.getWindowingMode() == WindowConfiguration.WINDOWING_MODE_FREEFORM;
    }

    /**
     * a new freeform task goes to the first free place of the display (top to bottom, left to right, at the edges of the other
     * visible freeform tasks), so the tasks lie side by side; where none is free it stays where WMS put it (and covers another)
     */
    private static void place(com.android.server.wm.ActivityTaskManagerService atm, int id) {
        ActivityManager.RunningTaskInfo me = info(atm, id);
        if (!freeform(me)) return;
        Rect b = me.configuration.windowConfiguration.getBounds(), max = me.configuration.windowConfiguration.getMaxBounds();
        java.util.List<Rect> others = new java.util.ArrayList<>();
        java.util.TreeSet<Integer> xs = new java.util.TreeSet<>(), ys = new java.util.TreeSet<>();
        xs.add(max.left);
        ys.add(max.top);
        for (ActivityManager.RunningTaskInfo o : atm.getTasks(Integer.MAX_VALUE)) {
            if (o.taskId == id || !o.isVisible || !freeform(o)) continue;
            Rect ob = o.configuration.windowConfiguration.getBounds();
            others.add(ob);
            xs.add(ob.right);
            ys.add(ob.bottom);
        }
        for (int y : ys) for (int x : xs) {
            Rect to = new Rect(x, y, x + b.width(), y + b.height());
            boolean free = max.contains(to);
            for (Rect ob : others) free &= !Rect.intersects(ob, to);
            if (!free) continue;
            if (to.equals(b)) return;
            D.log("desktop tasks: task " + id + " " + b.toShortString() + " placed: " + to.toShortString());
            atm.resizeTask(id, to, ActivityTaskManager.RESIZE_MODE_SYSTEM);
            return;
        }
        D.log("desktop tasks: task " + id + " " + b.toShortString() + ": no free place on the display " + max.toShortString());
    }

    /** the desktop's size of the window (W x H) is the task's, at its place on the display, within the display */
    private static void resize(com.android.server.wm.ActivityTaskManagerService atm, int id, int width, int height) {
        ActivityManager.RunningTaskInfo me = info(atm, id);
        if (!freeform(me)) return;
        Rect b = me.configuration.windowConfiguration.getBounds(), max = me.configuration.windowConfiguration.getMaxBounds();
        Rect to = new Rect(b.left, b.top, b.left + Math.min(width, max.width()), b.top + Math.min(height, max.height()));
        to.offset(Math.min(0, max.right - to.right), Math.min(0, max.bottom - to.bottom));
        if (to.equals(b)) return;
        D.log("desktop tasks: task " + id + " " + b.toShortString() + " resized: " + to.toShortString());
        atm.resizeTask(id, to, ActivityTaskManager.RESIZE_MODE_USER);
    }

    /** "APPID TITLE" of the task's app (its base activity), or null for a task that is not there (any more) */
    private static String app(com.android.server.wm.ActivityTaskManagerService atm, android.content.Context ctx, int id) {
        for (ActivityManager.RunningTaskInfo i : atm.getTasks(Integer.MAX_VALUE)) {
            if (i.taskId != id) continue;
            ComponentName base = i.baseActivity != null ? i.baseActivity : i.topActivity;
            if (base == null) return null;
            String pkg = base.getPackageName();
            CharSequence label = pkg;
            try {
                label = ctx.getPackageManager().getApplicationLabel(ctx.getPackageManager().getApplicationInfo(pkg, 0));
            } catch (android.content.pm.PackageManager.NameNotFoundException e) { }
            return (DesktopEntries.PORTAL ? DesktopEntries.PREFIX + pkg : pkg) + " " + label.toString().replace('\n', ' ');
        }
        return null;
    }
}
