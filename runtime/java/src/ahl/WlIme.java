package ahl;

import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.text.InputType;

import com.android.internal.inputmethod.IRemoteInputConnection;
import com.android.internal.inputmethod.InputConnectionCommandHeader;

import java.nio.charset.StandardCharsets;

/**
 * This process's IInputMethodManager ("input_method"). InputMethodManagerService in the broker (ahl.InputMethods) answers
 * every call: the clients, the Android input methods, their subtypes and the picker. While it has no Android input method
 * selected, the desktop's input method types into the editor as well, over zwp_text_input_v3 (Grenze: the desktop's input
 * is the default, Android input methods can be chosen).
 * The unchanged IMM calls IInputMethodManager.startInputOrWindowGainedFocus(…, EditorInfo, IRemoteInputConnection, …)
 * when an editor gets focus; this process then enables text-input-v3 with the content type from the EditorInfo and
 * applies preedit/commit/delete from the compositor through the IRemoteInputConnection exactly as an Android IME does
 * (setComposingText/commitText/deleteSurroundingText in a batch edit).
 */
final class WlIme {
    static EditorInfo ei;
    static IRemoteInputConnection ic;
    static final InputConnectionCommandHeader H = new InputConnectionCommandHeader(0); // session 0 = first session
    static boolean composing;
    static String sur = ""; static int surCursor; // last surrounding text sent (chars), for byte -> char conversion

    /** The broker's InputMethodManagerService, connected by ahl.D. */
    static android.os.IBinder broker;
    static synchronized void connected(android.os.IBinder b) { broker = b; }

    /** A call of this process's InputMethodManager: to the broker's service; a focused editor also to the desktop's input
     *  method while no Android one is selected. */
    static Object call(java.lang.reflect.Method m, Object[] a) throws Throwable {
        if (broker == null) {   // a process without a broker (run on its own): the desktop's input method alone, the other calls empty
            if (m.getName().startsWith("startInputOrWindowGainedFocus")) startInput(a, true);
            return A3.defaults(m.getReturnType());
        }
        com.android.internal.view.IInputMethodManager s = com.android.internal.view.IInputMethodManager.Stub.asInterface(broker);
        Object r;
        try { r = m.invoke(s, a); } catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
        if (m.getName().startsWith("startInputOrWindowGainedFocus"))
            startInput(a, s.getCurrentInputMethodInfoAsUser(android.os.UserHandle.myUserId()) == null);
        return r;
    }

    /** IInputMethodManager.startInputOrWindowGainedFocus: find EditorInfo and IRemoteInputConnection by type; the desktop's
     *  input method serves them unless an Android one does. */
    static void startInput(Object[] a, boolean desktop) {
        EditorInfo e = null; IRemoteInputConnection c = null;
        for (Object o : a) { if (o instanceof EditorInfo) e = (EditorInfo) o; else if (o instanceof IRemoteInputConnection) c = (IRemoteInputConnection) o; }
        A3.log("IME startInput reason=" + a[0] + " editor=" + (e == null ? "null" : "inputType=0x" + Integer.toHexString(e.inputType)
                + " imeOptions=0x" + Integer.toHexString(e.imeOptions) + " pkg=" + e.packageName) + " inputConnection=" + (c != null)
                + (desktop ? "" : " (Android input method)"));
        if (!desktop) e = null;
        if (e == null || c == null || e.inputType == InputType.TYPE_NULL) {
            if (ic != null) { finish(); Win.nTextInput(0, 0, 0, null, 0, 0, 0, 0, 0, 0); A3.log("IME text-input-v3 disable"); }
            ei = null; ic = null; return;
        }
        if (ic != null && ic != c) finish();
        ei = e; ic = c; composing = false;
        send(1);
    }

    /** The app's InputConnection behind the (in-process) RemoteInputConnectionImpl; the class is package-private. */
    static InputConnection target() {
        try {
            java.lang.reflect.Method m = ic.getClass().getMethod("getInputConnection"); m.setAccessible(true);
            return (InputConnection) m.invoke(ic);
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    static void finish() { if (composing) try { ic.finishComposingText(H); } catch (android.os.RemoteException x) { } composing = false; }

    /** EditorInfo.inputType/imeOptions -> zwp_text_input_v3 content hint and purpose. */
    static int[] contentType(int t, int opt) {
        int cls = t & InputType.TYPE_MASK_CLASS, var = t & InputType.TYPE_MASK_VARIATION, fl = t & InputType.TYPE_MASK_FLAGS;
        int hint = 0, purpose = 0; // NONE, NORMAL
        if (cls == InputType.TYPE_CLASS_TEXT) {
            switch (var) {
                case InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS: case InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS: purpose = 6; break;
                case InputType.TYPE_TEXT_VARIATION_URI: purpose = 5; break;
                case InputType.TYPE_TEXT_VARIATION_PERSON_NAME: purpose = 7; break;
                case InputType.TYPE_TEXT_VARIATION_PASSWORD: case InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD:
                    purpose = 8; hint |= 0x40 | 0x80; break;               // hidden_text | sensitive_data
                case InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD: purpose = 8; hint |= 0x80; break;
            }
            if ((fl & InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS) != 0) hint |= 0x10;      // uppercase
            else if ((fl & InputType.TYPE_TEXT_FLAG_CAP_WORDS) != 0) hint |= 0x20;      // titlecase
            else if ((fl & InputType.TYPE_TEXT_FLAG_CAP_SENTENCES) != 0) hint |= 0x4;   // auto_capitalization
            if ((fl & InputType.TYPE_TEXT_FLAG_AUTO_CORRECT) != 0) hint |= 0x2;         // spellcheck
            if ((fl & InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE) != 0) hint |= 0x1;        // completion
            if ((fl & (InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE)) != 0) hint |= 0x200;
        } else if (cls == InputType.TYPE_CLASS_NUMBER) {
            purpose = var == InputType.TYPE_NUMBER_VARIATION_PASSWORD ? 9
                    : (fl & (InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED)) != 0 ? 3 : 2; // pin, number, digits
            if (var == InputType.TYPE_NUMBER_VARIATION_PASSWORD) hint |= 0x40 | 0x80;
        } else if (cls == InputType.TYPE_CLASS_PHONE) purpose = 4;
        else if (cls == InputType.TYPE_CLASS_DATETIME)
            purpose = var == InputType.TYPE_DATETIME_VARIATION_DATE ? 10 : var == InputType.TYPE_DATETIME_VARIATION_TIME ? 11 : 12;
        if ((opt & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0) hint |= 0x80;
        return new int[] {hint, purpose};
    }

    static int utf8(String s, int end) { return s.substring(0, end).getBytes(StandardCharsets.UTF_8).length; }

    /**
     * Surrounding text, cursor and cursor rectangle of the served editor -> text-input-v3 (mode 1 enable, 2 update).
     * As the protocol asks, the surrounding text excludes the preedit (= Android's composing region). Updates are only
     * sent when that state changed: KWin answers every commit with a done that repeats the current preedit.
     */
    static void send(int mode) {
        InputConnection c = target();
        android.text.Editable e = c instanceof android.view.inputmethod.BaseInputConnection ? ((android.view.inputmethod.BaseInputConnection) c).getEditable() : null;
        String text = ""; int a = 0, b = 0;
        if (e != null) {
            int cs = android.view.inputmethod.BaseInputConnection.getComposingSpanStart(e), ce = android.view.inputmethod.BaseInputConnection.getComposingSpanEnd(e);
            a = Math.max(0, android.text.Selection.getSelectionStart(e)); b = Math.max(0, android.text.Selection.getSelectionEnd(e));
            text = e.toString();
            if (cs >= 0 && ce > cs) {
                text = text.substring(0, cs) + text.substring(ce);
                a = a >= ce ? a - (ce - cs) : Math.min(a, cs); b = b >= ce ? b - (ce - cs) : Math.min(b, cs);
            }
        }
        if (mode == 2 && text.equals(sur) && b == surCursor && a == surAnchor) return;
        sur = text; surCursor = b; surAnchor = a;
        int[] r = A3.cursorRect();
        int[] ct = contentType(ei.inputType, ei.imeOptions);
        Win.nTextInput(mode, ct[0], ct[1], text, utf8(text, b), utf8(text, a), r[0], r[1], r[2], r[3]);
        A3.log("IME text-input-v3 " + (mode == 1 ? "enable" : "update") + " hint=0x" + Integer.toHexString(ct[0]) + " purpose=" + ct[1]
                + " surrounding=\"" + text + "\" cursor=" + b + " rect=" + r[0] + "," + r[1] + "," + r[2] + "x" + r[3]);
    }
    static int surAnchor;

    /** After a key event: the editor changed without the input method (on a device: IInputMethodSession.updateSelection). */
    static void sync() { if (ic != null) send(2); }

    /** zwp_text_input_v3.done: apply in the order of the protocol (delete surrounding, commit, then the new preedit). */
    static void done(String preedit, int pb, int pe, String commit, int delBefore, int delAfter, int serial, int commits) {
        A3.log("IME done serial=" + serial + "/" + commits + " preedit=" + (preedit == null ? "null" : "\"" + preedit + "\" cursor " + pb + "-" + pe)
                + " commit=" + (commit == null ? "null" : "\"" + commit + "\"") + " delete=" + delBefore + "," + delAfter);
        if (ic == null) return;
        // a done without preedit/commit/delete acknowledges our own commit; it changes nothing unless a preedit is shown
        if (preedit == null && commit == null && delBefore == 0 && delAfter == 0 && !composing) return;
        try {
            ic.beginBatchEdit(H);
            if (delBefore > 0 || delAfter > 0) {
                int before = 0, after = 0;   // byte lengths around the cursor of the last surrounding text -> chars
                while (before < surCursor && utf8(sur, surCursor) - utf8(sur, surCursor - before) < delBefore) before++;
                while (surCursor + after < sur.length() && utf8(sur, surCursor + after) - utf8(sur, surCursor) < delAfter) after++;
                ic.deleteSurroundingText(H, before, after);
            }
            if (commit != null) { ic.commitText(H, commit, 1); composing = false; }
            if (preedit != null && !preedit.isEmpty()) { ic.setComposingText(H, preedit, 1); composing = true; }
            else if (composing) { ic.setComposingText(H, "", 1); composing = false; }
            ic.endBatchEdit(H);
        } catch (android.os.RemoteException x) { throw x.rethrowAsRuntimeException(); }
        send(2);
    }
}
