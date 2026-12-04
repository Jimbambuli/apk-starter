package probe;

import android.app.WindowConfiguration;
import android.content.ComponentName;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.IBinder;
import android.os.UserHandle;
import android.util.proto.ProtoOutputStream;
import com.android.server.wm.ActivityRecordProto;
import com.android.server.wm.ConfigurationContainerProto;
import com.android.server.wm.DisplayAreaProto;
import com.android.server.wm.DisplayContentProto;
import com.android.server.wm.IdentifierProto;
import com.android.server.wm.RootWindowContainerProto;
import com.android.server.wm.TaskFragmentProto;
import com.android.server.wm.TaskProto;
import com.android.server.wm.WindowContainerChildProto;
import com.android.server.wm.WindowContainerProto;
import com.android.server.wm.WindowFramesProto;
import com.android.server.wm.WindowManagerServiceDumpProto;
import com.android.server.wm.WindowStateAnimatorProto;
import com.android.server.wm.WindowStateProto;
import com.android.server.wm.WindowSurfaceControllerProto;
import com.android.server.wm.WindowTokenProto;
import java.io.FileDescriptor;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * "dumpsys window --proto": the window hierarchy as WindowManagerService.dumpDebug writes it (WindowManagerServiceDumpProto),
 * what CTS reads with WindowManagerState. Built from what the broker knows: the tasks (Tasks, each with its activities) and
 * the windows the apps' window layers report (Windows). Display 0 holds one
 * TaskDisplayArea with the tasks, each with its activities and their windows (attrs.token: the activity token; a
 * sub-window's token is its parent's IWindow, as WindowState.mAttrs.token); windows of no activity are WindowTokens in a
 * leaf area above it. Children are written bottom first, as WindowContainer.dumpDebug does.
 * The focused window: the desktop's keyboard focus names the app (WlFocus), its focusable window registered last; without
 * one the focusable window registered last (as Accessibility's active window). The focused app is that window's activity,
 * else the resumed activity resumed last (dumpsys activity top).
 */
final class WindowsProto {
    private WindowsProto() {}

    static void dump(FileDescriptor fd) {
        List<Tasks.Task> tasks = Tasks.ordered();   // the front one first
        Collections.reverse(tasks);                  // bottom first
        List<Windows.W> ws = Windows.windows();
        Windows.W focus = null;
        for (Windows.W w : ws) {
            if (!w.visible || !w.focusable) continue;
            if (focus == null || focus.uid != WlFocus.focusedUid || w.uid == WlFocus.focusedUid) focus = w;
        }
        Am.Start top = null, focusedApp = null;
        for (Tasks.Task k : tasks) for (Am.Start s : acts(k)) {
            if (!s.paused && s.resumedAt > 0 && (top == null || s.resumedAt >= top.resumedAt)) top = s;
            if (focus != null && s.token != null && s.token == activityToken(focus, ws)) focusedApp = s;
        }
        if (focusedApp == null) focusedApp = top;

        ProtoOutputStream p = new ProtoOutputStream(fd);
        long root = p.start(WindowManagerServiceDumpProto.ROOT_WINDOW_CONTAINER);
        long rwc = p.start(RootWindowContainerProto.WINDOW_CONTAINER);
        identifier(p, WindowContainerProto.IDENTIFIER, Windows.ALL, 0, "ROOT");
        p.write(WindowContainerProto.VISIBLE, true);
        long child = p.start(WindowContainerProto.CHILDREN);
        display(p, tasks, ws, top, focusedApp);
        p.end(child);
        p.end(rwc);
        p.end(root);
        if (focus != null) identifier(p, WindowManagerServiceDumpProto.FOCUSED_WINDOW, focus.client, UserHandle.getUserId(focus.uid), focus.title);
        if (focusedApp != null) p.write(WindowManagerServiceDumpProto.FOCUSED_APP, shortName(focusedApp));
        p.write(WindowManagerServiceDumpProto.DISPLAY_FROZEN, false);
        p.write(WindowManagerServiceDumpProto.FOCUSED_DISPLAY_ID, android.view.Display.DEFAULT_DISPLAY);
        p.write(WindowManagerServiceDumpProto.WINDOW_FRAMES_VALID, true);
        p.flush();
    }

    private static void display(ProtoOutputStream p, List<Tasks.Task> tasks, List<Windows.W> ws, Am.Start top, Am.Start focusedApp) {
        long dc = p.start(WindowContainerChildProto.DISPLAY_CONTENT);
        Configuration global = Am.config();
        p.write(DisplayContentProto.ID, android.view.Display.DEFAULT_DISPLAY);
        p.write(DisplayContentProto.DPI, global.densityDpi);
        int[] d = WlFocus.display;
        if (d != null) {
            long di = p.start(DisplayContentProto.DISPLAY_INFO);
            p.write(android.view.DisplayInfoProto.LOGICAL_WIDTH, d[0]); p.write(android.view.DisplayInfoProto.LOGICAL_HEIGHT, d[1]);
            p.write(android.view.DisplayInfoProto.APP_WIDTH, d[0]); p.write(android.view.DisplayInfoProto.APP_HEIGHT, d[1]);
            p.write(android.view.DisplayInfoProto.NAME, "Built-in Screen");
            p.end(di);
        }
        if (focusedApp != null) p.write(DisplayContentProto.FOCUSED_APP, shortName(focusedApp));
        p.write(DisplayContentProto.FOCUSED_ROOT_TASK_ID, focusedApp != null ? focusedApp.task.id : -1);
        if (top != null) identifier(p, DisplayContentProto.RESUMED_ACTIVITY, top.token, UserHandle.getUserId(top.uid), shortName(top));
        p.write(DisplayContentProto.DISPLAY_READY, true);

        long rda = p.start(DisplayContentProto.ROOT_DISPLAY_AREA);
        long wc = p.start(DisplayAreaProto.WINDOW_CONTAINER);
        config(p, global, global);
        identifier(p, WindowContainerProto.IDENTIFIER, WindowsProto.class, 0, "Display 0 name=\"Built-in Screen\"");
        p.write(WindowContainerProto.VISIBLE, true);
        // the TaskDisplayArea with the tasks
        long c = p.start(WindowContainerProto.CHILDREN);
        long tda = p.start(WindowContainerChildProto.DISPLAY_AREA);
        long twc = p.start(DisplayAreaProto.WINDOW_CONTAINER);
        config(p, global, global);
        identifier(p, WindowContainerProto.IDENTIFIER, tasks, 0, "DefaultTaskDisplayArea");
        p.write(WindowContainerProto.VISIBLE, true);
        for (Tasks.Task k : tasks) task(p, k, ws, global);
        p.end(twc);
        p.write(DisplayAreaProto.NAME, "DefaultTaskDisplayArea");
        p.write(DisplayAreaProto.IS_TASK_DISPLAY_AREA, true);
        p.write(DisplayAreaProto.FEATURE_ID, android.window.DisplayAreaOrganizer.FEATURE_DEFAULT_TASK_CONTAINER);
        p.write(DisplayAreaProto.IS_IGNORING_ORIENTATION_REQUEST, Windows.ignoreOrientation.getOrDefault(0, true));
        p.end(tda);
        p.end(c);
        // windows of no activity (nor sub-windows of one): their WindowTokens in a leaf area above the tasks
        java.util.Map<IBinder, List<Windows.W>> other = new java.util.LinkedHashMap<>();
        for (Windows.W w : ws) {
            if (w.token != null && (Am.TOKENS.containsKey(w.token) || isWindow(w.token, ws))) continue;
            other.computeIfAbsent(w.token != null ? w.token : w.client, k -> new ArrayList<>()).add(w);
        }
        c = p.start(WindowContainerProto.CHILDREN);
        long leaf = p.start(WindowContainerChildProto.DISPLAY_AREA);
        long lwc = p.start(DisplayAreaProto.WINDOW_CONTAINER);
        identifier(p, WindowContainerProto.IDENTIFIER, other, 0, "Leaf:above tasks");
        p.write(WindowContainerProto.VISIBLE, true);
        for (java.util.Map.Entry<IBinder, List<Windows.W>> e : other.entrySet()) {
            long ch = p.start(WindowContainerProto.CHILDREN);
            long wt = p.start(WindowContainerChildProto.WINDOW_TOKEN);
            long twc2 = p.start(WindowTokenProto.WINDOW_CONTAINER);
            Windows.W first = e.getValue().get(0);
            identifier(p, WindowContainerProto.IDENTIFIER, e.getKey(), UserHandle.getUserId(first.uid), first.title);
            p.write(WindowContainerProto.VISIBLE, e.getValue().stream().anyMatch(w -> w.visible));
            for (Windows.W w : e.getValue()) window(p, w, ws, -1, global, global);
            p.end(twc2);
            p.write(WindowTokenProto.HASH_CODE, System.identityHashCode(e.getKey()));
            p.end(wt);
            p.end(ch);
        }
        p.end(lwc);
        p.write(DisplayAreaProto.NAME, "Leaf:above tasks");
        p.end(leaf);
        p.end(c);
        p.end(wc);
        p.write(DisplayAreaProto.NAME, "Display 0");
        p.write(DisplayAreaProto.IS_ROOT_DISPLAY_AREA, true);
        p.end(rda);
        p.end(dc);
    }

    /** the task's activities with a record (launched), bottom first */
    static List<Am.Start> acts(Tasks.Task k) {
        List<Am.Start> l = new java.util.ArrayList<>();
        synchronized (Tasks.LOCK) { for (Am.Start s : k.acts) if (Tasks.live(s) && s.token != null) l.add(s); }
        return l;
    }
    private static boolean resumed(Am.Start s) { return !s.paused && s.resumedAt > 0; }

    /** Task.dumpDebug, and ActivityRecord.dumpDebug of each of its activities (bottom first) */
    private static void task(ProtoOutputStream p, Tasks.Task k, List<Windows.W> ws, Configuration global) {
        List<Am.Start> l = acts(k);
        if (l.isEmpty()) return;
        Am.Start top = l.get(l.size() - 1);
        int id = k.id, user = k.userId;
        Configuration full = new Configuration(global);
        full.updateFrom(Am.taskConfig(top.size != null ? top.size : AppConfig.size(top.pkg.name)));
        full.windowConfiguration.setActivityType(Am.isHome(l.get(0)) ? WindowConfiguration.ACTIVITY_TYPE_HOME : WindowConfiguration.ACTIVITY_TYPE_STANDARD);
        Rect bounds = full.windowConfiguration.getBounds();
        boolean visible = false;
        for (Am.Start s : l) if (visible(s, ws)) visible = true;
        Am.Start res = null;
        for (Am.Start s : l) if (resumed(s)) res = s;

        long c = p.start(WindowContainerProto.CHILDREN);
        long t = p.start(WindowContainerChildProto.TASK);
        p.write(TaskProto.ID, id);
        p.write(TaskProto.ROOT_TASK_ID, id);
        p.write(TaskProto.FILLS_PARENT, false);
        bounds.dumpDebug(p, TaskProto.BOUNDS);
        bounds.dumpDebug(p, TaskProto.LAST_NON_FULLSCREEN_BOUNDS);
        p.write(TaskProto.SURFACE_WIDTH, bounds.width()); p.write(TaskProto.SURFACE_HEIGHT, bounds.height());
        if (res != null) identifier(p, TaskProto.RESUMED_ACTIVITY, res.token, user, shortName(res));
        if (k.realActivity != null) p.write(TaskProto.REAL_ACTIVITY, k.realActivity.flattenToShortString());
        if (k.origActivity != null) p.write(TaskProto.ORIG_ACTIVITY, k.origActivity.flattenToShortString());
        p.write(TaskProto.RESIZE_MODE, l.get(0).ai.resizeMode);
        if (k.affinity != null) p.write(TaskProto.AFFINITY, k.affinity);
        long tf = p.start(TaskProto.TASK_FRAGMENT);
        long wc = p.start(TaskFragmentProto.WINDOW_CONTAINER);
        config(p, full, full);
        // Task.writeIdentifierToProto: the component of its base intent
        identifier(p, WindowContainerProto.IDENTIFIER, k, user, k.intent != null && k.intent.getComponent() != null ? k.intent.getComponent().flattenToShortString() : "Task");
        p.write(WindowContainerProto.VISIBLE, visible);
        for (Am.Start s : l) activity(p, s, s == l.get(0), ws, id, full, global);
        p.end(wc);
        p.write(TaskFragmentProto.DISPLAY_ID, android.view.Display.DEFAULT_DISPLAY);
        p.write(TaskFragmentProto.ACTIVITY_TYPE, full.windowConfiguration.getActivityType());
        p.write(TaskFragmentProto.MIN_WIDTH, -1); p.write(TaskFragmentProto.MIN_HEIGHT, -1);
        p.end(tf);
        p.end(t);
        p.end(c);
    }
    private static boolean visible(Am.Start s, List<Windows.W> ws) { return !s.hidden && ws.stream().anyMatch(w -> w.visible && w.token == s.token); }

    /** ActivityRecord.dumpDebug */
    private static void activity(ProtoOutputStream p, Am.Start s, boolean root, List<Windows.W> ws, int id, Configuration full, Configuration global) {
        int user = UserHandle.getUserId(s.uid);
        String name = shortName(s);
        boolean visible = visible(s, ws);
        long ac = p.start(WindowContainerProto.CHILDREN);
        long a = p.start(WindowContainerChildProto.ACTIVITY);
        p.write(ActivityRecordProto.NAME, name);
        long tok = p.start(ActivityRecordProto.WINDOW_TOKEN);
        long awc = p.start(WindowTokenProto.WINDOW_CONTAINER);
        config(p, full, full);
        p.write(WindowContainerProto.ORIENTATION, s.orientation != null ? s.orientation : s.ai.screenOrientation);
        identifier(p, WindowContainerProto.IDENTIFIER, s.token, user, name);
        p.write(WindowContainerProto.VISIBLE, visible);
        for (Windows.W w : ws) if (w.token != null && w.token == s.token) window(p, w, ws, id, full, global);
        p.end(awc);
        p.write(WindowTokenProto.HASH_CODE, System.identityHashCode(s.token));
        p.write(WindowTokenProto.PAUSED, s.paused);
        p.end(tok);
        p.write(ActivityRecordProto.VISIBLE_REQUESTED, visible);
        p.write(ActivityRecordProto.CLIENT_VISIBLE, visible);
        p.write(ActivityRecordProto.VISIBLE, visible);
        p.write(ActivityRecordProto.FILLS_PARENT, s.occludes == null || s.occludes);
        p.write(ActivityRecordProto.STATE, resumed(s) ? "RESUMED" : s.stopped ? "STOPPED" : s.paused ? "PAUSED" : "INITIALIZING");
        p.write(ActivityRecordProto.FRONT_OF_TASK, root);   // mFrontOfTask: the root of its task
        if (s.pid > 0 || Am.pid(s) > 0) p.write(ActivityRecordProto.PROC_ID, Am.pid(s));
        p.write(ActivityRecordProto.TRANSLUCENT, s.occludes != null && !s.occludes);
        p.end(a);
        p.end(ac);
    }

    /** WindowState.dumpDebug, its sub-windows (attrs.token: this window's IWindow) as its children */
    private static void window(ProtoOutputStream p, Windows.W w, List<Windows.W> ws, int taskId, Configuration full, Configuration merged) {
        long c = p.start(WindowContainerProto.CHILDREN);
        long s = p.start(WindowContainerChildProto.WINDOW);
        long wc = p.start(WindowStateProto.WINDOW_CONTAINER);
        config(p, full, merged);
        identifier(p, WindowContainerProto.IDENTIFIER, w.client, UserHandle.getUserId(w.uid), w.title);
        p.write(WindowContainerProto.VISIBLE, w.visible);
        for (Windows.W sub : ws) if (sub.token == w.client) window(p, sub, ws, taskId, full, merged);
        p.end(wc);
        p.write(WindowStateProto.DISPLAY_ID, android.view.Display.DEFAULT_DISPLAY);
        p.write(WindowStateProto.STACK_ID, taskId);
        long at = p.start(WindowStateProto.ATTRIBUTES);
        p.write(android.view.WindowLayoutParamsProto.TYPE, w.type);
        p.write(android.view.WindowLayoutParamsProto.FLAGS, w.flags);
        p.end(at);
        long an = p.start(WindowStateProto.ANIMATOR);
        long sc = p.start(WindowStateAnimatorProto.SURFACE);
        p.write(WindowSurfaceControllerProto.SHOWN, w.visible);
        p.end(sc);
        p.end(an);
        p.write(WindowStateProto.REQUESTED_WIDTH, w.frame.width()); p.write(WindowStateProto.REQUESTED_HEIGHT, w.frame.height());
        p.write(WindowStateProto.HAS_SURFACE, w.visible);
        p.write(WindowStateProto.IS_READY_FOR_DISPLAY, w.visible);
        p.write(WindowStateProto.IS_ON_SCREEN, w.visible);
        p.write(WindowStateProto.IS_VISIBLE, w.visible);
        long fr = p.start(WindowStateProto.WINDOW_FRAMES);
        w.frame.dumpDebug(p, WindowFramesProto.FRAME);
        w.frame.dumpDebug(p, WindowFramesProto.COMPAT_FRAME);
        w.frame.dumpDebug(p, WindowFramesProto.PARENT_FRAME);
        w.frame.dumpDebug(p, WindowFramesProto.DISPLAY_FRAME);
        p.end(fr);
        p.end(s);
        p.end(c);
    }

    /** ConfigurationContainer.dumpDebug */
    private static void config(ProtoOutputStream p, Configuration full, Configuration merged) {
        long c = p.start(WindowContainerProto.CONFIGURATION_CONTAINER);
        full.dumpDebug(p, ConfigurationContainerProto.FULL_CONFIGURATION);
        merged.dumpDebug(p, ConfigurationContainerProto.MERGED_OVERRIDE_CONFIGURATION);
        p.end(c);
    }

    /** WindowContainer.writeIdentifierToProto */
    private static void identifier(ProtoOutputStream p, long field, Object o, int user, String title) {
        long t = p.start(field);
        p.write(IdentifierProto.HASH_CODE, System.identityHashCode(o));
        p.write(IdentifierProto.USER_ID, user);
        p.write(IdentifierProto.TITLE, title);
        p.end(t);
    }

    /** ActivityRecord.shortComponentName */
    private static String shortName(Am.Start s) { return new ComponentName(s.ai.packageName, s.ai.name).flattenToShortString(); }

    private static IBinder activityToken(Windows.W w, List<Windows.W> ws) {
        for (int n = 0; w != null && n < 8; n++) {
            if (w.token == null || Am.TOKENS.containsKey(w.token)) return w.token;
            IBinder parent = w.token; w = null;
            for (Windows.W x : ws) if (x.client == parent) w = x;
        }
        return null;
    }

    private static boolean isWindow(IBinder token, List<Windows.W> ws) {
        for (Windows.W w : ws) if (w.client == token) return true;
        return false;
    }
}
