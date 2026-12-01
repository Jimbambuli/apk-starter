package probe;

import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.media.Image;
import android.media.ImageReader;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.MergedConfiguration;
import android.window.ClientWindowFrames;
import android.view.IWindow;
import android.view.IWindowSession;
import android.view.InputDevice;
import android.view.InsetsState;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewRootImpl;
import android.view.WindowInsets;
import android.view.WindowLayout;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;
import android.view.WindowManagerGlobal;
import android.view.WindowRelayoutResult;
import android.app.WindowConfiguration;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The window layer: what WindowManagerService, SurfaceFlinger and InputDispatcher do for one app process, mapped onto
 * Wayland with the desktop as the only window manager. The framework is unchanged: WindowManagerGlobal.addView creates
 * a real ViewRootImpl, which talks to IWindowSession (this class answers it in-process), lays out with the frames and
 * configuration answered here, and draws with hwui into the Surface of its BLASTBufferQueue (an ImageReader here).
 *
 * Android window -> Wayland role (AOSP semantics, as ATL a30af9e20: activity dialogs stay in the app window):
 *   TYPE_BASE_APPLICATION (activity) and windows without an app token (system types)  -> xdg_toplevel (one task each)
 *   other application windows with an activity token (Dialog, TYPE_APPLICATION)          -> wl_subsurface in the task
 *     (also when added before the activity's own window, e.g. a Dialog shown in onCreate),
 *       with a dim/modal layer below when the window is touch-modal (FLAG_DIM_BEHIND: dimAmount black)
 *   sub-windows (TYPE_APPLICATION_PANEL/SUB_PANEL/ATTACHED_DIALOG: PopupWindow, menus) -> xdg_popup on the parent
 * Frames: android.view.WindowLayout (the code WMS uses), task bounds = toplevel size in device pixels.
 * Scale: device pixels = logical (Wayland) pixels * fractional scale; density = 160 * scale (1 dp = 1 logical px).
 */
final class WindowLayer {
    static final int DEFAULT_W = Integer.getInteger("wegc.task.w", 480), DEFAULT_H = Integer.getInteger("wegc.task.h", 640);
    static final int TOPLEVEL = 1, POPUP = 2, LAYER = 3;
    static final WindowLayout LAYOUT = new WindowLayout();
    static int nextId = 1;
    static long nextSc = 0x7700000L;
    static android.os.Handler main;
    static int outW, outH, outScale = 1, outRotation; static float outHz = 60;

    private static Method intCoreSetting;
    /** The broker's settings for this app (Am.coreSettings). */
    static int setting(String key, int def) {
        android.app.ActivityThread at = android.app.ActivityThread.currentActivityThread();
        if (at == null) return def;
        try {
            if (intCoreSetting == null) { intCoreSetting = android.app.ActivityThread.class.getDeclaredMethod("getIntCoreSetting", String.class, int.class); intCoreSetting.setAccessible(true); }
            return (Integer) intCoreSetting.invoke(at, key, def);
        } catch (ReflectiveOperationException e) { return def; }   // no settings: not bound by a broker
    }

    /** One toplevel = one task: its windows share its coordinate space (0,0 = top left of the toplevel). */
    static final class Task {
        final int id; IBinder token; Wnd root;
        int lw = setting("wegc_task_w", DEFAULT_W), lh = setting("wegc_task_h", DEFAULT_H), scale120 = 120, decoMode, states;
        boolean configured;
        Configuration reported;   // task override the activity has (ActivityRecord.mLastReportedConfiguration); at first
                                  // the one the broker launched it with: a new task's (probe.Am.taskConfig)
        int keptId;               // relaunch without a preserved window: the toplevel waits for the activity's next window
        final ArrayList<Wnd> stack = new ArrayList<>();
        Task(int id) { this.id = id; reported = taskConfig(this); }
        int pw() { return Math.round(lw * scale120 / 120f); }
        int ph() { return Math.round(lh * scale120 / 120f); }
        int density() { return Math.round(160 * scale120 / 120f); }
        int logical(int px) { return Math.round(px * 120f / scale120); }
    }

    /** One Android window (one ViewRootImpl). */
    static final class Wnd {
        final int id; final IWindow client; final ViewRootImpl vri;
        final LayoutParams attrs = new LayoutParams();
        Task task; Wnd parent; int role, dimId;
        final Rect frame = new Rect();
        int reqW = -1, reqH = -1;
        boolean visible, created, drawHooked, focused;
        long sc, bbq; ImageReader ir, oldIr; boolean surfaceHanded;
        long egl; Surface gs; int bw, bh;   // GPU path: native EGL window, its Java Surface, buffer size
        int shownLw, shownLh;               // logical size the desktop shows (last frame / viewport)
        final ArrayList<Consumer<SurfaceControl.Transaction>> sync = new ArrayList<>();
        int frames, dropped, uiDraws; long firstFrameNs;   // uiDraws: ViewRootImpl draws (OnDraw)
        long pollUntil;
        String title = "";
        Wnd(int id, IWindow c, ViewRootImpl v) { this.id = id; client = c; vri = v; }
        String name() { return id + "(" + (role == TOPLEVEL ? "toplevel" : role == POPUP ? "popup" : "layer") + " type=" + attrs.type + " " + attrs.getTitle() + ")"; }
    }

    static final Map<IBinder, Wnd> byClient = new HashMap<>();
    static final Map<Integer, Wnd> byId = new HashMap<>(), byDim = new HashMap<>();
    static final Map<Long, Wnd> bySc = new HashMap<>(), byBbq = new HashMap<>();
    static final Map<IBinder, Task> taskByToken = new HashMap<>();
    static final Map<Integer, Task> taskById = new HashMap<>();
    static int focusSurface = -1;
    static Wnd focused;

    // ---------------------------------------------------------------- start
    static void open() { connect(); attachLooper(); }

    /** Wayland connection, output size/scale (the display), keymap. Any thread, before the main Looper exists. */
    static void connect() {
        int ep = Win.nOpen();
        if (ep < 0) throw new IllegalStateException("no wayland display");
        A3.epPfd = android.os.ParcelFileDescriptor.adoptFd(ep); // keep reachable: its finalizer would close the epoll fd (probe b)
        output();
        A3.log("WAYLAND output " + outW + "x" + outH + " scale " + outScale + " rotation " + outRotation + " refresh " + Win.nOutput()[2] + " mHz");
    }

    /** The output as the display: its mode turned by its transform. Both are how far the content is turned, wl_output's
     *  transform counter-clockwise, Surface.ROTATION_* clockwise (Display.getRotation): 90 = ROTATION_270, 270 = ROTATION_90. */
    static void output() {
        int[] o = Win.nOutput();
        boolean turned = (o[4] & 1) != 0;
        int w = o[0] > 0 ? o[0] : 1280, h = o[1] > 0 ? o[1] : 800;
        outW = turned ? h : w; outH = turned ? w : h; outScale = Math.max(1, o[3]); outHz = o[2] / 1000f;
        outRotation = (4 - (o[4] & 3)) & 3;
    }

    static final java.util.List<android.hardware.display.IDisplayManagerCallback> displayCallbacks = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** wl_output changed (the desktop turned or resized it): DisplayManagerService.handleLogicalDisplayChangedLocked. */
    static void outputChanged() {
        int w = outW, h = outH, s = outScale, r = outRotation; float hz = outHz;
        output();
        if (w == outW && h == outH && s == outScale && r == outRotation && hz == outHz) return;
        A3.log("WAYLAND output now " + outW + "x" + outH + " scale " + outScale + " rotation " + outRotation + " refresh " + outHz);
        for (android.hardware.display.IDisplayManagerCallback c : displayCallbacks)
            try { c.onDisplayEvent(0, android.hardware.display.DisplayManagerGlobal.EVENT_DISPLAY_BASIC_CHANGED); }
            catch (android.os.RemoteException e) { displayCallbacks.remove(c); }
    }

    /** Wayland events on the main Looper (main thread). App processes started by the broker: ActivityThread.main
     *  prepares that Looper, so this runs with the process's first openSession (ViewRootImpl, main thread). */
    static void attachLooper() {
        if (main != null) return;
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) throw new IllegalStateException("not on the main thread");
        main = new android.os.Handler(android.os.Looper.getMainLooper());
        android.os.Looper.myQueue().addOnFileDescriptorEventListener(A3.epPfd.getFileDescriptor(),
                android.os.MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT,
                (f, ev) -> { Win.nDispatch(); return android.os.MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT; });
        Win.nDispatch();   // events that arrived before
    }

    static int globalDensity() { return 160 * outScale; }

    /** IWindowManager.openSession: the IWindowSession of this process. */
    static IWindowSession session() {
        attachLooper();
        final android.os.Binder b = new android.os.Binder();
        return (IWindowSession) java.lang.reflect.Proxy.newProxyInstance(WindowLayer.class.getClassLoader(), new Class<?>[] {IWindowSession.class}, (o, m, a) -> {
            String n = m.getName();
            switch (n) {
                case "asBinder": return b;
                case "addToDisplay": case "addToDisplayAsUser": case "addToDisplayWithoutInputChannel": return add(a);
                case "relayout": return relayout((IWindow) a[0], (LayoutParams) a[1], (Integer) a[2], (Integer) a[3], (Integer) a[4], (WindowRelayoutResult) a[8], (SurfaceControl) a[9]);
                case "relayoutAsync": relayout((IWindow) a[0], (LayoutParams) a[1], (Integer) a[2], (Integer) a[3], (Integer) a[4], null, null); return null;
                case "remove": remove((IBinder) a[0]); return null;
                case "finishDrawing": finishDrawing((IWindow) a[0]); return null;
            }
            if (A3.SEEN.add("session." + n)) A3.log("IPC session." + n);
            return A3.defaults(m.getReturnType());
        });
    }

    // ---------------------------------------------------------------- add / relayout / remove
    static ViewRootImpl vriOf(IWindow c) {
        try {
            Field f = c.getClass().getDeclaredField("mViewAncestor"); f.setAccessible(true);
            return (ViewRootImpl) ((java.lang.ref.WeakReference<?>) f.get(c)).get();
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    static boolean isSub(int t) { return t >= LayoutParams.FIRST_SUB_WINDOW && t <= LayoutParams.LAST_SUB_WINDOW; }
    static boolean isApp(int t) { return t >= LayoutParams.FIRST_APPLICATION_WINDOW && t <= LayoutParams.LAST_APPLICATION_WINDOW; }

    static Object add(Object[] a) {
        IWindow c = null; LayoutParams attrs = null; WindowRelayoutResult res = null;
        for (Object o : a) {
            if (o instanceof IWindow) c = (IWindow) o;
            else if (o instanceof LayoutParams) attrs = (LayoutParams) o;
            else if (o instanceof WindowRelayoutResult) res = (WindowRelayoutResult) o;
        }
        Task kept = attrs.type == LayoutParams.TYPE_BASE_APPLICATION && attrs.token != null ? taskByToken.get(attrs.token) : null;
        if (kept != null && (kept.root != null || kept.keptId == 0)) kept = null;
        Wnd w = new Wnd(kept != null ? kept.keptId : nextId++, c, vriOf(c));   // relaunched activity: same toplevel
        w.attrs.copyFrom(attrs);
        int t = attrs.type;
        if (isSub(t)) {
            Wnd p = byClient.get(attrs.token);
            if (p == null) { A3.log("WIN add type=" + t + ": parent token unknown -> ADD_BAD_SUBWINDOW_TOKEN"); return WindowManagerGlobal.ADD_BAD_SUBWINDOW_TOKEN; }
            w.parent = p; w.task = p.task; w.role = POPUP;
            if (res != null) res.frames.attachedFrame = new Rect(p.frame);
        } else if (t == LayoutParams.TYPE_TOAST) {
            // the app's own toast (Toast.TN; no SystemUI here): a layer of the task it is shown in, the focused one or
            // else its newest, at the frame WindowLayout gives (bottom centre), not touchable (input passes through)
            Task k = toastTask();
            if (k == null) { A3.log("WIN add toast: no task of this app to show it in"); return WindowManagerGlobal.ADD_OKAY; }
            w.task = k; w.parent = k.root; w.role = LAYER;
        } else if (isApp(t) && t != LayoutParams.TYPE_BASE_APPLICATION && attrs.token != null && taskByToken.get(attrs.token) != null
                && taskByToken.get(attrs.token).root != null) {
            w.task = taskByToken.get(attrs.token); w.parent = w.task.root; w.role = LAYER;
        } else if (isApp(t) && t != LayoutParams.TYPE_BASE_APPLICATION && (attrs.token == null || !Apps.isActivity(attrs.token))) {
            A3.log("WIN add type=" + t + ": no activity token -> ADD_BAD_APP_TOKEN"); return WindowManagerGlobal.ADD_BAD_APP_TOKEN;
        } else if (isApp(t) && t != LayoutParams.TYPE_BASE_APPLICATION) {
            // a window of an activity whose own window is not added yet (Dialog shown in onCreate): WMS puts it into the
            // activity's WindowToken all the same, so it waits as a layer of the task the activity window will create
            Task k = taskByToken.get(attrs.token);
            if (k == null) { k = new Task(w.id); k.token = attrs.token; taskById.put(k.id, k); taskByToken.put(attrs.token, k); }
            w.task = k; w.role = LAYER;
        } else {
            Task k = attrs.token != null ? taskByToken.get(attrs.token) : null;
            if (k == null || k.root != null) {
                k = new Task(w.id); k.token = attrs.token;
                taskById.put(k.id, k);
                if (attrs.token != null) taskByToken.put(attrs.token, k);
            }
            k.root = w; w.task = k; w.role = TOPLEVEL;
            if (k.token != null) top = k;   // a new activity task is on top
            for (Wnd l : k.stack) l.parent = w;   // layers added before the activity window
        }
        if (w.role == TOPLEVEL) w.task.stack.add(0, w); else w.task.stack.add(w);
        byClient.put(c.asBinder(), w); byId.put(w.id, w);
        A3.log("WIN add " + w.name() + " flags=0x" + Integer.toHexString(attrs.flags) + " task " + w.task.id);
        BrokerWindows.report(w, false);
        if (w.role == TOPLEVEL) {
            w.title = title(w);
            if (kept != null) {   // the desktop window stays; the new activity window takes over its surface
                kept.keptId = 0; w.created = true;
                Win.nSetTitle(w.id, w.title);
                A3.log("WIN " + w.id + " is the relaunched activity's window again");
            } else {
                Win.nToplevel(w.id, w.title, appId(w), 160, 120);   // returns after the first configure (onConfigure: size, decoration)
                w.created = true;
                linkTask(w);
                // the desktop's fractional scale (and size) can arrive with the first configure: an activity started
                // with another density than its task has now is relaunched before it is shown (not changed in place)
                relaunchIfNeeded(w.task);
            }
            for (Wnd l : w.task.stack) if (l.role == LAYER && l.visible && !l.created) place(l);   // waited for this toplevel
        }
        if (res != null) fill(w, res);
        return WindowManagerGlobal.ADD_OKAY | WindowManagerGlobal.ADD_FLAG_APP_VISIBLE;
    }

    static Task toastTask() {
        if (focused != null && focused.task.root != null) return focused.task;
        Task n = null;
        for (Task k : taskById.values()) if (k.root != null && k.root.created && (n == null || k.id > n.id)) n = k;
        return n;
    }

    static String title(Wnd w) {
        CharSequence t = w.attrs.accessibilityTitle;
        if (t == null || t.length() == 0) t = w.attrs.getTitle();
        return t == null ? "" : t.toString();
    }
    static String appId(Wnd w) { return w.attrs.packageName != null ? w.attrs.packageName : "android"; }

    static int relayout(IWindow c, LayoutParams attrs, int rw, int rh, int vis, WindowRelayoutResult out, SurfaceControl outSc) {
        Wnd w = byClient.get(c.asBinder());
        if (w == null) return 0;
        if (attrs != null) w.attrs.copyFrom(attrs);
        w.reqW = rw; w.reqH = rh;
        boolean wasVisible = w.visible;
        w.visible = vis == View.VISIBLE;
        if (wasVisible != w.visible || attrs != null) BrokerWindows.report(w, false);
        if (w.role == TOPLEVEL) {
            String t = title(w);
            if (!t.equals(w.title)) { w.title = t; Win.nSetTitle(w.id, t); A3.log("WIN " + w.id + " title \"" + t + "\""); }
        }
        WindowRelayoutResult r = out != null ? out : new WindowRelayoutResult();
        fill(w, r);
        int res = 0;
        if (w.visible) {
            if (w.sc == 0) { w.sc = nextSc += 16; bySc.put(w.sc, w); res |= WindowManagerGlobal.RELAYOUT_RES_SURFACE_CHANGED; }
            if (outSc != null) assign(outSc, w.sc);
            hookDraw(w);
            place(w);
            if (!wasVisible) {
                refocus();
                if (ownSurface(w)) res |= WindowManagerGlobal.RELAYOUT_RES_FIRST_TIME;   // the app is asked to draw and the end reported (finishDrawing)
            }
        } else {
            if (outSc != null && outSc.isValid()) outSc.release();
            hide(w);
        }
        return res;
    }

    /** SurfaceControl without SurfaceFlinger: a handle that only this layer interprets (natives are stand-ins). */
    static void assign(SurfaceControl sc, long handle) {
        try {
            Field f = SurfaceControl.class.getDeclaredField("mNativeObject"); f.setAccessible(true);
            if (f.getLong(sc) == handle) return;
            Method m = SurfaceControl.class.getDeclaredMethod("assignNativeObject", long.class, String.class); m.setAccessible(true);
            m.invoke(sc, handle, "wegc.relayout");
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    static InsetsState insets(Task t) {
        InsetsState s = new InsetsState();
        s.setDisplayFrame(new Rect(0, 0, t.pw(), t.ph()));
        return s;
    }

    /** The task's override configuration, as WMS gives a freeform task: bounds, screen size in dp, density. */
    static Configuration taskConfig(Task t) {
        Configuration c = new Configuration();
        c.unset();
        int pw = t.pw(), ph = t.ph(), d = t.density();
        Rect b = new Rect(0, 0, pw, ph);
        c.windowConfiguration.setBounds(b); c.windowConfiguration.setAppBounds(b); c.windowConfiguration.setMaxBounds(b);
        c.windowConfiguration.setWindowingMode(WindowConfiguration.WINDOWING_MODE_FREEFORM);
        c.windowConfiguration.setRotation(Surface.ROTATION_0);
        c.densityDpi = d;
        c.screenWidthDp = Math.round(pw * 160f / d); c.screenHeightDp = Math.round(ph * 160f / d);
        c.smallestScreenWidthDp = Math.min(c.screenWidthDp, c.screenHeightDp);
        c.orientation = pw > ph ? Configuration.ORIENTATION_LANDSCAPE : Configuration.ORIENTATION_PORTRAIT;
        c.screenLayout = Configuration.reduceScreenLayout(Configuration.SCREENLAYOUT_SIZE_XLARGE | Configuration.SCREENLAYOUT_LONG_YES,
                Math.max(c.screenWidthDp, c.screenHeightDp), c.smallestScreenWidthDp)
                | (Configuration.SCREENLAYOUT_LAYOUTDIR_LTR) | Configuration.SCREENLAYOUT_ROUND_NO;
        return c;
    }

    static Configuration global() {
        return new Configuration(android.app.ActivityThread.currentActivityThread().getConfiguration());
    }

    /** The activity task on top in this process: the newest, or the one the desktop focused last. */
    static Task top;
    /** The process' configuration, as WindowProcessController: that of its top activity (the task's override over the
     *  global configuration). It comes to the process as the global part of the windows' merged configuration
     *  (ActivityThread's config callback of ViewRootImpl: Application and process resources). */
    static Configuration procConfig() {
        Configuration c = global();
        if (top != null) c.updateFrom(taskConfig(top));
        return c;
    }

    /** Frames by WindowLayout (the code WMS uses), configuration and insets of the window's task. */
    static void fill(Wnd w, WindowRelayoutResult r) {
        Task t = w.task;
        Rect bounds = new Rect(0, 0, t.pw(), t.ph());
        InsetsState st = insets(t);
        ClientWindowFrames f = r.frames;
        f.attachedFrame = w.role == POPUP ? new Rect(w.parent.frame) : null;
        Rect safe = new Rect(); st.getDisplayCutoutSafe(safe);
        LAYOUT.computeFrames(w.attrs, st, safe, bounds, WindowConfiguration.WINDOWING_MODE_FREEFORM,
                w.reqW, w.reqH, WindowInsets.Type.defaultVisible(), 1f, f);
        // the toplevel is the task: an activity window (WindowLayout does not fit a TYPE_BASE_APPLICATION window of a
        // multi-window task to the display frame) cannot be larger than it, as a freeform task's surface crops it; a
        // floating (dialog-themed) activity whose wrap_content measure exceeded the task is laid out within the task
        if (w.role == TOPLEVEL && !bounds.contains(f.frame)) {
            Rect was = new Rect(f.frame);
            if (f.frame.intersect(bounds)) { f.parentFrame.intersect(bounds); f.displayFrame.intersect(bounds); }
            if (!was.equals(f.frame)) A3.log("WIN " + w.id + " frame " + was.toShortString() + " beyond task " + bounds.toShortString() + ": " + f.frame.toShortString());
        }
        // an activity window with nothing in it (a translucent activity that only hosts a dialog: wrap_content measured
        // 0x0) still is the task's toplevel, which is mapped only with content: it covers the task, its layers lie in it
        if (w.role == TOPLEVEL && f.frame.isEmpty()) {
            A3.log("WIN " + w.id + " frame " + f.frame.toShortString() + " empty: the task " + bounds.toShortString());
            f.frame.set(bounds); f.parentFrame.set(bounds); f.displayFrame.set(bounds);
        }
        w.frame.set(f.frame);
        r.mergedConfiguration.setConfiguration(procConfig(), taskConfig(t));
        r.insetsState.set(st, true);
        r.syncSeqId = 0;
    }

    /** Creates or moves the Wayland surface of a window that became visible (toplevels exist from add on). */
    static void place(Wnd w) {
        Task t = w.task;
        if (w.role == LAYER) {
            Wnd root = t.root;
            if (root == null) { A3.log("WIN " + w.name() + " visible before its activity window: placed when that is added"); return; }
            boolean modal = (w.attrs.flags & (LayoutParams.FLAG_NOT_TOUCH_MODAL | LayoutParams.FLAG_NOT_TOUCHABLE)) == 0;
            if (modal) {
                if (w.dimId == 0) { w.dimId = nextId++; byDim.put(w.dimId, w); }
                int a = (w.attrs.flags & LayoutParams.FLAG_DIM_BEHIND) != 0 ? Math.round(w.attrs.dimAmount * 255) : 0;
                Win.nSolid(w.dimId, root.id, a << 24, 0, 0, t.lw, t.lh);
            }
            int x = t.logical(w.frame.left), y = t.logical(w.frame.top);
            if (!w.created) {
                Win.nSub(w.id, root.id, x, y); w.created = true;
                if ((w.attrs.flags & LayoutParams.FLAG_NOT_TOUCHABLE) != 0) Win.nNoInput(w.id);   // touches pass through (toast)
                A3.log("WIN " + w.name() + " as wl_subsurface at " + x + "," + y + (modal ? ", modal layer " + w.dimId : ""));
            }
            else Win.nSubPos(w.id, root.id, x, y);
        } else if (w.role == POPUP) {
            Wnd p = w.parent;
            while (p.role == LAYER) p = p.task.root;     // xdg_popup parents are xdg_surfaces: a dialog's popup hangs on its toplevel
            int lw = Math.max(1, t.logical(w.frame.width())), lh = Math.max(1, t.logical(w.frame.height()));
            int plw = Math.max(1, t.logical(p.frame.width())), plh = Math.max(1, t.logical(p.frame.height()));
            int x = Math.min(Math.max(0, t.logical(w.frame.left - p.frame.left)), plw - 1);   // anchor must touch the parent geometry
            int y = Math.min(Math.max(0, t.logical(w.frame.top - p.frame.top)), plh - 1);
            if (!w.created) {
                boolean grab = (w.attrs.flags & LayoutParams.FLAG_NOT_FOCUSABLE) == 0;
                Win.nPopup(w.id, p.id, x, y, lw, lh, grab);
                w.created = true;
                A3.log("WIN " + w.name() + " as xdg_popup on " + p.id + " at " + x + "," + y + " " + lw + "x" + lh + (grab ? " grab" : ""));
            } else Win.nPopupMove(w.id, x, y, lw, lh);
        }
    }

    static void hide(Wnd w) {
        if (w.role == TOPLEVEL || !w.created) return;
        if (w.dimId != 0) { Win.nDestroy(w.dimId); byDim.remove(w.dimId); w.dimId = 0; }
        if (w.egl != 0) Win.nUnmap(w.id); else Win.nDestroy(w.id);   // GPU: hwui's EGL window stays on the wl_surface
        w.created = false;
        refocus();
    }

    static void remove(IBinder client) {
        Wnd w = byClient.remove(client);
        if (w == null) return;
        A3.log("WIN remove " + w.name() + " frames=" + w.frames + " dropped=" + w.dropped);
        BrokerWindows.report(w, true);
        byId.remove(w.id); bySc.remove(w.sc); byBbq.remove(w.bbq);
        if (w.dimId != 0) { Win.nDestroy(w.dimId); byDim.remove(w.dimId); }
        boolean surf = w.created || w.egl != 0;
        // an activity relaunched without its window (relaunch): the desktop window (task) stays for its next window
        boolean keep = w.role == TOPLEVEL && w.task.keptId == w.id;
        if (w.gs != null) { w.gs.release(); w.gs = null; w.egl = 0; }   // wl_egl_window before its wl_surface
        if (surf && !keep) Win.nDestroy(w.id);
        w.task.stack.remove(w);
        if (keep) w.task.root = null;
        else if (w.role == TOPLEVEL) { taskById.remove(w.task.id); if (w.task.token != null) taskByToken.remove(w.task.token); if (top == w.task) top = null; }
        if (w.ir != null) w.ir.close();
        if (w.oldIr != null) w.oldIr.close();
        if (focused == w) focused = null;
        refocus();
    }

    // ---------------------------------------------------------------- buffers (BLASTBufferQueue = ImageReader per window)
    static ImageReader reader(Wnd x, int w, int h) {
        ImageReader r = ImageReader.newInstance(Math.max(1, w), Math.max(1, h), PixelFormat.RGBA_8888, 3,
                HardwareBuffer.USAGE_CPU_READ_OFTEN | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT);
        return r;
    }

    static void bbqUpdate(long bbq, long sc, int width, int height) {
        Wnd w = bySc.get(sc);
        if (w == null) { SurfaceLayer.bbqUpdate(bbq, sc, width, height); return; }
        w.bbq = bbq; byBbq.put(bbq, w);
        if (Gpu.ON) {
            if (w.bw == width && w.bh == height) return;
            A3.log("WIN " + w.id + " buffer " + width + "x" + height + " (GPU" + (w.bw > 0 ? ", was " + w.bw + "x" + w.bh : "") + ")");
            w.bw = width; w.bh = height;
            if (w.egl != 0) { Gpu.resize(w.egl, width, height); shown(w, width, height); }
            return;
        }
        if (w.ir != null && w.ir.getWidth() == width && w.ir.getHeight() == height) return;
        A3.log("WIN " + w.id + " buffer " + width + "x" + height + (w.ir != null ? " (was " + w.ir.getWidth() + "x" + w.ir.getHeight() + ")" : ""));
        ImageReader old = w.ir;
        w.ir = reader(w, width, height);
        if (old != null) {
            if (w.oldIr != null) w.oldIr.close();
            w.oldIr = old;
            // the ViewRootImpl's Surface gets the new producer; ViewRootImpl sees the new generation id after relayout
            // (surfaceReplaced) and hands it to hwui (ThreadedRenderer.updateSurface)
            if (w.surfaceHanded) {
                try {
                    Field f = ViewRootImpl.class.getDeclaredField("mSurface"); f.setAccessible(true);
                    ((Surface) f.get(w.vri)).transferFrom(w.ir.getSurface());
                } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
            }
        }
    }

    /** GPU path: the window's logical size on the desktop (viewport) for a buffer of w x h px. */
    static void shown(Wnd w, int width, int height) {
        w.shownLw = w.task.logical(width); w.shownLh = w.task.logical(height);
        Win.nGpuWindow(w.id, w.shownLw, w.shownLh);
        main.post(SurfaceLayer::sync);   // what of its SurfaceViews lies inside
    }

    static Surface bbqSurface(long bbq) {
        if (SurfaceLayer.owns(bbq)) return SurfaceLayer.bbqSurface(bbq);
        Wnd w = byBbq.get(bbq);
        if (Gpu.ON && w != null) {
            if (w.gs == null) {
                long p = w.created ? Gpu.create(w.id, Math.max(1, w.bw), Math.max(1, w.bh)) : 0;
                if (p == 0) { A3.log("WIN " + w.name() + ": no EGL window (created=" + w.created + ")"); return null; }
                try { w.gs = Gpu.surface(p); } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
                w.egl = p;
                A3.log("WIN " + w.id + " EGL window " + w.bw + "x" + w.bh);
            }
            shown(w, w.bw, w.bh);
            w.surfaceHanded = true;
            return w.gs;
        }
        if (w == null || w.ir == null) return null;
        w.surfaceHanded = true;
        return w.ir.getSurface();
    }

    static boolean bbqSync(long bbq, Consumer<SurfaceControl.Transaction> cb) {
        Wnd w = byBbq.get(bbq);
        if (w == null) return false;
        w.sync.add(cb);
        return true;
    }

    static boolean bbqSame(long bbq, long sc) { Wnd w = byBbq.get(bbq); return w != null && w.sc == sc; }

    static Object attachInfo(ViewRootImpl v) throws ReflectiveOperationException {
        Field f = ViewRootImpl.class.getDeclaredField("mAttachInfo"); f.setAccessible(true);
        return f.get(v);
    }

    /**
     * Frame pick-up: ViewRootImpl.draw dispatches OnDraw before ThreadedRenderer.draw; the one-shot frame-complete
     * callback for that frame (render thread) brings the finished image to the main thread (probe a3: the
     * ImageReader's own listener does not fire with the host BufferQueue).
     */
    static void hookDraw(Wnd w) {
        if (w.drawHooked) return;
        w.drawHooked = true;
        try {
            Object ai = attachInfo(w.vri);
            Field tob = ai.getClass().getDeclaredField("mTreeObserver"); tob.setAccessible(true);
            final Field trf = ai.getClass().getDeclaredField("mThreadedRenderer"); trf.setAccessible(true);
            ((android.view.ViewTreeObserver) tob.get(ai)).addOnDrawListener(() -> {
                w.uiDraws++;
                try {
                    android.graphics.HardwareRenderer tr = (android.graphics.HardwareRenderer) trf.get(ai);
                    if (tr != null) tr.setFrameCompleteCallback(() -> main.post(() -> collect(w)));
                    else main.post(() -> collect(w));   // software draw: unlockCanvasAndPost has queued the buffer
                    if (!Gpu.ON) poll(w);   // GPU: Mesa commits RenderThread frames itself
                } catch (IllegalAccessException e) { throw new RuntimeException(e); }
            });
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    /**
     * RenderThread animations (AnimatedVectorDrawable, ripples) queue frames without a UI-thread draw, and neither the
     * ImageReader listener nor the frame-metrics observer report them on the host (both tried: never called). So after
     * every draw and every picked-up image the window's reader is polled on each vsync for one more second.
     */
    static final android.view.Choreographer.FrameCallback POLL = new android.view.Choreographer.FrameCallback() {
        public void doFrame(long t) {
            long now = SystemClock.uptimeMillis(); boolean more = false;
            for (Wnd w : new ArrayList<>(byId.values())) if (w.pollUntil > now) { more = true; collect(w); }
            polling = more;
            if (more) android.view.Choreographer.getInstance().postFrameCallback(this);
        }
    };
    static boolean polling;
    static void poll(Wnd w) {
        w.pollUntil = SystemClock.uptimeMillis() + 1000;
        if (!polling) { polling = true; android.view.Choreographer.getInstance().postFrameCallback(POLL); }
    }

    static FrameListener frameListener;
    interface FrameListener { void onFrame(Wnd w, long availNs, long copyNs); }

    static void collect(Wnd w) {
        if (Gpu.ON) { collectGpu(w); return; }
        if (!byClient.containsKey(w.client.asBinder()) || w.ir == null) return;
        long t0 = System.nanoTime();
        Image img = w.ir.acquireNextImage();   // one image per completed frame (acquireLatestImage loops forever on the host BufferQueue)
        boolean fromOld = false;
        if (img == null && w.oldIr != null) { img = w.oldIr.acquireNextImage(); fromOld = true; }
        if (img == null) return;
        if (!fromOld && w.oldIr != null) { w.oldIr.close(); w.oldIr = null; }
        Image.Plane pl = img.getPlanes()[0];
        int iw = img.getWidth(), ih = img.getHeight();
        long copy = w.created ? Win.nPresent(w.id, pl.getBuffer(), pl.getRowStride(), iw, ih, w.task.logical(iw), w.task.logical(ih)) : -2;
        if (copy >= 0) { w.shownLw = w.task.logical(iw); w.shownLh = w.task.logical(ih); }
        img.close();
        poll(w);
        if (copy == -1) w.dropped++;
        else if (copy >= 0) {
            if (w.frames++ == 0) { w.firstFrameNs = t0; A3.log("WIN " + w.name() + " first frame " + iw + "x" + ih + " px, shown " + w.task.logical(iw) + "x" + w.task.logical(ih)); enterAnimationComplete(w); }
        }
        for (Consumer<SurfaceControl.Transaction> c : new ArrayList<>(w.sync)) c.accept(new SurfaceControl.Transaction());
        w.sync.clear();
        if (copy >= 0 && frameListener != null) frameListener.onFrame(w, t0, copy);
    }

    static void firstFrame(Wnd w, long t0) {
        w.firstFrameNs = t0;
        A3.log("WIN " + w.name() + " first frame " + w.bw + "x" + w.bh + " px (GPU), shown " + w.task.logical(w.bw) + "x" + w.task.logical(w.bh));
        enterAnimationComplete(w);
    }

    /** IWindowSession.finishDrawing: a window whose surface the app draws itself (Window.takeSurface: native activities)
     *  has its first frame; hwui's frames come to collectGpu. */
    static void finishDrawing(IWindow c) {
        Wnd w = byClient.get(c.asBinder());
        if (w == null || !Gpu.ON || w.egl == 0 || !w.created || w.frames > 0 || !ownSurface(w)) return;
        w.frames = 1;
        firstFrame(w, System.nanoTime());
        if (frameListener != null) frameListener.onFrame(w, w.firstFrameNs, 0);
    }
    static boolean ownSurface(Wnd w) {
        try {
            Field f = ViewRootImpl.class.getDeclaredField("mSurfaceHolder"); f.setAccessible(true);
            return f.get(w.vri) != null;
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    /** GPU path: hwui has swapped (eglSwapBuffers, Mesa committed the dmabuf on the wl_surface): count, release syncs. */
    static void collectGpu(Wnd w) {
        if (!byClient.containsKey(w.client.asBinder()) || w.egl == 0) return;
        long t0 = System.nanoTime();
        if (w.created) {
            shown(w, w.bw, w.bh);
            if (w.frames++ == 0) firstFrame(w, t0);
        }
        for (Consumer<SurfaceControl.Transaction> c : new ArrayList<>(w.sync)) c.accept(new SurfaceControl.Transaction());
        w.sync.clear();
        if (w.created && frameListener != null) frameListener.onFrame(w, t0, 0);
    }

    /**
     * One task across processes: an activity started over an activity of another process in the same task (e.g. the
     * permission dialog of PermissionController over the requesting app) is shown by Android over its caller. Here
     * each process has its own toplevels, so the activity's toplevel becomes a child of the caller's (xdg-foreign: the
     * caller's process exports its toplevel, the broker knows the task) and the desktop keeps it above that window.
     */
    static void linkTask(Wnd w) {
        IBinder token = w.task.token;
        if (token == null || !Apps.isActivity(token)) return;
        try {
            IBinder acc = android.app.ActivityTaskManager.getService().getActivityClientController().asBinder();
            String parent = taskWindowCall(acc, TASK_WINDOW_PARENT, token, null);
            if (parent != null && Win.nSetForeignParent(w.id, parent)) A3.log("WIN " + w.id + " child of the task's window of another process");
            String h = Win.nExport(w.id);
            if (h != null) taskWindowCall(acc, TASK_WINDOW_SET, token, h);
        } catch (android.os.RemoteException | RuntimeException e) { A3.log("WIN " + w.id + " task link: " + e); }   // stand-in services (no broker)
    }
    static final int TASK_WINDOW_SET = IBinder.LAST_CALL_TRANSACTION, TASK_WINDOW_PARENT = IBinder.LAST_CALL_TRANSACTION - 1;   // as broker Am.Acc
    static String taskWindowCall(IBinder acc, int code, IBinder token, String handle) throws android.os.RemoteException {
        android.os.Parcel d = android.os.Parcel.obtain(acc), r = android.os.Parcel.obtain(acc);   // RPC binder: parcels made for that binder
        try {
            d.writeStrongBinder(token);
            if (handle != null) d.writeString(handle);
            acc.transact(code, d, r, 0);
            return code == TASK_WINDOW_PARENT ? r.readString() : null;
        } finally { d.recycle(); r.recycle(); }
    }

    /** The activity's window is on screen: WMS tells the activity that its enter transition is over (ActivityRecord
     *  -> scheduleEnterAnimationComplete; Activity.onEnterAnimationComplete). The desktop has no transition animations,
     *  so that is the first frame of its toplevel (PermissionController ignores touches until then: tap jacking). */
    static void enterAnimationComplete(Wnd w) {
        if (w.role != TOPLEVEL || w.task.token == null || !Apps.isActivity(w.task.token)) return;
        try { ((android.app.IApplicationThread) android.app.ActivityThread.currentActivityThread().getApplicationThread()).scheduleEnterAnimationComplete(w.task.token); }
        catch (android.os.RemoteException e) { throw new RuntimeException(e); }
    }

    // ---------------------------------------------------------------- toplevel events
    static Task taskOfSurface(int id) { Wnd w = byId.get(id); return w != null && w.role == TOPLEVEL ? w.task : null; }

    static void configure(int id, int lw, int lh, int states, int deco) {
        Task t = taskOfSurface(id);
        if (t == null) return;
        boolean first = !t.configured;
        t.configured = true; t.states = states;
        if (deco != t.decoMode || first) A3.log("WIN " + id + " decoration " + (deco == 2 ? "server_side" : deco == 1 ? "client_side (own caption not built)" : "none (no xdg-decoration)"));
        t.decoMode = deco;
        boolean resized = lw > 0 && lh > 0 && (lw != t.lw || lh != t.lh);
        // a floating activity window (dialog theme) smaller than its task makes the toplevel that size; the desktop then
        // configures the toplevel with it: that is the window's size, not a new task size (Android keeps the task)
        Wnd r = t.root;
        if (resized && !first && r != null && r.shownLw == lw && r.shownLh == lh && (lw < t.lw || lh < t.lh)) {
            A3.log("WIN " + id + " configure " + lw + "x" + lh + ": the floating window's own size, task stays " + t.lw + "x" + t.lh);
            return;
        }
        if (resized) { t.lw = lw; t.lh = lh; }
        A3.log("WIN " + id + " configure " + lw + "x" + lh + " states=" + states + " -> task " + t.lw + "x" + t.lh + " logical, " + t.pw() + "x" + t.ph() + " px");
        if (resized && !first) { resizeTask(t); if ((states & 3) == 0) BrokerWindows.size(t.token, lw, lh); }
    }

    static void scale(int id, int scale120) {
        Task t = taskOfSurface(id);
        if (t == null || t.scale120 == scale120) return;
        A3.log("WIN " + id + " fractional scale " + scale120 + "/120 -> density " + Math.round(160 * scale120 / 120f));
        t.scale120 = scale120;
        if (t.root.vri != null && t.root.sc != 0) resizeTask(t);
    }

    /** New task bounds/density: every window of the task gets IWindow.resized (as WMS after a task resize), unless the
     *  task's activity is relaunched for it (ATMS: ActivityRecord.ensureActivityConfiguration). */
    static void resizeTask(Task t) {
        if (relaunchIfNeeded(t)) return;
        for (Wnd w : new ArrayList<>(t.stack)) {
            WindowRelayoutResult r = new WindowRelayoutResult();
            fill(w, r);
            try { w.client.resized(r, false, true, 0, false, false); }
            catch (android.os.RemoteException e) { throw new RuntimeException(e); }
            if (w.dimId != 0) Win.nSolid(w.dimId, t.root.id, (w.attrs.flags & LayoutParams.FLAG_DIM_BEHIND) != 0 ? Math.round(w.attrs.dimAmount * 255) << 24 : 0, 0, 0, t.lw, t.lh);
        }
    }

    /**
     * ActivityRecord.ensureActivityConfiguration for the task's activity: the configuration changes from the one last
     * reported to it to the task's now (getConfigurationChanges: size changes only when they cross a bucket of its resources, SizeConfigurationBuckets;
     * window configuration never), and if it does not handle all of them itself (android:configChanges,
     * shouldRelaunchLocked) it is relaunched as ATMS does (relaunchActivityLocked): ActivityRelaunchItem with the new
     * configuration, window preserved only for a pure resize (isResizeOnlyChange), then resumed. Otherwise the
     * windows' resized carries the new configuration to it (onConfigurationChanged for what it handles).
     */
    static boolean relaunchIfNeeded(Task t) {
        Configuration before = t.reported, now = taskConfig(t);
        t.reported = now;
        if (t.token == null || t.root == null) return false;
        android.app.ActivityThread at = android.app.ActivityThread.currentActivityThread();
        android.app.Activity a = at.getActivity(t.token);
        android.content.pm.ActivityInfo ai;
        try { Field f = android.app.Activity.class.getDeclaredField("mActivityInfo"); f.setAccessible(true); ai = (android.content.pm.ActivityInfo) f.get(a); }
        catch (ReflectiveOperationException | RuntimeException e) { ai = null; }
        if (a == null || ai == null) return false;
        Configuration g = global(), ob = new Configuration(g), nb = new Configuration(g);
        ob.updateFrom(before); nb.updateFrom(now);
        int changes = ob.diff(nb);
        Configuration[] sizes = a.getResources().getSizeConfigurations();
        if (sizes != null) changes = android.window.SizeConfigurationBuckets.filterDiff(changes, ob, nb, new android.window.SizeConfigurationBuckets(sizes));
        changes &= ~android.content.pm.ActivityInfo.CONFIG_WINDOW_CONFIGURATION;
        int unhandled = changes & ~ai.getRealConfigChanged();
        if (unhandled == 0) return false;
        final int resizeOnly = android.content.pm.ActivityInfo.CONFIG_SCREEN_SIZE | android.content.pm.ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE
                | android.content.pm.ActivityInfo.CONFIG_ORIENTATION | android.content.pm.ActivityInfo.CONFIG_SCREEN_LAYOUT;
        boolean preserve = (changes & ~resizeOnly) == 0;
        A3.log("WIN " + t.root.id + " relaunch " + ai.name + ": changes 0x" + Integer.toHexString(changes) + " ("
                + Configuration.configurationDiffToString(changes) + "), handles 0x" + Integer.toHexString(ai.getRealConfigChanged())
                + (preserve ? ", window preserved" : ", new window in the same toplevel"));
        if (!preserve) t.keptId = t.root.id;
        android.app.IApplicationThread app = at.getApplicationThread();
        android.app.servertransaction.ClientTransaction ct = new android.app.servertransaction.ClientTransaction(app);
        ct.addTransactionItem(new android.app.servertransaction.ActivityRelaunchItem(t.token, null, null, changes,
                new android.util.MergedConfiguration(procConfig(), now), preserve, new android.window.ActivityWindowInfo(), android.view.Display.DEFAULT_DISPLAY));
        ct.addTransactionItem(new android.app.servertransaction.ResumeActivityItem(t.token, false, false));
        try { app.scheduleTransaction(ct); } catch (android.os.RemoteException e) { throw new RuntimeException(e); }
        return true;
    }

    static void close(int id) {
        Task t = taskOfSurface(id);
        A3.log("WIN " + id + " close requested by the desktop");
        if (t != null && t.token != null && Apps.isActivity(t.token)) Apps.finish(t.token);
    }

    // ---------------------------------------------------------------- focus
    static void focus(int id, boolean has) {
        if (has) focusSurface = id; else if (focusSurface == id) focusSurface = -1;
        Task ft = has ? taskOfSurface(id) : null;
        if (ft != null && ft.token != null) top = ft;
        refocus();
    }

    /** Focused window: the keyboard-focused popup, or the top focusable window of the keyboard-focused task. */
    static void refocus() {
        Wnd n = null, s = byId.get(focusSurface);
        if (s != null && s.role == POPUP) n = s;
        else if (s != null) {
            for (Wnd w : s.task.stack)
                if (w.visible && w.role != POPUP && (w.attrs.flags & LayoutParams.FLAG_NOT_FOCUSABLE) == 0) n = w;
        }
        BrokerInput.focus(n != null);
        if (n == focused) return;
        Wnd o = focused; focused = n;
        if (o != null && byClient.containsKey(o.client.asBinder())) o.vri.windowFocusChanged(false);
        if (n != null) n.vri.windowFocusChanged(true);
        A3.log("FOCUS " + (n == null ? "none" : n.name()));
    }

    static View focusedView() { return focused == null || focused.vri.getView() == null ? null : focused.vri.getView().findFocus(); }

    // ---------------------------------------------------------------- input
    static final int BTN_LEFT = 0x110, BTN_RIGHT = 0x111, BTN_MIDDLE = 0x112;
    static long downTime; static int buttons; static Wnd ptrTarget;
    static float lastX, lastY;

    static void pointer(int id, int type, float x, float y, int arg, long tNs) {
        Wnd w; float wx, wy;
        if (byDim.containsKey(id)) {   // modal layer: the dialog gets the touch, outside its bounds (Window.shouldCloseOnTouch)
            w = byDim.get(id);
            wx = x * w.task.scale120 / 120f - w.frame.left; wy = y * w.task.scale120 / 120f - w.frame.top;
        } else {
            w = byId.get(id);
            if (w == null) return;
            wx = x * w.task.scale120 / 120f; wy = y * w.task.scale120 / 120f;
        }
        lastX = wx; lastY = wy;
        long t = tNs / 1000000;
        if (type == 0) ptrTarget = w;
        if (type == 3 && arg == BTN_MIDDLE && pastePrimary(w, wx, wy)) return;
        if (setting("wegc_mouse_touch", 0) != 0 && touch(w, type, wx, wy, arg, t)) return;
        int bit = arg == BTN_LEFT ? MotionEvent.BUTTON_PRIMARY : arg == BTN_RIGHT ? MotionEvent.BUTTON_SECONDARY : arg == BTN_MIDDLE ? MotionEvent.BUTTON_TERTIARY : 0;
        switch (type) {
            case 0: send(w, MotionEvent.ACTION_HOVER_ENTER, wx, wy, 0, 0, 0, t, t); break;
            case 1: send(w, MotionEvent.ACTION_HOVER_EXIT, wx, wy, 0, 0, 0, t, t); break;
            case 2: send(w, buttons != 0 ? MotionEvent.ACTION_MOVE : MotionEvent.ACTION_HOVER_MOVE, wx, wy, buttons, 0, 0, buttons != 0 ? downTime : t, t); break;
            case 3:
                if (bit == 0) return;
                boolean first = buttons == 0;
                buttons |= bit;
                if (first) { downTime = t; send(w, MotionEvent.ACTION_DOWN, wx, wy, buttons, 0, 0, t, t); }
                // as Android's CursorInputMapper: ACTION_BUTTON_PRESS after the down (probe b: Chromium needs BUTTON_*)
                send(w, MotionEvent.ACTION_BUTTON_PRESS, wx, wy, buttons, bit, 0, downTime, t);
                log("down", w, wx, wy, arg);
                break;
            case 4:
                if (bit == 0 || (buttons & bit) == 0) return;
                buttons &= ~bit;
                send(w, MotionEvent.ACTION_BUTTON_RELEASE, wx, wy, buttons, bit, 0, downTime, t);
                if (buttons == 0) send(w, MotionEvent.ACTION_UP, wx, wy, 0, 0, 0, downTime, t);
                log("up", w, wx, wy, arg);
                if (bit == MotionEvent.BUTTON_PRIMARY) main.post(WindowLayer::offerPrimary);
                break;
            case 5: send(w, MotionEvent.ACTION_SCROLL, wx, wy, buttons, 0, -arg / 1000f, t, t); break;
        }
    }

    /** «Mouse as touch»: the left button is a finger on the touchscreen and nothing hovers; wheel and other buttons stay the mouse's. */
    static boolean finger;
    static boolean touch(Wnd w, int type, float x, float y, int arg, long t) {
        if (finger) {
            if (type != 2 && !(type == 4 && arg == BTN_LEFT)) return true;
            send(w, type == 2 ? MotionEvent.ACTION_MOVE : MotionEvent.ACTION_UP, x, y, 0, 0, 0, downTime, t);
            if (type == 4) { finger = false; log("up", w, x, y, arg); main.post(WindowLayer::offerPrimary); }
            return true;
        }
        if (buttons != 0) return false;
        if (type == 3 && arg == BTN_LEFT) {
            finger = true; downTime = t;
            send(w, MotionEvent.ACTION_DOWN, x, y, 0, 0, 0, t, t);
            log("down", w, x, y, arg);
            return true;
        }
        return type <= 2;   // no hover
    }

    static void log(String what, Wnd w, float x, float y, int arg) {
        A3.log(String.format("INPUT pointer %s btn 0x%x at %.0f,%.0f in %s", what, arg, x, y, w.name()));
    }

    static void send(Wnd w, int action, float x, float y, int btns, int actionButton, float vscroll, long down, long t) {
        if (w.vri == null) return;
        MotionEvent.PointerProperties[] pp = {new MotionEvent.PointerProperties()};
        pp[0].id = 0; pp[0].toolType = finger ? MotionEvent.TOOL_TYPE_FINGER : MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords[] pc = {new MotionEvent.PointerCoords()};
        pc[0].x = x; pc[0].y = y;
        pc[0].pressure = finger || btns != 0 || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_BUTTON_RELEASE ? 1f : 0f;
        pc[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll);
        MotionEvent ev = MotionEvent.obtain(down, t, action, 1, pp, pc, 0, btns, 1f, 1f, finger ? A3.TOUCH_ID : A3.MOUSE_ID, 0, finger ? InputDevice.SOURCE_TOUCHSCREEN : InputDevice.SOURCE_MOUSE, 0);
        if (actionButton != 0) ev.setActionButton(actionButton);
        w.vri.dispatchInputEvent(ev);
    }

    /** popup_done (click outside, grab broken): what InputDispatcher gives a popup for a touch outside it. */
    static void popupDone(int id) {
        Wnd w = byId.get(id);
        if (w == null) return;
        long t = SystemClock.uptimeMillis();
        A3.log("WIN " + w.name() + " popup_done");
        if ((w.attrs.flags & LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH) != 0) send(w, MotionEvent.ACTION_OUTSIDE, 0, 0, 0, 0, 0, t, t);
        else if ((w.attrs.flags & LayoutParams.FLAG_NOT_TOUCH_MODAL) == 0) {   // touch-modal: the touch arrives outside the bounds
            send(w, MotionEvent.ACTION_DOWN, -1, -1, MotionEvent.BUTTON_PRIMARY, 0, 0, t, t);
            send(w, MotionEvent.ACTION_UP, -1, -1, 0, 0, 0, t, t);
        }
    }

    static int meta;
    static void key(int keyCode, int scanCode, boolean down, long tNs, int deviceId) {
        long t = tNs / 1000000;
        int m = 0;
        switch (keyCode) {
            case KeyEvent.KEYCODE_SHIFT_LEFT: m = KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON; break;
            case KeyEvent.KEYCODE_SHIFT_RIGHT: m = KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_RIGHT_ON; break;
            case KeyEvent.KEYCODE_CTRL_LEFT: m = KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON; break;
            case KeyEvent.KEYCODE_CTRL_RIGHT: m = KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_RIGHT_ON; break;
            case KeyEvent.KEYCODE_ALT_LEFT: m = KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON; break;
            case KeyEvent.KEYCODE_ALT_RIGHT: m = KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON; break;
        }
        if (m != 0) meta = down ? meta | m : meta & ~m;
        if (keyCode == KeyEvent.KEYCODE_CAPS_LOCK && down) meta ^= KeyEvent.META_CAPS_LOCK_ON; // toggled like InputReader
        Wnd w = focused;
        A3.log("INPUT key " + KeyEvent.keyCodeToString(keyCode) + (down ? " down" : " up") + " -> " + (w == null ? "no focused window" : w.name()));
        if (w == null) return;
        w.vri.dispatchInputEvent(new KeyEvent(t, t, down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, keyCode, 0, meta,
                deviceId, scanCode, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD));
        if (!down) main.post(WindowLayer::offerPrimary);
    }

    // ---------------------------------------------------------------- primary selection (desktop: select = copy, middle click = paste)
    static String offered;

    /** After a click or key: selected text of the focused TextView becomes the primary selection (as desktop text fields). */
    static void offerPrimary() {
        View v = focusedView();
        if (!(v instanceof android.widget.TextView)) return;
        android.widget.TextView tv = (android.widget.TextView) v;
        int a = Math.min(tv.getSelectionStart(), tv.getSelectionEnd()), b = Math.max(tv.getSelectionStart(), tv.getSelectionEnd());
        if (a < 0 || a == b) return;
        String s = tv.getText().subSequence(a, b).toString();
        if (s.equals(offered)) return;
        offered = s;
        int serial = Win.nSetPrimary(s);
        A3.log("PRIMARY offer \"" + s + "\" serial " + serial);
    }

    static void primaryChanged(boolean hasText, boolean own) {
        if (!own) offered = null;
        A3.log("PRIMARY selection changed: text=" + hasText + " own=" + own);
    }

    /** Middle click on an editable text: insert the primary selection at the click position (not an Android gesture). */
    static boolean pastePrimary(Wnd w, float x, float y) {
        View root = w.vri.getView();
        View v = root == null ? null : hit(root, x, y);
        if (!(v instanceof android.widget.EditText) || !v.isEnabled()) return false;
        String s = Win.nGetPrimary();
        if (s == null) return false;
        android.widget.EditText et = (android.widget.EditText) v;
        int[] loc = new int[2]; et.getLocationInWindow(loc);
        int off = et.getOffsetForPosition(x - loc[0], y - loc[1]);
        if (off < 0) off = et.length();
        et.requestFocus();
        et.getText().replace(off, off, s);
        et.setSelection(off + s.length());
        A3.log("PRIMARY paste \"" + s + "\" at " + off + " into " + et.getClass().getSimpleName());
        return true;
    }

    static View hit(View v, float x, float y) {
        if (v.getVisibility() != View.VISIBLE) return null;
        int[] l = new int[2]; v.getLocationInWindow(l);
        if (x < l[0] || y < l[1] || x >= l[0] + v.getWidth() || y >= l[1] + v.getHeight()) return null;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = g.getChildCount() - 1; i >= 0; i--) { View h = hit(g.getChildAt(i), x, y); if (h != null) return h; }
        }
        return v;
    }

    // ---------------------------------------------------------------- test hook: views with text, in surface coordinates
    static String dump() {
        StringBuilder sb = new StringBuilder();
        for (Wnd w : byId.values()) {
            if (!w.created || w.vri.getView() == null) continue;
            sb.append(String.format("win %d %s task %d frame %s logical %dx%d scale120 %d deco %d frames %d title %s%n", w.id,
                    w.role == TOPLEVEL ? "toplevel" : w.role == POPUP ? "popup" : "layer", w.task.id, w.frame.toShortString(),
                    w.task.logical(w.frame.width()), w.task.logical(w.frame.height()), w.task.scale120, w.task.decoMode, w.frames, title(w)));
            android.content.res.Configuration vc = w.vri.getView().getResources().getConfiguration();
            android.util.DisplayMetrics rdm = w.vri.getView().getResources().getDisplayMetrics();
            sb.append(String.format("config %d %s density %.2f scaledDensity %.2f%n", w.id, vc, rdm.density, rdm.scaledDensity));
            views(sb, w, w.vri.getView());
        }
        return sb.toString();
    }

    static void views(StringBuilder sb, Wnd w, View v) {
        if (v.getVisibility() != View.VISIBLE || !v.isShown()) return;
        int[] b = new int[2]; v.getLocationInWindow(b);   // every view's box (layout debugging), window pixels
        // a view whose resources have another density than the window's (layout debugging): that density and its context chain
        android.util.DisplayMetrics dm = v.getResources().getDisplayMetrics(), rm = w.vri.getView().getResources().getDisplayMetrics();
        String res = "";
        if (v.getLayoutParams() != null && v.getLayoutParams().height > 0) res += " lp.h " + v.getLayoutParams().height;
        if (dm.densityDpi != rm.densityDpi) {
            res = " res " + dm.densityDpi + "dpi";
            for (android.content.Context c = v.getContext(); c != null; c = c instanceof android.content.ContextWrapper ? ((android.content.ContextWrapper) c).getBaseContext() : null)
                res += " < " + c.getClass().getName() + "(" + c.getResources().getDisplayMetrics().densityDpi + ")";
        }
        sb.append(String.format("box %d %d %d %d %d %s%s%n", w.id, b[0], b[1], v.getWidth(), v.getHeight(), v.getClass().getSimpleName(), res));
        CharSequence t = v instanceof android.widget.TextView ? ((android.widget.TextView) v).getText() : v.getContentDescription();
        if ((t == null || t.length() == 0) && v instanceof android.widget.TextView) t = ((android.widget.TextView) v).getHint();
        if (t != null && t.length() > 0) {
            int[] l = new int[2]; v.getLocationInWindow(l);
            // surface-local logical coordinates of the view centre (a layer's surface sits at its frame in the toplevel)
            float cx = w.task.logical(l[0] + v.getWidth() / 2), cy = w.task.logical(l[1] + v.getHeight() / 2);
            sb.append(String.format("view %d %.0f %.0f %s %s%n", w.id, cx, cy, v.getClass().getSimpleName(), t.toString().replace('\n', ' ')));
        }
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) views(sb, w, ((ViewGroup) v).getChildAt(i));
    }
}
