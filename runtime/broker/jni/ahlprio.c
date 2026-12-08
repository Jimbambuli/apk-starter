/* setpriority() of a glibc process of the Android world (libahlprio.so, with prio.c: the glibc HALs, box.sh hal): one path for
 * thread priorities (Process.setThreadPriority, Thread.setPriority's niceness, HandlerThread, native code). Lowering a
 * priority (a higher niceness) is the kernel's as before. A niceness below the thread's current one needs RLIMIT_NICE
 * (Android's init gives every process 40, a desktop 0) or CAP_SYS_NICE: where the kernel refuses it (EACCES), the
 * process asks for it through the function set with ahl_set_raise:
 *   - an app process: the broker over binder (libahl_d_rt sets it once the process is connected; before that, as in an
 *     app's zygote, the kernel's answer stands), which asks rtkit or the Realtime portal for exactly this thread (prio.c);
 *   - the broker: prio.c directly.
 * That function returns 0 (set) or an errno; the call then fails with the kernel's EACCES. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <stdint.h>
#include <sys/resource.h>
#include <sys/types.h>
#include <unistd.h>

typedef int32_t (*ahl_raise_fn)(pid_t tid, int32_t prio);
static ahl_raise_fn _Atomic raise_fn;
/* The process that set it: a child forked later inherits the hook and the binder connection's socket, and a request
 * from it would interleave with the parent's traffic on that socket (the session breaks). A child: the kernel's answer. */
static pid_t _Atomic raise_pid;
void ahl_set_raise(ahl_raise_fn f) { raise_pid = getpid(); raise_fn = f; }

static __thread int32_t raising;   /* the request itself does not ask again */

int setpriority(__priority_which_t which, id_t who, int prio) {
    int (*real)(__priority_which_t, id_t, int) = (int (*)(__priority_which_t, id_t, int))dlsym(RTLD_NEXT, "setpriority");
    int32_t r = real(which, who, prio);
    ahl_raise_fn f = raise_fn;
    if (r == 0 || errno != EACCES || which != PRIO_PROCESS || f == NULL || raising || getpid() != raise_pid) return r;
    raising = 1;
    int32_t e = f(who == 0 ? gettid() : (pid_t)who, (int32_t)prio);
    raising = 0;
    if (e == 0) return 0;
    errno = EACCES;
    return -1;
}
