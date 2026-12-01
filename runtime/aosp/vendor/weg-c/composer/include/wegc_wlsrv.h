// A Wayland compositor for Mesa's EGL inside the process (native/wlsrv.c, libwegc_wlsrv): what EGL commits on one of its surfaces
// is not shown, it is taken by libwegc_gl, which puts it into the BufferQueue of the window. Plain C.
#pragma once
#include <stdint.h>

#include "wegc_wl.h"

#ifdef __cplusplus
extern "C" {
#endif

struct wl_display;
struct wl_surface;

typedef struct wegc_srv_format { uint32_t fourcc; uint64_t modifier; } wegc_srv_format;
typedef struct wegc_srv_surface wegc_srv_surface;
typedef struct wegc_srv_buffer {   // a committed buffer; planes.fd -1: memory (data, planes.pitch[0])
    wegc_planes planes;
    void* data;
    void* user;                    // of the one who takes it
    void (*destroy)(void* user);
} wegc_srv_buffer;

// the client's side of the connection, once for a process; device: st_rdev of the render node, 0: none (frames are memory)
struct wl_display* wegc_srv_open(uint64_t device, const wegc_srv_format* formats, int32_t n);
wegc_srv_surface* wegc_srv_surface_new(struct wl_surface** s, void (*wake)(void*), void* data);   // wake: wegc_srv_poke, on the server's thread
void wegc_srv_surface_free(wegc_srv_surface*);
wegc_srv_buffer* wegc_srv_take(wegc_srv_surface*, int32_t ms);   // the last committed buffer: to be given back once
void wegc_srv_give_back(wegc_srv_buffer*);                       // any thread: EGL may draw on it again
void wegc_srv_poke(wegc_srv_surface*);                           // any thread

#ifdef __cplusplus
}
#endif
