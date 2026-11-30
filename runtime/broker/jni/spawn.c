// spawn SOCK|- CTL|- CMD... : (box.sh) runs CMD (bwrap, flatpak-spawn) with an O_PATH descriptor of SOCK on fd 5 (the broker
// socket of the app's uid: /run/wegc/broker.sock -> /proc/self/fd/5 in its sandbox) and, for an app's zygote, its control
// connection to CTL on fd 6 (-: neither, a tool). CMD dies with the broker thread that started it (as apps with system_server; bwrap's
// --die-with-parent does not reach this outer process) and has none of the broker's capabilities (CAP_BLOCK_SUSPEND for
// EventHub, ambient), as zygote drops system_server's.
// spawn SOCK|- CTL|- --retry CMD... : (box-flatpak.sh) CMD is a flatpak-spawn whose sandbox says on fd 200 that it began; one that
// fails before that is tried again: `flatpak run` can fail while other instances are being set up ("Extension
// org.freedesktop.Platform.GL.default has invalid merge-dirs", flatpak 1.16.6), and the portal only passes the failure on.
#define _GNU_SOURCE
#include <fcntl.h>
#include <linux/capability.h>
#include <signal.h>
#include <stdlib.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

static int fail(const char* what);
static int32_t retry(char** cmd) {
    for (int32_t i = 0;; i++) {
        int32_t p[2], st;
        if (pipe2(p, O_CLOEXEC | O_NONBLOCK) != 0 || dup2(p[1], 200) != 200) return fail("pipe");
        pid_t me = getpid(), c = fork();
        if (c < 0) return fail("fork");
        if (c == 0) {
            prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
            if (getppid() != me) _exit(127);
            execvp(cmd[0], cmd);
            _exit(fail(cmd[0]));
        }
        close(p[1]); close(200);
        while (waitpid(c, &st, 0) < 0) { }
        char b;
        int32_t began = read(p[0], &b, 1) == 1;
        close(p[0]);
        if (began || !WIFEXITED(st) || WEXITSTATUS(st) != 1 || i == 4) return WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
        fprintf(stderr, "spawn: the sandbox did not begin, again\n");
        usleep(100000 << i);
    }
}

static int fail(const char* what) { fprintf(stderr, "spawn: "); perror(what); return 127; }

static int32_t run(char** cmd) {
    if (strcmp(cmd[0], "--retry") == 0) return retry(cmd + 1);
    execvp(cmd[0], cmd);
    return fail(cmd[0]);
}

int main(int argc, char** argv) {
    if (argc < 4) { fprintf(stderr, "usage: spawn SOCK|- CTL|- CMD...\n"); return 2; }
    prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
    prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_CLEAR_ALL, 0, 0, 0);
    struct __user_cap_header_struct h = {_LINUX_CAPABILITY_VERSION_3, 0};
    struct __user_cap_data_struct d[2];
    memset(d, 0, sizeof d);
    if (syscall(SYS_capset, &h, d) != 0) return fail("capset");
    if (argv[1][0] == '-') return run(argv + 3);
    int32_t s = -1, p = open(argv[1], O_PATH | O_CLOEXEC);
    if (p < 0) return fail(argv[1]);
    if (argv[2][0] != '-') {
        struct sockaddr_un a = {.sun_family = AF_UNIX};
        snprintf(a.sun_path, sizeof a.sun_path, "%s", argv[2]);
        if ((s = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0)) < 0 || connect(s, (struct sockaddr*)&a, sizeof a) != 0) return fail(argv[2]);
    }
    if ((p = fcntl(p, F_DUPFD_CLOEXEC, 7)) < 0 || dup2(p, 5) != 5) return fail("fd 5");
    if (s >= 0 && ((s = fcntl(s, F_DUPFD_CLOEXEC, 7)) < 0 || dup2(s, 6) != 6)) return fail("fd 6");
    return run(argv + 3);
}
