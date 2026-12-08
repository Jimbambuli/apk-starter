// Test launcher for the activation of windows (xdg-activation-v1, AHL draft §9): a second Wayland client in the role of
// the desktop's launcher (a menu, a dock). A 64x64 toplevel (app_id testlaunch); once it has the keyboard it asks the
// compositor for an activation token for APP_ID, as a launcher does for the program it starts: with the serial of its
// keyboard focus, the seat and its surface (what KWin and Mutter check). Prints "token TOKEN" on stdout, then stays (its
// window stays the active one until another is activated) until it is ended.
// usage: testlaunch APP_ID   (log to stderr)
#define _GNU_SOURCE
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>
#include <wayland-client.h>
#include "xdg-activation-v1-client-protocol.h"
#include "xdg-shell-client-protocol.h"

static struct wl_compositor *comp;
static struct wl_shm *shm;
static struct wl_seat *seat;
static struct xdg_wm_base *wm;
static struct xdg_activation_v1 *activation;
static struct wl_surface *surf;
static const char *app_id;
static uint8_t configured, asked;

static double now_ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (double)t.tv_sec * 1e3 + (double)t.tv_nsec / 1e6; }
#define LOG(...) do { fprintf(stderr, "testlaunch %.1f ", now_ms()); fprintf(stderr, __VA_ARGS__); fputc('\n', stderr); fflush(stderr); } while (0)

static void token_done(void *d, struct xdg_activation_token_v1 *t, const char *token) {
    (void)d;
    printf("token %s\n", token);
    fflush(stdout);
    LOG("token %s for %s", token, app_id);
    xdg_activation_token_v1_destroy(t);
}
static const struct xdg_activation_token_v1_listener token_l = {token_done};

static void k_keymap(void *d, struct wl_keyboard *k, uint32_t f, int32_t fd, uint32_t s) { (void)d; (void)k; (void)f; (void)s; close(fd); }
static void k_enter(void *d, struct wl_keyboard *k, uint32_t serial, struct wl_surface *s, struct wl_array *keys) {
    (void)d; (void)k; (void)keys;
    LOG("keyboard focus");
    if (s != surf || asked) return;
    asked = 1;
    struct xdg_activation_token_v1 *t = xdg_activation_v1_get_activation_token(activation);
    xdg_activation_token_v1_add_listener(t, &token_l, NULL);
    xdg_activation_token_v1_set_serial(t, serial, seat);
    xdg_activation_token_v1_set_surface(t, surf);
    xdg_activation_token_v1_set_app_id(t, app_id);
    xdg_activation_token_v1_commit(t);
}
static void k_leave(void *d, struct wl_keyboard *k, uint32_t serial, struct wl_surface *s) { (void)d; (void)k; (void)serial; (void)s; LOG("keyboard focus lost"); }
static void k_key(void *d, struct wl_keyboard *k, uint32_t s, uint32_t t, uint32_t key, uint32_t st) { (void)d; (void)k; (void)s; (void)t; (void)key; (void)st; }
static void k_mods(void *d, struct wl_keyboard *k, uint32_t s, uint32_t a, uint32_t b, uint32_t c, uint32_t g) { (void)d; (void)k; (void)s; (void)a; (void)b; (void)c; (void)g; }
static void k_repeat(void *d, struct wl_keyboard *k, int32_t r, int32_t de) { (void)d; (void)k; (void)r; (void)de; }
static const struct wl_keyboard_listener kb_l = {k_keymap, k_enter, k_leave, k_key, k_mods, k_repeat};

static void seat_caps(void *d, struct wl_seat *s, uint32_t caps) {
    (void)d;
    static struct wl_keyboard *kb;
    if ((caps & WL_SEAT_CAPABILITY_KEYBOARD) && !kb) { kb = wl_seat_get_keyboard(s); wl_keyboard_add_listener(kb, &kb_l, NULL); }
}
static void seat_name(void *d, struct wl_seat *s, const char *n) { (void)d; (void)s; (void)n; }
static const struct wl_seat_listener seat_l = {seat_caps, seat_name};

static void wm_ping(void *d, struct xdg_wm_base *w, uint32_t s) { (void)d; xdg_wm_base_pong(w, s); }
static const struct xdg_wm_base_listener wm_l = {wm_ping};

static void reg_global(void *d, struct wl_registry *r, uint32_t name, const char *ifc, uint32_t v) {
    (void)d; (void)v;
    if (!strcmp(ifc, "wl_compositor")) comp = wl_registry_bind(r, name, &wl_compositor_interface, 4);
    else if (!strcmp(ifc, "wl_shm")) shm = wl_registry_bind(r, name, &wl_shm_interface, 1);
    else if (!strcmp(ifc, "wl_seat") && !seat) { seat = wl_registry_bind(r, name, &wl_seat_interface, 1); wl_seat_add_listener(seat, &seat_l, NULL); }
    else if (!strcmp(ifc, "xdg_wm_base")) { wm = wl_registry_bind(r, name, &xdg_wm_base_interface, 1); xdg_wm_base_add_listener(wm, &wm_l, NULL); }
    else if (!strcmp(ifc, "xdg_activation_v1")) activation = wl_registry_bind(r, name, &xdg_activation_v1_interface, 1);
}
static void reg_remove(void *d, struct wl_registry *r, uint32_t n) { (void)d; (void)r; (void)n; }
static const struct wl_registry_listener reg_l = {reg_global, reg_remove};

static void xs_configure(void *d, struct xdg_surface *x, uint32_t s) {
    (void)d; xdg_surface_ack_configure(x, s);
    if (configured) { wl_surface_commit(surf); return; }
    configured = 1;
    const int32_t w = 64, h = 64;
    int32_t fd = memfd_create("testlaunch", MFD_CLOEXEC);
    if (fd < 0 || ftruncate(fd, w * h * 4)) return;
    uint32_t *px = mmap(NULL, (size_t)(w * h * 4), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (px == MAP_FAILED) return;
    for (int32_t i = 0; i < w * h; i++) px[i] = 0xff3f1f7f;   // a color no test app shows
    struct wl_shm_pool *pool = wl_shm_create_pool(shm, fd, w * h * 4);
    struct wl_buffer *b = wl_shm_pool_create_buffer(pool, 0, w, h, w * 4, WL_SHM_FORMAT_XRGB8888);
    wl_surface_attach(surf, b, 0, 0);
    wl_surface_damage(surf, 0, 0, w, h);
    wl_surface_commit(surf);
    LOG("shown");
}
static const struct xdg_surface_listener xs_l = {xs_configure};
static void tl_configure(void *d, struct xdg_toplevel *t, int32_t w, int32_t h, struct wl_array *s) { (void)d; (void)t; (void)w; (void)h; (void)s; }
static void tl_close(void *d, struct xdg_toplevel *t) { (void)d; (void)t; exit(0); }
static const struct xdg_toplevel_listener tl_l = {tl_configure, tl_close, NULL, NULL};

int main(int argc, char **argv) {
    if (argc != 2) { fprintf(stderr, "usage: testlaunch APP_ID\n"); return 2; }
    app_id = argv[1];
    struct wl_display *dpy = wl_display_connect(NULL);
    if (!dpy) { LOG("no display"); return 1; }
    wl_registry_add_listener(wl_display_get_registry(dpy), &reg_l, NULL);
    wl_display_roundtrip(dpy); wl_display_roundtrip(dpy);
    if (!comp || !shm || !wm || !seat || !activation) { LOG("globals missing (xdg_activation_v1: %s)", activation ? "yes" : "no"); return 2; }
    surf = wl_compositor_create_surface(comp);
    struct xdg_surface *xs = xdg_wm_base_get_xdg_surface(wm, surf);
    xdg_surface_add_listener(xs, &xs_l, NULL);
    struct xdg_toplevel *tl = xdg_surface_get_toplevel(xs);
    xdg_toplevel_add_listener(tl, &tl_l, NULL);
    xdg_toplevel_set_app_id(tl, "testlaunch");
    xdg_toplevel_set_title(tl, "testlaunch");
    wl_surface_commit(surf);
    while (wl_display_dispatch(dpy) != -1) {}
    return 0;
}
