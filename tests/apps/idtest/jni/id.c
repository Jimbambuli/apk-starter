// libidtest (io.github.jimbambuli.ahl.idtest): the uid as libc and the kernel answer it, the process' broker session
// descriptors, fork, descriptors of another process (pidfd_getfd), a connect through a descriptor's path.
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

#define FN(name) Java_io_github_jimbambuli_ahl_idtest_N_##name

// "getuid geteuid SYS_getuid SYS_geteuid st_uid": libc, the system call, the owner of a file the process makes (memfd)
JNIEXPORT jstring JNICALL FN(uids)(JNIEnv* env, jclass c) {
    (void)c;
    int32_t m = (int32_t)syscall(SYS_memfd_create, "id", 0);
    struct stat st;
    long owner = m >= 0 && fstat(m, &st) == 0 ? (long)st.st_uid : -errno;
    if (m >= 0) close(m);
    char b[160];
    snprintf(b, sizeof b, "getuid=%u geteuid=%u sys-getuid=%ld sys-geteuid=%ld memfd-st_uid=%ld", (unsigned)getuid(), (unsigned)geteuid(),
             (long)syscall(SYS_getuid), (long)syscall(SYS_geteuid), owner);
    return (*env)->NewStringUTF(env, b);
}

// the owner of a path as stat() answers
JNIEXPORT jint JNICALL FN(statUid)(JNIEnv* env, jclass c, jstring path) {
    (void)c;
    const char* p = (*env)->GetStringUTFChars(env, path, NULL);
    struct stat st;
    int32_t r = stat(p, &st) == 0 ? (int32_t)st.st_uid : -errno;
    (*env)->ReleaseStringUTFChars(env, path, p);
    return r;
}

// descriptors of connected Unix sockets whose peer is a socket file "*.sock" (the broker's): "fd=path ..."
JNIEXPORT jstring JNICALL FN(sessions)(JNIEnv* env, jclass c) {
    (void)c;
    char out[2048] = "";
    size_t n = 0;
    for (int32_t fd = 0; fd < 1024; fd++) {
        struct sockaddr_un a;
        socklen_t l = sizeof a;
        memset(&a, 0, sizeof a);
        if (getpeername(fd, (struct sockaddr*)&a, &l) != 0 || a.sun_family != AF_UNIX || l <= sizeof(sa_family_t) || a.sun_path[0] == 0) continue;
        size_t pl = strlen(a.sun_path);
        if (pl < 5 || strcmp(a.sun_path + pl - 5, ".sock") != 0) continue;
        n += (size_t)snprintf(out + n, sizeof out - n, "%s%d=%s", n ? " " : "", fd, a.sun_path);
        if (n >= sizeof out) break;
    }
    return (*env)->NewStringUTF(env, out);
}

JNIEXPORT jint JNICALL FN(fork)(JNIEnv* env, jclass c) { (void)env; (void)c; pid_t p = fork(); return p < 0 ? -errno : p; }
JNIEXPORT void JNICALL FN(exit)(JNIEnv* env, jclass c, jint code) { (void)env; (void)c; _exit(code); }
JNIEXPORT jint JNICALL FN(dup2)(JNIEnv* env, jclass c, jint from, jint to) { (void)env; (void)c; return dup2(from, to) < 0 ? -errno : 0; }

// waits up to MS for PID: its exit status, 128+signal, -1 if still running (then killed)
JNIEXPORT jint JNICALL FN(wait)(JNIEnv* env, jclass c, jint pid, jint ms) {
    (void)env; (void)c;
    int32_t st = 0;
    for (int32_t i = 0; i < ms / 10; i++) {
        if (waitpid(pid, (int*)&st, WNOHANG) == pid) return WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
        usleep(10000);
    }
    kill(pid, SIGKILL);
    waitpid(pid, (int*)&st, 0);
    return -1;
}

// a socket after MS: "open" (nothing to read), "eof" (the peer closed it), "data", or an error
JNIEXPORT jstring JNICALL FN(state)(JNIEnv* env, jclass c, jint fd, jint ms) {
    (void)c;
    struct pollfd p = {.fd = fd, .events = POLLIN | POLLRDHUP};
    int32_t r = poll(&p, 1, ms);
    const char* s = "open";
    char e[64];
    if (r < 0) { snprintf(e, sizeof e, "poll-e%d", errno); s = e; }
    else if (r > 0) {
        char b;
        ssize_t n = recv(fd, &b, 1, MSG_PEEK | MSG_DONTWAIT);
        if (n == 0 || (p.revents & (POLLHUP | POLLRDHUP))) s = "eof";
        else if (n > 0) s = "data";
        else { snprintf(e, sizeof e, "recv-e%d", errno); s = e; }
    }
    return (*env)->NewStringUTF(env, s);
}

// descriptor FD of process PID (pidfd_getfd): the new descriptor or -errno
JNIEXPORT jint JNICALL FN(grab)(JNIEnv* env, jclass c, jint pid, jint fd) {
    (void)env; (void)c;
    int32_t p = (int32_t)syscall(434 /* pidfd_open */, pid, 0);
    if (p < 0) return -errno;
    int32_t r = (int32_t)syscall(438 /* pidfd_getfd */, p, fd, 0);
    int32_t e = errno;
    close(p);
    return r < 0 ? -e : r;
}

// one message from a zygote's control connection (SOCK_SEQPACKET with descriptors), waiting up to MS: "text fds=a,b" or ""
JNIEXPORT jstring JNICALL FN(recvCmd)(JNIEnv* env, jclass c, jint fd, jint ms, jintArray fds) {
    (void)c;
    struct pollfd p = {.fd = fd, .events = POLLIN};
    if (poll(&p, 1, ms) != 1) return (*env)->NewStringUTF(env, "");
    char b[1024], ctl[CMSG_SPACE(4 * sizeof(int))];
    struct iovec io = {b, sizeof b - 1};
    struct msghdr m = {.msg_iov = &io, .msg_iovlen = 1, .msg_control = ctl, .msg_controllen = sizeof ctl};
    ssize_t n = recvmsg(fd, &m, MSG_DONTWAIT);
    if (n < 0) { snprintf(b, sizeof b, "recv-e%d", errno); return (*env)->NewStringUTF(env, b); }
    b[n] = 0;
    jint got[2] = {-1, -1};
    for (struct cmsghdr* h = CMSG_FIRSTHDR(&m); h != NULL; h = CMSG_NXTHDR(&m, h))
        if (h->cmsg_level == SOL_SOCKET && h->cmsg_type == SCM_RIGHTS)
            for (size_t i = 0; i < (h->cmsg_len - CMSG_LEN(0)) / sizeof(int) && i < 2; i++) got[i] = ((int*)CMSG_DATA(h))[i];
    (*env)->SetIntArrayRegion(env, fds, 0, 2, got);
    return (*env)->NewStringUTF(env, b);
}

// connect() to the socket file a descriptor (O_PATH) refers to: 0 or -errno
JNIEXPORT jint JNICALL FN(connectFd)(JNIEnv* env, jclass c, jint fd) {
    (void)env; (void)c;
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    snprintf(a.sun_path, sizeof a.sun_path, "/proc/self/fd/%d", fd);
    int32_t s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0) return -errno;
    int32_t r = connect(s, (struct sockaddr*)&a, sizeof a) == 0 ? 0 : -errno;
    close(s);
    return r;
}
