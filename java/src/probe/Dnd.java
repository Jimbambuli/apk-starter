package probe;

import android.content.ClipData;
import android.content.ClipDescription;
import android.view.DragEvent;
import android.view.IWindow;
import java.util.ArrayList;

/**
 * Drag and drop from the desktop into the app's windows (W10), as DragState does it for a global drag on Android: the desktop
 * (wl_data_device) says where the drag is; ACTION_DRAG_STARTED goes to the process' visible windows when the drag enters
 * one of them, ACTION_DRAG_LOCATION to the window under the pointer (ViewRootImpl makes ENTERED/EXITED for its views from
 * these), ACTION_DRAG_EXITED to the window it leaves, ACTION_DROP with the ClipData to the one it is dropped on; that window's
 * reportDropResult ends the drag (ACTION_DRAG_ENDED to all started windows) and tells the desktop (wl_data_offer.finish).
 * Text only: the offer's text comes as a ClipData item (no URIs, so no grants: DragEvent without IDragAndDropPermissions).
 */
final class Dnd {
    static ArrayList<WindowLayer.Wnd> started = new ArrayList<>();   // windows that got ACTION_DRAG_STARTED
    static WindowLayer.Wnd target;      // window under the pointer
    static WindowLayer.Wnd dropped;     // window the drop went to, until its reportDropResult
    static ClipDescription desc;
    static Runnable leaving;            // the drag left a surface of ours: it ends, unless it enters another one right away

    /** wl_data_device: 0 enter (mime: the offer's text type, null: none), 1 motion, 2 leave, 3 drop; id: the surface, x, y: its points. */
    static void event(int type, int id, float x, float y, String mime) {
        if (type == 0 && leaving != null) {   // from one of our surfaces to another (leave, enter in one go): the same drag goes on
            WindowLayer.main.removeCallbacks(leaving); leaving = null;
            if (mime != null && desc != null) type = 1;
        }
        if (type == 0) {
            if (mime == null) { A3.log("DND enter without text: not offered to the app"); return; }
            desc = new ClipDescription("", new String[] {ClipDescription.MIMETYPE_TEXT_PLAIN});
            started.clear(); target = null;
            for (WindowLayer.Wnd w : WindowLayer.byId.values())
                if (w.visible && w.client != null && !started.contains(w)) { started.add(w); send(w, DragEvent.ACTION_DRAG_STARTED, 0, 0, null, false); }
            A3.log("DND enter (" + mime + "): started in " + started.size() + " window(s)");
        }
        if (desc == null) return;
        float[] p = new float[2];
        WindowLayer.Wnd w = type == 2 ? null : WindowLayer.at(id, x, y, p);
        if (type == 2 || w != target) {
            if (target != null) send(target, DragEvent.ACTION_DRAG_EXITED, 0, 0, null, false);
            target = w;
        }
        if (type == 2) { leaving = () -> { leaving = null; A3.log("DND leave"); end(false); }; WindowLayer.main.post(leaving); return; }
        if (w == null) return;
        if (type == 0 || type == 1) send(w, DragEvent.ACTION_DRAG_LOCATION, p[0], p[1], null, false);
        if (type == 3) {
            String text = Win.nDragText();
            A3.log("DND drop on " + w.name() + " at " + Math.round(p[0]) + "," + Math.round(p[1]) + ": " + (text == null ? "no text" : text.length() + " chars"));
            if (text == null) { Win.nDragFinish(false); end(false); return; }
            dropped = w;
            send(w, DragEvent.ACTION_DROP, p[0], p[1], ClipData.newPlainText("", text), false);
        }
    }

    /** IWindowSession.reportDropResult: the window that got the drop says whether it took it (ViewRootImpl after ACTION_DROP). */
    static void result(IWindow client, boolean consumed) {
        if (dropped == null || dropped.client.asBinder() != client.asBinder()) return;
        A3.log("DND drop " + (consumed ? "taken" : "not taken") + " by " + dropped.name());
        dropped = null;
        Win.nDragFinish(consumed);
        end(consumed);
    }

    static void end(boolean result) {
        for (WindowLayer.Wnd w : started) send(w, DragEvent.ACTION_DRAG_ENDED, 0, 0, null, result);
        started.clear(); target = null; desc = null;
    }

    static void send(WindowLayer.Wnd w, int action, float x, float y, ClipData data, boolean result) {
        DragEvent e = DragEvent.obtain(action, x, y, 0, 0, android.view.Display.DEFAULT_DISPLAY, 0, null,
                action == DragEvent.ACTION_DRAG_ENDED ? null : desc, data, null, null, result);
        try { w.client.dispatchDragEvent(e); } catch (android.os.RemoteException ex) { /* its window is gone */ }
    }
}
