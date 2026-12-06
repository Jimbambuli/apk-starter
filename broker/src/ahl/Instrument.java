package ahl;

import android.app.Activity;
import android.app.IApplicationThread;
import android.app.IInstrumentationWatcher;
import android.content.ComponentName;
import android.content.pm.InstrumentationInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.os.RemoteException;
import android.os.UserHandle;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Instrumentation (`am instrument`: tests): ActivityManagerService.startInstrumentation for the shell. The target's processes
 * end, its new process is bound with the instrumentation and the watcher.
 */
final class Instrument {
    final ComponentName name; final Bundle args; final IInstrumentationWatcher watcher; final android.app.IUiAutomationConnection ui;
    Instrument(ComponentName name, Bundle args, IInstrumentationWatcher watcher, android.app.IUiAutomationConnection ui) { this.name = name; this.args = args; this.watcher = watcher; this.ui = ui; }
    private static final Map<Am.Start, Instrument> ACTIVE = new ConcurrentHashMap<>();   // attached
    private boolean done;
    /** Packages instrumented by another one (with their signature): they read its APK (Zygote: AHL_ALL_APKS). */
    static final java.util.Set<String> OF_OTHERS = ConcurrentHashMap.newKeySet();

    static InstrumentationInfo info(ComponentName c, int flags) {
        Pm.Pkg k = Broker.pm.byName.get(c.getPackageName());
        if (k != null) for (android.content.pm.PackageParser.Instrumentation i : k.p.instrumentation)
            if (i.info.name.equals(c.getClassName())) {   // as PackageInfoUtils.generateInstrumentationInfo
                InstrumentationInfo ii = new InstrumentationInfo(android.content.pm.PackageParser.generateInstrumentationInfo(i, flags));
                android.content.pm.ApplicationInfo a = Broker.pm.getApplicationInfo(k.name, 0, 0);
                ii.packageName = k.name;
                ii.sourceDir = a.sourceDir; ii.publicSourceDir = a.publicSourceDir; ii.splitNames = a.splitNames;
                ii.splitSourceDirs = a.splitSourceDirs; ii.splitPublicSourceDirs = a.splitPublicSourceDirs;
                ii.dataDir = a.dataDir; ii.deviceProtectedDataDir = a.deviceProtectedDataDir; ii.credentialProtectedDataDir = a.credentialProtectedDataDir;
                ii.primaryCpuAbi = a.primaryCpuAbi; ii.nativeLibraryDir = a.nativeLibraryDir;
                return ii;
            }
        return null;
    }
    static boolean start(ComponentName c, Bundle args, IInstrumentationWatcher w, android.app.IUiAutomationConnection ui) {
        InstrumentationInfo ii = info(c, 0);   // as AMS.startInstrumentation: an unknown one fails for any caller
        Pm.Pkg k = ii != null ? Broker.pm.byName.get(ii.targetPackage) : null;
        if (k == null) { report(w, c, "Unable to find instrumentation " + (ii == null ? "info" : "target package") + " for: " + c); return false; }
        if (UserHandle.getAppId(Binder.getCallingUid()) != Process.SHELL_UID) throw new SecurityException("startInstrumentation: shell only");
        boolean other = !k.name.equals(c.getPackageName());
        if (other && Broker.pm.checkSignatures(k.name, c.getPackageName(), 0) < 0)
            throw new SecurityException("Permission Denial: starting instrumentation " + c + " not allowed because package " + c.getPackageName()
                    + " does not have a signature matching the target " + k.name);
        long id = Binder.clearCallingIdentity();
        try {
            Am.stopAndWait(k, "start instr");
            if (other) OF_OTHERS.add(k.name); else OF_OTHERS.remove(k.name);
            String proc = ii.targetProcesses != null && !ii.targetProcesses.equals("*") ? ii.targetProcesses.split(",")[0] : k.p.applicationInfo.processName;
            synchronized (Am.PROCS) { Am.newProcess(k, proc, new Instrument(c, args, w, ui)); }
            return true;
        } catch (IOException e) { report(w, c, e.toString()); return false; }
        finally { Binder.restoreCallingIdentity(id); }
    }
    private static void report(IInstrumentationWatcher w, ComponentName c, String error) {
        if (w == null) return;   // an app's own call (Context.startInstrumentation) has no watcher
        Bundle b = new Bundle();
        b.putString("id", "ActivityManagerService");
        b.putString("Error", error);
        try { w.instrumentationStatus(c, -1, b); } catch (RemoteException e) { }
    }
    static boolean runs(Am.Start s) { return ACTIVE.containsKey(s); }   // work, as long as it goes on (Life)
    /** ActivityManagerInternal.getInstrumentationSourceUid: whether uid runs an instrumentation the shell started (only
     *  the shell starts them here), so the shell's permissions count for it where AOSP checks the instrumentation source. */
    static boolean fromShell(int uid) {
        for (Am.Start s : ACTIVE.keySet()) if (s.pkg.uid == uid && s.instrument.ui != null) return true;
        return false;
    }
    static void bound(Am.Start s) { ACTIVE.put(s, s.instrument); }
    static void finish(IApplicationThread t, int code, Bundle results) {
        for (Am.Start s : ACTIVE.keySet()) if (s.thread == t.asBinder()) {
            long id = Binder.clearCallingIdentity();
            try { done(s, code, results); Am.forceStop(s.pkg.name, "finished inst"); } finally { Binder.restoreCallingIdentity(id); }
        }
    }
    static void died(Am.Start s) {
        Bundle b = new Bundle();
        b.putString("shortMsg", "Process crashed.");
        done(s, Activity.RESULT_CANCELED, b);
    }
    private static void done(Am.Start s, int code, Bundle results) {
        ACTIVE.remove(s);
        Instrument i = s.instrument;
        synchronized (i) { if (i.done) return; i.done = true; }
        if (i.ui != null) Delegate.finished(s.pkg.uid);   // AMS.finishInstrumentationLocked: onInstrumentationFinished
        // ... and the shell's UiAutomationConnection is shut down: a UiAutomation the test left connected (it crashed or
        // never called disconnect) is unregistered, so the next test can register its own
        if (i.ui != null) try { i.ui.shutdown(); } catch (RemoteException | RuntimeException e) { }
        try { i.watcher.instrumentationFinished(i.name, code, results); } catch (RemoteException e) { }
    }

    /**
     * The shell's permissions lent to the target of an instrumentation it started (AccessCheckDelegateHelper and
     * AccessCheckDelegate's shell part): only the shell asks for it (UiAutomation's adoptShellPermissionIdentity in the
     * shell's process), one target at a time, until the shell takes them back or the instrumentation ends. Meanwhile the
     * permission checks of that uid and package answer for the shell, for all its permissions or the ones named (also
     * where the app holds one itself, as there); its app ops of those permissions count as the shell's.
     */
    static final class Delegate {
        final int uid; final String pkg; final String[] perms;   // perms null: all
        private Delegate(int uid, String pkg, String[] perms) { this.uid = uid; this.pkg = pkg; this.perms = perms; }
        private static volatile Delegate current;
        private static void shellOnly(String what) {
            int app = UserHandle.getAppId(Binder.getCallingUid());
            if (app != Process.SHELL_UID && app != Process.ROOT_UID) throw new SecurityException("Only the shell can " + what);
        }
        static void start(int uid, String[] perms) {
            shellOnly("delegate its permissions");
            synchronized (ACTIVE) {
                Delegate d = current;
                if (d != null && d.uid != uid) throw new SecurityException("Shell can delegate permissions only to one instrumentation at a time");
                for (Am.Start s : ACTIVE.keySet()) {
                    if (s.pkg.uid != uid) continue;
                    if (s.instrument.ui == null) throw new SecurityException("Shell can delegate its permissions only to an instrumentation started from the shell");
                    current = new Delegate(uid, s.pkg.name, perms);
                    D.log("broker: shell permissions to uid " + uid + ": " + (perms == null ? "all" : String.join(" ", perms)));
                    return;
                }
            }
        }
        static void stop() {
            shellOnly("delegate its permissions");
            synchronized (ACTIVE) { current = null; }
        }
        static java.util.List<String> names() {
            shellOnly("get delegated permissions");
            Delegate d = current;
            return d == null ? java.util.Collections.emptyList() : d.perms == null ? null : java.util.List.of(d.perms);   // null: all
        }
        static void finished(int uid) { synchronized (ACTIVE) { if (current != null && current.uid == uid) current = null; } }
        private boolean lends(String p) { return perms == null || java.util.Arrays.asList(perms).contains(p); }
        static boolean forUid(int uid, String p) { Delegate d = current; return d != null && uid != Process.SHELL_UID && d.uid == uid && d.lends(p); }
        static boolean forPackage(String pkg, String p) { Delegate d = current; return d != null && d.pkg.equals(pkg) && d.lends(p); }
        /** isDelegateOp: all, an op without a permission, or one of an op's permission lent. */
        static boolean forOp(int uid, int op) {
            Delegate d = current;
            if (d == null || d.uid != uid) return false;
            String p = android.app.AppOpsManager.opToPermission(op);
            return d.perms == null || p == null || d.lends(p);
        }
    }

    /**
     * The accessibility connection of a test's UiAutomation in the broker (AccessibilityManagerService's UiAutomationManager,
     * registered by Accessibility.registerUiTestAutomationService): its service info, which the test may change (UiDevice
     * sets its flags); its events; its window and node queries (AbstractAccessibilityServiceConnection), which go to the
     * window's interaction connection (Accessibility) with a callback of the broker that hands the answer on
     * (replaceCallbackIfNeeded's place). Magnification, gestures, global actions: not there (unimplemented).
     */
    static final class A11y extends android.accessibilityservice.IAccessibilityServiceConnection.Stub {
        static final int ID = 1;   // the connection id given to the client's init
        private static final float[] IDENTITY = new float[] {1, 0, 0, 0, 1, 0, 0, 0, 1};   // no magnification, no transform
        private android.accessibilityservice.AccessibilityServiceInfo info;
        final android.accessibilityservice.IAccessibilityServiceClient client;
        A11y(android.accessibilityservice.IAccessibilityServiceClient client, android.accessibilityservice.AccessibilityServiceInfo info) {
            super(new android.os.PermissionEnforcer() {});   // its two enforced methods are not answered here
            this.client = client; this.info = info;
        }
        /** UiAutomationConnection.registerUiTestAutomationServiceLocked: the service info of a test's UiAutomation. */
        static android.accessibilityservice.AccessibilityServiceInfo info(int flags) {
            android.accessibilityservice.AccessibilityServiceInfo info = new android.accessibilityservice.AccessibilityServiceInfo();
            info.eventTypes = android.view.accessibility.AccessibilityEvent.TYPES_ALL_MASK;
            info.feedbackType = android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_GENERIC;
            info.flags |= android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                    | android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                    | android.accessibilityservice.AccessibilityServiceInfo.FLAG_FORCE_DIRECT_BOOT_AWARE;
            info.setCapabilities(android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT
                    | android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_TOUCH_EXPLORATION
                    | android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_FILTER_KEY_EVENTS);
            if ((flags & android.app.UiAutomation.FLAG_NOT_ACCESSIBILITY_TOOL) == 0) info.setAccessibilityTool(true);
            return info;
        }
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw new UnsupportedOperationException("UiAutomation accessibility " + code); }
        }
        public synchronized android.accessibilityservice.AccessibilityServiceInfo getServiceInfo() { return info; }
        public void setServiceInfo(android.accessibilityservice.AccessibilityServiceInfo i) {
            if (i == null) return;
            synchronized (this) { info = i; }
            Accessibility.service().changed();   // the clients' relevant event types
        }

        /** notifyAccessibilityEventInternal: the event types the test asked for. */
        void event(android.view.accessibility.AccessibilityEvent e) {
            if ((getServiceInfo().eventTypes & e.getEventType()) == 0) return;
            e.setConnectionId(ID); e.setSealed(true);
            try { client.onAccessibilityEvent(e, true); } catch (RemoteException x) { }
        }
        /** mFetchFlags (setDynamicallyConfigurableProperties) */
        private int fetchFlags() {
            android.accessibilityservice.AccessibilityServiceInfo i = getServiceInfo();
            int f = 0;
            if ((i.flags & android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS) != 0) f |= android.view.accessibility.AccessibilityNodeInfo.FLAG_SERVICE_REQUESTS_INCLUDE_NOT_IMPORTANT_VIEWS;
            if ((i.flags & android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS) != 0) f |= android.view.accessibility.AccessibilityNodeInfo.FLAG_SERVICE_REQUESTS_REPORT_VIEW_IDS;
            if (i.isAccessibilityTool()) f |= android.view.accessibility.AccessibilityNodeInfo.FLAG_SERVICE_IS_ACCESSIBILITY_TOOL;
            return f;
        }
        /** canRetrieveWindowsLocked: the test asked for the windows. */
        private boolean windowsAllowed() { return (getServiceInfo().flags & android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0; }

        /** The answers of the window to the test (replaceCallbackIfNeeded's place). */
        private static android.view.accessibility.IAccessibilityInteractionConnectionCallback relay(android.view.accessibility.IAccessibilityInteractionConnectionCallback to) {
            return new android.view.accessibility.IAccessibilityInteractionConnectionCallback.Stub() {
                public void setFindAccessibilityNodeInfoResult(android.view.accessibility.AccessibilityNodeInfo i, int id) throws RemoteException { to.setFindAccessibilityNodeInfoResult(i, id); }
                public void setFindAccessibilityNodeInfosResult(java.util.List<android.view.accessibility.AccessibilityNodeInfo> l, int id) throws RemoteException { to.setFindAccessibilityNodeInfosResult(l, id); }
                public void setPrefetchAccessibilityNodeInfoResult(java.util.List<android.view.accessibility.AccessibilityNodeInfo> l, int id) throws RemoteException { to.setPrefetchAccessibilityNodeInfoResult(l, id); }
                public void setPerformAccessibilityActionResult(boolean ok, int id) throws RemoteException { to.setPerformAccessibilityActionResult(ok, id); }
                public void sendTakeScreenshotOfWindowError(int code, int id) throws RemoteException { to.sendTakeScreenshotOfWindowError(code, id); }
                public void sendAttachOverlayResult(int result, int id) throws RemoteException { to.sendAttachOverlayResult(result, id); }
            };
        }
        public String[] findAccessibilityNodeInfoByAccessibilityId(int window, long node, int id, android.view.accessibility.IAccessibilityInteractionConnectionCallback cb,
                int flags, long tid, Bundle args) throws RemoteException {
            Accessibility.Conn c = Accessibility.service().window(window);
            if (c == null) return null;
            c.remote.findAccessibilityNodeInfoByAccessibilityId(node, null, id, relay(cb), fetchFlags() | flags, Binder.getCallingPid(), tid, null, IDENTITY, args);
            return new String[] { c.pkg };
        }
        public String[] findAccessibilityNodeInfosByText(int window, long node, String text, int id, android.view.accessibility.IAccessibilityInteractionConnectionCallback cb, long tid) throws RemoteException {
            Accessibility.Conn c = Accessibility.service().window(window);
            if (c == null) return null;
            c.remote.findAccessibilityNodeInfosByText(node, text, null, id, relay(cb), fetchFlags(), Binder.getCallingPid(), tid, null, IDENTITY);
            return new String[] { c.pkg };
        }
        public String[] findAccessibilityNodeInfosByViewId(int window, long node, String view, int id, android.view.accessibility.IAccessibilityInteractionConnectionCallback cb, long tid) throws RemoteException {
            Accessibility.Conn c = Accessibility.service().window(window);
            if (c == null) return null;
            c.remote.findAccessibilityNodeInfosByViewId(node, view, null, id, relay(cb), fetchFlags(), Binder.getCallingPid(), tid, null, IDENTITY);
            return new String[] { c.pkg };
        }
        public String[] findFocus(int window, long node, int type, int id, android.view.accessibility.IAccessibilityInteractionConnectionCallback cb, long tid) throws RemoteException {
            Accessibility.Conn c = Accessibility.service().window(window);
            if (c == null) return null;
            c.remote.findFocus(node, type, null, id, relay(cb), fetchFlags(), Binder.getCallingPid(), tid, null, IDENTITY);
            return new String[] { c.pkg };
        }
        public String[] focusSearch(int window, long node, int dir, int id, android.view.accessibility.IAccessibilityInteractionConnectionCallback cb, long tid) throws RemoteException {
            Accessibility.Conn c = Accessibility.service().window(window);
            if (c == null) return null;
            c.remote.focusSearch(node, dir, null, id, relay(cb), fetchFlags(), Binder.getCallingPid(), tid, null, IDENTITY);
            return new String[] { c.pkg };
        }
        public boolean performAccessibilityAction(int window, long node, int action, Bundle args, int id, android.view.accessibility.IAccessibilityInteractionConnectionCallback cb, long tid) throws RemoteException {
            Accessibility.Conn c = Accessibility.service().window(window);
            if (c == null) return false;
            c.remote.performAccessibilityAction(node, action, args, id, relay(cb), fetchFlags(), Binder.getCallingPid(), tid);
            return true;
        }
        public android.view.accessibility.AccessibilityWindowInfo.WindowListSparseArray getWindows() {
            if (!windowsAllowed()) return null;
            android.view.accessibility.AccessibilityWindowInfo.WindowListSparseArray a = new android.view.accessibility.AccessibilityWindowInfo.WindowListSparseArray();
            a.put(android.view.Display.DEFAULT_DISPLAY, Accessibility.service().windows(ID));
            return a;
        }
        public android.view.accessibility.AccessibilityWindowInfo getWindow(int window) {
            if (!windowsAllowed()) return null;
            for (android.view.accessibility.AccessibilityWindowInfo w : Accessibility.service().windows(ID)) if (w.getId() == window) return w;
            return null;
        }
    }

    /** UiAutomation of a test, in the shell's process (UiAutomationConnection): accessibility (A11y) unless the test
     *  connects with FLAG_DONT_USE_ACCESSIBILITY; input events; the shell's permissions for the test (Delegate) as there,
     *  only for the uid that connected. */
    static final class Ui extends android.app.IUiAutomationConnection.Stub {
        private int owner = -1;
        private android.accessibilityservice.IAccessibilityServiceClient a11y;   // registered with the broker's accessibility
        private final Binder token = new Binder();   // UiAutomationConnection.mToken
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw new UnsupportedOperationException("UiAutomation " + code); }
        }
        /** throwIfCalledByNotTrustedUidLocked, throwIfNotConnectedLocked */
        private synchronized void trusted() {
            int u = Binder.getCallingUid();
            if (u != owner && owner != Process.SYSTEM_UID && u != Process.ROOT_UID) throw new SecurityException("Calling from not trusted UID!");
        }
        public void connect(android.accessibilityservice.IAccessibilityServiceClient client, int flags) throws RemoteException {
            synchronized (this) {
                if (owner != -1) throw new IllegalStateException("Already connected.");
                owner = Binder.getCallingUid();
            }
            if ((flags & android.app.UiAutomation.FLAG_DONT_USE_ACCESSIBILITY) != 0) return;   // the test does not wait for an init then
            accessibility().registerUiTestAutomationService(token, client, A11y.info(flags), UserHandle.getUserId(owner), flags);
            synchronized (this) { a11y = client; }
        }
        public void disconnect() throws RemoteException {
            android.accessibilityservice.IAccessibilityServiceClient c;
            synchronized (this) { owner = -1; c = a11y; a11y = null; }
            if (c != null) accessibility().unregisterUiTestAutomationService(c);
        }
        private static android.view.accessibility.IAccessibilityManager accessibility() throws RemoteException {
            return android.view.accessibility.IAccessibilityManager.Stub.asInterface(D.brokerSm.getService(android.content.Context.ACCESSIBILITY_SERVICE));
        }
        /** UiAutomationConnection.shutdown (AMS, the instrumentation finished): disconnect if still connected. */
        public void shutdown() throws RemoteException {
            boolean connected;
            synchronized (this) { connected = owner != -1; }
            if (connected) disconnect();
        }
        public boolean injectInputEvent(android.view.InputEvent e, boolean sync, boolean anim) {
            return android.hardware.input.InputManagerGlobal.getInstance().injectInputEvent(e, sync ? 2 : 0);
        }
        public void syncInputTransactions(boolean anim) {}
        /** The display's rotation is the desktop's (the compositor's output transform), which a Wayland client does not
         *  set: not frozen, as UiAutomationConnection when the window manager does not answer (false). */
        public boolean setRotation(int rotation) { trusted(); return false; }
        /** SurfaceFlinger's animation frame statistics count the frames of window animations; windows here are animated by
         *  the desktop's compositor, not by this system, so there are none (frame count 0). */
        public void clearWindowAnimationFrameStats() { trusted(); }
        public android.view.WindowAnimationFrameStats getWindowAnimationFrameStats() { trusted(); return new android.view.WindowAnimationFrameStats(); }
        /** The display's picture is the desktop's, which a Wayland client does not read (the Screenshot portal asks the
         *  user): no capture, as UiAutomationConnection when captureDisplay cannot (UiAutomation.takeScreenshot: null). */
        public boolean takeScreenshot(android.graphics.Rect crop, android.window.ScreenCaptureInternal.ScreenCaptureListener l, int displayId) {
            return false;
        }
        /** The app whose layer it is draws the picture (vendor/ahl/composer: for the shell). */
        public boolean takeSurfaceControlScreenshot(android.view.SurfaceControl sc, android.window.ScreenCaptureInternal.ScreenCaptureListener l) {
            return android.window.ScreenCaptureInternal.captureLayers(new android.window.ScreenCaptureInternal.LayerCaptureArgs.Builder(sc).setChildrenOnly(false).build(), l) == 0;
        }
        public void executeShellCommand(String c, android.os.ParcelFileDescriptor sink, android.os.ParcelFileDescriptor source) {
            executeShellCommandWithStderr(c, sink, source, null);
        }
        /** The shell's scripts that only call `cmd SERVICE` (am, pm, settings, wm, appops, device_config, telecom on the device). */
        private static final Map<String, String> SCRIPTS = Map.of("am", "activity", "pm", "package", "settings", "settings", "wm", "window", "appops", "appops", "input", "input",
                "device_config", "device_config", "telecom", "telecom");
        /**
         * UiAutomationConnection.executeShellCommandWithStderr: the shell runs the command (split at white space, as
         * Runtime.exec) in the background, its output goes into the pipes, which close at its end. Here the shell's
         * commands are its binder calls: `cmd SERVICE ARGS` (Binder.shellCommand of the broker's service), `dumpsys
         * SERVICE ARGS` and the scripts above. Other programs are not there: as an exec that fails.
         */
        public void executeShellCommandWithStderr(String c, android.os.ParcelFileDescriptor sink, android.os.ParcelFileDescriptor source,
                android.os.ParcelFileDescriptor err) {
            trusted();
            java.util.List<String> a = new java.util.ArrayList<>();
            for (java.util.StringTokenizer t = new java.util.StringTokenizer(c); t.hasMoreTokens(); ) a.add(t.nextToken());
            if (a.size() == 3 && a.get(0).equals("svc") && a.get(1).equals("wifi") && (a.get(2).equals("enable") || a.get(2).equals("disable"))) {
                String on = a.get(2) + "d";   // AOSP's svc script: `svc wifi enable|disable` is `cmd wifi set-wifi-enabled enabled|disabled`
                a.clear();
                a.addAll(java.util.List.of("cmd", "wifi", "set-wifi-enabled", on));
            }
            String prog = a.isEmpty() ? "" : a.remove(0);
            D.log("shell: command " + c);
            if (FILE_PROGRAMS.contains(prog)) {
                new Thread(() -> {
                    try (android.os.ParcelFileDescriptor nul = android.os.ParcelFileDescriptor.open(new java.io.File("/dev/null"), android.os.ParcelFileDescriptor.MODE_READ_WRITE)) {
                        java.io.PrintStream e = new java.io.PrintStream(new java.io.FileOutputStream(err != null ? err.getFileDescriptor() : nul.getFileDescriptor()), true);
                        try {
                            program(prog, a, new java.io.FileInputStream(source != null ? source.getFileDescriptor() : nul.getFileDescriptor()),
                                    new java.io.PrintStream(new java.io.FileOutputStream(sink != null ? sink.getFileDescriptor() : nul.getFileDescriptor()), true));
                        } catch (Exception x) { e.println(prog + ": " + x.getMessage()); D.log("shell: " + c + ": " + x); }
                    } catch (IOException x) { D.log("shell: " + c + ": " + x); }
                    finally { close(sink, source, err); }
                }, "shell command").start();
                return;
            }
            boolean dump = prog.equals("dumpsys");
            if (!dump && !prog.equals("cmd") && !SCRIPTS.containsKey(prog)) {
                close(sink, source, err);
                throw new RuntimeException("Error running shell command '" + c + "'", new IOException("Cannot run program \"" + prog + "\""));
            }
            String svc = SCRIPTS.containsKey(prog) ? SCRIPTS.get(prog) : a.isEmpty() ? "" : a.remove(0);
            String[] args = a.toArray(new String[0]);
            new Thread(() -> {
                try (android.os.ParcelFileDescriptor nul = android.os.ParcelFileDescriptor.open(new java.io.File("/dev/null"), android.os.ParcelFileDescriptor.MODE_READ_WRITE)) {
                    java.io.FileDescriptor out = sink != null ? sink.getFileDescriptor() : nul.getFileDescriptor();
                    java.io.FileDescriptor in = source != null ? source.getFileDescriptor() : nul.getFileDescriptor();
                    java.io.FileDescriptor e = err != null ? err.getFileDescriptor() : nul.getFileDescriptor();
                    android.os.IBinder b = D.brokerSm.checkService(svc);
                    if (b == null) { new java.io.PrintWriter(new java.io.FileOutputStream(e), true).println("cmd: Can't find service: " + svc); return; }
                    if (dump) { b.dump(out, args); return; }
                    java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                    b.shellCommand(in, out, e, args, null, new android.os.ResultReceiver(null) { @Override protected void onReceiveResult(int code, Bundle d) { done.countDown(); } });
                    done.await();
                } catch (Exception x) {
                    D.log("shell: " + c + ": " + x);
                } finally { close(sink, source, err); }
            }, "shell command").start();
        }
        private static void close(android.os.ParcelFileDescriptor... l) { for (android.os.ParcelFileDescriptor p : l) if (p != null) try { p.close(); } catch (IOException e) { } }

        /** The shell's file programs CTS uses on the shared storage (toybox mkdir, dd, sync), toolbox getprop, AOSP's `appwidget` and `content`
         *  command (frameworks/base/cmds/content: delete, update, insert, query with --uri, --where, --bind NAME:TYPE:VALUE,
         *  --projection A:B, --sort),
         *  run as the shell (uid 2000) in its sandbox, which has the shared storage as on Android. */
        static final java.util.Set<String> FILE_PROGRAMS = java.util.Set.of("mkdir", "dd", "sync", "content", "getprop", "appwidget");
        static void program(String prog, java.util.List<String> a, java.io.InputStream in, java.io.PrintStream out) throws Exception {
            switch (prog) {
                case "sync": return;   // writes are on the disk's page cache already, as after fsync for the next reader
                case "getprop": {   // toolbox getprop NAME [DEFAULT]: the value, else DEFAULT (empty); the list of all is not here
                    if (a.isEmpty() || a.get(0).startsWith("-")) throw new IllegalArgumentException("only NAME [DEFAULT] is supported here");
                    if (a.size() > 2) throw new IllegalArgumentException("Max 2 arguments (see \"getprop --help\")");
                    out.println(android.os.SystemProperties.get(a.get(0), a.size() == 2 ? a.get(1) : ""));
                    return;
                }
                case "mkdir": {
                    boolean p = a.remove("-p");
                    for (String d : a) {
                        java.io.File f = new java.io.File(d);
                        if (p ? !f.isDirectory() && !f.mkdirs() : !f.mkdir()) throw new IOException("cannot create directory '" + d + "'");
                    }
                    return;
                }
                case "dd": {   // dd [if=FILE] [of=FILE] [bs=N]: stdin/stdout by default
                    String src = null, dst = null;
                    for (String x : a) { if (x.startsWith("if=")) src = x.substring(3); else if (x.startsWith("of=")) dst = x.substring(3); }
                    try (java.io.InputStream i = src != null ? new java.io.FileInputStream(src) : in;
                         java.io.OutputStream o = dst != null ? new java.io.FileOutputStream(dst) : out) {
                        i.transferTo(o);
                    }
                    return;
                }
                case "appwidget": {   // frameworks/base/cmds/appwidget (CTS: grantbind for its test package)
                    a.add(0, prog);
                    Shell.appWidget(a.toArray(new String[0]), out);
                    return;
                }
                case "content": {
                    String op = a.isEmpty() ? "" : a.remove(0);
                    android.net.Uri uri = null; String where = null, sort = null; String[] proj = null;
                    android.content.ContentValues v = new android.content.ContentValues();
                    for (int i = 0; i < a.size(); i++) switch (a.get(i)) {
                        case "--user": i++; break;   // only user 0 exists
                        case "--uri": uri = android.net.Uri.parse(a.get(++i)); break;
                        case "--where": where = a.get(++i); break;
                        case "--projection": proj = a.get(++i).split("[\\s]*:[\\s]*"); break;
                        case "--sort": sort = a.get(++i); break;
                        case "--bind": bind(v, a.get(++i)); break;
                        default: throw new IllegalArgumentException("Unsupported argument: " + a.get(i));
                    }
                    if (uri == null) throw new IllegalArgumentException("Content provider URI not specified. Did you specify --uri argument?");
                    if (Shell.ctx == null) throw new IllegalStateException("no context");
                    android.content.ContentResolver r = Shell.ctx.getContentResolver();
                    switch (op) {
                        case "delete": r.delete(uri, where, null); return;
                        case "update": r.update(uri, v, where, null); return;
                        case "insert": r.insert(uri, v); return;
                        case "query": {   // Content.java QueryCommand, as com.android.shell: "Row: N col=value, ..." or "No result found."
                            android.content.IContentProvider p = r.acquireUnstableProvider(uri);
                            if (p == null) throw new IllegalStateException("Could not find provider: " + uri.getAuthority());
                            android.content.AttributionSource as = new android.content.AttributionSource.Builder(android.os.Process.myUid())
                                    .setPackageName("com.android.shell").build();
                            try (android.database.Cursor c = p.query(as, uri, proj, android.content.ContentResolver.createSqlQueryBundle(where, null, sort), null)) {
                                if (c == null || !c.moveToFirst()) { out.println("No result found."); return; }
                                int n = 0;
                                do {
                                    StringBuilder s = new StringBuilder("Row: ").append(n++).append(' ');
                                    for (int k = 0; k < c.getColumnCount(); k++) {
                                        if (k > 0) s.append(", ");
                                        s.append(c.getColumnName(k)).append('=');
                                        switch (c.getType(k)) {
                                            case android.database.Cursor.FIELD_TYPE_FLOAT: s.append(c.getFloat(k)); break;
                                            case android.database.Cursor.FIELD_TYPE_INTEGER: s.append(c.getLong(k)); break;
                                            case android.database.Cursor.FIELD_TYPE_STRING: s.append(c.getString(k)); break;
                                            case android.database.Cursor.FIELD_TYPE_BLOB: s.append("BLOB"); break;
                                            default: s.append("NULL");
                                        }
                                    }
                                    out.println(s);
                                } while (c.moveToNext());
                            } finally { r.releaseUnstableProvider(p); }
                            return;
                        }
                        default: throw new IllegalArgumentException("Unsupported operation: " + op);
                    }
                }
            }
        }
        /** Content.java's --bind COLUMN:TYPE:VALUE (s, i, l, f, d, b; n: null) */
        static void bind(android.content.ContentValues v, String b) {
            int c1 = b.indexOf(':'), c2 = b.indexOf(':', c1 + 1);
            if (c1 < 0 || c2 < 0) throw new IllegalArgumentException("Binding not well formed: " + b);
            String k = b.substring(0, c1), t = b.substring(c1 + 1, c2), s = b.substring(c2 + 1);
            switch (t) {
                case "s": v.put(k, s); break;
                case "i": v.put(k, Integer.parseInt(s)); break;
                case "l": v.put(k, Long.parseLong(s)); break;
                case "f": v.put(k, Float.parseFloat(s)); break;
                case "d": v.put(k, Double.parseDouble(s)); break;
                case "b": v.put(k, Boolean.parseBoolean(s)); break;
                case "n": v.putNull(k); break;
                default: throw new IllegalArgumentException("Unsupported type: " + t);
            }
        }
        public void adoptShellPermissionIdentity(int uid, String[] p) throws RemoteException {
            trusted();
            android.app.ActivityManager.getService().startDelegateShellPermissionIdentity(uid, p);
        }
        public void dropShellPermissionIdentity() throws RemoteException {
            trusted();
            android.app.ActivityManager.getService().stopDelegateShellPermissionIdentity();
        }
        /** UiAutomationConnection.grant/revokeRuntimePermission: the permission manager, called as the shell. */
        public void grantRuntimePermission(String pkg, String perm, int userId) throws RemoteException {
            trusted();
            android.app.ActivityThread.getPermissionManager()
                    .grantRuntimePermission(pkg, perm, android.companion.virtual.VirtualDeviceManager.PERSISTENT_DEVICE_ID_DEFAULT, userId);
        }
        public void revokeRuntimePermission(String pkg, String perm, int userId) throws RemoteException {
            trusted();
            android.app.ActivityThread.getPermissionManager()
                    .revokeRuntimePermission(pkg, perm, android.companion.virtual.VirtualDeviceManager.PERSISTENT_DEVICE_ID_DEFAULT, userId, null);
        }
        public java.util.List<String> getAdoptedShellPermissions() throws RemoteException {
            trusted();
            return android.app.ActivityManager.getService().getDelegatedShellPermissions();
        }
    }

    /** Shell: instrument [-e KEY VALUE]... PACKAGE/RUNNER, output as `am instrument -r -w`. */
    static int shell(String[] a) throws Exception {
        Bundle args = new Bundle();
        int i = 1;
        for (; i < a.length && a[i].startsWith("-"); i++) if (a[i].equals("-e")) { args.putString(a[i + 1], a[i + 2]); i += 2; }
        ComponentName c = i < a.length ? ComponentName.unflattenFromString(a[i]) : null;
        if (c == null) { Shell.log("Error: no component"); return 1; }
        java.util.concurrent.CountDownLatch end = new java.util.concurrent.CountDownLatch(1);
        IInstrumentationWatcher.Stub w = new IInstrumentationWatcher.Stub() {
            public void instrumentationStatus(ComponentName n, int code, Bundle r) { print("INSTRUMENTATION_STATUS: ", r); Shell.log("INSTRUMENTATION_STATUS_CODE: " + code); }
            public void instrumentationFinished(ComponentName n, int code, Bundle r) { print("INSTRUMENTATION_RESULT: ", r); Shell.log("INSTRUMENTATION_CODE: " + code); end.countDown(); }
        };
        if (!android.app.ActivityManager.getService().startInstrumentation(c, null, 0, args, w, new Ui(), 0, null)) { Shell.log("INSTRUMENTATION_FAILED: " + c.flattenToString()); return 1; }
        end.await();
        return 0;
    }
    @SuppressWarnings("deprecation")
    private static void print(String prefix, Bundle b) { if (b != null) for (String k : new java.util.TreeSet<>(b.keySet())) Shell.log(prefix + k + "=" + b.get(k)); }
}
