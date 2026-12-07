package io.github.jimbambuli.ahl.idtest;

import android.content.Context;
import android.os.Process;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** libidtest (jni/id.c), and the uid as each way of asking answers it. */
final class N {
    static { System.loadLibrary("idtest"); }
    static native String uids();
    static native int statUid(String path);
    static native String sessions();
    static native int fork();
    static native void exit(int code);
    static native int dup2(int from, int to);
    static native int wait(int pid, int ms);
    static native String state(int fd, int ms);
    static native int grab(int pid, int fd);
    static native String recvCmd(int fd, int ms, int[] fds);
    static native int connectFd(int fd);

    /** Process.myUid, Os.getuid, libc, system call, owner of an own file (C: null for an isolated process), /proc/self/status */
    static String describe(Context c) {
        String status = "?";
        try {
            for (String l : new String(Files.readAllBytes(new File("/proc/self/status").toPath()), StandardCharsets.UTF_8).split("\n"))
                if (l.startsWith("Uid:")) status = l.substring(4).trim().replaceAll("\\s+", ",");
        } catch (Exception e) { status = e.toString(); }
        String file = "";
        if (c != null) {
            File f = new File(c.getFilesDir(), "own");
            try { f.createNewFile(); } catch (Exception e) { }
            file = " file-st_uid=" + statUid(f.getPath());
        }
        return "Process.myUid=" + Process.myUid() + " Os.getuid=" + android.system.Os.getuid() + " " + uids() + file
                + " proc-self-st_uid=" + statUid("/proc/self") + " status-Uid=" + status;
    }

    /** the descriptor numbers of sessions() */
    static int[] fds(String sessions) {
        if (sessions.isEmpty()) return new int[0];
        String[] w = sessions.split(" ");
        int[] r = new int[w.length];
        for (int i = 0; i < w.length; i++) r[i] = Integer.parseInt(w[i].substring(0, w[i].indexOf('=')));
        return r;
    }
}
