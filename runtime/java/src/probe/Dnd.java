package probe;

import android.content.ClipData;
import android.content.ClipDescription;
import android.os.IBinder;
import android.view.DragEvent;
import android.view.IWindow;
import android.view.View;
import java.util.ArrayList;

/**
 * Drag and drop (W10), as DragState does it on Android, with the desktop (wl_data_device) saying where the drag is.
 * Into the app: ACTION_DRAG_STARTED goes to the valid targets when the drag enters one of our surfaces, ACTION_DRAG_LOCATION
 * to the window under the pointer (ViewRootImpl makes ENTERED/EXITED for its views from these), ACTION_DRAG_EXITED to the
 * window it leaves, ACTION_DROP with the ClipData to the one it is dropped on; that window's reportDropResult ends the drag
 * (ACTION_DRAG_ENDED to all started windows) and tells the source (wl_data_offer.finish).
 * From another client: text as a ClipData item; files (text/uri-list) as content URIs the broker gives for what the
 * desktop offered (its proxy reads the offer along, BrokerWindows.drop), with an IDragAndDropPermissions that grants read
 * access on take (Activity.requestDragAndDropPermissions), as DragState does for a global drag with
 * DRAG_FLAG_GLOBAL_URI_READ; valid targets are the process' visible windows (a global drag).
 * From the app (View.startDragAndDrop -> IWindowSession.performDrag): a Wayland drag of our own from the window's surface
 * (the press that holds the implicit grab), as InputDispatcher transfers the touch: the window's gesture ends with
 * ACTION_CANCEL. Without DRAG_FLAG_GLOBAL the only valid target is the source window and the desktop is offered only a type
 * of ours (no other client takes it); with it, other windows of the process are targets and other clients get the first
 * text item. Dropped on us, the target gets the source's ClipData itself. The drag shadow (the SurfaceControl the app drew
 * it into) is the drag's icon, its touch point under the pointer, as DragState shows it on its own layer.
 */
final class Dnd {
    static final class Local { WindowLayer.Wnd src; ClipData data; ClipDescription desc; boolean global; int icon; final IBinder token = new android.os.Binder(); }
    static Local local;                 // our own drag, from performDrag until it ends
    static ArrayList<WindowLayer.Wnd> started = new ArrayList<>();   // windows that got ACTION_DRAG_STARTED
    static WindowLayer.Wnd target;      // window under the pointer
    static WindowLayer.Wnd dropped;     // window the drop went to, until its reportDropResult
    static ClipDescription desc;
    static Runnable leaving;            // the drag left a surface of ours: it ends, unless it enters another one right away

    /** IWindowSession.performDrag: the token of the drag, null if none starts. */
    static IBinder perform(IWindow window, int flags, android.view.SurfaceControl shadow, float thumbX, float thumbY, ClipData data) {
        WindowLayer.Wnd w = WindowLayer.byClient.get(window.asBinder());
        if (w == null || local != null || desc != null) return null;
        Local l = new Local();
        l.src = w; l.data = data; l.desc = data != null ? data.getDescription() : null;
        l.global = (flags & (View.DRAG_FLAG_GLOBAL | View.DRAG_FLAG_GLOBAL_SAME_APPLICATION)) != 0;
        CharSequence text = l.global && data != null && data.getItemCount() > 0 ? data.getItemAt(0).getText() : null;
        float s = w.task.scale120 / 120f;
        int icon = shadow != null && shadow.isValid() ? WindowLayer.nextId++ : 0;
        if (!Win.nStartDrag(w.id, text != null ? text.toString() : null, icon, Math.round(thumbX / s), Math.round(thumbY / s))) return null;
        if (icon != 0 && Gpu.bind(shadow, icon, w.task.scale120)) { l.icon = icon; A3.log("DND drag icon " + icon + " (the shadow), touch point " + Math.round(thumbX) + "," + Math.round(thumbY)); }
        else if (icon != 0) Win.nDestroy(icon);
        local = l;
        WindowLayer.cancelGesture(w);
        A3.log("DND drag from " + w.name() + (l.global ? " (global, text " + (text != null ? "offered)" : "not offered)") : " (within its window)"));
        return l.token;
    }

    /** Files: a URI list, or the key of the desktop's FileTransfer portal (as a sandboxed app takes them: wlwin prefers it). */
    static boolean files(String mime) { return mime.equals(ClipDescription.MIMETYPE_TEXT_URILIST) || mime.equals("application/vnd.portal.filetransfer"); }

    static boolean valid(WindowLayer.Wnd w) { return local == null || local.global || w == local.src; }

    /** wl_data_device: 0 enter (mime: the offer's type we take, null: none), 1 motion, 2 leave, 3 drop; id: the surface, x, y: its points. */
    static void event(int type, int id, float x, float y, String mime) {
        if (type == 0 && leaving != null) {   // from one of our surfaces to another (leave, enter in one go): the same drag goes on
            WindowLayer.main.removeCallbacks(leaving); leaving = null;
            if (mime != null && desc != null) type = 1;
        }
        if (type == 0 && local != null && desc != null) type = 1;   // our own drag back over us
        if (type == 0) {
            if (mime == null) { A3.log("DND enter without text: not offered to the app"); return; }
            desc = local != null ? local.desc : new ClipDescription("", new String[] {
                    files(mime) ? ClipDescription.MIMETYPE_TEXT_URILIST : ClipDescription.MIMETYPE_TEXT_PLAIN});
            started.clear(); target = null;
            for (WindowLayer.Wnd w : WindowLayer.byId.values())
                if (w.visible && w.client != null && valid(w) && !started.contains(w)) { started.add(w); send(w, DragEvent.ACTION_DRAG_STARTED, 0, 0, null, false); }
            A3.log("DND enter (" + mime + "): started in " + started.size() + " window(s)");
        }
        if (desc == null) return;
        float[] p = new float[2];
        WindowLayer.Wnd w = type == 2 ? null : WindowLayer.at(id, x, y, p);
        if (w != null && !started.contains(w)) w = null;   // not a valid target (another window of a drag within its window)
        if (type == 2 || w != target) {
            if (target != null) send(target, DragEvent.ACTION_DRAG_EXITED, 0, 0, null, false);
            target = w;
        }
        if (type == 2) {
            if (local == null) { leaving = () -> { leaving = null; A3.log("DND leave"); end(false); }; WindowLayer.main.post(leaving); }
            return;   // our own drag ends when its source hears so (sourceEnded)
        }
        if (type == 3 && w == null) { Win.nDragFinish(false); if (local == null) end(false); return; }
        if (w == null) return;
        if (type == 0 || type == 1) send(w, DragEvent.ACTION_DRAG_LOCATION, p[0], p[1], null, false);
        if (type == 3) {
            ClipData data;
            com.android.internal.view.IDragAndDropPermissions perms = null;
            if (local != null) data = local.data;
            else {
                String text = Win.nDragText();
                if (text == null) { A3.log("DND drop on " + w.name() + ": no text"); Win.nDragFinish(false); end(false); return; }
                if (desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_URILIST)) {   // files: what the broker read along
                    Object[] f = BrokerWindows.drop();
                    if (f[0] == null) { A3.log("DND drop on " + w.name() + ": no file the broker gives"); Win.nDragFinish(false); end(false); return; }
                    data = (ClipData) f[0]; perms = (com.android.internal.view.IDragAndDropPermissions) f[1];
                } else data = ClipData.newPlainText("", text);
            }
            A3.log("DND drop on " + w.name() + " at " + Math.round(p[0]) + "," + Math.round(p[1]) + (local != null ? " (our own drag)" : "")
                    + (perms != null ? ", " + data.getItemCount() + " file(s) " + data.getItemAt(0).getUri() : ""));
            dropped = w;
            send(w, DragEvent.ACTION_DROP, p[0], p[1], data, false, perms);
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

    /** IWindowSession.cancelDragAndDrop (View.cancelDragAndDrop): as DragDropController, another token is an error; the
     *  drag ends with ACTION_DRAG_ENDED false (DragState.cancelDragLocked), the desktop's drag with its source. */
    static void cancel(IBinder token) {
        if (local == null || local.token != token) throw new IllegalStateException("cancelDragAndDrop() does not match prepareDrag()");
        A3.log("DND our drag cancelled by the app");
        Win.nCancelDrag();
        end(false);
    }

    /** Our own drag's source: finished (a target took it) or cancelled. */
    static void sourceEnded(boolean taken) {
        if (local == null) return;
        A3.log("DND our drag " + (taken ? "taken" : "cancelled"));
        end(taken);
    }

    static void end(boolean result) {
        if (local != null && !started.contains(local.src)) started.add(local.src);   // the source hears the end in any case
        if (local != null && local.icon != 0) { Gpu.nUnbind(local.icon); Win.nDestroy(local.icon); }
        for (WindowLayer.Wnd w : started) send(w, DragEvent.ACTION_DRAG_ENDED, 0, 0, null, result);
        started.clear(); target = null; desc = null; local = null;
    }

    static void send(WindowLayer.Wnd w, int action, float x, float y, ClipData data, boolean result) { send(w, action, x, y, data, result, null); }
    static void send(WindowLayer.Wnd w, int action, float x, float y, ClipData data, boolean result, com.android.internal.view.IDragAndDropPermissions perms) {
        int flags = perms != null ? View.DRAG_FLAG_GLOBAL | View.DRAG_FLAG_GLOBAL_URI_READ : 0;
        DragEvent e = DragEvent.obtain(action, x, y, 0, 0, android.view.Display.DEFAULT_DISPLAY, flags, null,
                action == DragEvent.ACTION_DRAG_ENDED ? null : desc, data, null, perms, result);
        try { w.client.dispatchDragEvent(e); } catch (android.os.RemoteException ex) { /* its window is gone */ }
    }
}
