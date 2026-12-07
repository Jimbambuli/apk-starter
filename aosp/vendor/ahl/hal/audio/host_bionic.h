// What the reference HAL's sources take from bionic's headers and glibc's (AOSP's host sysroot) do not have.
#pragma once
#include <sched.h>
#include <sys/stat.h>   // before __unused: glibc's struct stat has members of that name

#define SCHED_NORMAL SCHED_OTHER
#define __unused __attribute__((__unused__))
