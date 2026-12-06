package ahl;

import android.content.Intent;
import java.io.PrintWriter;

/**
 * `am ...` / `cmd activity ...` (ActivityManagerShellCommand): the subcommands CTS uses, through Am.Ams with the shell's
 * identity, output as there. Not here: what needs a system the desktop does not have (users, stacks, ANR dialogs).
 */
final class AmShell extends ShellCmd {
    final Am.Ams am;
    AmShell(Am.Ams am) { this.am = am; }

    @Override public int onCommand(String cmd) {
        if (cmd == null) return handleDefaultCommands(cmd);
        PrintWriter pw = getOutPrintWriter();
        try {
            switch (cmd) {
                case "force-stop": { int u = android.os.UserHandle.USER_ALL;
                    for (String o; (o = getNextOption()) != null; ) if (o.equals("--user")) u = user(o); else return unknownOption(o);
                    am.forceStopPackage(getNextArgRequired(), u); return 0; }
                case "kill": { int u = android.os.UserHandle.USER_ALL;
                    for (String o; (o = getNextOption()) != null; ) if (o.equals("--user")) u = user(o); else return unknownOption(o);
                    am.killBackgroundProcesses(getNextArgRequired(), u); return 0; }
                case "clear-bad-process": { int u = 0;   // AppErrors' bad processes: a crashing process is not blocked here, the list is empty
                    for (String o; (o = getNextOption()) != null; ) if (o.equals("--user")) u = user(o); else { getErrPrintWriter().println("Error: unknown option " + o); return -1; }
                    pw.println("Clearing '" + getNextArgRequired() + "' in u" + u + " from bad processes list"); return 0; }
                case "wait-for-broadcast-barrier": case "wait-for-broadcast-idle":
                    for (String o; (o = getNextOption()) != null; )
                        if (!o.equals("--flush-broadcast-loopers") && !o.equals("--flush-application-threads")) return unknownOption(o);
                    BroadcastQueue.barrier(cmd.endsWith("idle"));
                    pw.println(cmd.endsWith("idle") ? "All broadcast queues are idle!" : "Loopers drained!");
                    return 0;
                case "get-current-user": pw.println(am.getCurrentUserId()); return 0;
                case "wait-for-broadcast-dispatch": {   // the broadcast was enqueued before: dispatched once the queue got past it
                    Intent.parseCommandArgs(this, null);
                    BroadcastQueue.barrier(false);
                    pw.println("Broadcast dispatched"); return 0;
                }
                case "start": case "start-activity": return start(pw);
                case "broadcast": return broadcast(pw);
                case "monitor": {
                    java.util.List<String> o = new java.util.ArrayList<>();
                    for (String a; (a = getNextArg()) != null; ) o.add(a);
                    return com.android.server.am.AhlAmMonitor.run(am, pw, getErrPrintWriter(), getRawInputStream(), o.toArray(new String[0]));
                }
                case "watch-uids": return watchUids(pw);
                case "compat": return Services.Compat.shell(this, pw);
                default: return unknown(cmd, "force-stop kill clear-bad-process wait-for-broadcast-barrier wait-for-broadcast-idle wait-for-broadcast-dispatch get-current-user start watch-uids compat");
            }
        } catch (RuntimeException e) { throw e; } catch (Exception e) { pw.println("Remote exception: " + e); return -1; }
    }

    /** runStartActivity: [-W] [--user U] [-S] INTENT, the start as the shell (Shell.launch prints the same WaitResult). */
    int start(PrintWriter pw) throws Exception {
        boolean[] wait = {false}, stop = {false};
        Intent i = Intent.parseCommandArgs(this, (opt, cmd) -> {
            switch (opt) {
                case "-W": wait[0] = true; return true;
                case "-S": stop[0] = true; return true;
                case "--user": getNextArgRequired(); return true;
                // the desktop's one display with its one task display area (FEATURE_DEFAULT_TASK_CONTAINER)
                case "--windowingMode": case "--activityType": case "--display": case "--task": case "--task-display-area-feature-id": getNextArgRequired(); return true;
                case "-D": case "-N": case "--suspend": case "--streaming": case "--track-allocation": return true;
                case "--dismiss-keyguard-if-insecure": return true;   // there is no keyguard on the desktop
                default: return false;
            }
        });
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (stop[0] && i.getComponent() != null) am.forceStopPackage(i.getComponent().getPackageName(), 0);
        pw.println("Starting: " + i);
        pw.flush();
        android.app.IActivityTaskManager atm = android.app.ActivityTaskManager.getService();
        if (!wait[0]) {
            int r = atm.startActivity(null, "com.android.shell", null, i, null, null, null, 0, 0, null, null);
            if (r < 0) { getErrPrintWriter().println("Error: Activity not started, unknown error code " + r); return 1; }
            return 0;
        }
        android.app.WaitResult w = atm.startActivityAndWait(null, "com.android.shell", null, i, null, null, null, 0, 0, null, null, 0);
        if (w.result < 0) { getErrPrintWriter().println("Error: Activity not started, unknown error code " + w.result); return 1; }
        pw.println("Status: " + (w.timeout ? "timeout" : "ok"));
        pw.println("LaunchState: " + android.app.WaitResult.launchStateToString(w.launchState));
        if (w.who != null) pw.println("Activity: " + w.who.flattenToShortString());
        if (w.totalTime >= 0) { pw.println("TotalTime: " + w.totalTime); pw.println("WaitTime: " + w.totalTime); }
        pw.println("Complete");
        return 0;
    }

    /** runSendBroadcast: [--user U] [--receiver-permission P] [--async] INTENT, serialized, waiting for its end (IntentReceiver). */
    int broadcast(PrintWriter pw) throws Exception {
        String[] perm = {null}; boolean[] async = {false};
        Intent i = Intent.parseCommandArgs(this, (opt, cmd) -> {
            switch (opt) {
                case "--user": getNextArgRequired(); return true;
                case "--receiver-permission": perm[0] = getNextArgRequired(); return true;
                case "--async": async[0] = true; return true;
                case "--allow-background-activity-starts": return true;
                default: return false;
            }
        });
        i.addFlags(Intent.FLAG_RECEIVER_FROM_SHELL);
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        android.content.IIntentReceiver.Stub r = new android.content.IIntentReceiver.Stub() {
            @Override public void performReceive(Intent in, int code, String data, android.os.Bundle extras, boolean ordered, boolean sticky, int user) {
                String l = "Broadcast completed: result=" + code;
                if (data != null) l += ", data=\"" + data + "\"";
                if (extras != null) l += ", extras: " + extras;
                synchronized (pw) { pw.println(l); pw.flush(); }
                done.countDown();
            }
        };
        pw.println("Broadcasting: " + i);
        pw.flush();
        int res = am.broadcastIntentWithFeature(null, null, i, null, r, 0, null, null, perm[0] == null ? null : new String[] {perm[0]},
                null, null, android.app.AppOpsManager.OP_NONE, null, true, false, 0);
        if (res == android.app.ActivityManager.BROADCAST_SUCCESS && !async[0]) done.await();
        return 0;
    }

    /** runWatchUids (MyUidObserver): one line per uid change until stdin ends or says q/quit. No oom_adj messages. */
    int watchUids(PrintWriter pw) throws Exception {
        int[] mask = {android.app.ActivityManager.PROCESS_CAPABILITY_FOREGROUND_LOCATION | android.app.ActivityManager.PROCESS_CAPABILITY_FOREGROUND_CAMERA
                | android.app.ActivityManager.PROCESS_CAPABILITY_FOREGROUND_MICROPHONE | android.app.ActivityManager.PROCESS_CAPABILITY_POWER_RESTRICTED_NETWORK};
        for (String o; (o = getNextOption()) != null; ) {
            if (o.equals("--oom")) Integer.parseInt(getNextArgRequired());
            else if (o.equals("--mask")) mask[0] = Integer.parseInt(getNextArgRequired());
            else return unknownOption(o);
        }
        android.app.IUidObserver.Stub o = new android.app.IUidObserver.Stub() {
            void line(String s) { synchronized (pw) { pw.println(s); pw.flush(); } }
            @Override public void onUidStateChanged(int uid, int st, long seq, int cap) {
                line(uid + " procstate " + android.app.ActivityManager.procStateToString(st) + " seq " + seq + " capability " + (cap & mask[0]));
            }
            @Override public void onUidGone(int uid, boolean disabled) { line(uid + " gone" + (disabled ? " disabled" : "")); }
            @Override public void onUidActive(int uid) { line(uid + " active"); }
            @Override public void onUidIdle(int uid, boolean disabled) { line(uid + " idle" + (disabled ? " disabled" : "")); }
            @Override public void onUidCachedChanged(int uid, boolean cached) { line(uid + (cached ? " cached" : " uncached")); }
            @Override public void onUidProcAdjChanged(int uid, int adj) { }
        };
        synchronized (pw) { pw.println("Watching uid states...  available commands:"); pw.println("(q)uit: finish watching"); pw.flush(); }
        am.registerUidObserver(o, android.app.ActivityManager.UID_OBSERVER_ACTIVE | android.app.ActivityManager.UID_OBSERVER_GONE
                | android.app.ActivityManager.UID_OBSERVER_PROCSTATE | android.app.ActivityManager.UID_OBSERVER_IDLE
                | android.app.ActivityManager.UID_OBSERVER_CACHED, android.app.ActivityManager.PROCESS_STATE_UNKNOWN, null);
        try {
            java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(getRawInputStream()));
            for (String l; (l = in.readLine()) != null; ) {
                if (l.equals("q") || l.equals("quit")) break;
                if (!l.isEmpty()) synchronized (pw) { pw.println("Invalid command: " + l); pw.flush(); }
            }
        } finally { am.unregisterUidObserver(o); }
        return 0;
    }
}
