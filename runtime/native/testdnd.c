// Test drag source for W10 (drag and drop from the desktop): a second Wayland client, as a file manager or text editor
// would be. A 100x100 toplevel (app_id testdnd, brown); a left button press on it starts a drag (wl_data_device.start_drag)
// that offers TEXT as text/plain;charset=utf-8 and text/plain, copy; TEXT file://PATH: a file, as a file manager offers it,
// also as text/uri-list (the URI and CRLF). Logs what the target does with it. Also a drop target: text dropped on it is
// taken as a copy and logged ("received TEXT"), as a text editor would. --ft first: the files also as a FileTransfer of the
// document portal on the session bus (application/vnd.portal.filetransfer, its key), as Dolphin or Nautilus offer them.
// usage: testdnd [--ft] TEXT   (log to stderr)
#define _GNU_SOURCE
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>
#include <wayland-client.h>
#include "xdg-shell-client-protocol.h"
#ifdef WITH_GIO
#include <fcntl.h>
#include <gio/gio.h>
#include <gio/gunixfdlist.h>
#endif

static struct wl_compositor *comp;
static struct wl_shm *shm;
static struct wl_seat *seat;
static struct xdg_wm_base *wm;
static struct wl_data_device_manager *ddm;
static struct wl_data_device *dd;
static struct wl_surface *surf;
static const char *text;
static int32_t configured;

static double now_ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1e3 + t.tv_nsec / 1e6; }
#define LOG(...) do { fprintf(stderr, "testdnd %.1f ", now_ms()); fprintf(stderr, __VA_ARGS__); fputc('\n', stderr); fflush(stderr); } while (0)

static char *ft_key;   // the FileTransfer of the files (--ft)
#ifdef WITH_GIO
static GDBusConnection *bus;   // kept: the transfer lives as long as its connection
static void ft_start(void) {
    GError *e = NULL;
    bus = g_bus_get_sync(G_BUS_TYPE_SESSION, NULL, &e);
    GVariant *r = bus ? g_dbus_connection_call_sync(bus, "org.freedesktop.portal.Documents", "/org/freedesktop/portal/documents",
        "org.freedesktop.portal.FileTransfer", "StartTransfer", g_variant_new_parsed("({'autostop': <false>},)"), G_VARIANT_TYPE("(s)"),
        G_DBUS_CALL_FLAGS_NONE, 5000, NULL, &e) : NULL;
    if (!r) { LOG("filetransfer: %s", e ? e->message : "no bus"); return; }
    g_variant_get(r, "(s)", &ft_key); g_variant_unref(r);
    GUnixFDList *fl = g_unix_fd_list_new();
    GVariantBuilder fds; g_variant_builder_init(&fds, G_VARIANT_TYPE("ah"));
    char *all = strdup(text);
    for (char *t = strtok(all, " "); t; t = strtok(NULL, " ")) {
        if (strncmp(t, "file://", 7)) continue;
        int32_t fd = open(t + 7, O_PATH | O_CLOEXEC);
        if (fd < 0) { LOG("filetransfer: %s not there", t + 7); continue; }
        g_variant_builder_add(&fds, "h", g_unix_fd_list_append(fl, fd, NULL)); close(fd);
    }
    free(all);
    r = g_dbus_connection_call_with_unix_fd_list_sync(bus, "org.freedesktop.portal.Documents", "/org/freedesktop/portal/documents",
        "org.freedesktop.portal.FileTransfer", "AddFiles", g_variant_new("(saha{sv})", ft_key, &fds, NULL), NULL,
        G_DBUS_CALL_FLAGS_NONE, 5000, fl, NULL, NULL, &e);
    g_object_unref(fl);
    if (!r) { LOG("filetransfer: AddFiles: %s", e->message); free(ft_key); ft_key = NULL; return; }
    g_variant_unref(r);
    LOG("filetransfer key %s", ft_key);
}
#else
static void ft_start(void) { LOG("filetransfer: built without gio"); }
#endif

static void s_target(void *d, struct wl_data_source *s, const char *m) { (void)d; (void)s; LOG("target accepts %s", m ? m : "nothing"); }
static void s_send(void *d, struct wl_data_source *s, const char *mime, int32_t fd) {
    (void)d; (void)s;
    char buf[4096];
    const char *t = text;
    if (!strcmp(mime, "application/vnd.portal.filetransfer")) t = ft_key;
    else if (!strcmp(mime, "text/uri-list")) {   // one URI per line; spaces in TEXT part them
        size_t k = 0;
        for (const char *c = text; *c && k + 3 < sizeof buf; c++) if (*c == ' ') { buf[k++] = '\r'; buf[k++] = '\n'; } else buf[k++] = *c;
        buf[k++] = '\r'; buf[k++] = '\n'; buf[k] = 0; t = buf;
    }
    size_t n = strlen(t), off = 0;
    while (off < n) { ssize_t w = write(fd, t + off, n - off); if (w <= 0) break; off += (size_t)w; }
    close(fd);
    LOG("sent %zu bytes as %s", off, mime);
}
static void s_cancelled(void *d, struct wl_data_source *s) { (void)d; LOG("cancelled"); wl_data_source_destroy(s); }
static void s_performed(void *d, struct wl_data_source *s) { (void)d; (void)s; LOG("dropped"); }
static void s_finished(void *d, struct wl_data_source *s) { (void)d; LOG("finished"); wl_data_source_destroy(s); }
static void s_action(void *d, struct wl_data_source *s, uint32_t a) { (void)d; (void)s; LOG("action %u", a); }
static const struct wl_data_source_listener src_l = {s_target, s_send, s_cancelled, s_performed, s_finished, s_action};

// as a target: the offer over us, whether it has text/plain;charset=utf-8
static struct wl_data_offer *in_offer;
static int32_t in_text;
static void o_offer(void *d, struct wl_data_offer *o, const char *m) { (void)d; if (o == in_offer || !in_offer) { if (!strcmp(m, "text/plain;charset=utf-8")) in_text = 1; } }
static void o_actions(void *d, struct wl_data_offer *o, uint32_t a) { (void)d; (void)o; (void)a; }
static void o_action(void *d, struct wl_data_offer *o, uint32_t a) { (void)d; (void)o; (void)a; }
static const struct wl_data_offer_listener off_l = {o_offer, o_actions, o_action};
static void d_offer(void *d, struct wl_data_device *dv, struct wl_data_offer *o) { (void)d; (void)dv; in_offer = o; in_text = 0; wl_data_offer_add_listener(o, &off_l, NULL); }
static void d_enter(void *d, struct wl_data_device *dv, uint32_t s, struct wl_surface *sf, wl_fixed_t x, wl_fixed_t y, struct wl_data_offer *o) {
    (void)d; (void)dv; (void)sf; (void)x; (void)y;
    if (!o) return;
    wl_data_offer_accept(o, s, in_text ? "text/plain;charset=utf-8" : NULL);
    wl_data_offer_set_actions(o, in_text ? WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY : 0, WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY);
    LOG("drag enters, text %s", in_text ? "offered" : "not offered");
}
static void d_leave(void *d, struct wl_data_device *dv) { (void)d; (void)dv; }
static void d_motion(void *d, struct wl_data_device *dv, uint32_t t, wl_fixed_t x, wl_fixed_t y) { (void)d; (void)dv; (void)t; (void)x; (void)y; }
static struct wl_display *dpy;
static void d_drop(void *d, struct wl_data_device *dv) {
    (void)d; (void)dv;
    if (!in_offer || !in_text) { LOG("drop without text"); return; }
    int32_t p[2];
    if (pipe(p)) return;
    wl_data_offer_receive(in_offer, "text/plain;charset=utf-8", p[1]);
    close(p[1]);
    wl_display_flush(dpy);
    char b[256]; size_t n = 0; ssize_t r;
    while (n + 1 < sizeof b && (r = read(p[0], b + n, sizeof b - 1 - n)) > 0) n += (size_t)r;
    close(p[0]); b[n] = 0;
    wl_data_offer_finish(in_offer);
    LOG("received %s", b);
}
static void d_selection(void *d, struct wl_data_device *dv, struct wl_data_offer *o) { (void)d; (void)dv; (void)o; }
static const struct wl_data_device_listener dd_l = {d_offer, d_enter, d_leave, d_motion, d_drop, d_selection};

static void p_enter(void *d, struct wl_pointer *p, uint32_t s, struct wl_surface *sf, wl_fixed_t x, wl_fixed_t y) { (void)d; (void)p; (void)s; (void)sf; (void)x; (void)y; }
static void p_leave(void *d, struct wl_pointer *p, uint32_t s, struct wl_surface *sf) { (void)d; (void)p; (void)s; (void)sf; }
static void p_motion(void *d, struct wl_pointer *p, uint32_t t, wl_fixed_t x, wl_fixed_t y) { (void)d; (void)p; (void)t; (void)x; (void)y; }
static void p_button(void *d, struct wl_pointer *p, uint32_t serial, uint32_t t, uint32_t b, uint32_t st) {
    (void)d; (void)p; (void)t;
    if (b != 0x110 || !st || !dd) return;   // BTN_LEFT pressed: the drag starts (its implicit grab)
    struct wl_data_source *src = wl_data_device_manager_create_data_source(ddm);
    wl_data_source_add_listener(src, &src_l, NULL);
    if (ft_key) wl_data_source_offer(src, "application/vnd.portal.filetransfer");
    if (!strncmp(text, "file://", 7)) wl_data_source_offer(src, "text/uri-list");
    wl_data_source_offer(src, "text/plain;charset=utf-8");
    wl_data_source_offer(src, "text/plain");
    wl_data_source_set_actions(src, WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY);
    wl_data_device_start_drag(dd, src, surf, NULL, serial);
    LOG("drag started");
}
static void p_axis(void *d, struct wl_pointer *p, uint32_t t, uint32_t a, wl_fixed_t v) { (void)d; (void)p; (void)t; (void)a; (void)v; }
static const struct wl_pointer_listener ptr_l = {p_enter, p_leave, p_motion, p_button, p_axis};   // wl_seat version 1: no frame events

static void seat_caps(void *d, struct wl_seat *s, uint32_t caps) {
    (void)d; static struct wl_pointer *ptr;
    if ((caps & WL_SEAT_CAPABILITY_POINTER) && !ptr) { ptr = wl_seat_get_pointer(s); wl_pointer_add_listener(ptr, &ptr_l, NULL); }
}
static void seat_name(void *d, struct wl_seat *s, const char *n) { (void)d; (void)s; (void)n; }
static const struct wl_seat_listener seat_l = {seat_caps, seat_name};
static void wm_ping(void *d, struct xdg_wm_base *w, uint32_t s) { (void)d; xdg_wm_base_pong(w, s); }
static const struct xdg_wm_base_listener wm_l = {wm_ping};

static void reg_global(void *d, struct wl_registry *r, uint32_t name, const char *ifc, uint32_t v) {
    (void)d;
    if (!strcmp(ifc, "wl_compositor")) comp = wl_registry_bind(r, name, &wl_compositor_interface, 4);
    else if (!strcmp(ifc, "wl_shm")) shm = wl_registry_bind(r, name, &wl_shm_interface, 1);
    else if (!strcmp(ifc, "wl_seat") && !seat) { seat = wl_registry_bind(r, name, &wl_seat_interface, 1); (void)v; wl_seat_add_listener(seat, &seat_l, NULL); }
    else if (!strcmp(ifc, "xdg_wm_base")) { wm = wl_registry_bind(r, name, &xdg_wm_base_interface, 1); xdg_wm_base_add_listener(wm, &wm_l, NULL); }
    else if (!strcmp(ifc, "wl_data_device_manager")) ddm = wl_registry_bind(r, name, &wl_data_device_manager_interface, 3);
}
static void reg_remove(void *d, struct wl_registry *r, uint32_t n) { (void)d; (void)r; (void)n; }
static const struct wl_registry_listener reg_l = {reg_global, reg_remove};

static void xs_configure(void *d, struct xdg_surface *x, uint32_t s) {
    (void)d; xdg_surface_ack_configure(x, s);
    if (configured++) { wl_surface_commit(surf); return; }
    int32_t w = 100, h = 100, fd = memfd_create("testdnd", MFD_CLOEXEC);
    if (fd < 0 || ftruncate(fd, w * h * 4)) return;
    uint32_t *px = mmap(NULL, (size_t)(w * h * 4), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    for (int32_t i = 0; i < w * h; i++) px[i] = 0xff7f3f1f;   // a color no test app shows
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
    int32_t ft = argc > 1 && !strcmp(argv[1], "--ft");
    if (ft) { argv++; argc--; }
    text = argc > 1 ? argv[1] : "testdnd";
    static char all[4096];   // several arguments: one text, parted by spaces
    for (int32_t i = 2; i < argc && strlen(text) + strlen(argv[i]) + 2 < sizeof all; i++) { if (text != all) { snprintf(all, sizeof all, "%s", text); text = all; } strcat(all, " "); strcat(all, argv[i]); }
    if (ft) ft_start();
    dpy = wl_display_connect(NULL);
    if (!dpy) { LOG("no display"); return 1; }
    wl_registry_add_listener(wl_display_get_registry(dpy), &reg_l, NULL);
    wl_display_roundtrip(dpy); wl_display_roundtrip(dpy);
    if (!comp || !shm || !wm || !ddm || !seat) { LOG("globals missing"); return 2; }
    dd = wl_data_device_manager_get_data_device(ddm, seat);
    wl_data_device_add_listener(dd, &dd_l, NULL);
    surf = wl_compositor_create_surface(comp);
    struct xdg_surface *xs = xdg_wm_base_get_xdg_surface(wm, surf);
    xdg_surface_add_listener(xs, &xs_l, NULL);
    struct xdg_toplevel *tl = xdg_surface_get_toplevel(xs);
    xdg_toplevel_add_listener(tl, &tl_l, NULL);
    xdg_toplevel_set_app_id(tl, "testdnd");
    xdg_toplevel_set_title(tl, "testdnd");
    wl_surface_commit(surf);
    while (wl_display_dispatch(dpy) != -1) {}
    return 0;
}
