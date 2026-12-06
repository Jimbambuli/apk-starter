// A Wayland compositor for Mesa's EGL inside the process (native/wlsrv.c, libahl_wlsrv): what EGL commits on one of its surfaces
// is not shown, it is taken by libahl_gl, which puts it into the BufferQueue of the window. Plain C.
#pragma once
#include <stdint.h>

#include "ahl_wl.h"

#ifdef __cplusplus
extern "C" {
#endif

struct wl_display;
struct wl_surface;

typedef struct ahl_srv_format { uint32_t fourcc; uint64_t modifier; } ahl_srv_format;
typedef struct ahl_srv_surface ahl_srv_surface;
typedef struct ahl_srv_buffer {   // a committed buffer; planes.fd -1: memory (data, planes.pitch[0])
    ahl_planes planes;
    void* data;
    void* user;                    // of the one who takes it
    void (*destroy)(void* user);
} ahl_srv_buffer;

// the client's side of the connection, once for a process; device: st_rdev of the render node, 0: none (frames are memory)
struct wl_display* ahl_srv_open(uint64_t device, const ahl_srv_format* formats, int32_t n);
ahl_srv_surface* ahl_srv_surface_new(struct wl_surface** s, void (*wake)(void*), void* data);   // wake: ahl_srv_poke, on the server's thread
void ahl_srv_surface_free(ahl_srv_surface*);
ahl_srv_buffer* ahl_srv_take(ahl_srv_surface*, int32_t ms);   // the last committed buffer: to be given back once
void ahl_srv_give_back(ahl_srv_buffer*);                       // any thread: EGL may draw on it again
void ahl_srv_poke(ahl_srv_surface*);                           // any thread

#ifdef __cplusplus
}
#endif
