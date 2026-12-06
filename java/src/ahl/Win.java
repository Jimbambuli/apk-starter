package ahl;

import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * Java side of native/wlwin.c: one Wayland connection, one surface per Android window (roles chosen by WindowLayer),
 * vsync from frame callbacks, input with the window id, keymap, text-input-v3, clipboard and primary selection.
 */
public final class Win {
    static native int nOpen();                   // returns an epoll fd for the main Looper
    static native int[] nOutput();               // output width, height (px), refresh mHz, integer scale, transform, fractional scale * 120
    static native void nDispatch();
    static native boolean nAttachLooper();       // Wayland events on this thread's Looper (after a first Java MessageQueue)
    static native int nToplevel(int id, String title, String appId, int minW, int minH); // returns after the first configure
    static native void nSetTitle(int id, String title);
    static native void nActivate(int id, String token);   // xdg-activation: the toplevel to the front
    static native void nMinimize(int id);   // xdg_toplevel.set_minimized
    static native void nToplevelOp(int id, int op, int arg);   // own app header (W2): 1 move, 2 resize(edges), 3 maximize, 4 unmaximize, 5 window menu(x<<16|y), 6 fullscreen, 7 unfullscreen
    static native void nDecorationMode(boolean client);   // what new toplevels ask for: client_side (our header, A3 "with Back") or server_side
    static native boolean nKwin();          // the compositor is KWin (a KDE-own global in the registry)
    static native int nWmCaps(int id);      // xdg_toplevel.wm_capabilities: 1 window_menu, 2 maximize, 4 fullscreen, 8 minimize; -1 none sent
    static native int nIconSize();          // xdg-toplevel-icon: the size the desktop prefers, 0 none named, -1 no protocol
    static native boolean nSetIcon(int id, byte[] rgba, int size);   // the toplevel's icon (ARGB_8888 bitmap memory, square)
    static native boolean nCapture(int id, boolean on);   // pointer capture: lock the pointer to the window, relative motion (W8)
    static native String nExport(int id);       // xdg-foreign handle of a toplevel (null: no exporter)
    static native boolean nSetForeignParent(int id, String handle); // toplevel becomes a child of another client's
    static native int nPopup(int id, int parentId, int x, int y, int lw, int lh, boolean grab);
    static native void nPopupMove(int id, int x, int y, int lw, int lh);
    static native int nSub(int id, int parentId, int x, int y);
    static native void nSubPos(int id, int parentId, int x, int y);
    static native void nSubPosNext(int id, int x, int y);   // the position with the parent's next commit
    static native void nSubBelow(int id, int siblingId, int parentId);
    static native void nSubAbove(int id, int siblingId, int parentId);
    static native void nCursor(int shape);      // the pointer over our windows: cursor-shape-v1's shape, 0: none
    static native void nNoInput(int id);        // empty input region: pointer input goes to the surface below
    static native void nInsets(int id, int left, int top, int right, int bottom, int scale120);   // the part of its surface outside its frame (px)
    static native void nFrame(int id, int[] spec);   // W2c: own shadow and resize band of a toplevel (radius, band, 2 x 3 shadows, 2 outlines), null: none
    static native int nSolid(int id, int parentId, int argb, int x, int y, int lw, int lh);
    static native void nDestroy(int id);
    static native void nFrameRateDivisor(int n);  // vsyncs of this process: every nth (the uid's frame rate override)
    static native int[] nStats();               // vsyncs, frames presented, vsyncs without a frame callback (hidden), refresh mHz
    static native int[] nKeymapTable();         // per evdev code: 6 characters (base..shift+ralt) + role, see wlwin.c
    static native void nTextInput(int mode, int hint, int purpose, String text, int cursor, int anchor, int x, int y, int w, int h);
    static native int nSetSelection(String text);
    static native String nDragText();
    static native void nDragFinish(boolean taken);
    static native boolean nStartDrag(int id, String text, int icon, int hotX, int hotY);
    static native void nCancelDrag();
    static native int nHasSelection();          // 0 none, 1 other client's text, 2 our own
    static native String nGetSelection();
    static native int nSetPrimary(String text);
    static native String nGetPrimary();
    static native int nRegisterDefaults(Class<?> c, String[] names, String[] sigs, int[] kinds);

    static long lastFrameDone;
    static final int[] KL = new int[1024];      // evdev code -> Android keycode, from /system/usr/keylayout/Generic.kl
    static final int[] MAP = new int[1024];     // the same for the Wayland keyboard: Generic.kl + "map key" lines of its kcm
    static final int KEYBOARD_ID = 0x40000002;           // InputDevice id of the Wayland keyboard (KeyCharacterMap from the xkb keymap)
    static android.view.InputDevice keyboard;

    /** Android's Generic.kl: "key <evdev code> <KEYCODE name> [FUNCTION|...]" (usage/axis/led lines are ignored). */
    static void loadKeyLayout(String path) throws java.io.IOException {
        int n = 0;
        for (String l : Files.readAllLines(Paths.get(path))) {
            String[] f = l.trim().split("\\s+");
            if (f.length < 3 || !f[0].equals("key") || f[1].equals("usage")) continue;
            int code = Integer.parseInt(f[1]);
            int kc = KeyEvent.keyCodeFromString("KEYCODE_" + f[2]);
            if (code < KL.length && kc > 0) { KL[code] = kc; n++; }
        }
        System.arraycopy(KL, 0, MAP, 0, KL.length);
        A3.log("Generic.kl: " + n + " keys");
    }

    /**
     * EventHub.getKeyCodeForKeyLocation: the first scan code that Generic.kl maps to the location's keycode (the US
     * layout), then the keycode the current layout gives that key (the kcm's "map key" lines). Only the Wayland keyboard
     * has a key layout here; any other device answers KEYCODE_UNKNOWN as a device without one (or none, InputReader).
     */
    static int keyCodeForKeyLocation(int device, int location) {
        if (device != KEYBOARD_ID || keyboard == null) return KeyEvent.KEYCODE_UNKNOWN;
        for (int e = 0; e < KL.length; e++) if (KL[e] == location) return MAP[e];
        return KeyEvent.KEYCODE_UNKNOWN;
    }

    static String kcName(int kc) { return KeyEvent.keyCodeToString(kc).substring("KEYCODE_".length()); }
    static String kcmChar(int c) { return String.format("'\\u%04x'", c); }

    /**
     * wl_keyboard.keymap: the desktop layout as an Android key character map (.kcm, type FULL like Generic.kcm).
     * Keys keep their Generic.kl keycode except letters, which follow their xkb level-1 letter ("map key 21 Z" as
     * in AOSP's keyboard_layout_swiss_german.kcm), and AltGr (ISO_Level3_Shift) = ALT_RIGHT = kcm "ralt".
     * Two keys on one keycode with different characters (Generic.kl maps 43 and 86 to BACKSLASH): the second gets
     * PLUS, the choice of 39 of AOSP's 44 layouts with "map key 86". Dead keys = combining accents (U+0300..).
     */
    static void onKeymap() {
        int[] t = nKeymapTable();
        StringBuilder head = new StringBuilder("# generated from the Wayland xkb keymap (current layout)\ntype FULL\n\n");
        StringBuilder keys = new StringBuilder();
        java.util.Map<Integer, Integer> owner = new java.util.HashMap<>();
        String[] st = {"base", "shift", "capslock", "shift+capslock", "ralt", "shift+ralt"};
        int nkeys = 0, nmap = 0;
        for (int e = 1; e < 256; e++) {
            int role = t[e * 7 + 6], kc = KL[e];
            if (role >= 'a' && role <= 'z') kc = KeyEvent.KEYCODE_A + role - 'a';
            else if (role == -1) kc = KeyEvent.KEYCODE_ALT_RIGHT;
            if (kc == 0) continue;
            boolean printable = false;
            for (int s = 0; s < 6; s++) printable |= t[e * 7 + s] != 0;
            if (printable && owner.containsKey(kc)) {
                boolean same = true; int o = owner.get(kc);
                for (int s = 0; s < 6; s++) same &= t[o * 7 + s] == t[e * 7 + s];
                if (same) printable = false;
                else if (!owner.containsKey(KeyEvent.KEYCODE_PLUS)) kc = KeyEvent.KEYCODE_PLUS;
                else { A3.log("KCM evdev " + e + ": no free keycode, skipped"); continue; }
            }
            MAP[e] = kc;
            if (kc != KL[e]) { head.append("map key ").append(e).append(' ').append(kcName(kc)).append('\n'); nmap++; }
            if (!printable) continue;
            owner.put(kc, e);
            int b = t[e * 7];
            keys.append("key ").append(kcName(kc)).append(" {\n");
            if (b > ' ') keys.append("    label: ").append(kcmChar(Character.toUpperCase(b))).append('\n');
            for (int s = 0; s < 6; s++)
                if (t[e * 7 + s] != 0) keys.append("    ").append(st[s]).append(": ").append(kcmChar(t[e * 7 + s])).append('\n');
            keys.append("}\n\n");
            nkeys++;
        }
        String path = A3.OUT + "/wayland-keyboard.kcm";
        try { Files.write(Paths.get(path), (head + "\n" + keys).getBytes(StandardCharsets.UTF_8)); }
        catch (java.io.IOException ex) { throw new RuntimeException(ex); }
        byte[] pb = A3.nKcmParcel(path);
        android.os.Parcel p = android.os.Parcel.obtain();
        p.unmarshall(pb, 0, pb.length); p.setDataPosition(0);
        KeyCharacterMap kcm = KeyCharacterMap.CREATOR.createFromParcel(p);
        p.recycle();
        boolean again = keyboard != null;
        keyboard = new android.view.InputDevice.Builder().setId(KEYBOARD_ID).setGeneration(++keymaps).setName("wayland-keyboard").setDescriptor("wayland-keyboard")
                .setSources(android.view.InputDevice.SOURCE_KEYBOARD).setKeyboardType(android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC)
                .setKeyCharacterMap(kcm).build();
        int ralt = KeyEvent.META_ALT_ON | KeyEvent.META_ALT_RIGHT_ON;
        A3.log("KEYMAP kcm " + nkeys + " keys, " + nmap + " map lines, type=" + kcm.getKeyboardType()
                + " evdev21=" + kcName(MAP[21]) + " evdev44=" + kcName(MAP[44]) + " evdev86=" + kcName(MAP[86])
                + " [=" + (char) kcm.get(KeyEvent.KEYCODE_LEFT_BRACKET, 0) + " altgr+2=" + (char) kcm.get(KeyEvent.KEYCODE_2, ralt)
                + " EQUALS=0x" + Integer.toHexString(kcm.get(KeyEvent.KEYCODE_EQUALS, 0)));
        if (again) BrokerInput.localChanged();   // another layout: InputManagerGlobal fetches the device (and its map) anew
    }
    static int keymaps;

    // ---- called from wlwin.c on the main thread ----
    static void onPointer(int id, int type, float x, float y, int arg, long tNs) { WindowLayer.pointer(id, type, x, y, arg, tNs); }
    static void onTouch(int id, int type, int finger, float x, float y, long tNs) { WindowLayer.touchscreen(id, type, finger, x, y, tNs); }
    static void onStylus(int id, int type, float x, float y, float a, float b, long tNs) { WindowLayer.stylus(id, type, x, y, a, b, tNs); }
    static long keyNs; // arrival of the last key press
    static void onKey(int evdev, int state, long tNs) {
        int kc = evdev < MAP.length ? MAP[evdev] : 0;
        if (kc == 0) { A3.log("INPUT key evdev " + evdev + ": no keycode"); return; }
        if (state == 1) keyNs = tNs;
        WindowLayer.key(kc, evdev, state == 1, tNs, keyboard != null ? KEYBOARD_ID : KeyCharacterMap.VIRTUAL_KEYBOARD);
        WlIme.sync();
    }
    static void onFocus(int id, boolean has) { WindowLayer.focus(id, has); }
    static void onConfigure(int id, int w, int h, int states, int deco) { WindowLayer.configure(id, w, h, states, deco); }
    static void onClose(int id) { WindowLayer.close(id); }
    static void onScale(int id, int scale120) { WindowLayer.scale(id, scale120); }
    static void onPopupConfigure(int id, int w, int h, int x, int y) { A3.log("WIN " + id + " popup configured " + w + "x" + h + " at " + x + "," + y); }
    static void onOutput() { WindowLayer.outputChanged(); }
    static void onPopupDone(int id) { WindowLayer.popupDone(id); }
    static void onTextInput(String preedit, int pb, int pe, String commit, int delBefore, int delAfter, int serial, int commits, long tNs) {
        keyNs = tNs;
        WlIme.done(preedit, pb, pe, commit, delBefore, delAfter, serial, commits);
    }
    static void onSelection(boolean hasText, boolean own) { WlClipboard.selectionChanged(hasText, own); }
    static void onDrag(int type, int id, float x, float y, String mime) { Dnd.event(type, id, x, y, mime); }
    static void onDragSource(int how) { Dnd.sourceEnded(how == 1); }
    static void onPrimary(boolean hasText, boolean own) { WindowLayer.primaryChanged(hasText, own); }
}
