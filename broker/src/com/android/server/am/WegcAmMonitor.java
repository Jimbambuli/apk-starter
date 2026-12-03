package com.android.server.am;

/**
 * `am monitor [-p PROCESS] [-s] [-c|-k] [-m]` (ActivityManagerShellCommand.runMonitor): AOSP's MyActivityController
 * unchanged on the broker's IActivityManager (setActivityController, appCrashed). In this package for the
 * package-private controller. No gdb (--gdb): there is no gdbserver here.
 */
public final class WegcAmMonitor {
    private WegcAmMonitor() {}
    /** @return the exit code; options as runMonitor */
    public static int run(android.app.IActivityManager am, java.io.PrintWriter pw, java.io.PrintWriter err, java.io.InputStream in, String[] opts)
            throws android.os.RemoteException {
        boolean monkey = false, simple = false, cont = false, kill = false; String target = null;
        for (int i = 0; i < opts.length; i++) {
            switch (opts[i]) {
                case "-p": target = opts[++i]; break;
                case "-m": monkey = true; break;
                case "-s": simple = true; break;
                case "-c": cont = true; break;
                case "-k": kill = true; break;
                default: err.println("Error: Unknown option: " + opts[i]); return -1;
            }
        }
        if (cont && kill) { err.println("Error: -k and -c options can't be used together."); return -1; }
        new ActivityManagerShellCommand.MyActivityController(am, pw, in, null, monkey, simple, target, cont, kill).run();
        return 0;
    }
}
