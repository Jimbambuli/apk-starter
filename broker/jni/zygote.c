// ahl.Zygote natives (part of libahl_app): the zygote of one app and the broker's side of its control socket.
//
// Each app has its own zygote (box.sh zygote: the app's sandbox, ART and the framework started and initialised once; natively
// bwrap, in a Flatpak a portal sub-sandbox), from which every process of that app is forked, as Android's app zygote /
// ZygoteInit: the app's main and :remote processes, and isolated processes (android:isolatedProcess, e.g. the WebView's
// renderers) with their own uid. Neither needs a privilege or a namespace of its own: plain fork, the pids as the kernel
// gives them (the broker learns a pid before the process runs, so pids stay unique among the apps as on Android).
// What a process may reach of the broker hangs on one descriptor, fd 5 (an O_PATH descriptor of the socket of its uid;
// /run/ahl/broker.sock is a link to /proc/self/fd/5): an isolated process gets its own in the fork, before it runs.
// The zygote also holds the control socket (fd 6), closed in every child. No process of the app is dumpable (as Zygote
// does for apps that are not debuggable), so none reads the fds, memory or environment of another (nor the zygote's).
// An isolated process shares the namespaces of its app's sandbox; seal.h is what confines it inside.
#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/capability.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/timerfd.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include "seal.h"

void ahl_log_redirect(int32_t fd);   // app_jni.c: liblog's copy of stderr onto fd
int32_t ahl_log_fd(void);           // app_jni.c: that copy (-1: none)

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

// Bluetooth only through the broker: no such sockets (an app with INTERNET is in the host's network namespace), also not with io_uring
static void no_bluetooth(void) {
    struct sock_filter f[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
#if defined(__x86_64__)
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_X86_64, 1, 0),
#else
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0),
#endif
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | ENOSYS),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
#if defined(__x86_64__)
        BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, 0x40000000, 0, 1), BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | ENOSYS),   // x32
#endif
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_io_uring_setup, 0, 1), BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_socket, 0, 3),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AF_BLUETOOTH, 0, 1), BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EAFNOSUPPORT),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW)};
    struct sock_fprog p = {sizeof f / sizeof f[0], f};
    if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &p, 0, 0) != 0) die("seccomp");
}

static void close_fds(JNIEnv* env, jintArray fds) {
    jint n = (*env)->GetArrayLength(env, fds);
    jint* f = (*env)->GetIntArrayElements(env, fds, NULL);
    for (jint i = 0; i < n; i++) close(f[i]);
    (*env)->ReleaseIntArrayElements(env, fds, f, JNI_ABORT);
}

// ---- zygote: control socket (SOCK_SEQPACKET: one command per message, file descriptors as SCM_RIGHTS) ----

JNIEXPORT jint JNICALL Java_ahl_Zygote_nListen(JNIEnv* env, jclass c, jstring path) {
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    const char* p = (*env)->GetStringUTFChars(env, path, NULL);
    snprintf(a.sun_path, sizeof a.sun_path, "%s", p);
    (*env)->ReleaseStringUTFChars(env, path, p);
    unlink(a.sun_path);
    int32_t fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (fd < 0 || bind(fd, (struct sockaddr*)&a, sizeof a) != 0 || listen(fd, 1) != 0) { perror("zygote: listen"); return -1; }
    return fd;
}

JNIEXPORT jint JNICALL Java_ahl_Zygote_nAccept(JNIEnv* env, jclass c, jint fd) {
    int32_t r;
    while ((r = accept4(fd, NULL, NULL, SOCK_CLOEXEC)) < 0 && errno == EINTR) {}
    return r;
}

// one message; sendFd (and sendFd2) >= 0 go along as SCM_RIGHTS. false if the peer is gone
JNIEXPORT jboolean JNICALL Java_ahl_Zygote_nSend(JNIEnv* env, jclass c, jint fd, jstring msg, jint sendFd, jint sendFd2) {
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

// one message, or null at the end of the connection; the file descriptors that came along in fdOut (else -1)
JNIEXPORT jstring JNICALL Java_ahl_Zygote_nRecv(JNIEnv* env, jclass c, jint fd, jintArray fdOut) {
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
JNIEXPORT void JNICALL Java_ahl_Zygote_nNullStdin(JNIEnv* env, jclass c) {
    int32_t fd = open("/dev/null", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) { dup2(fd, 0); close(fd); }
}

JNIEXPORT void JNICALL Java_ahl_Zygote_nClose(JNIEnv* env, jclass c, jint fd) { if (fd >= 0) close(fd); }

// 1: fd readable (or hung up), 0: timeout
JNIEXPORT jint JNICALL Java_ahl_Zygote_nPoll(JNIEnv* env, jclass c, jint fd, jint ms) {
    struct pollfd p = {fd, POLLIN, 0};
    int32_t r = poll(&p, 1, ms);
    return r > 0 ? 1 : 0;
}

// an ended child: (pid << 32) | exit code (128 + signal when killed); -1: none
JNIEXPORT jlong JNICALL Java_ahl_Zygote_nReap(JNIEnv* env, jclass c) {
    int32_t st;
    pid_t p = waitpid(-1, &st, WNOHANG);
    if (p <= 0) return -1;
    int32_t code = WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
    return ((jlong)p << 32) | (uint32_t)code;
}

JNIEXPORT void JNICALL Java_ahl_Zygote_nKill(JNIEnv* env, jclass c, jint pid) { if (pid > 0) kill(pid, SIGKILL); }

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
JNIEXPORT jstring JNICALL Java_ahl_Zygote_nCheckFds(JNIEnv* env, jclass c, jintArray allowed) {
    jint n = (*env)->GetArrayLength(env, allowed);
    jint* al = (*env)->GetIntArrayElements(env, allowed, NULL);
    const char* ro[] = {"/system/", "/usr/", "/etc/", "/dev/null", "/dev/zero", "/dev/urandom", "/dev/random", getenv("AHL_A"),
                        getenv("AHL_B"), getenv("AHL_S"), getenv("AHL_N"), getenv("AHL_BIO"), getenv("AHL_DGT"), "/data/app/"};
    char bad[700] = {0};
    int32_t tasks = task_count();
    if (tasks != 1) snprintf(bad, sizeof bad, "%d threads", tasks);
    DIR* d = opendir("/proc/self/fd");
    struct dirent* e;
    int32_t self = d ? dirfd(d) : -1;
    while (bad[0] == 0 && d != NULL && (e = readdir(d)) != NULL) {
        if (e->d_name[0] == '.') continue;
        int32_t fd = atoi(e->d_name), ok = fd == self || fd <= 2 || fd == ahl_log_fd();   // stdio, liblog's copy: replaced in the child
        for (jint i = 0; i < n && !ok; i++) ok = al[i] == fd;
        if (ok) continue;
        char l[512] = {0}, p[64];
        snprintf(p, sizeof p, "/proc/self/fd/%d", fd);
        if (readlink(p, l, sizeof l - 1) < 0) continue;
        int32_t fl = fcntl(fd, F_GETFL);
        struct stat st;   // never a directory: openat() and ".." from it reach what an isolated process must not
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

// In a new child: stdout/stderr (and liblog's copy of stderr) onto the log the broker sent; the native bridge
// prepared for the app's code (as SpecializeCommon: PreInitializeNativeBridge before ZygoteHooks.postForkChild).
JNIEXPORT void JNICALL Java_ahl_Zygote_nChild(JNIEnv* env, jclass c, jint logFd, jstring wayland) {
    if (logFd >= 0) { dup2(logFd, 1); dup2(logFd, 2); ahl_log_redirect(logFd); close(logFd); }
    if (wayland != NULL) {
        const char* w = (*env)->GetStringUTFChars(env, wayland, NULL);
        // libwayland-client takes no socket path of sun_path's length (108) or more (a Flatpak's data folder in a long home):
        // such a path goes through its directory, which the process keeps open (/proc/self/fd/N/NAME, as wlfocus.c binds it)
        const char* slash = strrchr(w, '/');
        char via[108];
        int dir = strlen(w) >= sizeof via && slash != NULL ? open(slash == w ? "/" : strndupa(w, (size_t)(slash - w)), O_PATH | O_DIRECTORY) : -1;
        if (dir >= 0 && (size_t)snprintf(via, sizeof via, "/proc/self/fd/%d/%s", dir, slash + 1) < sizeof via) setenv("WAYLAND_DISPLAY", via, 1);
        else setenv("WAYLAND_DISPLAY", w, 1);
        (*env)->ReleaseStringUTFChars(env, wayland, w);
    }
    if (getenv("AHL_BIO") == NULL) return;
    void* nb = dlopen("libnativebridge.so", RTLD_NOW | RTLD_NOLOAD);   // libart's (loaded locally by libnativehelper)
    bool (*pre)(const char*, const char*) = nb ? (bool (*)(const char*, const char*))dlsym(nb, "PreInitializeNativeBridge") : NULL;
    if (pre == NULL || !pre(".", "arm64")) fprintf(stderr, "zygote child: native bridge not pre-initialised\n");
}

JNIEXPORT jint JNICALL Java_ahl_Zygote_nOpenPath(JNIEnv* env, jclass c, jstring path) {
    const char* p = (*env)->GetStringUTFChars(env, path, NULL);
    int32_t fd = open(p, O_PATH | O_CLOEXEC);
    (*env)->ReleaseStringUTFChars(env, path, p);
    return fd;
}

JNIEXPORT void JNICALL Java_ahl_Zygote_nWrite(JNIEnv* env, jclass c, jint fd) { if (write(fd, "g", 1) != 1) perror("zygote: go"); }
JNIEXPORT jint JNICALL Java_ahl_Zygote_nPipe(JNIEnv* env, jclass c, jintArray out) {
    int32_t p[2];
    if (pipe2(p, O_CLOEXEC) != 0) return -1;
    (*env)->SetIntArrayRegion(env, out, 0, 2, p);
    return 0;
}

JNIEXPORT void JNICALL Java_ahl_Zygote_nNotDumpable(JNIEnv* env, jclass c) { if (prctl(PR_SET_DUMPABLE, 0, 0, 0, 0) != 0) die("dumpable"); }

// The fork: 0 in the child once the broker knows its pid (the zygote writes into the pipe wait/waitW), the pid in the
// zygote, -1 on failure. sockFd >= 0: an isolated process of uid isoUid with the code of codePkg. debug: dumpable.
JNIEXPORT jint JNICALL Java_ahl_Zygote_nFork(JNIEnv* env, jclass c, jint wait, jint waitW, jint isoUid, jint sockFd, jstring codePkg, jboolean debug, jintArray closeFds) {
    pid_t p = fork();
    if (p != 0) { if (p < 0) perror("zygote: fork"); return p < 0 ? -1 : p; }
    close(waitW);
    if (prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0) != 0) die("pdeathsig");
    char g;
    if (read(wait, &g, 1) != 1) _exit(127);   // not wanted, or the zygote is gone
    close(wait);
    close_fds(env, closeFds);
    drop_caps();
    no_bluetooth();
    if (prctl(PR_SET_DUMPABLE, debug && sockFd < 0, 0, 0, 0) != 0) die("dumpable");
    if (sockFd < 0) return 0;
    if (dup2(sockFd, 5) != 5) die("socket");
    close(sockFd);
    void (*set)(uint32_t) = (void (*)(uint32_t))dlsym(RTLD_DEFAULT, "ahl_set_uid");   // libahluid.so
    if (set == NULL) die("ahl_set_uid");
    set((uint32_t)isoUid);
    unsetenv("WAYLAND_DISPLAY"); unsetenv("XDG_RUNTIME_DIR"); unsetenv("PULSE_SERVER"); unsetenv("AHL_OUT");
    const char* cp = (*env)->GetStringUTFChars(env, codePkg, NULL);
    char apk[300], lib[300];
    snprintf(apk, sizeof apk, "/data/app/%s", cp); snprintf(lib, sizeof lib, "/data/app-lib/%s", cp);
    (*env)->ReleaseStringUTFChars(env, codePkg, cp);
    // /data/resource-cache: the idmaps and fabricated overlays every app's resources load (on a device readable for all apps)
    // /product: the system's app partition (on the device-ART path the WebView provider's APK, box.sh zygote)
    const char* ro[] = {"/usr", "/etc", "/app", "/system", "/product", "/apex", "/proc", "/sys/devices/system/cpu", "/data/resource-cache", apk, lib, getenv("AHL_A"), getenv("AHL_B"),
                        getenv("AHL_S"), getenv("AHL_N"), getenv("AHL_J"), getenv("AHL_BIO"), getenv("AHL_DGT")};
    if (seal_landlock_abi() >= 1 && seal_landlock(ro, sizeof ro / sizeof ro[0], NULL) != 0) die("landlock");
    return 0;
}

// an isolated process once it is connected to the broker, before any foreign code: without seccomp it does not run
JNIEXPORT void JNICALL Java_ahl_Zygote_nSeal(JNIEnv* env, jclass c) {
    if (seal_seccomp() != 0) die("seccomp");
    if (seal_landlock_abi() < 1) { fprintf(stderr, "zygote child: isolated process without Landlock (not in this kernel): ends\n"); _exit(127); }
}

// whether this kernel has Landlock, which confines isolated processes (the zygote starts none without it)
JNIEXPORT jboolean JNICALL Java_ahl_Zygote_nLandlock(JNIEnv* env, jclass c) { return seal_landlock_abi() >= 1; }

// ---- the broker's timers and end (ahl.Clock, ahl.Life) ----

JNIEXPORT jint JNICALL Java_ahl_Clock_nTimer(JNIEnv* env, jclass c, jboolean rtc) {
    return timerfd_create(rtc ? CLOCK_REALTIME : CLOCK_BOOTTIME, TFD_CLOEXEC | TFD_NONBLOCK);
}

JNIEXPORT void JNICALL Java_ahl_Clock_nArm(JNIEnv* env, jclass c, jint fd, jboolean rtc, jlong ms) {
    struct itimerspec t = {.it_value = {.tv_sec = ms / 1000, .tv_nsec = ms % 1000 * 1000000}};
    if (timerfd_settime(fd, TFD_TIMER_ABSTIME | (rtc ? TFD_TIMER_CANCEL_ON_SET : 0), &t, NULL) != 0) perror("clock: timerfd_settime");
}

JNIEXPORT jint JNICALL Java_ahl_Life_nLock(JNIEnv* env, jclass c, jstring path) {
    const char* p = (*env)->GetStringUTFChars(env, path, NULL);
    int32_t fd = open(p, O_RDWR | O_CREAT | O_CLOEXEC, 0600);
    (*env)->ReleaseStringUTFChars(env, path, p);
    if (fd >= 0 && flock(fd, LOCK_EX | LOCK_NB) != 0) { close(fd); fd = -1; }
    return fd;
}

// ---- test networks (ahl.TestNetworks): a persistent TUN/TAP device the CTS setup made beforehand, owned by the broker's
// uid; attaching to it (TUNSETIFF with its name) needs no CAP_NET_ADMIN, creating one would. -errno on failure.
#include <linux/if.h>
#include <linux/if_tun.h>
#include <sys/ioctl.h>
JNIEXPORT jint JNICALL Java_ahl_TestNetworks_nAttach(JNIEnv* env, jclass c, jstring name, jboolean tun) {
    struct ifreq r;
    memset(&r, 0, sizeof r);
    const char* n = (*env)->GetStringUTFChars(env, name, NULL);
    snprintf(r.ifr_name, IFNAMSIZ, "%s", n);
    (*env)->ReleaseStringUTFChars(env, name, n);
    r.ifr_flags = (tun ? IFF_TUN : IFF_TAP) | IFF_NO_PI;
    int32_t fd = open("/dev/net/tun", O_RDWR | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return -errno;
    if (ioctl(fd, TUNSETIFF, &r) != 0) { int32_t e = errno; close(fd); return -e; }
    return fd;
}
