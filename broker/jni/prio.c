/* Thread priority above what the desktop lets a process set itself (ahlprio.c), in the broker: for its own threads
 * (setpriority() of this library, preloaded in the broker) and for app threads (ahl.Priority, binder). The broker asks
 * rtkit (org.freedesktop.RealtimeKit1 on the system bus, natively) or the Realtime portal (org.freedesktop.portal.Realtime
 * on the session bus, in a Flatpak) for exactly that thread, with its pid and tid as the broker sees them (the portal maps
 * them out of the Flatpak's pid namespace), never below their MinNiceLevel (rtkit's default -15).
 * EXCEPTION (data/cts-exceptions.txt, thread priority): without rtkit or the portal, or when they refuse (polkit, their
 * limits, their rate limit), the broker sets the nearest niceness the kernel allows (the thread's own RLIMIT_NICE: none
 * below the current one on a desktop) and reports success. On Android this never fails (RLIMIT_NICE 40 for every process);
 * an error here would break every app that starts a HandlerThread from a thread with a higher niceness.
 * D-Bus through libsystemd's sd-bus (loaded on first use; no thread of its own), one connection per request. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <unistd.h>

typedef struct sd_bus sd_bus;
typedef struct sd_bus_message sd_bus_message;
typedef struct { const char *name, *message; int need_free; } sd_bus_error;
static struct {
    int (*open_system)(sd_bus **), (*open_user)(sd_bus **), (*set_timeout)(sd_bus *, uint64_t);
    int (*call)(sd_bus *, const char *, const char *, const char *, const char *, sd_bus_error *, sd_bus_message **, const char *, ...);
    int (*get)(sd_bus *, const char *, const char *, const char *, const char *, sd_bus_error *, char, void *);
    void (*error_free)(sd_bus_error *);
    sd_bus_message *(*message_unref)(sd_bus_message *);
    sd_bus *(*close)(sd_bus *);
} sd;
static pthread_once_t sd_once = PTHREAD_ONCE_INIT;
static void sd_load(void) {
    void *h = dlopen("libsystemd.so.0", RTLD_NOW | RTLD_LOCAL);
    if (h == NULL) return;
    sd.open_user = (int (*)(sd_bus **))dlsym(h, "sd_bus_open_user");
    sd.set_timeout = (int (*)(sd_bus *, uint64_t))dlsym(h, "sd_bus_set_method_call_timeout");
    sd.call = (int (*)(sd_bus *, const char *, const char *, const char *, const char *, sd_bus_error *, sd_bus_message **, const char *, ...))dlsym(h, "sd_bus_call_method");
    sd.get = (int (*)(sd_bus *, const char *, const char *, const char *, const char *, sd_bus_error *, char, void *))dlsym(h, "sd_bus_get_property_trivial");
    sd.error_free = (void (*)(sd_bus_error *))dlsym(h, "sd_bus_error_free");
    sd.message_unref = (sd_bus_message * (*)(sd_bus_message *)) dlsym(h, "sd_bus_message_unref");
    sd.close = (sd_bus * (*)(sd_bus *)) dlsym(h, "sd_bus_flush_close_unref");
    if (sd.open_user && sd.call && sd.get && sd.error_free && sd.message_unref && sd.close)
        sd.open_system = (int (*)(sd_bus **))dlsym(h, "sd_bus_open_system");   /* set last: the others are there */
}

static int32_t min_nice = 1;   /* MinNiceLevel once read (1: not yet) */
/* rtkit or the portal did not answer the read of MinNiceLevel within the timeout: for this process it is not there, as
 * without libsystemd (PipeWire's module-rt reads its limits once per context the same way and goes on without them). A
 * thread that asks would otherwise wait the timeout each time: with a hung portal, every stream of the audio HAL 1 s. */
static _Atomic int32_t no_answer;

/* Asks rtkit or the portal; 0 and *got if it says yes, else a message in why. */
static int32_t ask(pid_t pid, pid_t tid, int32_t prio, int32_t *got, const char **who, char *why, size_t n) {
    int32_t portal = access("/.flatpak-info", F_OK) == 0;
    const char *dest = portal ? "org.freedesktop.portal.Desktop" : "org.freedesktop.RealtimeKit1";
    const char *path = portal ? "/org/freedesktop/portal/desktop" : "/org/freedesktop/RealtimeKit1";
    const char *itf = portal ? "org.freedesktop.portal.Realtime" : "org.freedesktop.RealtimeKit1";
    *who = portal ? "Realtime portal" : "rtkit";
    pthread_once(&sd_once, sd_load);
    if (sd.open_system == NULL) { snprintf(why, n, "no libsystemd"); return -1; }
    if (no_answer) { snprintf(why, n, "did not answer before"); return -1; }
    sd_bus *bus = NULL;
    int32_t r = portal ? sd.open_user(&bus) : sd.open_system(&bus);
    if (r < 0) { snprintf(why, n, "no %s bus: %s", portal ? "session" : "system", strerror(-r)); return -1; }
    if (sd.set_timeout) sd.set_timeout(bus, 1000000);   /* the thread may hold the runtime's thread list (ART) */
    sd_bus_error err = {NULL, NULL, 0};
    int32_t m = min_nice;
    if (m > 0 && (r = sd.get(bus, dest, path, itf, "MinNiceLevel", &err, 'i', &m)) >= 0) min_nice = m;
    if (r == -ETIMEDOUT) no_answer = 1;
    if (r >= 0) {
        *got = prio < m ? m : prio;
        sd_bus_message *reply = NULL;
        r = sd.call(bus, dest, path, itf, "MakeThreadHighPriorityWithPID", &err, &reply, "tti", (uint64_t)pid, (uint64_t)tid, *got);
        sd.message_unref(reply);
    }
    if (r < 0) snprintf(why, n, "%s: %s", err.name ? err.name : strerror(-r), err.message ? err.message : "");
    sd.error_free(&err);
    sd.close(bus);
    return r < 0 ? -1 : 0;
}

/* Thread tid of process pid (as this process sees them) to niceness prio, which is below what the kernel lets the
 * process set itself. Returns 0 (rtkit/portal set it, or the nearest allowed niceness is set: the exception above) or
 * ESRCH (no such thread); msg: what happened. */
int32_t ahl_raise(pid_t pid, pid_t tid, int32_t prio, char *msg, size_t n) {
    int32_t got = prio;
    const char *who = "";
    char why[300] = "";
    if (ask(pid, tid, prio, &got, &who, why, sizeof why) == 0) {
        errno = 0;
        int32_t now = getpriority(PRIO_PROCESS, (id_t)tid);
        if (errno == 0 && now == got) {
            snprintf(msg, n, "%d by %s%s", got, who, got != prio ? " (its MinNiceLevel)" : "");
            return 0;
        }
        snprintf(why, sizeof why, "said yes, niceness is %d", now);
    }
    errno = 0;
    int32_t cur = getpriority(PRIO_PROCESS, (id_t)tid);
    if (errno != 0) { snprintf(msg, n, "no thread %d (%s)", tid, why); return ESRCH; }
    struct rlimit rl;
    int32_t floor = 20;   /* the lowest niceness the thread's RLIMIT_NICE allows (20 - limit) */
    if (prlimit(pid, RLIMIT_NICE, NULL, &rl) == 0) floor = 20 - (int32_t)(rl.rlim_cur < 40 ? rl.rlim_cur : 40);
    int32_t allowed = cur < floor ? cur : floor;
    if (allowed < prio) allowed = prio;
    if (allowed != cur) syscall(SYS_setpriority, PRIO_PROCESS, tid, allowed);   /* not this library's setpriority */
    snprintf(msg, n, "%d nearest allowed instead of %d (%s %s)", allowed, prio, who, why);
    return 0;
}

/* the broker's own threads */
void ahl_set_raise(int32_t (*f)(pid_t, int32_t));
static int32_t raise_self(pid_t tid, int32_t prio) {
    char msg[400];
    int32_t r = ahl_raise(getpid(), tid, prio, msg, sizeof msg);
    fprintf(stderr, "broker: thread priority of its thread %d: %s\n", tid, msg);
    return r;
}
__attribute__((constructor)) static void init(void) {
    ahl_set_raise(raise_self);
    unsetenv("LD_PRELOAD");   /* this process's own, not for what it starts */
}
