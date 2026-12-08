package ahl;

import android.app.ActivityManager;
import android.content.ComponentName;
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
 * (ActivityTaskManagerService.removeTask, as the caption's close button), activating it focuses the task (setFocusedTask);
 * the desktop is right (§9): a task Android brought to the front whose activation the desktop refused gives the focus back
 * to the active one. For a new task's window it names the app: the desktop's app id (the package, in a Flatpak with the
 * launcher's prefix, as the desktop entries name it: DesktopEntries) and the title (the app's label).
 * Lines on /dev/socket/desktop/tasks (the bridge's connection): in "task ID", "close ID", "focus ID", "refused ID ACTIVE"
 * (others are only reported: "gone", "blur", "resize", "shown", "decoration"); out "app ID APPID TITLE".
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
                    if (w[0].equals("task")) {
                        String app = app(atm, ctx, id);
                        if (app != null) out.write(("app " + id + " " + app + "\n").getBytes(StandardCharsets.UTF_8));
                    } else if (w[0].equals("close")) {
                        D.log("desktop tasks: task " + id + " removed: " + atm.removeTask(id));
                    } else if (w[0].equals("focus")) {
                        atm.setFocusedTask(id);
                    } else if (w[0].equals("refused") && w.length > 2 && w[2].matches("[1-9][0-9]*")) {
                        // the desktop did not activate the task Android brought to the front: the active window keeps the focus
                        atm.setFocusedTask(Integer.parseInt(w[2]));
                    }
                } catch (RuntimeException e) {
                    D.log("desktop tasks: " + line + ": " + e);
                } finally {
                    Binder.restoreCallingIdentity(token);
                }
            }
        } catch (java.io.IOException e) {
            D.log("desktop tasks: the Wayland bridge's connection: " + e);
        }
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
