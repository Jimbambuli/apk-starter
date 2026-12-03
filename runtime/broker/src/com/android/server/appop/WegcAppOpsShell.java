package com.android.server.appop;

/**
 * The shell commands of "appops" (`appops set|get|reset|query-op|start|stop|note ...`): AOSP's AppOpsService.Shell and its
 * onShellCommand unchanged, on the broker's IAppOpsService (probe.AppOps), which checks every call as for any caller
 * (MANAGE_APP_OPS_MODES, GET_APP_OPS_STATS). In this package for the package-private Shell. write-settings and
 * read-settings reach into AppOpsService itself, which does not run here: they fail (no AppOpsService).
 */
public final class WegcAppOpsShell {
    private WegcAppOpsShell() {}
    public static void exec(com.android.internal.app.IAppOpsService service, android.os.Binder target, java.io.FileDescriptor in,
            java.io.FileDescriptor out, java.io.FileDescriptor err, String[] args, android.os.ShellCallback cb, android.os.ResultReceiver rr) {
        new AppOpsService.Shell(service, null).exec(target, in, out, err, args, cb, rr);
    }
}
