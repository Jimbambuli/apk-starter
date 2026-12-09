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
 * to the active one. It tells the bridge what a task is as soon as Android knows it (ITaskStackListener, as WMShell
 * learns of tasks; on the bridge's connection once for every task there is), and the bridge makes a task's window only then:
 * a task of an app is a window named as the app, with the desktop's app id (the package, in a Flatpak with the launcher's
 * prefix, as the desktop entries name it: DesktopEntries) and the title (its task description's label, else the app's);
 * the home task is no window of the desktop (draft 7.2 §8).
 * Activation (draft §9, xdg-activation-v1): a window of the desktop takes the focus only when the user wants it; what shows
 * that is the desktop launcher's token (apk-starter's XDG_ACTIVATION_TOKEN, given to the start through AppConfig) or a start
 * by the app the user works in: the caller of the start (as ActivityInterceptorCallback.onActivityLaunched has it, the
 * product's place among the start interceptors) is the app of the task the desktop has active. The bridge turns that into
 * an activation the compositor decides on; Android's own choice (the started task is in front) is not the desktop's.
 * Resizing (as WMShell's drag of a caption's edge, DragPositioningCallback: the task takes the bounds of the drag's latest
 * position): the desktop sends a size for each step of a drag; a size that a newer one replaced before it was applied is
 * not applied any more, so the task follows the drag instead of every step it made.
 * The display's density is the desktop's scale (the bridge's "scale", 1/120): 160 dpi per logical pixel of the desktop, so a
 * dp is a logical pixel of the desktop, through WindowManager's forced density (the user's display size, as Settings sets it).
 * Lines on /dev/socket/desktop/tasks (the bridge's connection): in "close ID", "focus ID", "blur ID", "refused ID ACTIVE",
 * "resize ID W H" (display pixels), "scale S" (others are only reported: "gone", "shown", "decoration"); out "kept ID" (a resize
 * left the task's size as it was: the bridge answers the desktop's configure with the window as it is), "pointer ID touch|mouse"
 * (after "app": the pointer over its window is a finger, the app's setting "mouse", or the mouse), "app ID APPID TITLE" (again when
 * the title changes), "home ID", "removed ID", "activate ID TOKEN" (started from the launcher with TOKEN), "launched ID BY"
 * (started by the app of task BY, the desktop's active one), "system APPID TITLE" (at the connection: the windows of the
 * system's dialogs of no task, which the bridge shows without a word on each, AHL draft 7.3 §8).
 */
final class DesktopTasks {
    private DesktopTasks() {}

    static final String SOCKET = "/dev/socket/desktop/tasks";   // device-world.sh makes the directory; box.sh hal gives it the composer

    private static LocalSocket listening;   // kept: its descriptor is the server socket's (a collected LocalSocket closes it)

    // the tasks' lines are made on this thread: ATMS calls a local listener under its lock (TaskChangeNotificationController
    // forAllLocalListeners), where getTasks and resizeTask must not run
    private static final java.util.concurrent.ExecutorService TASKS = java.util.concurrent.Executors.newSingleThreadExecutor(
            r -> { Thread t = new Thread(r, "desktop-tasks-told"); t.setDaemon(true); return t; });
    private static OutputStream bridge;   // the bridge's connection (TASKS and the connection's thread write, under DesktopTasks)
    private static final java.util.Set<Integer> untold = new java.util.HashSet<>();   // created, its kind (home or app) not yet known
    private static final java.util.Map<Integer, String> told = new java.util.HashMap<>();   // the line told for a task
    // the desktop launcher's activation token of the start of a package that is under way (the shell's, AppConfig)
    private static final java.util.Map<String, String> launcherTokens = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile int active;   // the task whose window the desktop has active ("focus"), 0 for none
    // resizes of the desktop: the latest size of a task not yet applied (W, H), applied on RESIZE in the order they came
    private static final java.util.Map<Integer, int[]> sizes = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ExecutorService RESIZE = java.util.concurrent.Executors.newSingleThreadExecutor(
            r -> { Thread t = new Thread(r, "desktop-tasks-resize"); t.setDaemon(true); return t; });

    /** the launcher's activation token of the shell's next start of pkg (null: none any more) */
    static void launcherToken(String pkg, String token) {
        if (token == null || token.isEmpty()) launcherTokens.remove(pkg); else launcherTokens.put(pkg, token);
    }

    private static com.android.server.wm.ActivityTaskManagerService served;   // serve's, for retell
    private static android.content.Context servedCtx;

    /** the windows of pkg's tasks get their app id again (its desktop entry came) */
    static void retell(String pkg) {
        if (served == null) return;
        TASKS.execute(() -> {
            for (ActivityManager.RunningTaskInfo i : served.getTasks(Integer.MAX_VALUE)) {
                ComponentName base = i.baseActivity != null ? i.baseActivity : i.topActivity;
                if (told.containsKey(i.taskId) && base != null && base.getPackageName().equals(pkg)) tell(served, servedCtx, i, false);
            }
        });
    }

    static void serve(com.android.server.wm.ActivityTaskManagerService atm, android.content.Context ctx) throws java.io.IOException {
        served = atm; servedCtx = ctx;
        LocalSocket l = listening = new LocalSocket(LocalSocket.SOCKET_STREAM);
        l.bind(new LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.FILESYSTEM));
        LocalServerSocket srv = new LocalServerSocket(l.getFileDescriptor());
        atm.registerTaskStackListener(new android.app.TaskStackListener() {
            @Override public void onTaskCreated(int id, ComponentName c) {
                final long at = android.os.SystemClock.uptimeMillis();
                TASKS.execute(() -> {
                    D.log("desktop tasks: onTaskCreated " + id + " " + (c != null ? c.flattenToShortString() : "") + " at uptime " + at + " ms");
                    if (told.containsKey(id)) return;   // told twice: a root task reused as the leaf task (Task.reuseAsLeafTask)
                    untold.add(id);
                    tellUntold(atm, ctx);
                });
            }
            // a new task's activity type is known once its activity is in it: after it is created, by the next change
            @Override public void onTaskStackChanged() { TASKS.execute(() -> tellUntold(atm, ctx)); }
            @Override public void onTaskMovedToFront(ActivityManager.RunningTaskInfo i) { TASKS.execute(() -> tellUntold(atm, ctx)); }
            @Override public void onTaskDescriptionChanged(ActivityManager.RunningTaskInfo i) {
                TASKS.execute(() -> { if (told.containsKey(i.taskId)) tell(atm, ctx, i, false); else tellUntold(atm, ctx); });
            }
            @Override public void onTaskRemoved(int id) {
                TASKS.execute(() -> {
                    untold.remove(id);
                    if (told.remove(id) != null) send("removed " + id);
                });
            }
        });
        // the start of an activity, with its caller: the product's start interceptor (ActivityStarter.postStartActivityProcessing
        // calls it for a started activity and for a task brought to the front)
        com.android.server.LocalServices.getService(com.android.server.wm.ActivityTaskManagerInternal.class).registerActivityStartInterceptor(
                com.android.server.wm.ActivityInterceptorCallback.PRODUCT_ORDERED_ID, new com.android.server.wm.ActivityInterceptorCallback() {
            @Override public ActivityInterceptResult onInterceptActivityLaunch(ActivityInterceptorInfo info) { return null; }
            @Override public void onActivityLaunched(android.app.TaskInfo task, android.content.pm.ActivityInfo a, ActivityInterceptorInfo info) {
                final int id = task.taskId, caller = info.getRealCallingUid(), by = active;
                final String pkg = a.packageName;
                TASKS.execute(() -> launched(atm, ctx, id, pkg, caller, by));
            }
        });
        Thread t = new Thread(() -> {
            for (;;) try {
                LocalSocket c = srv.accept();
                D.log("desktop tasks: the Wayland bridge connected");
                synchronized (DesktopTasks.class) { bridge = c.getOutputStream(); }
                TASKS.execute(() -> send("system " + system(ctx)));   // the windows of the system's dialogs (no task)
                TASKS.execute(() -> {   // every task there is, once: the bridge may have layers of tasks it waits for
                    for (ActivityManager.RunningTaskInfo i : atm.getTasks(Integer.MAX_VALUE)) {
                        untold.remove(i.taskId);
                        if (kind(i) != WindowConfiguration.ACTIVITY_TYPE_UNDEFINED) tell(atm, ctx, i, true); else untold.add(i.taskId);
                    }
                });
                connection(c, atm, ctx);
                synchronized (DesktopTasks.class) { bridge = null; }
            } catch (java.io.IOException e) { D.log("desktop tasks: " + e); return; }
        }, "desktop-tasks");
        t.setDaemon(true);
        t.start();
    }

    private static void connection(LocalSocket c, com.android.server.wm.ActivityTaskManagerService atm, android.content.Context ctx) {
        try (c; BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                String[] w = line.split(" ");
                int id;
                try { id = w.length > 1 ? Integer.parseInt(w[1]) : -1; } catch (NumberFormatException e) { id = -1; }
                D.log("desktop tasks: " + line);
                long token = Binder.clearCallingIdentity();
                try {
                    if (w[0].equals("close")) {
                        boolean removed = atm.removeTask(id);
                        D.log("desktop tasks: task " + id + " removed: " + removed);
                        // its window goes now: after the last task's layers SurfaceFlinger may compose no further frame
                        if (removed) send("removed " + id);
                    } else if (w[0].equals("resize") && w.length > 3) {
                        final int task = id;
                        if (sizes.put(task, new int[] {Integer.parseInt(w[2]), Integer.parseInt(w[3])}) == null)
                            RESIZE.execute(() -> {   // the size the desktop asked for last when this runs; later ones queue again
                                int[] size = sizes.remove(task);
                                long t2 = Binder.clearCallingIdentity();
                                try { if (size != null) resize(atm, task, size[0], size[1]); }
                                catch (RuntimeException e) { D.log("desktop tasks: resize " + task + ": " + e); }
                                finally { Binder.restoreCallingIdentity(t2); }
                            });
                    } else if (w[0].equals("scale") && w.length > 1) {
                        density(id);
                    } else if (w[0].equals("focus")) {
                        active = id;
                        atm.setFocusedTask(id);
                    } else if (w[0].equals("blur")) {
                        if (active == id) active = 0;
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

    /** tells the tasks whose kind became known (TASKS) */
    private static void tellUntold(com.android.server.wm.ActivityTaskManagerService atm, android.content.Context ctx) {
        if (untold.isEmpty()) return;
        for (ActivityManager.RunningTaskInfo i : atm.getTasks(Integer.MAX_VALUE))
            if (untold.contains(i.taskId) && kind(i) != WindowConfiguration.ACTIVITY_TYPE_UNDEFINED) {
                untold.remove(i.taskId);
                tell(atm, ctx, i, true);
            }
    }

    /** "home ID" or "app ID APPID TITLE" of a task (TASKS); a new one goes to a free place first, a told one again on a new title */
    private static void tell(com.android.server.wm.ActivityTaskManagerService atm, android.content.Context ctx,
                             ActivityManager.RunningTaskInfo i, boolean fresh) {
        String line;
        if (kind(i) == WindowConfiguration.ACTIVITY_TYPE_HOME) {
            // the home task (the starter app's) is Android's, not the desktop's: no window (draft 7.2 §8)
            if (fresh) D.log("desktop tasks: task " + i.taskId + " is the home task: no window of the desktop");
            line = "home " + i.taskId;
        } else {
            String app = app(ctx, i);
            if (app == null) return;
            if (fresh && !told.containsKey(i.taskId)) place(atm, i.taskId);
            line = "app " + i.taskId + " " + app;
        }
        if (line.equals(told.put(i.taskId, line)) && !fresh) return;
        D.log("desktop tasks: told " + line + " at uptime " + android.os.SystemClock.uptimeMillis() + " ms");
        send(line);
        ComponentName base = i.baseActivity != null ? i.baseActivity : i.topActivity;
        if (line.startsWith("app ") && base != null)   // the starter's setting "mouse as touch": the left button is a finger
            send("pointer " + i.taskId + ("1".equals(AppConfig.get(base.getPackageName(), "mouse")) ? " touch" : " mouse"));
    }

    /**
     * an activity of pkg started into task id by uid caller while the desktop had task by active (TASKS): from the launcher
     * (the shell's start with its token) "activate ID TOKEN"; by the app of the active task "launched ID BY"; else nothing
     * (no activation of its window)
     */
    private static void launched(com.android.server.wm.ActivityTaskManagerService atm, android.content.Context ctx, int id, String pkg, int caller, int by) {
        String token = caller == android.os.Process.SHELL_UID ? launcherTokens.remove(pkg) : null;
        if (token != null) {
            D.log("desktop tasks: task " + id + " started from the launcher (its activation token)");
            send("activate " + id + " " + token);
            return;
        }
        if (by == 0 || by == id) return;   // no window of the desktop active, or a start within the task
        ActivityManager.RunningTaskInfo b = info(atm, by);
        ComponentName c = b != null ? b.topActivity : null;
        int uid = -1;
        try { if (c != null) uid = ctx.getPackageManager().getApplicationInfo(c.getPackageName(), 0).uid; }
        catch (android.content.pm.PackageManager.NameNotFoundException e) { }
        D.log("desktop tasks: task " + id + " (" + pkg + ") started by uid " + caller + ", the active task " + by + " is uid " + uid);
        if (uid == caller) { send("launched " + id + " " + by); return; }
        // nothing shows that the user wants it: Android's focus, which the start moved to the new task, stays with the
        // desktop's active window until the desktop activates the new one ("focus"); keys go where the user types
        D.log("desktop tasks: task " + id + " started without the user: the focus stays with task " + by);
        atm.setFocusedTask(by);
    }

    private static synchronized void send(String line) {
        if (bridge == null) return;
        try {
            bridge.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (java.io.IOException e) { D.log("desktop tasks: " + line + ": " + e); }
    }

    private static int kind(ActivityManager.RunningTaskInfo i) { return i.configuration.windowConfiguration.getActivityType(); }

    private static ActivityManager.RunningTaskInfo info(com.android.server.wm.ActivityTaskManagerService atm, int id) {
        for (ActivityManager.RunningTaskInfo i : atm.getTasks(Integer.MAX_VALUE)) if (i.taskId == id) return i;
        return null;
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
        if (!freeform(me)) { send("kept " + id); return; }
        Rect b = me.configuration.windowConfiguration.getBounds(), max = me.configuration.windowConfiguration.getMaxBounds();
        Rect to = new Rect(b.left, b.top, b.left + Math.min(width, max.width()), b.top + Math.min(height, max.height()));
        to.offset(Math.min(0, max.right - to.right), Math.min(0, max.bottom - to.bottom));
        if (to.equals(b)) { send("kept " + id); return; }   // the window's answer to the desktop is its size as it is
        D.log("desktop tasks: task " + id + " " + b.toShortString() + " resized: " + to.toShortString());
        atm.resizeTask(id, to, ActivityTaskManager.RESIZE_MODE_USER);
    }

    /** the display's density from the desktop's scale (scale120: 1/120): 160 dpi per logical pixel, a dp is one of the desktop's */
    private static void density(int scale120) {
        if (scale120 <= 0) return;
        int dpi = Math.round(android.util.DisplayMetrics.DENSITY_DEFAULT * scale120 / 120f);
        try {
            android.view.IWindowManager wm = android.view.WindowManagerGlobal.getWindowManagerService();
            int now = wm.getBaseDisplayDensity(android.view.Display.DEFAULT_DISPLAY);
            D.log("desktop tasks: the desktop's scale " + scale120 / 120f + ": density " + dpi + " dpi (was " + now + ")");
            if (now != dpi) wm.setForcedDisplayDensityForUser(android.view.Display.DEFAULT_DISPLAY, dpi, android.os.UserHandle.USER_SYSTEM);
        } catch (android.os.RemoteException e) { D.log("desktop tasks: density: " + e); }
    }

    /** "APPID TITLE" of the task's app (its base activity): the title is its task description's label, else the app's */
    /** "APPID TITLE" of the windows of the system's dialogs of no task (a crash or ANR dialog): those of the package android,
     *  which shows them; in a Flatpak with the Flatpak's entry (android has none) */
    private static String system(android.content.Context ctx) {
        CharSequence label = "android";
        try {
            label = ctx.getPackageManager().getApplicationLabel(ctx.getPackageManager().getApplicationInfo("android", 0));
        } catch (android.content.pm.PackageManager.NameNotFoundException e) { }
        return (DesktopEntries.PORTAL ? DesktopEntries.PRODUCT : "android") + " " + label.toString().replace('\n', ' ');
    }

    private static String app(android.content.Context ctx, ActivityManager.RunningTaskInfo i) {
        ComponentName base = i.baseActivity != null ? i.baseActivity : i.topActivity;
        if (base == null) return null;
        String pkg = base.getPackageName();
        CharSequence label = i.taskDescription != null ? i.taskDescription.getLabel() : null;
        if (label == null) {
            label = pkg;
            try {
                label = ctx.getPackageManager().getApplicationLabel(ctx.getPackageManager().getApplicationInfo(pkg, 0));
            } catch (android.content.pm.PackageManager.NameNotFoundException e) { }
        }
        return appId(pkg) + " " + label.toString().replace('\n', ' ');
    }

    /** The xdg_toplevel app id of pkg's windows: the id of the desktop entry that starts it, so the desktop shows its icon and
     *  groups its windows (KWin and GNOME Shell find the entry by the app id). In a Flatpak: the app's entry (the portal's,
     *  PREFIX + package); the starter app's is the Flatpak's own; an app without one (the user said no) has the Flatpak's.
     *  Natively the package, the StartupWMClass of its entry. */
    static String appId(String pkg) {
        if (!DesktopEntries.PORTAL) return pkg;
        if (pkg.equals(AppConfig.STARTER) || Boolean.FALSE.equals(DesktopEntries.has(pkg))) return DesktopEntries.PRODUCT;
        return DesktopEntries.PREFIX + pkg;
    }
}
