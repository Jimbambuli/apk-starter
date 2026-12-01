package probe;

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
    /** Packages instrumented by another one (with their signature): they read its APK (Zygote: WEGC_ALL_APKS). */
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
        if (UserHandle.getAppId(Binder.getCallingUid()) != Process.SHELL_UID) throw new SecurityException("startInstrumentation: shell only");
        InstrumentationInfo ii = info(c, 0);
        Pm.Pkg k = ii != null ? Broker.pm.byName.get(ii.targetPackage) : null;
        if (k == null) { report(w, c, "Unable to find instrumentation " + (ii == null ? "info" : "target package") + " for: " + c); return false; }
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
        Bundle b = new Bundle();
        b.putString("id", "ActivityManagerService");
        b.putString("Error", error);
        try { w.instrumentationStatus(c, -1, b); } catch (RemoteException e) { }
    }
    static boolean runs(Am.Start s) { return ACTIVE.containsKey(s); }   // work, as long as it goes on (Life)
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
        try { i.watcher.instrumentationFinished(i.name, code, results); } catch (RemoteException e) { }
    }

    /** UiAutomation of a test, in the shell's process: no accessibility, no permissions of the shell, no commands; input events. */
    static final class Ui extends android.app.IUiAutomationConnection.Stub {
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw new UnsupportedOperationException("UiAutomation " + code); }
        }
        public void connect(android.accessibilityservice.IAccessibilityServiceClient client, int flags) throws RemoteException { client.init(null, 1, new Binder()); }
        public void disconnect() {}
        public void shutdown() {}
        public boolean injectInputEvent(android.view.InputEvent e, boolean sync, boolean anim) {
            return android.hardware.input.InputManagerGlobal.getInstance().injectInputEvent(e, sync ? 2 : 0);
        }
        public void syncInputTransactions(boolean anim) {}
        /** The app whose layer it is draws the picture (vendor/weg-c/composer: for the shell). */
        public boolean takeSurfaceControlScreenshot(android.view.SurfaceControl sc, android.window.ScreenCaptureInternal.ScreenCaptureListener l) {
            return android.window.ScreenCaptureInternal.captureLayers(new android.window.ScreenCaptureInternal.LayerCaptureArgs.Builder(sc).setChildrenOnly(false).build(), l) == 0;
        }
        public void executeShellCommand(String c, android.os.ParcelFileDescriptor sink, android.os.ParcelFileDescriptor source) { close(sink, source); }
        public void executeShellCommandWithStderr(String c, android.os.ParcelFileDescriptor sink, android.os.ParcelFileDescriptor source, android.os.ParcelFileDescriptor err) { close(sink, source, err); }
        private static void close(android.os.ParcelFileDescriptor... l) { for (android.os.ParcelFileDescriptor p : l) if (p != null) try { p.close(); } catch (IOException e) { } }
        public void adoptShellPermissionIdentity(int uid, String[] p) {}
        public void dropShellPermissionIdentity() {}
        public java.util.List<String> getAdoptedShellPermissions() { return new java.util.ArrayList<>(); }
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
