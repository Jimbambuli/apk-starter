// dexrun idle|now CMD...: (box.sh bootimage, dexopt) runs CMD, dex2oat, inside its sandbox for the broker (probe.Dexopt).
// Standard input is the broker's pipe: 'p' stops CMD, 'c' lets it go on, the end of the pipe (the broker is gone, or does
// not want it any more) kills it. idle: only with processor and disk time nobody else wants. Bounded: processor time,
// file size, address space, no core dump. Exit code: CMD's, 128 + N after signal N.
#define _GNU_SOURCE
#include <fcntl.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

static void limit(int32_t what, uint64_t v) { struct rlimit r = {v, v}; setrlimit(what, &r); }

int main(int argc, char** argv) {
    if (argc < 3) { fprintf(stderr, "usage: dexrun idle|now CMD...\n"); return 2; }
    if (argv[1][0] == 'i') {
        struct sched_param sp = {0};
        sched_setscheduler(0, SCHED_IDLE, &sp);
        syscall(SYS_ioprio_set, 1 /* IOPRIO_WHO_PROCESS */, 0, 3 << 13 /* IOPRIO_CLASS_IDLE */);
    }
    limit(RLIMIT_CPU, 1800); limit(RLIMIT_FSIZE, 2ull << 30); limit(RLIMIT_AS, 16ull << 30); limit(RLIMIT_CORE, 0);
    pid_t me = getpid(), p = fork();
    if (p < 0) { perror("dexrun: fork"); return 127; }
    if (p == 0) {
        setpgid(0, 0);
        prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
        int32_t n = open("/dev/null", O_RDONLY);
        if (getppid() != me || n < 0 || dup2(n, 0) != 0) _exit(127);
        if (n != 0) close(n);
        execv(argv[2], argv + 2);
        perror("dexrun: exec");
        _exit(127);
    }
    setpgid(p, p);
    for (;;) {
        int32_t st;
        struct pollfd f = {0, POLLIN, 0};
        if (waitpid(p, &st, WNOHANG) == p) return WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
        if (poll(&f, 1, 50) <= 0) continue;
        char b;
        ssize_t n = read(0, &b, 1);
        if (n == 1) kill(-p, b == 'p' ? SIGSTOP : SIGCONT);
        else { kill(-p, SIGKILL); waitpid(p, &st, 0); return 128 + SIGKILL; }
    }
}
