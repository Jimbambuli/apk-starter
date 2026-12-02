// android_dlopen_ext on the host: only what libRSCpuRef uses (rsCpuExecutable.cpp loadAsCopy: a second, independent
// instance of a script's library from a descriptor); host/dlext.cpp
#pragma once
#include <stdint.h>
#include <stddef.h>

#define ANDROID_DLEXT_USE_LIBRARY_FD 0x10
#define ANDROID_DLEXT_FORCE_LOAD 0x40

typedef struct {
    uint64_t flags;
    void* reserved_addr;
    size_t reserved_size;
    int relro_fd;
    int library_fd;
    int64_t library_fd_offset;
    void* library_namespace;
} android_dlextinfo;

#ifdef __cplusplus
extern "C"
#endif
void* android_dlopen_ext(const char* filename, int flags, const android_dlextinfo* extinfo);
