// The composer's Wayland side (wlcomp.c) in the window layer (wlwin.c).
#pragma once
#include <stdint.h>
#include <wayland-client.h>
struct wp_viewport;
struct wp_viewporter;
uint8_t wlcomp_global(struct wl_registry *r, uint32_t name, const char *ifc, uint32_t v);   // 1: taken
uint8_t wlcomp_reads(void);   // a thread is in wait()
void wlcomp_shm_format(uint32_t f);
void wlcomp_open(struct wl_display *d, struct wl_compositor *c, struct wl_subcompositor *sc, struct wl_shm *s, struct wp_viewporter *v, int32_t wake);
// of wlwin.c
struct wl_surface *wlcomp_window(int32_t id, struct wp_viewport **vp);
void wlcomp_shown(struct wl_surface *s, int32_t lw, int32_t lh);   // a window's logical size, with its next commit
typedef struct wegc_insets { int32_t left, top, right, bottom, scale120; } wegc_insets;   // pixels
const wegc_insets *wlcomp_crop(struct wl_surface *s);   // what is not shown of a window's buffer, NULL: nothing
