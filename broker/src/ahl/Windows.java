package ahl;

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
 * manager of its own windows (java/src/ahl/WindowLayer) and reports them (java/src/ahl/BrokerWindows: the IWindow,
 * its title, visible). Apps never reach this service by name (their "window" is their window layer, ahl.Local).
 *   dumpsys window [windows]             the windows (as WindowManagerService's "WINDOW MANAGER WINDOWS", short)
 *   dumpsys window [-a] --proto          the window hierarchy as WindowManagerService.dumpDebug (WindowsProto)
 *   cmd window dump-visible-window-views a zip, one entry per visible window: its views encoded by the app
 *                                         (as WindowManagerShellCommand; BrokerWindows.VIEWS)
 * Both need DUMP (signature|privileged|development: the shell holds it), here the shell and system uids.
 * DROP (W10, from an app's window layer, ahl.Dnd): the files a drag of another client brought to the app, which its
 * proxy read along (WlFocus.offered: file:// URIs of text/uri-list, or a FileTransfer portal key), as content URIs of
 * OtherFiles with their types and an IDragAndDropPermissions that grants read access on take (as DragState gives
 * DragAndDropPermissionsHandler with a global drag with URI access). Only what the desktop offered, never the app's word.
 * A file the broker cannot open (natively only the desktop's folders are in its sandbox) is left out.
 * IME_REQUESTED (from an app's window layer, IWindowSession.updateRequestedVisibleTypes): the window asks to show or hide
 * the input method, for InputMethodManagerService (InputMethods) as WM's ImeInsetsSourceProvider reports it.
 */
final class Windows extends Binder {
    static final int ADD = FIRST_CALL_TRANSACTION, REMOVE = FIRST_CALL_TRANSACTION + 1, SIZE = FIRST_CALL_TRANSACTION + 2, DROP = FIRST_CALL_TRANSACTION + 3,
            SYNC_REGISTER = FIRST_CALL_TRANSACTION + 4, SYNC_LOOKUP = FIRST_CALL_TRANSACTION + 5, SYNC_UNREGISTER = FIRST_CALL_TRANSACTION + 6,
            SCREENSHOT = FIRST_CALL_TRANSACTION + 7, IME_REQUESTED = FIRST_CALL_TRANSACTION + 8;   // BrokerWindows
    /** IWindowManager's SurfaceSyncGroups across processes by their token: the group (ahl.SyncGroups of the process that set it
     *  up, as WindowManagerService's SurfaceSyncGroupController) that the other processes join; its owner's uid */
    static final class SyncGroup { final IBinder group; final int uid; SyncGroup(IBinder g, int u) { group = g; uid = u; } }
    static final Map<IBinder, SyncGroup> SYNC_GROUPS = new java.util.HashMap<>();
    static final int RAISE = FIRST_CALL_TRANSACTION, VIEWS = FIRST_CALL_TRANSACTION + 1, MINIMIZE = FIRST_CALL_TRANSACTION + 2, ICON = FIRST_CALL_TRANSACTION + 3,
            TRANSLUCENT = FIRST_CALL_TRANSACTION + 4, FRAME_RATE = FIRST_CALL_TRANSACTION + 5, FULLSCREEN = FIRST_CALL_TRANSACTION + 6;   // its OPS
    static final class W { IBinder client, ops, token; String title; int uid, pid, type, flags; boolean visible, focusable = true; final android.graphics.Rect frame = new android.graphics.Rect(); }
    static final Map<IBinder, W> ALL = new LinkedHashMap<>();

    /**
     * WindowManagerService.notifyScreenshotListeners (SystemUI's screenshot): only for STATUS_BAR_SERVICE; each visible
     * activity on the display that registered a screen capture callback (Am: registerScreenCaptureObserver) hears of it,
     * one per component; the components are the answer.
     */
    static java.util.List<android.content.ComponentName> screenshotListeners(int displayId) {
        if (Am.checkComponentPermission(android.Manifest.permission.STATUS_BAR_SERVICE, Binder.getCallingPid(), Binder.getCallingUid(), -1, -1, true)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) throw new SecurityException("Requires STATUS_BAR_SERVICE permission");
        java.util.List<android.content.ComponentName> l = new java.util.ArrayList<>();
        if (displayId != android.view.Display.DEFAULT_DISPLAY) return l;
        for (Am.Start s : Am.TOKENS.values()) {
            if (s.stopped || s.finishing || s.ai == null) continue;
            android.content.ComponentName c = new android.content.ComponentName(s.ai.packageName, s.ai.name);
            java.util.List<IBinder> o;
            synchronized (s.captureObservers) { o = new java.util.ArrayList<>(s.captureObservers); }
            if (o.isEmpty() || l.contains(c)) continue;
            for (IBinder b : o) {   // ActivityRecord.reportScreenCaptured
                try { android.app.IScreenCaptureObserver.Stub.asInterface(b).onScreenCaptured(); } catch (android.os.RemoteException e) { /* gone */ }
            }
            l.add(c);
        }
        return l;
    }

    @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) throws android.os.RemoteException {
        if (code == DROP) { drop(Binder.getCallingUid(), r); return true; }
        if (code == IME_REQUESTED) {   // window, visible, ImeTracker.Token: only for the caller's own window
            IBinder c = d.readStrongBinder(); boolean visible = d.readInt() != 0;
            android.view.inputmethod.ImeTracker.Token t = d.readTypedObject(android.view.inputmethod.ImeTracker.Token.CREATOR);
            W w; synchronized (ALL) { w = ALL.get(c); }
            if (w != null && w.uid == Binder.getCallingUid() && (w.visible || !visible)) InputMethods.imeRequested(c, visible, t);
            return true;
        }
        if (code == SCREENSHOT) {   // IWindowManager.notifyScreenshotListeners of a window layer: display id -> exception, components
            java.util.List<android.content.ComponentName> l;
            try { l = screenshotListeners(d.readInt()); } catch (SecurityException e) { r.writeException(e); return true; }
            r.writeNoException(); r.writeTypedList(l);
            return true;
        }
        if (code == SYNC_REGISTER || code == SYNC_LOOKUP || code == SYNC_UNREGISTER) {   // SurfaceSyncGroups across processes
            IBinder token = d.readStrongBinder();
            if (token == null) return true;
            int uid = Binder.getCallingUid();
            synchronized (SYNC_GROUPS) {
                SyncGroup g = SYNC_GROUPS.get(token);
                if (code == SYNC_LOOKUP) r.writeStrongBinder(g == null ? null : g.group);
                else if (code == SYNC_UNREGISTER) { if (g != null && g.uid == uid) SYNC_GROUPS.remove(token); }   // only its owner
                else if (g == null) {
                    SyncGroup n = new SyncGroup(d.readStrongBinder(), uid);
                    try { n.group.linkToDeath(() -> { synchronized (SYNC_GROUPS) { SYNC_GROUPS.remove(token, n); } }, 0); SYNC_GROUPS.put(token, n); }
                    catch (android.os.RemoteException | NullPointerException e) { /* its process is gone */ }
                }
            }
            return true;
        }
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
            if (code == REMOVE) { if (w != null && w.uid == Binder.getCallingUid()) { ALL.remove(c); SensitiveContent.windowRemoved(c); } Life.changed(); return true; }
            if (w == null) {
                w = new W(); w.client = c; w.uid = Binder.getCallingUid(); w.pid = Binder.getCallingPid();
                try { c.linkToDeath(() -> { synchronized (ALL) { ALL.remove(c); } SensitiveContent.windowRemoved(c); }, 0); } catch (android.os.RemoteException e) { return true; }
                ALL.put(c, w);
            } else if (w.uid != Binder.getCallingUid()) return true;   // only the owner's process changes its window
            w.title = d.readString(); w.visible = d.readInt() != 0; w.ops = d.readStrongBinder(); w.focusable = d.readInt() != 0;
            w.token = d.readStrongBinder(); w.type = d.readInt(); w.flags = d.readInt(); w.frame.set(d.readInt(), d.readInt(), d.readInt(), d.readInt());
            if (!w.visible) Life.changed();
            float hz = rate(w.uid);
            if (hz > 0) frameRate(w.ops, hz);   // its first window: the uid's override (the vsyncs it gets from SurfaceFlinger)
        }
        return true;
    }

    /** SurfaceFlinger's frame rate overrides from the game service, per uid (GameManagerService's natives,
     *  broker/jni/servers_jni.c): [game mode, game default]. A game mode's rate wins (LayerHistory: gameModeFrameRateOverride
     *  first); 0 removes one. The processes of the uid get it through their window layer (vsync and display there). */
    private static final Map<Integer, float[]> RATES = new java.util.HashMap<>();
    static void frameRateOverride(int uid, int kind, float hz) {
        synchronized (ALL) {
            float[] r = RATES.computeIfAbsent(uid, k -> new float[2]);
            r[kind] = hz;
            if (r[0] == 0 && r[1] == 0) RATES.remove(uid);
            java.util.Set<IBinder> sent = new java.util.HashSet<>();
            for (W w : ALL.values()) if (w.uid == uid && w.ops != null && sent.add(w.ops)) frameRate(w.ops, rate(uid));
        }
    }
    private static float rate(int uid) {
        float[] r = RATES.get(uid);
        return r == null ? 0 : r[0] > 0 ? r[0] : r[1];
    }
    private static void frameRate(IBinder ops, float hz) {
        if (ops == null) return;
        Parcel p = Parcel.obtain(ops);   // a parcel for that binder (else BAD_VALUE)
        try { p.writeFloat(hz); ops.transact(FRAME_RATE, p, null, FLAG_ONEWAY); } catch (android.os.RemoteException e) { } finally { p.recycle(); }
    }

    private static void drop(int uid, Parcel r) {
        String[] o = WlFocus.takeOffer(uid);
        java.util.List<String> paths = new ArrayList<>();
        if (o != null && o[0].equals("text/uri-list")) {
            for (String l : o[1].split("\r?\n")) if (l.startsWith("file:")) paths.add(android.net.Uri.parse(l.trim()).getPath());
        } else if (o != null) try {   // FileTransfer portal: the files of the key, as paths this sandbox can open
            Dbus b = Dbus.session();
            try {
                Object v = b.call("org.freedesktop.portal.Documents", "/org/freedesktop/portal/documents", "org.freedesktop.portal.FileTransfer",
                        "RetrieveFiles", "sa{sv}", o[1].trim(), new java.util.HashMap<String, Object>())[0];
                if (v instanceof java.util.List) for (Object p : (java.util.List<?>) v) paths.add(String.valueOf(p));
                else if (v instanceof Object[]) for (Object p : (Object[]) v) paths.add(String.valueOf(p));
            } finally { b.close(); }
        } catch (Exception e) { D.log("broker: drop: FileTransfer: " + e); }
        String pkg = Broker.pm.getNameForUid(uid);
        java.util.List<android.net.Uri> uris = new ArrayList<>();
        java.util.List<String> types = new ArrayList<>();
        for (String p : paths) {
            java.io.File file = new java.io.File(p);
            try {
                android.net.Uri u = OtherFiles.forFile(android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY), file.getName());
                uris.add(u); types.add(OtherFiles.type(file.getName()));
            } catch (java.io.FileNotFoundException | RuntimeException e) { D.log("broker: drop for " + pkg + ": " + p + " not given: " + e.getMessage()); }
        }
        D.log("broker: drop for " + pkg + ": " + (o == null ? "nothing the desktop offered" : uris.size() + " of " + paths.size() + " file(s) from " + o[0]));
        r.writeInt(uris.size());
        for (int i = 0; i < uris.size(); i++) { r.writeString(uris.get(i).toString()); r.writeString(types.get(i)); }
        r.writeStrongBinder(uris.isEmpty() || pkg == null ? null : new DropPermissions(uid, pkg, uris).asBinder());
    }

    /** DragAndDropPermissionsHandler: read access to the dropped files for the target, given on take, taken back on release. */
    static final class DropPermissions extends com.android.internal.view.IDragAndDropPermissions.Stub {
        final int uid; final String pkg; final java.util.List<android.net.Uri> uris; boolean taken;
        DropPermissions(int u, String p, java.util.List<android.net.Uri> l) { uid = u; pkg = p; uris = l; }
        @Override public void take(IBinder activityToken) { takeTransient(); }
        @Override public synchronized void takeTransient() {
            if (taken || Binder.getCallingUid() != uid) return;
            taken = true;
            android.content.Intent i = new android.content.Intent().addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            android.content.ClipData c = android.content.ClipData.newRawUri("", uris.get(0));
            for (int n = 1; n < uris.size(); n++) c.addItem(new android.content.ClipData.Item(uris.get(n)));
            i.setClipData(c);
            long id = Binder.clearCallingIdentity();
            try { UriGrants.grantFromIntent(Process.SYSTEM_UID, i, uid, pkg); } finally { Binder.restoreCallingIdentity(id); }
        }
        @Override public synchronized void release() {
            if (!taken || Binder.getCallingUid() != uid) return;
            taken = false;
            long id = Binder.clearCallingIdentity();
            try { for (android.net.Uri u : uris) UriGrants.revoke(Process.SYSTEM_UID, pkg, u, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION); }
            finally { Binder.restoreCallingIdentity(id); }
        }
    }

    /** Life: the process shows a window (one without an activity, too). */
    /** Whether the window of client can have the focus: one of the list (a window layer's, not a windowless one of a
     *  SurfaceControlViewHost, as our header, Caption) without FLAG_NOT_FOCUSABLE. */
    /** WindowManagerInternal.getWindowName: the title of a window that is there, by its client token; null otherwise. */
    static String title(IBinder client) { synchronized (ALL) { W w = ALL.get(client); return w == null ? null : w.title != null ? w.title : ""; } }
    /** the window of this client token belongs to uid and is visible */
    static boolean shown(IBinder client, int uid) { synchronized (ALL) { W w = ALL.get(client); return w != null && w.uid == uid && w.visible; } }
    static boolean focusable(IBinder client) { synchronized (ALL) { W w = ALL.get(client); return w != null && w.focusable; } }
    static boolean shown(int pid) { synchronized (ALL) { return ALL.values().stream().anyMatch(w -> w.visible && w.pid == pid); } }

    static boolean shownByUid(int uid) { synchronized (ALL) { return ALL.values().stream().anyMatch(w -> w.visible && w.uid == uid); } }

    /** The window of one of the process' activities to the front (the desktop's activation token, or null). */
    static void raise(int pid, IBinder activity, String token) { op(pid, activity, token, RAISE); }
    /** The window of one of the process' activities minimized (moveTaskToBack). */
    static void minimize(int pid, IBinder activity) { op(pid, activity, null, MINIMIZE); }
    /** An activity became translucent (true) or opaque (Activity.setTranslucent). */
    static void translucent(int pid, IBinder activity, boolean through) { op(pid, activity, through ? "1" : null, TRANSLUCENT); }
    /** The window of one of the process' activities takes the screen or returns (Activity.requestFullscreenMode). */
    static void fullscreen(int pid, IBinder activity, boolean on) { op(pid, activity, on ? "1" : null, FULLSCREEN); }
    /** The window of one of the process' activities gets its icon again (setTaskDescription). */
    static void icon(int pid, IBinder activity) { op(pid, activity, null, ICON); }
    private static void op(int pid, IBinder activity, String token, int code) {
        IBinder r = null;
        synchronized (ALL) { for (W w : ALL.values()) if (w.pid == pid && w.ops != null) r = w.ops; }
        if (r == null) return;
        Parcel p = Parcel.obtain(r);
        try { p.writeStrongBinder(activity); if (code == RAISE || code == TRANSLUCENT || code == FULLSCREEN) p.writeString(token); r.transact(code, p, null, FLAG_ONEWAY); }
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
        if (java.util.Arrays.asList(args).contains("--proto")) { WindowsProto.dump(fd); return; }
        pw.println("WINDOW MANAGER WINDOWS (dumpsys window windows)");
        int i = 0;
        for (W w : windows()) {
            pw.println("  Window #" + i++ + " " + name(w) + ":");
            pw.println("    mOwnerUid=" + w.uid + " mSession pid=" + w.pid + " isVisible=" + w.visible);
        }
    }

    static final java.util.Map<Integer, Boolean> ignoreOrientation = new java.util.concurrent.ConcurrentHashMap<>();
    static final java.util.Map<Integer, String> fixedToUserRotation = new java.util.concurrent.ConcurrentHashMap<>();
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
            // the display is the desktop's output: its size in pixels (printInitialDisplaySize, no forced size); a client cannot
            // force another size on it
            else if (c.equals("size") && (args.length == 1 || args.length == 3 && args[1].equals("-d"))) {
                int[] d = WlFocus.display;
                if (display != android.view.Display.DEFAULT_DISPLAY || d == null) { new PrintWriter(new FileOutputStream(err), true).println("Error: no display " + display); rc = -1; }
                else pw.println("Physical size: " + d[0] + "x" + d[1]);
            }
            // its density: the desktop's (the scale of its output, as apps get it: Am.config); no forced density
            else if (c.equals("density") && (args.length == 1 || args.length == 3 && args[1].equals("-d"))) {
                if (display != android.view.Display.DEFAULT_DISPLAY) { new PrintWriter(new FileOutputStream(err), true).println("Error: no display " + display); rc = -1; }
                else pw.println("Physical density: " + Am.config().densityDpi);
            }
            // the rotation is the desktop's (the compositor's output transform); the mode set is kept per display for the
            // tests that set and restore it (runFixedToUserRotation), it changes nothing on the desktop
            else if (c.equals("fixed-to-user-rotation")) {
                if (args.length == 1 || args.length == 3 && args[1].equals("-d")) pw.println(fixedToUserRotation.getOrDefault(display, "default"));
                else if (java.util.Arrays.asList("enabled", "disabled", "default", "enabled_if_no_auto_rotation").contains(last)) {
                    ShellCmd.shellOnly(); fixedToUserRotation.put(display, last);
                } else { new PrintWriter(new FileOutputStream(err), true).println("Error: expecting enabled, disabled or default, but we get " + last); rc = -1; }
            }
            // ProtoLog text logging: Android 16 (PerfettoProtoLogImpl.onShellCommand) answers it as deprecated, on stdout
            else if (c.equals("logging")) {
                pw.println("Command deprecated. Please use 'cmd protolog_configuration' instead.");
                pw.println("Not handled, please use `adb shell dumpsys activity service SystemUIService WMShell` if you are looking for ProtoLog in WMShell");
                rc = -1;
            }
            else { new PrintWriter(new FileOutputStream(err), true).println("Unknown command (here: dump-visible-window-views, dismiss-keyguard, get/set-ignore-orientation-request, size, density, fixed-to-user-rotation, logging)"); rc = -1; }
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
