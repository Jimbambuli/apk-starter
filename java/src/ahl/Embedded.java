package ahl;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.view.IWindow;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceControlViewHost;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewRootImpl;
import android.view.WindowManager.LayoutParams;
import android.window.InputTransferToken;
import java.util.HashMap;
import java.util.Map;

/**
 * Embedded windows (SurfaceControlViewHost: IWindowSession.grantInputChannel) and their input, as WindowManagerService's
 * EmbeddedWindowController and InputDispatcher give it to them. AOSP routes by the layers' input windows in
 * system_server; here the process of the host window gets the desktop's input (WindowLayer) and decides:
 *  - a press on a SurfaceView that is Z-ordered on top and shows a SurfacePackage goes to the embedded window, the whole
 *    gesture, in its coordinates (a SurfaceView below the window gets nothing: the host window covers it, as InputDispatcher);
 *  - such a press gives a focusable embedded window the focus, a press elsewhere in the host takes it back
 *    (EmbeddedWindow.handleTapOutsideFocusInsideSelf/OutsideSelf);
 *  - grantEmbeddedWindowFocus (SurfaceView.requestEmbeddedFocus) moves the host window's focus to the embedded window
 *    (InputWindowHandle.setFocusTransferTarget): the host loses window focus, the embedded window gets it and the keys.
 * Not routed: hover (stays with the host window) and a SurfaceView below the window whose host leaves a touchable hole
 * (AttachedSurfaceControl.setTouchableRegion).
 * The process that embeds (grantInputChannel) answers for its window through a target binder. The host reaches it through
 * the SurfacePackage it holds: IAccessibilityEmbeddedConnection.associateEmbeddedHierarchy (what SurfaceView calls for
 * accessibility, with the same arguments) returns the embedded ViewRootImpl's leash token, which is that target here. A
 * registry by token in the broker does not work: a binder handed on through a third process arrives there as a new
 * object each time (observed: two lookups with one binder found two different ones), so it cannot be compared.
 */
final class Embedded {
    private Embedded() {}

    private static final int MOTION = IBinder.FIRST_CALL_TRANSACTION, KEY = IBinder.FIRST_CALL_TRANSACTION + 1,
            FOCUS = IBinder.FIRST_CALL_TRANSACTION + 2, FOCUSABLE = IBinder.FIRST_CALL_TRANSACTION + 3;

    /** An embedded window of this process: its window (the WindowlessWindowManager's ViewRootImpl) and its target. */
    private static final class Window {
        final IWindow client; final boolean focusable;
        final Binder target = new Binder() {
            @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
                if (code == FOCUSABLE) { r.writeInt(focusable ? 1 : 0); return true; }
                if (code < MOTION || code > FOCUS) return super.onTransact(code, d, r, f);
                ViewRootImpl v;
                synchronized (OWN) { v = OWN.get(client.asBinder()) == Window.this ? WindowLayer.vriOf(client) : null; }
                boolean done = v != null;
                if (done && code == FOCUS) v.windowFocusChanged(d.readInt() != 0);
                else if (done) v.dispatchInputEvent(code == MOTION ? MotionEvent.CREATOR.createFromParcel(d) : KeyEvent.CREATOR.createFromParcel(d));
                if (r != null) r.writeInt(done ? 1 : 0);
                return true;
            }
        };
        Window(IWindow c, int flags) { client = c; focusable = (flags & LayoutParams.FLAG_NOT_FOCUSABLE) == 0; }
    }
    private static final Map<IBinder, Window> OWN = new HashMap<>();   // by the IWindow

    /** grantInputChannel: the window's target becomes its ViewRootImpl's leash token (the window is new: nothing has the
     *  token yet; accessibility uses it only as an identity). */
    static void granted(IWindow client, int flags) {
        ViewRootImpl v = WindowLayer.vriOf(client);
        if (v == null) return;
        Window w = new Window(client, flags);
        try { LEASH.set(v, w.target); }
        catch (ReflectiveOperationException e) { A3.log("EMBED leash token: " + e); return; }
        synchronized (OWN) { OWN.put(client.asBinder(), w); }
    }
    /** IWindowSession.remove of an embedded window: its target delivers nothing from now on */
    static void removed(IBinder client) { synchronized (OWN) { OWN.remove(client); } }
    private static final java.lang.reflect.Field LEASH = field(ViewRootImpl.class, "mLeashToken");
    private static java.lang.reflect.Field field(Class<?> c, String name) {
        try { java.lang.reflect.Field f = c.getDeclaredField(name); f.setAccessible(true); return f; }
        catch (NoSuchFieldException e) { throw new RuntimeException(e); }
    }

    /** An embedded window as the host sees it: its target and whether a press may focus it. */
    static final class Target {
        final IBinder binder; final boolean focusable;
        Target(IBinder b, boolean f) { binder = b; focusable = f; }
    }
    /** The target of the package shown by SurfaceView sv of host window w (SurfaceView.initEmbeddedHierarchyForAccessibility). */
    private static Target find(WindowLayer.Wnd w, SurfaceView sv) {
        SurfaceControlViewHost.SurfacePackage p = packageOf(sv);
        if (p == null || p.getAccessibilityEmbeddedConnection() == null) return null;
        try {
            IBinder t = p.getAccessibilityEmbeddedConnection().associateEmbeddedHierarchy((IBinder) LEASH.get(w.vri), sv.getAccessibilityViewId());
            if (t == null) return null;
            Parcel d = Parcel.obtain(), r = Parcel.obtain();
            try { return t.transact(FOCUSABLE, d, r, 0) ? new Target(t, r.readInt() != 0) : null; }   // false: not a window of this layer
            finally { d.recycle(); r.recycle(); }
        } catch (RemoteException | ReflectiveOperationException e) { return null; }
    }
    private static boolean call(Target t, int code, InputEvent e, boolean has) {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            if (e != null) e.writeToParcel(d, 0); else d.writeInt(has ? 1 : 0);
            t.binder.transact(code, d, r, 0);
            return r.readInt() != 0;
        } catch (RemoteException x) { return false; }   // its process is gone
        finally { d.recycle(); r.recycle(); }
    }

    // ---------------------------------------------------------------- host side (main thread)
    /** IWindowSession.grantEmbeddedWindowFocus, as WindowManagerService.grantEmbeddedWindowFocus: the host window's focus
     *  goes to (or comes back from) the embedded window of the token. Without the calling window (a host that is itself
     *  embedded: WindowlessWindowManager) nothing changes here. */
    static void grantFocus(IWindow window, InputTransferToken token, boolean grant) {
        WindowLayer.Wnd host = window == null ? null : WindowLayer.byClient.get(window.asBinder());
        if (host == null) { A3.log("EMBED focus: host window not found"); return; }
        SurfaceView[] sv = new SurfaceView[1];
        if (host.vri.getView() != null) shows(host.vri.getView(), token, sv);
        Target t = sv[0] == null ? null : find(host, sv[0]);
        if (t == null) { A3.log("EMBED focus: embedded window not found"); return; }
        if (grant) transfer(host, t);
        else if (host.focusTo != null && host.focusTo.binder == t.binder) transfer(host, null);
    }
    /** setFocusTransferTarget on the host: who of the two has the window focus while the host is the focused window */
    static void transfer(WindowLayer.Wnd host, Target to) {
        Target old = host.focusTo;
        if (old == to || (old != null && to != null && old.binder == to.binder)) return;
        boolean active = WindowLayer.focused == host;
        if (active) focus(host, false);
        host.focusTo = to;
        A3.log("EMBED focus " + (to != null ? "to the embedded window" : "back to the host") + " of " + host.name());
        if (active) focus(host, true);
    }
    /** The window focus of the host window, given to whom it goes (the embedded window it is transferred to, or itself). */
    static void focus(WindowLayer.Wnd host, boolean has) {
        Target t = host.focusTo;
        if (t != null && call(t, FOCUS, null, has)) return;
        if (t != null) host.focusTo = null;   // the embedded window is gone: the host has the focus again
        host.vri.windowFocusChanged(has);
    }
    /** A key for the focused host window: false if it is the host's own. */
    static boolean key(WindowLayer.Wnd host, KeyEvent e) {
        Target t = host.focusTo;
        if (t == null) return false;
        if (call(t, KEY, e, false)) return true;
        host.focusTo = null;
        host.vri.windowFocusChanged(true);
        return false;
    }

    private static Target gesture;      // where the pointer's gesture goes (down to up)
    private static float gestureX, gestureY;
    /** A pointer event for host window w (its coordinates): false if it is w's own. */
    static boolean pointer(WindowLayer.Wnd w, MotionEvent ev) {
        int a = ev.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            float[] at = new float[2];
            gesture = at(w, ev.getX(), ev.getY(), at);
            gestureX = at[0]; gestureY = at[1];
            if (gesture != null && gesture.focusable) transfer(w, gesture);   // handleTapOutsideFocusInsideSelf
            else if (gesture == null && w.focusTo != null) transfer(w, null);   // ... OutsideSelf
        }
        Target t = gesture;
        float ox = gestureX, oy = gestureY;
        if (a == MotionEvent.ACTION_SCROLL) {
            float[] at = new float[2];
            t = at(w, ev.getX(), ev.getY(), at); ox = at[0]; oy = at[1];
        } else if (a == MotionEvent.ACTION_HOVER_ENTER || a == MotionEvent.ACTION_HOVER_MOVE || a == MotionEvent.ACTION_HOVER_EXIT) t = null;
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) gesture = null;
        if (t == null) return false;
        MotionEvent e = MotionEvent.obtain(ev);
        e.offsetLocation(-ox, -oy);
        if (!call(t, MOTION, e, false) && t == gesture) gesture = null;
        e.recycle();
        return true;
    }
    /** The embedded window under x, y of window w: the last drawn SurfaceView on top with a SurfacePackage there; at: its origin. */
    private static Target at(WindowLayer.Wnd w, float x, float y, float[] at) {
        View root = w.vri == null ? null : w.vri.getView();
        SurfaceView[] hit = new SurfaceView[1];
        if (root != null) under(root, x, y, hit);
        if (hit[0] == null) return null;
        int[] loc = new int[2];
        hit[0].getLocationInWindow(loc);
        at[0] = loc[0]; at[1] = loc[1];
        return find(w, hit[0]);
    }
    /** The SurfaceView that shows the SurfacePackage of the token (SurfaceView.requestEmbeddedFocus gives it). */
    private static void shows(View v, InputTransferToken token, SurfaceView[] found) {
        if (v instanceof SurfaceView) {
            SurfaceControlViewHost.SurfacePackage p = packageOf((SurfaceView) v);
            if (p != null && token != null && token.equals(p.getInputTransferToken())) found[0] = (SurfaceView) v;
        } else if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) shows(g.getChildAt(i), token, found);
        }
    }
    private static void under(View v, float x, float y, SurfaceView[] hit) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof SurfaceView) {
            SurfaceView s = (SurfaceView) v;
            int[] loc = new int[2];
            s.getLocationInWindow(loc);
            if (s.isZOrderedOnTop() && x >= loc[0] && y >= loc[1] && x < loc[0] + s.getWidth() && y < loc[1] + s.getHeight() && packageOf(s) != null) hit[0] = s;
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) under(g.getChildAt(i), x, y, hit);
        }
    }
    private static SurfaceControlViewHost.SurfacePackage packageOf(SurfaceView s) {
        try {
            java.lang.reflect.Field f = SurfaceView.class.getDeclaredField("mSurfacePackage");
            f.setAccessible(true);
            return (SurfaceControlViewHost.SurfacePackage) f.get(s);
        } catch (ReflectiveOperationException e) { return null; }
    }
}
