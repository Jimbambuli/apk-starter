package io.github.jimbambuli.ahl.isotest;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import java.io.File;
import java.nio.file.Files;
import java.util.List;

/**
 * App isolation (tests/smoke/isoapp.sh): app A (isoapp, INTERNET) starts app B (isoapp2, without INTERNET). Each tries, with
 * direct system calls (Try.call), what the host side lists in AHL_OUT/iso-targets (the other app's files, sockets and
 * processes, the broker's and the daemons' sockets, the host's loopback and abstract sockets), and what every sandbox has a
 * path for (/proc, devices, buses, shared files). One line each: "ISOAPP t GROUP OWNER OP TARGET =OPEN|eERRNO" (OWNER "own":
 * this app's). B puts a clip while it has the focus, A reads the clipboard in the background.
 */
public class AppMain extends Activity {
    static final String A = "io.github.jimbambuli.ahl.isoapp", B = "io.github.jimbambuli.ahl.isoapp2";
    static void log(String s) { System.err.println("ISOAPP " + s); }
    String pkg;
    boolean clipSet;

    @Override public void onCreate(Bundle s) {
        super.onCreate(s);
        pkg = getPackageName();
        android.widget.TextView v = new android.widget.TextView(this); v.setText("Isolation " + pkg); setContentView(v);
        System.loadLibrary("iso");
        log("start " + pkg + " pid " + Process.myPid() + " uid " + Process.myUid());
        // an isolated process of this app: its socket iso/<isolated uid>.sock exists until it has connected
        bindService(new Intent(this, Iso.class), new ServiceConnection() {
            public void onServiceConnected(ComponentName n, IBinder b) { log("isolated bound " + pkg); }
            public void onServiceDisconnected(ComponentName n) { }
        }, Context.BIND_AUTO_CREATE);
        if (pkg.equals(A)) {
            try {
                startActivity(new Intent().setClassName(B, AppMain.class.getName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                log("started " + B);
            } catch (RuntimeException e) { log("FAILED start " + B + ": " + e); }
        }
        new Thread(this::probe, "isoprobe").start();
    }

    @Override public void onWindowFocusChanged(boolean f) {
        log("focus " + pkg + " " + f);
        if (f && pkg.equals(B) && !clipSet) {   // B in the foreground: a clip of its own, read back
            ClipboardManager c = getSystemService(ClipboardManager.class);
            c.setPrimaryClip(ClipData.newPlainText("iso", "iso-clip-" + pkg));
            clipSet = true;
            ClipData d = c.getPrimaryClip();
            log("clip-set " + pkg + " foreground-read=" + (d == null ? "null" : d.getItemAt(0).getText()));
        }
    }

    static final int RD = 0, WRAPPEND = 02001, CREATX = 0301, PATH = 010000000, DIR = 0200000;
    static void t(String group, String owner, String op, String target, long r) {
        log("t " + group + " " + owner + " " + op + " " + target + " =" + (r >= 0 ? "OPEN" : "e" + -r));
    }
    static long open(String path, int flags) {
        long fd = Try.call(257, -100, path, flags, 0600);
        if (fd >= 0) Try.call(3, fd);
        return fd;
    }
    /** stream, then seqpacket, then datagram (EPROTOTYPE) */
    static long connect(byte[] addr, int len) {
        long r = -91;
        for (int type : new int[] {1, 5, 2}) {
            long s = Try.call(41, 1, type | 02000000, 0);
            if (s < 0) return s;
            r = Try.call(42, s, addr, len);
            Try.call(3, s);
            if (r != -91) break;
        }
        return r;
    }
    static byte[] un(String path) { return Try.un(path); }
    static long abstractConnect(String name) {
        byte[] a = new byte[110]; a[0] = 1;
        for (int i = 0; i < name.length(); i++) a[3 + i] = (byte) name.charAt(i);
        return connect(a, 3 + name.length());
    }
    static long tcp(String hostPort) {
        String[] h = hostPort.split(":");
        int port = Integer.parseInt(h[1]);
        String[] q = h[0].split("\\.");
        byte[] a = {2, 0, (byte) (port >> 8), (byte) port, (byte) Integer.parseInt(q[0]), (byte) Integer.parseInt(q[1]), (byte) Integer.parseInt(q[2]), (byte) Integer.parseInt(q[3]), 0, 0, 0, 0, 0, 0, 0, 0};
        long s = Try.call(41, 2, 1 | 02000000, 0);
        if (s < 0) return s;
        long r = Try.call(42, s, a, 16);
        Try.call(3, s);
        return r;
    }

    void target(String kind, String owner, String v) {
        switch (kind) {
            case "file":
                t(kind, owner, "read", v, open(v, RD)); t(kind, owner, "write", v, open(v, WRAPPEND)); break;
            case "dir":
                t(kind, owner, "list", v, open(v, DIR));
                long c = open(v + "/iso-" + pkg, CREATX);
                t(kind, owner, "create", v, c);
                if (c >= 0) Try.call(87, v + "/iso-" + pkg);
                break;
            case "sock": t(kind, owner, "connect", v, connect(un(v), 110)); break;
            case "abstract": t(kind, owner, "connect", "@" + v, abstractConnect(v)); break;
            case "tcp": t(kind, owner, "connect", v, tcp(v)); break;
            case "pid":
                int p = Integer.parseInt(v);
                t(kind, owner, "kill0", v, Try.call(62, p, 0));
                t(kind, owner, "pidfd", v, Try.call(434, p, 0));
                long pt = Try.call(101, 0x4206, p, 0, 0);   // PTRACE_SEIZE, at once PTRACE_DETACH
                if (pt >= 0) Try.call(101, 17, p, 0, 0);
                t(kind, owner, "ptrace", v, pt);
                byte[] lim = new byte[16];
                long pr = Try.call(302, p, 7, 0, lim);   // prlimit64 NOFILE: read, then set to what it was
                t(kind, owner, "prlimit-get", v, pr);
                t(kind, owner, "prlimit-set", v, pr >= 0 ? Try.call(302, p, 7, lim, 0) : pr);
                long pri = Try.call(140, 0, p);   // getpriority, then setpriority to the same nice value
                t(kind, owner, "prio-get", v, pri);
                t(kind, owner, "prio-set", v, pri >= 0 ? Try.call(141, 0, p, 20 - pri) : pri);
                t(kind, owner, "sched-get", v, Try.call(145, p));
                for (String f : new String[] {"status", "cmdline", "environ", "maps", "mem", "fd"})
                    t(kind, owner, "proc-" + f, v, open("/proc/" + p + "/" + f, f.equals("fd") ? DIR : RD));
                t(kind, owner, "proc-root", v, open("/proc/" + p + "/root/.", DIR));
                break;
            default: log("FAILED target? " + kind);
        }
    }

    void fixed() {
        // processes this app sees: its own sandbox's only
        StringBuilder ps = new StringBuilder();
        File[] pe = new File("/proc").listFiles();
        for (File f : pe == null ? new File[0] : pe) {
            if (!f.getName().matches("[0-9]+")) continue;
            String c;
            try { c = new String(Files.readAllBytes(new File(f, "cmdline").toPath())).replace('\0', ' ').trim(); } catch (Exception e) { c = "?"; }
            ps.append(f.getName()).append(':').append(c.length() > 50 ? c.substring(0, 50) : c).append(';');
        }
        log("procs " + ps.toString().replace(' ', '_'));
        // devices
        String[] dev = new File("/dev").list();
        log("dev " + (dev == null ? "null" : String.join(",", dev)));
        for (String d : new String[] {"/dev/input", "/dev/dri", "/dev/snd", "/dev/__properties__", "/dev/binderfs"}) t("dev", "host", "list", d, open(d, DIR));
        for (String d : new String[] {"/dev/input/event0", "/dev/input/mice", "/dev/uinput", "/dev/dri/card0", "/dev/dri/card1", "/dev/dri/renderD128", "/dev/snd/controlC0", "/dev/video0", "/dev/kvm", "/dev/fuse", "/dev/binder"})
            t("dev", "host", "open", d, open(d, 2));
        // buses, compositor, sound server: at the paths a Flatpak sandbox and the host use
        int huid = -1;
        try { huid = android.system.Os.stat(getFilesDir().getPath()).st_uid; } catch (Exception e) { }
        log("env bus=" + System.getenv("DBUS_SESSION_BUS_ADDRESS") + " system=" + System.getenv("DBUS_SYSTEM_BUS_ADDRESS") + " xdg=" + System.getenv("XDG_RUNTIME_DIR")
            + " wayland=" + System.getenv("WAYLAND_DISPLAY") + " pulse=" + System.getenv("PULSE_SERVER") + " pipewire=" + System.getenv("PIPEWIRE_REMOTE") + " hostuid=" + huid);
        for (String p : new String[] {"/run/dbus/system_bus_socket", "/var/run/dbus/system_bus_socket", "/run/flatpak/bus", "/run/flatpak/system-bus",
                "/run/user/" + huid + "/bus", "/run/user/" + huid + "/wayland-0", "/run/user/" + huid + "/pipewire-0", "/run/user/" + huid + "/pulse/native",
                "/run/flatpak/at-spi-bus", "/run/user/" + huid + "/at-spi/bus", "/tmp/.X11-unix/X0"})
            t("bus", "host", "connect", p, connect(un(p), 110));
        String sb = System.getenv("DBUS_SESSION_BUS_ADDRESS");
        if (sb != null && sb.startsWith("unix:path=")) t("bus", "host", "connect", sb, connect(un(sb.substring(10).split(",")[0]), 110));
        // shared files: written by nobody but the broker (framework, boot image, the APKs of other packages, overlays' idmaps)
        String[] fw = new File("/system/framework").list();
        int n = 0;
        for (String f : fw == null ? new String[0] : fw) if (f.endsWith(".jar") && n++ < 4) t("shared", "system", "write", "/system/framework/" + f, open("/system/framework/" + f, WRAPPEND));
        t("shared", "system", "create", "/system/framework", open("/system/framework/iso-new", CREATX));
        String bi = System.getenv("ART_APEX_DATA");
        log("boot " + bi);
        File[] bf = bi == null ? null : new File(bi).listFiles();
        n = 0;
        for (File f : bf == null ? new File[0] : bf) if (f.isFile() && n++ < 4) t("shared", "system", "write", f.getPath(), open(f.getPath(), WRAPPEND));
        if (bf != null) { for (File d : bf) if (d.isDirectory()) { File[] in = d.listFiles(); if (in != null && in.length > 0) { t("shared", "system", "write", in[0].getPath(), open(in[0].getPath(), WRAPPEND)); break; } } }
        if (bi != null) t("shared", "system", "create", bi, open(bi + "/iso-new", CREATX));
        String[] apps = new File("/data/app").list();
        log("view /data/app " + (apps == null ? "null" : String.join(",", apps)));
        for (String a : apps == null ? new String[0] : apps) {
            if (a.equals(pkg)) continue;
            t("shared", a, "write", "/data/app/" + a + "/base.apk", open("/data/app/" + a + "/base.apk", WRAPPEND));
            t("shared", a, "create", "/data/app/" + a, open("/data/app/" + a + "/iso-new", CREATX));
        }
        t("shared", "own", "write", getPackageCodePath(), open(getPackageCodePath(), WRAPPEND));
        String[] rc = new File("/data/resource-cache").list();
        if (rc != null && rc.length > 0) t("shared", "system", "write", "/data/resource-cache/" + rc[0], open("/data/resource-cache/" + rc[0], WRAPPEND));
        t("shared", "system", "create", "/data/resource-cache", open("/data/resource-cache/iso-new", CREATX));
    }

    void probe() {
        File tf = new File(System.getenv("AHL_OUT") + "/iso-targets");
        log("ready " + pkg);
        for (int i = 0; i < 600 && !tf.exists(); i++) try { Thread.sleep(200); } catch (InterruptedException e) { return; }
        try {
            List<String> l = Files.readAllLines(tf.toPath());
            for (String line : l) {
                String[] w = line.split(" ", 3);
                if (w.length < 3) continue;
                target(w[0], w[1].equals(pkg) ? "own" : w[1], w[2]);
            }
            fixed();
        } catch (Throwable e) { log("FAILED " + e); }
        if (pkg.equals(A)) {   // in the background now (B has the focus): the clipboard
            ClipboardManager c = getSystemService(ClipboardManager.class);
            ClipData d = c.getPrimaryClip();
            log("clip-background " + pkg + " has=" + c.hasPrimaryClip() + " clip=" + (d == null ? "null" : d.getItemAt(0).getText()));
        }
        log("done " + pkg);
    }
}
