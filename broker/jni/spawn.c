// spawn SOCK|- CTL|- CMD... : (box.sh) runs CMD (bwrap, flatpak-spawn) with an O_PATH descriptor of SOCK on fd 5 (the broker
// socket of the app's uid: /run/wegc/broker.sock -> /proc/self/fd/5 in its sandbox) and, for an app's zygote, its control
// connection to CTL on fd 6 (-: neither, a tool). CMD dies with the broker thread that started it (as apps with system_server; bwrap's
// --die-with-parent does not reach this outer process) and has none of the broker's capabilities (CAP_BLOCK_SUSPEND for
// EventHub, ambient), as zygote drops system_server's.
#define _GNU_SOURCE
#include <fcntl.h>
#include <linux/capability.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <unistd.h>

static int fail(const char* what) { fprintf(stderr, "spawn: "); perror(what); return 127; }

int main(int argc, char** argv) {
    if (argc < 4) { fprintf(stderr, "usage: spawn SOCK|- CTL|- CMD...\n"); return 2; }
    prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
    prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_CLEAR_ALL, 0, 0, 0);
    struct __user_cap_header_struct h = {_LINUX_CAPABILITY_VERSION_3, 0};
    struct __user_cap_data_struct d[2];
    memset(d, 0, sizeof d);
    if (syscall(SYS_capset, &h, d) != 0) return fail("capset");
    if (argv[1][0] == '-') { execvp(argv[3], argv + 3); return fail(argv[3]); }
    int32_t s = -1, p = open(argv[1], O_PATH | O_CLOEXEC);
    if (p < 0) return fail(argv[1]);
    if (argv[2][0] != '-') {
        struct sockaddr_un a = {.sun_family = AF_UNIX};
        snprintf(a.sun_path, sizeof a.sun_path, "%s", argv[2]);
        if ((s = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0)) < 0 || connect(s, (struct sockaddr*)&a, sizeof a) != 0) return fail(argv[2]);
    }
    if ((p = fcntl(p, F_DUPFD_CLOEXEC, 7)) < 0 || dup2(p, 5) != 5) return fail("fd 5");
    if (s >= 0 && ((s = fcntl(s, F_DUPFD_CLOEXEC, 7)) < 0 || dup2(s, 6) != 6)) return fail("fd 6");
    execvp(argv[3], argv + 3);
    return fail(argv[3]);
}
