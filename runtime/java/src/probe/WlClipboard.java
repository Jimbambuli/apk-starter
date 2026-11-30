package probe;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.IOnPrimaryClipChangedListener;

/**
 * Stand-in of the "clipboard" service (IClipboard) backed by the Wayland selection (wl_data_device). App side: the
 * selection can only be set with the serial of an input event of the focused window and is only offered to the
 * focused client, which is Android's rule too (only the focused app or the default IME may read the clipboard).
 */
final class WlClipboard {
    static ClipData own;   // what this app copied, while it owns the selection
    static final java.util.List<IOnPrimaryClipChangedListener> listeners = new java.util.ArrayList<>();

    static Object call(String m, Object[] a) {
        switch (m) {
            case "setPrimaryClip": case "setPrimaryClipAsPackage": {
                ClipData c = (ClipData) a[0];
                CharSequence t = c.getItemCount() > 0 ? c.getItemAt(0).getText() : null;
                if (t == null) { A3.log("CLIP setPrimaryClip without text: not offered (probe: text only)"); return null; }
                own = c;
                int serial = Win.nSetSelection(t.toString());
                A3.log("CLIP setPrimaryClip \"" + t + "\" -> wl_data_device.set_selection serial " + serial);
                return null;
            }
            case "getPrimaryClip": {
                int h = Win.nHasSelection();
                if (h == 0) return null;
                if (h == 2 && own != null) return own;
                String s = Win.nGetSelection();
                A3.log("CLIP getPrimaryClip from the Wayland selection: " + (s == null ? "null" : "\"" + s + "\""));
                return s == null ? null : ClipData.newPlainText("", s);
            }
            case "getPrimaryClipDescription":
                return Win.nHasSelection() == 0 ? null : Win.nHasSelection() == 2 && own != null ? own.getDescription()
                        : new ClipDescription("", new String[] {ClipDescription.MIMETYPE_TEXT_PLAIN});
            case "hasPrimaryClip": case "hasClipboardText": return Win.nHasSelection() != 0;
            case "clearPrimaryClip": own = null; return null;
            case "addPrimaryClipChangedListener": listeners.add((IOnPrimaryClipChangedListener) a[0]); return null;
            case "removePrimaryClipChangedListener": listeners.remove(a[0]); return null;
        }
        return A3.defaults(void.class);
    }

    static void selectionChanged(boolean hasText, boolean ownSel) {
        if (!ownSel) own = null;
        A3.log("CLIP Wayland selection changed: text=" + hasText + " own=" + ownSel);
        for (IOnPrimaryClipChangedListener l : listeners) try { l.dispatchPrimaryClipChanged(); } catch (android.os.RemoteException e) { }
    }
}
