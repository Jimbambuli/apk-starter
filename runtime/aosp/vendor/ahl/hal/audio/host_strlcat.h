// strlcat for the host build of alsa_utils: bionic has it, glibc before 2.38 (AOSP's host sysroot is 2.17) does not.
#pragma once
#include <string.h>

static inline size_t strlcat(char* dst, const char* src, size_t size) {
    size_t d = strnlen(dst, size), s = strlen(src);
    if (d == size) return size + s;
    size_t n = s < size - d - 1 ? s : size - d - 1;
    memcpy(dst + d, src, n);
    dst[d + n] = '\0';
    return d + s;
}
