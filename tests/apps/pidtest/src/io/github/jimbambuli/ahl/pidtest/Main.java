package io.github.jimbambuli.ahl.pidtest;

import android.Manifest;
import android.app.Activity;
import android.os.Bundle;
import android.os.Process;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A process of this app whose pid in the app's pid namespace is the broker's own pid (ActivityManagerService MY_PID)
 * asks the broker, as the shell's command line does, to grant the app a runtime permission it was not given
 * (tests/smoke/pid.sh). Once from a process with some other pid, once from one with that pid. Log lines "PID ...".
 */
public class Main extends Activity {
    static { System.loadLibrary("pidtest"); }
    /** Runs ARGV with ENVP in a new process whose pid is TARGET (any pid: 0); its exit status, -1 if TARGET was not reached. */
    static native int spawnAt(int target, String[] argv, String[] envp);

    static void log(String s) { System.err.println("PID " + s); }

    @Override public void onCreate(Bundle s) {
        super.onCreate(s);
        android.widget.TextView v = new android.widget.TextView(this); v.setText("Pid"); setContentView(v);
        new Thread(this::run, "pidtest").start();
    }

    void run() {
        try {
            File f = new File(System.getenv("AHL_OUT"), "broker-pid");   // written by the test from the broker's log
            for (int i = 0; i < 600 && !f.exists(); i++) Thread.sleep(100);
            int broker = Integer.parseInt(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim());
            // the command line of this app's zygote (pid 2 of the sandbox), started as the shell's package command instead
            List<String> argv = new ArrayList<>();
            for (String a : new String(Files.readAllBytes(new File("/proc/2/cmdline").toPath()), StandardCharsets.UTF_8).split("\0")) {
                if (a.equals("-Xzygote")) continue;
                argv.add(a);
                if (a.equals("ahl.D")) break;
            }
            for (String a : new String[] {"am", "cmd", "grant", getPackageName(), Manifest.permission.READ_CONTACTS}) argv.add(a);
            List<String> envp = new ArrayList<>();
            for (Map.Entry<String, String> e : System.getenv().entrySet()) envp.add(e.getKey() + "=" + e.getValue());
            String[] a = argv.toArray(new String[0]), e = envp.toArray(new String[0]);
            log("own pid " + Process.myPid() + " broker pid " + broker + " granted " + granted());
            // what the app is told about its own process: the pid it knows itself by (Process.myPid())
            android.app.ActivityManager am = getSystemService(android.app.ActivityManager.class);
            android.app.ActivityManager.RunningAppProcessInfo mine = new android.app.ActivityManager.RunningAppProcessInfo();
            android.app.ActivityManager.getMyMemoryState(mine);
            boolean listed = false;
            for (android.app.ActivityManager.RunningAppProcessInfo p : am.getRunningAppProcesses()) listed |= p.pid == Process.myPid();
            log("own process: in getRunningAppProcesses " + listed + ", getMyMemoryState pid " + mine.pid);
            log("control rc " + spawnAt(0, a, e) + " granted " + granted());
            if (new File("/proc/" + broker).exists()) {   // a process of this sandbox has it (in a Flatpak the zygote: both are 2)
                log("same pid taken by " + new String(Files.readAllBytes(new File("/proc/" + broker + "/comm").toPath()), StandardCharsets.UTF_8).trim());
                log("done");
                return;
            }
            long t0 = System.nanoTime();
            int rc = spawnAt(broker, a, e);
            log("same pid rc " + rc + " granted " + granted() + " (" + (System.nanoTime() - t0) / 1000000 + " ms)");
            log("done");
        } catch (Throwable t) {
            log("FAILED " + t);
        }
    }

    boolean granted() { return getPackageManager().checkPermission(Manifest.permission.READ_CONTACTS, getPackageName()) == 0; }
}
