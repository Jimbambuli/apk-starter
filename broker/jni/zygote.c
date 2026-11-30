// probe.Zygote natives (part of libwegc_app): the zygote of one app and the broker's side of its control socket.
//
// Each app has its own zygote (box.sh zygote: the app's sandbox, ART and the framework started and initialised once),
// from which every process of that app is forked, as Android's app zygote / ZygoteInit: the app's main and :remote
// processes, and isolated processes (android:isolatedProcess, e.g. the WebView's renderers) with their own uid and
// sandbox. Nothing an app process must not have stays open or mounted for it: the zygote holds only the control
// socket (closed in every child; checked before each fork, as AOSP's FileDescriptorTable), and its directory
// /run/wegc/zygote (control socket, sockets of the isolated uids) is hidden in every child.
//
// app child (fork with the broker's pid, own mount namespace): /run/wegc/zygote covered, no capabilities, no_new_privs.
// isolated child (as box.sh isolated): clone3 with CLONE_NEWUSER (uid ISO mapped to the app's uid) | NEWNS | NEWPID |
//   NEWNET | NEWIPC; it is pid 1 of its pid namespace, builds a new root of read-only binds (system, runtime, its code
//   package's APK and libraries, /data empty, no Wayland, no sound, no shared storage, no /sys, a minimal /dev, only
//   the broker socket of its uid), new /proc, pivot_root, then forks the process proper with the broker's pid
//   (clone3 set_tid; the broker finds it as the innermost NSpid) and waits for it, as pidexec.
#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/capability.h>
#include <linux/sched.h>
#include <net/if.h>
#include <poll.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

#define ZDIR "/run/wegc/zygote"

#include "seal.h"

void wegc_log_redirect(int32_t fd);   // app_jni.c: liblog's copy of stderr onto fd
int32_t wegc_log_fd(void);           // app_jni.c: that copy (-1: none)

static void die(const char* what) { fprintf(stderr, "zygote child: %s: %s\n", what, strerror(errno)); _exit(127); }

static void drop_caps(void) {
    for (int32_t c = 0; c <= 63; c++) prctl(PR_CAPBSET_DROP, c, 0, 0, 0);
    prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_CLEAR_ALL, 0, 0, 0);
    struct __user_cap_header_struct h = {_LINUX_CAPABILITY_VERSION_3, 0};
    struct __user_cap_data_struct d[2];
    memset(d, 0, sizeof d);
    if (syscall(SYS_capset, &h, d) != 0) die("capset");
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) die("no_new_privs");
}

static void close_fds(JNIEnv* env, jintArray fds) {
    jint n = (*env)->GetArrayLength(env, fds);
    jint* f = (*env)->GetIntArrayElements(env, fds, NULL);
    for (jint i = 0; i < n; i++) close(f[i]);
    (*env)->ReleaseIntArrayElements(env, fds, f, JNI_ABORT);
}

// fork with namespaces and with the pid the broker chose (clone3 set_tid: atomic, and it does not move the namespace's
// pid counter; ns_last_pid would, so that thread ids of the app's other processes meet the pids chosen next). As glibc's
// fork otherwise: the child's thread id goes into glibc's thread descriptor (PI mutexes are owned by it; its place is in
// glibc's own description for debuggers, _thread_db_pthread_tid: bits, count, offset), and the kernel gets the
// thread-exit address and the robust futex list again. Only while this process is single-threaded.
static pid_t fork_with(uint64_t flags, pid_t want) {
    const uint32_t* desc = dlsym(RTLD_DEFAULT, "_thread_db_pthread_tid");
    pid_t* tid = desc != NULL && desc[0] == 32 ? (pid_t*)((char*)pthread_self() + desc[2]) : NULL;
    if (tid == NULL || *tid != (pid_t)syscall(SYS_gettid)) { errno = ENOTSUP; return -1; }
    void* exitAddr = NULL; void* robust = NULL; size_t len = 0;
    if (prctl(PR_GET_TID_ADDRESS, &exitAddr, 0, 0, 0) != 0 || syscall(SYS_get_robust_list, 0, &robust, &len) != 0) return -1;
    struct clone_args a;
    memset(&a, 0, sizeof a);
    a.flags = flags | CLONE_CHILD_SETTID;
    a.child_tid = (uint64_t)(uintptr_t)tid;
    a.exit_signal = SIGCHLD;
    if (want > 0) { a.set_tid = (uint64_t)(uintptr_t)&want; a.set_tid_size = 1; }
    pid_t p = (pid_t)syscall(SYS_clone3, &a, sizeof a);
    if (p == 0) { syscall(SYS_set_tid_address, exitAddr); if (robust != NULL) syscall(SYS_set_robust_list, robust, len); }
    return p;
}

// ---- zygote: control socket (SOCK_SEQPACKET: one command per message, file descriptors as SCM_RIGHTS) ----

JNIEXPORT jint JNICALL Java_probe_Zygote_nListen(JNIEnv* env, jclass c, jstring path) {
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    const char* p = (*env)->GetStringUTFChars(env, path, NULL);
    snprintf(a.sun_path, sizeof a.sun_path, "%s", p);
    (*env)->ReleaseStringUTFChars(env, path, p);
    unlink(a.sun_path);
    int32_t fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (fd < 0 || bind(fd, (struct sockaddr*)&a, sizeof a) != 0 || listen(fd, 1) != 0) { perror("zygote: listen"); return -1; }
    return fd;
}

JNIEXPORT jint JNICALL Java_probe_Zygote_nAccept(JNIEnv* env, jclass c, jint fd) {
    int32_t r;
    while ((r = accept4(fd, NULL, NULL, SOCK_CLOEXEC)) < 0 && errno == EINTR) {}
    return r;
}

JNIEXPORT jint JNICALL Java_probe_Zygote_nConnect(JNIEnv* env, jclass c, jstring path) {
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    const char* p = (*env)->GetStringUTFChars(env, path, NULL);
    snprintf(a.sun_path, sizeof a.sun_path, "%s", p);
    (*env)->ReleaseStringUTFChars(env, path, p);
    int32_t fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    if (connect(fd, (struct sockaddr*)&a, sizeof a) != 0) { close(fd); return -1; }
    return fd;
}

// one message; sendFd >= 0 goes along as SCM_RIGHTS. false if the peer is gone
JNIEXPORT jboolean JNICALL Java_probe_Zygote_nSend(JNIEnv* env, jclass c, jint fd, jstring msg, jint sendFd, jint sendFd2) {
    const char* m = (*env)->GetStringUTFChars(env, msg, NULL);
    struct iovec io = {(void*)m, strlen(m)};
    int32_t sf[2] = {sendFd, sendFd2};
    size_t sn = (sendFd2 >= 0 ? 2 : 1) * sizeof(int32_t);
    char cbuf[CMSG_SPACE(sizeof sf)];
    struct msghdr h = {.msg_iov = &io, .msg_iovlen = 1};
    if (sendFd >= 0) {
        memset(cbuf, 0, sizeof cbuf);
        h.msg_control = cbuf; h.msg_controllen = CMSG_SPACE(sn);
        struct cmsghdr* cm = CMSG_FIRSTHDR(&h);
        cm->cmsg_level = SOL_SOCKET; cm->cmsg_type = SCM_RIGHTS; cm->cmsg_len = CMSG_LEN(sn);
        memcpy(CMSG_DATA(cm), sf, sn);
    }
    ssize_t r;
    while ((r = sendmsg(fd, &h, MSG_NOSIGNAL)) < 0 && errno == EINTR) {}
    (*env)->ReleaseStringUTFChars(env, msg, m);
    return r >= 0;
}

// one message, or null at the end of the connection; a file descriptor that came along in fdOut[0] (else -1)
JNIEXPORT jstring JNICALL Java_probe_Zygote_nRecv(JNIEnv* env, jclass c, jint fd, jintArray fdOut) {
    char buf[4096];
    char cbuf[CMSG_SPACE(sizeof(int32_t) * 4)];
    struct iovec io = {buf, sizeof buf - 1};
    struct msghdr h = {.msg_iov = &io, .msg_iovlen = 1, .msg_control = cbuf, .msg_controllen = sizeof cbuf};
    ssize_t n;
    while ((n = recvmsg(fd, &h, MSG_CMSG_CLOEXEC)) < 0 && errno == EINTR) {}
    if (n <= 0) return NULL;
    buf[n] = 0;
    jint got[2] = {-1, -1}; int32_t ng = 0;
    for (struct cmsghdr* cm = CMSG_FIRSTHDR(&h); cm != NULL; cm = CMSG_NXTHDR(&h, cm)) {
        if (cm->cmsg_level != SOL_SOCKET || cm->cmsg_type != SCM_RIGHTS) continue;
        int32_t k = (int32_t)((cm->cmsg_len - CMSG_LEN(0)) / sizeof(int32_t));
        int32_t f[4];
        memcpy(f, CMSG_DATA(cm), sizeof(int32_t) * (k > 4 ? 4 : k));
        for (int32_t i = 0; i < k && i < 4; i++) { if (ng < 2) got[ng++] = f[i]; else close(f[i]); }   // the log, an isolated process' socket
    }
    (*env)->SetIntArrayRegion(env, fdOut, 0, 2, got);
    return (*env)->NewStringUTF(env, buf);
}

// the zygote's stdin (the broker's pipe) is /dev/null: children must not inherit it
JNIEXPORT void JNICALL Java_probe_Zygote_nNullStdin(JNIEnv* env, jclass c) {
    int32_t fd = open("/dev/null", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) { dup2(fd, 0); close(fd); }
}

JNIEXPORT void JNICALL Java_probe_Zygote_nClose(JNIEnv* env, jclass c, jint fd) { if (fd >= 0) close(fd); }

// 1: fd readable (or hung up), 0: timeout
JNIEXPORT jint JNICALL Java_probe_Zygote_nPoll(JNIEnv* env, jclass c, jint fd, jint ms) {
    struct pollfd p = {fd, POLLIN, 0};
    int32_t r = poll(&p, 1, ms);
    return r > 0 ? 1 : 0;
}

// an ended child: (pid << 32) | exit code (128 + signal when killed); -1: none
JNIEXPORT jlong JNICALL Java_probe_Zygote_nReap(JNIEnv* env, jclass c) {
    int32_t st;
    pid_t p = waitpid(-1, &st, WNOHANG);
    if (p <= 0) return -1;
    int32_t code = WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
    return ((jlong)p << 32) | (uint32_t)code;
}

JNIEXPORT void JNICALL Java_probe_Zygote_nKill(JNIEnv* env, jclass c, jint pid) { if (pid > 0) kill(pid, SIGKILL); }

static int32_t task_count(void) {
    DIR* d = opendir("/proc/self/task");
    int32_t n = 0;
    struct dirent* e;
    if (d == NULL) return -1;
    while ((e = readdir(d)) != NULL) if (e->d_name[0] != '.') n++;
    closedir(d);
    return n;
}

// Before a fork, as AOSP's FileDescriptorTable / fds_allowlist: every open file descriptor of the zygote must be one a
// child may inherit (stdio, files of the read-only system and runtime, /dev/null and friends) or one it closes (the
// control socket: allowed). Returns null if all are fine, else a description of the first that is not.
JNIEXPORT jstring JNICALL Java_probe_Zygote_nCheckFds(JNIEnv* env, jclass c, jintArray allowed) {
    jint n = (*env)->GetArrayLength(env, allowed);
    jint* al = (*env)->GetIntArrayElements(env, allowed, NULL);
    const char* ro[] = {"/system/", "/usr/", "/etc/", "/dev/null", "/dev/zero", "/dev/urandom", "/dev/random", getenv("WEGC_A"),
                        getenv("WEGC_B"), getenv("WEGC_S"), getenv("WEGC_N"), getenv("WEGC_BIO"), getenv("WEGC_DGT"), "/data/app/"};
    char bad[700] = {0};
    int32_t tasks = task_count();
    if (tasks != 1) snprintf(bad, sizeof bad, "%d threads", tasks);
    DIR* d = opendir("/proc/self/fd");
    struct dirent* e;
    int32_t self = d ? dirfd(d) : -1;
    while (bad[0] == 0 && d != NULL && (e = readdir(d)) != NULL) {
        if (e->d_name[0] == '.') continue;
        int32_t fd = atoi(e->d_name), ok = fd == self || fd <= 2 || fd == wegc_log_fd();   // stdio, liblog's copy: replaced in the child
        for (jint i = 0; i < n && !ok; i++) ok = al[i] == fd;
        if (ok) continue;
        char l[512] = {0}, p[64];
        snprintf(p, sizeof p, "/proc/self/fd/%d", fd);
        if (readlink(p, l, sizeof l - 1) < 0) continue;
        int32_t fl = fcntl(fd, F_GETFL);
        struct stat st;   // never a directory: ".." from it leads out of an isolated process' root
        if (fstat(fd, &st) != 0 || S_ISDIR(st.st_mode)) { snprintf(bad, sizeof bad, "fd %d -> %s (directory)", fd, l); break; }
        if ((fl & O_ACCMODE) == O_RDONLY && l[0] == '/')
            for (size_t i = 0; i < sizeof ro / sizeof ro[0] && !ok; i++) ok = ro[i] != NULL && strncmp(l, ro[i], strlen(ro[i])) == 0;
        if (!ok) snprintf(bad, sizeof bad, "fd %d -> %s (flags 0x%x)", fd, l, fl);
    }
    if (d) closedir(d);
    // ... and no shared mapping a child inherits may be or become writable ("sh mw" without "dc", MADV_DONTFORK)
    FILE* f = bad[0] == 0 ? fopen("/proc/self/smaps", "re") : NULL;
    char line[600], map[600] = {0};
    while (f != NULL && bad[0] == 0 && fgets(line, sizeof line, f) != NULL) {
        if (strncmp(line, "VmFlags:", 8) != 0) { if (strchr(line, '-') != NULL && strstr(line, "kB") == NULL) snprintf(map, sizeof map, "%s", line); continue; }
        if (strstr(line, " sh") && strstr(line, " mw") && !strstr(line, " dc")) snprintf(bad, sizeof bad, "shared writable mapping %s", map);
    }
    if (f) fclose(f);
    (*env)->ReleaseIntArrayElements(env, allowed, al, JNI_ABORT);
    return bad[0] ? (*env)->NewStringUTF(env, bad) : NULL;
}

// ---- children ----

// Common to both kinds, in the process proper: the parent's death ends it, no capabilities.
static void child_common(void) {
    if (prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0) != 0) die("pdeathsig");
    drop_caps();
}

// The app's main or :remote process: pid as the broker chose, its own mount namespace without the zygote directory.
// Returns the child's pid in the parent (the zygote), 0 in the child, -1 on failure.
JNIEXPORT jint JNICALL Java_probe_Zygote_nForkApp(JNIEnv* env, jclass c, jint pid, jintArray closeFds) {
    pid_t r = fork_with(CLONE_NEWNS, pid);
    if (r != 0) { if (r < 0) perror("zygote: fork"); return r < 0 ? -1 : r; }
    close_fds(env, closeFds);
    if (mount(NULL, "/", NULL, MS_REC | MS_SLAVE, NULL) != 0) die("mount slave");
    if (mount("tmpfs", ZDIR, "tmpfs", MS_NOSUID | MS_NODEV | MS_NOEXEC | MS_RDONLY, "mode=0") != 0) die("cover " ZDIR);
    child_common();
    return 0;
}

static void mkdirs(const char* p) {
    char b[512];
    snprintf(b, sizeof b, "%s", p);
    for (char* s = b + 1; *s; s++) if (*s == '/') { *s = 0; mkdir(b, 0755); *s = '/'; }
    mkdir(b, 0755);
}

// bind SRC (a directory or a file) to NEWROOT/DST, read-only unless rw; a missing SRC is skipped if optional
#define NR "/tmp"
static void bind_into(const char* src, const char* dst, int32_t rw, int32_t optional) {
    struct stat st;
    if (src == NULL || stat(src, &st) != 0) { if (optional) return; die(src ? src : "(null)"); }
    char t[512];
    snprintf(t, sizeof t, NR "%s", dst);
    if (S_ISDIR(st.st_mode)) mkdirs(t);
    else {
        char d[512]; snprintf(d, sizeof d, "%s", t); *strrchr(d, '/') = 0; mkdirs(d);
        int32_t f = open(t, O_CREAT | O_WRONLY | O_CLOEXEC, 0644); if (f >= 0) close(f);
    }
    if (mount(src, t, NULL, MS_BIND | MS_REC, NULL) != 0) die(t);
    if (!rw && mount(NULL, t, NULL, MS_BIND | MS_REMOUNT | MS_RDONLY | MS_NOSUID | MS_NODEV, NULL) != 0
            && mount(NULL, t, NULL, MS_BIND | MS_REMOUNT | MS_RDONLY | MS_NOSUID, NULL) != 0) die(t);
}

static void lo_up(void) {   // as bwrap --unshare-net: loopback up in the new network namespace
    int32_t s = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    struct ifreq r;
    memset(&r, 0, sizeof r);
    snprintf(r.ifr_name, sizeof r.ifr_name, "lo");
    if (s >= 0 && ioctl(s, SIOCGIFFLAGS, &r) == 0) { r.ifr_flags |= IFF_UP | IFF_RUNNING; ioctl(s, SIOCSIFFLAGS, &r); }
    if (s >= 0) close(s);
}

// An isolated process (box.sh isolated, see the top). uid/gid: the isolated uid inside, the app's outside. Returns the
// pid of the new pid namespace's init in the zygote, 0 in the process proper, -1 on failure.
JNIEXPORT jint JNICALL Java_probe_Zygote_nForkIsolated(JNIEnv* env, jclass c, jint pid, jint isoUid, jstring codePkg, jintArray closeFds) {
    uid_t outerUid = getuid();
    gid_t outerGid = getgid();
    int32_t sync[2];
    if (pipe2(sync, O_CLOEXEC) != 0) return -1;
    pid_t init = fork_with(CLONE_NEWUSER | CLONE_NEWNS | CLONE_NEWPID | CLONE_NEWNET | CLONE_NEWIPC, 0);
    if (init < 0) { close(sync[0]); close(sync[1]); return -1; }
    if (init > 0) {   // zygote: the child's uid/gid maps (its own uid only: no privilege needed), then let it go on
        char p[64], m[64];
        snprintf(m, sizeof m, "%d %d 1\n", isoUid, outerUid);
        snprintf(p, sizeof p, "/proc/%d/uid_map", init);
        int32_t ok = 1, fd = open(p, O_WRONLY | O_CLOEXEC);
        ok = fd >= 0 && write(fd, m, strlen(m)) == (ssize_t)strlen(m); if (fd >= 0) close(fd);
        snprintf(p, sizeof p, "/proc/%d/setgroups", init);
        fd = open(p, O_WRONLY | O_CLOEXEC); ok = ok && fd >= 0 && write(fd, "deny", 4) == 4; if (fd >= 0) close(fd);
        snprintf(m, sizeof m, "%d %d 1\n", isoUid, outerGid);
        snprintf(p, sizeof p, "/proc/%d/gid_map", init);
        fd = open(p, O_WRONLY | O_CLOEXEC); ok = ok && fd >= 0 && write(fd, m, strlen(m)) == (ssize_t)strlen(m); if (fd >= 0) close(fd);
        if (!ok) { perror("zygote: isolated uid map"); kill(init, SIGKILL); }
        close(sync[0]); if (write(sync[1], "g", 1) != 1) {} close(sync[1]);
        return ok ? init : -1;
    }
    // init of the new pid namespace (pid 1)
    close(sync[1]);
    char g;
    if (read(sync[0], &g, 1) != 1) _exit(127);
    close(sync[0]);
    close_fds(env, closeFds);
    if (prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0) != 0) die("pdeathsig");
    const char* cp = (*env)->GetStringUTFChars(env, codePkg, NULL);
    char apk[300], lib[300], sock[300];
    snprintf(apk, sizeof apk, "/data/app/%s", cp);
    snprintf(lib, sizeof lib, "/data/app-lib/%s", cp);
    snprintf(sock, sizeof sock, ZDIR "/iso/%d.sock", isoUid);
    if (mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL) != 0) die("mount private");
    if (mount("tmpfs", NR, "tmpfs", MS_NOSUID | MS_NODEV, "mode=0755") != 0) die("root tmpfs");
    // the same view as box.sh isolated: system, runtime, our components, the code package; nothing of the app's
    bind_into("/usr", "/usr", 0, 0); bind_into("/etc", "/etc", 0, 0);
    mkdirs(NR "/data"); if (mount("tmpfs", NR "/data", "tmpfs", MS_NOSUID | MS_NODEV, "mode=0771") != 0) die("data");
    // WEGC_J: wegc.dex is on the class path the zygote started with
    const char* comp[] = {getenv("WEGC_A"), getenv("WEGC_B"), getenv("WEGC_S"), getenv("WEGC_N"), getenv("WEGC_J"), getenv("WEGC_BIO"), getenv("WEGC_DGT")};
    for (size_t i = 0; i < sizeof comp / sizeof comp[0]; i++) if (comp[i] != NULL) bind_into(comp[i], comp[i], 0, 0);
    bind_into("/system", "/system", 0, 0);   // with Digitalis' binds under it (box.sh: /system/lib64, /system/bin ...)
    bind_into(apk, apk, 0, 0); bind_into(lib, lib, 0, 1);
    bind_into(sock, "/run/wegc/broker.sock", 1, 0);
    const char* dev[] = {"/dev/null", "/dev/zero", "/dev/full", "/dev/random", "/dev/urandom"};
    mkdirs(NR "/dev"); if (mount("tmpfs", NR "/dev", "tmpfs", MS_NOSUID, "mode=0755") != 0) die("dev");
    for (size_t i = 0; i < sizeof dev / sizeof dev[0]; i++) bind_into(dev[i], dev[i], 1, 0);
    mkdirs(NR "/dev/shm"); if (mount("tmpfs", NR "/dev/shm", "tmpfs", MS_NOSUID | MS_NODEV, "mode=1777") != 0) die("shm");
    mkdirs(NR "/tmp"); if (mount("tmpfs", NR "/tmp", "tmpfs", MS_NOSUID | MS_NODEV, "mode=1777") != 0) die("tmp");
    // /proc of the new pid namespace (before pivot_root: the kernel allows it while a proc of ours is visible)
    mkdirs(NR "/proc"); if (mount("proc", NR "/proc", "proc", MS_NOSUID | MS_NODEV | MS_NOEXEC, NULL) != 0) die("proc");
    if (symlink("usr/lib64", NR "/lib64") != 0 || symlink("usr/lib", NR "/lib") != 0 || symlink("usr/bin", NR "/bin") != 0) die("symlinks");
    mkdirs(NR "/.old");
    if (syscall(SYS_pivot_root, NR, NR "/.old") != 0) die("pivot_root");
    if (chdir("/") != 0 || umount2("/.old", MNT_DETACH) != 0 || rmdir("/.old") != 0) die("old root");
    if (mount(NULL, "/", NULL, MS_BIND | MS_REMOUNT | MS_RDONLY, NULL) != 0) {}   // the root tmpfs itself read-only
    lo_up();
    (*env)->ReleaseStringUTFChars(env, codePkg, cp);
    unsetenv("WAYLAND_DISPLAY"); unsetenv("XDG_RUNTIME_DIR"); unsetenv("PULSE_SERVER"); unsetenv("WEGC_OUT");
    pid_t p = fork_with(0, pid);
    if (p < 0) die("fork with pid");
    if (p == 0) { child_common(); return 0; }
    // init: no capabilities, wait for the process proper and end as it did
    drop_caps();
    int32_t st = 0;
    while (waitpid(p, &st, 0) < 0 && errno == EINTR) {}
    if (WIFSIGNALED(st)) { signal(WTERMSIG(st), SIG_DFL); kill(getpid(), WTERMSIG(st)); }
    _exit(WIFEXITED(st) ? WEXITSTATUS(st) : 128);
}

// In a new child: stdout/stderr (and liblog's copy of stderr) onto the log the broker sent; the native bridge
// prepared for the app's code (as SpecializeCommon: PreInitializeNativeBridge before ZygoteHooks.postForkChild).
JNIEXPORT void JNICALL Java_probe_Zygote_nChild(JNIEnv* env, jclass c, jint logFd, jstring wayland) {
    if (logFd >= 0) { dup2(logFd, 1); dup2(logFd, 2); wegc_log_redirect(logFd); close(logFd); }
    if (wayland != NULL) {
        const char* w = (*env)->GetStringUTFChars(env, wayland, NULL);
        setenv("WAYLAND_DISPLAY", w, 1);
        (*env)->ReleaseStringUTFChars(env, wayland, w);
    }
    if (getenv("WEGC_BIO") == NULL) return;
    void* nb = dlopen("libnativebridge.so", RTLD_NOW | RTLD_NOLOAD);   // libart's (loaded locally by libnativehelper)
    bool (*pre)(const char*, const char*) = nb ? (bool (*)(const char*, const char*))dlsym(nb, "PreInitializeNativeBridge") : NULL;
    if (pre == NULL || !pre(".", "arm64")) fprintf(stderr, "zygote child: native bridge not pre-initialised\n");
}

// ---- in a Flatpak (box-flatpak.sh zygote): every process of the app shares the one portal sub-sandbox of the app ----

JNIEXPORT jint JNICALL Java_probe_Zygote_nOpenPath(JNIEnv* env, jclass c, jstring path) {
    const char* p = (*env)->GetStringUTFChars(env, path, NULL);
    int32_t fd = open(p, O_PATH | O_CLOEXEC);
    (*env)->ReleaseStringUTFChars(env, path, p);
    return fd;
}

JNIEXPORT void JNICALL Java_probe_Zygote_nWrite(JNIEnv* env, jclass c, jint fd) { if (write(fd, "g", 1) != 1) perror("zygote: go"); }
JNIEXPORT jint JNICALL Java_probe_Zygote_nPipe(JNIEnv* env, jclass c, jintArray out) {
    int32_t p[2];
    if (pipe2(p, O_CLOEXEC) != 0) return -1;
    (*env)->SetIntArrayRegion(env, out, 0, 2, p);
    return 0;
}

// glibc's fork (no clone3 here: Flatpak's seccomp filter; pids as the kernel gives them, the broker learns them before
// the child runs: it waits on the pipe). sockFd >= 0: an isolated process, with its own broker socket as fd 5 in place of the
// app's. Not dumpable, as Zygote does for apps: no process of the app reads the others' /proc/PID/fd, mem, environ.
JNIEXPORT jint JNICALL Java_probe_Zygote_nForkPlain(JNIEnv* env, jclass c, jint wait, jint waitW, jint isoUid, jint sockFd, jstring codePkg, jintArray closeFds) {
    pid_t p = fork();
    if (p != 0) { if (p < 0) perror("zygote: fork"); return p < 0 ? -1 : p; }
    close(waitW);
    char g;
    if (read(wait, &g, 1) != 1) _exit(127);
    close(wait);
    close_fds(env, closeFds);
    if (sockFd >= 0) {
        if (dup2(sockFd, 5) != 5) die("socket");
        close(sockFd);
        void (*set)(uint32_t) = (void (*)(uint32_t))dlsym(RTLD_DEFAULT, "wegc_set_uid");
        if (set == NULL) die("wegc_set_uid");
        set((uint32_t)isoUid);
        unsetenv("WAYLAND_DISPLAY"); unsetenv("XDG_RUNTIME_DIR"); unsetenv("PULSE_SERVER"); unsetenv("WEGC_OUT");
        const char* cp = (*env)->GetStringUTFChars(env, codePkg, NULL);
        char apk[300], lib[300];
        snprintf(apk, sizeof apk, "/data/app/%s", cp); snprintf(lib, sizeof lib, "/data/app-lib/%s", cp);
        const char* ro[] = {"/usr", "/etc", "/app", "/system", "/apex", "/proc", "/sys/devices/system/cpu", apk, lib, getenv("WEGC_A"), getenv("WEGC_B"),
                            getenv("WEGC_S"), getenv("WEGC_N"), getenv("WEGC_J"), getenv("WEGC_BIO"), getenv("WEGC_DGT")};
        if (seal_landlock(ro, sizeof ro / sizeof ro[0]) != 0 && getenv("WEGC_NO_LANDLOCK") == NULL) die("landlock");
        (*env)->ReleaseStringUTFChars(env, codePkg, cp);
    }
    if (prctl(PR_SET_DUMPABLE, 0, 0, 0, 0) != 0) die("dumpable");
    child_common();
    return 0;
}

JNIEXPORT jint JNICALL Java_probe_Zygote_nLandlock(JNIEnv* env, jclass c) { return (jint)seal_landlock_abi(); }
JNIEXPORT void JNICALL Java_probe_Zygote_nSeal(JNIEnv* env, jclass c) { if (seal_seccomp() != 0) die("seccomp"); }

JNIEXPORT void JNICALL Java_probe_Zygote_nNotDumpable(JNIEnv* env, jclass c) { if (prctl(PR_SET_DUMPABLE, 0, 0, 0, 0) != 0) die("dumpable"); }
