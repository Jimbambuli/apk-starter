/* Alarm timers in the device world without rights (part of libahl_d_prio, components/device.sh; AHL draft 7.3 §4 energy).
 * AlarmManagerService's native part (libalarm_jni) makes one timerfd per alarm type; the wake-up types use CLOCK_REALTIME_ALARM
 * and CLOCK_BOOTTIME_ALARM, which need CAP_WAKE_ALARM. A desktop sandbox has it not: the kernel refuses them (EPERM) and
 * AlarmManagerService runs without its timers, on the handler fallback that "shouldn't happen" (AlarmManagerService.java
 * ALARM_EVENT): it throws on every alarm with a listener (getAlarmOperationBundle: JobScheduler's delays and deadlines), and
 * its text dump dereferences the missing native data (getNextAlarm).
 * NAMED DEVIATION: a refused wake-up clock is the same clock without the wake-up (CLOCK_REALTIME, CLOCK_BOOTTIME). An alarm
 * then fires while the computer is awake, at once after a suspend if it fell due meanwhile (CLOCK_BOOTTIME counts the
 * suspend); Android never wakes the computer (AHL draft 7.3 §4). Written once to stderr. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <sys/timerfd.h>
#include <time.h>

int timerfd_create(int clockid, int flags) {
    static int (*real)(int, int);
    static uint32_t told;
    if (real == NULL) real = (int (*)(int, int))dlsym(RTLD_NEXT, "timerfd_create");
    const int32_t r = real(clockid, flags);
    if (r >= 0 || errno != EPERM || (clockid != CLOCK_REALTIME_ALARM && clockid != CLOCK_BOOTTIME_ALARM)) return r;
    if (__atomic_fetch_or(&told, 1U << clockid, __ATOMIC_RELAXED) == 0)
        dprintf(2, "ahl: wake-up alarm clocks refused by the kernel (CAP_WAKE_ALARM), alarms fire while the computer is awake (AHL draft 7.3 §4)\n");
    return real(clockid == CLOCK_REALTIME_ALARM ? CLOCK_REALTIME : CLOCK_BOOTTIME, flags);
}
