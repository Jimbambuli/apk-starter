package probe;

import android.content.Context;
import android.content.res.AssetManager;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.view.Display;
import android.view.InsetsSource;
import android.view.InsetsState;
import android.view.SurfaceControl;
import android.view.SurfaceControlViewHost;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.WindowManager.LayoutParams;
import android.view.WindowlessWindowManager;

/**
 * The app header of a task whose frame the desktop does not draw (W2, decision A3): WMShell's desktop_mode_app_header, shown
 * as DesktopModeWindowDecoration shows it, in a SurfaceControlViewHost with a WindowlessWindowManager
 * (WindowDecoration.updateViewHierarchy: TYPE_APPLICATION, FLAG_NOT_FOCUSABLE, the caption's size). Its surface lies on its
 * own Wayland subsurface at the top of the toplevel. The task gets a captionBar and a mandatorySystemGestures inset of its
 * height, as WindowDecorationInsets gives them; the height is the framework's (SystemBarUtils.getDesktopViewAppHeaderHeight).
 * Layout and views are WMShell's as built (wmshell-res.apk, wmshell.dex: components/java.sh), loaded only here.
 */
final class Caption {
    final WindowLayer.Task task;
    final int id = WindowLayer.nextId++;   // its Wayland surface
    SurfaceControlViewHost host;
    View view;
    boolean created, bound;
    private static final Object OWNER = new Object();
    private static ClassLoader loader;
    private static Resources res;

    Caption(WindowLayer.Task t) { task = t; }

    /** The header's height in pixels of the task. */
    static int height(WindowLayer.Task t) {
        Resources r = Resources.getSystem();
        int dp = r.getDimensionPixelSize(com.android.internal.policy.SystemBarUtils.getDesktopViewAppHeaderHeightId());
        return Math.round(dp * t.density() / (float) r.getDisplayMetrics().densityDpi);
    }

    /** captionBar and mandatorySystemGestures over the header (WindowDecorationInsets.update). */
    static void insets(WindowLayer.Task task, InsetsState s) {
        Rect f = new Rect(0, 0, task.pw(), height(task));
        // an app that does not ask for a transparent caption: force-consumed, its content below the header
        // (DesktopModeWindowDecoration, ENABLE_CAPTION_COMPAT_INSET_FORCE_CONSUMPTION and its _ALWAYS)
        s.getOrCreateSource(InsetsSource.createId(OWNER, 0, WindowInsets.Type.captionBar()), WindowInsets.Type.captionBar()).setFrame(f)
                .setFlags(InsetsSource.FLAG_FORCE_CONSUMING | InsetsSource.FLAG_FORCE_CONSUMING_OPAQUE_CAPTION_BAR);
        s.getOrCreateSource(InsetsSource.createId(OWNER, 0, WindowInsets.Type.mandatorySystemGestures()), WindowInsets.Type.mandatorySystemGestures()).setFrame(f);
    }

    /** WMShell's dex and resources next to wegc.dex (the java component, on the class path: box.sh). */
    private static String dir() {
        for (String p : System.getProperty("java.class.path", "").split(":")) if (p.endsWith("/wegc.dex")) return p.substring(0, p.length() - 9);
        throw new IllegalStateException("wegc.dex not on the class path");
    }

    /** A context that inflates WMShell's layout: its resources over the framework's, its classes. */
    private static Context context(Context base, Configuration c) {
        if (loader == null) {
            String d = dir();
            try {   // (dalvik.system is not among the compile-time classes)
                loader = (ClassLoader) Class.forName("dalvik.system.PathClassLoader").getConstructor(String.class, ClassLoader.class).newInstance(d + "/wmshell.dex", Caption.class.getClassLoader());
            } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
            AssetManager am = new AssetManager();   // with the system's assets (the framework)
            if (am.addAssetPath(d + "/wmshell-res.apk") == 0) throw new IllegalStateException("cannot add " + d + "/wmshell-res.apk");
            res = new Resources(am, base.getResources().getDisplayMetrics(), c);
        }
        res.updateConfiguration(c, null);
        return new android.view.ContextThemeWrapper(base, android.R.style.Theme_DeviceDefault_DayNight) {
            @Override public Resources getResources() { return res; }
            @Override public AssetManager getAssets() { return res.getAssets(); }
            @Override public ClassLoader getClassLoader() { return loader; }   // LayoutInflater.createView: the views' classes
        };
    }

    /** A resource of WMShell by its R class (as its views take them). */
    private static int id(String type, String name) {
        try { return loader.loadClass("com.android.wm.shell.R$" + type).getField(name).getInt(null); }
        catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    /** Shows the header over the task's toplevel (its first visible activity window). */
    void show(Context app, Display display) {
        if (host != null) return;
        Configuration c = new Configuration(WindowLayer.procConfig());
        Context ctx = context(app, c);
        view = View.inflate(ctx, id("layout", "desktop_mode_app_header"), null);
        android.widget.TextView name = view.findViewById(id("id", "application_name"));
        android.widget.ImageView icon = view.findViewById(id("id", "application_icon"));
        if (name != null) name.setText(app.getApplicationInfo().loadLabel(app.getPackageManager()));
        if (icon != null) icon.setImageDrawable(app.getApplicationInfo().loadIcon(app.getPackageManager()));
        buttons();
        if (WindowLayer.setting("wegc_bar", 0) == 1) backButton(ctx);
        SurfaceControl root = new SurfaceControl.Builder().setName("wegc caption " + task.id).setContainerLayer().setCallsite("wegc").build();
        host = new SurfaceControlViewHost(ctx, display, new WindowlessWindowManager(c, root, null), "wegc caption");
        LayoutParams lp = new LayoutParams(task.pw(), height(task), LayoutParams.TYPE_APPLICATION, LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSPARENT);
        lp.setTitle("Caption of Task=" + task.id);
        lp.setTrustedOverlay();
        view.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {   // after its first relayout: the surface exists
                if (bind()) view.getViewTreeObserver().removeOnPreDrawListener(this);
                return true;
            }
        });
        host.setView(view, lp);
    }

    /**
     * What WMShell's view model does on the header (DesktopModeWindowDecorViewModel.onClick/onTouch), asked of the desktop
     * (W2 b): minimize, maximize/restore, close the task, the app chip opens the desktop's window menu (AOSP: the handle
     * menu), a drag on the header moves the window, a double tap maximizes/restores.
     */
    private void buttons() {
        on("minimize_window", v -> { A3.log("WIN " + task.topId() + " header: minimize"); task.minimizeAsked = true; Win.nMinimize(task.topId()); });
        on("maximize_window", v -> maximize());
        on("close_window", v -> { A3.log("WIN " + task.topId() + " header: close"); WindowLayer.close(task.topId()); });
        on("open_menu_button", v -> {
            int[] at = new int[2]; v.getLocationInWindow(at);
            int x = Math.round(at[0] * 120f / task.scale120), y = Math.round((at[1] + v.getHeight()) * 120f / task.scale120);
            A3.log("WIN " + task.topId() + " header: window menu");
            Win.nToplevelOp(task.topId(), 5, x << 16 | y);
        });
        View.OnTouchListener drag = (v, e) -> drag(e);
        for (String n : new String[] {"desktop_mode_caption", "caption_handle"}) { View v = view.findViewById(id("id", n)); if (v != null) v.setOnTouchListener(drag); }
    }
    /**
     * A3 "with Back": a Back button at the start of the header (WMShell's layout stays as it is). Its icon is the navigation
     * bar's (SystemUI ic_sysbar_back, in wmshell-res), its size, padding, background and colors those of the header's
     * minimize button; a click is the navigation bar's KeyButtonView: KEYCODE_BACK down and up to the window.
     */
    private void backButton(Context ctx) {
        android.widget.ImageButton min = view.findViewById(id("id", "minimize_window"));
        android.widget.ImageButton b = new android.widget.ImageButton(ctx);
        // (our own resource of that package, not in WMShell's R class)
        b.setImageDrawable(ctx.getDrawable(res.getIdentifier("ic_sysbar_back", "drawable", "org.wegc.wmshell")));
        if (min != null) {
            b.setScaleType(min.getScaleType());
            b.setPadding(min.getPaddingLeft(), min.getPaddingTop(), min.getPaddingRight(), min.getPaddingBottom());
            b.setLayoutParams(new android.widget.LinearLayout.LayoutParams(min.getLayoutParams().width, min.getLayoutParams().height));
            if (min.getBackground() != null) b.setBackground(min.getBackground().getConstantState().newDrawable(ctx.getResources()));
            b.setImageTintList(min.getImageTintList());
            b.setImageAlpha(min.getImageAlpha());
        }
        b.setContentDescription("Back");   // (SystemUI's accessibility_back is not among WMShell's strings)
        b.setOnClickListener(v -> { A3.log("WIN " + task.topId() + " header: back"); WindowLayer.headerBack(task); });
        ((android.view.ViewGroup) view).addView(b, 0);
        A3.log("WIN " + task.topId() + " header with Back (A3)");
    }

    private void on(String name, View.OnClickListener l) { View v = view.findViewById(id("id", name)); if (v != null) v.setOnClickListener(l); }

    private void maximize() {
        boolean max = (task.states & 1) != 0;
        A3.log("WIN " + task.topId() + " header: " + (max ? "restore" : "maximize"));
        Win.nToplevelOp(task.topId(), max ? 4 : 3, 0);
    }

    private float downX, downY;
    private long lastUp;
    private boolean moving;
    /** A drag beyond the touch slop moves the window (the desktop takes the pointer); two taps in a row maximize/restore. */
    private boolean drag(android.view.MotionEvent e) {
        switch (e.getActionMasked()) {
            case android.view.MotionEvent.ACTION_DOWN: downX = e.getRawX(); downY = e.getRawY(); moving = false; return true;
            case android.view.MotionEvent.ACTION_MOVE:
                int slop = android.view.ViewConfiguration.get(view.getContext()).getScaledTouchSlop();
                if (!moving && Math.hypot(e.getRawX() - downX, e.getRawY() - downY) > slop) {
                    moving = true;
                    A3.log("WIN " + task.topId() + " header: move");
                    Win.nToplevelOp(task.topId(), 1, 0);
                    WindowLayer.desktopTookPointer(this, e.getEventTime());
                }
                return true;
            case android.view.MotionEvent.ACTION_UP:
                if (!moving) {
                    if (e.getEventTime() - lastUp < android.view.ViewConfiguration.getDoubleTapTimeout()) { lastUp = 0; maximize(); }
                    else lastUp = e.getEventTime();
                }
                return true;
        }
        return true;
    }

    /** The pointer on the header's surface: to its view hierarchy (the SCVH's ViewRootImpl), in its pixels. */
    static Caption of(int surface) { return bySurface.get(surface); }
    private static final java.util.Map<Integer, Caption> bySurface = new java.util.HashMap<>();
    android.view.ViewRootImpl vri() { return view != null ? view.getViewRootImpl() : null; }

    /** Its surface on a Wayland subsurface at the top left of the toplevel. */
    private boolean bind() {
        if (bound) return true;
        int top = task.topId();
        android.view.ViewRootImpl v = view.getViewRootImpl();
        SurfaceControl sc = v != null ? v.getSurfaceControl() : null;
        if (top == 0 || sc == null || !sc.isValid()) return false;
        if (!created) { Win.nSub(id, top, 0, 0); created = true; bySurface.put(id, this); }
        bound = Gpu.bind(sc, id, task.scale120);
        if (bound) A3.log("WIN " + top + " caption " + height(task) + " px shown (" + task.pw() + " wide, WMShell desktop_mode_app_header)");
        return bound;
    }

    /** The task's size changed: the header takes its width. */
    void resize() {
        if (host != null) host.relayout(task.pw(), height(task));
    }

    void remove() {
        // the view hierarchy first (its renderer stops drawing into the surface), then the Wayland side
        if (host != null) host.release();
        host = null; view = null;
        if (bound) Gpu.nUnbind(id);
        if (created) { Win.nDestroy(id); bySurface.remove(id); }
        bound = created = false;
    }
}
