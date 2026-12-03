package probe;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * "window" for the shell: the system-wide window list WindowManagerService keeps. Here every app process is the window
 * manager of its own windows (java/src/probe/WindowLayer) and reports them (java/src/probe/BrokerWindows: the IWindow,
 * its title, visible). Apps never reach this service by name (their "window" is their window layer, probe.Local).
 *   dumpsys window [windows]             the windows (as WindowManagerService's "WINDOW MANAGER WINDOWS", short)
 *   cmd window dump-visible-window-views a zip, one entry per visible window: its views encoded by the app
 *                                         (as WindowManagerShellCommand; BrokerWindows.VIEWS)
 * Both need DUMP (signature|privileged|development: the shell holds it), here the shell and system uids.
 */
final class Windows extends Binder {
    static final int ADD = FIRST_CALL_TRANSACTION, REMOVE = FIRST_CALL_TRANSACTION + 1, SIZE = FIRST_CALL_TRANSACTION + 2;   // BrokerWindows
    static final int RAISE = FIRST_CALL_TRANSACTION, VIEWS = FIRST_CALL_TRANSACTION + 1, MINIMIZE = FIRST_CALL_TRANSACTION + 2, ICON = FIRST_CALL_TRANSACTION + 3,
            TRANSLUCENT = FIRST_CALL_TRANSACTION + 4;   // its OPS
    static final class W { IBinder client, ops; String title; int uid, pid; boolean visible; }
    static final Map<IBinder, W> ALL = new LinkedHashMap<>();

    @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) throws android.os.RemoteException {
        if (code != ADD && code != REMOVE && code != SIZE) return super.onTransact(code, d, r, f);
        IBinder c = d.readStrongBinder();
        if (c == null) return true;
        if (code == SIZE) {
            Am.Start s = Am.TOKENS.get(c);
            if (s == null || s.uid != Binder.getCallingUid()) return true;
            s.size = new int[] { d.readInt(), d.readInt() };
            if (d.readInt() != 0) AppConfig.sized(s.pkg.name, s.size[0], s.size[1]);   // not maximized: kept for the next start
            return true;
        }
        synchronized (ALL) {
            W w = ALL.get(c);
            if (code == REMOVE) { if (w != null && w.uid == Binder.getCallingUid()) ALL.remove(c); Life.changed(); return true; }
            if (w == null) {
                w = new W(); w.client = c; w.uid = Binder.getCallingUid(); w.pid = Binder.getCallingPid();
                try { c.linkToDeath(() -> { synchronized (ALL) { ALL.remove(c); } }, 0); } catch (android.os.RemoteException e) { return true; }
                ALL.put(c, w);
            } else if (w.uid != Binder.getCallingUid()) return true;   // only the owner's process changes its window
            w.title = d.readString(); w.visible = d.readInt() != 0; w.ops = d.readStrongBinder();
            if (!w.visible) Life.changed();
        }
        return true;
    }

    /** Life: the process shows a window (one without an activity, too). */
    static boolean shown(int pid) { synchronized (ALL) { return ALL.values().stream().anyMatch(w -> w.visible && w.pid == pid); } }

    static boolean shownByUid(int uid) { synchronized (ALL) { return ALL.values().stream().anyMatch(w -> w.visible && w.uid == uid); } }

    /** The window of one of the process' activities to the front (the desktop's activation token, or null). */
    static void raise(int pid, IBinder activity, String token) { op(pid, activity, token, RAISE); }
    /** The window of one of the process' activities minimized (moveTaskToBack). */
    static void minimize(int pid, IBinder activity) { op(pid, activity, null, MINIMIZE); }
    /** An activity became translucent (true) or opaque (Activity.setTranslucent). */
    static void translucent(int pid, IBinder activity, boolean through) { op(pid, activity, through ? "1" : null, TRANSLUCENT); }
    /** The window of one of the process' activities gets its icon again (setTaskDescription). */
    static void icon(int pid, IBinder activity) { op(pid, activity, null, ICON); }
    private static void op(int pid, IBinder activity, String token, int code) {
        IBinder r = null;
        synchronized (ALL) { for (W w : ALL.values()) if (w.pid == pid && w.ops != null) r = w.ops; }
        if (r == null) return;
        Parcel p = Parcel.obtain(r);
        try { p.writeStrongBinder(activity); if (code == RAISE || code == TRANSLUCENT) p.writeString(token); r.transact(code, p, null, FLAG_ONEWAY); }
        catch (android.os.RemoteException e) { /* its process ended */ }
        finally { p.recycle(); }
    }

    static void enforceDump() {
        int u = Binder.getCallingUid();
        if (u != Process.SHELL_UID && u != Process.SYSTEM_UID && u != Process.ROOT_UID)
            throw new SecurityException("Requires DUMP permission (uid " + u + ")");
    }

    static ArrayList<W> windows() { synchronized (ALL) { return new ArrayList<>(ALL.values()); } }
    /** WindowState.getName (the zip entries): hash and title */
    static String name(W w) { return Integer.toHexString(System.identityHashCode(w.client)) + " " + w.title; }

    @Override protected void dump(FileDescriptor fd, PrintWriter pw, String[] args) {
        enforceDump();
        pw.println("WINDOW MANAGER WINDOWS (dumpsys window windows)");
        int i = 0;
        for (W w : windows()) {
            pw.println("  Window #" + i++ + " " + name(w) + ":");
            pw.println("    mOwnerUid=" + w.uid + " mSession pid=" + w.pid + " isVisible=" + w.visible);
        }
    }

    static final java.util.Map<Integer, Boolean> ignoreOrientation = new java.util.concurrent.ConcurrentHashMap<>();
    @Override public void onShellCommand(FileDescriptor in, FileDescriptor out, FileDescriptor err, String[] args,
            android.os.ShellCallback cb, android.os.ResultReceiver rr) {
        int rc = 0;
        try {
            enforceDump();
            PrintWriter pw = new PrintWriter(new FileOutputStream(out), true);
            String c = args.length == 0 ? "" : args[0];
            int display = args.length > 2 && args[1].equals("-d") ? Integer.parseInt(args[2]) : 0;
            String last = args.length > 1 ? args[args.length - 1] : "";
            if (c.equals("dump-visible-window-views")) dumpViews(out);
            // there is no keyguard on the desktop: nothing to dismiss
            else if (c.equals("dismiss-keyguard")) ShellCmd.shellOnly();
            // the desktop decides the size of a window, an activity's requested orientation does not turn it (the
            // device setting config_ignoreOrientationRequest of large screens); the value set is kept per display for
            // the tests that set and restore it, it changes nothing on the desktop
            else if (c.equals("get-ignore-orientation-request"))
                pw.println("ignoreOrientationRequest " + ignoreOrientation.getOrDefault(display, true) + " for displayId=" + display);
            else if (c.equals("set-ignore-orientation-request") && args.length > 1) {
                ShellCmd.shellOnly();
                if (last.equals("reset")) { ignoreOrientation.remove(display); pw.println("Reset ignoreOrientationRequest to true for displayId=" + display); }
                else if (last.equals("true") || last.equals("1")) ignoreOrientation.put(display, true);
                else if (last.equals("false") || last.equals("0")) ignoreOrientation.put(display, false);
                else { new PrintWriter(new FileOutputStream(err), true).println("Error: expecting true, 1, false, 0, reset, but we get " + last); rc = -1; }
            }
            // ProtoLog text logging: Android 16 (PerfettoProtoLogImpl.onShellCommand) answers it as deprecated, on stdout
            else if (c.equals("logging")) {
                pw.println("Command deprecated. Please use 'cmd protolog_configuration' instead.");
                pw.println("Not handled, please use `adb shell dumpsys activity service SystemUIService WMShell` if you are looking for ProtoLog in WMShell");
                rc = -1;
            }
            else { new PrintWriter(new FileOutputStream(err), true).println("Unknown command (here: dump-visible-window-views, dismiss-keyguard, get/set-ignore-orientation-request, logging)"); rc = -1; }
        } catch (Exception e) {
            new PrintWriter(new FileOutputStream(err), true).println("Error: " + e); rc = -1;
        }
        rr.send(rc, null);
    }

    /** As WindowManagerShellCommand.runDumpVisibleWindowViews: ask all visible windows at once, then write the zip. */
    static void dumpViews(FileDescriptor out) throws java.io.IOException {
        ArrayList<android.util.Pair<String, com.android.internal.os.ByteTransferPipe>> req = new ArrayList<>();
        for (W w : windows()) {
            if (!w.visible || w.ops == null) continue;
            com.android.internal.os.ByteTransferPipe p = new com.android.internal.os.ByteTransferPipe();
            Parcel d = Parcel.obtain(w.ops);
            try {
                d.writeStrongBinder(w.client); p.getWriteFd().writeToParcel(d, 0);
                w.ops.transact(VIEWS, d, null, FLAG_ONEWAY);
                req.add(android.util.Pair.create(name(w), p));
            } catch (android.os.RemoteException e) { p.kill(); }
            finally { d.recycle(); }
        }
        // finished, not closed: the fd belongs to Binder's shellCommand (it closes it)
        java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(new FileOutputStream(out));
        for (android.util.Pair<String, com.android.internal.os.ByteTransferPipe> e : req) {
            byte[] data;
            try { data = e.second.get(); } catch (java.io.IOException x) { continue; }
            z.putNextEntry(new java.util.zip.ZipEntry(e.first)); z.write(data);
        }
        z.finish(); z.flush();
    }
}
