package ahl;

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
 * configuration answered here, and draws with hwui into the Surface of its BLASTBufferQueue. Its SurfaceControl is a layer of
 * the composer in this process (vendor/ahl/composer), which shows it, and the layers below it (SurfaceViews, the app's own
 * SurfaceControls), on the wl_surface this class gives the window (Gpu.nBind).
 *
 * Android window -> Wayland role (AOSP semantics, as ATL a30af9e20: activity dialogs stay in the app window):
 *   TYPE_BASE_APPLICATION (activity) and windows without an app token (system types)  -> xdg_toplevel (one task each)
 *   other application windows with an activity token (Dialog, TYPE_APPLICATION)          -> wl_subsurface in the task
 *     (also when added before the activity's own window, e.g. a Dialog shown in onCreate),
 *       with a dim/modal layer below when the window is touch-modal (FLAG_DIM_BEHIND: dimAmount black)
 *   activity over an activity of this process in its Android task (one window per task)               -> the same, in that one's
 *       toplevel (Task.host): an opaque one covers it, a translucent or floating one shows it through
 *   sub-windows (TYPE_APPLICATION_PANEL/SUB_PANEL/ATTACHED_DIALOG: PopupWindow, menus) -> xdg_popup on the parent
 * Frames: android.view.WindowLayout (the code WMS uses), task bounds = toplevel size in device pixels.
 * Scale: device pixels = logical (Wayland) pixels * fractional scale; density = 160 * scale (1 dp = 1 logical px).
 */
final class WindowLayer {
    static final int DEFAULT_W = Integer.getInteger("ahl.task.w", 480), DEFAULT_H = Integer.getInteger("ahl.task.h", 640);
    static final int TOPLEVEL = 1, POPUP = 2, LAYER = 3, VIRTUAL = 4;
    static final WindowLayout LAYOUT = new WindowLayout();
    static int nextId = 1;
    static android.os.Handler main;
    static int outW, outH, outScale120 = 120, outRotation; static float outHz = 60;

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

    private static Method stringCoreSetting;
    /** A string setting of the broker for this app (Am.coreSettings), null: none. */
    static String stringSetting(String key) {
        android.app.ActivityThread at = android.app.ActivityThread.currentActivityThread();
        if (at == null) return null;
        try {
            if (stringCoreSetting == null) { stringCoreSetting = android.app.ActivityThread.class.getDeclaredMethod("getStringCoreSetting", String.class, String.class); stringCoreSetting.setAccessible(true); }
            return (String) stringCoreSetting.invoke(at, key, null);
        } catch (ReflectiveOperationException e) { return null; }
    }

    /** One toplevel = one task: its windows share its coordinate space (0,0 = top left of the toplevel). */
    static final class Task {
        final int id; IBinder token; Wnd root;
        Task host;                // an activity over another in its Android task: the task whose toplevel its windows are layers of; null: its own
        Task top() { return host != null ? host : this; }
        boolean through;          // in the host's toplevel: translucent or floating (theme or setTranslucent), the one below shows
        int topId() { Task t = top(); return t.root != null ? t.root.id : t.keptId; }   // the toplevel, 0: none yet
        int lw = setting("ahl_task_w", DEFAULT_W), lh = setting("ahl_task_h", DEFAULT_H), scale120 = 120, decoMode, states;
        boolean configured;
        boolean held;             // a relaunch waits for the end of the desktop's resizing
        boolean stopped;          // minimized: its activities were paused and stopped (W1), until the desktop shows it again
        boolean minimizeAsked;    // this process asked the desktop to minimize it (moveTaskToBack, own caption)
        boolean ownCaption;       // the desktop draws no frame (xdg-decoration client_side or none): our app header (W2)
        Caption caption;
        boolean ownNav;           // A3 "+ navigation bar": SystemUI's navigation bar at the bottom of the toplevel
        boolean fullscreenAsked;  // Activity.requestFullscreenMode put it to fullscreen (until it asks to return)
        boolean phone;            // W4: the desktop fills the screen with it and offers no minimize (phoc/Phosh): a phone's fullscreen task
        NavBar nav;
        Configuration reportedGlobal = global();   // the process configuration when reported was (the global part of what it has)
        Configuration reported;   // task override the activity has (ActivityRecord.mLastReportedConfiguration); at first
                                  // the one the broker launched it with: a new task's (ahl.Am.taskConfig)
        int keptId;               // relaunch without a preserved window: the toplevel waits for the activity's next window
        final ArrayList<Wnd> stack = new ArrayList<>();
        Task(int id, IBinder token) {
            this.id = id; this.token = token;
            Configuration o = launched(token);
            if (o != null && o.densityDpi > 0 && !o.windowConfiguration.getBounds().isEmpty()) {
                scale120 = Math.round(o.densityDpi * 120 / 160f);
                lw = logical(o.windowConfiguration.getBounds().width()); lh = logical(o.windowConfiguration.getBounds().height());
            }
            reported = taskConfig(this);
        }
        Rect bounds() { return new Rect(0, 0, pw(), ph()); }
        int pw() { return Math.round(lw * scale120 / 120f); }
        int ph() { return Math.round(lh * scale120 / 120f); }
        VirtualDisplays.VDisplay display;   // its windows are on a virtual display: nothing of Wayland
        int density() { return display != null ? display.dpi : Math.round(160 * scale120 / 120f); }
        int logical(int px) { return Math.round(px * 120f / scale120); }
        /** scale120 of the app's buffers: its windows are drawn at 1/compat() of their size (WindowState.mGlobalScale) */
        int client120() { return Math.round(scale120 / compat()); }
    }

    /** WindowState.mGlobalScale of this process's windows: the override scale ATMS gave it in its CompatibilityInfo
     *  (CompatModePackages, a compat scale provider such as the game service; 1 without one). The app draws its windows
     *  at 1/scale of their frames, gets frames, insets and input in its own coordinates, its surfaces are shown scaled up. */
    static float compat() { return 1f / android.content.res.CompatibilityInfo.getOverrideInvertedScale(); }

    /** The override configuration the broker launched the activity with (ActivityThread.createBaseContextForActivity), or null. */
    static Configuration launched(IBinder token) {
        if (token == null) return null;
        android.app.ResourcesManager m = android.app.ResourcesManager.getInstance();
        try {
            Field f = android.app.ResourcesManager.class.getDeclaredField("mActivityResourceReferences"); f.setAccessible(true);
            synchronized (m) {
                Object r = ((Map<?, ?>) f.get(m)).get(token);
                if (r == null) return null;
                Field o = r.getClass().getDeclaredField("overrideConfig"); o.setAccessible(true);
                return new Configuration((Configuration) o.get(r));
            }
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    /** One Android window (one ViewRootImpl). */
    static final class Wnd {
        final int id; final IWindow client; final ViewRootImpl vri;
        final LayoutParams attrs = new LayoutParams();
        Task task; Wnd parent; int role, dimId;
        final Rect frame = new Rect();
        int reqW = -1, reqH = -1;
        boolean visible, created, drawHooked, focused;
        boolean imeRequested;   // the input method requested visible (InsetsController)
        SurfaceControl sc; boolean bound;   // its layer, and on its wl_surface
        Input input;
        Embedded.Target focusTo;   // the embedded window its focus goes to (grantEmbeddedWindowFocus)
        WindowId windowId;         // its IWindowId (Session.getWindowId), made when first asked for
        int frames, uiDraws; long firstFrameNs;   // uiDraws: ViewRootImpl draws (OnDraw)
        String title = "";
        byte[] icon;   // the pixels of its toplevel's icon last given to the desktop
        Wnd(int id, IWindow c, ViewRootImpl v) { this.id = id; client = c; vri = v; }
        String name() { return id + "(" + (role == TOPLEVEL ? "toplevel" : role == POPUP ? "popup" : role == VIRTUAL ? "virtual" : "layer") + " type=" + attrs.type + " " + attrs.getTitle() + ")"; }
    }

    static final Map<IBinder, Wnd> byClient = new HashMap<>();
    static final Map<Integer, Wnd> byId = new HashMap<>(), byDim = new HashMap<>();
    static final Map<IBinder, Task> taskByToken = new HashMap<>();
    static final Map<Integer, Task> taskById = new java.util.LinkedHashMap<>();   // in the order they came

    /** The translucent activities in the task's toplevel, from the bottom. */
    static ArrayList<Task> guests(Task t) {
        ArrayList<Task> l = new ArrayList<>();
        for (Task g : taskById.values()) if (g.host == t) l.add(g);
        return l;
    }
    /** The windows in the task's toplevel, from the bottom. */
    static ArrayList<Wnd> stack(Task t) {
        ArrayList<Wnd> l = new ArrayList<>(t.top().stack);
        for (Task g : guests(t.top())) l.addAll(g.stack);
        return l;
    }
    static int focusSurface = -1;
    static Wnd focused;

    // ---------------------------------------------------------------- start
    static void open() { connect(); attachLooper(); }

    /** Wayland connection, output size/scale (the display), keymap. Any thread, before the main Looper exists. */
    static void connect() {
        int ep = Win.nOpen();
        if (ep < 0) throw new IllegalStateException("no wayland display");
        A3.epPfd = android.os.ParcelFileDescriptor.adoptFd(ep); // keep reachable: its finalizer would close the epoll fd
        output();
        A3.log("WAYLAND compositor " + (Win.nKwin() ? "KWin" : "not KWin") + " (minimized = suspended " + (Win.nKwin() ? "always)" : "only after our own request)"));
        A3.log("WAYLAND output " + outW + "x" + outH + " scale " + outScale120 + "/120 rotation " + outRotation + " refresh " + Win.nOutput()[2] + " mHz");
    }

    /** The output as the display: its mode turned by its transform. Both are how far the content is turned, wl_output's
     *  transform counter-clockwise, Surface.ROTATION_* clockwise (Display.getRotation): 90 = ROTATION_270, 270 = ROTATION_90. */
    static void output() {
        int[] o = Win.nOutput();
        boolean turned = (o[4] & 1) != 0;
        int w = o[0] > 0 ? o[0] : 1280, h = o[1] > 0 ? o[1] : 800;
        outW = turned ? h : w; outH = turned ? w : h; outScale120 = o[5] > 0 ? o[5] : 120; outHz = o[2] / 1000f;
        outRotation = (4 - (o[4] & 3)) & 3;
    }

    /** The frame rate override of this uid (the broker's, from the game service), 0: none. Applies when it divides the
     *  display's rate (RefreshRateSelector::getFrameRateDivisor, DisplayManagerService.getDisplayInfoForFrameRateOverride):
     *  the vsyncs of the process are every nth, Display.getRefreshRate is the override. */
    static float rateOverride;
    static int divisor = 1;
    static void frameRateOverride(float hz) {
        rateOverride = hz;
        applyDivisor();
    }
    private static void applyDivisor() {
        int n = 1;
        if (rateOverride > 0) {
            float p = outHz / rateOverride;
            if (Math.abs(p - Math.round(p)) <= 0.0009f && Math.round(p) > 1) n = Math.round(p);
        }
        if (n == divisor) return;
        divisor = n;
        A3.log("WIN frame rate override " + rateOverride + " Hz on " + outHz + " Hz: every " + n + ". vsync");
        Win.nFrameRateDivisor(n);
        for (android.hardware.display.IDisplayManagerCallback c : displayCallbacks)   // DisplayManagerService.sendDisplayEventFrameRateOverrideLocked
            try { c.onDisplayEvent(0, android.hardware.display.DisplayManagerGlobal.EVENT_DISPLAY_REFRESH_RATE_CHANGED); }
            catch (android.os.RemoteException e) { displayCallbacks.remove(c); }
    }

    static final java.util.List<android.hardware.display.IDisplayManagerCallback> displayCallbacks = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** wl_output changed (the desktop turned or resized it): DisplayManagerService.handleLogicalDisplayChangedLocked. */
    static void outputChanged() {
        int w = outW, h = outH, s = outScale120, r = outRotation; float hz = outHz;
        output();
        if (w == outW && h == outH && s == outScale120 && r == outRotation && hz == outHz) return;
        A3.log("WAYLAND output now " + outW + "x" + outH + " scale " + outScale120 + "/120 rotation " + outRotation + " refresh " + outHz);
        for (android.hardware.display.IDisplayManagerCallback c : displayCallbacks)
            try { c.onDisplayEvent(0, android.hardware.display.DisplayManagerGlobal.EVENT_DISPLAY_BASIC_CHANGED); }
            catch (android.os.RemoteException e) { displayCallbacks.remove(c); }
        if (hz != outHz) applyDivisor();
        if (r != outRotation) for (android.view.IRotationWatcher rw : A3.rotationWatchers)
            try { rw.onRotationChanged(outRotation); } catch (android.os.RemoteException e) { A3.rotationWatchers.remove(rw); }
    }

    /** Wayland events on the main Looper (main thread). App processes started by the broker: ActivityThread.main
     *  prepares that Looper, so this runs with the process's first openSession (ViewRootImpl, main thread). */
    static void attachLooper() {
        if (main != null) return;
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) throw new IllegalStateException("not on the main thread");
        main = new android.os.Handler(android.os.Looper.getMainLooper());
        if (!Win.nAttachLooper()) throw new IllegalStateException("no native looper");
        android.app.Application app = android.app.ActivityThread.currentApplication();
        if (app != null) app.registerComponentCallbacks(new android.content.ComponentCallbacks() {   // the process heard ConfigurationChangeItem
            @Override public void onConfigurationChanged(Configuration c) { main.post(WindowLayer::globalChanged); }
            @Override public void onLowMemory() {}
        });
        Win.nDispatch();   // events that arrived before
    }

    static int globalDensity() { return Math.round(160 * outScale120 / 120f); }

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
                case "grantInputChannel": return grant((SurfaceControl) a[1], (IBinder) a[2], (Integer) a[4], (Integer) a[7], (String) a[10]);
                case "grantEmbeddedWindowFocus": Embedded.grantFocus((IWindow) a[0], (android.window.InputTransferToken) a[1], (Boolean) a[2]); return null;
                case "finishDrawing": finishDrawing((IWindow) a[0]); return null;
                case "reportDropResult": Dnd.result((IWindow) a[0], (Boolean) a[1]); return null;
                case "performDrag": return Dnd.perform((IWindow) a[0], (Integer) a[1], (SurfaceControl) a[2], (Float) a[8], (Float) a[9], (android.content.ClipData) a[10]);
                case "cancelDragAndDrop": Dnd.cancel((IBinder) a[0]); return null;
                case "getWindowId": return windowId((IBinder) a[0]);
                case "updateRequestedVisibleTypes": imeRequested((IWindow) a[0], ((Integer) a[1] & android.view.WindowInsets.Type.ime()) != 0, (android.view.inputmethod.ImeTracker.Token) a[2]); return null;
            }
            if (A3.SEEN.add("session." + n)) A3.log("IPC session." + n);
            return A3.unknown("session", m);
        });
    }

    // ---------------------------------------------------------------- add / relayout / remove
    static ViewRootImpl vriOf(IWindow c) {
        try {
            Field f = c.getClass().getDeclaredField("mViewAncestor"); f.setAccessible(true);
            return (ViewRootImpl) ((java.lang.ref.WeakReference<?>) f.get(c)).get();
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    /** IWindowSession.updateRequestedVisibleTypes: a change of the input method's requested visibility goes to the broker
     *  (WM's ImeInsetsSourceProvider tells InputMethodManagerService); the other types are the desktop's. */
    static void imeRequested(IWindow c, boolean visible, android.view.inputmethod.ImeTracker.Token statsToken) {
        Wnd w = byClient.get(c.asBinder());
        if (w == null || w.imeRequested == visible) return;
        w.imeRequested = visible;
        BrokerWindows.imeRequested(c.asBinder(), visible, statsToken);
    }

    static boolean isSub(int t) { return t >= LayoutParams.FIRST_SUB_WINDOW && t <= LayoutParams.LAST_SUB_WINDOW; }
    static boolean isApp(int t) { return t >= LayoutParams.FIRST_APPLICATION_WINDOW && t <= LayoutParams.LAST_APPLICATION_WINDOW; }

    static Object add(Object[] a) {
        IWindow c = null; LayoutParams attrs = null; WindowRelayoutResult res = null; android.view.InputChannel in = null;
        for (Object o : a) {
            if (o instanceof IWindow) c = (IWindow) o;
            else if (o instanceof LayoutParams) attrs = (LayoutParams) o;
            else if (o instanceof WindowRelayoutResult) res = (WindowRelayoutResult) o;
            else if (o instanceof android.view.InputChannel) in = (android.view.InputChannel) o;
        }
        Task kept = attrs.type == LayoutParams.TYPE_BASE_APPLICATION && attrs.token != null ? taskByToken.get(attrs.token) : null;
        if (kept != null && (kept.root != null || kept.keptId == 0)) kept = null;
        Wnd w = new Wnd(kept != null ? kept.keptId : nextId++, c, vriOf(c));   // relaunched activity: same toplevel
        w.attrs.copyFrom(attrs);
        int t = attrs.type;
        VirtualDisplays.VDisplay vd = (Integer) a[3] != 0 ? VirtualDisplays.of((Integer) a[3]) : null;
        if (vd == null && (Integer) a[3] != 0) return WindowManagerGlobal.ADD_INVALID_DISPLAY;
        if (vd != null) {
            w.task = vd.task; w.role = VIRTUAL;
            if (isSub(t)) {
                w.parent = byClient.get(attrs.token);
                if (w.parent == null) return WindowManagerGlobal.ADD_BAD_SUBWINDOW_TOKEN;
                if (res != null) res.frames.attachedFrame = new Rect(w.parent.frame);
            }
        } else if (isSub(t)) {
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
            if (k == null) { k = new Task(w.id, attrs.token); taskById.put(k.id, k); taskByToken.put(attrs.token, k); }
            w.task = k; w.role = LAYER;
        } else {
            Task k = attrs.token != null ? taskByToken.get(attrs.token) : null;
            if (k == null || k.root != null) {
                k = new Task(w.id, attrs.token);
                taskById.put(k.id, k);
                if (attrs.token != null) taskByToken.put(attrs.token, k);
            }
            k.root = w; w.task = k; w.role = TOPLEVEL;
            if (k.host == null && kept == null) k.host = hostOf(k);
            if (k.host != null) { w.role = LAYER; k.through = translucentOrFloating(k); if (kept != null) kept.keptId = 0; follow(k); }
            if (k.token != null) top = k;   // a new activity task is on top
            for (Wnd l : k.stack) l.parent = w;   // layers added before the activity window
        }
        if (w == w.task.root) w.task.stack.add(0, w); else w.task.stack.add(w);
        byClient.put(c.asBinder(), w); byId.put(w.id, w);
        if (in != null) {   // the app's side of it has its InputEventReceiver; events go to ViewRootImpl directly (pointer, key)
            w.input = new Input(w.name());
            w.input.app.copyTo(in);
            w.input.app.dispose();
        }
        A3.log("WIN add " + w.name() + " flags=0x" + Integer.toHexString(attrs.flags) + " task " + w.task.id);
        BrokerWindows.report(w, false);
        if (w.role == VIRTUAL) {
            w.created = true;
        } else if (w.role == TOPLEVEL) {
            w.title = title(w);
            if (kept != null) {   // the desktop window stays; the new activity window takes over its surface
                kept.keptId = 0; w.created = true;
                Win.nSetTitle(w.id, w.title);
                A3.log("WIN " + w.id + " is the relaunched activity's window again");
            } else {
                Win.nDecorationMode(setting("ahl_bar", 0) == 1);   // A3: Back in our own header, also where the desktop would draw the frame
                Win.nToplevel(w.id, w.title, appId(w), 160, 120);   // returns after the first configure (onConfigure: size, decoration)
                icon(w);
                w.created = true;
                linkTask(w);
                // the desktop's fractional scale (and size) can arrive with the first configure: an activity started
                // with another density than its task has now is relaunched before it is shown (not changed in place)
                relaunchIfNeeded(w.task);
            }
        } else if (w == w.task.root) {
            A3.log("WIN " + w.id + " in the toplevel " + w.task.topId() + " of the activity below");
            relaunchIfNeeded(w.task);
        }
        if (w == w.task.root) for (Task k : guests(w.task.top())) showLayers(k);   // relaunched: they waited for its toplevel
        if (w == w.task.root) showLayers(w.task);
        if (res != null) fill(w, res);
        return WindowManagerGlobal.ADD_OKAY | WindowManagerGlobal.ADD_FLAG_APP_VISIBLE;
    }

    /** Layers that waited for the toplevel. */
    static void showLayers(Task t) {
        for (Wnd l : new ArrayList<>(t.stack)) if (l.role == LAYER && l.visible && !l.created) { place(l); bind(l); }
    }

    /** The task of this process whose toplevel the activity's windows are layers of: that of the activity below it in its Android
     *  task (the broker knows it, ahl.Tasks), so that a task is one window as on Android; an opaque one covers that one, a
     *  translucent or floating one (ActivityRecord: occludesParent of the manifest's theme) shows it. */
    static Task hostOf(Task t) {
        if (t.token == null || !Apps.isActivity(t.token)) return null;
        try {
            Task b = taskByToken.get(below(t.token));
            return b != null && b.topId() != 0 ? b.top() : null;
        } catch (android.os.RemoteException | RuntimeException e) { A3.log("WIN task below: " + e); return null; }   // stand-in services (no broker)
    }
    /** The activity's manifest theme is translucent or floating (ActivityRecord: it does not occlude its parent). */
    static boolean translucentOrFloating(Task t) {
        if (t.token == null || !Apps.isActivity(t.token)) return false;
        android.app.Activity a = android.app.ActivityThread.currentActivityThread().getActivity(t.token);
        if (a == null) return false;
        android.content.res.Resources.Theme th = a.getResources().newTheme();
        try { th.applyStyle(a.getPackageManager().getActivityInfo(a.getComponentName(), 0).getThemeResource(), true); }
        catch (android.content.pm.PackageManager.NameNotFoundException e) { return false; }
        android.content.res.TypedArray ta = th.obtainStyledAttributes(com.android.internal.R.styleable.Window);
        boolean through = android.content.pm.ActivityInfo.isTranslucentOrFloating(ta);
        ta.recycle();
        return through;
    }
    static IBinder below(IBinder token) throws android.os.RemoteException {
        IBinder acc = android.app.ActivityTaskManager.getService().getActivityClientController().asBinder();
        android.os.Parcel d = android.os.Parcel.obtain(acc), r = android.os.Parcel.obtain(acc);
        try {
            d.writeStrongBinder(token);
            acc.transact(TASK_BELOW, d, r, 0);
            return r.readStrongBinder();
        } finally { d.recycle(); r.recycle(); }
    }
    /** A task in another's toplevel has that one's size and scale. */
    static void follow(Task g) {
        g.lw = g.host.lw; g.lh = g.host.lh; g.states = g.host.states;
        if (g.scale120 == g.host.scale120) return;
        g.scale120 = g.host.scale120;
        for (Wnd w : g.stack) if (w.bound) Gpu.nScale(w.id, g.client120());
    }

    /** The toplevel's activity is gone, translucent ones in it are not: the lowest gets a toplevel, the others are layers in it. */
    static void rehost(Task t) {
        ArrayList<Task> gs = guests(t);
        if (gs.isEmpty()) return;
        ArrayList<Wnd> all = new ArrayList<>();
        for (Task g : gs) all.addAll(g.stack);
        for (int i = all.size() - 1; i >= 0; i--) {
            Wnd w = all.get(i);
            if (w.role == POPUP) { hide(w); continue; }
            if (!w.created) continue;
            undim(w);
            unbind(w);
            Win.nDestroy(w.id);
            w.created = false;
        }
        Task n = gs.get(0);
        n.host = null; n.keptId = 0;
        for (Task g : gs) if (g != n) g.host = n;
        Wnd r = n.root;
        if (r != null) {
            A3.log("WIN " + r.id + " gets a toplevel: the activity below is gone");
            r.role = TOPLEVEL;
            r.title = title(r);
            Win.nDecorationMode(setting("ahl_bar", 0) == 1);   // A3: Back in our own header, also where the desktop would draw the frame
            Win.nToplevel(r.id, r.title, appId(r), 160, 120);
            icon(r);
            r.created = true;
            linkTask(r);
            place(r);
            bind(r);
        }
        for (Task g : gs) showLayers(g);
        resizeTask(n);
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
    /**
     * The xdg_toplevel app_id: the package. In a Flatpak FLATPAK.PACKAGE (the name of the app's menu entry, DesktopEntries),
     * the starter's own windows (and its .desktop's) and the system's the Flatpak's ID: KWin takes a sandboxed client's app_id only when it
     * starts with the Flatpak's ID, else that ID (XdgToplevelWindow::handleAppIdChanged), and all windows were one app.
     */
    static String appId(Wnd w) {
        String p = w.attrs.packageName;
        if (FLATPAK == null) return p != null ? p : "android";
        return p == null || p.equals(STARTER) || p.equals(STARTER + ".desktop") ? FLATPAK : FLATPAK + "." + p;
    }
    static final String STARTER = "io.github.jimbambuli.apkstarter";   // and its .desktop (the desktop's dialogs, DesktopOpen)
    static final String FLATPAK = flatpakId();
    static String flatpakId() {   // [Application] name= of /.flatpak-info (the apps run with a clean environment: no FLATPAK_ID)
        try {
            boolean app = false;
            for (String l : java.nio.file.Files.readAllLines(java.nio.file.Paths.get("/.flatpak-info"))) {
                if (l.startsWith("[")) app = l.equals("[Application]");
                else if (app && l.startsWith("name=")) return l.substring(5).trim();
            }
        } catch (java.io.IOException e) { }
        return null;
    }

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
            if (w.sc == null) {
                w.sc = new SurfaceControl.Builder().setName(w.name()).setBLASTLayer().setHidden(false).setCallsite("ahl").build();
                res |= WindowManagerGlobal.RELAYOUT_RES_SURFACE_CHANGED;
            }
            if (outSc != null) outSc.copyFrom(w.sc, "ahl");
            hookDraw(w);
            inputInfo(w.sc, w.input, c.asBinder(), attrs != null ? attrs : w.attrs, w.frame, title(w));
            place(w);
            bind(w);
            if (w == w.task.root && w.task.ownCaption && w.task.caption == null && w.task.host == null) showCaption(w.task);
            if (w == w.task.root && w.task.ownNav && w.task.nav == null && w.task.host == null) showNav(w.task);
            if (w == w.task.root && w.task.nav != null && attrs != null) w.task.nav.colors();   // the app's light navigation bar or not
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

    /** The window's layer on its wl_surface, once there are both. */
    static void bind(Wnd w) {
        if (w.role == VIRTUAL) { VirtualDisplays.place(w); return; }
        if (w.sc == null || !w.created || w.bound) return;
        w.bound = Gpu.bind(w.sc, w.id, w.task.client120());
    }
    static void unbind(Wnd w) {
        if (w.bound) Gpu.nUnbind(w.id);
        w.bound = false;
    }

    /** The app header of a task the desktop draws no frame for (W2), after the main thread is done with this relayout. */
    static void showCaption(Task t) {
        t.caption = new Caption(t);
        main.post(() -> { if (t.caption != null) t.caption.show(android.app.ActivityThread.currentApplication(),
                android.hardware.display.DisplayManagerGlobal.getInstance().getRealDisplay(android.view.Display.DEFAULT_DISPLAY)); });
    }

    /** A3 "+ navigation bar": SystemUI's navigation bar at the bottom of the toplevel (NavBar), as showCaption. */
    static void showNav(Task t) {
        t.nav = new NavBar(t);
        main.post(() -> { if (t.nav != null) t.nav.show(android.app.ActivityThread.currentApplication(),
                android.hardware.display.DisplayManagerGlobal.getInstance().getRealDisplay(android.view.Display.DEFAULT_DISPLAY)); });
    }

    /**
     * W4 Phosh: a desktop that fills the screen with the window from its first configure (maximized or fullscreen) and
     * offers no minimize (xdg_toplevel.wm_capabilities) treats it as a phone does its apps (P0: phoc, unlike KWin and
     * Mutter). The task is then WINDOWING_MODE_FULLSCREEN as on a phone, without our header, with SystemUI's navigation
     * bar (Back; no Home: nothing to go to). A desktop that sends no capabilities (before xdg_wm_base 5): not a phone.
     */
    static void phone(Task t, int id, int states) {
        int caps = Win.nWmCaps(id);
        t.phone = caps >= 0 && (caps & 8) == 0 && (states & 3) != 0;
        A3.log("WIN " + id + " wm_capabilities " + (caps < 0 ? "none" : Integer.toString(caps)) + (t.phone
                ? ": no minimize, filled from the start: a phone's task (W4), fullscreen with a navigation bar" : ""));
    }

    static InsetsState insets(Task t, Wnd w) {
        InsetsState s = new InsetsState();
        s.setDisplayFrame(new Rect(0, 0, t.pw(), t.ph()));
        // the header lies over the task's activity windows that fill it: the toplevel's and those of opaque activities over it
        // (layers in it); a dialog's or a floating or translucent activity's frame does not meet it (InsetsState.calculateInsets
        // intersects each source with the window frame), so they keep their place without the caption
        if (t.top().ownCaption && underBars(w)) Caption.insets(t.top(), s);
        if (t.top().ownNav && underBars(w)) NavBar.insets(t.top(), s);
        return s;
    }
    /** IWindowManager.getWindowInsets for WindowManager.getCurrentWindowMetrics: the insets of the activity's task, as WMS's
     *  InsetsPolicy.getInsetsForWindowMetrics gives an activity token the sources of its task (our header, navigation bar). */
    static void metricsInsets(IBinder token, InsetsState out) {
        Task t = token != null ? taskByToken.get(token) : null;
        if (t == null || out == null) return;
        InsetsState s = new InsetsState();
        s.setDisplayFrame(new Rect(0, 0, t.pw(), t.ph()));
        if (t.top().ownCaption) Caption.insets(t.top(), s);
        if (t.top().ownNav) NavBar.insets(t.top(), s);
        out.set(s, true);
    }
    /** An activity window that fills the task: under its header and navigation bar (WMShell: the caption is an insets source
     *  of the task, its surface over all of the task's windows). */
    static boolean underBars(Wnd w) {
        return w.role == TOPLEVEL || (w == w.task.root && w.task.host != null && !w.task.through);
    }

    /** The task's override configuration, as WMS gives a freeform task: bounds, screen size in dp, density. */
    static Configuration taskConfig(Task t) {
        Configuration c = new Configuration();
        c.unset();
        int pw = t.pw(), ph = t.ph(), d = t.density();
        Rect b = new Rect(0, 0, pw, ph);
        c.windowConfiguration.setBounds(b); c.windowConfiguration.setAppBounds(b); c.windowConfiguration.setMaxBounds(b);
        boolean full = t.top().phone || (t.top().fullscreenAsked && (t.top().states & 2) != 0);   // W4, requestFullscreenMode
        c.windowConfiguration.setWindowingMode(full ? WindowConfiguration.WINDOWING_MODE_FULLSCREEN : WindowConfiguration.WINDOWING_MODE_FREEFORM);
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

    /** The task's configuration as its activity has it: while a relaunch is held, the one before, in the new bounds (ViewRootImpl
     *  computes its frame in them). */
    static Configuration config(Task t) {
        Configuration c = taskConfig(t);
        if (!t.held) return c;
        Configuration h = new Configuration(t.reported);
        h.windowConfiguration.setTo(c.windowConfiguration);
        return h;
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
        if (top != null) c.updateFrom(config(top));
        return c;
    }

    /** Frames by WindowLayout (the code WMS uses), configuration and insets of the window's task. */
    static void fill(Wnd w, WindowRelayoutResult r) {
        Task t = w.task;
        Rect bounds = new Rect(0, 0, t.pw(), t.ph());
        InsetsState st = insets(t, w);
        ClientWindowFrames f = r.frames;
        f.attachedFrame = isSub(w.attrs.type) ? new Rect(w.parent.frame) : null;
        Rect safe = new Rect(); st.getDisplayCutoutSafe(safe);
        LAYOUT.computeFrames(w.attrs, st, safe, bounds, t.top().phone ? WindowConfiguration.WINDOWING_MODE_FULLSCREEN : WindowConfiguration.WINDOWING_MODE_FREEFORM,
                w.reqW, w.reqH, WindowInsets.Type.defaultVisible(), compat(), f);
        // the toplevel is the task: an activity window (WindowLayout does not fit a TYPE_BASE_APPLICATION window of a
        // multi-window task to the display frame) cannot be larger than it, as a freeform task's surface crops it; a
        // floating (dialog-themed) activity whose wrap_content measure exceeded the task is laid out within the task
        if (w == t.root && !bounds.contains(f.frame)) {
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
        r.mergedConfiguration.setConfiguration(procConfig(), config(t));
        r.insetsState.set(st, true);
        float g = compat();
        if (g != 1f) {   // WindowState.fillClientWindowFramesAndConfiguration, getCompatInsetsState: in the app's coordinates
            f.frame.scale(1f / g); f.displayFrame.scale(1f / g);
            if (f.attachedFrame != null) f.attachedFrame.scale(1f / g);
            r.insetsState.scale(1f / g);
        }
        r.syncSeqId = 0;
    }

    /** Creates or moves the Wayland surface of a window that became visible (toplevels exist from add on). */
    static void place(Wnd w) {
        Task t = w.task;
        if (w.role == VIRTUAL) return;
        Rect in = w.attrs.surfaceInsets;   // the surface lies around the frame by these (WindowState.updateSurfacePosition): a shadow
        if (w.role == LAYER) {
            Wnd root = t.top().root;
            int top = t.topId();
            if (top == 0) { A3.log("WIN " + w.name() + " visible before its activity window: placed when that is added"); return; }
            boolean modal = (w.attrs.flags & (LayoutParams.FLAG_NOT_TOUCH_MODAL | LayoutParams.FLAG_NOT_TOUCHABLE)) == 0;
            if (modal) {
                if (w.dimId == 0) { w.dimId = nextId++; byDim.put(w.dimId, w); }
                dim(t);
            }
            Rect rf = root != null ? root.frame : t.bounds();
            float g = compat();   // the surface insets are the app's pixels (WindowState.transformFrameToSurfacePosition)
            int x = t.logical(w.frame.left - Math.round(in.left * g) - rf.left), y = t.logical(w.frame.top - Math.round(in.top * g) - rf.top);
            if (!w.created) {
                Win.nSub(w.id, top, x, y); w.created = true;
                ArrayList<Wnd> all = stack(t);   // new ones are on top; not over windows that are over it (an activity's dialog shown before its own window)
                for (int i = all.indexOf(w) + 1; i < all.size(); i++) {
                    Wnd n = all.get(i);
                    if (n.role != LAYER || !n.created) continue;
                    Win.nSubBelow(w.id, n.dimId != 0 ? n.dimId : n.id, top);
                    if (w.dimId != 0) Win.nSubBelow(w.dimId, w.id, top);
                    break;
                }
                if (underBars(w)) {   // an opaque activity over the toplevel's: the header and navigation bar stay over it
                    Task h = t.top();
                    if (h.caption != null && h.caption.created) Win.nSubAbove(h.caption.id, w.id, top);
                    if (h.nav != null && h.nav.created) Win.nSubAbove(h.nav.id, w.id, top);
                }
                if ((w.attrs.flags & LayoutParams.FLAG_NOT_TOUCHABLE) != 0) Win.nNoInput(w.id);   // touches pass through (toast)
                A3.log("WIN " + w.name() + " as wl_subsurface at " + x + "," + y + (in.left > 0 ? " insets " + in.left : "") + (modal ? ", modal layer " + w.dimId : ""));
            }
            else Win.nSubPos(w.id, top, x, y);
        } else if (w.role == POPUP) {
            Wnd p = w.parent;
            if (p.role == LAYER) p = p.task.top().root;     // xdg_popup parents are xdg_surfaces: a dialog's popup hangs on its toplevel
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
        if (w.created && (w.attrs.flags & LayoutParams.FLAG_NOT_TOUCHABLE) == 0) Win.nInsets(w.id, in.left, in.top, in.right, in.bottom, t.client120());
    }

    /** The modal layers in the toplevel, the dim below the topmost window that asks for it (Dimmer: one for all of them). */
    static void dim(Task t) {
        Wnd d = null, root = t.top().root;
        for (Wnd w : stack(t)) if (w.dimId != 0 && (w.attrs.flags & LayoutParams.FLAG_DIM_BEHIND) != 0) d = w;
        Rect rf = root != null ? root.frame : t.bounds();
        for (Wnd w : stack(t))
            if (w.dimId != 0) Win.nSolid(w.dimId, t.topId(), w == d ? Math.round(w.attrs.dimAmount * 255) << 24 : 0, 0, 0, t.logical(rf.width()), t.logical(rf.height()));
    }
    static void undim(Wnd w) {
        if (w.dimId == 0) return;
        Win.nDestroy(w.dimId); byDim.remove(w.dimId); w.dimId = 0;
        dim(w.task);
    }

    static void hide(Wnd w) {
        if (w.role == VIRTUAL) { if (w.sc != null) { VirtualDisplays.hide(w.sc); w.sc.release(); w.sc = null; } return; }
        if (w.role == TOPLEVEL || !w.created) return;
        undim(w);
        unbind(w);
        Win.nDestroy(w.id);
        if (w.sc != null) { w.sc.release(); w.sc = null; }   // shown again: a new one, as from WMS
        w.created = false;
        refocus();
    }

    /** The window's side of an input channel; the other is the app's. */
    static final class Input {
        final android.view.InputChannel server, app; final android.view.InputEventSender sender;
        Input(String name) {
            android.view.InputChannel[] pair = android.view.InputChannel.openInputChannelPair(name);
            server = pair[0]; app = pair[1];
            sender = new android.view.InputEventSender(server, android.os.Looper.getMainLooper()) {   // reads what the app reports
                @Override public void onInputEventFinished(int seq, boolean handled) { escapeFinished(seq, handled); }
            };
        }
        void dispose() { sender.dispose(); server.dispose(); }
    }
    /** IWindowSession.grantInputChannel: embedded views (SurfaceControlViewHost's WindowlessWindowManager); their input comes
     *  from the process of the host window (ahl.Embedded). */
    static final Map<IBinder, Input> granted = new HashMap<>();
    /** What WMS tells InputFlinger of a window (here: WindowInfosListener, vendor/ahl/composer). */
    static void inputInfo(SurfaceControl sc, Input in, IBinder client, LayoutParams attrs, Rect frame, String name) {
        android.view.InputWindowHandle h = new android.view.InputWindowHandle(null, 0);
        h.token = in != null ? in.server.getToken() : null;
        if (client != null) h.setWindowToken(client);
        h.name = name;
        h.layoutParamsFlags = attrs.flags; h.layoutParamsType = attrs.type;
        h.packageName = attrs.packageName; h.ownerPid = android.os.Process.myPid(); h.ownerUid = android.os.Process.myUid();
        h.surfaceInset = attrs.surfaceInsets.left;
        h.frame.set(frame); h.touchableRegion.set(0, 0, frame.width(), frame.height()); h.scaleFactor = 1f / compat();   // InputMonitor
        new SurfaceControl.Transaction().setInputWindowInfo(sc, h).apply();
    }
    static android.view.InputChannel grant(SurfaceControl sc, IBinder client, int flags, int type, String name) {
        Input i = new Input(name);
        LayoutParams lp = new LayoutParams(); lp.flags = flags; lp.type = type;
        inputInfo(sc, i, client, lp, new Rect(), name);
        Input old = granted.put(client, i);
        if (old != null) old.dispose();
        Embedded.granted(IWindow.Stub.asInterface(client), flags);
        return i.app;
    }

    static void remove(IBinder client) {
        Input g = granted.remove(client);
        if (g != null) { g.dispose(); Embedded.removed(client); }
        Wnd w = byClient.remove(client);
        if (w == null) return;
        A3.log("WIN remove " + w.name() + " frames=" + w.frames);
        BrokerWindows.report(w, true);
        byId.remove(w.id);
        if (w.role == VIRTUAL) {
            hide(w);
            if (w.input != null) w.input.dispose();
            w.task.stack.remove(w);
            return;
        }
        undim(w);
        // an activity relaunched without its window (relaunch): the desktop window (task) stays for its next window
        boolean root = w == w.task.root, keep = root && w.task.keptId == w.id;
        unbind(w);
        if (w.sc != null) { w.sc.release(); w.sc = null; }
        if (w.input != null) w.input.dispose();
        w.task.stack.remove(w);
        if (root) w.task.root = null;
        if (root && !keep && w.task.caption != null) { w.task.caption.remove(); w.task.caption = null; }
        if (root && !keep && w.task.nav != null) { w.task.nav.remove(); w.task.nav = null; }
        if (root && !keep) {
            taskById.remove(w.task.id);
            if (w.task.token != null) taskByToken.remove(w.task.token);
            if (top == w.task) top = w.task.host;
            rehost(w.task);
            if (w.task.host != null) topIcon(w.task.host);   // a guest went: the icon of the one below it again
        }
        if (w.created && !(keep && w.role == TOPLEVEL)) Win.nDestroy(w.id);
        if (focused == w) focused = null;
        if (captured == w) captured = null;
        refocus();
    }

    static Object attachInfo(ViewRootImpl v) throws ReflectiveOperationException {
        Field f = ViewRootImpl.class.getDeclaredField("mAttachInfo"); f.setAccessible(true);
        return f.get(v);
    }

    /** Frames of the window: ViewRootImpl.draw dispatches OnDraw before ThreadedRenderer.draw, whose one-shot frame-complete
     *  callback (render thread) tells that the frame is queued. */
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
                } catch (IllegalAccessException e) { throw new RuntimeException(e); }
            });
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    static FrameListener frameListener;
    interface FrameListener { void onFrame(Wnd w, long availNs, long copyNs); }

    /** A frame of the window is queued. */
    static void collect(Wnd w) {
        if (!byClient.containsKey(w.client.asBinder()) || !w.created) return;
        long t0 = System.nanoTime();
        if (w.frames++ == 0) firstFrame(w, t0);
        if (frameListener != null) frameListener.onFrame(w, t0, 0);
    }

    static void firstFrame(Wnd w, long t0) {
        w.firstFrameNs = t0;
        A3.log("WIN " + w.name() + " first frame " + w.frame.width() + "x" + w.frame.height() + " px" + (Gpu.ON ? " (GPU)" : "") + ", shown "
                + w.task.logical(w.frame.width()) + "x" + w.task.logical(w.frame.height()));
        enterAnimationComplete(w);
    }

    /** IWindowSession.finishDrawing: a window whose surface the app draws itself (Window.takeSurface: native activities)
     *  has its first frame; hwui's frames come to collect. */
    static void finishDrawing(IWindow c) {
        Wnd w = byClient.get(c.asBinder());
        if (w == null || !w.created || w.frames > 0 || !ownSurface(w)) return;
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
            if (parent != null && Win.nSetForeignParent(w.id, parent)) {
                A3.log("WIN " + w.id + " child of the task's window of another process");
                // WMShell draws one header per task: a floating or translucent activity over its caller (e.g. a request
                // dialog) shows inside the task under the caller's header, as it would as a layer in the same process
                if (translucentOrFloating(w.task) && (w.task.ownCaption || w.task.ownNav)) {
                    w.task.ownCaption = w.task.ownNav = false;
                    A3.log("WIN " + w.id + " floating in another process's task: its header and bar are the caller's");
                }
            }
            String h = Win.nExport(w.id);
            if (h != null) taskWindowCall(acc, TASK_WINDOW_SET, token, h);
        } catch (android.os.RemoteException | RuntimeException e) { A3.log("WIN " + w.id + " task link: " + e); }   // stand-in services (no broker)
    }
    static final int TASK_WINDOW_SET = IBinder.LAST_CALL_TRANSACTION, TASK_WINDOW_PARENT = IBinder.LAST_CALL_TRANSACTION - 1,
            TASK_BELOW = IBinder.LAST_CALL_TRANSACTION - 2;   // as broker Am.Acc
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
        // (a translucent activity with nothing but a dialog has no frame of its own)
        boolean of = w == w.task.root || (w.task.host != null && w.task.root != null && w.task.root.frame.isEmpty());
        if (!of || w.task.token == null || !Apps.isActivity(w.task.token)) return;
        try { ((android.app.IApplicationThread) android.app.ActivityThread.currentActivityThread().getApplicationThread()).scheduleEnterAnimationComplete(w.task.token); }
        catch (android.os.RemoteException e) { throw new RuntimeException(e); }
    }

    // ---------------------------------------------------------------- toplevel events
    static Task taskOfSurface(int id) { Wnd w = byId.get(id); return w != null && w.role == TOPLEVEL ? w.task : null; }

    static void configure(int id, int lw, int lh, int states, int deco) {
        Task t = taskOfSurface(id);
        if (t == null) return;
        boolean first = !t.configured;
        boolean activation = ((t.states ^ states) & 8) != 0, maximized = ((t.states ^ states) & 1) != 0;
        t.configured = true; t.states = states;
        if (activation && t.caption != null) t.caption.colors();   // focused or not (AppHeaderViewHolder: hasGlobalFocus)
        if (maximized && t.caption != null) t.caption.maximizeDescription();
        if (deco != t.decoMode || first) A3.log("WIN " + id + " decoration " + (deco == 2 ? "server_side" : deco == 1 ? "client_side (own header)" : "none (no xdg-decoration)"));
        t.decoMode = deco;
        if (first) phone(t, id, states);
        if (first) t.ownCaption = !t.phone && deco != 2 && setting("ahl_bar", 0) != 2 && t.token != null && Apps.isActivity(t.token);   // A3: "from the system": no header of ours
        if (first) t.ownNav = (t.phone || setting("ahl_bar", 0) == 3) && t.token != null && Apps.isActivity(t.token);   // A3 "+ navigation bar"
        boolean resized = lw > 0 && lh > 0 && (lw != t.lw || lh != t.lh);
        // a floating activity window (dialog theme) smaller than its task makes the toplevel that size; the desktop then
        // configures the toplevel with it: that is the window's size, not a new task size (Android keeps the task)
        Wnd r = t.root;
        if (resized && !first && r != null && (r.frame.width() < t.pw() || r.frame.height() < t.ph()) && shown(r, lw, lh) && (lw < t.lw || lh < t.lh)) {
            A3.log("WIN " + id + " configure " + lw + "x" + lh + ": the floating window's own size, task stays " + t.lw + "x" + t.lh);
            return;
        }
        if (resized) { t.lw = lw; t.lh = lh; }
        if (resized && t.caption != null) t.caption.resize();
        if (resized && t.nav != null) t.nav.resize();
        A3.log("WIN " + id + " configure " + lw + "x" + lh + " states=" + states + " -> task " + t.lw + "x" + t.lh + " logical, " + t.pw() + "x" + t.ph() + " px");
        boolean ended = (states & 4) == 0 && (t.held || guests(t).stream().anyMatch(g -> g.held));
        if (ended && !resized) resizeTask(t);
        if (resized && !first) resizeTask(t);
        if (resized) BrokerWindows.size(t.token, lw, lh, !first && (states & 3) == 0);   // maximized too: a translucent one over it starts in it (Am.hostSize)
        minimized(t, (states & 16) != 0);
    }

    /**
     * Minimized (W1): the desktop says "suspended" (xdg_wm_base 6). Its activities stop as ATMS stops an invisible one
     * (ActivityRecord.makeInvisible: PauseActivityItem, then StopActivityItem); shown again, they start and resume
     * (StartActivityItem, ResumeActivityItem). Services are untouched. Only minimizing counts, not a window that is merely
     * covered. That is a property of the compositor, the same for every window, whoever draws its frame: KWin (6.3.6 and
     * 6.8.3) says suspended only for minimized windows, so under KWin it always counts; Mutter says it for covered ones
     * too and phoc for neither, so elsewhere only after this process asked to minimize (moveTaskToBack, own caption).
     * Measured in W1 Rest, package 1 and its correction (c099-runde-w1rest.md).
     */
    static void minimized(Task t, boolean suspended) {
        if (suspended == t.stopped || t.token == null) return;
        if (suspended && !Win.nKwin() && !t.minimizeAsked) return;
        t.stopped = suspended;
        if (!suspended) t.minimizeAsked = false;
        ArrayList<Task> all = guests(t);
        all.add(0, t);
        android.app.IApplicationThread app = android.app.ActivityThread.currentActivityThread().getApplicationThread();
        for (int i = suspended ? all.size() - 1 : 0; suspended ? i >= 0 : i < all.size(); i += suspended ? -1 : 1) {
            IBinder token = all.get(i).token;
            if (token == null || !Apps.isActivity(token)) continue;
            A3.log("WIN " + t.topId() + (suspended ? " minimized: stop " : " shown again: start ") + token);
            android.app.servertransaction.ClientTransaction ct = new android.app.servertransaction.ClientTransaction(app);
            if (suspended) {
                ct.addTransactionItem(new android.app.servertransaction.PauseActivityItem(token, false, false, false, false));
                ct.addTransactionItem(new android.app.servertransaction.StopActivityItem(token));
            } else {
                ct.addTransactionItem(new android.app.servertransaction.StartActivityItem(token, null));
                ct.addTransactionItem(new android.app.servertransaction.ResumeActivityItem(token, true, false));
            }
            try { app.scheduleTransaction(ct); } catch (android.os.RemoteException e) { throw new RuntimeException(e); }
        }
    }

    /** Activity.moveTaskToBack through the broker (BrokerWindows MINIMIZE): the task's toplevel is minimized. */
    static void minimize(IBinder activity) {
        Task t = taskByToken.get(activity);
        if (t == null || t.topId() == 0) return;
        Task h = t.top();
        h.minimizeAsked = true;
        A3.log("WIN " + t.topId() + " minimize (moveTaskToBack)");
        Win.nMinimize(t.topId());
    }

    /** Activity.requestFullscreenMode through the broker (BrokerWindows FULLSCREEN, ActivityClientController approved it):
     *  the task's toplevel takes the screen (xdg_toplevel.set_fullscreen) or returns to its window; while the desktop shows it
     *  so, the task is WINDOWING_MODE_FULLSCREEN as a task AOSP put to fullscreen (taskConfig). */
    static void fullscreen(IBinder activity, boolean on) {
        Task t = taskByToken.get(activity);
        if (t == null || t.topId() == 0) return;
        t.top().fullscreenAsked = on;
        A3.log("WIN " + t.topId() + (on ? " fullscreen" : " fullscreen ends") + " (requestFullscreenMode)");
        Win.nToplevelOp(t.topId(), on ? 6 : 7, 0);
    }

    /** Activity.setTranslucent through the broker (BrokerWindows TRANSLUCENT, the activity's ActivityRecord changed). Translucent:
     *  an activity in a toplevel of its own over an activity of this process in its task now shows that one, so its windows
     *  become layers in that one's toplevel, as hostOf puts it there at its start (its own toplevel goes, as rehost the other way).
     *  Opaque: one in the toplevel of the one below stays there and covers it, as Android shows its task with it on top. */
    static void translucent(IBinder activity, boolean through) {
        Task t = taskByToken.get(activity);
        if (t == null) return;
        A3.log("WIN task " + t.id + (through ? " translucent" : " opaque") + " (setTranslucent)" + (t.host != null ? " in the toplevel " + t.topId() + " of the activity below" : ""));
        if (t.host != null) t.through = through;
        if (!through || t.host != null || t.root == null || !t.root.created || t.root.role != TOPLEVEL || !guests(t).isEmpty()) return;
        Task b;
        try { b = taskByToken.get(below(t.token)); }
        catch (android.os.RemoteException | RuntimeException e) { A3.log("WIN task below: " + e); return; }
        if (b == null || b.topId() == 0) return;
        for (int i = t.stack.size() - 1; i >= 0; i--) {
            Wnd w = t.stack.get(i);
            if (w.role == POPUP) { hide(w); continue; }
            if (!w.created) continue;
            undim(w);
            unbind(w);
            Win.nDestroy(w.id);
            w.created = false;
        }
        if (t.caption != null) { t.caption.remove(); t.caption = null; }
        if (t.nav != null) { t.nav.remove(); t.nav = null; }
        t.ownCaption = t.ownNav = false;
        t.host = b.top(); t.through = true;
        t.root.role = LAYER;
        if (top == t) top = t.host;
        A3.log("WIN " + t.root.id + " now a layer in the toplevel " + t.topId() + " of the activity below");
        follow(t);
        showLayers(t);
        relaunchIfNeeded(t);
        refocus();
    }

    /** Activity.setTaskDescription through the broker (BrokerWindows ICON): the icon of the activity's toplevel again. */
    static void taskDescription(IBinder activity) {
        Task t = taskByToken.get(activity);
        if (t != null) topIcon(t.top());
        if (t != null && t.caption != null) t.caption.colors();
    }

    /** The icon of the toplevel of task h again (its activity or a guest over it named one). */
    static void topIcon(Task h) {
        if (h.root != null && h.root.created && h.root.role == TOPLEVEL) icon(h.root);
    }

    private static Field taskDescription;
    /** The TaskDescription of the task's activity (as the toplevel's icon takes it), or null. */
    static android.app.ActivityManager.TaskDescription taskDescriptionOf(Task t) {
        android.app.Activity a = t.token == null ? null : android.app.ActivityThread.currentActivityThread().getActivity(t.token);
        if (a == null) return null;
        try {
            if (taskDescription == null) { taskDescription = android.app.Activity.class.getDeclaredField("mTaskDescription"); taskDescription.setAccessible(true); }
            return (android.app.ActivityManager.TaskDescription) taskDescription.get(a);
        } catch (ReflectiveOperationException e) { return null; }
    }
    /**
     * The toplevel's icon (xdg-toplevel-icon), as Android shows a task: the icon of the activity's TaskDescription
     * (Activity.setTaskDescription), else the activity's icon (PackageManager.getActivityIcon: the activity's, else the
     * application's), drawn square at the size the desktop prefers (none named: 256 px, as the desktop entries).
     * An activity over it in its Android task (a guest in this toplevel) with such an icon gives it (the topmost one).
     * Without the protocol the desktop finds the icon by the app_id or not at all (A7).
     */
    static void icon(Wnd w) {
        int size = Win.nIconSize();
        if (size < 0 || w.attrs.token == null) return;
        if (size == 0) size = 256;
        android.app.Activity a = android.app.ActivityThread.currentActivityThread().getActivity(w.attrs.token);
        if (a == null) return;
        try {
            if (taskDescription == null) { taskDescription = android.app.Activity.class.getDeclaredField("mTaskDescription"); taskDescription.setAccessible(true); }
            android.app.ActivityManager.TaskDescription td = (android.app.ActivityManager.TaskDescription) taskDescription.get(a);
            // as Task.setTaskDescriptionFromActivityAboveRoot: the icon of the topmost activity in the task that names one
            ArrayList<Task> gs = guests(w.task);
            for (int i = gs.size() - 1; i >= 0; i--) {
                android.app.Activity g = gs.get(i).token == null ? null : android.app.ActivityThread.currentActivityThread().getActivity(gs.get(i).token);
                android.app.ActivityManager.TaskDescription gt = g == null ? null : (android.app.ActivityManager.TaskDescription) taskDescription.get(g);
                if (gt != null && (gt.getInMemoryIcon() != null || gt.getIconResource() != 0)) { a = g; td = gt; break; }
            }
            android.graphics.drawable.Drawable d = null;
            String from = "activity";
            if (td != null && td.getInMemoryIcon() != null) { d = new android.graphics.drawable.BitmapDrawable(a.getResources(), td.getInMemoryIcon()); from = "task description"; }
            else if (td != null && td.getIconResource() != 0) {
                String p = td.getIconResourcePackage();
                android.content.Context c = p == null || p.equals(a.getPackageName()) ? a : a.createPackageContext(p, 0);
                d = c.getDrawable(td.getIconResource()); from = "task description";
            }
            if (d == null) d = a.getPackageManager().getActivityIcon(a.getComponentName());
            android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, size, size);
            d.draw(new android.graphics.Canvas(b));
            java.nio.ByteBuffer px = java.nio.ByteBuffer.allocate(size * size * 4);
            b.copyPixelsToBuffer(px);
            b.recycle();
            if (java.util.Arrays.equals(px.array(), w.icon)) return;
            w.icon = px.array();
            if (Win.nSetIcon(w.id, w.icon, size)) A3.log("WIN " + w.id + " icon " + size + "x" + size + " from the " + from);
        } catch (Exception e) {
            A3.log("WIN " + w.id + " no icon: " + e);
        }
    }

    /** The toplevel's content is that large (without its shadow, which is not shown). */
    static boolean shown(Wnd r, int lw, int lh) {
        Rect in = r.attrs.surfaceInsets;
        return Gpu.nShown(r.id) == ((long) (lw + r.task.logical(in.left + in.right)) << 32 | (lh + r.task.logical(in.top + in.bottom)));
    }

    static void scale(int id, int scale120) {
        Task t = taskOfSurface(id);
        if (t == null || t.scale120 == scale120) return;
        A3.log("WIN " + id + " fractional scale " + scale120 + "/120 -> density " + Math.round(160 * scale120 / 120f));
        t.scale120 = scale120;
        for (Wnd w : t.stack) if (w.bound) Gpu.nScale(w.id, t.client120());
        if (t.root.vri != null && t.root.sc != null) resizeTask(t);
    }

    /** New task bounds/density: every window of the task gets IWindow.resized (as WMS after a task resize), unless the
     *  task's activity is relaunched for it (ATMS: ActivityRecord.ensureActivityConfiguration). The draw is to be reported, as
     *  WMS asks in the task's change transition (a native activity hears WINDOW_REDRAW_NEEDED). */
    static void resizeTask(Task t) {
        resizeOne(t);
        for (Task g : guests(t)) { follow(g); resizeOne(g); }
        dim(t);
    }
    /** The process' global configuration changed (ConfigurationChangeItem reaches Application, services and providers only,
     *  ConfigurationController.collectComponentCallbacks): every activity task is brought along as ATMS does after
     *  updateConfigurationLocked (ensureActivityConfiguration of each activity): relaunched for what it does not handle,
     *  else its windows' resized carries the new configuration (onConfigurationChanged). */
    static void globalChanged() {
        for (Task t : new ArrayList<>(taskById.values())) {
            if (t.host == null && t.root != null) resizeTask(t);
            if (t.caption != null) t.caption.colors();   // the system's night mode (no theme from the task)
        }
    }
    static void resizeOne(Task t) {
        if (relaunchIfNeeded(t)) return;
        for (Wnd w : new ArrayList<>(t.stack)) {
            WindowRelayoutResult r = new WindowRelayoutResult();
            fill(w, r);
            try { w.client.resized(r, true, true, 0, false, false); }
            catch (android.os.RemoteException e) { throw new RuntimeException(e); }
        }
    }

    /**
     * ActivityRecord.ensureActivityConfiguration for the task's activity: the configuration changes from the one last
     * reported to it to the task's now (getConfigurationChanges: size changes only when they cross a bucket of its resources, SizeConfigurationBuckets;
     * window configuration never), and if it does not handle all of them itself (android:configChanges,
     * shouldRelaunchLocked) it is relaunched as ATMS does (relaunchActivityLocked): ActivityRelaunchItem with the new
     * configuration, window preserved only for a pure resize (isResizeOnlyChange), then resumed. Otherwise the
     * windows' resized carries the new configuration to it (onConfigurationChanged for what it handles). While the desktop
     * resizes the window, a relaunch waits for the end (Task.held).
     */
    static boolean relaunchIfNeeded(Task t) {
        Configuration before = t.reported, now = taskConfig(t);
        t.held = false;
        t.reported = now;
        if (t.token == null || t.root == null) return false;
        android.app.ActivityThread at = android.app.ActivityThread.currentActivityThread();
        android.app.Activity a = at.getActivity(t.token);
        android.content.pm.ActivityInfo ai;
        try { Field f = android.app.Activity.class.getDeclaredField("mActivityInfo"); f.setAccessible(true); ai = (android.content.pm.ActivityInfo) f.get(a); }
        catch (ReflectiveOperationException | RuntimeException e) { ai = null; }
        if (a == null || ai == null) return false;
        Configuration g = global(), ob = new Configuration(t.reportedGlobal), nb = new Configuration(g), og = t.reportedGlobal;
        t.reportedGlobal = g;   // a change of the global configuration counts as well (ensureActivityConfiguration: the merged one)
        ob.updateFrom(before); nb.updateFrom(now);
        int changes = ob.diff(nb);
        Configuration[] sizes = a.getResources().getSizeConfigurations();
        if (sizes != null) changes = android.window.SizeConfigurationBuckets.filterDiff(changes, ob, nb, new android.window.SizeConfigurationBuckets(sizes));
        changes &= ~android.content.pm.ActivityInfo.CONFIG_WINDOW_CONFIGURATION;
        int unhandled = changes & ~ai.getRealConfigChanged();
        if (unhandled == 0) return false;
        // while the user drags the edge the window only gets its new frames, the task's bounds change when the drag ends
        // (the Shell's VeiledResizeTaskPositioner for freeform tasks)
        if ((t.states & 4) != 0) { t.held = true; t.reported = before; t.reportedGlobal = og; return false; }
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
        if (t == null) return;
        ArrayList<Task> all = guests(t);
        all.add(0, t);
        for (int i = all.size() - 1; i >= 0; i--) if (all.get(i).token != null && Apps.isActivity(all.get(i).token)) Apps.finish(all.get(i).token);
    }

    // ---------------------------------------------------------------- focus
    static void focus(int id, boolean has) {
        if (has) focusSurface = id; else if (focusSurface == id) focusSurface = -1;
        Task ft = has ? taskOfSurface(id) : null;
        if (ft != null) for (Task g : guests(ft)) ft = g;   // the topmost activity in it
        if (ft != null && ft.token != null) top = ft;
        refocus();
    }

    /** Focused window: the keyboard-focused popup, or the top focusable window of the keyboard-focused task. */
    static void refocus() {
        Wnd n = null, s = byId.get(focusSurface);
        if (s != null && s.role == POPUP) n = s;
        else if (s != null) {
            for (Wnd w : stack(s.task))
                if (w.visible && w.role != POPUP && (w.attrs.flags & LayoutParams.FLAG_NOT_FOCUSABLE) == 0) n = w;
        }
        BrokerInput.focus(n != null);
        if (n == focused) return;
        Wnd o = focused; focused = n;
        if (o != null && byClient.containsKey(o.client.asBinder())) Embedded.focus(o, false);
        if (n != null) Embedded.focus(n, true);
        if (o != null && o.windowId != null) o.windowId.report(false);
        if (n != null && n.windowId != null) n.windowId.report(true);
        A3.log("FOCUS " + (n == null ? "none" : n.name()));
    }

    /** Session.getWindowId: the window's IWindowId (WindowState.mWindowId). */
    static android.view.IWindowId windowId(IBinder client) {
        Wnd w = byClient.get(client);
        if (w == null) return null;
        if (w.windowId == null) w.windowId = new WindowId(w);
        return w.windowId;
    }
    /** WindowState's IWindowId: focused as this layer has it; its focus observers hear of changes (reportFocusChangedSerialized). */
    static final class WindowId extends android.view.IWindowId.Stub {
        private final Wnd w;
        private final android.os.RemoteCallbackList<android.view.IWindowFocusObserver> observers = new android.os.RemoteCallbackList<>();
        WindowId(Wnd w) { this.w = w; }
        @Override public void registerFocusObserver(android.view.IWindowFocusObserver o) { observers.register(o); }
        @Override public void unregisterFocusObserver(android.view.IWindowFocusObserver o) { observers.unregister(o); }
        @Override public boolean isFocused() { return focused == w; }
        void report(boolean has) {
            for (int i = observers.beginBroadcast() - 1; i >= 0; i--) {
                try { if (has) observers.getBroadcastItem(i).focusGained(asBinder()); else observers.getBroadcastItem(i).focusLost(asBinder()); }
                catch (android.os.RemoteException e) { /* gone */ }
            }
            observers.finishBroadcast();
        }
    }

    static View focusedView() { return focused == null || focused.vri.getView() == null ? null : focused.vri.getView().findFocus(); }

    // ---------------------------------------------------------------- input
    static final int BTN_LEFT = 0x110, BTN_RIGHT = 0x111, BTN_MIDDLE = 0x112, BTN_SIDE = 0x113, BTN_EXTRA = 0x114, BTN_FORWARD = 0x115, BTN_BACK = 0x116;
    static float hscroll;
    static long downTime; static int buttons; static Wnd ptrTarget;
    /** A drag of ours took the pointer (Dnd.perform): as InputDispatcher transfers the touch to the drag, the window's gesture
     *  ends with ACTION_CANCEL and its buttons are up (the desktop gives the release to the drag); a finger drag the same
     *  way: the window's fingers end with ACTION_CANCEL, the desktop sends their up to the drag. */
    static void cancelGesture(Wnd w) {
        ArrayList<Finger> on = fingersOf(w);
        on.removeIf(f -> f.down);
        if (!on.isEmpty()) {
            touchSend(w, MotionEvent.ACTION_CANCEL, on, android.os.SystemClock.uptimeMillis());
            fingers.removeIf(f -> f.w == w); touchDownTime.remove(w);
        }
        if (buttons == 0) return;
        buttons = 0;
        send(w, MotionEvent.ACTION_CANCEL, lastX, lastY, 0, 0, 0, downTime, android.os.SystemClock.uptimeMillis());
    }
    static float lastX, lastY;

    /** The window an input event on surface id is for, and the point (surface-local logical) in its pixels (into p). */
    static Wnd at(int id, float x, float y, float[] p) {
        Wnd w;
        if (byDim.containsKey(id)) {   // modal layer: the dialog gets the touch, outside its bounds (Window.shouldCloseOnTouch)
            w = byDim.get(id);
            Wnd root = w.task.top().root;
            Rect r = root != null ? root.frame : w.task.bounds();
            p[0] = (x * w.task.scale120 / 120f + r.left - w.frame.left) / compat(); p[1] = (y * w.task.scale120 / 120f + r.top - w.frame.top) / compat();
        } else {
            w = byId.get(id);
            if (w == null) return null;
            Rect in = w.attrs.surfaceInsets;   // not shown of a toplevel
            p[0] = x * w.task.client120() / 120f - (w.role == TOPLEVEL ? 0 : in.left); p[1] = y * w.task.client120() / 120f - (w.role == TOPLEVEL ? 0 : in.top);
        }
        return w;
    }

    /**
     * Pointer capture (W8). View.requestPointerCapture -> ViewRootImpl -> IInputManager.requestPointerCapture(input token):
     * as InputDispatcher only for the focused window. The desktop locks the pointer to its surface (pointer-constraints,
     * oneshot: it ends when the window loses focus); locked/unlocked reach the app as the capture event of its input channel
     * does (ViewRootImpl.dispatchPointerCaptureChanged). Captured, the mouse is SOURCE_MOUSE_RELATIVE as CursorInputMapper
     * makes it: motion = the deltas without acceleration in AXIS_X/Y and AXIS_RELATIVE_X/Y, buttons and wheel as before.
     */
    static Wnd captured;
    static void requestCapture(IBinder token, boolean on) {
        Wnd w = null;
        for (Wnd x : byId.values()) if (x.input != null && x.input.server.getToken() == token) w = x;
        if (w == null) return;
        if (!on) { Win.nCapture(w.id, false); if (captured == w) captureChanged(w, false); return; }
        if (w != focused) { A3.log("INPUT pointer capture: " + w.name() + " has no focus, ignored"); return; }
        A3.log("INPUT pointer capture requested by " + w.name() + (Win.nCapture(w.id, true) ? "" : ": the desktop cannot lock the pointer"));
    }
    static void captureChanged(Wnd w, boolean on) {
        captured = on ? w : null;
        A3.log("INPUT pointer capture " + (on ? "on " : "off ") + w.name());
        if (w.vri == null) return;
        try {
            Method m = ViewRootImpl.class.getDeclaredMethod("dispatchPointerCaptureChanged", boolean.class);
            m.setAccessible(true);
            m.invoke(w.vri, on);
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }
    static void captive(int type, float x, float y, int arg, long t) {
        Wnd w = captured;
        int bit = arg == BTN_LEFT ? MotionEvent.BUTTON_PRIMARY : arg == BTN_RIGHT ? MotionEvent.BUTTON_SECONDARY : arg == BTN_MIDDLE ? MotionEvent.BUTTON_TERTIARY : 0;
        switch (type) {
            case 7: sendRelative(w, MotionEvent.ACTION_MOVE, x, y, 0, 0, t); break;   // always MOVE in capture (CursorInputMapper)
            case 3:
                if (bit == 0 || (buttons & bit) != 0) return;
                boolean first = buttons == 0;
                buttons |= bit;
                if (first) { downTime = t; sendRelative(w, MotionEvent.ACTION_DOWN, 0, 0, 0, 0, t); }
                sendRelative(w, MotionEvent.ACTION_BUTTON_PRESS, 0, 0, bit, 0, t);
                break;
            case 4:
                if (bit == 0 || (buttons & bit) == 0) return;
                buttons &= ~bit;
                sendRelative(w, MotionEvent.ACTION_BUTTON_RELEASE, 0, 0, bit, 0, t);
                if (buttons == 0) sendRelative(w, MotionEvent.ACTION_UP, 0, 0, 0, 0, t);
                break;
            case 5: sendRelative(w, MotionEvent.ACTION_SCROLL, 0, 0, 0, -arg / 1000f, t); break;
        }
    }
    static void sendRelative(Wnd w, int action, float dx, float dy, int actionButton, float vscroll, long t) {
        if (w.vri == null) return;
        MotionEvent.PointerProperties[] pp = {new MotionEvent.PointerProperties()};
        pp[0].id = 0; pp[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords[] pc = {new MotionEvent.PointerCoords()};
        pc[0].x = dx; pc[0].y = dy;
        pc[0].setAxisValue(MotionEvent.AXIS_RELATIVE_X, dx); pc[0].setAxisValue(MotionEvent.AXIS_RELATIVE_Y, dy);
        pc[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll);
        pc[0].pressure = buttons != 0 ? 1f : 0f;
        MotionEvent ev = MotionEvent.obtain(buttons != 0 || action == MotionEvent.ACTION_UP ? downTime : t, t, action, 1, pp, pc, meta, buttons,
                1f, 1f, A3.MOUSE_ID, 0, InputDevice.SOURCE_MOUSE_RELATIVE, 0);
        if (actionButton != 0) ev.setActionButton(actionButton);
        w.vri.dispatchInputEvent(ev);
    }

    static void pointer(int id, int type, float x, float y, int arg, long tNs) {
        if (type == 8 || type == 9) {   // the desktop locked / unlocked the pointer (arg: the window)
            Wnd c = byId.get(arg);
            if (c != null && (type == 8 || captured == c)) captureChanged(c, type == 8);
            return;
        }
        if (captured != null) { captive(type, x, y, arg, tNs / 1000000); return; }
        if (type == 7) return;
        Caption cap = Caption.of(id);
        if (cap != null) { captionPointer(cap, type, x, y, arg, tNs / 1000000); return; }
        float[] p = new float[2];
        Wnd w = at(id, x, y, p);
        if (w == null) return;
        float wx = p[0], wy = p[1];
        lastX = wx; lastY = wy;
        long t = tNs / 1000000;
        if (type == 0) ptrTarget = w;
        if (type == 3 && arg == BTN_MIDDLE && pastePrimary(w, wx, wy)) return;
        if (setting("ahl_mouse_touch", 0) != 0 && touch(w, type, wx, wy, arg, t)) return;
        int bit = arg == BTN_LEFT ? MotionEvent.BUTTON_PRIMARY : arg == BTN_RIGHT ? MotionEvent.BUTTON_SECONDARY : arg == BTN_MIDDLE ? MotionEvent.BUTTON_TERTIARY : 0;
        // as CursorButtonAccumulator: side/back = BUTTON_BACK, extra/forward = BUTTON_FORWARD; InputReader synthesizes their keys
        // (synthesizeButtonKeys: KEYCODE_BACK/FORWARD down before the motion, up after it); they do not make the pointer "down"
        int side = arg == BTN_SIDE || arg == BTN_BACK ? MotionEvent.BUTTON_BACK : arg == BTN_EXTRA || arg == BTN_FORWARD ? MotionEvent.BUTTON_FORWARD : 0;
        if (side != 0 && (type == 3 || type == 4)) { sideButton(w, side, type == 3, wx, wy, arg, t); return; }
        switch (type) {
            case 0: send(w, MotionEvent.ACTION_HOVER_ENTER, wx, wy, 0, 0, 0, t, t); break;
            case 1: send(w, MotionEvent.ACTION_HOVER_EXIT, wx, wy, 0, 0, 0, t, t); break;
            case 2: send(w, buttons != 0 ? MotionEvent.ACTION_MOVE : MotionEvent.ACTION_HOVER_MOVE, wx, wy, buttons, 0, 0, buttons != 0 ? downTime : t, t); break;
            case 3:
                if (bit == 0) return;
                boolean first = buttons == 0;
                buttons |= bit;
                if (first) { downTime = t; outside(w, wx, wy, t); send(w, MotionEvent.ACTION_DOWN, wx, wy, buttons, 0, 0, t, t); }
                // as Android's CursorInputMapper: ACTION_BUTTON_PRESS after the down (Chromium needs BUTTON_*)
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
            case 6: hscroll = arg / 1000f; send(w, MotionEvent.ACTION_SCROLL, wx, wy, buttons, 0, 0, t, t); hscroll = 0; break;   // AXIS_HSCROLL: right is positive
        }
    }

    /** A side button of the mouse (W3): KEYCODE_BACK/FORWARD down, BUTTON_PRESS ... BUTTON_RELEASE, key up, as InputReader. */
    static void sideButton(Wnd w, int bit, boolean down, float wx, float wy, int arg, long t) {
        int key = bit == MotionEvent.BUTTON_BACK ? KeyEvent.KEYCODE_BACK : KeyEvent.KEYCODE_FORWARD;
        Wnd k = focused != null ? focused : w;
        if (down) {
            if ((buttons & bit) != 0) return;
            buttons |= bit;
            k.vri.dispatchInputEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, key, 0, meta, A3.MOUSE_ID, 0, 0, InputDevice.SOURCE_MOUSE));
            send(w, MotionEvent.ACTION_BUTTON_PRESS, wx, wy, buttons, bit, 0, t, t);
        } else {
            if ((buttons & bit) == 0) return;
            buttons &= ~bit;
            send(w, MotionEvent.ACTION_BUTTON_RELEASE, wx, wy, buttons, bit, 0, t, t);
            k.vri.dispatchInputEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, key, 0, meta, A3.MOUSE_ID, 0, 0, InputDevice.SOURCE_MOUSE));
        }
        log(down ? "down" : "up", w, wx, wy, arg);
    }

    /** Back as the system gives it (KeyGestureController KEY_GESTURE_TYPE_BACK): KEYCODE_BACK down and up to the focused window. */
    static void back(Wnd w, String why) { back(w, why, 0); }
    static void back(Wnd w, String why, int flags) {
        long t = android.os.SystemClock.uptimeMillis();
        A3.log("INPUT back (" + why + ") -> " + w.name());
        w.vri.dispatchInputEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0, 0, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                flags | KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD));
        w.vri.dispatchInputEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0, 0, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                flags | KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD));
    }

    /** The Back button of our header (A3 "with Back"): as the navigation bar's KeyButtonView sends it, a virtual hard key
     *  down and up, to the task's focused window (else its activity window). */
    static void headerBack(Task t) {
        Wnd w = focused != null && focused.task == t ? focused : t.root;
        if (w != null && w.vri != null) back(w, "header", KeyEvent.FLAG_VIRTUAL_HARD_KEY);
    }
    /** The navigation bar's Back (KeyButtonView, keyCode 4): the same virtual hard key. */
    static void navBack(Task t) {
        Wnd w = focused != null && focused.task == t ? focused : t.root;
        if (w != null && w.vri != null) back(w, "nav", KeyEvent.FLAG_VIRTUAL_HARD_KEY);
    }

    /**
     * Escape that the app does not take is Back (APK Starter's choice since 0.9.5; AOSP 16 makes an unhandled Escape close
     * the system dialogs only, KeyGestureController). As InputDispatcher's fallback keys (the old Generic.kcm `fallback BACK`):
     * the key goes through the window's input channel, and only when the app finishes the Escape down as not handled (no
     * view, no Window.Callback: Activity/Dialog.onKeyDown) does Back follow. So a dialog's own Escape (Dialog.onKeyDown:
     * cancel or close on touch outside) and an app's own use of Escape stay theirs. Other keys: as before.
     */
    static final Map<Integer, Wnd> escapes = new HashMap<>();
    static int escapeSeq;
    static void deliverKey(Wnd w, KeyEvent e) {
        if (e.getKeyCode() != KeyEvent.KEYCODE_ESCAPE || !KeyEvent.metaStateHasNoModifiers(e.getMetaState()) || w.input == null) { w.vri.dispatchInputEvent(e); return; }
        int seq = ++escapeSeq;
        if (e.getAction() == KeyEvent.ACTION_DOWN) escapes.put(seq, w);
        if (!w.input.sender.sendInputEvent(seq, e)) { escapes.remove(seq); w.vri.dispatchInputEvent(e); }
    }
    static void escapeFinished(int seq, boolean handled) {
        Wnd w = escapes.remove(seq);
        if (w != null && !handled && byClient.containsKey(w.client.asBinder())) back(w, "escape not taken");
    }

    /**
     * Fingers on a touchscreen (W7, wl_touch). As InputReader's TouchInputMapper: a Wayland frame is one sync; per window
     * first the fingers that went up (ACTION_POINTER_UP, the last ACTION_UP), then one ACTION_MOVE with all fingers if any
     * moved, then the new ones (ACTION_DOWN, further ACTION_POINTER_DOWN); wl_touch.cancel is ACTION_CANCEL. Fingers on
     * different windows are separate gestures (split touch, as InputDispatcher for windows with FLAG_SPLIT_TOUCH).
     * Android pointer ids: the lowest free per window, as the mapper's id bits.
     */
    static boolean seatTouch;   // the seat has touch: the touchscreen device is reported (A3 getInputDeviceIds)

    // ---- stylus (W15): a tablet-v2 tool's events of one frame into MotionEvents as InputReader's TouchInputMapper makes them
    // for a stylus: hover exit, then up/move/down, then hover enter and move (in range without contact); tool pen or eraser,
    // pressure, tilt and orientation from the tool's tilt (cookPointerData), stylus buttons in the button state
    static boolean seatStylus;   // a tool came in range: the stylus device is reported (A3 getInputDeviceIds)
    static int stylusSid = -1, stylusTool;   // the tool in range: 0 pen, 1 eraser; each keeps its own axes and buttons (tablet-v2)
    static final int[] stylusButtonsOf = new int[2];
    static boolean stylusIn, stylusWasIn, stylusDown, stylusWasDown, stylusEraser;
    static float stylusX, stylusY;
    static final float[] stylusPressureOf = new float[2], stylusTiltXOf = new float[2], stylusTiltYOf = new float[2];
    static long stylusDownTime;
    static void stylus(int sid, int type, float x, float y, float a, float b, long tNs) {
        switch (type) {
            case 0: stylusIn = true; stylusSid = sid; stylusEraser = a == 1; stylusTool = stylusEraser ? 1 : 0; seatStylus = true; return;
            case 1: stylusIn = false; stylusDown = false; return;
            case 2: stylusDown = true; return;
            case 3: stylusDown = false; return;
            case 4: stylusX = x; stylusY = y; return;
            case 5: stylusPressureOf[stylusTool] = a; return;
            case 6: stylusTiltXOf[stylusTool] = a; stylusTiltYOf[stylusTool] = b; return;
            case 7: { int bit = a == 1 ? MotionEvent.BUTTON_STYLUS_PRIMARY : MotionEvent.BUTTON_STYLUS_SECONDARY; stylusButtonsOf[stylusTool] = b != 0 ? stylusButtonsOf[stylusTool] | bit : stylusButtonsOf[stylusTool] & ~bit; return; }
            case 8: break;
            default: return;
        }
        long t = tNs / 1000000;
        float[] p = new float[2];
        Wnd w = stylusSid >= 0 ? at(stylusSid, stylusX, stylusY, p) : null;
        boolean hover = stylusIn && !stylusDown, wasHover = stylusWasIn && !stylusWasDown;
        if (w != null) {
            if (wasHover && !hover) stylusSend(w, MotionEvent.ACTION_HOVER_EXIT, p, t);
            if (stylusWasDown && !stylusDown) stylusSend(w, MotionEvent.ACTION_UP, p, t);
            else if (stylusWasDown) stylusSend(w, MotionEvent.ACTION_MOVE, p, t);
            else if (stylusDown) { stylusDownTime = t; outside(w, p[0], p[1], t); stylusSend(w, MotionEvent.ACTION_DOWN, p, t);
                A3.log(String.format("INPUT stylus down at %.0f,%.0f in %s", p[0], p[1], w.name())); }
            if (hover && !wasHover) stylusSend(w, MotionEvent.ACTION_HOVER_ENTER, p, t);
            if (hover) stylusSend(w, MotionEvent.ACTION_HOVER_MOVE, p, t);
        }
        stylusWasIn = stylusIn; stylusWasDown = stylusDown;
        if (!stylusIn) stylusSid = -1;
    }
    static void stylusSend(Wnd w, int action, float[] p, long t) {
        if (w.vri == null) return;
        MotionEvent.PointerProperties[] pp = {new MotionEvent.PointerProperties()};
        pp[0].id = 0; pp[0].toolType = stylusEraser ? MotionEvent.TOOL_TYPE_ERASER : MotionEvent.TOOL_TYPE_STYLUS;
        MotionEvent.PointerCoords[] pc = {new MotionEvent.PointerCoords()};
        pc[0].x = p[0]; pc[0].y = p[1];
        boolean down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP;
        pc[0].pressure = down ? stylusPressureOf[stylusTool] : 0f;
        double tx = Math.toRadians(stylusTiltXOf[stylusTool]), ty = Math.toRadians(stylusTiltYOf[stylusTool]);   // TouchInputMapper::cookPointerData
        pc[0].orientation = (float) Math.atan2(-Math.sin(tx), Math.sin(ty));
        pc[0].setAxisValue(MotionEvent.AXIS_TILT, (float) Math.acos(Math.cos(tx) * Math.cos(ty)));
        MotionEvent ev = MotionEvent.obtain(down ? stylusDownTime : t, t, action, 1, pp, pc, meta, stylusButtonsOf[stylusTool], 1f, 1f, A3.STYLUS_ID, 0,
                InputDevice.SOURCE_TOUCHSCREEN | InputDevice.SOURCE_STYLUS, 0);
        if (!Embedded.pointer(w, ev)) w.vri.dispatchInputEvent(ev);
    }
    static final class Finger { int wl, sid, id; Wnd w; float x, y; boolean down, up, moved; }
    static final ArrayList<Finger> fingers = new ArrayList<>();   // in the order they went down
    static final java.util.HashMap<Wnd, Long> touchDownTime = new java.util.HashMap<>();

    /** One finger on our header or navigation bar (their own view hierarchies): a single-pointer touch gesture there. */
    static Caption barTouch;
    static int barWl;
    static float barX, barY;
    static long barDown;
    static void barTouch(int action, float x, float y, long t) {
        ViewRootImpl v = barTouch.vri();
        barX = x; barY = y;
        if (action == MotionEvent.ACTION_DOWN) { barDown = t; A3.log(String.format("INPUT touch down at %.0f,%.0f on %s", x, y, barTouch instanceof NavBar ? "the navigation bar" : "the header")); }
        if (v == null) return;
        float s = barTouch.task.scale120 / 120f;
        MotionEvent.PointerProperties[] pp = {new MotionEvent.PointerProperties()};
        pp[0].id = 0; pp[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords[] pc = {new MotionEvent.PointerCoords()};
        pc[0].x = x * s; pc[0].y = y * s; pc[0].pressure = 1f;
        v.dispatchInputEvent(MotionEvent.obtain(barDown, t, action, 1, pp, pc, 0, 0, 1f, 1f, A3.TOUCH_ID, 0, InputDevice.SOURCE_TOUCHSCREEN, 0));
    }

    static void touchscreen(int sid, int type, int wl, float x, float y, long tNs) {
        float[] p = new float[2];
        switch (type) {
            case 5: seatTouch = wl != 0; A3.log("INPUT seat touch " + (seatTouch ? "yes" : "no")); return;
            case 0: {
                Caption bar = Caption.of(sid);
                if (bar != null) { if (barTouch == null) { barTouch = bar; barWl = wl; barTouch(MotionEvent.ACTION_DOWN, x, y, tNs / 1000000); } return; }
                Wnd w = at(sid, x, y, p);
                if (w == null) return;
                Finger f = new Finger();
                f.wl = wl; f.sid = sid; f.w = w; f.x = p[0]; f.y = p[1]; f.down = true;
                for (f.id = 0; ; f.id++) { boolean used = false; for (Finger g : fingers) used |= g.w == w && g.id == f.id; if (!used) break; }
                fingers.add(f);
                return;
            }
            case 1:
                if (barTouch != null && wl == barWl) { barTouch(MotionEvent.ACTION_UP, barX, barY, tNs / 1000000); barTouch = null; return; }
                for (Finger f : fingers) if (f.wl == wl) f.up = true; return;
            case 2:
                if (barTouch != null && wl == barWl) { barTouch(MotionEvent.ACTION_MOVE, x, y, tNs / 1000000); return; }
                for (Finger f : fingers) if (f.wl == wl && !f.up && at(f.sid, x, y, p) == f.w) { f.x = p[0]; f.y = p[1]; f.moved = true; } return;
            case 3: touchFrame(tNs / 1000000); return;
            case 4: {
                long t = tNs / 1000000;
                if (barTouch != null) { barTouch(MotionEvent.ACTION_CANCEL, barX, barY, t); barTouch = null; }
                for (Wnd w : touchWindows()) { ArrayList<Finger> on = fingersOf(w); on.removeIf(f -> f.down); touchSend(w, MotionEvent.ACTION_CANCEL, on, t); }
                fingers.clear(); touchDownTime.clear();
                A3.log("INPUT touch cancel");
            }
        }
    }

    static ArrayList<Finger> fingersOf(Wnd w) {
        ArrayList<Finger> r = new ArrayList<>();
        for (Finger f : fingers) if (f.w == w) r.add(f);
        return r;
    }
    static ArrayList<Wnd> touchWindows() { ArrayList<Wnd> r = new ArrayList<>(); for (Finger f : fingers) if (!r.contains(f.w)) r.add(f.w); return r; }

    static void touchFrame(long t) {
        for (Wnd w : touchWindows()) {
            ArrayList<Finger> on = new ArrayList<>();   // down before this frame
            for (Finger f : fingersOf(w)) if (!f.down) on.add(f);
            for (Finger f : fingersOf(w)) if (f.up && !f.down) {   // up (a finger down and up in one frame never shows)
                touchSend(w, on.size() == 1 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_POINTER_UP | on.indexOf(f) << MotionEvent.ACTION_POINTER_INDEX_SHIFT, on, t);
                on.remove(f);
            }
            boolean moved = false;
            for (Finger f : on) { moved |= f.moved; f.moved = false; }
            if (moved) touchSend(w, MotionEvent.ACTION_MOVE, on, t);
            for (Finger f : fingersOf(w)) if (f.down && !f.up) {
                f.down = false; f.moved = false;
                on.add(f);
                if (on.size() == 1) { touchDownTime.put(w, t); outside(w, f.x, f.y, t); }
                touchSend(w, on.size() == 1 ? MotionEvent.ACTION_DOWN : MotionEvent.ACTION_POINTER_DOWN | (on.size() - 1) << MotionEvent.ACTION_POINTER_INDEX_SHIFT, on, t);
                if (on.size() == 1) A3.log(String.format("INPUT touch down at %.0f,%.0f in %s", f.x, f.y, w.name()));
            }
        }
        fingers.removeIf(f -> f.up);
        for (Wnd w : new ArrayList<>(touchDownTime.keySet())) if (fingersOf(w).isEmpty()) touchDownTime.remove(w);
    }

    static void touchSend(Wnd w, int action, ArrayList<Finger> on, long t) {
        if (w.vri == null || on.isEmpty()) return;
        int n = on.size();
        MotionEvent.PointerProperties[] pp = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] pc = new MotionEvent.PointerCoords[n];
        for (int i = 0; i < n; i++) {
            pp[i] = new MotionEvent.PointerProperties(); pp[i].id = on.get(i).id; pp[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            pc[i] = new MotionEvent.PointerCoords(); pc[i].x = on.get(i).x; pc[i].y = on.get(i).y; pc[i].pressure = 1f; pc[i].size = 1f;
        }
        MotionEvent ev = MotionEvent.obtain(touchDownTime.getOrDefault(w, t), t, action, n, pp, pc, meta, 0, 1f, 1f, A3.TOUCH_ID, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        if (!Embedded.pointer(w, ev)) w.vri.dispatchInputEvent(ev);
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
            outside(w, x, y, t);
            send(w, MotionEvent.ACTION_DOWN, x, y, 0, 0, 0, t, t);
            log("down", w, x, y, arg);
            return true;
        }
        return type <= 2;   // no hover
    }

    static void log(String what, Wnd w, float x, float y, int arg) {
        A3.log(String.format("INPUT pointer %s btn 0x%x at %.0f,%.0f in %s", what, arg, x, y, w.name()));
    }

    /** The pointer over our own app header (W2 b): its view hierarchy gets the mouse as an app window would. */
    static void captionPointer(Caption c, int type, float x, float y, int arg, long t) {
        ViewRootImpl v = c.vri();
        if (v == null) return;
        float px = x * c.task.scale120 / 120f, py = y * c.task.scale120 / 120f;
        int bit = arg == BTN_LEFT ? MotionEvent.BUTTON_PRIMARY : arg == BTN_RIGHT ? MotionEvent.BUTTON_SECONDARY : arg == BTN_MIDDLE ? MotionEvent.BUTTON_TERTIARY : 0;
        switch (type) {
            case 0: send(v, MotionEvent.ACTION_HOVER_ENTER, px, py, 0, 0, 0, t, t); break;
            case 1: send(v, MotionEvent.ACTION_HOVER_EXIT, px, py, 0, 0, 0, t, t); break;
            case 2: send(v, buttons != 0 ? MotionEvent.ACTION_MOVE : MotionEvent.ACTION_HOVER_MOVE, px, py, buttons, 0, 0, buttons != 0 ? downTime : t, t); break;
            case 3:
                if (bit == 0) return;
                boolean first = buttons == 0;
                buttons |= bit;
                if (first) { downTime = t; send(v, MotionEvent.ACTION_DOWN, px, py, buttons, 0, 0, t, t); }
                send(v, MotionEvent.ACTION_BUTTON_PRESS, px, py, buttons, bit, 0, downTime, t);
                break;
            case 4:
                if (bit == 0 || (buttons & bit) == 0) return;
                buttons &= ~bit;
                send(v, MotionEvent.ACTION_BUTTON_RELEASE, px, py, buttons, bit, 0, downTime, t);
                if (buttons == 0) send(v, MotionEvent.ACTION_UP, px, py, 0, 0, 0, downTime, t);
                break;
        }
    }

    /** The desktop took the pointer (an interactive move): the button's release goes to it, not to us; the gesture ends
     *  as InputDispatcher ends one whose pointer was taken (ACTION_CANCEL), so the next press is a new gesture. */
    static void desktopTookPointer(Caption c, long t) {
        ViewRootImpl v = c.vri();
        buttons = 0;
        if (v != null) send(v, MotionEvent.ACTION_CANCEL, 0, 0, 0, 0, 0, downTime, t);
    }

    static void send(Wnd w, int action, float x, float y, int btns, int actionButton, float vscroll, long down, long t) {
        if (w.vri == null) return;
        MotionEvent ev = motion(action, x, y, btns, actionButton, vscroll, down, t);
        if (!Embedded.pointer(w, ev)) w.vri.dispatchInputEvent(ev);
    }
    static void send(ViewRootImpl vri, int action, float x, float y, int btns, int actionButton, float vscroll, long down, long t) {
        vri.dispatchInputEvent(motion(action, x, y, btns, actionButton, vscroll, down, t));
    }
    static MotionEvent motion(int action, float x, float y, int btns, int actionButton, float vscroll, long down, long t) {
        MotionEvent.PointerProperties[] pp = {new MotionEvent.PointerProperties()};
        pp[0].id = 0; pp[0].toolType = finger ? MotionEvent.TOOL_TYPE_FINGER : MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords[] pc = {new MotionEvent.PointerCoords()};
        pc[0].x = x; pc[0].y = y;
        pc[0].pressure = finger || btns != 0 || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_BUTTON_RELEASE ? 1f : 0f;
        pc[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll);
        pc[0].setAxisValue(MotionEvent.AXIS_HSCROLL, hscroll);
        MotionEvent ev = MotionEvent.obtain(down, t, action, 1, pp, pc, 0, btns, 1f, 1f, finger ? A3.TOUCH_ID : A3.MOUSE_ID, 0, finger ? InputDevice.SOURCE_TOUCHSCREEN : InputDevice.SOURCE_MOUSE, 0);
        if (actionButton != 0) ev.setActionButton(actionButton);
        return ev;
    }

    /** A down from the desktop on w at x, y (w's pixels): ACTION_OUTSIDE to the windows above it that watch outside touches, as
     *  InputDispatcher (a popup without a grab, e.g. a non-modal ListPopupWindow, gets no popup_done for a click next to it). */
    static void outside(Wnd w, float x, float y, long t) { BrokerInput.outside(w, x + w.frame.left, y + w.frame.top, t); }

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
            case KeyEvent.KEYCODE_META_LEFT: m = KeyEvent.META_META_ON | KeyEvent.META_META_LEFT_ON; break;
            case KeyEvent.KEYCODE_META_RIGHT: m = KeyEvent.META_META_ON | KeyEvent.META_META_RIGHT_ON; break;
        }
        if (m != 0) meta = down ? meta | m : meta & ~m;
        if (keyCode == KeyEvent.KEYCODE_CAPS_LOCK && down) meta ^= KeyEvent.META_CAPS_LOCK_ON; // toggled like InputReader
        Wnd w = focused;
        A3.log("INPUT key " + KeyEvent.keyCodeToString(keyCode) + (down ? " down" : " up") + " -> " + (w == null ? "no focused window" : w.name()));
        if (w == null) return;
        // Meta+Escape and Meta+Left are the system's Back (InputGestureManager: KEY_GESTURE_TYPE_BACK); the app sees only Back
        if ((keyCode == KeyEvent.KEYCODE_ESCAPE || keyCode == KeyEvent.KEYCODE_DPAD_LEFT) && (meta & KeyEvent.META_META_ON) != 0
                && (meta & (KeyEvent.META_SHIFT_ON | KeyEvent.META_CTRL_ON | KeyEvent.META_ALT_ON)) == 0) {
            if (down) back(w, "meta+" + KeyEvent.keyCodeToString(keyCode));
            return;
        }
        KeyEvent e = new KeyEvent(t, t, down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, keyCode, 0, meta,
                deviceId, scanCode, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);
        if (!Embedded.key(w, e)) deliverKey(w, e);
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
            sb.append(String.format("view %d %.0f %.0f %s%s %s%n", w.id, cx, cy, v.getClass().getSimpleName(),
                    v instanceof android.widget.Checkable && ((android.widget.Checkable) v).isChecked() ? ",checked" : "", t.toString().replace('\n', ' ')));
        }
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) views(sb, w, ((ViewGroup) v).getChildAt(i));
    }
}
