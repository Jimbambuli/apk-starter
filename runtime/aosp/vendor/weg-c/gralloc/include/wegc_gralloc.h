// The native_handle of a buffer of vendor/weg-c/gralloc: what EGL, Vulkan, VA-API and the window layer need of it. Plain C.
// fds: the pixels (a dmabuf of the GPU, or a memfd), the metadata (memfd; Gralloc.cpp)
#pragma once
#include <cutils/native_handle.h>
#include <stdint.h>

#define WEGC_BUFFER_MAGIC 0x57434231   // "WCB1"
#define WEGC_BUFFER_FDS 2
#define WEGC_BUFFER_PLANES 3

typedef struct wegc_buffer {   // the handle's ints
    uint32_t magic;
    uint32_t dmabuf;                // else a memfd
    uint32_t width, height, layers;
    uint32_t format;                // AHARDWAREBUFFER_FORMAT_*/HAL_PIXEL_FORMAT_*
    uint32_t fourcc;                // DRM_FORMAT_*, 0: none; all planes are in the first fd
    uint32_t planes;
    uint32_t offset[WEGC_BUFFER_PLANES], pitch[WEGC_BUFFER_PLANES];   // bytes
    uint32_t stride;                // of the first plane, pixels
    uint32_t pad;
    uint64_t usage, size, id;
    uint64_t modifier;              // DRM_FORMAT_MOD_*, 0: linear; another: the GPU's own layout, not for the CPU
} wegc_buffer;

#define WEGC_BUFFER_INTS ((int)(sizeof(wegc_buffer) / sizeof(int)))

// NULL: not one of these
static inline const wegc_buffer* wegc_buffer_of(const native_handle_t* h) {
    if (!h || h->version != (int)sizeof(native_handle_t) || h->numFds != WEGC_BUFFER_FDS || h->numInts != WEGC_BUFFER_INTS) return 0;
    const wegc_buffer* b = (const wegc_buffer*)(const void*)&h->data[WEGC_BUFFER_FDS];
    return b->magic == WEGC_BUFFER_MAGIC ? b : 0;
}
static inline int wegc_buffer_fd(const native_handle_t* h) { return h->data[0]; }
