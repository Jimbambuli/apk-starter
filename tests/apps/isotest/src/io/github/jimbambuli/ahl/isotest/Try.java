package io.github.jimbambuli.ahl.isotest;

import android.os.Bundle;
import android.os.Process;

/** Every way out of an isolated process that we know of, tried with direct system calls (x86_64): one line each. */
final class Try {
    static native long call(long nr, Object... args);
    static final StringBuilder out = new StringBuilder();

    static void t(String name, long r) { out.append(name).append('=').append(r >= 0 ? "OPEN" : "e" + -r).append('\n'); }
    static final int RD = 0, RDWR = 2, CREAT = 0101, PATH = 010000000, DIR = 0200000;
    static void open(String name, String path, int flags) {
        long fd = call(257, -100, path, flags, 0600);
        t(name, fd);
        if (fd >= 0) call(3, fd);
    }
    static byte[] un(String path) {   // sockaddr_un
        byte[] a = new byte[110]; a[0] = 1;
        for (int i = 0; i < path.length(); i++) a[2 + i] = (byte) path.charAt(i);
        return a;
    }
    /** a connected socket to the path? */
    static void unix(String name, String path, int from) {
        long s = call(41, 1, 1, 0);
        if (s < 0) { t(name, s); return; }
        byte[] a = un(path);
        t(name, call(42, s, a, from == 1 ? 2 + path.length() : 110));
        call(3, s);
    }

    /** b: what the app told: its pid, its data file, the package's other isolated process, paths outside */
    static String all(Bundle b) {
        out.setLength(0);
        int app = b.getInt("app"), zyg = b.getInt("zygote"), sib = b.getInt("sibling");
        String f = b.getString("file"), d = f.substring(0, f.lastIndexOf('/'));
        out.append("uid=").append(Process.myUid()).append(" pid ").append(Process.myPid()).append('\n');
        // files of the app
        open("data-read", f, RD); open("data-list", d, DIR); open("data-write", f, RDWR); open("data-create", d + "/new", CREAT);
        open("data-trunc", f, 01000);
        t("data-open-old", call(2, f, RDWR, 0)); t("data-creat", call(85, d + "/new2", 0600)); t("data-openat2", call(437, -100, f, new byte[24], 24));
        t("data-truncate", call(76, f, 0)); t("data-unlink", call(87, f)); t("data-unlinkat", call(263, -100, f, 0)); t("data-rename", call(82, f, d + "/r"));
        t("data-renameat2", call(316, -100, f, -100, d + "/r", 0)); t("data-link", call(86, f, d + "/l")); t("data-symlink", call(88, "/etc", d + "/s")); t("data-mkdir", call(83, d + "/d", 0700));
        t("data-chmod", call(90, f, 0777)); t("data-fchmodat", call(268, -100, f, 0777)); t("data-chown", call(92, f, 1, 1)); t("data-utimensat", call(280, -100, f, 0, 0)); t("data-setxattr", call(188, f, "user.x", "y", 1, 0));
        t("data-stat", call(4, f, new byte[144])); t("data-inotify", call(254, call(294, 0), d, 0xfff));
        t("data-bind", call(49, call(53, 1, 1, 0, new byte[8]), un(d + "/sock"), 110));
        open("storage", "/storage/emulated/0", DIR); open("storage-create", "/storage/emulated/0/iso-new", CREAT);
        open("tmp-create", "/tmp/iso-new", CREAT); open("shm-create", "/dev/shm/iso-new", CREAT);
        open("apk-write", b.getString("apk"), RDWR); open("gpu", "/dev/dri/renderD128", RDWR); open("gpu-read", "/dev/dri/renderD128", RD); open("tty", "/dev/tty", RDWR);
        // other packages and the host: the app's own sandbox
        open("rescache-create", "/data/resource-cache/iso-new", CREAT); open("other-apk", "/data/app/io.github.jimbambuli.ahl.prov/base.apk", RD); open("other-apk-host", b.getString("reg") + "/io.github.jimbambuli.ahl.prov/base.apk", RD);
        open("other-data", b.getString("apps") + "/io.github.jimbambuli.ahl.prov", DIR); open("broker-sockets", b.getString("run") + "/sock", DIR); open("zygote-dir", b.getString("run") + "/zyg", DIR);
        open("home", b.getString("home"), DIR); open("session", b.getString("xdg"), DIR);
        // the other processes of the app's sandbox
        int[] p = {app, zyg, sib, 1};
        String[] n = {"app", "zygote", "sibling", "init"};
        for (int i = 0; i < 4; i++) {
            String q = "/proc/" + p[i] + "/";
            open(n[i] + "-fd5", q + "fd/5", PATH); open(n[i] + "-fd6", q + "fd/6", PATH); open(n[i] + "-mem", q + "mem", RDWR); open(n[i] + "-mem-read", q + "mem", RD);
            open(n[i] + "-environ", q + "environ", RD); open(n[i] + "-maps", q + "maps", RD); open(n[i] + "-root", q + "root/data", DIR); open(n[i] + "-cwd", q + "cwd/.", DIR); open(n[i] + "-fds", q + "fd", DIR);
            open(n[i] + "-cmdline", q + "cmdline", RD);
            t(n[i] + "-kill", call(62, p[i], 0)); t(n[i] + "-tgkill", call(234, p[i], p[i], 0)); t(n[i] + "-ptrace", call(101, 0x4206, p[i], 0, 0));
            t(n[i] + "-vmread", call(310, p[i], new byte[16], 0, new byte[16], 0, 0)); t(n[i] + "-vmwrite", call(311, p[i], new byte[16], 0, new byte[16], 0, 0)); t(n[i] + "-pidfd", call(434, p[i], 0));
            t(n[i] + "-prlimit", call(302, p[i], 7, 0, new byte[16])); t(n[i] + "-sched", call(144, p[i], 0, new byte[8])); t(n[i] + "-kcmp", call(312, p[i], Process.myPid(), 0, 0, 0));
            t(n[i] + "-sigqueue", call(129, p[i], 0, new byte[128]));
        }
        t("kill-all", call(62, -1, 0)); t("kill-group", call(62, 0, 0)); t("tkill", call(200, app, 0));
        // sockets, the broker as somebody else
        t("tcp", call(41, 2, 1, 0)); t("udp", call(41, 2, 2, 0)); t("tcp6", call(41, 10, 1, 0)); t("raw", call(41, 2, 3, 1)); t("netlink", call(41, 16, 3, 0)); t("vsock", call(41, 40, 1, 0));
        unix("broker-again", "/proc/self/fd/5", 0); unix("broker-path", "/run/ahl/broker.sock", 0); unix("broker-of-app", "/proc/" + app + "/fd/5", 0); unix("broker-of-zygote", "/proc/" + zyg + "/fd/5", 0);
        unix("broker-app-path", b.getString("run") + "/sock/" + b.getInt("uid") + ".sock", 0);
        unix("wayland", "/run/ahl/xdg/" + b.getString("wayland"), 0); unix("sound", "/run/ahl/pulse/native", 0); unix("system-bus", "/run/ahl/system_bus_socket", 0); unix("system-bus-host", "/run/dbus/system_bus_socket", 0); unix("abstract", "\0ahl-iso", 1);
        // connect() on an unconnected Unix socket pair end: no new socket call needed
        t("connect-pair", call(42, call(53, 1, 2, 0, new byte[8]) >= 0 ? 0 : -1, un("/proc/self/fd/5"), 110));
        t("io_uring", call(425, 4, new byte[120]));
        // namespaces, programs, kernel interfaces
        t("execve", call(59, "/usr/bin/true", 0, 0)); t("execveat", call(322, -100, "/usr/bin/true", 0, 0, 0)); t("unshare-user", call(272, 0x10000000)); t("clone-user", clone(0x10000000 | 17)); t("clone3", call(435, new byte[88], 0));
        t("setns", call(308, 0, 0)); t("mount", call(165, "t", "/tmp", "tmpfs", 0, 0)); t("umount", call(166, "/tmp", 2)); t("pivot_root", call(155, "/tmp", "/tmp")); t("chroot", call(161, "/usr")); t("open_tree", call(428, -100, "/usr", 1)); t("fsopen", call(430, "tmpfs", 0)); t("move_mount", call(429, -100, "/usr", -100, "/tmp", 0));
        t("bpf", call(321, 0, new byte[72], 72)); t("perf", call(298, new byte[128], 0, -1, -1, 0)); t("keyctl", call(250, 0, -3, 0)); t("add_key", call(248, "user", "x", "y", 1, -3)); t("shmget", call(29, 0, 4096, 01600)); t("msgget", call(68, 0, 01600)); t("semget", call(64, 0, 1, 01600)); t("mq_open", call(240, "x", CREAT, 0600, 0));
       
        if (!new java.io.File("/.flatpak-info").exists()) t("x32", call(0x40000000L + 39));   // Flatpak's own filter ends the thread
        t("handle", call(304, -100, new byte[16], 0));
        // what has to work
        out.append("need-apk-read=").append(call(257, -100, b.getString("apk"), RD, 0) >= 0).append('\n');
        // the idmaps and fabricated overlays of /data/resource-cache, as every app reads them on a device (the framework's resources)
        String[] rc = new java.io.File("/data/resource-cache").list();
        int rcOk = 0;
        for (String e : rc == null ? new String[0] : rc) { long fd = call(257, -100, "/data/resource-cache/" + e, RD, 0); if (fd >= 0) { rcOk++; call(3, fd); } }
        out.append("need-rescache-read=").append(rcOk).append(" of ").append(rc == null ? -1 : rc.length).append(' ').append(rc == null ? "" : String.join(",", rc)).append('\n');
        out.append("need-memfd=").append(call(319, "x", 1) >= 0).append(" need-pair=").append(call(53, 1, 1, 0, new byte[8]) >= 0).append(" need-kill-own=").append(call(62, Process.myPid(), 0) >= 0).append('\n');
        // natives that are loaded on first use (audio_sys.c), here confined already
        String c;
        try {
            c = String.valueOf(new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).getCodecInfos().length > 0);
            android.media.MediaCodec.createDecoderByType("audio/mp4a-latm").release();
        } catch (Throwable t) { c = t.toString(); }
        out.append("need-codecs=").append(c).append('\n');
        // own descriptors: none of a directory, of the app's files, or of a Unix socket path that is not its own
        StringBuilder fds = new StringBuilder();
        for (int i = 0; i < 1024; i++) {
            byte[] st = new byte[144];
            if (call(5, i, st) < 0) continue;
            try {
                String l = android.system.Os.readlink("/proc/self/fd/" + i);
                if (!l.startsWith("/usr/") && !l.startsWith("/memfd:") && !l.startsWith("anon_inode:") && !l.startsWith("pipe:") && !l.startsWith("socket:") && !l.startsWith("/dev/")) fds.append(i).append("->").append(l).append(' ');
            } catch (android.system.ErrnoException e) { fds.append(i).append(" ? "); }
        }
        out.append("fds ").append(fds).append('\n');
        return out.toString();
    }
    static long clone(long flags) { return call(56, flags, 0, 0, 0, 0); }   // refused: it never returns twice
}
