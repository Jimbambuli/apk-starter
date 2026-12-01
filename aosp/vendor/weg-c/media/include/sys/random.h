#pragma once
#include <sys/syscall.h>
#include <sys/types.h>
#include <unistd.h>
static inline ssize_t getrandom(void* to, size_t size, unsigned flags) { return syscall(SYS_getrandom, to, size, flags); }
