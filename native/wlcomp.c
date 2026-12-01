// The composer's side of the Wayland connection (vendor/weg-c/composer: AOSP's SurfaceControls become wl_surfaces): buffers
// (zwp_linux_dmabuf_v1, wl_shm on the memory of the buffer), subsurfaces, viewports, on an event queue of their own.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <unistd.h>
#include <wayland-client.h>
#include "alpha-modifier-v1-client-protocol.h"
#include "color-representation-v1-client-protocol.h"
#include "linux-dmabuf-v1-client-protocol.h"
#include "viewporter-client-protocol.h"
#include "vsync.h"
#include "wegc_wl.h"
#include "wlcomp.h"

#define API __attribute__((visibility("default")))
#define FOURCC(a, b, c, d) ((uint32_t)(a) | (uint32_t)(b) << 8 | (uint32_t)(c) << 16 | (uint32_t)(d) << 24)
#define MOD_INVALID 0x00ffffffffffffffull

struct fmt { uint32_t fourcc; uint64_t mod; };
struct wegc_wl_buffer { struct wl_buffer *b; int32_t w, h; void (*released)(void *); void *data; };
struct wegc_surface {
    struct wl_surface *s, *w;                  // w: wrapper on our queue
    struct wp_color_representation_surface_v1 *cr; uint8_t yuv, full;
    struct wl_subsurface *sub; struct wp_viewport *vp; struct wp_alpha_modifier_surface_v1 *am;
    struct wl_callback *cb; void (*done)(void *); void *data;
    uint8_t window;                            // the window layer's: its wl_surface and viewport
    wegc_place p; wl_fixed_t src[4]; uint8_t placed;
    int32_t bw, bh;                            // attached buffer
    struct wegc_surface *parent;               // of a child
};

static struct wl_display *dpy;
static struct wl_event_queue *queue;
static struct wl_compositor *comp; static struct wl_subcompositor *subcomp;
static struct wl_shm *shm; static struct wp_viewporter *vpman;
static struct wp_color_representation_manager_v1 *crman; static uint32_t cr_sets[16]; static int32_t ncr;   // coefficients << 8 | range
static struct wp_alpha_modifier_v1 *aman; static struct zwp_linux_dmabuf_v1 *dma;
static struct fmt *fmts; static size_t nfmts;
static uint32_t shm_fmts[64]; static int32_t nshm;
static dev_t main_device;
static int32_t wake_main = -1;

static void add_fmt(uint32_t f, uint64_t m) {
    for (size_t i = 0; i < nfmts; i++) if (fmts[i].fourcc == f && fmts[i].mod == m) return;
    fmts = realloc(fmts, (nfmts + 1) * sizeof *fmts);
    fmts[nfmts++] = (struct fmt){f, m};
}
static void dma_format(void *d, struct zwp_linux_dmabuf_v1 *z, uint32_t f) { (void)d; (void)z; (void)f; }
static void dma_modifier(void *d, struct zwp_linux_dmabuf_v1 *z, uint32_t f, uint32_t hi, uint32_t lo) {
    (void)d; (void)z; add_fmt(f, (uint64_t)hi << 32 | lo);
}
static const struct zwp_linux_dmabuf_v1_listener dma_l = {dma_format, dma_modifier};

// ---- the default feedback: the compositor's device and formats (read once, in nOpen) ----
static struct { void *map; uint32_t size; } table;
static void fb_done(void *d, struct zwp_linux_dmabuf_feedback_v1 *f) { (void)f; *(uint8_t *)d = 1; }
static void fb_table(void *d, struct zwp_linux_dmabuf_feedback_v1 *f, int32_t fd, uint32_t size) {
    (void)d; (void)f;
    if (table.map) munmap(table.map, table.size);
    table.map = mmap(NULL, size, PROT_READ, MAP_PRIVATE, fd, 0);
    table.size = size;
    if (table.map == MAP_FAILED) table.map = NULL;
    close(fd);
}
static void fb_main(void *d, struct zwp_linux_dmabuf_feedback_v1 *f, struct wl_array *dev) {
    (void)d; (void)f; if (dev->size == sizeof main_device) memcpy(&main_device, dev->data, sizeof main_device);
}
static void fb_tranche_done(void *d, struct zwp_linux_dmabuf_feedback_v1 *f) { (void)d; (void)f; }
static void fb_target(void *d, struct zwp_linux_dmabuf_feedback_v1 *f, struct wl_array *dev) { (void)d; (void)f; (void)dev; }
static void fb_formats(void *d, struct zwp_linux_dmabuf_feedback_v1 *f, struct wl_array *idx) {
    (void)d; (void)f;
    uint16_t *i;
    const uint8_t *t = table.map;
    wl_array_for_each(i, idx) {
        uint32_t fc; uint64_t m;
        if (!t || (*i + 1u) * 16u > table.size) continue;
        memcpy(&fc, t + *i * 16, 4); memcpy(&m, t + *i * 16 + 8, 8);
        add_fmt(fc, m);
    }
}
static void fb_flags(void *d, struct zwp_linux_dmabuf_feedback_v1 *f, uint32_t fl) { (void)d; (void)f; (void)fl; }
static const struct zwp_linux_dmabuf_feedback_v1_listener fb_l = {fb_done, fb_table, fb_main, fb_tranche_done, fb_target, fb_formats, fb_flags};

void wlcomp_shm_format(uint32_t f) { if (nshm < 64) shm_fmts[nshm++] = f; }
static void cr_alpha(void *d, struct wp_color_representation_manager_v1 *m, uint32_t a) { (void)d; (void)m; (void)a; }
static void cr_set(void *d, struct wp_color_representation_manager_v1 *m, uint32_t coefficients, uint32_t range) {
    (void)d; (void)m; if (ncr < 16) cr_sets[ncr++] = coefficients << 8 | range;
}
static void cr_done(void *d, struct wp_color_representation_manager_v1 *m) { (void)d; (void)m; }
static const struct wp_color_representation_manager_v1_listener cr_l = {cr_alpha, cr_set, cr_done};
uint8_t wlcomp_global(struct wl_registry *r, uint32_t name, const char *ifc, uint32_t v) {
    if (!strcmp(ifc, "zwp_linux_dmabuf_v1") && v >= 3) {
        dma = wl_registry_bind(r, name, &zwp_linux_dmabuf_v1_interface, v < 4 ? v : 4);
        zwp_linux_dmabuf_v1_add_listener(dma, &dma_l, NULL);
    } else if (!strcmp(ifc, "wp_alpha_modifier_v1")) aman = wl_registry_bind(r, name, &wp_alpha_modifier_v1_interface, 1);
    else if (!strcmp(ifc, "wp_color_representation_manager_v1")) {
        crman = wl_registry_bind(r, name, &wp_color_representation_manager_v1_interface, 1);
        wp_color_representation_manager_v1_add_listener(crman, &cr_l, NULL);
    } else return 0;
    return 1;
}
static void *on_queue(void *proxy) {
    if (!proxy) return NULL;
    void *w = wl_proxy_create_wrapper(proxy);
    wl_proxy_set_queue(w, queue);
    return w;
}
void wlcomp_open(struct wl_display *d, struct wl_compositor *c, struct wl_subcompositor *sc, struct wl_shm *s, struct wp_viewporter *v, int32_t wake) {
    queue = wl_display_create_queue(d);
    wake_main = wake;
    subcomp = sc; vpman = v;
    comp = on_queue(c); shm = on_queue(s); dma = on_queue(dma);
    if (dma && zwp_linux_dmabuf_v1_get_version(dma) >= 4) {
        uint8_t done = 0;
        struct zwp_linux_dmabuf_feedback_v1 *f = zwp_linux_dmabuf_v1_get_default_feedback(dma);
        zwp_linux_dmabuf_feedback_v1_add_listener(f, &fb_l, &done);
        while (!done && wl_display_dispatch_queue(d, queue) >= 0) {}
        zwp_linux_dmabuf_feedback_v1_destroy(f);
        if (table.map) { munmap(table.map, table.size); table.map = NULL; }
    }
    dpy = d;
}

API int32_t wegc_render_node(void) {
    char p[64];
    struct stat st;
    int32_t first = -1;
    for (int32_t i = 128; i < 192; i++) {
        snprintf(p, sizeof p, "/dev/dri/renderD%d", i);
        if (stat(p, &st)) continue;
        // the device of the feedback is a render node, or the card it belongs to (minor 0..63)
        if (main_device && (st.st_rdev == main_device || (minor(main_device) < 64 && minor(st.st_rdev) == minor(main_device) + 128u))) return open(p, O_RDWR | O_CLOEXEC);
        if (first < 0) first = i;
    }
    if (first < 0) return -1;
    snprintf(p, sizeof p, "/dev/dri/renderD%d", first);
    return open(p, O_RDWR | O_CLOEXEC);
}
API int32_t wegc_dmabuf_modifiers(uint32_t f, uint64_t *out, int32_t max) {
    int32_t n = 0;
    for (size_t i = 0; i < nfmts && n < max; i++) if (fmts[i].fourcc == f && fmts[i].mod != MOD_INVALID) out[n++] = fmts[i].mod;
    return n;
}

// ---- events ----
static uint8_t reads;
uint8_t wlcomp_reads(void) { return __atomic_load_n(&reads, __ATOMIC_RELAXED); }
static void wait_(const int32_t *fds, int32_t n, int64_t until) {
    __atomic_store_n(&reads, 1, __ATOMIC_RELAXED);
    struct pollfd p[66];
    if (n > 64) n = 64;
    uint8_t prepared = wl_display_prepare_read_queue(dpy, queue) == 0;
    if (!prepared) return;   // there are events already
    wl_display_flush(dpy);
    p[0] = (struct pollfd){wl_display_get_fd(dpy), POLLIN, 0};
    for (int32_t i = 0; i < n; i++) p[i + 1] = (struct pollfd){fds[i], POLLIN, 0};
    int64_t left = until < 0 ? -1 : until - vsync_now();
    if (until >= 0 && left < 0) left = 0;
    struct timespec t = {left / 1000000000LL, left % 1000000000LL};
    ppoll(p, (nfds_t)n + 1, left < 0 ? NULL : &t, NULL);
    if (p[0].revents) {
        wl_display_read_events(dpy);
        // what this thread read for the main thread's queue does not show on the connection any more
        if (wl_display_prepare_read(dpy) == 0) wl_display_cancel_read(dpy);
        else { uint64_t one = 1; if (write(wake_main, &one, sizeof one) < 0) return; }
    } else wl_display_cancel_read(dpy);
}
static void dispatch_(void) { wl_display_dispatch_queue_pending(dpy, queue); wl_display_flush(dpy); }
static void flush_(void) { wl_display_flush(dpy); }

// ---- buffers ----
static void released(void *d, struct wl_buffer *b) { (void)b; struct wegc_wl_buffer *x = d; if (x->released) x->released(x->data); }
static const struct wl_buffer_listener buf_l = {released};
static struct wegc_wl_buffer *buffer(struct wl_buffer *b, const wegc_planes *p, void (*fn)(void *), void *data) {
    struct wegc_wl_buffer *x = calloc(1, sizeof *x);
    x->b = b; x->w = (int32_t)p->width; x->h = (int32_t)p->height; x->released = fn; x->data = data;
    wl_buffer_add_listener(b, &buf_l, x);
    return x;
}
static void buffer_free(struct wegc_wl_buffer *x) { wl_buffer_destroy(x->b); free(x); }
static uint8_t takes(uint32_t f, uint64_t m) {
    for (size_t i = 0; i < nfmts; i++) if (fmts[i].fourcc == f && fmts[i].mod == m) return 1;
    return 0;
}
struct made { struct wl_buffer *b; uint8_t done; };
static void par_created(void *d, struct zwp_linux_buffer_params_v1 *p, struct wl_buffer *b) { (void)p; struct made *m = d; m->b = b; m->done = 1; }
static void par_failed(void *d, struct zwp_linux_buffer_params_v1 *p) { (void)p; ((struct made *)d)->done = 1; }
static const struct zwp_linux_buffer_params_v1_listener par_l = {par_created, par_failed};
// (not create_immed: a buffer the compositor cannot import would end the connection)
static struct wegc_wl_buffer *dmabuf(const wegc_planes *p, void (*fn)(void *), void *data) {
    if (!dma || !takes(p->fourcc, p->modifier)) return NULL;
    struct made m = {0};
    struct zwp_linux_buffer_params_v1 *q = zwp_linux_dmabuf_v1_create_params(dma);
    zwp_linux_buffer_params_v1_add_listener(q, &par_l, &m);
    for (uint32_t i = 0; i < p->planes; i++)
        zwp_linux_buffer_params_v1_add(q, p->fd, i, p->offset[i], p->pitch[i], (uint32_t)(p->modifier >> 32), (uint32_t)p->modifier);
    zwp_linux_buffer_params_v1_create(q, (int32_t)p->width, (int32_t)p->height, p->fourcc, 0);
    while (!m.done && wl_display_dispatch_queue(dpy, queue) >= 0) {}
    zwp_linux_buffer_params_v1_destroy(q);
    return m.b ? buffer(m.b, p, fn, data) : NULL;
}
static struct wegc_wl_buffer *shm_(const wegc_planes *p, void (*fn)(void *), void *data) {
    // wl_shm names its two first formats itself
    uint32_t f = p->fourcc == FOURCC('A', 'R', '2', '4') ? WL_SHM_FORMAT_ARGB8888 : p->fourcc == FOURCC('X', 'R', '2', '4') ? WL_SHM_FORMAT_XRGB8888 : p->fourcc;
    int32_t i = 0;
    while (i < nshm && shm_fmts[i] != f) i++;
    if (i == nshm || p->size > INT32_MAX) return NULL;
    struct wl_shm_pool *pool = wl_shm_create_pool(shm, p->fd, (int32_t)p->size);
    struct wl_buffer *b = wl_shm_pool_create_buffer(pool, (int32_t)p->offset[0], (int32_t)p->width, (int32_t)p->height, (int32_t)p->pitch[0], f);
    wl_shm_pool_destroy(pool);
    return buffer(b, p, fn, data);
}
static struct wegc_wl_buffer *color(uint32_t argb) {
    int32_t fd = memfd_create("wegc-color", MFD_CLOEXEC);
    if (fd < 0 || write(fd, &argb, 4) != 4) { if (fd >= 0) close(fd); return NULL; }
    wegc_planes p = {.fd = fd, .width = 1, .height = 1, .fourcc = FOURCC('A', 'R', '2', '4'), .planes = 1, .size = 4, .pitch = {4}};
    struct wegc_wl_buffer *b = shm_(&p, NULL, NULL);
    close(fd);
    return b;
}

// ---- surfaces ----
static struct wegc_surface *surface(struct wl_surface *s) {
    struct wegc_surface *x = calloc(1, sizeof *x);
    x->s = s; x->w = on_queue(s);
    x->p.alpha = 1;
    return x;
}
static struct wegc_surface *window(int32_t id) {
    struct wp_viewport *vp;
    struct wl_surface *s = wlcomp_window(id, &vp);
    if (!s) return NULL;
    struct wegc_surface *x = surface(s);
    x->vp = vp; x->window = 1;
    return x;
}
static struct wegc_surface *child(struct wegc_surface *parent) {
    if (!subcomp) return NULL;
    struct wl_surface *s = wl_compositor_create_surface(comp);
    struct wegc_surface *x = surface(s);
    x->parent = parent;
    x->sub = wl_subcompositor_get_subsurface(subcomp, s, parent->s);
    wl_subsurface_set_desync(x->sub);
    struct wl_region *r = wl_compositor_create_region(comp);   // input goes to the window, as a SurfaceView is a View there
    wl_surface_set_input_region(s, r);
    wl_region_destroy(r);
    if (vpman) x->vp = wp_viewporter_get_viewport(vpman, s);
    return x;
}
static void surface_free(struct wegc_surface *x) {
    vsync_forget(x->s);
    if (x->cb) wl_callback_destroy(x->cb);
    if (x->am) wp_alpha_modifier_surface_v1_destroy(x->am);
    if (x->cr) wp_color_representation_surface_v1_destroy(x->cr);
    if (!x->window) {
        if (x->vp) wp_viewport_destroy(x->vp);
        wl_subsurface_destroy(x->sub);
    }
    wl_proxy_wrapper_destroy(x->w);
    if (!x->window) wl_surface_destroy(x->s);
    free(x);
}
static struct wl_surface *native(struct wegc_surface *x) { return x->s; }
static int32_t logical(const wegc_insets *i, int32_t px) { return (px * 120 + i->scale120 / 2) / i->scale120; }
static void position(struct wegc_surface *x, int32_t px, int32_t py) {
    const wegc_insets *i = x->parent->window ? wlcomp_crop(x->parent->s) : NULL;
    wl_subsurface_set_position(x->sub, i ? px - logical(i, i->left) : px, i ? py - logical(i, i->top) : py);
}
static void stack(struct wegc_surface *x, struct wegc_surface *sib, uint8_t above) {
    if (above) wl_subsurface_place_above(x->sub, sib->s); else wl_subsurface_place_below(x->sub, sib->s);
}
static void attach(struct wegc_surface *x, struct wegc_wl_buffer *b) {
    wl_surface_attach(x->s, b ? b->b : NULL, 0, 0);
    x->bw = b ? b->w : 0; x->bh = b ? b->h : 0;
}
static void damage(struct wegc_surface *x, int32_t dx, int32_t dy, int32_t w, int32_t h) {
    wl_surface_damage_buffer(x->s, dx, dy, w ? w : INT32_MAX, w ? h : INT32_MAX);
}
static void place(struct wegc_surface *x, const wegc_place *q) {
    wegc_place c = *q, *p = &c;
    const wegc_insets *i = x->window && !p->transform && p->sw <= 0 ? wlcomp_crop(x->s) : NULL;
    if (i && x->vp && x->bw > i->left + i->right && x->bh > i->top + i->bottom) {
        p->sx = (float)i->left; p->sy = (float)i->top;
        p->sw = (float)(x->bw - i->left - i->right); p->sh = (float)(x->bh - i->top - i->bottom);
        p->w -= logical(i, i->left + i->right); p->h -= logical(i, i->top + i->bottom);
        if (p->w < 1) p->w = 1;
        if (p->h < 1) p->h = 1;
    }
    if (p->transform != x->p.transform) wl_surface_set_buffer_transform(x->s, p->transform);
    if (x->vp) {
        wl_fixed_t src[4] = {wl_fixed_from_double(p->sx), wl_fixed_from_double(p->sy), wl_fixed_from_double(p->sw), wl_fixed_from_double(p->sh)};
        if (p->sw <= 0) for (int32_t i = 0; i < 4; i++) src[i] = wl_fixed_from_int(-1);
        if (!x->placed || memcmp(src, x->src, sizeof src)) wp_viewport_set_source(x->vp, src[0], src[1], src[2], src[3]);
        memcpy(x->src, src, sizeof src);
        if (p->w > 0 && p->h > 0 && (!x->placed || p->w != x->p.w || p->h != x->p.h)) wp_viewport_set_destination(x->vp, p->w, p->h);
    }
    if (aman && p->alpha != x->p.alpha) {
        if (!x->am) x->am = wp_alpha_modifier_v1_get_surface(aman, x->s);
        wp_alpha_modifier_surface_v1_set_multiplier(x->am, (uint32_t)((double)p->alpha * UINT32_MAX));
    }
    if (p->opaque != x->p.opaque || (p->opaque && (p->w != x->p.w || p->h != x->p.h))) {
        struct wl_region *r = p->opaque ? wl_compositor_create_region(comp) : NULL;
        if (r) wl_region_add(r, 0, 0, p->w, p->h);
        wl_surface_set_opaque_region(x->s, r);
        if (r) wl_region_destroy(r);
    }
    if (x->window) wlcomp_shown(x->s, p->w, p->h);
    x->p = *p; x->placed = 1;
}
static void cb_done(void *d, struct wl_callback *cb, uint32_t t) {
    (void)t; struct wegc_surface *x = d;
    wl_callback_destroy(cb);
    x->cb = NULL;
    x->done(x->data);
}
static const struct wl_callback_listener cb_l = {cb_done};
static void frame(struct wegc_surface *x, void (*done)(void *), void *data) {
    if (x->cb) return;
    x->done = done; x->data = data;
    x->cb = wl_surface_frame(x->w);
    wl_callback_add_listener(x->cb, &cb_l, x);
}
static void commit(struct wegc_surface *x, uint8_t drawn) {
    wl_surface_commit(x->s);
    if (drawn) wegc_vsync_drawn(x->s);
}

static uint8_t yuv(struct wegc_surface *x, uint8_t matrix, uint8_t full) {
    static const uint8_t coefficients[] = {0, WP_COLOR_REPRESENTATION_SURFACE_V1_COEFFICIENTS_BT601, WP_COLOR_REPRESENTATION_SURFACE_V1_COEFFICIENTS_BT709, WP_COLOR_REPRESENTATION_SURFACE_V1_COEFFICIENTS_BT2020};
    if (matrix == x->yuv && full == x->full) return 1;
    const uint32_t range = full ? WP_COLOR_REPRESENTATION_SURFACE_V1_RANGE_FULL : WP_COLOR_REPRESENTATION_SURFACE_V1_RANGE_LIMITED;
    int32_t i = 0;
    while (matrix && i < ncr && cr_sets[i] != ((uint32_t)coefficients[matrix] << 8 | range)) i++;
    uint8_t ok = !matrix || (crman && i < ncr);
    if (!ok) matrix = full = 0;
    if (x->cr && !matrix) { wp_color_representation_surface_v1_destroy(x->cr); x->cr = NULL; }   // for RGB buffers it must be unset
    if (matrix) {
        if (!x->cr) x->cr = wp_color_representation_manager_v1_get_surface(crman, x->s);
        wp_color_representation_surface_v1_set_coefficients_and_range(x->cr, coefficients[matrix], range);
    }
    x->yuv = matrix; x->full = full;
    return ok;
}
API const wegc_wl *wegc_wl_open(void) {
    static const wegc_wl w = {wait_, dispatch_, flush_, takes, dmabuf, shm_, color, buffer_free, window, child, surface_free, native,
                              position, stack, attach, damage, place, frame, commit, yuv};
    return dpy ? &w : NULL;
}
