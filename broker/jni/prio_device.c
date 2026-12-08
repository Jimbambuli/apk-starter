/* Thread priorities in the device world without rights (libahl_d_prio, components/device.sh; AHL draft 7.1 §5): preloaded
 * (LD_PRELOAD) in the bionic processes AHL starts there: the device-ART broker and the native services (box.sh hal). On Android every process may lower its
 * niceness to -20 (init gives RLIMIT_NICE 40) and system processes may ask for SCHED_FIFO; on a desktop RLIMIT_NICE is 0 and a
 * sandbox has no CAP_SYS_NICE, so the kernel refuses (EACCES, EPERM) and AOSP throws SecurityException (android_util_Process.cpp:
 * Process.setThreadPriority, HandlerThread.run, Process.setThreadScheduler).
 * NAMED DEVIATION (AHL draft 7.1 §5, data/cts-exceptions.txt "thread priority"): such a refused request succeeds without effect,
 * the thread keeps its niceness and policy. Raising a priority for real (rtkit, the Realtime portal) is jni/prio.c's job in
 * today's glibc broker; in the device world it comes with the audio thread (RTKit), not here. Each refused value is written once
 * to stderr. ahl_raise answers ahl.Priority (an app thread's request through the broker, aosp/vendor/ahl/rpc/RpcLoader.cpp)
 * the same way. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/resource.h>
#include <sys/types.h>
#include <unistd.h>

static uint64_t refused_nice[2];   /* one bit per refused niceness -20..19 (index niceness + 20) */
static uint32_t refused_policy;    /* one bit per refused scheduling policy 0..31 */

static int32_t first(uint64_t *bits, uint32_t bit) {
    const uint64_t m = 1ULL << (bit % 64);
    return (__atomic_fetch_or(&bits[bit / 64], m, __ATOMIC_RELAXED) & m) == 0;
}

int setpriority(int which, id_t who, int prio) {
    static int (*real)(int, id_t, int);
    if (real == NULL) real = (int (*)(int, id_t, int))dlsym(RTLD_NEXT, "setpriority");
    const int32_t r = real(which, who, prio);
    if (r == 0 || (errno != EACCES && errno != EPERM) || which != PRIO_PROCESS || prio < -20 || prio > 19) return r;
    if (first(refused_nice, (uint32_t)(prio + 20)))
        dprintf(2, "ahl: niceness %d refused by the kernel (RLIMIT_NICE), the thread keeps its own (AHL draft 7.1 §5)\n", prio);
    errno = 0;
    return 0;
}

int sched_setscheduler(pid_t pid, int policy, const struct sched_param *param) {
    static int (*real)(pid_t, int, const struct sched_param *);
    if (real == NULL) real = (int (*)(pid_t, int, const struct sched_param *))dlsym(RTLD_NEXT, "sched_setscheduler");
    const int32_t r = real(pid, policy, param);
    const uint32_t p = (uint32_t)policy & ~(uint32_t)SCHED_RESET_ON_FORK;
    if (r != -1 || errno != EPERM || p > 31) return r;
    const uint32_t bits = __atomic_fetch_or(&refused_policy, 1U << p, __ATOMIC_RELAXED);
    if ((bits & (1U << p)) == 0)
        dprintf(2, "ahl: scheduling policy %u refused by the kernel (no CAP_SYS_NICE), the thread keeps its own (AHL draft 7.1 §5)\n", p);
    errno = 0;
    return 0;
}

/* ahl.Priority: thread tid of process pid (both as this process sees them) asks for niceness prio. 0 and msg: kept, without
 * effect (the deviation above); ESRCH: no such thread. */
int32_t ahl_raise(pid_t pid, pid_t tid, int32_t prio, char *msg, size_t n) {
    (void)pid;
    errno = 0;
    const int32_t cur = getpriority(PRIO_PROCESS, (id_t)tid);
    if (errno != 0) { snprintf(msg, n, "no thread %d", tid); return ESRCH; }
    snprintf(msg, n, "%d kept instead of %d (no priority rights in the device world, AHL draft 7.1 §5)", cur, prio);
    return 0;
}

__attribute__((constructor)) static void init(void) {
    /* the broker's own (AHL_PRELOAD_ONCE, device-world.sh), not for the glibc helpers it starts; a native service keeps it
     * for the bionic programs it starts (artd: art_exec, which lowers dex2oat's priority) */
    if (getenv("AHL_PRELOAD_ONCE") != NULL) { unsetenv("LD_PRELOAD"); unsetenv("AHL_PRELOAD_ONCE"); }
}
