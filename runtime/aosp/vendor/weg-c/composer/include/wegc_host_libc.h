// What libgui's sources use of bionic and the host's glibc 2.17 headers lack
#pragma once
#include <errno.h>
#include <semaphore.h>
#include <signal.h>
#include <sys/epoll.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

inline int epoll_pwait2(int fd, struct epoll_event* events, int max, const struct timespec* timeout, const sigset_t* mask) {
    int ms = -1;   // rounded up: the callers look at the clock again
    if (timeout) ms = static_cast<int>(timeout->tv_sec * 1000 + (timeout->tv_nsec + 999999) / 1000000);
    return epoll_pwait(fd, events, max, ms, mask);
}
inline int sem_clockwait(sem_t* sem, clockid_t clock, const struct timespec* until) {
    timespec now, real;
    clock_gettime(clock, &now);
    clock_gettime(CLOCK_REALTIME, &real);
    int64_t t = static_cast<int64_t>(real.tv_sec + until->tv_sec - now.tv_sec) * 1000000000 + real.tv_nsec + until->tv_nsec - now.tv_nsec;
    real.tv_sec = t / 1000000000;
    real.tv_nsec = t % 1000000000;
    return sem_timedwait(sem, &real);
}
inline pid_t gettid() { return static_cast<pid_t>(syscall(SYS_gettid)); }
inline int androidSetThreadPriority(pid_t, int) { return 0; }
