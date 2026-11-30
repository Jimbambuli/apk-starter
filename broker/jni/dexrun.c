// dexrun idle|now CMD... [--then CMD...] [--try CMD...]: (box.sh bootimage, dexopt) runs CMD, dex2oat, inside its sandbox for the
// broker (probe.Dexopt); --then: the next one, if that ended well; --try: likewise, how it ends does not matter. All of them are its
// children, which end with it: one that is stopped too, which a grandchild would not (SIGSTOP, then nobody left to end it).
// Standard input is the broker's pipe: 'p' stops CMD, 'c' lets it go on, the end of the pipe (the broker is gone, or does
// not want it any more) kills it. idle: only with processor and disk time nobody else wants. Bounded: processor time,
// file size, address space, no core dump. Exit code: CMD's, 128 + N after signal N.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

static void limit(int32_t what, uint64_t v) { struct rlimit r = {v, v}; setrlimit(what, &r); }

// one command: its exit code
static int32_t run(char** cmd) {
    int32_t started[2];
    if (pipe2(started, O_CLOEXEC) != 0) { perror("dexrun: pipe"); return 127; }
    pid_t me = getpid(), p = fork();
    if (p < 0) { perror("dexrun: fork"); return 127; }
    if (p == 0) {
        setpgid(0, 0);
        prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
        int32_t n = open("/dev/null", O_RDONLY);
        if (getppid() != me || n < 0 || dup2(n, 0) != 0) _exit(127);
        if (n != 0) close(n);
        execv(cmd[0], cmd);
        perror("dexrun: exec");
        _exit(127);
    }
    setpgid(p, p);
    // it is stopped only once it runs CMD: before that it might not end with this process yet
    char b;
    close(started[1]);
    while (read(started[0], &b, 1) < 0 && errno == EINTR) { }
    close(started[0]);
    for (;;) {
        int32_t st;
        struct pollfd f = {0, POLLIN, 0};
        if (waitpid(p, &st, WNOHANG) == p) return WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
        if (poll(&f, 1, 50) <= 0) continue;
        ssize_t n = read(0, &b, 1);
        if (n == 1) kill(-p, b == 'p' ? SIGSTOP : SIGCONT);
        else { kill(-p, SIGKILL); waitpid(p, &st, 0); exit(128 + SIGKILL); }
    }
}

int main(int argc, char** argv) {
    if (argc < 3) { fprintf(stderr, "usage: dexrun idle|now CMD... [--then CMD...] [--try CMD...]\n"); return 2; }
    if (argv[1][0] == 'i') {
        struct sched_param sp = {0};
        sched_setscheduler(0, SCHED_IDLE, &sp);
        syscall(SYS_ioprio_set, 1 /* IOPRIO_WHO_PROCESS */, 0, 3 << 13 /* IOPRIO_CLASS_IDLE */);
    }
    limit(RLIMIT_CPU, 1800); limit(RLIMIT_FSIZE, 2ull << 30); limit(RLIMIT_AS, 16ull << 30); limit(RLIMIT_CORE, 0);
    for (int32_t i = 2, tried = 0; i < argc;) {
        char** cmd = argv + i;
        while (i < argc && strcmp(argv[i], "--then") != 0 && strcmp(argv[i], "--try") != 0) i++;
        int32_t next_tried = i < argc && strcmp(argv[i], "--try") == 0;
        if (i < argc) argv[i++] = NULL;
        int32_t r = run(cmd);
        if (r != 0 && !tried) return r;
        tried = next_tried;
    }
    return 0;
}
