// A Wayland compositor for Mesa's EGL inside the process: wegc_wlsrv.h. One client (this process), one thread; it has what Mesa's
// EGL asks for (wl_compositor, zwp_linux_dmabuf_v1 with feedback, wl_shm) and shows nothing.
#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>
#include <wayland-client-core.h>
#include <wayland-server.h>
#include "linux-dmabuf-v1-server-protocol.h"
#include "wegc_wlsrv.h"
// (the client's protocol and the server's have the same names)
extern const struct wl_interface wl_registry_interface, wl_compositor_interface, wl_surface_interface;

#define API __attribute__((visibility("default")))

struct buf {
    wegc_srv_buffer b;
    struct wl_resource *res;      // NULL: the client has destroyed it
    struct wl_shm_buffer *shm;
    struct wl_listener gone;      // of a wl_shm buffer
    int32_t refs;                 // the resource, the surface that shows it, the one who took it
    uint8_t taken, back;          // back: to be released
    struct buf *next;             // all
};
struct wegc_srv_surface {
    struct wl_proxy *proxy;
    uint32_t id;
    struct wl_resource *res;
    struct buf *pending, *committed;
    void (*wake)(void *); void *data;
    uint8_t poked, dead;
    int32_t refs;                 // the resource, the user
    wegc_srv_surface *next;
};
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t cond = PTHREAD_COND_INITIALIZER;
static struct wl_display *server, *client_dpy;
static struct wl_event_loop *loop;
static struct wl_client *client;
static int32_t efd = -1;
static struct buf *bufs;
static wegc_srv_surface *surfs;
static wegc_srv_format *formats; static int32_t nformats;
static uint64_t device;
static struct wl_event_queue *queue;       // ours on the client's side
static struct wl_proxy *compositor;

static void wake(void) { uint64_t one = 1; if (write(efd, &one, sizeof one) < 0) perror("wlsrv"); }

// ---- buffers (mu) ----
static void buf_unref(struct buf *b) {
    if (--b->refs) return;
    struct buf **p = &bufs;
    while (*p && *p != b) p = &(*p)->next;
    if (*p) *p = b->next;
    if (b->b.destroy) b->b.destroy(b->b.user);
    if (b->b.planes.fd >= 0) close(b->b.planes.fd);
    free(b);
}
static struct buf *buf_new(struct wl_resource *res) {
    struct buf *b = calloc(1, sizeof *b);
    b->res = res; b->refs = 1; b->b.planes.fd = -1;
    b->next = bufs; bufs = b;
    return b;
}
static void buf_res_gone(struct wl_resource *r) {
    pthread_mutex_lock(&mu);
    struct buf *b = wl_resource_get_user_data(r);
    if (b) { b->res = NULL; buf_unref(b); }
    pthread_mutex_unlock(&mu);
}
static void res_destroy(struct wl_client *c, struct wl_resource *r) { (void)c; wl_resource_destroy(r); }
static const struct wl_buffer_interface buffer_impl = {res_destroy};
static void shm_gone(struct wl_listener *l, void *d) {
    (void)d;
    struct buf *b = wl_container_of(l, b, gone);
    pthread_mutex_lock(&mu);
    b->res = NULL; b->shm = NULL; b->b.data = NULL;
    buf_unref(b);
    pthread_mutex_unlock(&mu);
}
static struct buf *buf_of(struct wl_resource *r) {   // mu
    if (!r) return NULL;
    struct wl_shm_buffer *s = wl_shm_buffer_get(r);
    if (!s) return wl_resource_instance_of(r, &wl_buffer_interface, &buffer_impl) ? wl_resource_get_user_data(r) : NULL;
    for (struct buf *b = bufs; b; b = b->next) if (b->res == r) return b;
    struct buf *b = buf_new(r);
    b->shm = s;
    b->gone.notify = shm_gone;
    wl_resource_add_destroy_listener(r, &b->gone);
    uint32_t f = wl_shm_buffer_get_format(s);
    b->b.planes.width = (uint32_t)wl_shm_buffer_get_width(s); b->b.planes.height = (uint32_t)wl_shm_buffer_get_height(s);
    b->b.planes.pitch[0] = (uint32_t)wl_shm_buffer_get_stride(s);
    b->b.planes.fourcc = f == WL_SHM_FORMAT_ARGB8888 ? 0x34325241 : f == WL_SHM_FORMAT_XRGB8888 ? 0x34325258 : f;
    b->b.planes.planes = 1;
    b->b.data = wl_shm_buffer_get_data(s);
    return b;
}

// ---- zwp_linux_dmabuf_v1 ----
static void par_gone(struct wl_resource *r) {
    wegc_planes *p = wl_resource_get_user_data(r);
    if (p) { if (p->fd >= 0) close(p->fd); free(p); }
}
static void par_add(struct wl_client *c, struct wl_resource *r, int32_t fd, uint32_t i, uint32_t off, uint32_t stride, uint32_t hi, uint32_t lo) {
    (void)c;
    wegc_planes *p = wl_resource_get_user_data(r);
    if (!p || i >= 4) { close(fd); return; }
    p->offset[i] = off; p->pitch[i] = stride; p->modifier = (uint64_t)hi << 32 | lo;
    if (i >= p->planes) p->planes = i + 1;
    if (p->fd < 0) p->fd = fd; else close(fd);   // (Mesa's planes are in one object)
}
static struct wl_resource *par_make(struct wl_client *c, struct wl_resource *r, uint32_t id, int32_t w, int32_t h, uint32_t format) {
    wegc_planes *p = wl_resource_get_user_data(r);
    struct wl_resource *b = p ? wl_resource_create(c, &wl_buffer_interface, 1, id) : NULL;
    if (!b) return NULL;
    pthread_mutex_lock(&mu);
    struct buf *x = buf_new(b);
    x->b.planes = *p;
    x->b.planes.width = (uint32_t)w; x->b.planes.height = (uint32_t)h; x->b.planes.fourcc = format;
    pthread_mutex_unlock(&mu);
    free(p);
    wl_resource_set_user_data(r, NULL);
    wl_resource_set_implementation(b, &buffer_impl, x, buf_res_gone);
    return b;
}
static void par_create(struct wl_client *c, struct wl_resource *r, int32_t w, int32_t h, uint32_t f, uint32_t flags) {
    (void)flags;
    struct wl_resource *b = par_make(c, r, 0, w, h, f);
    if (b) zwp_linux_buffer_params_v1_send_created(r, b); else zwp_linux_buffer_params_v1_send_failed(r);
}
static void par_immed(struct wl_client *c, struct wl_resource *r, uint32_t id, int32_t w, int32_t h, uint32_t f, uint32_t flags) {
    (void)flags; if (!par_make(c, r, id, w, h, f)) wl_client_post_no_memory(c);
}
static const struct zwp_linux_buffer_params_v1_interface par_impl = {res_destroy, par_add, par_create, par_immed};
static void dma_params(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    wegc_planes *p = calloc(1, sizeof *p);
    p->fd = -1;
    struct wl_resource *x = wl_resource_create(c, &zwp_linux_buffer_params_v1_interface, wl_resource_get_version(r), id);
    wl_resource_set_implementation(x, &par_impl, p, par_gone);
}
static const struct zwp_linux_dmabuf_feedback_v1_interface fb_impl = {res_destroy};
static void dma_feedback(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *f = wl_resource_create(c, &zwp_linux_dmabuf_feedback_v1_interface, wl_resource_get_version(r), id);
    wl_resource_set_implementation(f, &fb_impl, NULL, NULL);
    size_t size = (size_t)nformats * 16;
    int32_t fd = memfd_create("wegc-formats", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    uint8_t *t = calloc((size_t)nformats, 16);
    for (int32_t i = 0; i < nformats; i++) { memcpy(t + i * 16, &formats[i].fourcc, 4); memcpy(t + i * 16 + 8, &formats[i].modifier, 8); }
    if (fd < 0 || write(fd, t, size) != (ssize_t)size) perror("wlsrv: formats");
    free(t);
    zwp_linux_dmabuf_feedback_v1_send_format_table(f, fd, (uint32_t)size);
    close(fd);
    dev_t dev = (dev_t)device;
    struct wl_array a;
    wl_array_init(&a);
    memcpy(wl_array_add(&a, sizeof dev), &dev, sizeof dev);
    zwp_linux_dmabuf_feedback_v1_send_main_device(f, &a);
    zwp_linux_dmabuf_feedback_v1_send_tranche_target_device(f, &a);
    zwp_linux_dmabuf_feedback_v1_send_tranche_flags(f, 0);
    struct wl_array idx;
    wl_array_init(&idx);
    for (int32_t i = 0; i < nformats && i < 65536; i++) *(uint16_t *)wl_array_add(&idx, 2) = (uint16_t)i;
    zwp_linux_dmabuf_feedback_v1_send_tranche_formats(f, &idx);
    zwp_linux_dmabuf_feedback_v1_send_tranche_done(f);
    zwp_linux_dmabuf_feedback_v1_send_done(f);
    wl_array_release(&a); wl_array_release(&idx);
}
static void dma_surface_feedback(struct wl_client *c, struct wl_resource *r, uint32_t id, struct wl_resource *s) { (void)s; dma_feedback(c, r, id); }
static const struct zwp_linux_dmabuf_v1_interface dma_impl = {res_destroy, dma_params, dma_feedback, dma_surface_feedback};
static void dma_bind(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    (void)d;
    struct wl_resource *r = wl_resource_create(c, &zwp_linux_dmabuf_v1_interface, (int)v, id);
    wl_resource_set_implementation(r, &dma_impl, NULL, NULL);
    for (int32_t i = 0; v == 3 && i < nformats; i++)
        zwp_linux_dmabuf_v1_send_modifier(r, formats[i].fourcc, (uint32_t)(formats[i].modifier >> 32), (uint32_t)formats[i].modifier);
}

// ---- wl_compositor ----
static void surf_unref(wegc_srv_surface *s) {   // mu
    if (--s->refs) return;
    if (s->committed) buf_unref(s->committed);
    if (s->pending) buf_unref(s->pending);
    wegc_srv_surface **p = &surfs;
    while (*p && *p != s) p = &(*p)->next;
    if (*p) *p = s->next;
    free(s);
}
static void set_buf(struct buf **at, struct buf *b) { if (b) b->refs++; if (*at) buf_unref(*at); *at = b; }
static void s_attach(struct wl_client *c, struct wl_resource *r, struct wl_resource *b, int32_t x, int32_t y) {
    (void)c; (void)x; (void)y;
    pthread_mutex_lock(&mu);
    set_buf(&((wegc_srv_surface *)wl_resource_get_user_data(r))->pending, buf_of(b));
    pthread_mutex_unlock(&mu);
}
static void s_ints(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y, int32_t w, int32_t h) { (void)c; (void)r; (void)x; (void)y; (void)w; (void)h; }
static void s_frame(struct wl_client *c, struct wl_resource *r, uint32_t id) {   // nobody waits for what is shown: the queue has the pace
    (void)r;
    struct wl_resource *cb = wl_resource_create(c, &wl_callback_interface, 1, id);
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    wl_callback_send_done(cb, (uint32_t)(t.tv_sec * 1000 + t.tv_nsec / 1000000));
    wl_resource_destroy(cb);
}
static void s_region(struct wl_client *c, struct wl_resource *r, struct wl_resource *g) { (void)c; (void)r; (void)g; }
static void s_int(struct wl_client *c, struct wl_resource *r, int32_t v) { (void)c; (void)r; (void)v; }
static void s_offset(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y) { (void)c; (void)r; (void)x; (void)y; }
static void s_commit(struct wl_client *c, struct wl_resource *r) {
    (void)c;
    wegc_srv_surface *s = wl_resource_get_user_data(r);
    pthread_mutex_lock(&mu);
    if (s->pending) {
        if (s->committed) { s->committed->back = 1; wake(); }   // not taken: free again
        set_buf(&s->committed, s->pending);
        set_buf(&s->pending, NULL);
        if (s->dead) { s->committed->back = 1; set_buf(&s->committed, NULL); wake(); }
        pthread_cond_broadcast(&cond);
    }
    pthread_mutex_unlock(&mu);
}
static const struct wl_surface_interface surf_impl = {
    .destroy = res_destroy, .attach = s_attach, .damage = s_ints, .frame = s_frame, .set_opaque_region = s_region, .set_input_region = s_region,
    .commit = s_commit, .set_buffer_transform = s_int, .set_buffer_scale = s_int, .damage_buffer = s_ints, .offset = s_offset};
static void surf_gone(struct wl_resource *r) {
    wegc_srv_surface *s = wl_resource_get_user_data(r);
    pthread_mutex_lock(&mu);
    s->res = NULL;
    surf_unref(s);
    pthread_mutex_unlock(&mu);
}
static void c_surface(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    wegc_srv_surface *s = calloc(1, sizeof *s);
    s->res = wl_resource_create(c, &wl_surface_interface, wl_resource_get_version(r), id);
    s->id = id; s->refs = 1;
    wl_resource_set_implementation(s->res, &surf_impl, s, surf_gone);
    pthread_mutex_lock(&mu);
    s->next = surfs; surfs = s;
    pthread_cond_broadcast(&cond);
    pthread_mutex_unlock(&mu);
}
static const struct wl_region_interface region_impl = {res_destroy, s_ints, s_ints};
static void c_region(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    (void)r; wl_resource_set_implementation(wl_resource_create(c, &wl_region_interface, 1, id), &region_impl, NULL, NULL);
}
static const struct wl_compositor_interface comp_impl = {.create_surface = c_surface, .create_region = c_region};
static void comp_bind(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    (void)d; wl_resource_set_implementation(wl_resource_create(c, &wl_compositor_interface, (int)v, id), &comp_impl, NULL, NULL);
}

// ---- the thread ----
static int on_wake(int fd, uint32_t mask, void *d) {
    (void)mask; (void)d;
    uint64_t n;
    if (read(fd, &n, sizeof n) < 0) return 0;
    for (;;) {   // each poked surface without mu
        wegc_srv_surface *s;
        pthread_mutex_lock(&mu);
        for (s = surfs; s && !(s->poked && !s->dead); s = s->next) {}
        if (s) { s->poked = 0; s->refs++; }
        pthread_mutex_unlock(&mu);
        if (!s) break;
        s->wake(s->data);
        pthread_mutex_lock(&mu);
        surf_unref(s);
        pthread_mutex_unlock(&mu);
    }
    pthread_mutex_lock(&mu);
    for (struct buf *b = bufs; b; b = b->next)
        if (b->back) { b->back = 0; if (b->res) wl_buffer_send_release(b->res); }
    pthread_mutex_unlock(&mu);
    return 0;
}
static void *run(void *a) {
    (void)a;
    pthread_setname_np(pthread_self(), "egl-buffers");
    for (;;) { wl_display_flush_clients(server); wl_event_loop_dispatch(loop, -1); }
    return NULL;
}

API struct wl_display *wegc_srv_open(uint64_t dev, const wegc_srv_format *f, int32_t n) {
    if (client_dpy) return client_dpy;
    int32_t sv[2];
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv)) return NULL;
    device = dev; nformats = n;
    formats = malloc((size_t)(n + 1) * sizeof *formats);
    memcpy(formats, f, (size_t)n * sizeof *formats);
    server = wl_display_create();
    loop = wl_display_get_event_loop(server);
    efd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    wl_event_loop_add_fd(loop, efd, WL_EVENT_READABLE, on_wake, NULL);
    wl_global_create(server, &wl_compositor_interface, 5, NULL, comp_bind);
    wl_display_init_shm(server);
    if (dev) wl_global_create(server, &zwp_linux_dmabuf_v1_interface, 4, NULL, dma_bind);
    client = wl_client_create(server, sv[0]);
    pthread_t t;
    pthread_attr_t at;
    pthread_attr_init(&at);
    pthread_attr_setstacksize(&at, 256 * 1024);
    pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
    if (pthread_create(&t, &at, run, NULL)) return NULL;
    pthread_attr_destroy(&at);
    client_dpy = wl_display_connect_to_fd(sv[1]);
    if (!client_dpy) return NULL;
    // wl_registry.bind of the compositor: the first global
    queue = wl_display_create_queue(client_dpy);
    struct wl_proxy *d = wl_proxy_create_wrapper(client_dpy);
    wl_proxy_set_queue(d, queue);
    struct wl_proxy *reg = wl_proxy_marshal_flags(d, 1 /* get_registry */, &wl_registry_interface, 1, 0, NULL);
    compositor = wl_proxy_marshal_flags(reg, 0 /* bind */, &wl_compositor_interface, 4, 0, 1u, "wl_compositor", 4u, NULL);
    wl_proxy_wrapper_destroy(d);
    wl_display_roundtrip_queue(client_dpy, queue);
    return wl_display_get_error(client_dpy) ? NULL : client_dpy;
}
API wegc_srv_surface *wegc_srv_surface_new(struct wl_surface **out, void (*fn)(void *), void *data) {
    struct wl_proxy *p = wl_proxy_marshal_flags(compositor, 0 /* create_surface */, &wl_surface_interface, wl_proxy_get_version(compositor), 0, NULL);
    if (!p) return NULL;
    wl_display_flush(client_dpy);
    uint32_t id = wl_proxy_get_id(p);
    wegc_srv_surface *s;
    pthread_mutex_lock(&mu);
    for (;;) {
        for (s = surfs; s && (s->id != id || !s->res || s->proxy); s = s->next) {}
        if (s) break;
        struct timespec t;
        clock_gettime(CLOCK_REALTIME, &t);
        t.tv_sec += 5;
        if (pthread_cond_timedwait(&cond, &mu, &t) == ETIMEDOUT) { pthread_mutex_unlock(&mu); wl_proxy_destroy(p); return NULL; }
    }
    s->proxy = p; s->wake = fn; s->data = data; s->refs++;
    pthread_mutex_unlock(&mu);
    *out = (struct wl_surface *)p;
    return s;
}
API void wegc_srv_surface_free(wegc_srv_surface *s) {
    wl_proxy_marshal_flags(s->proxy, 0 /* destroy */, NULL, wl_proxy_get_version(s->proxy), WL_MARSHAL_FLAG_DESTROY);
    wl_display_flush(client_dpy);
    pthread_mutex_lock(&mu);
    s->dead = 1; s->proxy = NULL;
    if (s->committed) { s->committed->back = 1; set_buf(&s->committed, NULL); wake(); }
    surf_unref(s);
    pthread_mutex_unlock(&mu);
}
API wegc_srv_buffer *wegc_srv_take(wegc_srv_surface *s, int32_t ms) {
    struct timespec t;
    clock_gettime(CLOCK_REALTIME, &t);
    t.tv_sec += ms / 1000; t.tv_nsec += (long)(ms % 1000) * 1000000;
    if (t.tv_nsec >= 1000000000) { t.tv_sec++; t.tv_nsec -= 1000000000; }
    pthread_mutex_lock(&mu);
    while (!s->committed && pthread_cond_timedwait(&cond, &mu, &t) != ETIMEDOUT) {}
    struct buf *b = s->committed;
    s->committed = NULL;   // its reference is the taker's
    pthread_mutex_unlock(&mu);
    return b ? &b->b : NULL;
}
API void wegc_srv_give_back(wegc_srv_buffer *x) {
    struct buf *b = wl_container_of(x, b, b);
    pthread_mutex_lock(&mu);
    b->back = 1;
    if (b->refs == 1) buf_unref(b); else { b->refs--; wake(); }
    pthread_mutex_unlock(&mu);
}
API void wegc_srv_poke(wegc_srv_surface *s) {
    pthread_mutex_lock(&mu);
    s->poked = 1;
    pthread_mutex_unlock(&mu);
    wake();
}
