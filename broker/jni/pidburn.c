/* pidburn PID CMD... : runs CMD as process PID of a fresh pid namespace, without privileges. Replaces broker/jni/pidexec.c
 * in a Flatpak sub-sandbox: there clone3(set_tid) needs CAP_SYS_ADMIN, which nobody has. pids of a new namespace are
 * handed out in order, so short-lived children use up the pids below PID; the last fork is the app. The parent stays
 * (as bwrap's init would) and returns the app's exit status. */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/wait.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc < 3) { fprintf(stderr, "usage: pidburn PID CMD...\n"); return 2; }
    pid_t want = (pid_t)strtol(argv[1], NULL, 10);
    uint32_t burnt = 0;
    for (;;) {
        pid_t p = fork();
        if (p < 0) { perror("pidburn: fork"); return 1; }
        if (p == 0) {
            if (getpid() == want) { execvp(argv[2], argv + 2); perror("pidburn: exec"); _exit(127); }
            _exit(0);
        }
        if (p == want) {
            int32_t st = 0;
            fprintf(stderr, "pidburn: pid %d after %u short children\n", (int)p, burnt);
            waitpid(p, &st, 0);
            return WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
        }
        waitpid(p, NULL, 0);
        burnt++;
        if (p > want) { fprintf(stderr, "pidburn: pid %d already taken\n", (int)want); return 1; }
    }
}
