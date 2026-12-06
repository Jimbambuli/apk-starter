package ahl;

import android.graphics.Bitmap;
import android.os.IBinder;
import android.os.Parcel;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;
import java.util.HashMap;
import java.util.Map;

/**
 * Windows of the system code in the broker that belong over a window of this app (BrokerWindows.SYSTEM_WINDOW; the broker's
 * ahl.SystemWindows): autofill's dropdown, its save and fill dialogs. On Android system_server adds them with the app
 * window's token and SurfaceFlinger puts them over it; the desktop places no client's surface relative to another's, so
 * the broker draws them and this process shows the picture as a panel of its window (the parent: the window whose client
 * the token names), where the broker's layout parameters put it. Touches and keys on it go back to the broker's window.
 */
final class SystemPopups {
    private SystemPopups() {}
    static final int SHOW = 1, REMOVE = 0;
    /** the broker window's input (ahl.SystemWindows.Input) */
    static final int INPUT = IBinder.FIRST_CALL_TRANSACTION;

    private static final class Shown { View view; IBinder input; }
    private static final Map<Integer, Shown> SHOWN = new HashMap<>();

    /** SYSTEM_WINDOW: id, SHOW (parent client, layout parameters, picture, input) or REMOVE */
    static void transact(Parcel d) {
        int id = d.readInt(), op = d.readInt();
        if (op == REMOVE) { WindowLayer.main.post(() -> remove(id)); return; }
        IBinder parent = d.readStrongBinder();
        LayoutParams p = LayoutParams.CREATOR.createFromParcel(d);
        Bitmap b = Bitmap.CREATOR.createFromParcel(d);
        IBinder input = d.readStrongBinder();
        WindowLayer.main.post(() -> show(id, parent, p, b, input));
    }

    private static void show(int id, IBinder parent, LayoutParams from, Bitmap b, IBinder input) {
        WindowLayer.Wnd w = WindowLayer.byClient.get(parent);
        if (w == null || w.vri == null || w.vri.getView() == null) { A3.log("WIN system window " + id + ": its window is gone"); return; }
        LayoutParams p = new LayoutParams();
        p.copyFrom(from);
        // a panel of the app's window (a sub-window: its frame is relative to the parent's), as big as the picture
        if (!WindowLayer.isSub(p.type)) p.type = LayoutParams.TYPE_APPLICATION_PANEL;   // AutofillPopupWindow's own: ABOVE_SUB_PANEL
        p.token = parent;
        p.width = b.getWidth(); p.height = b.getHeight();
        p.format = android.graphics.PixelFormat.TRANSLUCENT;
        p.setTitle("system " + from.getTitle());
        Shown s = SHOWN.get(id);
        WindowManager wm = w.vri.getView().getContext().getSystemService(WindowManager.class);
        if (s == null) {
            s = new Shown();
            Shown me = s;
            s.view = new View(w.vri.getView().getContext()) {
                @Override public boolean onTouchEvent(MotionEvent e) { send(me, e); return true; }
                @Override public boolean dispatchKeyEvent(KeyEvent e) { send(me, e); return true; }
            };
            s.view.setBackground(new android.graphics.drawable.BitmapDrawable(s.view.getResources(), b));
            s.input = input;
            SHOWN.put(id, s);
            wm.addView(s.view, p);
            float dp = s.view.getResources().getDisplayMetrics().density;
            A3.log("WIN system window " + id + " \"" + from.getTitle() + "\" " + p.width + "x" + p.height + " at " + p.x + "," + p.y
                    + " center dp " + Math.round((p.x + p.width / 2f) / dp) + " " + Math.round((p.y + p.height / 2f) / dp));
            View v = s.view;
            v.post(() -> {   // where its gravity put it: its frame in the parent window's, dp
                WindowLayer.Wnd self = null;
                for (WindowLayer.Wnd x : WindowLayer.byClient.values()) if (x.vri == v.getViewRootImpl()) self = x;
                if (self == null) return;
                int[] at = {self.frame.left - w.frame.left, self.frame.top - w.frame.top};
                A3.log("WIN system window " + id + " frame dp " + Math.round(at[0] / dp) + " " + Math.round(at[1] / dp) + " "
                        + Math.round((at[0] + v.getWidth()) / dp) + " " + Math.round((at[1] + v.getHeight()) / dp));
            });
        } else {
            s.input = input;
            s.view.setBackground(new android.graphics.drawable.BitmapDrawable(s.view.getResources(), b));
            wm.updateViewLayout(s.view, p);
        }
    }

    private static void remove(int id) {
        Shown s = SHOWN.remove(id);
        if (s != null && s.view.isAttachedToWindow()) s.view.getContext().getSystemService(WindowManager.class).removeViewImmediate(s.view);
    }

    /** the event, in the window's coordinates, to the broker's window (oneway) */
    private static void send(Shown s, InputEvent e) {
        Parcel d = Parcel.obtain(s.input);   // for its connection (RPC)
        try {
            d.writeParcelable(e, 0);
            s.input.transact(INPUT, d, null, IBinder.FLAG_ONEWAY);
        } catch (android.os.RemoteException x) {
            A3.log("WIN system window input: " + x);
        } finally {
            d.recycle();
        }
    }
}
