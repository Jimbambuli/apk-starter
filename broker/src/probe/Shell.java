package probe;

import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The shell's package commands (uid 2000, as `pm`/`am` of PackageManagerShellCommand/ActivityManagerShellCommand), for
 * the command line apk-starter (broker/apk-starter): through the same public APIs as any installer, the broker checks
 * as for every caller (the shell holds INSTALL_PACKAGES and DELETE_PACKAGES).
 *   install SIZE...   the APK parts one after the other on stdin (as `pm install -S SIZE`), one session: base + splits
 *   uninstall PACKAGE | list | start PACKAGE
 *   shutdown [idle]   IPowerManager.shutdown, as `svc power shutdown`: the broker and its apps end; idle: fails if one has work
 * Prints Success / Failure [MESSAGE] as pm does; exit code 0 on success.
 * Debugging (apk-starter-debug), as the shell's commands of the same names on Android:
 *   dumpsys SERVICE [ARGS]   Binder.dump of the broker's service (e.g. activity top, window windows)
 *   cmd SERVICE ARGS...      Binder.shellCommand of the broker's service (e.g. window dump-visible-window-views)
 *   input tap X Y | input swipe X1 Y1 X2 Y2 [MS] | input keyevent KEY...   InputManager.injectInputEvent (InputShellCommand)
 */
final class Shell {
    static void log(String s) { System.out.println(s); System.out.flush(); }

    /** LocalIntentReceiver: the result of a session or uninstall, sent to this process by the broker. */
    static final class Receiver {
        final LinkedBlockingQueue<Intent> q = new LinkedBlockingQueue<>();
        final android.content.IIntentSender.Stub binder = new android.content.IIntentSender.Stub() {
            @Override public void send(int code, Intent intent, String resolvedType, android.os.IBinder allowlistToken,
                    android.content.IIntentReceiver finished, String requiredPermission, android.os.Bundle options) { q.offer(intent); }
        };
        IntentSender sender() { return new IntentSender((android.content.IIntentSender) binder); }
        Intent result() throws InterruptedException {
            Intent i = q.poll(10, TimeUnit.MINUTES);
            if (i == null) throw new IllegalStateException("no answer from the broker");
            return i;
        }
    }

    static int status(Intent r) {
        int st = r.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (st == PackageInstaller.STATUS_SUCCESS) { log("Success"); return 0; }
        log("Failure [" + r.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) + "]");
        return 1;
    }

    static int run(Context c, String[] a) throws Exception {
        PackageManager pm = c.getPackageManager();
        switch (a.length == 0 ? "" : a[0]) {
            case "install": {
                PackageInstaller pi = pm.getPackageInstaller();
                PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                int id = pi.createSession(p);
                Receiver rc = new Receiver();
                try (PackageInstaller.Session s = pi.openSession(id)) {
                    InputStream in = System.in;
                    byte[] buf = new byte[1 << 16];
                    for (int i = 1; i < a.length; i++) {
                        long left = Long.parseLong(a[i]);
                        try (OutputStream o = s.openWrite(i + ".apk", 0, left)) {
                            while (left > 0) {
                                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                                if (n < 0) throw new java.io.EOFException("stdin ended " + left + " bytes early (part " + i + ")");
                                o.write(buf, 0, n); left -= n;
                            }
                            s.fsync(o);
                        }
                    }
                    s.commit(rc.sender());
                }
                return status(rc.result());
            }
            case "uninstall": {
                Receiver rc = new Receiver();
                pm.getPackageInstaller().uninstall(a[1], rc.sender());
                return status(rc.result());
            }
            case "list":
                for (PackageInfo i : pm.getInstalledPackages(0))
                    log(i.packageName + " " + i.versionName + " (" + i.getLongVersionCode() + ") uid " + i.applicationInfo.uid
                            + ((i.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0 ? " system" : ""));
                return 0;
            case "start": {
                Intent launch = pm.getLaunchIntentForPackage(a[1]);
                if (launch == null) { log("Error: no launcher activity in " + a[1]); return 1; }
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                // as `am start -W` (ActivityManagerShellCommand): the start and its WaitResult
                log("Starting: " + launch.getComponent().flattenToShortString());
                android.app.WaitResult w = android.app.ActivityTaskManager.getService().startActivityAndWait(null, "com.android.shell", null, launch,
                        null, null, null, 0, 0, null, null, 0);
                if (w.result < 0) { log("Error: startActivity " + w.result); return 1; }
                log("Status: " + (w.timeout ? "timeout" : "ok"));
                log("LaunchState: " + android.app.WaitResult.launchStateToString(w.launchState));
                if (w.who != null) log("Activity: " + w.who.flattenToShortString());
                if (w.totalTime >= 0) log("TotalTime: " + w.totalTime);
                log("Complete");
                // the process ended before its activity was shown (AOSP: the record was cleaned up, launch state unknown)
                if (!w.timeout && w.launchState == android.app.WaitResult.LAUNCH_STATE_UNKNOWN) {
                    log("Error: " + a[1] + " stopped before its window was shown (crash: see apk-starter debug " + a[1] + ")");
                    return 1;
                }
                return 0;
            }
            case "shutdown":
                try { android.os.IPowerManager.Stub.asInterface(D.brokerSm.checkService("power")).shutdown(false, a.length > 1 ? a[1] : "userrequested", false); }
                catch (IllegalStateException e) { log("Error: " + e.getMessage()); return 1; }
                return 0;
            case "dumpsys": case "cmd": {
                // the broker's own service list (this process's ServiceManager answers "window" with a local stand-in)
                android.os.IBinder b = a.length < 2 ? null : D.brokerSm.checkService(a[1]);
                if (b == null) { log("Can't find service: " + (a.length < 2 ? "" : a[1])); return 1; }
                String[] args = java.util.Arrays.copyOfRange(a, 2, a.length);
                if (a[0].equals("dumpsys")) { b.dump(java.io.FileDescriptor.out, args); return 0; }
                final int[] res = {-1};
                java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                b.shellCommand(java.io.FileDescriptor.in, java.io.FileDescriptor.out, java.io.FileDescriptor.err, args, null,
                        new android.os.ResultReceiver(null) { @Override protected void onReceiveResult(int code, android.os.Bundle d) { res[0] = code; done.countDown(); } });
                done.await(60, TimeUnit.SECONDS);
                return res[0];
            }
            case "input": return input(a);
            default:
                log("usage: install SIZE... (APKs on stdin) | uninstall PACKAGE | list | start PACKAGE | shutdown [idle] | dumpsys SERVICE [ARGS] | cmd SERVICE ARGS | input ...");
                return 2;
        }
    }

    /** As InputShellCommand (touchscreen taps/swipes, key events), injected with INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH. */
    static int input(String[] a) throws Exception {
        android.hardware.input.IInputManager im = android.hardware.input.IInputManager.Stub.asInterface(D.brokerSm.checkService("input"));
        String c = a.length < 2 ? "" : a[1];
        long now = android.os.SystemClock.uptimeMillis();
        switch (c) {
            case "tap": case "swipe": {
                float x1 = Float.parseFloat(a[2]), y1 = Float.parseFloat(a[3]);
                float x2 = c.equals("tap") ? x1 : Float.parseFloat(a[4]), y2 = c.equals("tap") ? y1 : Float.parseFloat(a[5]);
                long ms = c.equals("tap") ? 0 : a.length > 6 ? Long.parseLong(a[6]) : 300;
                motion(im, android.view.MotionEvent.ACTION_DOWN, now, now, x1, y1);
                for (long t = now + 10; t < now + ms; t += 10) { Thread.sleep(10); float f = (t - now) / (float) ms;
                    motion(im, android.view.MotionEvent.ACTION_MOVE, now, t, x1 + (x2 - x1) * f, y1 + (y2 - y1) * f); }
                motion(im, android.view.MotionEvent.ACTION_UP, now, now + ms, x2, y2);
                return 0;
            }
            case "keyevent":
                for (int i = 2; i < a.length; i++) {
                    int k = a[i].matches("\\d+") ? Integer.parseInt(a[i]) : android.view.KeyEvent.keyCodeFromString(a[i]);
                    if (k == android.view.KeyEvent.KEYCODE_UNKNOWN) { log("Error: unknown key " + a[i]); return 1; }
                    for (int act : new int[] {android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP}) {
                        long t = android.os.SystemClock.uptimeMillis();
                        im.injectInputEvent(new android.view.KeyEvent(t, t, act, k, 0, 0, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                                android.view.InputDevice.SOURCE_KEYBOARD), 2);
                    }
                }
                return 0;
            default:
                log("usage: input tap X Y | input swipe X1 Y1 X2 Y2 [MS] | input keyevent KEY...");
                return 2;
        }
    }

    static void motion(android.hardware.input.IInputManager im, int action, long down, long t, float x, float y) throws Exception {
        android.view.MotionEvent.PointerProperties[] pp = {new android.view.MotionEvent.PointerProperties()};
        pp[0].id = 0; pp[0].toolType = android.view.MotionEvent.TOOL_TYPE_FINGER;
        android.view.MotionEvent.PointerCoords[] pc = {new android.view.MotionEvent.PointerCoords()};
        pc[0].x = x; pc[0].y = y; pc[0].pressure = 1f; pc[0].size = 1f;
        android.view.MotionEvent e = android.view.MotionEvent.obtain(down, t, action, 1, pp, pc, 0, 0, 1f, 1f, 0, 0,
                android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
        im.injectInputEvent(e, 2);   // InputEventInjectionSync.WAIT_FOR_FINISHED
        e.recycle();
    }
}
