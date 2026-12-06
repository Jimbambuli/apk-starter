package ahl;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.view.IWindow;
import android.view.IWindowSession;
import android.view.InputEvent;
import android.view.View;
import android.view.ViewRootImpl;
import android.view.WindowManager.LayoutParams;
import android.view.WindowManagerGlobal;
import android.view.WindowRelayoutResult;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Windows of the system code in the broker: AutoFillUI's dropdown (FillUi, with the token of the app window it belongs to),
 * its save and fill dialogs (SaveUi, DialogFillUi). On Android system_server adds them and SurfaceFlinger composes them
 * over the app. The broker has no surfaces and the desktop places no client's surface relative to another's, so here the
 * broker's ViewRootImpls (WindowManagerGlobal with this IWindowSession: openSession of the broker's "window", ahl.Local)
 * are laid out as WindowManagerService would, drawn in software into a picture, and the window layer of the app shows it
 * over that app window (BrokerWindows.SYSTEM_WINDOW to the window's process, java/src/ahl/SystemPopups) and sends the
 * touches and keys on it back (Input). A window without a token (a dialog) belongs to the app window that showed the last
 * one, else to the newest visible window.
 */
final class SystemWindows {
    private SystemWindows() {}
    static final int SYSTEM_WINDOW = IBinder.FIRST_CALL_TRANSACTION + 7;   // the window layer's OPS (BrokerWindows)
    private static final int SHOW = 1, REMOVE = 0;

    private static final class Wnd {
        final int id; final IWindow client; final LayoutParams attrs = new LayoutParams(); ViewRootImpl vri;
        Windows.W parent; int w, h; boolean visible, listening; Input input; android.view.InputChannel channel;
        Wnd(int id, IWindow client) { this.id = id; this.client = client; }
    }
    private static final Map<IBinder, Wnd> ALL = new ConcurrentHashMap<>();
    private static int nextId = 1;
    private static Windows.W lastParent;
    static IWindowSession session;

    /** c, for a service whose windows are system windows (AutofillManagerService): after init */
    static android.content.Context ready(android.content.Context c) {
        try { init(); } catch (Exception e) { throw new RuntimeException(e); }
        return c;
    }
    /** Before the first window: fonts (the map apps get, FontMap), software drawing (no GPU in the broker) and frames by
     *  time instead of vsync (no display connection); the session the broker's WindowManagerGlobal opens. */
    private static synchronized void init() throws Exception {
        if (session != null) return;
        android.os.SharedMemory map = FontMap.get();
        if (map != null) android.graphics.Typeface.setSystemFontMap(map); else android.graphics.Typeface.loadPreinstalledSystemFontMap();
        android.view.ThreadedRenderer.sRendererEnabled = false;
        android.os.SystemProperties.set("debug.choreographer.vsync", "false");
        // the system's configuration with its display's bounds, as WindowManagerService gives it to system_server: the window
        // metrics the system code sizes its windows by (FillUi: at most 80 % of them)
        android.content.res.Configuration c = new android.content.res.Configuration(android.app.ResourcesManager.getInstance().getConfiguration());
        android.view.DisplayInfo d = Local.displayInfo();
        Rect bounds = new Rect(0, 0, d.logicalWidth, d.logicalHeight);
        c.windowConfiguration.setBounds(bounds); c.windowConfiguration.setAppBounds(bounds); c.windowConfiguration.setMaxBounds(bounds);
        c.densityDpi = d.logicalDensityDpi;   // the apps' (Am.config): what the system draws for them is as big as their own views
        android.app.ResourcesManager.getInstance().applyConfigurationToResources(c, null);
        final Binder b = new Binder();
        session = (IWindowSession) java.lang.reflect.Proxy.newProxyInstance(SystemWindows.class.getClassLoader(), new Class<?>[] {IWindowSession.class}, (o, m, a) -> {
            switch (m.getName()) {
                case "asBinder": return b;
                case "addToDisplay": case "addToDisplayAsUser": case "addToDisplayWithoutInputChannel": return add(a);
                case "relayout": return relayout((IWindow) a[0], (LayoutParams) a[1], (Integer) a[2], (Integer) a[3], (Integer) a[4], (WindowRelayoutResult) a[8]);
                case "relayoutAsync": relayout((IWindow) a[0], (LayoutParams) a[1], (Integer) a[2], (Integer) a[3], (Integer) a[4], null); return null;
                case "remove": remove((IBinder) a[0]); return null;
            }
            Class<?> r = m.getReturnType();   // the rest as for a window without a surface: nothing to do
            return r == boolean.class ? (Object) false : r == int.class ? (Object) 0 : r == long.class ? (Object) 0L : r == float.class ? (Object) 0f : null;
        });
    }

    private static int add(Object[] a) {
        IWindow c = null; LayoutParams attrs = null; android.view.InputChannel in = null;
        for (Object o : a) {
            if (o instanceof IWindow) c = (IWindow) o;
            else if (o instanceof LayoutParams) attrs = (LayoutParams) o;
            else if (o instanceof android.view.InputChannel) in = (android.view.InputChannel) o;
        }
        Windows.W parent = parent(attrs.token);
        if (parent == null) { D.log("broker: system window \"" + attrs.getTitle() + "\": no app window for it"); return WindowManagerGlobal.ADD_BAD_APP_TOKEN; }
        Wnd w;
        synchronized (SystemWindows.class) { w = new Wnd(nextId++, c); lastParent = parent; }
        w.attrs.copyFrom(attrs); w.parent = parent; w.vri = vriOf(c); w.input = new Input(w);
        if (in != null) {   // ViewRootImpl's receiver needs a channel; the events come through Input (the other end stays unused)
            android.view.InputChannel[] pair = android.view.InputChannel.openInputChannelPair(String.valueOf(attrs.getTitle()));
            pair[1].copyTo(in);
            pair[1].dispose();
            w.channel = pair[0];
        }
        ALL.put(c.asBinder(), w);
        fitTo(w);
        D.log("broker: system window " + w.id + " \"" + attrs.getTitle() + "\" over uid " + parent.uid + " window \"" + parent.title + "\"");
        return WindowManagerGlobal.ADD_OKAY | WindowManagerGlobal.ADD_FLAG_APP_VISIBLE;   // its token (the app's window) is visible
    }

    /** the app window the token names (a sub-window's token is its parent's client), else the one of the last system window */
    private static Windows.W parent(IBinder token) {
        synchronized (Windows.ALL) {
            if (token != null) return Windows.ALL.get(token);
            if (lastParent != null && Windows.ALL.get(lastParent.client) == lastParent && lastParent.visible) return lastParent;
            Windows.W newest = null;
            for (Windows.W x : Windows.ALL.values()) if (x.visible && x.ops != null) newest = x;
            return newest;
        }
    }

    /** The app window is the display of the system UI shown in it: the metrics of the window's resources (the autofill
     *  session's display context) are its size, so a dialog sized by the screen (SaveUi's BottomSheetLayout) fits into it.
     *  That context serves only the session's windows, all of them shown in this app. */
    @SuppressWarnings("deprecation")
    private static void fitTo(Wnd w) {
        View v = w.vri != null ? w.vri.getView() : null;
        int pw = w.parent.frame.width(), ph = w.parent.frame.height();
        if (v == null || pw <= 0 || ph <= 0) return;
        android.content.res.Resources r = v.getContext().getResources();
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        dm.setTo(r.getDisplayMetrics());
        if (dm.widthPixels == pw && dm.heightPixels == ph) return;
        dm.widthPixels = pw; dm.heightPixels = ph;
        android.content.res.Configuration c = new android.content.res.Configuration(r.getConfiguration());
        c.screenWidthDp = Math.round(pw / dm.density); c.screenHeightDp = Math.round(ph / dm.density);
        c.smallestScreenWidthDp = Math.min(c.screenWidthDp, c.screenHeightDp);
        Rect bounds = new Rect(0, 0, pw, ph);
        c.windowConfiguration.setBounds(bounds); c.windowConfiguration.setAppBounds(bounds); c.windowConfiguration.setMaxBounds(bounds);
        r.updateConfiguration(c, dm);
        // ResourcesImpl takes the pixel size from the display again (the desktop's output): the live metrics get the window's
        r.getDisplayMetrics().widthPixels = pw; r.getDisplayMetrics().heightPixels = ph;
    }

    /** WindowManagerService.relayoutWindow for a window without a surface: the frame of the requested size */
    private static int relayout(IWindow c, LayoutParams attrs, int rw, int rh, int vis, WindowRelayoutResult out) {
        Wnd w = ALL.get(c.asBinder());
        if (w == null) return 0;
        if (attrs != null) w.attrs.copyFrom(attrs);
        // the app window is its display: a dialog (SaveUi's bottom sheet) as wide as it at most, not as the desktop's output
        fitTo(w);
        int pw = w.parent.frame.width(), ph = w.parent.frame.height();
        if (pw > 0 && ph > 0) {
            if (w.attrs.width == LayoutParams.MATCH_PARENT || rw > pw) rw = pw;
            if (w.attrs.height == LayoutParams.MATCH_PARENT || rh > ph) rh = ph;
        }
        w.w = Math.max(rw, 1); w.h = Math.max(rh, 1);
        w.visible = vis == View.VISIBLE;
        if (out != null) {
            Rect f = new Rect(0, 0, w.w, w.h);
            out.frames.frame.set(f); out.frames.displayFrame.set(f); out.frames.parentFrame.set(f);
            android.content.res.Configuration cfg = Broker.context.getResources().getConfiguration();
            out.mergedConfiguration.setConfiguration(cfg, cfg);
        }
        if (!w.listening && w.vri != null && w.vri.getView() != null) {   // each traversal ends in a picture
            w.listening = true;
            w.vri.getView().getViewTreeObserver().addOnPreDrawListener(() -> { w.vri.getView().post(() -> draw(w)); return true; });
        }
        if (!w.visible) send(w, REMOVE, null);
        D.log("broker: system window " + w.id + " " + w.w + "x" + w.h + (w.visible ? "" : " hidden") + " (requested " + rw + "x" + rh + ")");
        return 0;
    }

    /** the window's views in software, as they are now, to the app */
    private static void draw(Wnd w) {
        View v = w.vri != null ? w.vri.getView() : null;
        if (v == null || !w.visible || ALL.get(w.client.asBinder()) != w || v.getWidth() <= 0 || v.getHeight() <= 0) return;
        Bitmap b = Bitmap.createBitmap(v.getWidth(), v.getHeight(), Bitmap.Config.ARGB_8888);
        v.draw(new android.graphics.Canvas(b));
        send(w, SHOW, b);
    }

    private static void send(Wnd w, int op, Bitmap b) {
        Parcel d = Parcel.obtain(w.parent.ops);   // for its connection (RPC)
        try {
            d.writeInt(w.id); d.writeInt(op);
            if (op == SHOW) {
                d.writeStrongBinder(w.parent.client);
                w.attrs.writeToParcel(d, 0);
                b.writeToParcel(d, 0);
                d.writeStrongBinder(w.input);
            }
            w.parent.ops.transact(SYSTEM_WINDOW, d, null, IBinder.FLAG_ONEWAY);
        } catch (android.os.RemoteException | RuntimeException e) {
            D.log("broker: system window " + w.id + ": " + e);
        } finally {
            d.recycle();
        }
    }

    private static void remove(IBinder client) {
        Wnd w = ALL.remove(client);
        if (w != null) {
            send(w, REMOVE, null);
            if (w.channel != null) w.channel.dispose();
            D.log("broker: system window " + w.id + " removed");
        }
    }

    /** the touches and keys the app got on the picture, in the window's coordinates, into its ViewRootImpl */
    private static final class Input extends Binder {
        final Wnd w;
        Input(Wnd w) { this.w = w; }
        @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) throws android.os.RemoteException {
            if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, d, r, f);
            if (Binder.getCallingUid() != w.parent.uid) return true;   // only the app it is shown in
            InputEvent e = d.readParcelable(InputEvent.class.getClassLoader(), InputEvent.class);
            if (e != null && w.vri != null && ALL.get(w.client.asBinder()) == w) w.vri.dispatchInputEvent(e);
            return true;
        }
    }

    private static ViewRootImpl vriOf(IWindow c) {
        try {
            java.lang.reflect.Field f = c.getClass().getDeclaredField("mViewAncestor"); f.setAccessible(true);
            return (ViewRootImpl) ((java.lang.ref.WeakReference<?>) f.get(c)).get();
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }
}
