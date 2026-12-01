// Weg C window layer, native side: a Wayland client inside the app process (libwayland-client, no GTK/Qt).
// One connection, many surfaces: every Android window gets a Wayland role chosen by the Java side (probe.WindowLayer):
//   xdg_toplevel (activity/task), xdg_popup (panels, menus: sub-windows), wl_subsurface (in-window layers: activity
//   dialogs and their dim/modal layer). Buffers: wl_shm (CPU copy of the hwui frame, nPresent); the interface is
//   "present(window, pixels, size, logical size)" so a dmabuf path can replace the copy later.
// - toplevel: title, app-id, xdg-decoration (server-side requested), wp_fractional_scale_v1 + wp_viewporter
// - android.view.DisplayEventReceiver natives: Choreographer's vsync = wl_surface.frame callbacks of the window that
//   presented last (fallback timer when no callback comes, e.g. nothing mapped)
// - input: wl_pointer / wl_keyboard with the window id; desktop keymap (xkbcommon) as table for an Android
//   KeyCharacterMap; zwp_text_input_v3; wl_data_device (clipboard); zwp_primary_selection_v1 (middle click)
// - default natives (nRegisterDefaults): classes the host libandroid_runtime does not register (no SurfaceFlinger,
//   no InputFlinger): SurfaceControl, BLASTBufferQueue, InputChannel, ... answer 0/null; a few call into Java.
// Everything runs on the main thread: the epoll fd returned by nOpen is watched by the main Looper.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <stdint.h>
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/mman.h>
#include <sys/timerfd.h>
#include <time.h>
#include <unistd.h>
#include <wayland-client.h>
#include <xkbcommon/xkbcommon.h>
#include "xdg-shell-client-protocol.h"
#include "text-input-unstable-v3-client-protocol.h"
#include "xdg-decoration-unstable-v1-client-protocol.h"
#include "fractional-scale-v1-client-protocol.h"
#include "viewporter-client-protocol.h"
#include "primary-selection-unstable-v1-client-protocol.h"
#include "xdg-foreign-unstable-v2-client-protocol.h"
#include "xdg-activation-v1-client-protocol.h"
#include "xdg-dialog-v1-client-protocol.h"

static struct wl_display *dpy;
static struct wl_compositor *comp;
static struct wl_subcompositor *subcomp;
static struct wl_shm *shm;
static struct xdg_wm_base *wm;
static struct wl_seat *seat;
static struct wl_output *output;
static struct wl_pointer *pointer;
static struct wl_keyboard *keyboard;
static struct zxdg_decoration_manager_v1 *decoman;
static struct wp_fractional_scale_manager_v1 *fsman;
static struct wp_viewporter *vpman;
static struct xdg_activation_v1 *activation;   // an app started again: its window to the front
static struct zxdg_exporter_v2 *exporter; static struct zxdg_importer_v2 *importer;   // xdg-foreign (dialogs of other app processes)
static struct xdg_wm_dialog_v1 *dialogman;   // xdg-dialog: such a child is modal
static int32_t refresh_mhz = 60000, out_w, out_h, out_scale = 1, out_transform;
static int32_t ep = -1, tfd = -1;

struct buf { struct wl_buffer *b; uint8_t *px; int32_t w, h, size; uint8_t busy, dead; };
enum { ROLE_TOPLEVEL = 1, ROLE_POPUP = 2, ROLE_SUB = 3 };
struct win {
    int32_t id; uint8_t role, mapped, configured;
    struct wl_surface *s; struct xdg_surface *xs; struct xdg_toplevel *tl; struct xdg_popup *pp; struct wl_subsurface *sub;
    struct zxdg_toplevel_decoration_v1 *deco; struct wp_fractional_scale_v1 *fs; struct wp_viewport *vp;
    struct zxdg_exported_v2 *exported; char *handle; struct zxdg_imported_v2 *parent; // xdg-foreign: own handle, foreign parent
    struct xdg_dialog_v1 *dialog;                                                       // modal child of that parent
    struct buf bufs[2];
    int32_t cfg_w, cfg_h, cfg_states, deco_mode;
    int32_t vp_w, vp_h; uint8_t kept; // GPU path: viewport size set; role objects gone, wl_surface kept (nUnmap)
    int32_t geo_w, geo_h;             // window geometry set
    int32_t src[4]; uint8_t nocrop;   // SurfaceView content: part shown (viewport source, w 0: all); a Vulkan swapchain sizes its buffers itself
    struct win *next;
};
static struct win *wins, *tick_win, *ptr_win;

static JNIEnv *cur_env; // valid during nDispatch / calls from Java (main thread)
static jclass winClass;
static jmethodID midPointer, midKey, midFocus, midFrameDone, midKeymap, midTextInput, midSelection, midPrimary;
static jmethodID midConfigure, midClose, midScale, midPopupConf, midPopupDone, midOutput;
static int opened;   // nOpen is through: later output events are changes
static uint32_t last_serial; // newest input serial (selections and popup grabs need one)

static struct win *find_win(int32_t id) { for (struct win *w = wins; w; w = w->next) if (w->id == id) return w; return NULL; }
static int32_t surf_id(struct wl_surface *s) { struct win *w = s ? wl_surface_get_user_data(s) : NULL; return w ? w->id : -1; }
static void jcheck(void) { if ((*cur_env)->ExceptionCheck(cur_env)) { (*cur_env)->ExceptionDescribe(cur_env); (*cur_env)->ExceptionClear(cur_env); } }
static int64_t now_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000000000LL + t.tv_nsec;
}

// ---- DisplayEventReceiver (Choreographer vsync source) ----
struct receiver { jobject recvWeak, dataWeak; uint8_t pending; };
static struct receiver *receivers[4];
static int32_t nreceivers;
static uint8_t cb_outstanding;
static int32_t vsync_count, vsync_by_cb, vsync_by_timer;
static jmethodID midDispatchVsync, midWeakGet;
static jfieldID fPrefIdx, fTlLen, fInterval, fQueued, fTimelines, fVsyncId, fExpected, fDeadline;

static int32_t timer_intervals = 2; // fallback after this many refresh intervals without a frame callback
static void arm_timer(void) {
    struct itimerspec it = {{0, 0}, {0, timer_intervals * 1000000000LL * 1000 / refresh_mhz}};
    timerfd_settime(tfd, 0, &it, NULL);
}

static void dispatch_vsync(JNIEnv *env, uint8_t by_cb) {
    int64_t ts = now_ns(), interval = 1000000000LL * 1000 / refresh_mhz;
    for (int32_t i = 0; i < nreceivers; i++) {
        struct receiver *r = receivers[i];
        if (!r->pending) continue;
        r->pending = 0;
        jobject recv = (*env)->CallObjectMethod(env, r->recvWeak, midWeakGet);
        jobject data = (*env)->CallObjectMethod(env, r->dataWeak, midWeakGet);
        if (!recv || !data) continue;
        vsync_count++;
        if (vsync_count <= 3) fprintf(stderr, "wlwin: vsync %d (%s)\n", vsync_count, by_cb ? "frame callback" : "timer");
        if (by_cb) vsync_by_cb++; else vsync_by_timer++;
        // as NativeDisplayEventReceiver::dispatchVsync: fill the VsyncEventData object, then dispatchVsync(JJI)
        (*env)->SetIntField(env, data, fPrefIdx, 0);
        (*env)->SetIntField(env, data, fTlLen, 1);
        (*env)->SetLongField(env, data, fInterval, interval);
        (*env)->SetIntField(env, data, fQueued, 0);
        jobjectArray tls = (*env)->GetObjectField(env, data, fTimelines);
        jobject tl = (*env)->GetObjectArrayElement(env, tls, 0);
        (*env)->SetLongField(env, tl, fVsyncId, vsync_count);
        (*env)->SetLongField(env, tl, fExpected, ts + interval);
        (*env)->SetLongField(env, tl, fDeadline, ts + interval);
        (*env)->CallVoidMethod(env, recv, midDispatchVsync, (jlong)ts, (jlong)0, (jint)vsync_count);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionDescribe(env); (*env)->ExceptionClear(env); }
        (*env)->DeleteLocalRef(env, tl); (*env)->DeleteLocalRef(env, tls);
        (*env)->DeleteLocalRef(env, recv); (*env)->DeleteLocalRef(env, data);
    }
}

static void frame_done(void *d, struct wl_callback *cb, uint32_t t) {
    (void)d; (void)t;
    wl_callback_destroy(cb);
    cb_outstanding = 0;
    struct itimerspec off = {{0, 0}, {0, 0}};
    timerfd_settime(tfd, 0, &off, NULL);
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midFrameDone, (jlong)now_ns());
    dispatch_vsync(cur_env, 1);
}
static const struct wl_callback_listener frame_l = {frame_done};

// request the next compositor tick: a frame callback on the next commit (empty commit if nothing is drawn)
// the frame callback goes on the window that presented last (tick_win); without one only the timer runs
static void request_tick(uint8_t commit) {
    if (cb_outstanding) return;
    cb_outstanding = 1;
    if (tick_win && tick_win->mapped) {
        wl_callback_add_listener(wl_surface_frame(tick_win->s), &frame_l, NULL);
        if (commit) wl_surface_commit(tick_win->s);
    }
    arm_timer();
    if (dpy) wl_display_flush(dpy);
}

static jlong dInit(JNIEnv *env, jclass c, jobject recvWeak, jobject dataWeak, jobject mq, jint src, jint reg, jlong layer) {
    (void)c; (void)mq; (void)src; (void)reg; (void)layer;
    if (nreceivers == 4) return 0;
    struct receiver *r = calloc(1, sizeof *r);
    r->recvWeak = (*env)->NewGlobalRef(env, recvWeak);
    r->dataWeak = (*env)->NewGlobalRef(env, dataWeak);
    receivers[nreceivers++] = r;
    return (jlong)(intptr_t)r;
}
static void dFree(void *p) { (void)p; } // receivers live for the process (probe)
static jlong dFinalizer(JNIEnv *env, jclass c) { (void)env; (void)c; return (jlong)(intptr_t)&dFree; }
static void dSchedule(JNIEnv *env, jclass c, jlong ptr) {
    (void)env; (void)c;
    struct receiver *r = (struct receiver *)(intptr_t)ptr;
    r->pending = 1;
    if (tfd >= 0) request_tick(1);
}
static jlong scFinalizer(JNIEnv *env, jclass c) { (void)env; (void)c; return (jlong)(intptr_t)&dFree; }
// android.os.PerfettoTrace (MessageQueue touches it on every enqueue): perfetto SDK natives are not in the host
// libandroid_runtime; stand-ins = tracing off (as the Trace stand-ins in libprobe_a3_rt), categories never enabled.
static jlong ptCatInit(JNIEnv *e, jclass c, jstring n, jstring t, jstring s) { (void)e; (void)c; (void)n; (void)t; (void)s; return 1; }
static void ptLong(JNIEnv *e, jclass c, jlong p) { (void)e; (void)c; (void)p; }
static jboolean ptFalse(JNIEnv *e, jclass c, jlong p) { (void)e; (void)c; (void)p; return JNI_FALSE; }
static jlong ptZeroL(JNIEnv *e, jclass c, jlong p) { (void)e; (void)c; (void)p; return 0; }
static jlong ptZero(JNIEnv *e, jclass c) { (void)e; (void)c; return 0; }
static void ptTrigger(JNIEnv *e, jclass c, jstring n, jint t) { (void)e; (void)c; (void)n; (void)t; }
static void ptRegister(JNIEnv *e, jclass c, jboolean b) { (void)e; (void)c; (void)b; }
static jlong ptStart(JNIEnv *e, jclass c, jboolean b, jbyteArray a) { (void)e; (void)c; (void)b; (void)a; return 0; }
static jbyteArray ptStop(JNIEnv *e, jclass c, jlong p) { (void)e; (void)c; (void)p; return NULL; }
// android.tracing.perfetto.DataSource/Producer (IME tracing, ProtoLog): same, no perfetto -> never an active instance
static void tpInit(JNIEnv *e, jclass c, jint a, jint b) { (void)e; (void)c; (void)a; (void)b; }
static void tpRegister(JNIEnv *e, jclass c, jlong p, jint a, jboolean x, jboolean y, jboolean z) { (void)e; (void)c; (void)p; (void)a; (void)x; (void)y; (void)z; }
static jlong tpCreate(JNIEnv *e, jclass c, jobject t, jstring n) { (void)e; (void)c; (void)t; (void)n; return 1; }
static jobject tpInstance(JNIEnv *e, jclass c, jlong p, jint i) { (void)e; (void)c; (void)p; (void)i; return NULL; }
static void tpInstanceVoid(JNIEnv *e, jclass c, jlong p, jint i) { (void)e; (void)c; (void)p; (void)i; }
static jboolean tpCrFalse(jlong p) { (void)p; return JNI_FALSE; }  // @CriticalNative
static void tpCrVoid(jlong p) { (void)p; }                         // @CriticalNative
static jint tpCrZero(jlong p) { (void)p; return 0; }               // @CriticalNative
static void tpWrite(JNIEnv *e, jclass c, jlong p, jobjectArray a) { (void)e; (void)c; (void)p; (void)a; }
static jobject dLatest(JNIEnv *env, jclass c, jlong ptr) { (void)env; (void)c; (void)ptr; return NULL; }

// ---- registry, xdg, output ----
static void wm_ping(void *d, struct xdg_wm_base *b, uint32_t s) { (void)d; xdg_wm_base_pong(b, s); }
static const struct xdg_wm_base_listener wm_l = {wm_ping};
static uint8_t shm_rgba;   // the compositor takes RGBA bytes (not one of the two formats every one takes)
static void shm_format(void *d, struct wl_shm *s, uint32_t f) { (void)d; (void)s; if (f == WL_SHM_FORMAT_ABGR8888) shm_rgba = 1; }
static const struct wl_shm_listener shm_l = {shm_format};
static void out_geom(void *d, struct wl_output *o, int32_t x, int32_t y, int32_t pw, int32_t ph, int32_t sp, const char *mk, const char *md, int32_t tr) {
    (void)d; (void)o; (void)x; (void)y; (void)pw; (void)ph; (void)sp; (void)mk; (void)md; out_transform = tr;
}
static void out_mode(void *d, struct wl_output *o, uint32_t fl, int32_t w, int32_t h, int32_t r) {
    (void)d; (void)o;
    if (fl & WL_OUTPUT_MODE_CURRENT) { out_w = w; out_h = h; if (r > 0) refresh_mhz = r; }
}
static void out_done(void *d, struct wl_output *o) {   // all properties of a change are there (after nOpen's: the display changed)
    (void)d; (void)o;
    if (opened) { (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midOutput); jcheck(); }
}
static void out_scalef(void *d, struct wl_output *o, int32_t s) { (void)d; (void)o; out_scale = s; }
static const struct wl_output_listener out_l = {out_geom, out_mode, out_done, out_scalef};

// ---- pointer: events carry the id of the window under the pointer (surface-local logical coordinates) ----
static void call_pointer(int32_t type, wl_fixed_t x, wl_fixed_t y, int32_t arg) {
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midPointer, (jint)(ptr_win ? ptr_win->id : -1), type,
                                     (jfloat)wl_fixed_to_double(x), (jfloat)wl_fixed_to_double(y), arg, (jlong)now_ns());
    jcheck();
}
static wl_fixed_t px_, py_;
static void p_enter(void *d, struct wl_pointer *p, uint32_t serial, struct wl_surface *s, wl_fixed_t x, wl_fixed_t y) {
    (void)d; px_ = x; py_ = y;
    ptr_win = s ? wl_surface_get_user_data(s) : NULL;
    wl_pointer_set_cursor(p, serial, NULL, 0, 0);
    call_pointer(0, x, y, 0);
}
static void p_leave(void *d, struct wl_pointer *p, uint32_t serial, struct wl_surface *s) {
    (void)d; (void)p; (void)serial; (void)s; call_pointer(1, px_, py_, 0); ptr_win = NULL;
}
static void p_motion(void *d, struct wl_pointer *p, uint32_t t, wl_fixed_t x, wl_fixed_t y) {
    (void)d; (void)p; (void)t; px_ = x; py_ = y; call_pointer(2, x, y, 0);
}
static void p_button(void *d, struct wl_pointer *p, uint32_t serial, uint32_t t, uint32_t b, uint32_t st) {
    (void)d; (void)p; (void)t; last_serial = serial; call_pointer(st ? 3 : 4, px_, py_, (int32_t)b);
}
static void p_axis(void *d, struct wl_pointer *p, uint32_t t, uint32_t axis, wl_fixed_t v) {
    (void)d; (void)p; (void)t;
    if (axis == WL_POINTER_AXIS_VERTICAL_SCROLL) call_pointer(5, px_, py_, (int32_t)(wl_fixed_to_double(v) * 100));
}
static void p_frame(void *d, struct wl_pointer *p) { (void)d; (void)p; }
static void p_axis_source(void *d, struct wl_pointer *p, uint32_t s) { (void)d; (void)p; (void)s; }
static void p_axis_stop(void *d, struct wl_pointer *p, uint32_t t, uint32_t a) { (void)d; (void)p; (void)t; (void)a; }
static void p_axis_discrete(void *d, struct wl_pointer *p, uint32_t a, int32_t v) { (void)d; (void)p; (void)a; (void)v; }
static const struct wl_pointer_listener ptr_l = {p_enter, p_leave, p_motion, p_button, p_axis, p_frame, p_axis_source, p_axis_stop, p_axis_discrete};

// ---- keymap: the compositor's xkb keymap; Java turns nKeymapTable() into an Android KeyCharacterMap ----
static struct xkb_context *xkbctx;
static struct xkb_keymap *xkbmap;
static void k_keymap(void *d, struct wl_keyboard *k, uint32_t f, int32_t fd, uint32_t sz) {
    (void)d; (void)k;
    if (f == WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1) {
        char *m = mmap(NULL, sz, PROT_READ, MAP_PRIVATE, fd, 0);
        if (m != MAP_FAILED) {
            if (!xkbctx) xkbctx = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
            struct xkb_keymap *km = xkb_keymap_new_from_string(xkbctx, m, XKB_KEYMAP_FORMAT_TEXT_V1, XKB_KEYMAP_COMPILE_NO_FLAGS);
            munmap(m, sz);
            if (km) {
                if (xkbmap) xkb_keymap_unref(xkbmap);
                xkbmap = km;
                fprintf(stderr, "wlwin: xkb keymap %u bytes, layout 0 \"%s\"\n", sz, xkb_keymap_layout_get_name(km, 0));
                (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midKeymap); jcheck();
            }
        }
    }
    close(fd);
}
// keysym -> the character an Android .kcm writes for it: dead keys as the combining accent (KeyCharacterMap maps
// U+0300.. to COMBINING_ACCENT), Return/Tab as in Generic.kcm, no control characters, BMP only (kcm chars are 16 bit)
static int32_t ks_char(xkb_keysym_t ks) {
    switch (ks) {
        case XKB_KEY_dead_grave: return 0x300; case XKB_KEY_dead_acute: return 0x301;
        case XKB_KEY_dead_circumflex: return 0x302; case XKB_KEY_dead_tilde: return 0x303;
        case XKB_KEY_dead_macron: return 0x304; case XKB_KEY_dead_breve: return 0x306;
        case XKB_KEY_dead_abovedot: return 0x307; case XKB_KEY_dead_diaeresis: return 0x308;
        case XKB_KEY_dead_abovering: return 0x30a; case XKB_KEY_dead_doubleacute: return 0x30b;
        case XKB_KEY_dead_caron: return 0x30c; case XKB_KEY_dead_cedilla: return 0x327;
        case XKB_KEY_dead_ogonek: return 0x328;
        case XKB_KEY_Return: case XKB_KEY_KP_Enter: return '\n';
        case XKB_KEY_Tab: return '\t';
    }
    uint32_t u = xkb_keysym_to_utf32(ks);
    return u < 0x20 || u == 0x7f || u > 0xffff ? 0 : (int32_t)u;
}
// per evdev code 0..255, 7 ints: characters for base, shift, capslock, shift+capslock, ralt (level 3), shift+ralt,
// then the key's role: 'a'..'z' = level-1 keysym is that letter, -1 = ISO_Level3_Shift (AltGr), 0 = other. Layout 0.
static jintArray nKeymapTable(JNIEnv *env, jclass c) {
    (void)c;
    if (!xkbmap) return NULL;
    xkb_mod_mask_t sh = 1u << xkb_keymap_mod_get_index(xkbmap, XKB_MOD_NAME_SHIFT);
    xkb_mod_mask_t lk = 1u << xkb_keymap_mod_get_index(xkbmap, XKB_MOD_NAME_CAPS);
    xkb_mod_mask_t l3 = 1u << xkb_keymap_mod_get_index(xkbmap, "Mod5"); // where ISO_Level3_Shift sits in the xkb rules
    const xkb_mod_mask_t dep[6] = {0, sh, 0, sh, l3, sh | l3}, lck[6] = {0, 0, lk, lk, 0, 0};
    static jint t[256 * 7];
    struct xkb_state *st = xkb_state_new(xkbmap);
    for (int32_t s = 0; s < 6; s++) {
        xkb_state_update_mask(st, dep[s], 0, lck[s], 0, 0, 0);
        for (int32_t e = 0; e < 256; e++) t[e * 7 + s] = ks_char(xkb_state_key_get_one_sym(st, e + 8));
    }
    xkb_state_unref(st);
    for (int32_t e = 0; e < 256; e++) {
        const xkb_keysym_t *syms;
        int32_t n = xkb_keymap_key_get_syms_by_level(xkbmap, e + 8, 0, 0, &syms);
        xkb_keysym_t k = n > 0 ? xkb_keysym_to_lower(syms[0]) : 0;
        t[e * 7 + 6] = k >= XKB_KEY_a && k <= XKB_KEY_z ? (int32_t)k : k == XKB_KEY_ISO_Level3_Shift ? -1 : 0;
    }
    jintArray a = (*env)->NewIntArray(env, 256 * 7);
    (*env)->SetIntArrayRegion(env, a, 0, 256 * 7, t);
    return a;
}
static void k_enter(void *d, struct wl_keyboard *k, uint32_t s, struct wl_surface *sf, struct wl_array *keys) {
    (void)d; (void)k; (void)keys; last_serial = s;
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midFocus, (jint)surf_id(sf), JNI_TRUE); jcheck();
}
static void k_leave(void *d, struct wl_keyboard *k, uint32_t s, struct wl_surface *sf) {
    (void)d; (void)k; (void)s;
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midFocus, (jint)surf_id(sf), JNI_FALSE); jcheck();
}
static void k_key(void *d, struct wl_keyboard *k, uint32_t s, uint32_t t, uint32_t key, uint32_t st) {
    (void)d; (void)k; (void)t;
    last_serial = s;
    // evdev key code; Java maps it with Generic.kl + the keymap-derived KeyCharacterMap
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midKey, (jint)key, (jint)st, (jlong)now_ns()); jcheck();
}
static void k_mods(void *d, struct wl_keyboard *k, uint32_t s, uint32_t a, uint32_t b, uint32_t c, uint32_t g) {
    (void)d; (void)k; (void)s; (void)a; (void)b; (void)c; (void)g;
}
static void k_repeat(void *d, struct wl_keyboard *k, int32_t r, int32_t dl) { (void)d; (void)k; (void)r; (void)dl; }
static const struct wl_keyboard_listener kbd_l = {k_keymap, k_enter, k_leave, k_key, k_mods, k_repeat};


// ---- zwp_text_input_v3: Java (WlIme, the IME side of InputMethodManager) enables it for the served editor ----
static struct zwp_text_input_manager_v3 *tim;
static struct zwp_text_input_v3 *ti;
static uint8_t ti_entered;
static uint32_t ti_commits;
static char *ti_preedit, *ti_commit;
static int32_t ti_pb, ti_pe;
static uint32_t ti_del_before, ti_del_after;
struct ti_state { int32_t mode, hint, purpose, cursor, anchor, x, y, w, h; char *text; };
static struct ti_state ti_want; // last state Java asked for (mode 1 = enabled, 0 = disabled)

static void ti_send(uint8_t enable) {
    if (!ti || !ti_entered) return;
    if (!ti_want.mode) { zwp_text_input_v3_disable(ti); zwp_text_input_v3_commit(ti); ti_commits++; wl_display_flush(dpy); return; }
    if (enable) zwp_text_input_v3_enable(ti);
    zwp_text_input_v3_set_content_type(ti, ti_want.hint, ti_want.purpose);
    zwp_text_input_v3_set_surrounding_text(ti, ti_want.text ? ti_want.text : "", ti_want.cursor, ti_want.anchor);
    zwp_text_input_v3_set_text_change_cause(ti, enable ? ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_OTHER : ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_INPUT_METHOD);
    zwp_text_input_v3_set_cursor_rectangle(ti, ti_want.x, ti_want.y, ti_want.w, ti_want.h);
    zwp_text_input_v3_commit(ti);
    ti_commits++;
    wl_display_flush(dpy);
}
// mode: 1 enable (new editor), 2 state update (surrounding text/cursor after a change), 0 disable
static void nTextInput(JNIEnv *env, jclass c, jint mode, jint hint, jint purpose, jstring text, jint cursor, jint anchor,
                       jint x, jint y, jint w, jint h) {
    (void)c;
    free(ti_want.text); ti_want.text = NULL;
    if (text) { const char *u = (*env)->GetStringUTFChars(env, text, NULL); ti_want.text = strdup(u); (*env)->ReleaseStringUTFChars(env, text, u); }
    ti_want.mode = mode ? 1 : 0; ti_want.hint = hint; ti_want.purpose = purpose; ti_want.cursor = cursor; ti_want.anchor = anchor;
    ti_want.x = x; ti_want.y = y; ti_want.w = w; ti_want.h = h;
    ti_send(mode == 1);
}
static void ti_enter(void *d, struct zwp_text_input_v3 *t, struct wl_surface *s) { (void)d; (void)t; (void)s; ti_entered = 1; if (ti_want.mode) ti_send(1); }
static void ti_leave(void *d, struct zwp_text_input_v3 *t, struct wl_surface *s) { (void)d; (void)t; (void)s; ti_entered = 0; } // requests are ignored until the next enter
static void ti_preedit_ev(void *d, struct zwp_text_input_v3 *t, const char *text, int32_t b, int32_t e) {
    (void)d; (void)t; free(ti_preedit); ti_preedit = text ? strdup(text) : NULL; ti_pb = b; ti_pe = e;
}
static void ti_commit_ev(void *d, struct zwp_text_input_v3 *t, const char *text) { (void)d; (void)t; free(ti_commit); ti_commit = text ? strdup(text) : NULL; }
static void ti_delete_ev(void *d, struct zwp_text_input_v3 *t, uint32_t before, uint32_t after) { (void)d; (void)t; ti_del_before = before; ti_del_after = after; }
static jstring jstr(const char *s) { return s ? (*cur_env)->NewStringUTF(cur_env, s) : NULL; }
static void ti_done(void *d, struct zwp_text_input_v3 *t, uint32_t serial) {
    (void)d; (void)t;
    jstring p = jstr(ti_preedit), cm = jstr(ti_commit);
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midTextInput, p, ti_pb, ti_pe, cm, (jint)ti_del_before, (jint)ti_del_after,
                                     (jint)serial, (jint)ti_commits, (jlong)now_ns());
    if ((*cur_env)->ExceptionCheck(cur_env)) { (*cur_env)->ExceptionDescribe(cur_env); (*cur_env)->ExceptionClear(cur_env); }
    if (p) (*cur_env)->DeleteLocalRef(cur_env, p);
    if (cm) (*cur_env)->DeleteLocalRef(cur_env, cm);
    free(ti_preedit); free(ti_commit); ti_preedit = ti_commit = NULL; ti_pb = ti_pe = 0; ti_del_before = ti_del_after = 0;
}
static const struct zwp_text_input_v3_listener ti_l = {ti_enter, ti_leave, ti_preedit_ev, ti_commit_ev, ti_delete_ev, ti_done};

// ---- wl_data_device: the Wayland selection behind Android's ClipboardManager (IClipboard stand-in in Java) ----
static struct wl_data_device_manager *ddm;
static struct wl_data_device *dd;
static struct wl_data_offer *sel_offer;   // current selection offered to us (NULL = none)
static const char *sel_mime;              // best text MIME type of sel_offer
static struct wl_data_source *own_src;    // our source while we own the selection
static char *own_text;
static const char *TEXT_MIMES[] = {"text/plain;charset=utf-8", "text/plain", "UTF8_STRING", "TEXT", "STRING"};

static void off_offer(void *d, struct wl_data_offer *o, const char *mime) {
    (void)d;
    for (int32_t i = 0; i < 5; i++) {
        if (strcmp(mime, TEXT_MIMES[i])) continue;
        const char *cur = wl_data_offer_get_user_data(o);
        int32_t ci = 5;
        for (int32_t j = 0; cur && j < 5; j++) if (cur == TEXT_MIMES[j]) ci = j;
        if (i < ci) wl_data_offer_set_user_data(o, (void *)TEXT_MIMES[i]);
    }
}
static void off_actions(void *d, struct wl_data_offer *o, uint32_t a) { (void)d; (void)o; (void)a; }
static void off_action(void *d, struct wl_data_offer *o, uint32_t a) { (void)d; (void)o; (void)a; }
static const struct wl_data_offer_listener off_l = {off_offer, off_actions, off_action};
static void dd_data_offer(void *d, struct wl_data_device *dev, struct wl_data_offer *o) {
    (void)d; (void)dev; wl_data_offer_set_user_data(o, NULL); wl_data_offer_add_listener(o, &off_l, NULL);
}
static void dd_enter(void *d, struct wl_data_device *dev, uint32_t s, struct wl_surface *sf, wl_fixed_t x, wl_fixed_t y, struct wl_data_offer *o) {
    (void)d; (void)dev; (void)s; (void)sf; (void)x; (void)y; if (o) wl_data_offer_destroy(o); // drag and drop: not in this probe
}
static void dd_leave(void *d, struct wl_data_device *dev) { (void)d; (void)dev; }
static void dd_motion(void *d, struct wl_data_device *dev, uint32_t t, wl_fixed_t x, wl_fixed_t y) { (void)d; (void)dev; (void)t; (void)x; (void)y; }
static void dd_drop(void *d, struct wl_data_device *dev) { (void)d; (void)dev; }
static void dd_selection(void *d, struct wl_data_device *dev, struct wl_data_offer *o) {
    (void)d; (void)dev;
    if (sel_offer) wl_data_offer_destroy(sel_offer);
    sel_offer = o;
    sel_mime = o ? wl_data_offer_get_user_data(o) : NULL;
    fprintf(stderr, "wlwin: selection offer %s, text mime %s, own source %s\n", o ? "yes" : "none", sel_mime ? sel_mime : "-", own_src ? "yes" : "no");
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midSelection, (jboolean)(sel_mime != NULL), (jboolean)(own_src != NULL)); jcheck();
}
static const struct wl_data_device_listener dd_l = {dd_data_offer, dd_enter, dd_leave, dd_motion, dd_drop, dd_selection};

static void src_target(void *d, struct wl_data_source *s, const char *m) { (void)d; (void)s; (void)m; }
static void src_send(void *d, struct wl_data_source *s, const char *mime, int32_t fd) {
    (void)d; (void)s;
    size_t n = own_text ? strlen(own_text) : 0, off = 0;
    while (off < n) { ssize_t w = write(fd, own_text + off, n - off); if (w <= 0) break; off += (size_t)w; }
    fprintf(stderr, "wlwin: selection sent as %s, %zu bytes\n", mime, off);
    close(fd);
}
static void src_cancelled(void *d, struct wl_data_source *s) {
    (void)d; wl_data_source_destroy(s);
    if (s == own_src) { own_src = NULL; free(own_text); own_text = NULL; }
}
static void src_dnd(void *d, struct wl_data_source *s) { (void)d; (void)s; }
static void src_dnd_fin(void *d, struct wl_data_source *s) { (void)d; (void)s; }
static void src_action(void *d, struct wl_data_source *s, uint32_t a) { (void)d; (void)s; (void)a; }
static const struct wl_data_source_listener src_l = {src_target, src_send, src_cancelled, src_dnd, src_dnd_fin, src_action};

// ClipboardManager.setPrimaryClip -> we own the Wayland selection (serial of the last input event, e.g. Ctrl+C)
static jint nSetSelection(JNIEnv *env, jclass c, jstring text) {
    (void)c;
    if (!ddm || !dd) return -1;
    if (own_src) { wl_data_source_destroy(own_src); own_src = NULL; free(own_text); }
    const char *u = (*env)->GetStringUTFChars(env, text, NULL);
    own_text = strdup(u);
    (*env)->ReleaseStringUTFChars(env, text, u);
    own_src = wl_data_device_manager_create_data_source(ddm);
    wl_data_source_add_listener(own_src, &src_l, NULL);
    for (int32_t i = 0; i < 5; i++) wl_data_source_offer(own_src, TEXT_MIMES[i]);
    wl_data_device_set_selection(dd, own_src, last_serial);
    wl_display_flush(dpy);
    return (jint)last_serial;
}
// 0 = no text selection, 1 = text from another client, 2 = our own selection
static jint nHasSelection(JNIEnv *env, jclass c) { (void)env; (void)c; return own_src ? 2 : sel_offer && sel_mime ? 1 : 0; }
// ClipboardManager.getPrimaryClip -> the selection's text (own text directly: we cannot serve our own pipe while blocked)
static jstring nGetSelection(JNIEnv *env, jclass c) {
    (void)c;
    if (own_src) return (*env)->NewStringUTF(env, own_text);
    if (!sel_offer || !sel_mime) return NULL;
    int32_t p[2];
    if (pipe2(p, O_CLOEXEC)) return NULL;
    wl_data_offer_receive(sel_offer, sel_mime, p[1]);
    close(p[1]);
    wl_display_flush(dpy);
    size_t cap = 4096, n = 0;
    char *b = malloc(cap);
    struct pollfd pf = {p[0], POLLIN, 0};
    while (poll(&pf, 1, 1000) > 0) {
        if (n + 1024 > cap) b = realloc(b, cap *= 2);
        ssize_t r = read(p[0], b + n, cap - n - 1);
        if (r <= 0) break;
        n += (size_t)r;
    }
    close(p[0]);
    b[n] = 0;
    jstring s = (*env)->NewStringUTF(env, b); // probe: assumes valid UTF-8 without NUL (modified UTF-8 differs for those)
    free(b);
    return s;
}

// ---- zwp_primary_selection_v1: desktop "select = copy, middle click = paste" (Java offers selected text) ----
static struct zwp_primary_selection_device_manager_v1 *psm;
static struct zwp_primary_selection_device_v1 *psd;
static struct zwp_primary_selection_offer_v1 *ps_offer;
static const char *ps_mime;
static struct zwp_primary_selection_source_v1 *ps_src;
static char *ps_text;

static void ps_off_offer(void *d, struct zwp_primary_selection_offer_v1 *o, const char *mime) {
    (void)d;
    for (int32_t i = 0; i < 5; i++) {
        if (strcmp(mime, TEXT_MIMES[i])) continue;
        const char *cur = zwp_primary_selection_offer_v1_get_user_data(o);
        int32_t ci = 5;
        for (int32_t j = 0; cur && j < 5; j++) if (cur == TEXT_MIMES[j]) ci = j;
        if (i < ci) zwp_primary_selection_offer_v1_set_user_data(o, (void *)TEXT_MIMES[i]);
    }
}
static const struct zwp_primary_selection_offer_v1_listener ps_off_l = {ps_off_offer};
static void psd_offer(void *d, struct zwp_primary_selection_device_v1 *dev, struct zwp_primary_selection_offer_v1 *o) {
    (void)d; (void)dev; zwp_primary_selection_offer_v1_set_user_data(o, NULL); zwp_primary_selection_offer_v1_add_listener(o, &ps_off_l, NULL);
}
static void psd_selection(void *d, struct zwp_primary_selection_device_v1 *dev, struct zwp_primary_selection_offer_v1 *o) {
    (void)d; (void)dev;
    if (ps_offer) zwp_primary_selection_offer_v1_destroy(ps_offer);
    ps_offer = o;
    ps_mime = o ? zwp_primary_selection_offer_v1_get_user_data(o) : NULL;
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midPrimary, (jboolean)(ps_mime != NULL), (jboolean)(ps_src != NULL)); jcheck();
}
static const struct zwp_primary_selection_device_v1_listener psd_l = {psd_offer, psd_selection};
static void ps_send(void *d, struct zwp_primary_selection_source_v1 *s, const char *mime, int32_t fd) {
    (void)d; (void)s; (void)mime;
    size_t n = ps_text ? strlen(ps_text) : 0, off = 0;
    while (off < n) { ssize_t w = write(fd, ps_text + off, n - off); if (w <= 0) break; off += (size_t)w; }
    close(fd);
}
static void ps_cancelled(void *d, struct zwp_primary_selection_source_v1 *s) {
    (void)d; zwp_primary_selection_source_v1_destroy(s);
    if (s == ps_src) { ps_src = NULL; free(ps_text); ps_text = NULL; }
}
static const struct zwp_primary_selection_source_v1_listener ps_src_l = {ps_send, ps_cancelled};

static jint nSetPrimary(JNIEnv *env, jclass c, jstring text) {
    (void)c;
    if (!psm || !psd) return -1;
    if (ps_src) { zwp_primary_selection_source_v1_destroy(ps_src); ps_src = NULL; free(ps_text); }
    const char *u = (*env)->GetStringUTFChars(env, text, NULL);
    ps_text = strdup(u);
    (*env)->ReleaseStringUTFChars(env, text, u);
    ps_src = zwp_primary_selection_device_manager_v1_create_source(psm);
    zwp_primary_selection_source_v1_add_listener(ps_src, &ps_src_l, NULL);
    for (int32_t i = 0; i < 5; i++) zwp_primary_selection_source_v1_offer(ps_src, TEXT_MIMES[i]);
    zwp_primary_selection_device_v1_set_selection(psd, ps_src, last_serial);
    wl_display_flush(dpy);
    return (jint)last_serial;
}
static jstring read_pipe(JNIEnv *env, int32_t fd) {
    wl_display_flush(dpy);
    size_t cap = 4096, n = 0;
    char *b = malloc(cap);
    struct pollfd pf = {fd, POLLIN, 0};
    while (poll(&pf, 1, 1000) > 0) {
        if (n + 1024 > cap) b = realloc(b, cap *= 2);
        ssize_t r = read(fd, b + n, cap - n - 1);
        if (r <= 0) break;
        n += (size_t)r;
    }
    close(fd);
    b[n] = 0;
    jstring s = (*env)->NewStringUTF(env, b); // assumes valid UTF-8 without NUL (modified UTF-8 differs for those)
    free(b);
    return s;
}
static jstring nGetPrimary(JNIEnv *env, jclass c) {
    (void)c;
    if (ps_src) return (*env)->NewStringUTF(env, ps_text);
    if (!ps_offer || !ps_mime) return NULL;
    int32_t p[2];
    if (pipe2(p, O_CLOEXEC)) return NULL;
    zwp_primary_selection_offer_v1_receive(ps_offer, ps_mime, p[1]);
    close(p[1]);
    return read_pipe(env, p[0]);
}

static void seat_caps(void *d, struct wl_seat *s, uint32_t caps) {
    (void)d;
    if ((caps & WL_SEAT_CAPABILITY_POINTER) && !pointer) { pointer = wl_seat_get_pointer(s); wl_pointer_add_listener(pointer, &ptr_l, NULL); }
    if ((caps & WL_SEAT_CAPABILITY_KEYBOARD) && !keyboard) { keyboard = wl_seat_get_keyboard(s); wl_keyboard_add_listener(keyboard, &kbd_l, NULL); }
}
static void seat_name(void *d, struct wl_seat *s, const char *n) { (void)d; (void)s; (void)n; }
static const struct wl_seat_listener seat_l = {seat_caps, seat_name};

static uint32_t umin(uint32_t a, uint32_t b) { return a < b ? a : b; }
static void reg_global(void *d, struct wl_registry *r, uint32_t name, const char *ifc, uint32_t v) {
    (void)d;
    if (!strcmp(ifc, "wl_compositor")) comp = wl_registry_bind(r, name, &wl_compositor_interface, 4);
    else if (!strcmp(ifc, "wl_subcompositor")) subcomp = wl_registry_bind(r, name, &wl_subcompositor_interface, 1);
    else if (!strcmp(ifc, "wl_shm")) { shm = wl_registry_bind(r, name, &wl_shm_interface, 1); wl_shm_add_listener(shm, &shm_l, NULL); }
    else if (!strcmp(ifc, "xdg_wm_base")) { wm = wl_registry_bind(r, name, &xdg_wm_base_interface, umin(v, 3)); xdg_wm_base_add_listener(wm, &wm_l, NULL); }
    else if (!strcmp(ifc, "wl_seat") && !seat) { seat = wl_registry_bind(r, name, &wl_seat_interface, 5); wl_seat_add_listener(seat, &seat_l, NULL); }
    else if (!strcmp(ifc, "zwp_text_input_manager_v3")) tim = wl_registry_bind(r, name, &zwp_text_input_manager_v3_interface, 1);
    else if (!strcmp(ifc, "wl_data_device_manager")) ddm = wl_registry_bind(r, name, &wl_data_device_manager_interface, 3);
    else if (!strcmp(ifc, "zwp_primary_selection_device_manager_v1")) psm = wl_registry_bind(r, name, &zwp_primary_selection_device_manager_v1_interface, 1);
    else if (!strcmp(ifc, "zxdg_decoration_manager_v1")) decoman = wl_registry_bind(r, name, &zxdg_decoration_manager_v1_interface, 1);
    else if (!strcmp(ifc, "wp_fractional_scale_manager_v1")) fsman = wl_registry_bind(r, name, &wp_fractional_scale_manager_v1_interface, 1);
    else if (!strcmp(ifc, "wp_viewporter")) vpman = wl_registry_bind(r, name, &wp_viewporter_interface, 1);
    else if (!strcmp(ifc, "xdg_activation_v1")) activation = wl_registry_bind(r, name, &xdg_activation_v1_interface, 1);
    else if (!strcmp(ifc, "zxdg_exporter_v2")) exporter = wl_registry_bind(r, name, &zxdg_exporter_v2_interface, 1);
    else if (!strcmp(ifc, "zxdg_importer_v2")) importer = wl_registry_bind(r, name, &zxdg_importer_v2_interface, 1);
    else if (!strcmp(ifc, "xdg_wm_dialog_v1")) dialogman = wl_registry_bind(r, name, &xdg_wm_dialog_v1_interface, 1);
    else if (!strcmp(ifc, "wl_output") && !output) { output = wl_registry_bind(r, name, &wl_output_interface, 2); wl_output_add_listener(output, &out_l, NULL); }
}
static void reg_remove(void *d, struct wl_registry *r, uint32_t n) { (void)d; (void)r; (void)n; }
static const struct wl_registry_listener reg_l = {reg_global, reg_remove};

// ---- windows ----
static void fs_preferred(void *d, struct wp_fractional_scale_v1 *f, uint32_t scale) {
    (void)f; struct win *w = d;
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midScale, (jint)w->id, (jint)scale); jcheck();
}
static const struct wp_fractional_scale_v1_listener fs_l = {fs_preferred};
static void xs_configure(void *d, struct xdg_surface *s, uint32_t serial) {
    struct win *w = d;
    xdg_surface_ack_configure(s, serial);
    w->configured = 1;
    if (w->role == ROLE_TOPLEVEL)
        (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midConfigure, (jint)w->id, (jint)w->cfg_w, (jint)w->cfg_h, (jint)w->cfg_states, (jint)w->deco_mode);
    else
        (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midPopupConf, (jint)w->id, (jint)w->cfg_w, (jint)w->cfg_h, (jint)w->cfg_states, (jint)w->deco_mode);
    jcheck();
}
static const struct xdg_surface_listener xs_l = {xs_configure};
// states as bits: 1 maximized, 2 fullscreen, 4 resizing, 8 activated
static void tl_configure(void *d, struct xdg_toplevel *t, int32_t w, int32_t h, struct wl_array *st) {
    (void)t; struct win *x = d;
    x->cfg_w = w; x->cfg_h = h; x->cfg_states = 0;
    uint32_t *s;
    wl_array_for_each(s, st) {
        if (*s == XDG_TOPLEVEL_STATE_MAXIMIZED) x->cfg_states |= 1;
        else if (*s == XDG_TOPLEVEL_STATE_FULLSCREEN) x->cfg_states |= 2;
        else if (*s == XDG_TOPLEVEL_STATE_RESIZING) x->cfg_states |= 4;
        else if (*s == XDG_TOPLEVEL_STATE_ACTIVATED) x->cfg_states |= 8;
    }
}
static void tl_close(void *d, struct xdg_toplevel *t) {
    (void)t; (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midClose, (jint)((struct win *)d)->id); jcheck();
}
static void tl_bounds(void *d, struct xdg_toplevel *t, int32_t w, int32_t h) { (void)d; (void)t; (void)w; (void)h; }
static void tl_caps(void *d, struct xdg_toplevel *t, struct wl_array *c) { (void)d; (void)t; (void)c; }
static const struct xdg_toplevel_listener tl_l = {tl_configure, tl_close, tl_bounds, tl_caps};
static void deco_configure(void *d, struct zxdg_toplevel_decoration_v1 *z, uint32_t mode) { (void)z; ((struct win *)d)->deco_mode = (int32_t)mode; }
static const struct zxdg_toplevel_decoration_v1_listener deco_l = {deco_configure};
// popup: configure carries the position the compositor chose (relative to the parent) -> cfg_states/deco_mode = x/y
static void pp_configure(void *d, struct xdg_popup *p, int32_t x, int32_t y, int32_t w, int32_t h) {
    (void)p; struct win *v = d; v->cfg_states = x; v->deco_mode = y; v->cfg_w = w; v->cfg_h = h;
}
static void pp_done(void *d, struct xdg_popup *p) {
    (void)p; (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midPopupDone, (jint)((struct win *)d)->id); jcheck();
}
static void pp_repositioned(void *d, struct xdg_popup *p, uint32_t token) { (void)d; (void)p; (void)token; }
static const struct xdg_popup_listener pp_l = {pp_configure, pp_done, pp_repositioned};

static void buf_release(void *d, struct wl_buffer *b) { (void)b; ((struct buf *)d)->busy = 0; }
static const struct wl_buffer_listener buf_l = {buf_release};
static void buf_free(struct buf *b) {
    if (b->b) { wl_buffer_destroy(b->b); munmap(b->px, b->size); }
    memset(b, 0, sizeof *b);
}
static uint8_t buf_alloc(struct buf *b, int32_t w, int32_t h) {
    int32_t stride = w * 4, size = stride * h;
    int32_t fd = memfd_create("wegc-shm", MFD_CLOEXEC);
    if (fd < 0 || ftruncate(fd, size)) { if (fd >= 0) close(fd); return 0; }
    uint8_t *mem = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (mem == MAP_FAILED) { close(fd); return 0; }
    struct wl_shm_pool *pool = wl_shm_create_pool(shm, fd, size);
    b->b = wl_shm_pool_create_buffer(pool, 0, w, h, stride, shm_rgba ? WL_SHM_FORMAT_ABGR8888 : WL_SHM_FORMAT_ARGB8888);
    wl_buffer_add_listener(b->b, &buf_l, b);
    wl_shm_pool_destroy(pool);
    close(fd);
    b->px = mem; b->w = w; b->h = h; b->size = size; b->busy = 0;
    return 1;
}

static struct win *new_win(int32_t id, uint8_t role) {
    struct win *k = find_win(id);
    if (k && k->kept) { k->kept = 0; k->role = role; k->configured = k->mapped = 0; return k; } // GPU path: EGL window stays on it
    struct win *w = calloc(1, sizeof *w);
    w->id = id; w->role = role;
    w->s = wl_compositor_create_surface(comp);
    wl_surface_set_user_data(w->s, w);
    if (fsman) { w->fs = wp_fractional_scale_manager_v1_get_fractional_scale(fsman, w->s); wp_fractional_scale_v1_add_listener(w->fs, &fs_l, w); }
    if (vpman) w->vp = wp_viewporter_get_viewport(vpman, w->s);
    w->next = wins; wins = w;
    return w;
}
static void wait_configured(struct win *w) { while (!w->configured && wl_display_dispatch(dpy) >= 0) {} }
static char *jdup(JNIEnv *env, jstring s) {
    if (!s) return NULL;
    const char *u = (*env)->GetStringUTFChars(env, s, NULL); char *r = strdup(u); (*env)->ReleaseStringUTFChars(env, s, u); return r;
}

// xdg_toplevel with title/app-id, server-side decoration requested; returns after the first configure (onConfigure)
static jint nToplevel(JNIEnv *env, jclass c, jint id, jstring title, jstring appId, jint minW, jint minH) {
    (void)c; cur_env = env;
    struct win *w = new_win(id, ROLE_TOPLEVEL);
    w->xs = xdg_wm_base_get_xdg_surface(wm, w->s);
    xdg_surface_add_listener(w->xs, &xs_l, w);
    w->tl = xdg_surface_get_toplevel(w->xs);
    xdg_toplevel_add_listener(w->tl, &tl_l, w);
    char *t = jdup(env, title), *a = jdup(env, appId);
    if (t) xdg_toplevel_set_title(w->tl, t);
    if (a) xdg_toplevel_set_app_id(w->tl, a);
    free(t); free(a);
    if (minW > 0 && minH > 0) xdg_toplevel_set_min_size(w->tl, minW, minH);
    if (decoman) {
        w->deco = zxdg_decoration_manager_v1_get_toplevel_decoration(decoman, w->tl);
        zxdg_toplevel_decoration_v1_add_listener(w->deco, &deco_l, w);
        zxdg_toplevel_decoration_v1_set_mode(w->deco, ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
    }
    wl_surface_commit(w->s);
    wait_configured(w);
    return 0;
}
static void nSetTitle(JNIEnv *env, jclass c, jint id, jstring title) {
    (void)c; struct win *w = find_win(id);
    if (!w || !w->tl) return;
    char *t = jdup(env, title); if (t) xdg_toplevel_set_title(w->tl, t); free(t);
    wl_display_flush(dpy);
}
// xdg-activation: the toplevel to the front, with the desktop's token for this start; without one the desktop decides
// what a token of ours is worth
static void act_done(void *d, struct xdg_activation_token_v1 *t, const char *token) {
    struct win *w = find_win((int32_t)(intptr_t)d);
    if (w && w->tl) { xdg_activation_v1_activate(activation, token, w->s); wl_display_flush(dpy); }
    xdg_activation_token_v1_destroy(t);
}
static const struct xdg_activation_token_v1_listener act_l = {act_done};
static void nActivate(JNIEnv *env, jclass c, jint id, jstring token) {
    (void)c; struct win *w = find_win(id);
    if (!w || !w->tl || !activation) return;
    char *t = token ? jdup(env, token) : NULL;
    if (t) xdg_activation_v1_activate(activation, t, w->s);
    else {
        struct xdg_activation_token_v1 *k = xdg_activation_v1_get_activation_token(activation);
        xdg_activation_token_v1_add_listener(k, &act_l, (void *)(intptr_t)id);
        xdg_activation_token_v1_commit(k);
    }
    free(t);
    wl_display_flush(dpy);
}
// xdg-foreign: a handle other clients (another app process of the same task) can make their toplevel a child of
static void exp_handle(void *d, struct zxdg_exported_v2 *e, const char *h) { (void)e; struct win *w = d; free(w->handle); w->handle = strdup(h); }
static const struct zxdg_exported_v2_listener exp_l = {exp_handle};
static jstring nExport(JNIEnv *env, jclass c, jint id) {
    (void)c; cur_env = env;
    struct win *w = find_win(id);
    if (!w || !w->tl || !exporter) return NULL;
    if (!w->exported) {
        w->exported = zxdg_exporter_v2_export_toplevel(exporter, w->s);
        zxdg_exported_v2_add_listener(w->exported, &exp_l, w);
        while (!w->handle && wl_display_dispatch(dpy) >= 0) {}
    }
    return w->handle ? (*env)->NewStringUTF(env, w->handle) : NULL;
}
static void imp_destroyed(void *d, struct zxdg_imported_v2 *i) { struct win *w = d; if (w->parent == i) w->parent = NULL; zxdg_imported_v2_destroy(i); }
static const struct zxdg_imported_v2_listener imp_l = {imp_destroyed};
// this toplevel becomes a modal child (dialog) of another client's exported toplevel: the desktop keeps it above that
// window, which takes no input meanwhile (as the activity covers its caller in the Android task)
static jboolean nSetForeignParent(JNIEnv *env, jclass c, jint id, jstring handle) {
    (void)c;
    struct win *w = find_win(id);
    if (!w || !w->tl || !importer || !handle) return JNI_FALSE;
    char *h = jdup(env, handle);
    if (w->parent) zxdg_imported_v2_destroy(w->parent);
    w->parent = zxdg_importer_v2_import_toplevel(importer, h);
    free(h);
    zxdg_imported_v2_add_listener(w->parent, &imp_l, w);
    zxdg_imported_v2_set_parent_of(w->parent, w->s);
    if (dialogman && !w->dialog) { w->dialog = xdg_wm_dialog_v1_get_xdg_dialog(dialogman, w->tl); xdg_dialog_v1_set_modal(w->dialog); }
    wl_display_flush(dpy);
    return JNI_TRUE;
}

static struct xdg_positioner *positioner(int32_t x, int32_t y, int32_t lw, int32_t lh) {
    struct xdg_positioner *p = xdg_wm_base_create_positioner(wm);
    xdg_positioner_set_size(p, lw > 0 ? lw : 1, lh > 0 ? lh : 1);
    xdg_positioner_set_anchor_rect(p, x, y, 1, 1);
    xdg_positioner_set_anchor(p, XDG_POSITIONER_ANCHOR_TOP_LEFT);
    xdg_positioner_set_gravity(p, XDG_POSITIONER_GRAVITY_BOTTOM_RIGHT);
    xdg_positioner_set_constraint_adjustment(p, XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_X | XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_Y
                                               | XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_FLIP_X | XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_FLIP_Y);
    return p;
}
// xdg_popup at (x,y) of the parent's window geometry (logical), lw x lh; grab = explicit grab with the last input serial
static jint nPopup(JNIEnv *env, jclass c, jint id, jint parentId, jint x, jint y, jint lw, jint lh, jboolean grab) {
    (void)c; cur_env = env;
    struct win *p = find_win(parentId);
    if (!p || !p->xs) return -1;
    struct win *w = new_win(id, ROLE_POPUP);
    w->xs = xdg_wm_base_get_xdg_surface(wm, w->s);
    xdg_surface_add_listener(w->xs, &xs_l, w);
    struct xdg_positioner *pos = positioner(x, y, lw, lh);
    w->pp = xdg_surface_get_popup(w->xs, p->xs, pos);
    xdg_positioner_destroy(pos);
    xdg_popup_add_listener(w->pp, &pp_l, w);
    if (grab && seat) xdg_popup_grab(w->pp, seat, last_serial);
    wl_surface_commit(w->s);
    wait_configured(w);
    return 0;
}
static void nPopupMove(JNIEnv *env, jclass c, jint id, jint x, jint y, jint lw, jint lh) {
    (void)env; (void)c; struct win *w = find_win(id);
    if (!w || !w->pp || xdg_popup_get_version(w->pp) < 3) return;
    struct xdg_positioner *pos = positioner(x, y, lw, lh);
    xdg_popup_reposition(w->pp, pos, 0);
    xdg_positioner_destroy(pos);
    wl_display_flush(dpy);
}
// wl_subsurface above its siblings (desync: updates on its own commits); position applies with the parent's commit
static jint nSub(JNIEnv *env, jclass c, jint id, jint parentId, jint x, jint y) {
    (void)c; cur_env = env;
    struct win *p = find_win(parentId);
    if (!p || !subcomp) return -1;
    struct win *w = new_win(id, ROLE_SUB);
    w->sub = wl_subcompositor_get_subsurface(subcomp, w->s, p->s);
    wl_subsurface_set_desync(w->sub);
    wl_subsurface_set_position(w->sub, x, y);
    w->configured = 1;
    wl_surface_commit(p->s);
    wl_display_flush(dpy);
    return 0;
}
static void nSubPos(JNIEnv *env, jclass c, jint id, jint parentId, jint x, jint y) {
    (void)env; (void)c; struct win *w = find_win(id), *p = find_win(parentId);
    if (!w || !w->sub || !p) return;
    wl_subsurface_set_position(w->sub, x, y);
    wl_surface_commit(p->s);
    wl_display_flush(dpy);
}
// a surface that takes no pointer input (not-touchable window: toast); applied with its next commit
static void nNoInput(JNIEnv *env, jclass c, jint id) {
    (void)env; (void)c; struct win *w = find_win(id);
    if (!w) return;
    struct wl_region *r = wl_compositor_create_region(comp);
    wl_surface_set_input_region(w->s, r);
    wl_region_destroy(r);
}
// a one-colour layer (dim behind a dialog / modal input catcher): 1x1 ARGB buffer scaled to lw x lh by the viewport
static jint nSolid(JNIEnv *env, jclass c, jint id, jint parentId, jint argb, jint x, jint y, jint lw, jint lh) {
    struct win *w = find_win(id);
    if (!w) { if (nSub(env, c, id, parentId, x, y)) return -1; w = find_win(id); }
    else nSubPos(env, c, id, parentId, x, y);
    if (!w->vp) return -1;
    if (!w->bufs[0].b && !buf_alloc(&w->bufs[0], 1, 1)) return -1;
    uint32_t a = (uint32_t)argb >> 24, px = (a << 24) | (((((uint32_t)argb >> 16) & 255) * a / 255) << 16)
                 | (((((uint32_t)argb >> 8) & 255) * a / 255) << 8) | ((((uint32_t)argb) & 255) * a / 255); // premultiplied
    memcpy(w->bufs[0].px, &px, 4);
    wl_surface_attach(w->s, w->bufs[0].b, 0, 0);
    wl_surface_damage_buffer(w->s, 0, 0, 1, 1);
    wp_viewport_set_destination(w->vp, lw, lh);
    wl_surface_commit(w->s);
    w->mapped = 1;
    wl_display_flush(dpy);
    return 0;
}

// the window is its own surface: what SurfaceViews, dim layers and panels put outside of it does not count (xdg_surface's default
// is all subsurfaces, so the compositor would take them for a larger window); applied with the next commit
static void set_geometry(struct win *x, int32_t lw, int32_t lh) {
    if (!x->xs || lw <= 0 || lh <= 0 || (x->geo_w == lw && x->geo_h == lh)) return;
    xdg_surface_set_window_geometry(x->xs, 0, 0, lw, lh);
    x->geo_w = lw; x->geo_h = lh;
}

// one frame of a window: rows of the hwui image (w x h, stride) into a free shm buffer, shown at lw x lh logical
// (wp_viewport; device pixels = logical * fractional scale). Returns copy ns, -1 = both buffers busy, -2 = no window
static jlong nPresent(JNIEnv *env, jclass c, jint id, jobject src, jint srcStride, jint w, jint h, jint lw, jint lh) {
    (void)c;
    struct win *x = find_win(id);
    if (!x || !x->configured) return -2;
    if (x->bufs[0].w != w || x->bufs[0].h != h) {
        buf_free(&x->bufs[0]); buf_free(&x->bufs[1]);
        if (!buf_alloc(&x->bufs[0], w, h) || !buf_alloc(&x->bufs[1], w, h)) return -2;
    }
    struct buf *b = !x->bufs[0].busy ? &x->bufs[0] : !x->bufs[1].busy ? &x->bufs[1] : NULL;
    if (!b) return -1;
    const uint8_t *s = (*env)->GetDirectBufferAddress(env, src);
    int64_t t0 = now_ns();
    int32_t rowBytes = w * 4;
    for (int32_t y = 0; y < h; y++) {   // premultiplied RGBA
        memcpy(b->px + y * rowBytes, s + (size_t)y * srcStride, rowBytes);
        uint32_t *p = (uint32_t *)(b->px + y * rowBytes);
        for (int32_t i = 0; !shm_rgba && i < w; i++) p[i] = (p[i] & 0xff00ff00) | (p[i] & 0xff) << 16 | (p[i] >> 16 & 0xff);
    }
    int64_t dt = now_ns() - t0;
    b->busy = 1;
    wl_surface_attach(x->s, b->b, 0, 0);
    wl_surface_damage_buffer(x->s, 0, 0, w, h);
    if (x->vp && lw > 0 && lh > 0) wp_viewport_set_destination(x->vp, lw, lh);
    set_geometry(x, lw, lh);
    wl_surface_commit(x->s); // carries the frame callback requested by a pending vsync, if this is tick_win
    x->mapped = 1;
    if (tick_win != x) { tick_win = x; if (cb_outstanding) { cb_outstanding = 0; request_tick(1); } }
    wl_display_flush(dpy);
    return dt;
}

static void nDestroy(JNIEnv *env, jclass c, jint id) {
    (void)env; (void)c;
    struct win *w = find_win(id), **pp = &wins;
    if (!w) return;
    while (*pp != w) pp = &(*pp)->next;
    *pp = w->next;
    if (tick_win == w) tick_win = NULL;
    if (ptr_win == w) ptr_win = NULL;
    if (w->vp) wp_viewport_destroy(w->vp);
    if (w->fs) wp_fractional_scale_v1_destroy(w->fs);
    if (w->dialog) xdg_dialog_v1_destroy(w->dialog);
    if (w->exported) zxdg_exported_v2_destroy(w->exported);
    if (w->parent) zxdg_imported_v2_destroy(w->parent);
    free(w->handle);
    if (w->deco) zxdg_toplevel_decoration_v1_destroy(w->deco);
    if (w->pp) xdg_popup_destroy(w->pp);
    if (w->tl) xdg_toplevel_destroy(w->tl);
    if (w->sub) wl_subsurface_destroy(w->sub);
    if (w->xs) xdg_surface_destroy(w->xs);
    wl_surface_destroy(w->s);
    buf_free(&w->bufs[0]); buf_free(&w->bufs[1]);
    free(w);
    wl_display_flush(dpy);
}

// GPU path: hide a popup/subsurface without destroying its wl_surface (Mesa's wl_egl_window of hwui's EGL surface
// lives on it); the next nPopup/nSub with this id gives the same wl_surface its role again.
static void nUnmap(JNIEnv *env, jclass c, jint id) {
    (void)env; (void)c;
    struct win *w = find_win(id);
    if (!w || w->role == ROLE_TOPLEVEL) return;
    if (tick_win == w) tick_win = NULL;
    if (ptr_win == w) ptr_win = NULL;
    if (w->pp) { xdg_popup_destroy(w->pp); w->pp = NULL; }
    if (w->sub) { wl_subsurface_destroy(w->sub); w->sub = NULL; }
    if (w->xs) { xdg_surface_destroy(w->xs); w->xs = NULL; w->geo_w = w->geo_h = 0; }
    wl_surface_attach(w->s, NULL, 0, 0);
    wl_surface_commit(w->s);
    w->kept = 1; w->configured = w->mapped = 0;
    wl_display_flush(dpy);
}
// GPU path: Mesa attaches and commits the buffers (RenderThread); the window layer only sets the logical size
// (wp_viewport destination, applied with Mesa's next commit) and makes the window the vsync source.
static void nGpuWindow(JNIEnv *env, jclass c, jint id, jint lw, jint lh) {
    (void)env; (void)c;
    struct win *x = find_win(id);
    if (!x) return;
    if (x->vp && lw > 0 && lh > 0 && (x->vp_w != lw || x->vp_h != lh)) { wp_viewport_set_destination(x->vp, lw, lh); x->vp_w = lw; x->vp_h = lh; }
    set_geometry(x, lw, lh);
    x->mapped = 1;
    if (tick_win != x) { tick_win = x; if (cb_outstanding) { cb_outstanding = 0; request_tick(1); } }
    wl_display_flush(dpy);
}

static jint nOpen(JNIEnv *env, jclass c) {
    (void)c;
    cur_env = env;
    dpy = wl_display_connect(NULL);
    if (!dpy) { fprintf(stderr, "wlwin: no wayland display\n"); return -1; }
    wl_registry_add_listener(wl_display_get_registry(dpy), &reg_l, NULL);
    wl_display_roundtrip(dpy);
    wl_display_roundtrip(dpy); // seat capabilities, shm formats, output mode
    if (tim && seat) { ti = zwp_text_input_manager_v3_get_text_input(tim, seat); zwp_text_input_v3_add_listener(ti, &ti_l, NULL); }
    if (ddm && seat) { dd = wl_data_device_manager_get_data_device(ddm, seat); wl_data_device_add_listener(dd, &dd_l, NULL); }
    if (psm && seat) { psd = zwp_primary_selection_device_manager_v1_get_device(psm, seat); zwp_primary_selection_device_v1_add_listener(psd, &psd_l, NULL); }
    fprintf(stderr, "wlwin: output %dx%d scale %d refresh %d mHz; xdg_wm_base v%u, subcompositor %s, xdg-decoration %s, fractional-scale %s, "
            "viewporter %s, text-input-v3 %s, data device %s, primary selection %s\n", out_w, out_h, out_scale, refresh_mhz,
            wm ? xdg_wm_base_get_version(wm) : 0, subcomp ? "yes" : "no", decoman ? "yes" : "no", fsman ? "yes" : "no",
            vpman ? "yes" : "no", ti ? "yes" : "no", dd ? "yes" : "no", psd ? "yes" : "no");
    if (!comp || !wm || !shm) return -1;
    if (getenv("WLWIN_TIMER_INTERVALS")) timer_intervals = atoi(getenv("WLWIN_TIMER_INTERVALS"));
    tfd = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
    ep = epoll_create1(EPOLL_CLOEXEC);
    struct epoll_event e1 = {.events = EPOLLIN, .data.u32 = 1}, e2 = {.events = EPOLLIN, .data.u32 = 2};
    epoll_ctl(ep, EPOLL_CTL_ADD, wl_display_get_fd(dpy), &e1);
    epoll_ctl(ep, EPOLL_CTL_ADD, tfd, &e2);
    for (int32_t i = 0; i < nreceivers; i++) if (receivers[i]->pending) request_tick(1); // vsync asked before the display existed
    wl_display_flush(dpy);
    opened = 1;
    return ep;
}
static jintArray nOutput(JNIEnv *env, jclass c) {
    (void)c; jint v[5] = {out_w, out_h, refresh_mhz, out_scale, out_transform};
    jintArray a = (*env)->NewIntArray(env, 5); (*env)->SetIntArrayRegion(env, a, 0, 5, v); return a;
}

// GPU path: connection and window surface for EGL (libwegc_gpu: wl_egl_window, eglGetPlatformDisplay)
struct wl_display *wlwin_display(void) { return dpy; }
/* a surface without a role (libwegc_gl: EGL surfaces without a window); never committed */
struct wl_surface *wlwin_offscreen_surface(void) { return wl_compositor_create_surface(comp); }
void wlwin_offscreen_destroy(struct wl_surface *s) { wl_surface_destroy(s); }
struct wl_surface *wlwin_surface(int32_t id) { struct win *w = find_win(id); return w ? w->s : NULL; }

static void nDispatch(JNIEnv *env, jclass c) {
    (void)c;
    cur_env = env;
    struct epoll_event ev[2];
    int32_t n = epoll_wait(ep, ev, 2, 0);
    for (int32_t i = 0; i < n; i++) {
        if (ev[i].data.u32 == 2) {
            uint64_t x;
            if (read(tfd, &x, sizeof x) == sizeof x) { cb_outstanding = 0; dispatch_vsync(env, 0); }
        }
    }
    while (wl_display_prepare_read(dpy) != 0) wl_display_dispatch_pending(dpy);
    wl_display_flush(dpy);
    struct pollfd p = {wl_display_get_fd(dpy), POLLIN, 0};
    if (poll(&p, 1, 0) > 0) wl_display_read_events(dpy); else wl_display_cancel_read(dpy);
    wl_display_dispatch_pending(dpy);
    wl_display_flush(dpy);
}

static jintArray nStats(JNIEnv *env, jclass c) {
    (void)c;
    jint v[4] = {vsync_count, vsync_by_cb, vsync_by_timer, refresh_mhz};
    jintArray a = (*env)->NewIntArray(env, 4);
    (*env)->SetIntArrayRegion(env, a, 0, 4, v);
    return a;
}

// ---- default natives for classes the host libandroid_runtime does not register (no SurfaceFlinger/InputFlinger) ----
// The stubs take no parameters: with the SysV x86-64 and AAPCS64 calling conventions a callee may ignore its arguments,
// so one stub serves every signature with the same return class.
static jlong st_zero(void) { return 0; }              // void, boolean false, int/long 0, null object
static jfloat st_zerof(void) { return 0; }
static jdouble st_zerod(void) { return 0; }
static jlong st_counter(void) { static jlong n = 0x100000; return n += 16; } // fresh non-zero native handle
static void st_free(void *p) { (void)p; }
static jlong st_finalizer(void) { return (jlong)(intptr_t)&st_free; }    // NativeAllocationRegistry free function
static jlong st_true(void) { return 1; }
static void *const STUBS[] = {(void *)st_zero, (void *)st_zerof, (void *)st_zerod, (void *)st_counter, (void *)st_finalizer, (void *)st_true};
static jint nRegisterDefaults(JNIEnv *env, jclass c, jclass target, jobjectArray names, jobjectArray sigs, jintArray kinds) {
    (void)c;
    jint n = (*env)->GetArrayLength(env, names), ok = 0;
    jint *k = (*env)->GetIntArrayElements(env, kinds, NULL);
    for (jint i = 0; i < n; i++) {
        jstring jn = (*env)->GetObjectArrayElement(env, names, i), js = (*env)->GetObjectArrayElement(env, sigs, i);
        const char *nm = (*env)->GetStringUTFChars(env, jn, NULL), *sg = (*env)->GetStringUTFChars(env, js, NULL);
        JNINativeMethod m = {(char *)nm, (char *)sg, STUBS[k[i] < 6 ? k[i] : 0]};
        if ((*env)->RegisterNatives(env, target, &m, 1) == 0) ok++;
        else { (*env)->ExceptionClear(env); fprintf(stderr, "wlwin: default native %s%s not registered\n", nm, sg); }
        (*env)->ReleaseStringUTFChars(env, jn, nm); (*env)->ReleaseStringUTFChars(env, js, sg);
        (*env)->DeleteLocalRef(env, jn); (*env)->DeleteLocalRef(env, js);
    }
    (*env)->ReleaseIntArrayElements(env, kinds, k, JNI_ABORT);
    return ok;
}
// BLASTBufferQueue: the buffer queue of a window surface. Java (probe.WindowLayer) keeps one ImageReader per window.
static jmethodID midBbqSurface, midBbqUpdate, midBbqSync, midBbqSame, midNewTransaction;
static jobject bbqGetSurface(JNIEnv *env, jclass c, jlong p, jboolean h) { (void)c; (void)h; return (*env)->CallStaticObjectMethod(env, winClass, midBbqSurface, p); }
static void bbqUpdate(JNIEnv *env, jclass c, jlong p, jlong sc, jlong w, jlong h, jint f) { (void)c; (void)f; (*env)->CallStaticVoidMethod(env, winClass, midBbqUpdate, p, sc, (jint)w, (jint)h); }
static jboolean bbqSync(JNIEnv *env, jclass c, jlong p, jobject cb, jboolean single) { (void)c; (void)single; return (*env)->CallStaticBooleanMethod(env, winClass, midBbqSync, p, cb); }
static jboolean bbqSame(JNIEnv *env, jclass c, jlong p, jlong sc) { (void)c; return (*env)->CallStaticBooleanMethod(env, winClass, midBbqSame, p, sc); }
static jobject bbqGather(JNIEnv *env, jclass c, jlong p, jlong f) { (void)c; (void)p; (void)f; return (*env)->CallStaticObjectMethod(env, winClass, midNewTransaction); }
// SurfaceControls that are not windows (SurfaceView: container + BLAST layer) and their transactions: Java
// (probe.SurfaceLayer via Win.scOp) records geometry per handle and maps BLAST layers onto wl_subsurfaces.
enum { SC_CREATE, SC_POS, SC_LAYER, SC_RELLAYER, SC_FLAGS, SC_REPARENT, SC_APPLY, SC_MERGE, SC_CLEAR };
static jmethodID midScOp;
static jlong scOp(JNIEnv *env, jint op, jlong tx, jlong sc, jlong a, jfloat x, jfloat y) { return (*env)->CallStaticLongMethod(env, winClass, midScOp, op, tx, sc, a, x, y); }
static jlong scCreate(JNIEnv *env, jclass c, jobject session, jstring name, jint w, jint h, jint fmt, jint flags, jlong parent, jobject md) {
    (void)c; (void)session; (void)name; (void)w; (void)h; (void)fmt; (void)md; return scOp(env, SC_CREATE, 0, parent, flags, 0, 0);
}
static void scPos(JNIEnv *env, jclass c, jlong tx, jlong sc, jfloat x, jfloat y) { (void)c; scOp(env, SC_POS, tx, sc, 0, x, y); }
static void scLayer(JNIEnv *env, jclass c, jlong tx, jlong sc, jint z) { (void)c; scOp(env, SC_LAYER, tx, sc, z, 0, 0); }
static void scRelLayer(JNIEnv *env, jclass c, jlong tx, jlong sc, jlong rel, jint z) { (void)c; scOp(env, SC_RELLAYER, tx, sc, z, (jfloat)0, 0); (void)rel; }
static void scFlags(JNIEnv *env, jclass c, jlong tx, jlong sc, jint flags, jint mask) { (void)c; scOp(env, SC_FLAGS, tx, sc, ((jlong)mask << 32) | (uint32_t)flags, 0, 0); }
static void scReparent(JNIEnv *env, jclass c, jlong tx, jlong sc, jlong parent) { (void)c; scOp(env, SC_REPARENT, tx, sc, parent, 0, 0); }
static void scApply(JNIEnv *env, jclass c, jlong tx, jboolean sync, jboolean oneWay) { (void)c; (void)sync; (void)oneWay; scOp(env, SC_APPLY, tx, 0, 0, 0, 0); }
static void scMerge(JNIEnv *env, jclass c, jlong tx, jlong other) { (void)c; scOp(env, SC_MERGE, tx, 0, other, 0, 0); }
static void scClear(JNIEnv *env, jclass c, jlong tx) { (void)c; scOp(env, SC_CLEAR, tx, 0, 0, 0, 0); }
// Surface.copyFrom(BLASTBufferQueue) (SurfaceView): the native object of the queue's Surface, with one more strong
// reference for the Java Surface that takes it (ANativeWindow_fromSurface of the host libandroid_runtime acquires one).
static jfieldID fidSurfaceNative;
static jlong surfaceFromBbq(JNIEnv *env, jclass c, jlong old, jlong bbq) {
    (void)c; (void)old;
    jobject s = (*env)->CallStaticObjectMethod(env, winClass, midBbqSurface, bbq);
    if (!s) return 0;
    static void *(*from)(JNIEnv *, jobject);
    if (!from) { void *rt = dlopen("libandroid_runtime.so", RTLD_NOW | RTLD_NOLOAD); from = rt ? dlsym(rt, "ANativeWindow_fromSurface") : NULL; }
    if (!from || !from(env, s)) return 0;
    return (*env)->GetLongField(env, s, fidSurfaceNative);
}
// BLASTBufferQueue.mergeWithNextTransaction: no frame to wait for here, the transaction applies now (SurfaceView moves)
static void bbqMergeNext(JNIEnv *env, jclass c, jlong p, jlong tx, jlong frame) { (void)c; (void)p; (void)frame; scOp(env, SC_APPLY, tx, 0, 0, 0, 0); }

// InputEventReceiver.nativeGetFrameMetricsObserver: hwui dereferences it (CanvasContext::addFrameMetricsObserver),
// so it must be a real observer: Java creates a HardwareRendererObserver and hands out its native instance
static jmethodID midFmObserver;
static jlong ierObserver(JNIEnv *env, jclass c, jlong p) { (void)c; (void)p; return (*env)->CallStaticLongMethod(env, winClass, midFmObserver); }
static jint nRegisterSpecial(JNIEnv *env, jclass c) {
    (void)c;
    midFmObserver = (*env)->GetStaticMethodID(env, winClass, "frameMetricsObserver", "()J");
    const JNINativeMethod ier[] = {{"nativeGetFrameMetricsObserver", "(J)J", (void *)ierObserver}};
    if ((*env)->RegisterNatives(env, (*env)->FindClass(env, "android/view/InputEventReceiver"), ier, 1)) return -1;
    midBbqSurface = (*env)->GetStaticMethodID(env, winClass, "bbqSurface", "(J)Landroid/view/Surface;");
    midBbqUpdate = (*env)->GetStaticMethodID(env, winClass, "bbqUpdate", "(JJII)V");
    midBbqSync = (*env)->GetStaticMethodID(env, winClass, "bbqSync", "(JLjava/util/function/Consumer;)Z");
    midBbqSame = (*env)->GetStaticMethodID(env, winClass, "bbqSame", "(JJ)Z");
    midNewTransaction = (*env)->GetStaticMethodID(env, winClass, "newTransaction", "()Landroid/view/SurfaceControl$Transaction;");
    const JNINativeMethod bq[] = {
        {"nativeGetSurface", "(JZ)Landroid/view/Surface;", (void *)bbqGetSurface},
        {"nativeUpdate", "(JJJJI)V", (void *)bbqUpdate},
        {"nativeSyncNextTransaction", "(JLjava/util/function/Consumer;Z)Z", (void *)bbqSync},
        {"nativeIsSameSurfaceControl", "(JJ)Z", (void *)bbqSame},
        {"nativeGatherPendingTransactions", "(JJ)Landroid/view/SurfaceControl$Transaction;", (void *)bbqGather},
    };
    if ((*env)->RegisterNatives(env, (*env)->FindClass(env, "android/graphics/BLASTBufferQueue"), bq, 5)) return -1;
    midScOp = (*env)->GetStaticMethodID(env, winClass, "scOp", "(IJJJFF)J");
    const JNINativeMethod bq2[] = {{"nativeMergeWithNextTransaction", "(JJJ)V", (void *)bbqMergeNext}};
    if ((*env)->RegisterNatives(env, (*env)->FindClass(env, "android/graphics/BLASTBufferQueue"), bq2, 1)) return -1;
    const JNINativeMethod sc[] = {
        {"nativeCreate", "(Landroid/view/SurfaceSession;Ljava/lang/String;IIIIJLandroid/os/Parcel;)J", (void *)scCreate},
        {"nativeSetPosition", "(JJFF)V", (void *)scPos},
        {"nativeSetLayer", "(JJI)V", (void *)scLayer},
        {"nativeSetRelativeLayer", "(JJJI)V", (void *)scRelLayer},
        {"nativeSetFlags", "(JJII)V", (void *)scFlags},
        {"nativeReparent", "(JJJ)V", (void *)scReparent},
        {"nativeApplyTransaction", "(JZZ)V", (void *)scApply},
        {"nativeMergeTransaction", "(JJ)V", (void *)scMerge},
        {"nativeClearTransaction", "(J)V", (void *)scClear},
    };
    if ((*env)->RegisterNatives(env, (*env)->FindClass(env, "android/view/SurfaceControl"), sc, sizeof sc / sizeof sc[0])) return -1;
    fidSurfaceNative = (*env)->GetFieldID(env, (*env)->FindClass(env, "android/view/Surface"), "mNativeObject", "J");
    const JNINativeMethod sf[] = {{"nativeGetFromBlastBufferQueue", "(JJ)J", (void *)surfaceFromBbq}};
    return (*env)->RegisterNatives(env, (*env)->FindClass(env, "android/view/Surface"), sf, 1);
}

// SurfaceView content (GPU path): a wl_subsurface of the window's surface, below it (z < 0: the window shows it through
// the hole SurfaceView clears) or above, with no input region (input goes to the window, as SurfaceView is a View there)
static jint nSurfaceChild(JNIEnv *env, jclass c, jint id, jint parentId, jint x, jint y, jboolean below) {
    (void)c; cur_env = env;
    struct win *p = find_win(parentId);
    if (!p || !subcomp) return -1;
    struct win *w = find_win(id);
    if (!w || !w->sub) {
        w = new_win(id, ROLE_SUB);
        w->sub = wl_subcompositor_get_subsurface(subcomp, w->s, p->s);
        wl_subsurface_set_desync(w->sub);
        struct wl_region *r = wl_compositor_create_region(comp);
        wl_surface_set_input_region(w->s, r);
        wl_region_destroy(r);
        w->configured = 1;
    }
    if (below) wl_subsurface_place_below(w->sub, p->s); else wl_subsurface_place_above(w->sub, p->s);
    wl_subsurface_set_position(w->sub, x, y);
    wl_surface_commit(p->s);
    wl_display_flush(dpy);
    return 0;
}
// its logical size (viewport destination) and the part of its buffer shown there (pixels; sw 0: all of it, and always all of a Vulkan
// swapchain's), applied with the next commit of its content. The part must lie within any buffer that can come: an error ends the connection
static jboolean nSurfaceChildSize(JNIEnv *env, jclass c, jint id, jint lw, jint lh, jint sx, jint sy, jint sw, jint sh) {
    (void)env; (void)c;
    struct win *x = find_win(id);
    if (!x) return JNI_TRUE;
    if (x->nocrop && sw) return JNI_FALSE;
    int32_t src[4] = {sx, sy, sw, sh};
    if (x->vp && memcmp(src, x->src, sizeof src)) {
        if (sw) wp_viewport_set_source(x->vp, wl_fixed_from_int(sx), wl_fixed_from_int(sy), wl_fixed_from_int(sw), wl_fixed_from_int(sh));
        else wp_viewport_set_source(x->vp, wl_fixed_from_int(-1), wl_fixed_from_int(-1), wl_fixed_from_int(-1), wl_fixed_from_int(-1));
        memcpy(x->src, src, sizeof src);
    }
    if (x->vp && lw > 0 && lh > 0 && (x->vp_w != lw || x->vp_h != lh)) { wp_viewport_set_destination(x->vp, lw, lh); x->vp_w = lw; x->vp_h = lh; }
    x->mapped = 1;
    wl_display_flush(dpy);
    return JNI_TRUE;
}
// a Vulkan surface on this wl_surface (vulkan_android.c): its swapchains choose the buffers' size
void wlwin_no_crop(struct wl_surface *s) {
    struct win *x = wl_surface_get_user_data(s);
    if (!x || x->nocrop) return;
    x->nocrop = 1;
    if (x->vp && x->src[2]) { wp_viewport_set_source(x->vp, wl_fixed_from_int(-1), wl_fixed_from_int(-1), wl_fixed_from_int(-1), wl_fixed_from_int(-1)); x->src[2] = 0; }
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *r) {
    (void)r;
    JNIEnv *env;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    winClass = (*env)->NewGlobalRef(env, (*env)->FindClass(env, "probe/Win"));
    midPointer = (*env)->GetStaticMethodID(env, winClass, "onPointer", "(IIFFIJ)V");
    midKey = (*env)->GetStaticMethodID(env, winClass, "onKey", "(IIJ)V");
    midFocus = (*env)->GetStaticMethodID(env, winClass, "onFocus", "(IZ)V");
    midFrameDone = (*env)->GetStaticMethodID(env, winClass, "onFrameDone", "(J)V");
    midKeymap = (*env)->GetStaticMethodID(env, winClass, "onKeymap", "()V");
    midTextInput = (*env)->GetStaticMethodID(env, winClass, "onTextInput", "(Ljava/lang/String;IILjava/lang/String;IIIIJ)V");
    midSelection = (*env)->GetStaticMethodID(env, winClass, "onSelection", "(ZZ)V");
    midPrimary = (*env)->GetStaticMethodID(env, winClass, "onPrimary", "(ZZ)V");
    midConfigure = (*env)->GetStaticMethodID(env, winClass, "onConfigure", "(IIIII)V");
    midClose = (*env)->GetStaticMethodID(env, winClass, "onClose", "(I)V");
    midScale = (*env)->GetStaticMethodID(env, winClass, "onScale", "(II)V");
    midPopupConf = (*env)->GetStaticMethodID(env, winClass, "onPopupConfigure", "(IIIII)V");
    midPopupDone = (*env)->GetStaticMethodID(env, winClass, "onPopupDone", "(I)V");
    midOutput = (*env)->GetStaticMethodID(env, winClass, "onOutput", "()V");
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionDescribe(env); return JNI_ERR; }
    const JNINativeMethod wm_[] = {
        {"nOpen", "()I", (void *)nOpen},
        {"nOutput", "()[I", (void *)nOutput},
        {"nDispatch", "()V", (void *)nDispatch},
        {"nToplevel", "(ILjava/lang/String;Ljava/lang/String;II)I", (void *)nToplevel},
        {"nExport", "(I)Ljava/lang/String;", (void *)nExport},
        {"nNoInput", "(I)V", (void *)nNoInput},
        {"nSetForeignParent", "(ILjava/lang/String;)Z", (void *)nSetForeignParent},
        {"nActivate", "(ILjava/lang/String;)V", (void *)nActivate},
        {"nSetTitle", "(ILjava/lang/String;)V", (void *)nSetTitle},
        {"nPopup", "(IIIIIIZ)I", (void *)nPopup},
        {"nPopupMove", "(IIIII)V", (void *)nPopupMove},
        {"nSub", "(IIII)I", (void *)nSub},
        {"nSubPos", "(IIII)V", (void *)nSubPos},
        {"nSolid", "(IIIIIII)I", (void *)nSolid},
        {"nPresent", "(ILjava/nio/ByteBuffer;IIIII)J", (void *)nPresent},
        {"nDestroy", "(I)V", (void *)nDestroy},
        {"nUnmap", "(I)V", (void *)nUnmap},
        {"nGpuWindow", "(III)V", (void *)nGpuWindow},
        {"nSurfaceChild", "(IIIIZ)I", (void *)nSurfaceChild},
        {"nSurfaceChildSize", "(IIIIIII)Z", (void *)nSurfaceChildSize},
        {"nStats", "()[I", (void *)nStats},
        {"nKeymapTable", "()[I", (void *)nKeymapTable},
        {"nTextInput", "(IIILjava/lang/String;IIIIII)V", (void *)nTextInput},
        {"nSetSelection", "(Ljava/lang/String;)I", (void *)nSetSelection},
        {"nHasSelection", "()I", (void *)nHasSelection},
        {"nGetSelection", "()Ljava/lang/String;", (void *)nGetSelection},
        {"nSetPrimary", "(Ljava/lang/String;)I", (void *)nSetPrimary},
        {"nGetPrimary", "()Ljava/lang/String;", (void *)nGetPrimary},
        {"nRegisterDefaults", "(Ljava/lang/Class;[Ljava/lang/String;[Ljava/lang/String;[I)I", (void *)nRegisterDefaults},
        {"nRegisterSpecial", "()I", (void *)nRegisterSpecial},
    };
    if ((*env)->RegisterNatives(env, winClass, wm_, sizeof wm_ / sizeof wm_[0])) return JNI_ERR;
    jclass der = (*env)->FindClass(env, "android/view/DisplayEventReceiver");
    // register first: GetMethodID initializes the class, and its <clinit> calls nativeGetDisplayEventReceiverFinalizer
    const JNINativeMethod dm[] = {
        {"nativeInit", "(Ljava/lang/ref/WeakReference;Ljava/lang/ref/WeakReference;Landroid/os/MessageQueue;IIJ)J", (void *)dInit},
        {"nativeGetDisplayEventReceiverFinalizer", "()J", (void *)dFinalizer},
        {"nativeScheduleVsync", "(J)V", (void *)dSchedule},
        {"nativeGetLatestVsyncEventData", "(J)Landroid/view/DisplayEventReceiver$VsyncEventData;", (void *)dLatest},
    };
    if ((*env)->RegisterNatives(env, der, dm, 4)) return JNI_ERR;
    const JNINativeMethod ptc[] = {
        {"native_init", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)J", (void *)ptCatInit},
        {"native_delete", "()J", (void *)scFinalizer},
        {"native_register", "(J)V", (void *)ptLong},
        {"native_unregister", "(J)V", (void *)ptLong},
        {"native_is_enabled", "(J)Z", (void *)ptFalse},
        {"native_get_extra_ptr", "(J)J", (void *)ptZeroL},
    };
    const JNINativeMethod pt[] = {
        {"native_get_process_track_uuid", "()J", (void *)ptZero},
        {"native_get_thread_track_uuid", "(J)J", (void *)ptZeroL},
        {"native_activate_trigger", "(Ljava/lang/String;I)V", (void *)ptTrigger},
        {"native_register", "(Z)V", (void *)ptRegister},
        {"native_start_session", "(Z[B)J", (void *)ptStart},
        {"native_stop_session", "(J)[B", (void *)ptStop},
    };
    if ((*env)->RegisterNatives(env, (*env)->FindClass(env, "android/os/PerfettoTrace$Category"), ptc, 6)) return JNI_ERR;
    if ((*env)->RegisterNatives(env, (*env)->FindClass(env, "android/os/PerfettoTrace"), pt, 6)) return JNI_ERR;
    const JNINativeMethod tds[] = {
        {"nativeRegisterDataSource", "(JIZZZ)V", (void *)tpRegister},
        {"nativeCreate", "(Landroid/tracing/perfetto/DataSource;Ljava/lang/String;)J", (void *)tpCreate},
        {"nativeFlushAll", "(J)V", (void *)ptLong},
        {"nativeGetFinalizer", "()J", (void *)scFinalizer},
        {"nativeGetPerfettoInstanceLocked", "(JI)Landroid/tracing/perfetto/DataSourceInstance;", (void *)tpInstance},
        {"nativeReleasePerfettoInstanceLocked", "(JI)V", (void *)tpInstanceVoid},
        {"nativeStopDonePerfettoInstanceLocked", "(JI)V", (void *)tpInstanceVoid},
        {"nativePerfettoDsTraceIterateBegin", "(J)Z", (void *)tpCrFalse},
        {"nativePerfettoDsTraceIterateNext", "(J)Z", (void *)tpCrFalse},
        {"nativePerfettoDsTraceIterateBreak", "(J)V", (void *)tpCrVoid},
        {"nativeGetPerfettoDsInstanceIndex", "(J)I", (void *)tpCrZero},
        {"nativeWritePackets", "(J[[B)V", (void *)tpWrite},
    };
    const JNINativeMethod tpp[] = {{"nativePerfettoProducerInit", "(II)V", (void *)tpInit}};
    if ((*env)->RegisterNatives(env, (*env)->FindClass(env, "android/tracing/perfetto/DataSource"), tds, 12)) return JNI_ERR;
    if ((*env)->RegisterNatives(env, (*env)->FindClass(env, "android/tracing/perfetto/Producer"), tpp, 1)) return JNI_ERR;
    jclass ved = (*env)->FindClass(env, "android/view/DisplayEventReceiver$VsyncEventData");
    jclass ftl = (*env)->FindClass(env, "android/view/DisplayEventReceiver$VsyncEventData$FrameTimeline");
    midDispatchVsync = (*env)->GetMethodID(env, der, "dispatchVsync", "(JJI)V");
    midWeakGet = (*env)->GetMethodID(env, (*env)->FindClass(env, "java/lang/ref/Reference"), "get", "()Ljava/lang/Object;");
    fPrefIdx = (*env)->GetFieldID(env, ved, "preferredFrameTimelineIndex", "I");
    fTlLen = (*env)->GetFieldID(env, ved, "frameTimelinesLength", "I");
    fInterval = (*env)->GetFieldID(env, ved, "frameInterval", "J");
    fQueued = (*env)->GetFieldID(env, ved, "numberQueuedBuffers", "I");
    fTimelines = (*env)->GetFieldID(env, ved, "frameTimelines", "[Landroid/view/DisplayEventReceiver$VsyncEventData$FrameTimeline;");
    fVsyncId = (*env)->GetFieldID(env, ftl, "vsyncId", "J");
    fExpected = (*env)->GetFieldID(env, ftl, "expectedPresentationTime", "J");
    fDeadline = (*env)->GetFieldID(env, ftl, "deadline", "J");
    return JNI_VERSION_1_6;
}
