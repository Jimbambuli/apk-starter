package ahl;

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
        if (desk()) return Math.round(deskMetrics()[0] * t.scale120 / 120f);   // the desktop's title bar (W2b)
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

    /** WMShell's dex and resources next to ahl.dex (the java component, on the class path: box.sh). */
    private static String dir() {
        for (String p : System.getProperty("java.class.path", "").split(":")) if (p.endsWith("/ahl.dex")) return p.substring(0, p.length() - "/ahl.dex".length());
        throw new IllegalStateException("ahl.dex not on the class path");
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
        CharSequence label = app.getApplicationInfo().loadLabel(app.getPackageManager());
        if (desk()) {
            view = deskHeader(ctx, label);
        } else {
            view = View.inflate(ctx, id("layout", "desktop_mode_app_header"), null);
            android.widget.TextView name = view.findViewById(id("id", "application_name"));
            android.widget.ImageView icon = view.findViewById(id("id", "application_icon"));
            if (name != null) name.setText(label);
            if (icon != null) icon.setImageDrawable(app.getApplicationInfo().loadIcon(app.getPackageManager()));
            descriptions(label);
            buttons();
            tall();
            if (WindowLayer.setting("ahl_bar", 0) == 1) backButton(ctx);
            order(WindowLayer.stringSetting("ahl_button_layout"));
        }
        base = app;
        colors();
        SurfaceControl root = new SurfaceControl.Builder().setName("ahl caption " + task.id).setContainerLayer().setCallsite("ahl").build();
        host = new SurfaceControlViewHost(ctx, display, new WindowlessWindowManager(c, root, null), "ahl caption");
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
        b.setImageDrawable(ctx.getDrawable(res.getIdentifier("ic_sysbar_back", "drawable", "io.github.jimbambuli.ahl.wmshell")));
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
        if (deskTitle != null) { deskMaximized(); return; }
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
        if (deskTitle != null) { deskColors(); return; }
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

    // ---- W2b: the header in the desktop's style, as 0.9.5's GTK header bar under ATL took it (HeaderLook in the broker:
    // colors, title font, icons of the desktop's icon theme, button order). WMShell's header stays where the desktop gives none.

    private static Boolean desk;
    /** The broker gave the desktop's style and every icon of it. */
    static boolean desk() {
        if (desk == null) {
            boolean ok = WindowLayer.stringSetting("ahl_look") != null;
            for (String n : new String[] {"go-previous", "window-minimize", "window-maximize", "window-restore", "window-close"}) ok &= deskIcon(n) != null;
            desk = ok;
        }
        return desk;
    }
    private static final java.util.Map<String, android.graphics.Bitmap> ICONS = new java.util.HashMap<>();
    /** An icon as the broker drew it ("SIZE:" + base64 of SIZE x SIZE ARGB), null: none. */
    static android.graphics.Bitmap deskIcon(String name) {
        return ICONS.computeIfAbsent(name, n -> {
            String v = WindowLayer.stringSetting("ahl_icon_" + n);
            if (v == null || v.indexOf(':') < 0) return null;
            int size = Integer.parseInt(v.substring(0, v.indexOf(':')));
            int[] px = new int[size * size];
            java.nio.ByteBuffer.wrap(java.util.Base64.getDecoder().decode(v.substring(v.indexOf(':') + 1))).asIntBuffer().get(px);
            return android.graphics.Bitmap.createBitmap(px, size, size, android.graphics.Bitmap.Config.ARGB_8888);
        });
    }
    private static android.graphics.Typeface deskFont;
    private static float deskPx;   // the title's size in logical px (points at 96 dpi, as GTK and Qt on Wayland)
    static android.graphics.Typeface deskFont() {
        if (deskFont == null) {
            String f = WindowLayer.stringSetting("ahl_look_font");
            android.graphics.Typeface t = android.graphics.Typeface.DEFAULT;
            try { if (f != null) t = android.graphics.Typeface.createFromFile(f); } catch (RuntimeException e) { A3.log("header: font " + f + ": " + e); }
            deskFont = android.graphics.Typeface.create(t, WindowLayer.setting("ahl_look_bold", 0) == 1 ? 700 : 400, false);
            deskPx = WindowLayer.setting("ahl_look_pt10", 100) / 10f * 96f / 72f;
        }
        return deskFont;
    }
    private static float[] deskMetrics;
    /**
     * Height, window button size, spacing between buttons and the distance of the outer buttons from the window's edges, in
     * logical px. GNOME: libadwaita's header bar (its style sheet, 1.10: 47 px, window buttons 34 px with the 24 px circle,
     * 3 px apart, 7 px from the edges; measured the same on a libadwaita window, W2c). KDE: KWin's title bar with the Breeze
     * decoration as Breeze's Decoration::bordersFor() and KDecoration's settings compute it (also 0.9.5's ATL, system_theme.c
     * kwin_title_bar): the grid unit is the ink height of "M" in the title font (made even), the small spacing a quarter of
     * it (at least 2), a button two grid units (breezerc's default size), the bar max(font height, button) + 4 small spacings,
     * the buttons 2 small spacings apart; from the edges 2 small spacings + 1 (measured on KCalc at Noto Sans 10: 5 px).
     */
    static float[] deskMetrics() {
        if (deskMetrics == null) {
            android.graphics.Paint p = new android.graphics.Paint();
            p.setTypeface(deskFont()); p.setTextSize(deskPx);
            int fixed = WindowLayer.setting("ahl_look_h", 0);
            if (fixed > 0) deskMetrics = new float[] {fixed, 34, 3, 7};
            else {
                android.graphics.Path path = new android.graphics.Path();
                p.getTextPath("M", 0, 1, 0, 0, path);
                android.graphics.RectF r = new android.graphics.RectF();
                path.computeBounds(r, true);
                int grid = (int) Math.ceil(r.height());
                if (grid % 2 != 0) grid++;
                int small = Math.max(2, grid / 4);
                android.graphics.Paint.FontMetrics fm = p.getFontMetrics();
                int font = Math.round(-fm.ascent) + Math.round(fm.descent), button = grid * 2;
                deskMetrics = new float[] {Math.max(font, button) + 4 * small, button, 2 * small, 2 * small + 1};
            }
        }
        return deskMetrics;
    }

    private android.widget.TextView deskTitle;
    private final java.util.Map<String, android.widget.ImageButton> deskButtons = new java.util.LinkedHashMap<>();
    private String a11yName;
    /** A title bar as the desktop's: Back at the start, the title in the middle, the window buttons where the desktop puts them. */
    private View deskHeader(Context ctx, CharSequence label) {
        float s = task.scale120 / 120f;
        float[] m = deskMetrics();
        int b = Math.round(m[1] * s), sp = Math.round(m[2] * s), edge = Math.round(m[3] * s);
        android.widget.FrameLayout root = new android.widget.FrameLayout(ctx);
        android.widget.LinearLayout start = new android.widget.LinearLayout(ctx), end = new android.widget.LinearLayout(ctx);
        for (android.widget.LinearLayout l : new android.widget.LinearLayout[] {start, end}) { l.setGravity(android.view.Gravity.CENTER_VERTICAL); l.setPadding(edge, 0, edge, 0); }
        a11yName = label.toString();
        boolean back = WindowLayer.setting("ahl_bar", 0) == 1;
        if (back) deskButton(ctx, start, "go-previous", Math.round(WindowLayer.setting("ahl_look_back", Math.round(m[1])) * s), sp, res.getString(id("string", "back_button_text")),
                v -> { A3.log("WIN " + task.topId() + " header: back"); WindowLayer.headerBack(task); });
        String layout = WindowLayer.stringSetting("ahl_look_buttons");
        String[] sides = (layout != null ? layout : ":minimize,maximize,close").split(":", -1);
        StringBuilder shown = new StringBuilder();
        for (int i = 0; i < Math.min(2, sides.length); i++)
            for (String n : sides[i].split(",")) {
                android.widget.LinearLayout into = i == 0 ? start : end;
                switch (n.trim()) {
                    case "minimize": deskButton(ctx, into, "window-minimize", b, sp, res.getString(id("string", "minimize_button_text"), label),
                            v -> { A3.log("WIN " + task.topId() + " header: minimize"); task.minimizeAsked = true; Win.nMinimize(task.topId()); }); break;
                    case "maximize": deskButton(ctx, into, "window-maximize", b, sp, null, v -> maximize()); break;
                    case "close": deskButton(ctx, into, "window-close", b, sp, res.getString(id("string", "close_button_text"), label),
                            v -> { A3.log("WIN " + task.topId() + " header: close"); WindowLayer.close(task.topId()); }); break;
                    default: continue;
                }
                shown.append(i == 0 ? " left " : " right ").append(n.trim());
            }
        deskTitle = new android.widget.TextView(ctx);
        deskTitle.setText(label);
        deskTitle.setSingleLine(true);
        deskTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        deskTitle.setTypeface(deskFont());
        deskTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, deskPx * s);
        deskTitle.setGravity(android.view.Gravity.CENTER);
        int side = edge;   // the title stays clear of the buttons
        for (android.widget.LinearLayout l : new android.widget.LinearLayout[] {start, end}) {
            int w = edge;
            for (int i = 0; i < l.getChildCount(); i++) w += l.getChildAt(i).getLayoutParams().width + (i > 0 ? sp : 0);
            side = Math.max(side, w + sp);
        }
        android.widget.FrameLayout.LayoutParams tl = new android.widget.FrameLayout.LayoutParams(-1, -1);
        tl.leftMargin = tl.rightMargin = side;
        root.addView(deskTitle, tl);
        root.addView(start, new android.widget.FrameLayout.LayoutParams(-2, -1, android.view.Gravity.START));
        root.addView(end, new android.widget.FrameLayout.LayoutParams(-2, -1, android.view.Gravity.END));
        root.setOnTouchListener((v, e) -> drag(e));
        root.getViewTreeObserver().addOnGlobalFocusChangeListener((was, now) -> {
            for (java.util.Map.Entry<String, android.widget.ImageButton> e : deskButtons.entrySet())
                if (e.getValue() == now) A3.log("WIN " + task.topId() + " header: focus " + e.getKey());
        });
        deskMaximized();
        A3.log("WIN " + task.topId() + " header in the desktop's style (" + WindowLayer.stringSetting("ahl_look") + "): " + height(task) + " px high, buttons "
                + b + " px" + (back ? ", Back" : "") + shown + ", title " + deskPx + " px" + (WindowLayer.setting("ahl_look_bold", 0) == 1 ? " bold" : "")
                + " " + WindowLayer.stringSetting("ahl_look_font"));
        if (back) A3.log("WIN " + task.topId() + " header with Back (A3)");
        return root;
    }

    private void deskButton(Context ctx, android.widget.LinearLayout into, String icon, int size, int spacing, String description, View.OnClickListener click) {
        android.widget.ImageButton b = new android.widget.ImageButton(ctx);
        b.setImageDrawable(new android.graphics.drawable.BitmapDrawable(ctx.getResources(), deskIcon(icon)));
        b.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        int pad = Math.max(0, (size - Math.round(16 * task.scale120 / 120f)) / 2);   // a 16 px icon, as GTK and KWin draw them
        b.setPadding(pad, pad, pad, pad);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(size, size);
        if (into.getChildCount() > 0) lp.leftMargin = spacing;
        b.setContentDescription(description);
        b.setOnClickListener(click);
        b.setFocusable(false);   // the pointer's, as KWin's buttons (else Back took the keyboard focus with the window: a focus box)
        into.addView(b, lp);
        deskButtons.put(icon, b);
    }

    /** The maximize button shows "restore" on a maximized window (GTK's window-restore, KWin's restore button). */
    private void deskMaximized() {
        android.widget.ImageButton m = deskButtons.get("window-maximize");
        if (m == null) return;
        boolean max = (task.states & 1) != 0;
        m.setImageDrawable(new android.graphics.drawable.BitmapDrawable(m.getResources(), deskIcon(max ? "window-restore" : "window-maximize")));
        m.setContentDescription(res.getString(id("string", max ? "restore_button_text" : "maximize_button_text"), a11yName));
        if (shownColors != null) { shownColors = null; deskColors(); }   // the new drawable's tint
    }

    /** Active and inactive colors of the desktop's title bar; icons tinted with its text color (GTK: symbolic icons). */
    private void deskColors() {
        boolean focused = (task.states & 8) != 0;
        int bg = WindowLayer.setting(focused ? "ahl_look_bg" : "ahl_look_bg2", 0), fg = WindowLayer.setting(focused ? "ahl_look_fg" : "ahl_look_fg2", 0);
        int bgb = focused ? WindowLayer.setting("ahl_look_bgb", bg) : bg, line = WindowLayer.setting("ahl_look_line", 0);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, new int[] {bg, bgb});
        float rr = deskRadius() * task.scale120 / 120f;   // the window's round top corners (W2c)
        float[] radii = {rr, rr, rr, rr, 0, 0, 0, 0};
        g.setCornerRadii(radii);
        if (line == 0) view.setBackground(g);
        else {   // GTK's header bar: a 1 px line below
            android.graphics.drawable.GradientDrawable ld = new android.graphics.drawable.GradientDrawable();
            ld.setColor(line); ld.setCornerRadii(radii);
            android.graphics.drawable.LayerDrawable l = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[] {ld, g});
            l.setLayerInset(1, 0, 0, 0, Math.max(1, Math.round(task.scale120 / 120f)));
            view.setBackground(l);
        }
        deskCorners();
        deskTitle.setTextColor(fg);
        boolean kde = "kde".equals(WindowLayer.stringSetting("ahl_look"));
        int[][] hotStates = {{android.R.attr.state_pressed}, {android.R.attr.state_hovered}, {}};
        int px1 = Math.max(1, Math.round(task.scale120 / 120f));
        for (java.util.Map.Entry<String, android.widget.ImageButton> e : deskButtons.entrySet()) {
            android.widget.ImageButton b = e.getValue();
            boolean back = e.getKey().equals("go-previous");
            android.graphics.drawable.GradientDrawable o = new android.graphics.drawable.GradientDrawable();
            if (kde) {   // KWin's Breeze buttons (measured on KCalc, W2c): hovered a circle 2 px smaller than the button in the
                // title color, the symbol in the bar's color; close: the circle #ff98a2 (light and dark the same); Back alike
                int hot = e.getKey().equals("window-close") ? 0xffff98a2 : fg | 0xff000000;
                o.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                o.setColor(new android.content.res.ColorStateList(hotStates, new int[] {hot, hot, 0}));
                b.setBackground(new android.graphics.drawable.InsetDrawable(o, px1));
                b.setImageTintList(new android.content.res.ColorStateList(hotStates, new int[] {bg, bg, fg}));
                continue;
            }
            // libadwaita (its style sheet, measured on a libadwaita window, W2c): a window button is a 24 px circle of the
            // text color at 10 %, 15 % hovered, 30 % pressed; Back a flat button (32 px, corners 6 px), 7 % hovered (measured),
            // 16 % pressed (not measured). The symbols in the text color.
            b.setImageTintList(android.content.res.ColorStateList.valueOf(fg));
            int a = fg >>> 24;
            if (back) {
                o.setCornerRadius(6 * task.scale120 / 120f);
                o.setColor(new android.content.res.ColorStateList(hotStates, new int[] {withAlpha(fg, a * 16 / 100), withAlpha(fg, a * 7 / 100), 0}));
                b.setBackground(o);
            } else {
                o.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                o.setColor(new android.content.res.ColorStateList(hotStates, new int[] {withAlpha(fg, a * 30 / 100), withAlpha(fg, a * 15 / 100), withAlpha(fg, a * 10 / 100)}));
                b.setBackground(new android.graphics.drawable.InsetDrawable(o, Math.round((b.getLayoutParams().height - 24 * task.scale120 / 120f) / 2)));
            }
        }
        String key = String.format("desktop %s, %s background #%08x foreground #%08x", WindowLayer.stringSetting("ahl_look"), focused ? "focused" : "unfocused", bg, fg);
        if (!key.equals(shownColors)) { shownColors = key; A3.log("WIN " + task.topId() + " header colors " + key); }
    }

    /**
     * W2c: the desktop's window frame for our own header: shadow, round corners and the band to resize from, as the desktop's
     * own programs have them (HeaderLook: libadwaita's window.csd, KWin's Breeze). Drawn by the window layer (Win.nFrame)
     * below the toplevel; "radius, band, 2 x 3 shadows, 2 outline colors" in logical px, none where the desktop gives none.
     */
    static int[] deskFrame() {
        String v = desk() ? WindowLayer.stringSetting("ahl_look_window") : null;
        if (v == null) return null;
        String[] p = v.split(",");
        if (p.length != 28) return null;
        int[] spec = new int[28];
        for (int i = 0; i < 28; i++) spec[i] = (int) Long.parseLong(p[i].trim());
        return spec;
    }
    /** The corner radius now: none maximized, fullscreen or tiled (as GTK's and KWin's windows). */
    private int deskRadius() {
        int[] f = deskFrame();
        return f == null || (task.states & (1 | 2 | 32)) != 0 ? 0 : f[0];
    }

    /**
     * W2c: the app's window with the desktop's round corners below the header too: its surface with alpha (format
     * TRANSLUCENT; nothing composes our windows that could cut the corners off, as SurfaceFlinger's corner radius does for
     * WMShell's freeform tasks) and its view tree clipped to that round outline. Square again maximized, fullscreen, tiled.
     */
    private void deskCorners() {
        WindowLayer.Wnd r = task.top().root;
        View decor = r != null && r.vri != null ? r.vri.getView() : null;
        if (decor == null || deskFrame() == null) return;
        float radius = deskRadius() * task.scale120 / 120f;
        LayoutParams lp = decor.getLayoutParams() instanceof LayoutParams ? (LayoutParams) decor.getLayoutParams() : null;
        if (radius > 0 && lp != null && lp.format != PixelFormat.TRANSLUCENT) {
            lp.format = PixelFormat.TRANSLUCENT;
            android.view.WindowManagerGlobal.getInstance().updateViewLayout(decor, lp);
            // its renderer was made opaque with the window (ViewRootImpl.enableHardwareAcceleration: format OPAQUE), so it
            // would not clear what the round outline leaves out: translucent as ViewRootImpl.changeCanvasOpacity makes it
            // for an activity that becomes translucent; then one full frame, which the buffers' damage history carries into
            // every buffer of the queue (they keep their content: drawn opaque, the corners were square)
            android.view.ThreadedRenderer renderer = decor.getThreadedRenderer();
            if (renderer != null) renderer.setOpaque(false);
            decor.invalidate();
            A3.log("WIN " + task.topId() + " window with alpha for the round corners (" + Math.round(radius) + " px)");
        }
        decor.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View v, android.graphics.Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radius); }
        });
        decor.setClipToOutline(radius > 0);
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
        if (!created) {
            Win.nSub(id, top, 0, y()); created = true; bySurface.put(id, this);
            int[] f = deskFrame();
            if (f != null) { Win.nFrame(top, f); A3.log("WIN " + top + " frame of the desktop's style: radius " + f[0] + ", band " + f[1] + ", shadows " + java.util.Arrays.toString(f).replaceFirst("^\\[\\d+, \\d+, ", "[")); }
        }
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
        if (created && deskFrame() != null && task.topId() != 0) Win.nFrame(task.topId(), null);
        if (created) { Win.nDestroy(id); bySurface.remove(id); }
        bound = created = false;
    }
}
