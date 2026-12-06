// What the composer (vendor/ahl/composer, in the host libandroid_runtime) has of the window layer's Wayland connection
// (native/wlcomp.c, libwlwin): surfaces, their buffers, and an event queue of its own. Plain C.
#pragma once
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

struct wl_surface;
struct ahl_surface;   // a wl_surface with what is set on it
struct ahl_wl_buffer;

typedef struct ahl_planes {
    int32_t fd;
    uint32_t width, height, fourcc, planes;
    uint64_t modifier, size;
    uint32_t offset[4], pitch[4];
} ahl_planes;

enum { AHL_YUV_601 = 1, AHL_YUV_709, AHL_YUV_2020 };

typedef struct ahl_place {       // how a buffer is shown
    float sx, sy, sw, sh;         // part of the buffer (after its transform), sw 0: all of it
    int32_t w, h;                 // logical size
    int32_t transform;            // wl_output.transform
    float alpha;
    uint8_t opaque;
} ahl_place;

typedef struct ahl_wl {
    // any thread: until events came, one of the descriptors is readable or it is `until` (CLOCK_MONOTONIC, -1: no end)
    void (*wait)(const int32_t* fds, int32_t n, int64_t until);
    // the rest: one thread at a time
    void (*dispatch)(void);       // the events that came, then flush
    void (*flush)(void);
    uint8_t (*takes)(uint32_t fourcc, uint64_t modifier);
    // NULL: the compositor does not take it
    struct ahl_wl_buffer* (*dmabuf)(const ahl_planes*, void (*released)(void*), void* data);
    struct ahl_wl_buffer* (*shm)(const ahl_planes*, void (*released)(void*), void* data);   // DRM_FORMAT_* here, too
    struct ahl_wl_buffer* (*color)(uint32_t premultiplied_argb);
    void (*buffer_free)(struct ahl_wl_buffer*);
    struct ahl_surface* (*window)(int32_t id);                     // of a window of the window layer
    struct ahl_surface* (*child)(struct ahl_surface* parent);     // a subsurface that takes no input
    void (*surface_free)(struct ahl_surface*);
    struct wl_surface* (*native)(struct ahl_surface*);
    void (*position)(struct ahl_surface*, int32_t x, int32_t y);   // both with the parent's commit
    void (*stack)(struct ahl_surface*, struct ahl_surface* sibling, uint8_t above);
    void (*attach)(struct ahl_surface*, struct ahl_wl_buffer*);   // NULL: nothing is shown
    void (*damage)(struct ahl_surface*, int32_t x, int32_t y, int32_t w, int32_t h);   // buffer pixels; w 0: all
    void (*place)(struct ahl_surface*, const ahl_place*);
    void (*frame)(struct ahl_surface*, void (*done)(void*), void* data);   // once, with the next commit
    void (*commit)(struct ahl_surface*, uint8_t drawn);
    // how the buffers of the next commit are YUV: AHL_YUV_*, 0: they are RGB; 0: the compositor cannot be told
    uint8_t (*yuv)(struct ahl_surface*, uint8_t matrix, uint8_t full_range);
} ahl_wl;

// of libwlwin
const ahl_wl* ahl_wl_open(void);   // NULL: no connection
int32_t ahl_render_node(void);      // of the compositor's GPU: a new descriptor, -1: none known
int32_t ahl_dmabuf_modifiers(uint32_t fourcc, uint64_t* out, int32_t max);
void ahl_output(int32_t out[5]);    // width, height, mHz, scale, transform

#ifdef __cplusplus
}
#endif
