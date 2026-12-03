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

    /** Its surface on a Wayland subsurface at the top left of the toplevel. */
    private boolean bind() {
        if (bound) return true;
        int top = task.topId();
        android.view.ViewRootImpl v = view.getViewRootImpl();
        SurfaceControl sc = v != null ? v.getSurfaceControl() : null;
        if (top == 0 || sc == null || !sc.isValid()) return false;
        if (!created) { Win.nSub(id, top, 0, 0); created = true; }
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
        if (created) Win.nDestroy(id);
        bound = created = false;
    }
}
