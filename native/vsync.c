// Vsync of the process: what SurfaceFlinger's event thread is to Android's DisplayEventReceiver (aosp/vendor/weg-c/composer).
// One thread, asleep unless somebody asked for a vsync. Ticks are on the grid of the display: phase and period from
// wp_presentation feedback of the process's own frames (without it: the mode's rate), so the timestamps are the display's, not
// those of a wake-up. No commit is made for a tick: wl_surface.frame and the feedback go with the next frame the app draws.
// A frame whose callback stays out for more than two intervals gates the ticks (a compositor that is slower, a window that is
// hidden): the next tick comes with the callback, or after a second as in SurfaceFlinger's EventThread ("in case the driver stalls").
// All Wayland objects of this file are on an event queue of their own, dispatched under mu.
#define _GNU_SOURCE
#include "vsync.h"
#include "wlcomp.h"
#include <poll.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/eventfd.h>
#include <sys/prctl.h>
#include <time.h>
#include <unistd.h>
#include "presentation-time-client-protocol.h"

#define API __attribute__((visibility("default")))
#define HEARTBEAT_NS 1000000000LL
#define KICK_NS 500000000LL
#define SWAP_WAIT_NS 100000000LL

struct surf {
    struct wl_surface *s, *w;                 // w: wrapper on our queue
    struct wl_callback *cb; struct wp_presentation_feedback *fb;
    uint8_t drawn; int64_t drawn_at, asked, paced;   // a frame was drawn since cb was asked for; the tick cb was asked for with
    struct surf *next;
};
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_t thread;
static uint8_t started, asked, resting, rate_changed;
static void (*tick_fn)(int64_t ts, int64_t period, int64_t expected);
static struct wl_display *dpy;
static struct wl_event_queue *queue;
static struct wp_presentation *pres;
static struct surf *surfs, *tick;             // tick: the surface that was drawn last (and is not hidden)
static int32_t wake_main = -1, efd = -1, latency = 1, divisor = 1;   // divisor: the uid's frame rate override (Scheduler::isVsyncValid)
static int64_t phase, period = 16666667, last_ts, kick_until;
static int32_t stats[3];

int64_t vsync_now(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000000000LL + t.tv_nsec;
}
#define now_ns vsync_now
static void wake(int32_t fd) { uint64_t one = 1; if (fd >= 0 && write(fd, &one, sizeof one) < 0) return; }
static int64_t grid_floor(int64_t t) { int64_t d = (t - phase) % period; return t - (d < 0 ? d + period : d); }

static void set_period(int64_t p) {
    if (p < 1000000 || p > 200000000) return;
    if (llabs(p - period) > period / 200) rate_changed = 1;   // the display's rate changed: Java reads it (Win.onOutput)
    period = p;
}

// ---- Wayland objects of the queue (mu is held) ----
static void frame_done(void *d, struct wl_callback *cb, uint32_t t) {
    (void)t;
    struct surf *x = d;
    wl_callback_destroy(cb);
    x->cb = NULL; x->drawn = 0;
}
static const struct wl_callback_listener frame_l = {frame_done};

static void fb_output(void *d, struct wp_presentation_feedback *f, struct wl_output *o) { (void)d; (void)f; (void)o; }
static void fb_presented(void *d, struct wp_presentation_feedback *f, uint32_t hi, uint32_t lo, uint32_t nsec, uint32_t refresh,
                         uint32_t seq_hi, uint32_t seq_lo, uint32_t flags) {
    (void)seq_hi; (void)seq_lo; (void)flags;
    struct surf *x = d;
    int64_t tv = (int64_t)(((uint64_t)hi << 32) | lo) * 1000000000LL + nsec, at = x->asked;
    wp_presentation_feedback_destroy(f);
    x->fb = NULL;
    stats[1]++;
    if (refresh) set_period(refresh);
    int64_t e = tv - grid_floor(tv + period / 2);   // -period/2 .. period/2
    if (llabs(e) > period / 4) phase = tv; else phase += e / 8;
    // how many intervals after its tick a frame is on the display
    if (x->drawn_at >= at && x->drawn_at - at < period) {
        int64_t n = (tv - at + period / 2) / period;
        latency = n < 1 ? 1 : n > 3 ? 3 : (int32_t)n;
    }
}
static void fb_discarded(void *d, struct wp_presentation_feedback *f) {
    wp_presentation_feedback_destroy(f);
    ((struct surf *)d)->fb = NULL;
}
static const struct wp_presentation_feedback_listener fb_l = {fb_output, fb_presented, fb_discarded};

static void ask_frame(struct surf *x, int64_t ts) {
    if (!x->cb) {
        x->cb = wl_surface_frame(x->w);
        wl_callback_add_listener(x->cb, &frame_l, x);
        x->drawn = 0; x->asked = ts;
    }
    if (pres && !x->fb && (stats[1] < 8 || stats[0] % 16 == 0)) {   // each is a wake-up of the main thread, too
        x->fb = wp_presentation_feedback(pres, x->s);
        wp_presentation_feedback_add_listener(x->fb, &fb_l, x);
    }
}

// what came for the queue; block_until: waits for it (or for wake_fd) until then
static void drain(int64_t block_until, int32_t wake_fd) {
    if (!dpy) return;
    // the composer's thread reads what comes for all queues (and reading together with it would wait for it)
    if (!block_until && wlcomp_reads()) { wl_display_dispatch_queue_pending(dpy, queue); return; }
    while (wl_display_prepare_read_queue(dpy, queue) != 0) wl_display_dispatch_queue_pending(dpy, queue);
    if (block_until) wl_display_flush(dpy);
    pthread_mutex_unlock(&mu);
    struct pollfd p[2] = {{wl_display_get_fd(dpy), POLLIN, 0}, {wake_fd, POLLIN, 0}};
    int64_t left = block_until ? block_until - now_ns() : 0;
    struct timespec t = {left > 0 ? left / 1000000000LL : 0, left > 0 ? left % 1000000000LL : 0};
    ppoll(p, block_until ? 2 : 1, &t, NULL);
    if (p[0].revents) {
        wl_display_read_events(dpy);
        // what this thread read for the main thread's queue does not show on the connection any more
        if (wl_display_prepare_read(dpy) == 0) wl_display_cancel_read(dpy); else wake(wake_main);
    } else wl_display_cancel_read(dpy);
    uint64_t n;
    if (block_until && wake_fd >= 0 && p[1].revents && read(wake_fd, &n, sizeof n) < 0) perror("vsync");
    pthread_mutex_lock(&mu);
    wl_display_dispatch_queue_pending(dpy, queue);
}

static uint8_t gated(int64_t now) {
    return tick && tick->cb && tick->drawn && now - tick->drawn_at > 2 * period && now > kick_until;
}

static void *loop(void *a) {
    (void)a;
    pthread_setname_np(pthread_self(), "vsync");
    prctl(PR_SET_TIMERSLACK, 1000);
    pthread_mutex_lock(&mu);
    for (;;) {
        while (!asked) {
            uint64_t n;
            pthread_mutex_unlock(&mu);
            if (read(efd, &n, sizeof n) < 0) perror("vsync");
            pthread_mutex_lock(&mu);
        }
        int64_t now = now_ns(), next = grid_floor(now) + period;
        if (next < last_ts + period / 2) next += period;   // the phase moved
        struct timespec t = {next / 1000000000LL, next % 1000000000LL};
        pthread_mutex_unlock(&mu);
        clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &t, NULL);
        pthread_mutex_lock(&mu);
        drain(0, -1);
        int64_t beat = last_ts + HEARTBEAT_NS;
        resting = 1;
        while (gated(now = now_ns()) && now < beat) drain(beat, efd);
        resting = 0;
        if (now >= beat && gated(now)) stats[2]++;
        int64_t ts = grid_floor(now);
        if (ts <= last_ts) ts = last_ts + 1;
        last_ts = ts;
        // a frame rate override of the uid: only the vsyncs in its phase (VSyncPredictor::isVSyncInPhase); the request stays
        if (divisor > 1 && llabs((ts - phase + period / 2) / period) % divisor != 0) continue;
        stats[0]++;
        asked = 0;
        if (tick) ask_frame(tick, ts);
        if (rate_changed) { rate_changed = 0; wake(wake_main); }
        int64_t p = period * divisor, expected = ts + latency * period;   // Scheduler::getVsyncPeriod(uid): the render period
        void (*fn)(int64_t, int64_t, int64_t) = tick_fn;
        pthread_mutex_unlock(&mu);
        fn(ts, p, expected);
        pthread_mutex_lock(&mu);
    }
    return NULL;
}

// the next vsync, once, to fn (the same for every call), on this file's thread
API void wegc_vsync_request(void (*fn)(int64_t ts, int64_t period, int64_t expected)) {
    pthread_mutex_lock(&mu);
    uint8_t was = asked;
    asked = 1; tick_fn = fn;
    if (!started) {
        started = 1;
        efd = eventfd(0, EFD_CLOEXEC);
        pthread_attr_t at;
        pthread_attr_init(&at);
        pthread_attr_setstacksize(&at, 256 * 1024);
        pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
        pthread_create(&thread, &at, loop, NULL);
        pthread_attr_destroy(&at);
    }
    pthread_mutex_unlock(&mu);
    if (!was) wake(efd);
}

static struct surf *find(struct wl_surface *s) {
    struct surf *x = surfs;
    while (x && x->s != s) x = x->next;
    if (x) return x;
    x = calloc(1, sizeof *x);
    x->s = s;
    x->w = wl_proxy_create_wrapper(s);
    wl_proxy_set_queue((struct wl_proxy *)x->w, queue);
    x->next = surfs; surfs = x;
    return x;
}

// before a frame of this surface is committed, with a swap interval (libwegc_gl: eglSwapBuffers): until the frame before is on
// the display. A hidden window's never is: the thread goes on after a while, as Android's does
API void wegc_vsync_pace(struct wl_surface *s, int32_t interval) {
    pthread_mutex_lock(&mu);
    if (queue) {
        struct surf *x = find(s);
        int64_t now = now_ns(), until = now + SWAP_WAIT_NS, due = x->paced + (interval - 1) * period + period / 2;
        if (interval > 1 && now < due) {
            struct timespec t = {due / 1000000000LL, due % 1000000000LL};
            pthread_mutex_unlock(&mu);
            clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &t, NULL);
            pthread_mutex_lock(&mu);
            x = find(s);
        }
        while (x->cb && x->drawn && now_ns() < until) { drain(until, -1); x = find(s); }
        x->paced = now_ns();
        ask_frame(x, last_ts);
    }
    pthread_mutex_unlock(&mu);
}

// a frame of this surface was committed (wlwin.c; libwegc_gl: eglSwapBuffers)
API void wegc_vsync_drawn(struct wl_surface *s) {
    pthread_mutex_lock(&mu);
    if (queue) {
        struct surf *x = find(s);
        if (!(x->cb && x->drawn)) {   // not one whose last frame is still out
            x->drawn = x->cb != NULL; x->drawn_at = now_ns();
            tick = x;
        } else if (!tick) tick = x;
    }
    pthread_mutex_unlock(&mu);
}

void vsync_forget(struct wl_surface *s) {
    pthread_mutex_lock(&mu);
    struct surf **p = &surfs, *x;
    while (*p && (*p)->s != s) p = &(*p)->next;
    if ((x = *p)) {
        *p = x->next;
        if (tick == x) tick = NULL;
        if (x->cb) wl_callback_destroy(x->cb);
        if (x->fb) wp_presentation_feedback_destroy(x->fb);
        wl_proxy_wrapper_destroy(x->w);
        free(x);
    }
    pthread_mutex_unlock(&mu);
}

void vsync_kick(void) {
    pthread_mutex_lock(&mu);
    kick_until = now_ns() + KICK_NS;
    uint8_t w = resting;
    pthread_mutex_unlock(&mu);
    if (w) wake(efd);
}

void vsync_open(struct wl_display *d, struct wp_presentation *p, int32_t wake_fd) {
    pthread_mutex_lock(&mu);
    dpy = d; wake_main = wake_fd;
    queue = wl_display_create_queue(d);
    if (p) { pres = wl_proxy_create_wrapper(p); wl_proxy_set_queue((struct wl_proxy *)pres, queue); }
    pthread_mutex_unlock(&mu);
}
void vsync_mode(int32_t mhz) {
    if (mhz <= 0) return;
    pthread_mutex_lock(&mu);
    period = 1000000000000LL / mhz;
    pthread_mutex_unlock(&mu);
}
int32_t vsync_refresh_mhz(void) {
    pthread_mutex_lock(&mu);
    int32_t r = (int32_t)((1000000000000LL + period / 2) / period);
    pthread_mutex_unlock(&mu);
    return r;
}
void vsync_divisor(int32_t n) {
    pthread_mutex_lock(&mu);
    divisor = n > 1 ? n : 1;
    pthread_mutex_unlock(&mu);
}

void vsync_stats(int32_t out[3]) {
    pthread_mutex_lock(&mu);
    for (int32_t i = 0; i < 3; i++) out[i] = stats[i];
    pthread_mutex_unlock(&mu);
}
