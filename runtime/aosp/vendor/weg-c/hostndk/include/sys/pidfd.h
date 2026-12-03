#pragma once
// Weg C: not in the host's glibc headers (bionic has it)
#include <sys/syscall.h>
#include <unistd.h>
#ifndef __NR_pidfd_open
#define __NR_pidfd_open 434
#endif
static inline int pidfd_open(pid_t pid, unsigned int flags) {
    return static_cast<int>(syscall(__NR_pidfd_open, pid, flags));
}
// ... nor these, which android_util_Process.cpp takes from bionic's sched.h, signal.h and utils/Threads.h
#include <sched.h>
#ifndef __CPU_BITTYPE
#define __CPU_BITTYPE __cpu_mask
#endif
#ifndef tgkill
static inline int tgkill(pid_t tgid, pid_t tid, int sig) {
    return static_cast<int>(syscall(SYS_tgkill, tgid, tid, sig));
}
#endif
extern int androidSetThreadPriority(pid_t tid, int prio);
