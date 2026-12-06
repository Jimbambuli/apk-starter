// Test input method of the tests (zwp_input_method_v1, the protocol KWin speaks to the input method it starts with
// --inputmethod; Maliit, plasma-keyboard and IBus/Fcitx use the same). Logs what the focused text field reports and,
// on the first activation, composes like an input method: preedit "ü", preedit "üb", commit "über".
// Log file: $TESTIM_LOG (default stderr).
#define _GNU_SOURCE
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/timerfd.h>
#include <time.h>
#include <unistd.h>
#include <wayland-client.h>
#include "input-method-unstable-v1-client-protocol.h"

static FILE *lg;
static struct zwp_input_method_v1 *im;
static struct zwp_input_method_context_v1 *ctx;
static uint32_t serial, activations;
static int32_t step = -1, tfd;

static double now_ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1e3 + t.tv_nsec / 1e6; }
#define LOG(...) do { fprintf(lg, "testim %.1f ", now_ms()); fprintf(lg, __VA_ARGS__); fputc('\n', lg); fflush(lg); } while (0)

static void arm(int32_t ms) { struct itimerspec it = {{0, 0}, {ms / 1000, (ms % 1000) * 1000000L}}; timerfd_settime(tfd, 0, &it, NULL); }

static void c_surrounding(void *d, struct zwp_input_method_context_v1 *c, const char *text, uint32_t cursor, uint32_t anchor) {
    (void)d; (void)c; LOG("surrounding_text \"%s\" cursor=%u anchor=%u", text, cursor, anchor);
}
static void c_reset(void *d, struct zwp_input_method_context_v1 *c) { (void)d; (void)c; LOG("reset"); }
static void c_content_type(void *d, struct zwp_input_method_context_v1 *c, uint32_t hint, uint32_t purpose) {
    (void)d; (void)c; LOG("content_type hint=0x%x purpose=%u", hint, purpose);
}
static void c_invoke(void *d, struct zwp_input_method_context_v1 *c, uint32_t b, uint32_t i) { (void)d; (void)c; LOG("invoke_action %u %u", b, i); }
static void c_commit_state(void *d, struct zwp_input_method_context_v1 *c, uint32_t s) {
    (void)d; (void)c; serial = s; LOG("commit_state serial=%u", s);
    if (activations == 1 && step < 0) { step = 0; arm(400); }
}
static void c_lang(void *d, struct zwp_input_method_context_v1 *c, const char *l) { (void)d; (void)c; LOG("preferred_language %s", l); }
static const struct zwp_input_method_context_v1_listener ctx_l = {c_surrounding, c_reset, c_content_type, c_invoke, c_commit_state, c_lang};

static void im_activate(void *d, struct zwp_input_method_v1 *m, struct zwp_input_method_context_v1 *c) {
    (void)d; (void)m;
    if (ctx) zwp_input_method_context_v1_destroy(ctx);
    ctx = c; activations++;
    zwp_input_method_context_v1_add_listener(c, &ctx_l, NULL);
    LOG("activate #%u", activations);
}
static void im_deactivate(void *d, struct zwp_input_method_v1 *m, struct zwp_input_method_context_v1 *c) {
    (void)d; (void)m; LOG("deactivate");
    if (c == ctx) ctx = NULL;
    zwp_input_method_context_v1_destroy(c);
}
static const struct zwp_input_method_v1_listener im_l = {im_activate, im_deactivate};

static void reg_global(void *d, struct wl_registry *r, uint32_t name, const char *ifc, uint32_t v) {
    (void)d; (void)v;
    if (!strcmp(ifc, "zwp_input_method_v1")) { im = wl_registry_bind(r, name, &zwp_input_method_v1_interface, 1); zwp_input_method_v1_add_listener(im, &im_l, NULL); }
}
static void reg_remove(void *d, struct wl_registry *r, uint32_t n) { (void)d; (void)r; (void)n; }
static const struct wl_registry_listener reg_l = {reg_global, reg_remove};

static void run_step(void) {
    static const char *pre[] = {"\xc3\xbc", "\xc3\xbc" "b"};
    if (!ctx) return;
    if (step < 2) {
        zwp_input_method_context_v1_preedit_cursor(ctx, (int32_t)strlen(pre[step]));
        zwp_input_method_context_v1_preedit_string(ctx, serial, pre[step], pre[step]);
        LOG("sent preedit \"%s\"", pre[step]);
        step++; arm(400);
    } else if (step == 2) {
        // clear the preedit first: KWin otherwise commits the last preedit's commit text again on the next reset
        zwp_input_method_context_v1_preedit_string(ctx, serial, "", "");
        zwp_input_method_context_v1_commit_string(ctx, serial, "\xc3\xbc" "ber");
        LOG("sent commit \"\xc3\xbc" "ber\"");
        step++;
    }
}

int main(void) {
    const char *lp = getenv("TESTIM_LOG");
    lg = lp ? fopen(lp, "a") : stderr;
    if (!lg) lg = stderr;
    struct wl_display *dpy = wl_display_connect(NULL); // KWin passes WAYLAND_SOCKET
    if (!dpy) { LOG("no display"); return 1; }
    wl_registry_add_listener(wl_display_get_registry(dpy), &reg_l, NULL);
    wl_display_roundtrip(dpy);
    LOG("started, zwp_input_method_v1 %s", im ? "bound" : "NOT offered");
    if (!im) return 2;
    tfd = timerfd_create(CLOCK_MONOTONIC, TFD_CLOEXEC);
    struct pollfd p[2] = {{wl_display_get_fd(dpy), POLLIN, 0}, {tfd, POLLIN, 0}};
    for (;;) {
        wl_display_flush(dpy);
        if (poll(p, 2, -1) < 0) break;
        if (p[0].revents & POLLIN) { if (wl_display_dispatch(dpy) < 0) break; }
        if (p[0].revents & (POLLHUP | POLLERR)) break;
        if (p[1].revents & POLLIN) { uint64_t x; if (read(tfd, &x, sizeof x) > 0) run_step(); }
    }
    LOG("display gone");
    return 0;
}
