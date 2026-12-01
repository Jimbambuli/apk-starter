// Frames of pixels on a wl_surface (a window's or a SurfaceView's BufferQueue: vendor/weg-c/gpu) from any thread, next to
// Mesa's: wl_shm buffers of this surface with an event queue of their own, so that no other thread has to dispatch for them.
#define _GNU_SOURCE
#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <wayland-client.h>

#define API __attribute__((visibility("default")))
API struct wl_display *wlwin_display(void);
API void wegc_vsync_drawn(struct wl_surface *s);
struct wl_shm *wlwin_shm(uint8_t *rgba);

struct pbuf { struct wl_buffer *b; uint32_t *px; int32_t w, h; uint8_t busy; };
struct post {
    struct post *next;
    struct wl_surface *s;
    struct wl_event_queue *q;
    struct pbuf bufs[4], *cur;
};
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static struct post *posts;

static void released(void *d, struct wl_buffer *b) { (void)b; ((struct pbuf *)d)->busy = 0; }
static const struct wl_buffer_listener buf_l = {released};
static void pbuf_free(struct pbuf *b) {
    if (b->b) { wl_buffer_destroy(b->b); munmap(b->px, (size_t)b->w * 4 * b->h); }
    memset(b, 0, sizeof *b);
}
static uint8_t pbuf_alloc(struct post *p, struct pbuf *b, int32_t w, int32_t h) {
    uint8_t rgba;
    struct wl_shm *shm = wlwin_shm(&rgba);
    size_t size = (size_t)w * 4 * h;
    int32_t fd = shm && size <= INT32_MAX ? memfd_create("wegc-post", MFD_CLOEXEC) : -1;
    if (fd < 0 || ftruncate(fd, size)) { if (fd >= 0) close(fd); return 0; }
    void *px = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (px == MAP_FAILED) { close(fd); return 0; }
    struct wl_shm *qshm = wl_proxy_create_wrapper(shm);
    wl_proxy_set_queue((struct wl_proxy *)qshm, p->q);
    struct wl_shm_pool *pool = wl_shm_create_pool(qshm, fd, (int32_t)size);
    b->b = wl_shm_pool_create_buffer(pool, 0, w, h, w * 4, rgba ? WL_SHM_FORMAT_ABGR8888 : WL_SHM_FORMAT_ARGB8888);
    wl_buffer_add_listener(b->b, &buf_l, b);
    wl_shm_pool_destroy(pool);
    wl_proxy_wrapper_destroy(qshm);
    close(fd);
    b->px = px; b->w = w; b->h = h; b->busy = 0;
    return 1;
}
// the events of this queue, for at most ms
static void dispatch(struct post *p, int32_t ms) {
    struct wl_display *d = wlwin_display();
    if (wl_display_dispatch_queue_pending(d, p->q) != 0) return;
    if (wl_display_prepare_read_queue(d, p->q) != 0) { wl_display_dispatch_queue_pending(d, p->q); return; }
    wl_display_flush(d);
    struct pollfd f = {wl_display_get_fd(d), POLLIN, 0};
    if (poll(&f, 1, ms) > 0) wl_display_read_events(d); else wl_display_cancel_read(d);
    wl_display_dispatch_queue_pending(d, p->q);
}
static struct post *find(struct wl_surface *s) {
    struct post *p = posts;
    while (p && p->s != s) p = p->next;
    return p;
}

// memory for the next frame, w x h premultiplied RGBA without gaps, or NULL; then wlwin_post_commit
API uint32_t *wlwin_post_begin(struct wl_surface *s, int32_t w, int32_t h) {
    if (w <= 0 || h <= 0) return NULL;
    pthread_mutex_lock(&mu);
    struct post *p = find(s);
    if (!p) {
        p = calloc(1, sizeof *p);
        p->s = s; p->q = wl_display_create_queue(wlwin_display());
        p->next = posts; posts = p;
    }
    pthread_mutex_unlock(&mu);
    p->cur = NULL;
    for (int32_t tries = 0; tries < 20 && !p->cur; tries++) {   // the compositor holds one or two
        dispatch(p, tries ? 10 : 0);
        for (int32_t i = 0; i < 4 && !p->cur; i++) {
            struct pbuf *b = &p->bufs[i];
            if (b->busy) continue;
            if (b->w != w || b->h != h) { pbuf_free(b); if (!pbuf_alloc(p, b, w, h)) return NULL; }
            p->cur = b;
        }
    }
    return p->cur ? p->cur->px : NULL;
}
API void wlwin_post_commit(struct wl_surface *s) {
    pthread_mutex_lock(&mu);
    struct post *p = find(s);
    pthread_mutex_unlock(&mu);
    if (!p || !p->cur) return;
    struct pbuf *b = p->cur;
    uint8_t rgba;
    wlwin_shm(&rgba);
    for (size_t i = 0; !rgba && i < (size_t)b->w * b->h; i++) b->px[i] = (b->px[i] & 0xff00ff00) | (b->px[i] & 0xff) << 16 | (b->px[i] >> 16 & 0xff);
    b->busy = 1;
    p->cur = NULL;
    wl_surface_attach(s, b->b, 0, 0);
    wl_surface_damage_buffer(s, 0, 0, b->w, b->h);
    wl_surface_commit(s);
    wegc_vsync_drawn(s);
    wl_display_flush(wlwin_display());
}
API void wlwin_post_end(struct wl_surface *s) {
    pthread_mutex_lock(&mu);
    struct post **pp = &posts, *p;
    while (*pp && (*pp)->s != s) pp = &(*pp)->next;
    if ((p = *pp)) *pp = p->next;
    pthread_mutex_unlock(&mu);
    if (!p) return;
    for (int32_t i = 0; i < 4; i++) pbuf_free(&p->bufs[i]);
    wl_event_queue_destroy(p->q);
    free(p);
}
