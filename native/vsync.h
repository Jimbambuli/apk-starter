// Vsync of the process (vsync.c), for wlwin.c.
#pragma once
#include <stdint.h>
#include <wayland-client.h>
struct wp_presentation;

void vsync_open(struct wl_display *dpy, struct wp_presentation *pres, int32_t wake_fd); // pres: null without feedback; wake_fd: eventfd the main thread dispatches on
void vsync_mode(int32_t mhz);                // refresh rate of the output's mode
int32_t vsync_refresh_mhz(void);             // ... as the compositor presents
void vsync_forget(struct wl_surface *s);     // before it is destroyed or loses its role
int64_t vsync_now(void);
void vsync_kick(void);                       // something happens to a window: no rest for a while
void vsync_stats(int32_t out[3]);
void vsync_divisor(int32_t n);              // the process's uid has a frame rate override: every nth vsync (1: all)            // ticks, presented frames, heartbeats
void wegc_vsync_drawn(struct wl_surface *s);  // a frame of it was committed
