// The native_handle of a buffer of vendor/weg-c/gralloc: what EGL, Vulkan, VA-API and the window layer need of it. Plain C.
// fds: the pixels (a dmabuf of the GPU, or a memfd), the metadata (memfd; Gralloc.cpp)
#pragma once
#include <cutils/native_handle.h>
#include <stdint.h>
#include <unistd.h>

#define WEGC_BUFFER_MAGIC 0x57434231   // "WCB1"
#define WEGC_FORMAT_NV12 0x4357 // 4:2:0, 8 bit, CbCr: what video decoders write (Android has no name for it)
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
// the metadata begin with the dataspace (Gralloc.cpp); 0: not known
static inline int32_t wegc_buffer_dataspace(const native_handle_t* h) {
    int32_t d = 0;
    return wegc_buffer_of(h) && pread(h->data[1], &d, sizeof d, 0) == (ssize_t)sizeof d ? d : 0;
}
// YUV of a buffer: its matrix (WEGC_YUV_* of wegc_wl.h: 1 BT.601, 2 BT.709, 3 BT.2020; by its size if the dataspace does not say), 0: RGB
static inline uint8_t wegc_buffer_yuv(const wegc_buffer* b, int32_t dataspace, uint8_t* full_range) {
    const uint32_t f = b->fourcc;
    if (f != 0x3231564e && f != 0x3132564e && f != 0x32315659 && f != 0x30313050) return 0;   // NV12 NV21 YV12 P010
    *full_range = (dataspace & (7 << 27)) == 1 << 27;   // HAL_DATASPACE_RANGE_FULL
    switch (dataspace & (63 << 16)) {                   // HAL_DATASPACE_STANDARD_*
        case 1 << 16: return 2;
        case 2 << 16: case 3 << 16: case 4 << 16: case 5 << 16: return 1;
        case 6 << 16: case 7 << 16: return 3;
        default: return f == 0x30313050 ? 3 : b->width <= 720 && b->height <= 576 ? 1 : b->width <= 576 && b->height <= 720 ? 1 : 2;
    }
}
static inline int wegc_buffer_fd(const native_handle_t* h) { return h->data[0]; }
