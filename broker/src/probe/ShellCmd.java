package probe;

import android.os.Binder;
import android.os.Process;
import android.os.UserHandle;

/**
 * Shell commands of the broker's services (Binder.shellCommand: `cmd SERVICE ...`, the shell's scripts am/pm/wm/appops):
 * the subcommands CTS uses, with the output and exit codes of AOSP's *ShellCommand classes. They are the shell's: only
 * the shell (uid 2000) and root reach them; each command then calls the service's own methods with the shell's identity,
 * so they check as for any caller (the shell holds the permissions of its AOSP manifest).
 */
abstract class ShellCmd extends android.os.ShellCommand {
    static void shellOnly() {
        int app = UserHandle.getAppId(Binder.getCallingUid());
        if (app != Process.SHELL_UID && app != Process.ROOT_UID) throw new SecurityException("Shell commands are only for the shell (uid " + Binder.getCallingUid() + ")");
    }
    /** --user USER (all, current, cur or a number), as UserHandle.parseUserArg; current is user 0 here. */
    int user(String opt) {
        int u = UserHandle.parseUserArg(getNextArgRequired());
        return u == UserHandle.USER_CURRENT ? 0 : u;
    }
    int unknownOption(String opt) { getErrPrintWriter().println("Error: Unknown option: " + opt); return -1; }
    int unknown(String cmd, String here) {
        getErrPrintWriter().println("Unknown command: " + cmd + " (here: " + here + ")");
        return -1;
    }
    @Override public void onHelp() { getOutPrintWriter().println("Shell commands of the broker's service (see its class)."); }
    void run(Binder target, java.io.FileDescriptor in, java.io.FileDescriptor out, java.io.FileDescriptor err, String[] a,
            android.os.ShellCallback cb, android.os.ResultReceiver rr) {
        shellOnly();
        exec(target, in, out, err, a, cb, rr);
    }
}
