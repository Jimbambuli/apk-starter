package ahl;

import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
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
import android.view.WindowInsetsController;
import android.view.WindowManager.LayoutParams;
import android.view.WindowlessWindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;

/**
 * A3 "+ navigation bar": SystemUI's three-button navigation bar at the bottom of the task's toplevel, as NavigationBar
 * shows it on a phone, without SystemUI's services. Height navigation_bar_height (48 dp); the task gets the insets
 * NavigationBar.getInsetsFrameProvider gives for button navigation: navigationBars, tappableElement and
 * mandatorySystemGestures over the bar (no gesture handler: no systemGestures at the sides). The bar's window is
 * transparent; the app draws the bar's background itself (its navigationBarColor, the contrast scrim), as on Android.
 * Buttons in config_navBarLayout's order (left[.5W],back[1WC];home;recent[1WC],right[.5W]), navigation_key_width wide,
 * SystemUI's ic_sysbar_* icons (in wmshell-res, io.github.jimbambuli.ahl.wmshell), tinted as LightBarController does: the single-tone
 * colors (SettingsLib), dark when the app asks for APPEARANCE_LIGHT_NAVIGATION_BARS. Back is KeyButtonView's
 * KEYCODE_BACK (as our header's Back). Home: the home screen (the HOME role's holder, the starter app) comes in front; without
 * one the task goes to the back of the desktop as when a launcher comes in front of it (minimized: onStop); where the desktop offers no minimize (phoc, W4) Home is invisible, as
 * with STATUS_BAR_DISABLE_HOME. Recents: no overview service, so the button is invisible, as
 * NavigationBarView does when isRecentsButtonDisabled (!isOverviewEnabled).
 * In the toplevel it lies on its own Wayland subsurface over the app; pointer and touch reach it as our header (Caption).
 */
final class NavBar extends Caption {
    private static final Object OWNER = new Object();
    private ImageButton back, home, recents;
    private String shownTint;

    NavBar(WindowLayer.Task t) { super(t); }

    /** navigation_bar_height in pixels of the task. */
    static int height(WindowLayer.Task t) {
        android.content.res.Resources r = android.content.res.Resources.getSystem();
        int px = r.getDimensionPixelSize(com.android.internal.R.dimen.navigation_bar_height);
        return Math.round(px * t.density() / (float) r.getDisplayMetrics().densityDpi);
    }

    static void insets(WindowLayer.Task task, InsetsState s) {
        int h = height(task);
        Rect f = new Rect(0, task.ph() - h, task.pw(), task.ph());
        for (int type : new int[] {WindowInsets.Type.navigationBars(), WindowInsets.Type.tappableElement(), WindowInsets.Type.mandatorySystemGestures()})
            s.getOrCreateSource(InsetsSource.createId(OWNER, 0, type), type).setFrame(f);
    }

    @Override int y() { return task.logical(task.ph() - height(task)); }
    @Override int barHeight() { return height(task); }
    @Override void shown(int top) {
        A3.log("WIN " + top + " navigation bar " + height(task) + " px shown (" + task.pw() + " wide, Back" + (home.getVisibility() == View.VISIBLE ? ", Home" : "; Home hidden: no minimize") + (recents.getVisibility() == View.VISIBLE ? ", Recents" : "; Recents hidden: no overview") + ")");
    }

    @Override void show(Context app, Display display) {
        if (host != null) return;
        Configuration c = new Configuration(WindowLayer.procConfig());
        Context ctx = context(app, c);
        float dp = ctx.getResources().getDisplayMetrics().density;
        int keyW = Math.round(70 * dp);   // SystemUI navigation_key_width (not among the resources here)
        LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        back = key(ctx, "ic_sysbar_back", "Back", v -> { A3.log("WIN " + task.topId() + " nav: back"); WindowLayer.navBack(task); });
        home = key(ctx, "ic_sysbar_home", "Home", v -> {   // the home screen in front, as SystemUI's Home (startHomeActivity)
            A3.log("WIN " + task.topId() + " nav: home");
            try { app.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
            catch (android.content.ActivityNotFoundException e) { task.minimizeAsked = true; Win.nMinimize(task.topId()); }   // none: to the back
        });
        recents = key(ctx, "ic_sysbar_recent", "Overview", null);
        recents.setVisibility(View.INVISIBLE);   // isRecentsButtonDisabled: no overview
        int caps = Win.nWmCaps(task.topId());
        if (caps >= 0 && (caps & 8) == 0) home.setVisibility(View.INVISIBLE);   // the desktop offers no minimize: nowhere to go (as STATUS_BAR_DISABLE_HOME)
        bar.addView(new View(ctx), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, .5f));
        bar.addView(centered(ctx, back, keyW), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        bar.addView(home, new LinearLayout.LayoutParams(keyW, LinearLayout.LayoutParams.MATCH_PARENT));
        bar.addView(centered(ctx, recents, keyW), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        bar.addView(new View(ctx), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, .5f));
        view = bar;
        colors();
        SurfaceControl root = new SurfaceControl.Builder().setName("ahl navigation bar " + task.id).setContainerLayer().setCallsite("ahl").build();
        host = new SurfaceControlViewHost(ctx, display, new WindowlessWindowManager(c, root, null), "ahl navigation bar");
        LayoutParams lp = new LayoutParams(task.pw(), height(task), LayoutParams.TYPE_APPLICATION, LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSPARENT);
        lp.setTitle("NavigationBar of Task=" + task.id);
        lp.setTrustedOverlay();
        view.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                if (bind()) view.getViewTreeObserver().removeOnPreDrawListener(this);
                return true;
            }
        });
        host.setView(view, lp);
    }

    private static ImageButton key(Context ctx, String icon, String what, View.OnClickListener l) {
        ImageButton b = new ImageButton(ctx);
        b.setImageDrawable(ctx.getDrawable(res.getIdentifier(icon, "drawable", "io.github.jimbambuli.ahl.wmshell")));
        b.setScaleType(android.widget.ImageView.ScaleType.CENTER);
        b.setBackground(null);
        b.setPadding(0, 0, 0, 0);   // navigation_key_padding 0dp
        b.setContentDescription(what);
        if (l != null) b.setOnClickListener(l);
        return b;
    }
    private static View centered(Context ctx, View key, int w) {   // [1WC]: weight 1, the key centered in it
        FrameLayout f = new FrameLayout(ctx);
        f.addView(key, new FrameLayout.LayoutParams(w, FrameLayout.LayoutParams.MATCH_PARENT, android.view.Gravity.CENTER));
        return f;
    }

    /** The icons' tint (LightBarController): dark_mode_icon_color_single_tone #99000000 over a light bar the app asked
     *  for (APPEARANCE_LIGHT_NAVIGATION_BARS), else light_mode_icon_color_single_tone #ffffff. */
    @Override void colors() {
        if (back == null) return;
        WindowLayer.Wnd r = task.root;
        boolean light = r != null && (r.attrs.insetsFlags.appearance & WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS) != 0;
        int tint = light ? 0x99000000 : 0xffffffff;
        for (ImageButton b : new ImageButton[] {back, home, recents}) b.setImageTintList(android.content.res.ColorStateList.valueOf(tint));
        String k = light ? "dark (light navigation bar)" : "light";
        if (!k.equals(shownTint)) { shownTint = k; A3.log("WIN " + task.topId() + " navigation bar icons " + k); }
    }
}
