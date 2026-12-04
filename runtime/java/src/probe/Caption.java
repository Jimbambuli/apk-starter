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
class Caption {
    final WindowLayer.Task task;
    final int id = WindowLayer.nextId++;   // its Wayland surface
    SurfaceControlViewHost host;
    View view;
    boolean created, bound;
    private static final Object OWNER = new Object();
    static ClassLoader loader;
    static Resources res;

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
    static Context context(Context base, Configuration c) {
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
    static int id(String type, String name) {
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
        CharSequence label = app.getApplicationInfo().loadLabel(app.getPackageManager());
        if (name != null) name.setText(label);
        if (icon != null) icon.setImageDrawable(app.getApplicationInfo().loadIcon(app.getPackageManager()));
        descriptions(label);
        buttons();
        tall();
        if (WindowLayer.setting("wegc_bar", 0) == 1) backButton(ctx);
        order(WindowLayer.stringSetting("wegc_button_layout"));
        base = app;
        colors();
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
     * The button sizes AppHeaderViewHolder sets with ENABLE_TALL_APP_HEADERS (ENABLED in this build's release config bp4a):
     * LargeAppHeaderDimensions, the app chip's height, minimize and close 48 x 48 dp with 12 dp padding, the same for the
     * maximize button (MaximizeButtonView.setDimensions); their background insets: colors().
     */
    private void tall() {
        int w = dimen("desktop_mode_header_window_control_button_width_large"), h = dimen("desktop_mode_header_window_control_button_height_large");
        int p = dimen("desktop_mode_header_window_control_button_padding_large");
        View chip = view.findViewById(id("id", "open_menu_button"));
        if (chip != null) { chip.getLayoutParams().height = h; chip.setLayoutParams(chip.getLayoutParams()); }
        for (String n : new String[] {"minimize_window", "close_window"}) {
            View b = view.findViewById(id("id", n));
            if (b != null) { b.getLayoutParams().width = w; b.getLayoutParams().height = h; b.setLayoutParams(b.getLayoutParams()); b.setPadding(p, p, p, p); }
        }
        View max = view.findViewById(id("id", "maximize_button_view"));
        if (max != null) try {
            max.getClass().getMethod("setDimensions", int.class, int.class, android.graphics.Rect.class).invoke(max, w, h, new android.graphics.Rect(p, p, p, p));
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
        A3.log("WIN " + task.topId() + " header buttons " + w + "x" + h + " px padding " + p + " (tall headers)");
    }

    /**
     * A3 "with Back": a Back button at the start of the header (WMShell's layout stays as it is). Its icon is the navigation
     * bar's (SystemUI ic_sysbar_back, in wmshell-res), its size and padding those of the header's minimize button, its
     * colors and background too (colors()); a click is the navigation bar's KeyButtonView: KEYCODE_BACK down and up to the window.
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
        }
        back = b;   // its colors: colors()
        b.setContentDescription(res.getString(id("string", "back_button_text")));   // (WMShell's caption_window_decor's Back button)
        b.setOnClickListener(v -> { A3.log("WIN " + task.topId() + " header: back"); WindowLayer.headerBack(task); });
        ((android.view.ViewGroup) view).addView(b, 0);
        A3.log("WIN " + task.topId() + " header with Back (A3)");
    }

    private String a11yMaximize, a11yRestore;
    /** AppHeaderViewHolder.populateA11yStrings: the app chip's and the buttons' descriptions with the app's name. */
    private void descriptions(CharSequence name) {
        for (String[] d : new String[][] {{"open_menu_button", "desktop_mode_app_header_chip_text"}, {"close_window", "close_button_text"},
                {"minimize_window", "minimize_button_text"}}) {
            View v = view.findViewById(id("id", d[0]));
            if (v != null) v.setContentDescription(res.getString(id("string", d[1]), name));
        }
        a11yMaximize = res.getString(id("string", "maximize_button_text"), name);
        a11yRestore = res.getString(id("string", "restore_button_text"), name);
        maximizeDescription();
    }
    /** AppHeaderViewHolder.updateMaximizeButtonContentDescription: "Restore" on a maximized window, else "Maximize". */
    void maximizeDescription() {
        View m = view == null ? null : view.findViewById(id("id", "maximize_window"));
        if (m != null && a11yMaximize != null) m.setContentDescription((task.states & 1) != 0 ? a11yRestore : a11yMaximize);
    }

    private Context base;
    private android.widget.ImageButton back;
    private String shownColors;
    /**
     * The header's colors as WMShell's AppHeaderViewHolder.bindDataWithThemedHeaders sets them (ENABLE_THEMED_APP_HEADERS,
     * on in this build's release config), for a header that is not transparent (Header.Type.DEFAULT): the app's theme from
     * its TaskDescription's background color (DecorThemeUtil.getAppTheme: luminance below 0.5 dark, none: the system's
     * night mode), focus = the desktop activated the toplevel. Colors of compose's dynamic{Light,Dark}ColorScheme (API 34+:
     * the system_*_light/_dark colors of the framework, with the accent's overlay through the app's resources), button
     * backgrounds as ButtonBackgroundDrawableUtils.createBackgroundDrawable with LargeAppHeaderDimensions' insets (sizes:
     * tall()). The Back button (A3) takes the minimize button's.
     */
    void colors() {
        if (view == null || base == null) return;
        android.app.ActivityManager.TaskDescription td = WindowLayer.taskDescriptionOf(task);
        int tdBg = td != null ? td.getBackgroundColor() : 0;
        boolean dark = tdBg != android.graphics.Color.TRANSPARENT ? android.graphics.Color.valueOf(tdBg).luminance() < 0.5f
                : (WindowLayer.procConfig().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        boolean focused = (task.states & 8) != 0;
        String key = (dark ? "dark" : "light") + ", " + (focused ? "focused" : "unfocused");
        Resources sys = base.getResources();
        int bg = sys.getColor(dark ? (focused ? android.R.color.system_surface_container_high_dark : android.R.color.system_surface_dim_dark)
                : (focused ? android.R.color.system_secondary_container_light : android.R.color.system_surface_container_low_light), null);
        int fg = sys.getColor(dark ? android.R.color.system_on_surface_dark : android.R.color.system_on_secondary_container_light, null);
        int alpha = focused ? 255 : dark ? 140 : 166;   // OPACITY_100, OPACITY_55, OPACITY_65
        android.content.res.ColorStateList fgs = android.content.res.ColorStateList.valueOf(fg).withAlpha(alpha);
        int radius = dimen("desktop_mode_header_buttons_ripple_radius");
        View caption = view.findViewById(id("id", "desktop_mode_caption"));
        if (caption != null) caption.setBackgroundColor(bg);
        View chip = view.findViewById(id("id", "open_menu_button"));
        if (chip != null) { int v = dimen("desktop_mode_header_app_chip_ripple_inset_vertical_large"); chip.setBackground(background(fg, radius, 0, v, 0, v)); }
        android.widget.ImageButton expand = view.findViewById(id("id", "expand_menu_button"));
        if (expand != null) expand.setImageTintList(fgs);
        android.widget.TextView name = view.findViewById(id("id", "application_name"));
        if (name != null) name.setTextColor(fgs);
        android.widget.ImageView icon = view.findViewById(id("id", "application_icon"));
        if (icon != null) icon.setImageAlpha(alpha);
        int mv = dimen("desktop_mode_header_minimize_ripple_inset_large"), mh = mv;   // LargeAppHeaderDimensions (tall())
        for (android.widget.ImageButton b : new android.widget.ImageButton[] {view.findViewById(id("id", "minimize_window")), back}) {
            if (b != null) { b.setImageTintList(fgs); b.setBackground(background(fg, radius, mh, mv, mh, mv)); }
        }
        android.widget.ImageButton close = view.findViewById(id("id", "close_window"));
        int cv = dimen("desktop_mode_header_close_ripple_inset_large"), ch = cv;
        if (close != null) { close.setImageTintList(fgs); close.setBackground(background(fg, radius, ch, cv, ch, cv)); }
        View max = view.findViewById(id("id", "maximize_button_view"));
        int xv = dimen("desktop_mode_header_maximize_ripple_inset_large"), xh = xv;
        if (max != null) try {
            max.getClass().getMethod("setAnimationTints", boolean.class, android.content.res.ColorStateList.class, Integer.class, android.graphics.drawable.Drawable.class)
                    .invoke(max, dark, fgs, fg, background(fg, radius, xh, xv, xh, xv));
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
        key += String.format(" background #%08x foreground #%08x alpha %d", bg, fg, alpha) + (tdBg != 0 ? " (task description)" : " (system)");
        if (!key.equals(shownColors)) { shownColors = key; A3.log("WIN " + task.topId() + " header colors " + key + (back != null ? ", Back as minimize" : "")); }
    }

    /** ButtonBackgroundDrawableUtils.createBackgroundDrawable: a round rect tinted with the color at 11 % hovered, 15 % pressed. */
    private static android.graphics.drawable.Drawable background(int color, int radius, int l, int t, int r, int b) {
        float[] rr = new float[8];
        java.util.Arrays.fill(rr, radius);
        android.graphics.drawable.ShapeDrawable s = new android.graphics.drawable.ShapeDrawable();
        s.setShape(new android.graphics.drawable.shapes.RoundRectShape(rr, null, null));
        s.setTintList(new android.content.res.ColorStateList(new int[][] {{android.R.attr.state_hovered}, {android.R.attr.state_pressed}},
                new int[] {withAlpha(color, 28), withAlpha(color, 38)}));   // OPACITY_11, OPACITY_15
        android.graphics.drawable.LayerDrawable d = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[] {s});
        d.setLayerInset(0, l, t, r, b);
        return d;
    }
    private static int withAlpha(int c, int a) { return android.graphics.Color.argb(a, android.graphics.Color.red(c), android.graphics.Color.green(c), android.graphics.Color.blue(c)); }
    private static int dimen(String name) { return res.getDimensionPixelSize(id("dimen", name)); }

    /**
     * 9d: the window buttons in the order the desktop gives out (GNOME button-layout through the Settings portal,
     * "left:right", e.g. "appmenu:minimize,maximize,close"): minimize, maximize and close where it names them, left of the
     * drag area or right of it, the ones it does not name gone, as the desktop's own title bars. The app chip and the
     * Back button (A3) stay at the start; other names (appmenu, menu, icon, spacer) have no button here. None given:
     * WMShell's order.
     */
    private void order(String layout) {
        if (layout == null || layout.isEmpty()) return;
        android.view.ViewGroup root = (android.view.ViewGroup) view;
        View handle = view.findViewById(id("id", "caption_handle"));
        java.util.Map<String, View> buttons = new java.util.LinkedHashMap<>();
        buttons.put("minimize", view.findViewById(id("id", "minimize_window")));
        buttons.put("maximize", view.findViewById(id("id", "maximize_button_view")));
        buttons.put("close", view.findViewById(id("id", "close_window")));
        for (View b : buttons.values()) if (b != null) { root.removeView(b); b.setVisibility(View.GONE); }
        String[] sides = layout.split(":", -1);
        StringBuilder shown = new StringBuilder();
        for (int s = 0; s < Math.min(2, sides.length); s++) {
            int at = s == 0 ? root.indexOfChild(handle) : root.getChildCount();
            for (String n : sides[s].split(",")) {
                View b = buttons.remove(n.trim());
                if (b == null) continue;
                b.setVisibility(View.VISIBLE);
                root.addView(b, at++);
                shown.append(s == 0 ? " left " : " right ").append(n.trim());
            }
        }
        for (View b : buttons.values()) if (b != null) root.addView(b);   // gone, but there for the view model's ids
        A3.log("WIN " + task.topId() + " header buttons from the desktop (" + layout + "):" + shown);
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
    static final java.util.Map<Integer, Caption> bySurface = new java.util.HashMap<>();
    android.view.ViewRootImpl vri() { return view != null ? view.getViewRootImpl() : null; }

    /** Its surface on a Wayland subsurface at the top left of the toplevel. */
    boolean bind() {
        if (bound) return true;
        int top = task.topId();
        android.view.ViewRootImpl v = view.getViewRootImpl();
        SurfaceControl sc = v != null ? v.getSurfaceControl() : null;
        if (top == 0 || sc == null || !sc.isValid()) return false;
        if (!created) { Win.nSub(id, top, 0, y()); created = true; bySurface.put(id, this); }
        new SurfaceControl.Transaction().setTrustedOverlay(sc, true).apply();   // as WindowDecoration's decor container: a trusted overlay
        bound = Gpu.bind(sc, id, task.scale120);
        if (bound) shown(top);
        return bound;
    }
    void shown(int top) { A3.log("WIN " + top + " caption " + height(task) + " px shown (" + task.pw() + " wide, WMShell desktop_mode_app_header)"); }
    /** Where its surface lies in the toplevel (logical px from the top) and its height in pixels of the task. */
    int y() { return 0; }
    int barHeight() { return height(task); }

    /** The task's size changed: the bar takes its width (and stays at its edge). */
    void resize() {
        if (host != null) host.relayout(task.pw(), barHeight());
        if (created && y() != 0) Win.nSubPosNext(id, 0, y());   // with the app's next frame (the header stays at 0, 0)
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
