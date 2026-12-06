// What RenderScript's sources use of bionic and the host's glibc 2.17 headers lack (included before every source)
#pragma once
#include <fcntl.h>
#include <malloc.h>
#include <stdint.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <unistd.h>

static inline pid_t gettid(void) { return (pid_t)syscall(SYS_gettid); }
static inline size_t strlcpy(char* dst, const char* src, size_t size) {
    size_t n = strlen(src);
    if (size) {
        size_t c = n < size - 1 ? n : size - 1;
        memcpy(dst, src, c);
        dst[c] = '\0';
    }
    return n;
}
static inline size_t strlcat(char* dst, const char* src, size_t size) {
    size_t d = strnlen(dst, size);
    return d == size ? size + strlen(src) : d + strlcpy(dst + d, src, size - d);
}
static inline uint32_t arc4random(void) {
    uint32_t r = 0;
#ifdef SYS_getrandom
    if (syscall(SYS_getrandom, &r, sizeof r, 0) == (long)sizeof r) return r;
#endif
    int fd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) { if (read(fd, &r, sizeof r) != (ssize_t)sizeof r) r = 0; close(fd); }
    return r;
}
