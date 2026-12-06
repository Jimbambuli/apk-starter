// no linker namespaces on the host
#pragma once
#include <dlfcn.h>
#include <stdint.h>
typedef struct android_namespace_t android_namespace_t;
typedef struct { uint64_t flags; android_namespace_t* library_namespace; } android_dlextinfo;
#define ANDROID_DLEXT_USE_NAMESPACE 0x200
static inline void* android_dlopen_ext(const char* name, int flags, const android_dlextinfo*) { return dlopen(name, flags); }
