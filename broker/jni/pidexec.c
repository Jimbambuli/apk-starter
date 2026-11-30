// pidexec [-k] PID COMMAND [ARGS...]: runs COMMAND as process PID of the current (new) pid namespace, without capabilities.
// Started by box.sh as the first command in an app's own pid namespace (bwrap --unshare-pid --cap-add CAP_SYS_ADMIN,
// which the app's user namespace allows): clone3 with set_tid needs CAP_SYS_ADMIN in the namespace's user namespace.
// The broker picks PID (unique per app process, as Android pids are) and finds it again from SO_PEERCRED via
// /proc/<pid>/status NSpid. Both processes drop all capabilities; this one waits and exits with the command's status.
// -k (an app's zygote, probe.Zygote): COMMAND keeps the capabilities of the sandbox's user namespace (it forks the app's
// processes with chosen pids and sets up their namespaces; each child drops them before app code runs).
#define _GNU_SOURCE
#include <errno.h>
#include <linux/capability.h>
#include <linux/sched.h>
#include <sched.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

static void dropCaps(void) {
    for (int32_t c = 0; c <= 63; c++) prctl(PR_CAPBSET_DROP, c, 0, 0, 0);
    prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_CLEAR_ALL, 0, 0, 0);
    struct __user_cap_header_struct h = {_LINUX_CAPABILITY_VERSION_3, 0};
    struct __user_cap_data_struct d[2];
    memset(d, 0, sizeof d);
    if (syscall(SYS_capset, &h, d) != 0) { perror("pidexec: capset"); _exit(127); }
    prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0);
}

int main(int argc, char** argv) {
    int keep = argc > 1 && strcmp(argv[1], "-k") == 0;
    if (keep) { argc--; argv++; }
    if (argc < 3) { fprintf(stderr, "usage: pidexec [-k] PID COMMAND [ARGS...]\n"); return 2; }
    pid_t want = (pid_t)atoi(argv[1]);
    struct clone_args a;
    memset(&a, 0, sizeof a);
    a.exit_signal = SIGCHLD;
    a.set_tid = (uint64_t)(uintptr_t)&want;
    a.set_tid_size = 1;
    long pid = syscall(SYS_clone3, &a, sizeof a);
    if (pid < 0) { fprintf(stderr, "pidexec: clone3 set_tid %d: %s\n", want, strerror(errno)); return 127; }
    if (pid == 0) {
        if (!keep) dropCaps();
        execvp(argv[2], argv + 2);
        fprintf(stderr, "pidexec: exec %s: %s\n", argv[2], strerror(errno));
        _exit(127);
    }
    dropCaps();
    int32_t st = 0;
    while (waitpid((pid_t)pid, &st, 0) < 0 && errno == EINTR) {}
    if (WIFSIGNALED(st)) { signal(WTERMSIG(st), SIG_DFL); kill(getpid(), WTERMSIG(st)); }
    return WIFEXITED(st) ? WEXITSTATUS(st) : 128;
}
