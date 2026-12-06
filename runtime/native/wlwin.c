// AHL window layer, native side: a Wayland client inside the app process (libwayland-client, no GTK/Qt).
// One connection, many surfaces: every Android window gets a Wayland role chosen by the Java side (ahl.WindowLayer):
//   xdg_toplevel (activity/task), xdg_popup (panels, menus: sub-windows), wl_subsurface (in-window layers: activity
//   dialogs and their dim/modal layer). Their content is the composer's (wlcomp.c, vendor/ahl/composer).
// - toplevel: title, app-id, xdg-decoration (server-side requested), wp_fractional_scale_v1 + wp_viewporter
// - vsync: vsync.c
// - input: wl_pointer / wl_keyboard with the window id; desktop keymap (xkbcommon) as table for an Android
//   KeyCharacterMap; zwp_text_input_v3; wl_data_device (clipboard); zwp_primary_selection_v1 (middle click)
// - default natives (nRegisterDefaults): classes the host libandroid_runtime does not register answer 0/null.
// Everything runs on the main thread: the epoll fd returned by nOpen is watched by the main Looper.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <stdint.h>
#include <dlfcn.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/mman.h>
#include <sys/eventfd.h>
#include <time.h>
#include <unistd.h>
#include <wayland-client.h>
#include <xkbcommon/xkbcommon.h>
#include "xdg-shell-client-protocol.h"
#include "text-input-unstable-v3-client-protocol.h"
#include "xdg-decoration-unstable-v1-client-protocol.h"
#include "fractional-scale-v1-client-protocol.h"
#include "xdg-output-unstable-v1-client-protocol.h"
#include "viewporter-client-protocol.h"
#include "primary-selection-unstable-v1-client-protocol.h"
#include "xdg-foreign-unstable-v2-client-protocol.h"
#include "xdg-activation-v1-client-protocol.h"
#include "cursor-shape-v1-client-protocol.h"
#include "tablet-v2-client-protocol.h"
#include "xdg-dialog-v1-client-protocol.h"
#include "presentation-time-client-protocol.h"
#include "pointer-constraints-unstable-v1-client-protocol.h"
#include "relative-pointer-unstable-v1-client-protocol.h"
#include "xdg-toplevel-icon-v1-client-protocol.h"
#include "vsync.h"
#include "wlcomp.h"

static struct wl_display *dpy;
static struct wl_compositor *comp; static uint32_t comp_v;
static struct wl_subcompositor *subcomp;
static struct wl_shm *shm;
static struct xdg_wm_base *wm;
static struct wl_seat *seat;
static struct wl_pointer *pointer;
static struct wl_keyboard *keyboard;
static struct wl_touch *touch;   // W7: fingers (wl_touch), the window id comes with each down
static struct zxdg_decoration_manager_v1 *decoman;
static uint32_t deco_pref = ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE;   // what new toplevels ask for (nDecorationMode)
static int kwin;   // a global only KWin offers (KDE-own: appmenu, server decoration palette): its "suspended" means minimized (W1)
static struct wp_fractional_scale_manager_v1 *fsman;
static struct wp_viewporter *vpman;
static struct xdg_activation_v1 *activation;   // an app started again: its window to the front
static struct zxdg_exporter_v2 *exporter; static struct zxdg_importer_v2 *importer;   // xdg-foreign (dialogs of other app processes)
static struct xdg_wm_dialog_v1 *dialogman;   // xdg-dialog: such a child is modal
static int32_t refresh_mhz = 60000, out_w, out_h, out_scale = 1, out_transform;
static int32_t ep = -1, wfd = -1;   // wfd: the vsync thread read events for this one
static struct wp_presentation *pres; static uint32_t pres_clock = UINT32_MAX;

struct buf { struct wl_buffer *b; uint8_t *px; int32_t w, h, size; uint8_t busy, dead; };
// W2c: the shadow and round corners of a toplevel that draws its own header, as the desktop's own windows have them (GTK's
// client-side decorations, KWin's Breeze): a subsurface below the toplevel, larger by the shadow, drawn here. The window
// geometry stays the window; the shadow takes no input but a band around the window, where a press resizes it (as GTK).
struct frame {
    struct wl_surface *s; struct wl_subsurface *sub; struct wp_viewport *vp; struct buf b;
    int32_t r, band, m;              // corner radius, resize band, margin of the surface around the window (logical px)
    int32_t sh[2][12];               // shadows focused / unfocused: 3 x (y offset, blur, spread, alpha 0..255), as CSS box-shadow
    uint32_t line[2];                // a 1 px outline around the window focused / unfocused (ARGB, 0: none; KWin's Breeze)
    int32_t lw, lh, states, scale;   // drawn for (states: 0 none, -1 hidden)
};
enum { ROLE_TOPLEVEL = 1, ROLE_POPUP = 2, ROLE_SUB = 3, ROLE_ICON = 4 };
struct win {
    int32_t id; uint8_t role, mapped, configured;
    struct wl_surface *s; struct xdg_surface *xs; struct xdg_toplevel *tl; struct xdg_popup *pp; struct wl_subsurface *sub;
    struct zxdg_toplevel_decoration_v1 *deco; struct wp_fractional_scale_v1 *fs; struct wp_viewport *vp;
    struct zxdg_exported_v2 *exported; char *handle; struct zxdg_imported_v2 *parent; // xdg-foreign: own handle, foreign parent
    struct xdg_dialog_v1 *dialog;                                                       // modal child of that parent
    struct buf bufs[2];
    int32_t cfg_w, cfg_h, cfg_states, deco_mode;
    int32_t wm_caps;   // xdg_toplevel.wm_capabilities (v5) as bits: 1 window_menu, 2 maximize, 4 fullscreen, 8 minimize; -1 none sent
    int32_t geo_w, geo_h;             // window geometry set
    ahl_insets in; int32_t in_w, in_h;   // Android's surfaceInsets (the shadow around the window, part of its surface); size they are applied to
    struct out *out;   // the output a toplevel entered last (wl_surface.enter, W9)
    struct frame *fr;  // W2c: own shadow and resize band (a toplevel with its own header)
    struct win *next;
};
static struct win *wins, *ptr_win, *kb_win;   // kb_win: the toplevel that had the keyboard focus last (W9)

static JNIEnv *cur_env; // valid during nDispatch / calls from Java (main thread)
static jclass winClass;
static jmethodID midTouch;
static jmethodID midPointer, midKey, midFocus, midKeymap, midTextInput, midSelection, midPrimary;
static jmethodID midConfigure, midClose, midScale, midPopupConf, midPopupDone, midOutput;
static jmethodID midDrag;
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

static void dFree(void *p) { (void)p; }
static jlong scFinalizer(JNIEnv *env, jclass c) { (void)env; (void)c; return (jlong)(intptr_t)&dFree; }
// android.os.PerfettoTrace (MessageQueue touches it on every enqueue): perfetto SDK natives are not in the host
// libandroid_runtime; stand-ins = tracing off (as the Trace stand-ins in libahl_a3_rt), categories never enabled.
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

// ---- registry, xdg, output ----
static void wm_ping(void *d, struct xdg_wm_base *b, uint32_t s) { (void)d; xdg_wm_base_pong(b, s); }
static const struct xdg_wm_base_listener wm_l = {wm_ping};
static void shm_format(void *d, struct wl_shm *s, uint32_t f) { (void)d; (void)s; wlcomp_shm_format(f); }
static const struct wl_shm_listener shm_l = {shm_format};
// Every output of the desktop (W9). Android here has one display (A5): its values (out_w, out_h, out_scale, out_transform, log_w,
// refresh_mhz) are those of the current output, the one the toplevel that had the keyboard focus last is on (wl_surface.enter), before
// any enter the first bound; a change is a display change (WindowLayer.outputChanged, EVENT_DISPLAY_BASIC_CHANGED).
struct out { struct wl_output *o; int32_t w, h, scale, transform, refresh, log_w; struct out *next; };
static struct out *outs, *cur_out;
static struct zxdg_output_manager_v1 *xoman; static int32_t log_w;
static void out_take(struct out *o) {   // the output's values become the display's
    out_w = o->w; out_h = o->h; out_scale = o->scale; out_transform = o->transform; log_w = o->log_w;
    if (o->refresh > 0 && o->refresh != refresh_mhz) { refresh_mhz = o->refresh; vsync_mode(o->refresh); }
}
static void out_switch(struct out *o) {   // the current output is now o
    if (!o || o == cur_out) return;
    cur_out = o; out_take(o);
    if (opened) { (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midOutput); jcheck(); }
}
static void out_geom(void *d, struct wl_output *wo, int32_t x, int32_t y, int32_t pw, int32_t ph, int32_t sp, const char *mk, const char *md, int32_t tr) {
    (void)wo; (void)x; (void)y; (void)pw; (void)ph; (void)sp; (void)mk; (void)md; ((struct out *)d)->transform = tr;
}
static void out_mode(void *d, struct wl_output *wo, uint32_t fl, int32_t w, int32_t h, int32_t r) {
    (void)wo; struct out *o = d;
    if (fl & WL_OUTPUT_MODE_CURRENT) { o->w = w; o->h = h; if (r > 0) o->refresh = r; }
}
static void out_done(void *d, struct wl_output *wo) {   // all properties of a change are there (after nOpen's: the display changed)
    (void)wo; struct out *o = d;
    if (o != cur_out) return;
    out_take(o);
    if (opened) { (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midOutput); jcheck(); }
}
static void out_scalef(void *d, struct wl_output *wo, int32_t s) { (void)wo; ((struct out *)d)->scale = s; }
// the output's fractional scale: its mode over its logical size (the broker's proxy reads this along, broker/jni/wlfocus.c)
static void xo_pos(void *d, struct zxdg_output_v1 *x, int32_t l, int32_t t) { (void)d; (void)x; (void)l; (void)t; }
static void xo_size(void *d, struct zxdg_output_v1 *x, int32_t w, int32_t h) { (void)x; (void)h; ((struct out *)d)->log_w = w; if (d == cur_out) log_w = w; }
static void xo_done(void *d, struct zxdg_output_v1 *x) { (void)d; (void)x; }
static void xo_text(void *d, struct zxdg_output_v1 *x, const char *t) { (void)d; (void)x; (void)t; }
static const struct zxdg_output_v1_listener xo_l = {xo_pos, xo_size, xo_done, xo_text, xo_text};
static int32_t out_scale120(void) {
    int32_t w = out_transform & 1 ? out_h : out_w;
    return log_w > 0 && fsman ? (w * 120 + log_w / 2) / log_w : out_scale * 120;
}
static const struct wl_output_listener out_l = {out_geom, out_mode, out_done, out_scalef};
static void out_xdg(struct out *o) { if (xoman) zxdg_output_v1_add_listener(zxdg_output_manager_v1_get_xdg_output(xoman, o->o), &xo_l, o); }
static void out_bind(struct wl_registry *r, uint32_t name) {
    struct out *o = calloc(1, sizeof *o);
    o->scale = 1; o->o = wl_registry_bind(r, name, &wl_output_interface, 2); wl_output_add_listener(o->o, &out_l, o);
    o->next = outs; outs = o;
    if (!cur_out) cur_out = o;
    if (opened) out_xdg(o);   // a new output later (plugged in); those of the start get theirs in nOpen
}

// ---- pointer: events carry the id of the window under the pointer (surface-local logical coordinates) ----
static void call_pointer(int32_t type, wl_fixed_t x, wl_fixed_t y, int32_t arg) {
    vsync_kick();
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midPointer, (jint)(ptr_win ? ptr_win->id : -1), type,
                                     (jfloat)wl_fixed_to_double(x), (jfloat)wl_fixed_to_double(y), arg, (jlong)now_ns());
    jcheck();
}
static wl_fixed_t px_, py_;
// the desktop draws the pointer, in its own theme (cursor-shape-v1); without that protocol the compositor keeps what it shows
static struct wp_cursor_shape_manager_v1 *csman;
static struct wp_cursor_shape_device_v1 *csdev;
static uint32_t enter_serial;
static void cursor(struct wl_pointer *p, uint32_t shape) {   // wp_cursor_shape_device_v1.shape, 0: none
    if (!shape) { wl_pointer_set_cursor(p, enter_serial, NULL, 0, 0); return; }
    if (csman && !csdev) csdev = wp_cursor_shape_manager_v1_get_pointer(csman, p);
    if (csdev) wp_cursor_shape_device_v1_set_shape(csdev, enter_serial, shape);
}
static struct win *frame_ptr;   // the pointer is on this toplevel's resize band (W2c), not on a window of the app
static uint32_t frame_edge(struct win *w, wl_fixed_t fx, wl_fixed_t fy);
static uint32_t edge_cursor(uint32_t e);
static void frame_update(struct win *w);
// KWin gives no input to a subsurface outside the toplevel's own surface (measured, W2c): there the band lies inside the
// window's left, right and bottom edges (KWIN_BAND px; the top is the header's surface, moved from)
#define KWIN_BAND 4
static uint8_t in_edge;   // the pointer is on that inner band of ptr_win
static uint32_t inner_edge(struct win *w, wl_fixed_t fx, wl_fixed_t fy) {
    if (!kwin || !w || !w->fr || !w->tl || w->fr->states == -1) return 0;
    double x = wl_fixed_to_double(fx), y = wl_fixed_to_double(fy);
    int32_t lw = w->fr->lw, lh = w->fr->lh, c = KWIN_BAND + w->fr->r;
    uint32_t e = 0;
    if (y >= lh - KWIN_BAND) e |= XDG_TOPLEVEL_RESIZE_EDGE_BOTTOM;
    if (x < KWIN_BAND) e |= XDG_TOPLEVEL_RESIZE_EDGE_LEFT; else if (x >= lw - KWIN_BAND) e |= XDG_TOPLEVEL_RESIZE_EDGE_RIGHT;
    if (e == XDG_TOPLEVEL_RESIZE_EDGE_BOTTOM) { if (x < c) e |= XDG_TOPLEVEL_RESIZE_EDGE_LEFT; else if (x >= lw - c) e |= XDG_TOPLEVEL_RESIZE_EDGE_RIGHT; }
    else if (e && y >= lh - c) e |= XDG_TOPLEVEL_RESIZE_EDGE_BOTTOM;
    return e;
}
static void p_enter(void *d, struct wl_pointer *p, uint32_t serial, struct wl_surface *s, wl_fixed_t x, wl_fixed_t y) {
    (void)d; px_ = x; py_ = y;
    struct win *o = s ? wl_surface_get_user_data(s) : NULL;
    frame_ptr = o && o->fr && o->fr->s == s ? o : NULL;
    if (frame_ptr) { ptr_win = NULL; enter_serial = serial; cursor(p, edge_cursor(frame_edge(o, x, y))); return; }
    ptr_win = o;
    in_edge = inner_edge(o, x, y) != 0;
    if (in_edge) { enter_serial = serial; cursor(p, edge_cursor(inner_edge(o, x, y))); return; }
    enter_serial = serial; cursor(p, WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_DEFAULT);
    call_pointer(0, x, y, 0);
}
static void p_leave(void *d, struct wl_pointer *p, uint32_t serial, struct wl_surface *s) {
    (void)d; (void)p; (void)serial; (void)s;
    if (frame_ptr) { frame_ptr = NULL; return; }
    if (in_edge) { in_edge = 0; ptr_win = NULL; return; }   // (the app had its leave on the band already)
    call_pointer(1, px_, py_, 0); ptr_win = NULL;
}
static void p_motion(void *d, struct wl_pointer *p, uint32_t t, wl_fixed_t x, wl_fixed_t y) {
    (void)d; (void)t; px_ = x; py_ = y;
    if (frame_ptr) { cursor(p, edge_cursor(frame_edge(frame_ptr, x, y))); return; }
    uint32_t e = inner_edge(ptr_win, x, y);
    if (e) {
        if (!in_edge) { in_edge = 1; call_pointer(1, x, y, 0); }   // out of the app's view, onto the band
        cursor(p, edge_cursor(e)); return;
    }
    if (in_edge) { in_edge = 0; cursor(p, WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_DEFAULT); call_pointer(0, x, y, 0); }
    call_pointer(2, x, y, 0);
}
static void p_button(void *d, struct wl_pointer *p, uint32_t serial, uint32_t t, uint32_t b, uint32_t st) {
    (void)d; (void)p; (void)t; last_serial = serial;
    if (frame_ptr) {   // a press on the band: the desktop resizes the window from that edge (GTK: gtk_window_begin_resize_drag)
        uint32_t e = frame_edge(frame_ptr, px_, py_);
        if (st && b == 0x110 && e && seat) {
            fprintf(stderr, "wlwin: resize of %d from the band at %.0f,%.0f, edges %u\n", frame_ptr->id, wl_fixed_to_double(px_), wl_fixed_to_double(py_), e);
            xdg_toplevel_resize(frame_ptr->tl, seat, serial, e); wl_display_flush(dpy);
        }
        return;
    }
    if (in_edge) {
        uint32_t e = inner_edge(ptr_win, px_, py_);
        if (st && b == 0x110 && e && seat) {
            fprintf(stderr, "wlwin: resize of %d from the inner band at %.0f,%.0f, edges %u\n", ptr_win->id, wl_fixed_to_double(px_), wl_fixed_to_double(py_), e);
            xdg_toplevel_resize(ptr_win->tl, seat, serial, e); wl_display_flush(dpy);
        }
        return;
    }
    call_pointer(st ? 3 : 4, px_, py_, (int32_t)b);
}
static void p_axis(void *d, struct wl_pointer *p, uint32_t t, uint32_t axis, wl_fixed_t v) {
    (void)d; (void)p; (void)t;
    if (frame_ptr || in_edge) return;
    if (axis == WL_POINTER_AXIS_VERTICAL_SCROLL) call_pointer(5, px_, py_, (int32_t)(wl_fixed_to_double(v) * 100));
    else if (axis == WL_POINTER_AXIS_HORIZONTAL_SCROLL) call_pointer(6, px_, py_, (int32_t)(wl_fixed_to_double(v) * 100));
}
static void p_frame(void *d, struct wl_pointer *p) { (void)d; (void)p; }
static void p_axis_source(void *d, struct wl_pointer *p, uint32_t s) { (void)d; (void)p; (void)s; }
static void p_axis_stop(void *d, struct wl_pointer *p, uint32_t t, uint32_t a) { (void)d; (void)p; (void)t; (void)a; }
static void p_axis_discrete(void *d, struct wl_pointer *p, uint32_t a, int32_t v) { (void)d; (void)p; (void)a; (void)v; }
static const struct wl_pointer_listener ptr_l = {p_enter, p_leave, p_motion, p_button, p_axis, p_frame, p_axis_source, p_axis_stop, p_axis_discrete};

// ---- pointer capture (W8): pointer-constraints lock (oneshot: it ends when the window loses focus) + relative-pointer.
// To Java as pointer events: type 8 locked / 9 unlocked (arg = the window id), type 7 relative motion (x, y = the deltas
// without acceleration, as CursorInputMapper's in capture mode).
static struct zwp_pointer_constraints_v1 *constraints;
static struct zwp_relative_pointer_manager_v1 *relman;
// xdg-toplevel-icon (W6): the toplevel's icon as pixels; the size the desktop prefers (largest icon_size), 0 = none named
static struct xdg_toplevel_icon_manager_v1 *iconman;
static int32_t icon_pref;
static void icon_size(void *d, struct xdg_toplevel_icon_manager_v1 *m, int32_t s) { (void)d; (void)m; if (s > icon_pref) icon_pref = s; }
static void icon_done(void *d, struct xdg_toplevel_icon_manager_v1 *m) { (void)d; (void)m; }
static const struct xdg_toplevel_icon_manager_v1_listener icon_l = {icon_size, icon_done};
static struct zwp_relative_pointer_v1 *relptr;
static struct zwp_locked_pointer_v1 *lock;
static int32_t lock_win;
static void lk_locked(void *d, struct zwp_locked_pointer_v1 *l) { (void)l; call_pointer(8, px_, py_, (int32_t)(intptr_t)d); }
static void lk_unlocked(void *d, struct zwp_locked_pointer_v1 *l) {
    (void)l; zwp_locked_pointer_v1_destroy(lock); lock = NULL; lock_win = 0; call_pointer(9, px_, py_, (int32_t)(intptr_t)d);
}
static const struct zwp_locked_pointer_v1_listener lk_l = {lk_locked, lk_unlocked};
static void rp_motion(void *d, struct zwp_relative_pointer_v1 *r, uint32_t hi, uint32_t lo, wl_fixed_t dx, wl_fixed_t dy, wl_fixed_t ux, wl_fixed_t uy) {
    (void)d; (void)r; (void)hi; (void)lo; (void)dx; (void)dy;
    if (lock) call_pointer(7, ux, uy, 0);
}
static const struct zwp_relative_pointer_v1_listener rp_l = {rp_motion};
// on: lock the pointer to window id (false: the compositor has no pointer-constraints/relative-pointer); off: release
static jboolean nCapture(JNIEnv *env, jclass c, jint id, jboolean on) {
    (void)c; cur_env = env;
    struct win *w = find_win(id);
    if (lock) { zwp_locked_pointer_v1_destroy(lock); lock = NULL; lock_win = 0; }
    if (!on) { wl_display_flush(dpy); return JNI_TRUE; }
    if (!w || !constraints || !relman || !pointer) return JNI_FALSE;
    if (!relptr) { relptr = zwp_relative_pointer_manager_v1_get_relative_pointer(relman, pointer); zwp_relative_pointer_v1_add_listener(relptr, &rp_l, NULL); }
    lock = zwp_pointer_constraints_v1_lock_pointer(constraints, w->s, pointer, NULL, ZWP_POINTER_CONSTRAINTS_V1_LIFETIME_ONESHOT);
    zwp_locked_pointer_v1_add_listener(lock, &lk_l, (void *)(intptr_t)id);
    lock_win = id;
    wl_display_flush(dpy);
    return JNI_TRUE;
}

// ---- keymap: the compositor's xkb keymap; Java turns nKeymapTable() into an Android KeyCharacterMap ----
static struct xkb_context *xkbctx;
static struct xkb_keymap *xkbmap;
static uint32_t kb_group;   // the desktop's current layout (xkb group, from wl_keyboard.modifiers)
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
                if (kb_group >= xkb_keymap_num_layouts(km)) kb_group = 0;
                fprintf(stderr, "wlwin: xkb keymap %u bytes, layout %u \"%s\"\n", sz, kb_group, xkb_keymap_layout_get_name(km, kb_group));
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
// then the key's role: 'a'..'z' = level-1 keysym is that letter, -1 = ISO_Level3_Shift (AltGr), 0 = other. The current layout.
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
        xkb_state_update_mask(st, dep[s], 0, lck[s], 0, 0, kb_group);
        for (int32_t e = 0; e < 256; e++) t[e * 7 + s] = ks_char(xkb_state_key_get_one_sym(st, e + 8));
    }
    xkb_state_unref(st);
    for (int32_t e = 0; e < 256; e++) {
        const xkb_keysym_t *syms;
        int32_t n = xkb_keymap_key_get_syms_by_level(xkbmap, e + 8, kb_group, 0, &syms);
        xkb_keysym_t k = n > 0 ? xkb_keysym_to_lower(syms[0]) : 0;
        t[e * 7 + 6] = k >= XKB_KEY_a && k <= XKB_KEY_z ? (int32_t)k : k == XKB_KEY_ISO_Level3_Shift ? -1 : 0;
    }
    jintArray a = (*env)->NewIntArray(env, 256 * 7);
    (*env)->SetIntArrayRegion(env, a, 0, 256 * 7, t);
    return a;
}
static void k_enter(void *d, struct wl_keyboard *k, uint32_t s, struct wl_surface *sf, struct wl_array *keys) {
    (void)d; (void)k; (void)keys; last_serial = s; vsync_kick();
    struct win *w = sf ? wl_surface_get_user_data(sf) : NULL;
    if (w && w->role == ROLE_TOPLEVEL) { kb_win = w; out_switch(w->out); }   // the display: its output (W9)
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midFocus, (jint)surf_id(sf), JNI_TRUE); jcheck();
}
static void k_leave(void *d, struct wl_keyboard *k, uint32_t s, struct wl_surface *sf) {
    (void)d; (void)k; (void)s;
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midFocus, (jint)surf_id(sf), JNI_FALSE); jcheck();
}
static void k_key(void *d, struct wl_keyboard *k, uint32_t s, uint32_t t, uint32_t key, uint32_t st) {
    (void)d; (void)k; (void)t;
    last_serial = s; vsync_kick();
    // evdev key code; Java maps it with Generic.kl + the keymap-derived KeyCharacterMap
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midKey, (jint)key, (jint)st, (jlong)now_ns()); jcheck();
}
// the layout switched on the desktop (one keymap, another group): Java makes the key character map anew
static void k_mods(void *d, struct wl_keyboard *k, uint32_t s, uint32_t a, uint32_t b, uint32_t c, uint32_t g) {
    (void)d; (void)k; (void)s; (void)a; (void)b; (void)c;
    if (!xkbmap || g == kb_group || g >= xkb_keymap_num_layouts(xkbmap)) return;
    kb_group = g;
    fprintf(stderr, "wlwin: xkb layout %u \"%s\"\n", g, xkb_keymap_layout_get_name(xkbmap, g));
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midKeymap); jcheck();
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
static struct wl_data_offer *uri_offer;   // the newest offer with text/uri-list (files): a drag of it brings files (W10)
static struct wl_data_offer *ft_offer;    // the newest with a FileTransfer portal key (files, as a sandboxed app takes them)

static void off_offer(void *d, struct wl_data_offer *o, const char *mime) {
    (void)d;
    if (!strcmp(mime, "application/x-ahl-drag") && !wl_data_offer_get_user_data(o)) wl_data_offer_set_user_data(o, (void *)"application/x-ahl-drag");
    if (!strcmp(mime, "text/uri-list")) uri_offer = o;
    if (!strcmp(mime, "application/vnd.portal.filetransfer")) ft_offer = o;
    for (int32_t i = 0; i < 5; i++) {
        if (strcmp(mime, TEXT_MIMES[i])) continue;
        const char *cur = wl_data_offer_get_user_data(o);
        int32_t ci = 5;
        for (int32_t j = 0; cur && j < 5; j++) if (cur == TEXT_MIMES[j]) ci = j;
        if (i < ci && !(cur && !strcmp(cur, "application/x-ahl-drag"))) wl_data_offer_set_user_data(o, (void *)TEXT_MIMES[i]);
    }
}
static void off_actions(void *d, struct wl_data_offer *o, uint32_t a) { (void)d; (void)o; (void)a; }
static void off_action(void *d, struct wl_data_offer *o, uint32_t a) { (void)d; (void)o; (void)a; }
static const struct wl_data_offer_listener off_l = {off_offer, off_actions, off_action};
static void dd_data_offer(void *d, struct wl_data_device *dev, struct wl_data_offer *o) {
    (void)d; (void)dev; wl_data_offer_set_user_data(o, NULL); wl_data_offer_add_listener(o, &off_l, NULL);
}
// drag and drop into our windows (W10, Java Dnd): the offer of the drag over us, its text type, where it is
static struct wl_data_offer *dnd_offer;
static const char *dnd_mime;
static int32_t dnd_id = -1;
static wl_fixed_t dnd_x, dnd_y;
static void call_drag(int32_t type) {
    jstring m = type == 0 && dnd_mime ? (*cur_env)->NewStringUTF(cur_env, dnd_mime) : NULL;
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midDrag, (jint)type, (jint)dnd_id, (jfloat)wl_fixed_to_double(dnd_x), (jfloat)wl_fixed_to_double(dnd_y), m); jcheck();
    if (m) (*cur_env)->DeleteLocalRef(cur_env, m);
}
static void dnd_drop_offer(void) { if (dnd_offer) wl_data_offer_destroy(dnd_offer); if (uri_offer == dnd_offer) uri_offer = NULL; if (ft_offer == dnd_offer) ft_offer = NULL; dnd_offer = NULL; dnd_mime = NULL; dnd_id = -1; }
static void dd_enter(void *d, struct wl_data_device *dev, uint32_t s, struct wl_surface *sf, wl_fixed_t x, wl_fixed_t y, struct wl_data_offer *o) {
    (void)d; (void)dev;
    if (dnd_offer && dnd_offer != o) wl_data_offer_destroy(dnd_offer);
    dnd_offer = o; dnd_mime = o ? wl_data_offer_get_user_data(o) : NULL; dnd_id = surf_id(sf); dnd_x = x; dnd_y = y;
    if (o && o == uri_offer && !(dnd_mime && !strcmp(dnd_mime, "application/x-ahl-drag"))) dnd_mime = "text/uri-list";   // files before their text
    if (o && o == ft_offer && !(dnd_mime && !strcmp(dnd_mime, "application/x-ahl-drag"))) dnd_mime = "application/vnd.portal.filetransfer";   // the portal before paths a sandbox may not see
    if (o) {   // we take files or text, as a copy (version 3: without an action the desktop cancels the drop)
        wl_data_offer_accept(o, s, dnd_mime);
        wl_data_offer_set_actions(o, dnd_mime ? WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY : 0, WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY);
    }
    fprintf(stderr, "wlwin: drag enter on %d, text mime %s\n", dnd_id, dnd_mime ? dnd_mime : "-");
    call_drag(0);
}
static void dd_leave(void *d, struct wl_data_device *dev) {
    (void)d; (void)dev;
    if (dnd_id >= 0) call_drag(2);
    dnd_drop_offer();
}
static void dd_motion(void *d, struct wl_data_device *dev, uint32_t t, wl_fixed_t x, wl_fixed_t y) {
    (void)d; (void)dev; (void)t; dnd_x = x; dnd_y = y; if (dnd_id >= 0) call_drag(1);
}
static void dd_drop(void *d, struct wl_data_device *dev) { (void)d; (void)dev; if (dnd_id >= 0) call_drag(3); dnd_id = -1; }
static jstring read_offer(JNIEnv *env, struct wl_data_offer *o, const char *mime);
// drag from the app (W10, Dnd.start: View.startDragAndDrop -> IWindowSession.performDrag): our own drag source
static struct wl_data_source *drag_src;
static char *drag_text;
static jmethodID midDragSource;
static void ds_target(void *d, struct wl_data_source *s, const char *m) { (void)d; (void)s; (void)m; }
static void ds_send(void *d, struct wl_data_source *s, const char *mime, int32_t fd) {
    (void)d; (void)s;
    size_t n = drag_text ? strlen(drag_text) : 0, off = 0;
    while (off < n) { ssize_t w = write(fd, drag_text + off, n - off); if (w <= 0) break; off += (size_t)w; }
    fprintf(stderr, "wlwin: drag data sent as %s, %zu bytes\n", mime, off);
    close(fd);
}
static void ds_end(struct wl_data_source *s, int32_t how) {   // 0 cancelled, 1 finished (taken by the target)
    wl_data_source_destroy(s);
    if (s != drag_src) return;
    drag_src = NULL; free(drag_text); drag_text = NULL;
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midDragSource, (jint)how); jcheck();
}
static void ds_cancelled(void *d, struct wl_data_source *s) { (void)d; ds_end(s, 0); }
static void ds_performed(void *d, struct wl_data_source *s) { (void)d; (void)s; }
static void ds_finished(void *d, struct wl_data_source *s) { (void)d; ds_end(s, 1); }
static void ds_action(void *d, struct wl_data_source *s, uint32_t a) { (void)d; (void)s; (void)a; }
static const struct wl_data_source_listener ds_l = {ds_target, ds_send, ds_cancelled, ds_performed, ds_finished, ds_action};
// Dnd.start: a drag from surface id with the newest input serial (the press that holds the implicit grab); text: what other
// clients get (null: only an own type, so the drag stays with us, as a drag without DRAG_FLAG_GLOBAL on Android); icon: a
// surface id for the drag icon (0: none; the composer gets it with Gpu.bind), its point hotX, hotY under the pointer
static struct win *new_win(int32_t id, uint8_t role);
static jboolean nStartDrag(JNIEnv *env, jclass c, jint id, jstring text, jint icon, jint hotX, jint hotY) {
    (void)c;
    struct win *w = find_win(id), *ic = NULL;
    if (!ddm || !dd || !w) return JNI_FALSE;
    if (drag_src) { wl_data_source_destroy(drag_src); drag_src = NULL; free(drag_text); drag_text = NULL; }
    drag_src = wl_data_device_manager_create_data_source(ddm);
    wl_data_source_add_listener(drag_src, &ds_l, NULL);
    wl_data_source_offer(drag_src, "application/x-ahl-drag");
    if (text) {
        const char *u = (*env)->GetStringUTFChars(env, text, NULL);
        drag_text = strdup(u);
        (*env)->ReleaseStringUTFChars(env, text, u);
        for (int32_t i = 0; i < 5; i++) wl_data_source_offer(drag_src, TEXT_MIMES[i]);
    }
    wl_data_source_set_actions(drag_src, WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY);
    if (icon > 0) { ic = new_win(icon, ROLE_ICON); ic->configured = 1; if (comp_v >= 5) wl_surface_offset(ic->s, -hotX, -hotY); }
    wl_data_device_start_drag(dd, drag_src, w->s, ic ? ic->s : NULL, last_serial);
    wl_display_flush(dpy);
    fprintf(stderr, "wlwin: drag from %d with serial %u, text %s, icon %d at %d,%d\n", id, last_serial, drag_text ? "offered" : "not offered", icon, hotX, hotY);
    return JNI_TRUE;
}
// Dnd: the dropped offer's text (null: none)
static jstring nDragText(JNIEnv *env, jclass c) { (void)c; return dnd_offer && dnd_mime ? read_offer(env, dnd_offer, dnd_mime) : NULL; }
// Dnd: the target's reportDropResult: taken -> finish (version 3), then the offer is done
// Dnd.cancel: our drag ends (a destroyed source ends the desktop's drag)
static void nCancelDrag(JNIEnv *env, jclass c) {
    (void)env; (void)c;
    if (drag_src) { wl_data_source_destroy(drag_src); drag_src = NULL; free(drag_text); drag_text = NULL; wl_display_flush(dpy); }
}
static void nDragFinish(JNIEnv *env, jclass c, jboolean taken) {
    (void)env; (void)c;
    if (dnd_offer && taken) wl_data_offer_finish(dnd_offer);
    fprintf(stderr, "wlwin: drop %s\n", taken ? "finished" : "not taken");
    dnd_drop_offer();
    wl_display_flush(dpy);
}
static void dd_selection(void *d, struct wl_data_device *dev, struct wl_data_offer *o) {
    (void)d; (void)dev;
    if (sel_offer) wl_data_offer_destroy(sel_offer);
    if (uri_offer == sel_offer) uri_offer = NULL;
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
    return read_offer(env, sel_offer, sel_mime);
}
// the text of an offer (selection or drop) as the given type, read until its end (a second without data ends it too)
static jstring read_offer(JNIEnv *env, struct wl_data_offer *o, const char *mime) {
    int32_t p[2];
    if (pipe2(p, O_CLOEXEC)) return NULL;
    wl_data_offer_receive(o, mime, p[1]);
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
    jstring s = (*env)->NewStringUTF(env, b); // assumes valid UTF-8 without NUL (modified UTF-8 differs for those)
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

// ---- touch (W7): every event to Java (type 0 down, 1 up, 2 motion, 3 frame, 4 cancel, 5 the seat has touch: finger = 1/0);
// Java gathers a frame into MotionEvents as InputReader's MultiTouchInputMapper does (one sync = one event per change)
static void call_touch(int32_t win, int32_t type, int32_t finger, wl_fixed_t x, wl_fixed_t y) {
    if (type != 5) vsync_kick();   // 5 can come while connecting (nOpen), before the vsync thread
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midTouch, (jint)win, (jint)type, (jint)finger,
                                     (jfloat)wl_fixed_to_double(x), (jfloat)wl_fixed_to_double(y), (jlong)now_ns());
    jcheck();
}
static void t_down(void *d, struct wl_touch *t, uint32_t serial, uint32_t time, struct wl_surface *s, int32_t id, wl_fixed_t x, wl_fixed_t y) {
    (void)d; (void)t; (void)time; last_serial = serial;
    struct win *w = s ? wl_surface_get_user_data(s) : NULL;
    call_touch(w ? w->id : -1, 0, id, x, y);
}
static void t_up(void *d, struct wl_touch *t, uint32_t serial, uint32_t time, int32_t id) {
    (void)d; (void)t; (void)serial; (void)time; call_touch(-1, 1, id, 0, 0);
}
static void t_motion(void *d, struct wl_touch *t, uint32_t time, int32_t id, wl_fixed_t x, wl_fixed_t y) {
    (void)d; (void)t; (void)time; call_touch(-1, 2, id, x, y);
}
static void t_frame(void *d, struct wl_touch *t) { (void)d; (void)t; call_touch(-1, 3, 0, 0, 0); }
static void t_cancel(void *d, struct wl_touch *t) { (void)d; (void)t; call_touch(-1, 4, 0, 0, 0); }
static void t_shape(void *d, struct wl_touch *t, int32_t id, wl_fixed_t a, wl_fixed_t b) { (void)d; (void)t; (void)id; (void)a; (void)b; }
static void t_orientation(void *d, struct wl_touch *t, int32_t id, wl_fixed_t o) { (void)d; (void)t; (void)id; (void)o; }
static const struct wl_touch_listener touch_l = {t_down, t_up, t_motion, t_frame, t_cancel, t_shape, t_orientation};

// ---- stylus (W15): tablet-v2 tools; every event to Java (onStylus type: 0 proximity in (a: 0 pen, 1 eraser), 1 out, 2 down,
// 3 up, 4 motion x y, 5 pressure a 0..1, 6 tilt a b in degrees, 7 button a (1 BTN_STYLUS, 2 BTN_STYLUS2) b pressed, 8 frame);
// Java gathers a frame into MotionEvents as InputReader's TouchInputMapper does for a stylus
static struct zwp_tablet_manager_v2 *tabman;
static struct zwp_tablet_seat_v2 *tabseat;
static jmethodID midStylus;
static int32_t stylus_win = -1;
static void call_stylus(int32_t type, double x, double y, double a, double b) {
    vsync_kick();
    (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midStylus, (jint)stylus_win, (jint)type, (jfloat)x, (jfloat)y, (jfloat)a, (jfloat)b, (jlong)now_ns());
    jcheck();
}
static void tt_type(void *d, struct zwp_tablet_tool_v2 *t, uint32_t type) { (void)t; *(uint32_t *)d = type; }
static void tt_serial(void *d, struct zwp_tablet_tool_v2 *t, uint32_t hi, uint32_t lo) { (void)d; (void)t; (void)hi; (void)lo; }
static void tt_wacom(void *d, struct zwp_tablet_tool_v2 *t, uint32_t hi, uint32_t lo) { (void)d; (void)t; (void)hi; (void)lo; }
static void tt_cap(void *d, struct zwp_tablet_tool_v2 *t, uint32_t c) { (void)d; (void)t; (void)c; }
static void tt_done(void *d, struct zwp_tablet_tool_v2 *t) { (void)d; (void)t; }
static void tt_removed(void *d, struct zwp_tablet_tool_v2 *t) { free(d); zwp_tablet_tool_v2_destroy(t); }
static void tt_in(void *d, struct zwp_tablet_tool_v2 *t, uint32_t serial, struct zwp_tablet_v2 *tab, struct wl_surface *s) {
    (void)t; (void)tab; last_serial = serial; stylus_win = surf_id(s);
    call_stylus(0, 0, 0, *(uint32_t *)d == ZWP_TABLET_TOOL_V2_TYPE_ERASER ? 1 : 0, 0);
}
static void tt_out(void *d, struct zwp_tablet_tool_v2 *t) { (void)d; (void)t; call_stylus(1, 0, 0, 0, 0); }
static void tt_down(void *d, struct zwp_tablet_tool_v2 *t, uint32_t serial) { (void)d; (void)t; last_serial = serial; call_stylus(2, 0, 0, 0, 0); }
static void tt_up(void *d, struct zwp_tablet_tool_v2 *t) { (void)d; (void)t; call_stylus(3, 0, 0, 0, 0); }
static void tt_motion(void *d, struct zwp_tablet_tool_v2 *t, wl_fixed_t x, wl_fixed_t y) { (void)d; (void)t; call_stylus(4, wl_fixed_to_double(x), wl_fixed_to_double(y), 0, 0); }
static void tt_pressure(void *d, struct zwp_tablet_tool_v2 *t, uint32_t p) { (void)d; (void)t; call_stylus(5, 0, 0, p / 65535.0, 0); }
static void tt_distance(void *d, struct zwp_tablet_tool_v2 *t, uint32_t v) { (void)d; (void)t; (void)v; }
static void tt_tilt(void *d, struct zwp_tablet_tool_v2 *t, wl_fixed_t x, wl_fixed_t y) { (void)d; (void)t; call_stylus(6, 0, 0, wl_fixed_to_double(x), wl_fixed_to_double(y)); }
static void tt_rotation(void *d, struct zwp_tablet_tool_v2 *t, wl_fixed_t v) { (void)d; (void)t; (void)v; }
static void tt_slider(void *d, struct zwp_tablet_tool_v2 *t, int32_t v) { (void)d; (void)t; (void)v; }
static void tt_wheel(void *d, struct zwp_tablet_tool_v2 *t, wl_fixed_t a, int32_t c) { (void)d; (void)t; (void)a; (void)c; }
static void tt_button(void *d, struct zwp_tablet_tool_v2 *t, uint32_t serial, uint32_t button, uint32_t state) {
    (void)d; (void)t; last_serial = serial;
    if (button == 0x14b || button == 0x14c) call_stylus(7, 0, 0, button == 0x14b ? 1 : 2, state == ZWP_TABLET_TOOL_V2_BUTTON_STATE_PRESSED);   // BTN_STYLUS, BTN_STYLUS2
}
static void tt_frame(void *d, struct zwp_tablet_tool_v2 *t, uint32_t time) { (void)d; (void)t; (void)time; call_stylus(8, 0, 0, 0, 0); }
static const struct zwp_tablet_tool_v2_listener tool_l = {tt_type, tt_serial, tt_wacom, tt_cap, tt_done, tt_removed, tt_in, tt_out,
    tt_down, tt_up, tt_motion, tt_pressure, tt_distance, tt_tilt, tt_rotation, tt_slider, tt_wheel, tt_button, tt_frame};
static void ts_tablet(void *d, struct zwp_tablet_seat_v2 *s, struct zwp_tablet_v2 *t) { (void)d; (void)s; (void)t; }   // tablets: only their tools matter
static void ts_tool(void *d, struct zwp_tablet_seat_v2 *s, struct zwp_tablet_tool_v2 *t) {
    (void)d; (void)s; zwp_tablet_tool_v2_add_listener(t, &tool_l, calloc(1, sizeof(uint32_t)));
}
static void ts_pad(void *d, struct zwp_tablet_seat_v2 *s, struct zwp_tablet_pad_v2 *p) { (void)d; (void)s; zwp_tablet_pad_v2_destroy(p); }   // pads: not an Android input
static const struct zwp_tablet_seat_v2_listener tabseat_l = {ts_tablet, ts_tool, ts_pad};
static void tablet_seat(void) {
    if (!tabman || !seat || tabseat) return;
    tabseat = zwp_tablet_manager_v2_get_tablet_seat(tabman, seat);
    zwp_tablet_seat_v2_add_listener(tabseat, &tabseat_l, NULL);
}

static void seat_caps(void *d, struct wl_seat *s, uint32_t caps) {
    (void)d;
    int has = (caps & WL_SEAT_CAPABILITY_TOUCH) != 0;
    if (has && !touch) { touch = wl_seat_get_touch(s); wl_touch_add_listener(touch, &touch_l, NULL); call_touch(-1, 5, 1, 0, 0); }
    else if (!has && touch) { wl_touch_release(touch); touch = NULL; call_touch(-1, 5, 0, 0, 0); }
    if ((caps & WL_SEAT_CAPABILITY_POINTER) && !pointer) { pointer = wl_seat_get_pointer(s); wl_pointer_add_listener(pointer, &ptr_l, NULL); }
    if ((caps & WL_SEAT_CAPABILITY_KEYBOARD) && !keyboard) { keyboard = wl_seat_get_keyboard(s); wl_keyboard_add_listener(keyboard, &kbd_l, NULL); }
}
static void seat_name(void *d, struct wl_seat *s, const char *n) { (void)d; (void)s; (void)n; }
static const struct wl_seat_listener seat_l = {seat_caps, seat_name};

static uint32_t umin(uint32_t a, uint32_t b) { return a < b ? a : b; }
static void pres_clock_id(void *d, struct wp_presentation *p, uint32_t clk) { (void)d; (void)p; pres_clock = clk; }
static const struct wp_presentation_listener pres_l = {pres_clock_id};
static void reg_global(void *d, struct wl_registry *r, uint32_t name, const char *ifc, uint32_t v) {
    (void)d;
    if (!strcmp(ifc, "wl_compositor")) { comp_v = v < 5 ? v : 5; comp = wl_registry_bind(r, name, &wl_compositor_interface, comp_v); }   // 5: wl_surface.offset (drag icon)
    else if (!strcmp(ifc, "wl_subcompositor")) subcomp = wl_registry_bind(r, name, &wl_subcompositor_interface, 1);
    else if (!strcmp(ifc, "wl_shm")) { shm = wl_registry_bind(r, name, &wl_shm_interface, 1); wl_shm_add_listener(shm, &shm_l, NULL); }
    else if (!strcmp(ifc, "xdg_wm_base")) { wm = wl_registry_bind(r, name, &xdg_wm_base_interface, umin(v, 6)); xdg_wm_base_add_listener(wm, &wm_l, NULL); }
    else if (!strcmp(ifc, "wl_seat") && !seat) { seat = wl_registry_bind(r, name, &wl_seat_interface, 5); wl_seat_add_listener(seat, &seat_l, NULL); tablet_seat(); }
    else if (!strcmp(ifc, "zwp_tablet_manager_v2")) { tabman = wl_registry_bind(r, name, &zwp_tablet_manager_v2_interface, 1); tablet_seat(); }
    else if (!strcmp(ifc, "zwp_text_input_manager_v3")) tim = wl_registry_bind(r, name, &zwp_text_input_manager_v3_interface, 1);
    else if (!strcmp(ifc, "wl_data_device_manager")) ddm = wl_registry_bind(r, name, &wl_data_device_manager_interface, 3);
    else if (!strcmp(ifc, "zwp_primary_selection_device_manager_v1")) psm = wl_registry_bind(r, name, &zwp_primary_selection_device_manager_v1_interface, 1);
    else if (!strcmp(ifc, "zxdg_decoration_manager_v1")) decoman = wl_registry_bind(r, name, &zxdg_decoration_manager_v1_interface, 1);
    else if (!strcmp(ifc, "wp_fractional_scale_manager_v1")) fsman = wl_registry_bind(r, name, &wp_fractional_scale_manager_v1_interface, 1);
    else if (!strcmp(ifc, "wp_viewporter")) vpman = wl_registry_bind(r, name, &wp_viewporter_interface, 1);
    else if (!strcmp(ifc, "wp_presentation")) { pres = wl_registry_bind(r, name, &wp_presentation_interface, 1); wp_presentation_add_listener(pres, &pres_l, NULL); }
    else if (!strcmp(ifc, "zxdg_output_manager_v1")) xoman = wl_registry_bind(r, name, &zxdg_output_manager_v1_interface, v < 3 ? v : 3);
    else if (!strcmp(ifc, "xdg_activation_v1")) activation = wl_registry_bind(r, name, &xdg_activation_v1_interface, 1);
    else if (!strcmp(ifc, "wp_cursor_shape_manager_v1")) csman = wl_registry_bind(r, name, &wp_cursor_shape_manager_v1_interface, 1);
    else if (!strcmp(ifc, "zxdg_exporter_v2")) exporter = wl_registry_bind(r, name, &zxdg_exporter_v2_interface, 1);
    else if (!strcmp(ifc, "zxdg_importer_v2")) importer = wl_registry_bind(r, name, &zxdg_importer_v2_interface, 1);
    else if (!strcmp(ifc, "xdg_wm_dialog_v1")) dialogman = wl_registry_bind(r, name, &xdg_wm_dialog_v1_interface, 1);
    else if (!strcmp(ifc, "zwp_pointer_constraints_v1")) constraints = wl_registry_bind(r, name, &zwp_pointer_constraints_v1_interface, 1);
    else if (!strcmp(ifc, "zwp_relative_pointer_manager_v1")) relman = wl_registry_bind(r, name, &zwp_relative_pointer_manager_v1_interface, 1);
    else if (!strcmp(ifc, "xdg_toplevel_icon_manager_v1")) { iconman = wl_registry_bind(r, name, &xdg_toplevel_icon_manager_v1_interface, 1); xdg_toplevel_icon_manager_v1_add_listener(iconman, &icon_l, NULL); }
    else if (!strcmp(ifc, "org_kde_kwin_appmenu_manager") || !strcmp(ifc, "org_kde_kwin_server_decoration_palette_manager")) kwin = 1;
    else if (!strcmp(ifc, "wl_output")) out_bind(r, name);   // every output (W9)
    else wlcomp_global(r, name, ifc, v);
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
    vsync_kick();
    w->configured = 1;
    if (w->role == ROLE_TOPLEVEL)
        (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midConfigure, (jint)w->id, (jint)w->cfg_w, (jint)w->cfg_h, (jint)w->cfg_states, (jint)w->deco_mode);
    else
        (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midPopupConf, (jint)w->id, (jint)w->cfg_w, (jint)w->cfg_h, (jint)w->cfg_states, (jint)w->deco_mode);
    jcheck();
}
static const struct xdg_surface_listener xs_l = {xs_configure};
// states as bits: 1 maximized, 2 fullscreen, 4 resizing, 8 activated, 16 suspended (xdg_wm_base 6: minimized, or hidden as the compositor sees it)
static void tl_configure(void *d, struct xdg_toplevel *t, int32_t w, int32_t h, struct wl_array *st) {
    (void)t; struct win *x = d;
    x->cfg_w = w; x->cfg_h = h; x->cfg_states = 0;
    uint32_t *s;
    wl_array_for_each(s, st) {
        if (*s == XDG_TOPLEVEL_STATE_MAXIMIZED) x->cfg_states |= 1;
        else if (*s == XDG_TOPLEVEL_STATE_FULLSCREEN) x->cfg_states |= 2;
        else if (*s == XDG_TOPLEVEL_STATE_RESIZING) x->cfg_states |= 4;
        else if (*s == XDG_TOPLEVEL_STATE_ACTIVATED) x->cfg_states |= 8;
        else if (*s == XDG_TOPLEVEL_STATE_SUSPENDED) x->cfg_states |= 16;
        else if (*s >= XDG_TOPLEVEL_STATE_TILED_LEFT && *s <= XDG_TOPLEVEL_STATE_TILED_BOTTOM) x->cfg_states |= 32;
    }
    frame_update(x);   // focused or not, maximized (W2c)
}
static void tl_close(void *d, struct xdg_toplevel *t) {
    (void)t; (*cur_env)->CallStaticVoidMethod(cur_env, winClass, midClose, (jint)((struct win *)d)->id); jcheck();
}
static void tl_bounds(void *d, struct xdg_toplevel *t, int32_t w, int32_t h) { (void)d; (void)t; (void)w; (void)h; }
static void tl_caps(void *d, struct xdg_toplevel *t, struct wl_array *c) {
    (void)t; struct win *x = d; uint32_t *s;
    x->wm_caps = 0;
    wl_array_for_each(s, c) {
        if (*s == XDG_TOPLEVEL_WM_CAPABILITIES_WINDOW_MENU) x->wm_caps |= 1;
        else if (*s == XDG_TOPLEVEL_WM_CAPABILITIES_MAXIMIZE) x->wm_caps |= 2;
        else if (*s == XDG_TOPLEVEL_WM_CAPABILITIES_FULLSCREEN) x->wm_caps |= 4;
        else if (*s == XDG_TOPLEVEL_WM_CAPABILITIES_MINIMIZE) x->wm_caps |= 8;
    }
}
// what the desktop offers this toplevel (wm_capabilities bits, -1: it sent none)
static jint nWmCaps(JNIEnv *env, jclass c, jint id) { (void)env; (void)c; struct win *w = find_win(id); return w ? w->wm_caps : -1; }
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
    int32_t fd = memfd_create("ahl-shm", MFD_CLOEXEC);
    if (fd < 0 || ftruncate(fd, size)) { if (fd >= 0) close(fd); return 0; }
    uint8_t *mem = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (mem == MAP_FAILED) { close(fd); return 0; }
    struct wl_shm_pool *pool = wl_shm_create_pool(shm, fd, size);
    b->b = wl_shm_pool_create_buffer(pool, 0, w, h, stride, WL_SHM_FORMAT_ARGB8888);
    wl_buffer_add_listener(b->b, &buf_l, b);
    wl_shm_pool_destroy(pool);
    close(fd);
    b->px = mem; b->w = w; b->h = h; b->size = size; b->busy = 0;
    return 1;
}

// a toplevel on an output (W9): the display follows it if it had the keyboard focus last or none had it yet
static void sf_enter(void *d, struct wl_surface *s, struct wl_output *wo) {
    (void)s; struct win *w = d; struct out *o = wo ? wl_output_get_user_data(wo) : NULL;
    if (w->role != ROLE_TOPLEVEL || !o) return;
    w->out = o;
    if (!kb_win || kb_win == w) out_switch(o);
}
static void sf_leave(void *d, struct wl_surface *s, struct wl_output *wo) { (void)d; (void)s; (void)wo; }
static const struct wl_surface_listener sf_l = {sf_enter, sf_leave};

static struct win *new_win(int32_t id, uint8_t role) {
    struct win *w = calloc(1, sizeof *w);
    w->id = id; w->role = role; w->wm_caps = -1;
    w->s = wl_compositor_create_surface(comp);
    wl_surface_add_listener(w->s, &sf_l, w);   // also its user data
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
        zxdg_toplevel_decoration_v1_set_mode(w->deco, deco_pref);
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
// xdg_toplevel.set_minimized (Activity.moveTaskToBack): the desktop hides the window; it answers with "suspended" (xdg_wm_base 6), if at all
static void nMinimize(JNIEnv *env, jclass c, jint id) {
    (void)env; (void)c; struct win *w = find_win(id);
    if (!w || !w->tl) return;
    xdg_toplevel_set_minimized(w->tl);
    wl_display_flush(dpy);
}
// our own app header (W2): what its buttons and drags ask of the desktop (xdg-shell requests; move, resize and the
// window menu need the serial of the input that started them). OP: 1 move, 2 resize (ARG = xdg_toplevel resize edges),
// 3 maximize, 4 unmaximize, 5 window menu at ARG = x << 16 | y (surface-local, logical)
static void nToplevelOp(JNIEnv *env, jclass c, jint id, jint op, jint arg) {
    (void)env; (void)c; struct win *w = find_win(id);
    if (!w || !w->tl) return;
    switch (op) {
        case 1: if (seat) xdg_toplevel_move(w->tl, seat, last_serial); break;
        case 2: if (seat) xdg_toplevel_resize(w->tl, seat, last_serial, (uint32_t)arg); break;
        case 3: xdg_toplevel_set_maximized(w->tl); break;
        case 4: xdg_toplevel_unset_maximized(w->tl); break;
        case 5: if (seat) xdg_toplevel_show_window_menu(w->tl, seat, last_serial, (arg >> 16) & 0xffff, arg & 0xffff); break;
        case 6: xdg_toplevel_set_fullscreen(w->tl, NULL); break;   // Activity.requestFullscreenMode: on the output the desktop picks
        case 7: xdg_toplevel_unset_fullscreen(w->tl); break;
    }
    wl_display_flush(dpy);
}
// the decoration mode new toplevels ask for (A3: an app with Back in its window bar draws its own header, also under KDE)
static void nDecorationMode(JNIEnv *env, jclass c, jboolean client) {
    (void)env; (void)c; deco_pref = client ? ZXDG_TOPLEVEL_DECORATION_V1_MODE_CLIENT_SIDE : ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE;
}
static jboolean nKwin(JNIEnv *env, jclass c) { (void)env; (void)c; return kwin ? JNI_TRUE : JNI_FALSE; }
// the icon size the desktop prefers, 0 if it names none, -1 without xdg-toplevel-icon
static jint nIconSize(JNIEnv *env, jclass c) { (void)env; (void)c; return iconman ? icon_pref : -1; }
// the toplevel's icon: SIZE x SIZE pixels as Android's ARGB_8888 bitmap memory (premultiplied R, G, B, A bytes);
// the buffer is only needed until the icon object is gone, which the toplevel keeps after set_icon
static jboolean nSetIcon(JNIEnv *env, jclass c, jint id, jbyteArray rgba, jint size) {
    (void)c; struct win *w = find_win(id);
    if (!iconman || !w || !w->tl || size <= 0 || (*env)->GetArrayLength(env, rgba) != size * size * 4) return JNI_FALSE;
    struct buf b = {0};
    if (!buf_alloc(&b, size, size)) return JNI_FALSE;
    jbyte *p = (*env)->GetByteArrayElements(env, rgba, NULL);
    for (int32_t i = 0; i < size * size * 4; i += 4) {   // wl_shm ARGB8888 in memory: B, G, R, A
        b.px[i] = p[i + 2]; b.px[i + 1] = p[i + 1]; b.px[i + 2] = p[i]; b.px[i + 3] = p[i + 3];
    }
    (*env)->ReleaseByteArrayElements(env, rgba, p, JNI_ABORT);
    struct xdg_toplevel_icon_v1 *icon = xdg_toplevel_icon_manager_v1_create_icon(iconman);
    xdg_toplevel_icon_v1_add_buffer(icon, b.b, 1);
    xdg_toplevel_icon_manager_v1_set_icon(iconman, w->tl, icon);
    xdg_toplevel_icon_v1_destroy(icon);
    buf_free(&b);
    wl_display_flush(dpy);
    return JNI_TRUE;
}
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
// the position only, applied with the parent's next commit (its next frame): a commit of the parent here, in the middle of
// a resize, would show its old buffer with the new configure (our navigation bar at the bottom edge, A3)
static void nSubPosNext(JNIEnv *env, jclass c, jint id, jint x, jint y) {
    (void)env; (void)c; struct win *w = find_win(id);
    if (!w || !w->sub) return;
    wl_subsurface_set_position(w->sub, x, y);
}
static void nSubBelow(JNIEnv *env, jclass c, jint id, jint siblingId, jint parentId) {
    (void)env; (void)c; struct win *w = find_win(id), *s = find_win(siblingId), *p = find_win(parentId);
    if (!w || !w->sub || !s || !s->sub || !p) return;
    wl_subsurface_place_below(w->sub, s->s);
    wl_surface_commit(p->s);
    wl_display_flush(dpy);
}
// our header and navigation bar over an activity window placed after them (WMShell's caption lies over all windows of the task)
static void nSubAbove(JNIEnv *env, jclass c, jint id, jint siblingId, jint parentId) {
    (void)env; (void)c; struct win *w = find_win(id), *s = find_win(siblingId), *p = find_win(parentId);
    if (!w || !w->sub || !s || !s->sub || !p) return;
    wl_subsurface_place_above(w->sub, s->s);
    wl_surface_commit(p->s);
    wl_display_flush(dpy);
}
// a surface that takes no pointer input (not-touchable window: toast); applied with its next commit
static void nCursor(JNIEnv *env, jclass c, jint shape) {
    (void)env; (void)c;
    if (pointer && ptr_win) { cursor(pointer, (uint32_t)shape); wl_display_flush(dpy); }
}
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

// The shadow of a window around its frame belongs to its surface (LayoutParams.surfaceInsets). The window geometry of a panel and
// what takes input of a panel or layer are the frame; a toplevel shows the frame only (its shadow is the desktop's).
static void nInsets(JNIEnv *env, jclass c, jint id, jint l, jint t, jint r, jint b, jint scale120) {
    (void)env; (void)c; struct win *w = find_win(id);
    ahl_insets in = {l, t, r, b, scale120};
    if (!w || !memcmp(&in, &w->in, sizeof in)) return;
    w->in = in;
    w->geo_w = w->in_w = 0;
}
#define LOGICAL(in, v) (((v) * 120 + (in)->scale120 / 2) / (in)->scale120)
static void input_frame(struct win *x, int32_t lw, int32_t lh) {
    ahl_insets *i = &x->in;
    if (!i->scale120 || (x->in_w == lw && x->in_h == lh)) return;
    struct wl_region *r = NULL;
    if (i->left || i->top || i->right || i->bottom) {
        r = wl_compositor_create_region(comp);
        wl_region_add(r, LOGICAL(i, i->left), LOGICAL(i, i->top), lw - LOGICAL(i, i->left + i->right), lh - LOGICAL(i, i->top + i->bottom));
    }
    wl_surface_set_input_region(x->s, r);
    if (r) wl_region_destroy(r);
    x->in_w = lw; x->in_h = lh;
}

// the window is its own surface: what SurfaceViews, dim layers and panels put outside of it does not count (xdg_surface's default
// is all subsurfaces, so the compositor would take them for a larger window); applied with the next commit
static void set_geometry(struct win *x, int32_t lw, int32_t lh) {
    if (!x->xs || lw <= 0 || lh <= 0 || (x->geo_w == lw && x->geo_h == lh)) return;
    const ahl_insets *i = &x->in;
    if (x->role == ROLE_POPUP && i->scale120)
        xdg_surface_set_window_geometry(x->xs, LOGICAL(i, i->left), LOGICAL(i, i->top), lw - LOGICAL(i, i->left + i->right), lh - LOGICAL(i, i->top + i->bottom));
    else xdg_surface_set_window_geometry(x->xs, 0, 0, lw, lh);
    x->geo_w = lw; x->geo_h = lh;
}

// ---- W2c: shadow, round corners and resize band of a toplevel with its own header (struct frame)
// the signed distance of (x, y) to a rectangle with round corners (half sizes hw, hh, radius r) around (0, 0): < 0 inside
static double sd_round(double x, double y, double hw, double hh, double r) {
    double qx = fabs(x) - hw + r, qy = fabs(y) - hh + r;
    double ox = qx > 0 ? qx : 0, oy = qy > 0 ? qy : 0, in = qx > qy ? qx : qy;
    return sqrt(ox * ox + oy * oy) + (in < 0 ? in : 0) - r;
}
static uint32_t frame_edge(struct win *w, wl_fixed_t fx, wl_fixed_t fy) {
    struct frame *f = w->fr;
    double x = wl_fixed_to_double(fx) - f->m, y = wl_fixed_to_double(fy) - f->m;
    int32_t c = f->band + f->r;   // the corners' part of the edges
    uint32_t e = 0;
    if (y < 0) e |= XDG_TOPLEVEL_RESIZE_EDGE_TOP; else if (y >= f->lh) e |= XDG_TOPLEVEL_RESIZE_EDGE_BOTTOM;
    if (x < 0) e |= XDG_TOPLEVEL_RESIZE_EDGE_LEFT; else if (x >= f->lw) e |= XDG_TOPLEVEL_RESIZE_EDGE_RIGHT;
    if (e == XDG_TOPLEVEL_RESIZE_EDGE_TOP || e == XDG_TOPLEVEL_RESIZE_EDGE_BOTTOM) {
        if (x < c) e |= XDG_TOPLEVEL_RESIZE_EDGE_LEFT; else if (x >= f->lw - c) e |= XDG_TOPLEVEL_RESIZE_EDGE_RIGHT;
    } else if (e == XDG_TOPLEVEL_RESIZE_EDGE_LEFT || e == XDG_TOPLEVEL_RESIZE_EDGE_RIGHT) {
        if (y < c) e |= XDG_TOPLEVEL_RESIZE_EDGE_TOP; else if (y >= f->lh - c) e |= XDG_TOPLEVEL_RESIZE_EDGE_BOTTOM;
    }
    return e;
}
static uint32_t edge_cursor(uint32_t e) {
    switch (e) {
        case XDG_TOPLEVEL_RESIZE_EDGE_TOP: return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_N_RESIZE;
        case XDG_TOPLEVEL_RESIZE_EDGE_BOTTOM: return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_S_RESIZE;
        case XDG_TOPLEVEL_RESIZE_EDGE_LEFT: return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_W_RESIZE;
        case XDG_TOPLEVEL_RESIZE_EDGE_RIGHT: return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_E_RESIZE;
        case XDG_TOPLEVEL_RESIZE_EDGE_TOP_LEFT: return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_NW_RESIZE;
        case XDG_TOPLEVEL_RESIZE_EDGE_TOP_RIGHT: return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_NE_RESIZE;
        case XDG_TOPLEVEL_RESIZE_EDGE_BOTTOM_LEFT: return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_SW_RESIZE;
        case XDG_TOPLEVEL_RESIZE_EDGE_BOTTOM_RIGHT: return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_SE_RESIZE;
    }
    return WP_CURSOR_SHAPE_DEVICE_V1_SHAPE_DEFAULT;
}
// draws the shadow for the window's size and state: CSS box-shadows (a blur as a Gaussian of sigma blur / 2, as GTK and
// browsers draw it) of the window's shape with round corners, outside that shape only; none maximized, fullscreen or tiled
static void frame_update(struct win *w) {
    struct frame *f = w->fr;
    if (!f || w->geo_w <= 0 || w->geo_h <= 0) return;
    int32_t lw = w->geo_w, lh = w->geo_h, sc = (out_scale120() + 119) / 120, st = w->cfg_states & (1 | 2 | 32) ? -1 : (w->cfg_states & 8) ? 8 : 0;
    if (sc < 1) sc = 1;
    if (f->lw == lw && f->lh == lh && f->states == st && f->scale == sc) return;
    f->lw = lw; f->lh = lh; f->states = st; f->scale = sc;
    struct wl_region *in = wl_compositor_create_region(comp);
    if (st == -1) {   // no shadow, no band: the desktop's edges of the screen
        wl_surface_attach(f->s, NULL, 0, 0);
        wl_surface_set_input_region(f->s, in); wl_region_destroy(in);
        wl_surface_commit(f->s);
        buf_free(&f->b);
        return;
    }
    int32_t m = f->m, bw = (lw + 2 * m) * sc, bh = (lh + 2 * m) * sc;
    struct buf old = f->b;
    if (!buf_alloc(&f->b, bw, bh)) { f->b = old; wl_region_destroy(in); return; }
    const int32_t *sh = f->sh[st ? 0 : 1];
    double hw = lw / 2.0, hh = lh / 2.0;
    for (int32_t py = 0; py < bh; py++) {
        uint32_t *row = (uint32_t *)(f->b.px + (size_t)py * bw * 4);
        double y = (py + 0.5) / sc - m - hh;
        for (int32_t px = 0; px < bw; px++) {
            double x = (px + 0.5) / sc - m - hw;
            double dw = sd_round(x, y, hw, hh, f->r);
            double cover = dw >= 0.5 ? 1 : dw <= -0.5 ? 0 : dw + 0.5;   // outside the window's shape (anti-aliased)
            double keep = 1;   // 1 - alpha of the shadows over each other
            for (int32_t i = 0; i < 3 && cover > 0; i++) {
                const int32_t *l = sh + 4 * i;
                if (!l[3]) continue;
                double d = sd_round(x, y - l[0], hw + l[2], hh + l[2], f->r + l[2] > 0 ? f->r + l[2] : 0), a;
                if (l[1] > 0) a = 0.5 * erfc(d / (l[1] / 2.0 * M_SQRT2));
                else a = d >= 0.5 ? 0 : d <= -0.5 ? 1 : 0.5 - d;
                keep *= 1 - a * l[3] / 255.0;
            }
            double sa = (1 - keep) * cover;   // black, premultiplied
            uint32_t ln = f->line[st ? 0 : 1];
            double lc = ln ? cover * (dw >= 1.5 ? 0 : dw <= 0.5 ? 1 : 1.5 - dw) * (ln >> 24) / 255.0 : 0;   // the outline over it
            double o = sa * (1 - lc) + lc;
            row[px] = (uint32_t)(o * 255 + 0.5) << 24 | (uint32_t)(((ln >> 16) & 255) * lc + 0.5) << 16
                      | (uint32_t)(((ln >> 8) & 255) * lc + 0.5) << 8 | (uint32_t)((ln & 255) * lc + 0.5);
        }
    }
    wl_surface_attach(f->s, f->b.b, 0, 0);
    wl_surface_damage_buffer(f->s, 0, 0, bw, bh);
    if (f->vp) wp_viewport_set_destination(f->vp, lw + 2 * m, lh + 2 * m); else wl_surface_set_buffer_scale(f->s, sc);
    if (f->band > 0) {   // the band around the window, not the window
        int32_t b = f->band < m ? f->band : m;
        wl_region_add(in, m - b, m - b, lw + 2 * b, lh + 2 * b);
        wl_region_subtract(in, m, m, lw, lh);
    }
    wl_surface_set_input_region(f->s, in); wl_region_destroy(in);
    wl_surface_commit(f->s);
    buf_free(&old);   // (the desktop has its contents: shm, damaged and committed)
    wl_display_flush(dpy);
}
// the frame of a toplevel (Caption, W2c): SPEC = radius, band, then 12 values each focused and unfocused (3 shadows: y offset,
// blur, spread, alpha 0..255), logical px, then the outline focused and unfocused (ARGB, 0: none); null: none
static void nFrame(JNIEnv *env, jclass c, jint id, jintArray spec) {
    (void)c; struct win *w = find_win(id);
    if (!w || !w->tl) return;
    if (w->fr) {
        if (frame_ptr == w) frame_ptr = NULL;
        if (w->fr->vp) wp_viewport_destroy(w->fr->vp);
        wl_subsurface_destroy(w->fr->sub); wl_surface_destroy(w->fr->s); buf_free(&w->fr->b);
        free(w->fr); w->fr = NULL;
    }
    if (!spec || (*env)->GetArrayLength(env, spec) != 28 || !subcomp) { wl_display_flush(dpy); return; }
    struct frame *f = calloc(1, sizeof *f);
    jint v[28]; (*env)->GetIntArrayRegion(env, spec, 0, 28, v);
    f->line[0] = (uint32_t)v[26]; f->line[1] = (uint32_t)v[27];
    f->r = v[0]; f->band = v[1]; f->m = v[1] > 2 ? v[1] : 2;
    for (int32_t i = 0; i < 24; i++) f->sh[i / 12][i % 12] = v[2 + i];
    for (int32_t i = 0; i < 6; i++) {   // the margin: as far as a shadow reaches (3 sigma of the blur)
        const int32_t *l = f->sh[i / 3] + 4 * (i % 3);
        int32_t reach = (l[3] ? l[1] * 3 / 2 + l[2] + (l[0] < 0 ? -l[0] : l[0]) : 0);
        if (reach > f->m) f->m = reach;
    }
    f->s = wl_compositor_create_surface(comp);
    wl_proxy_set_user_data((struct wl_proxy *)f->s, w);   // (pointer events: frame_ptr)
    if (vpman) f->vp = wp_viewporter_get_viewport(vpman, f->s);
    f->sub = wl_subcompositor_get_subsurface(subcomp, f->s, w->s);
    wl_subsurface_set_position(f->sub, -f->m, -f->m);
    wl_subsurface_place_below(f->sub, w->s);
    wl_subsurface_set_desync(f->sub);
    w->fr = f;
    frame_update(w);
    // position and place below are the toplevel's state, applied with its commit (as nSub): until the app's next frame the
    // frame lay at 0,0 above the window and its band took the header's top (W2c: a click on Close resized the window)
    wl_surface_commit(w->s);
    wl_display_flush(dpy);
}

static void nDestroy(JNIEnv *env, jclass c, jint id) {
    (void)env; (void)c;
    struct win *w = find_win(id), **pp = &wins;
    if (!w) return;
    while (*pp != w) pp = &(*pp)->next;
    *pp = w->next;
    vsync_forget(w->s);
    if (ptr_win == w) { ptr_win = NULL; in_edge = 0; }
    if (kb_win == w) kb_win = NULL;
    if (w->fr) nFrame(env, c, id, NULL);
    if (lock && lock_win == w->id) { zwp_locked_pointer_v1_destroy(lock); lock = NULL; lock_win = 0; }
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

// the composer (wlcomp.c): the wl_surface of a window (main thread); its logical size, with its next commit
struct wl_surface *wlcomp_window(int32_t id, struct wp_viewport **vp) {
    struct win *w = find_win(id);
    if (!w || !w->configured) return NULL;
    *vp = w->vp;
    return w->s;
}
void wlcomp_shown(struct wl_surface *s, int32_t lw, int32_t lh) {
    struct win *w = wl_surface_get_user_data(s);
    if (!w) return;
    set_geometry(w, lw, lh);
    if (w->role != ROLE_TOPLEVEL) input_frame(w, lw, lh);
    frame_update(w);
    w->mapped = 1;
}
const ahl_insets *wlcomp_crop(struct wl_surface *s) {
    struct win *w = wl_surface_get_user_data(s);
    return w && w->role == ROLE_TOPLEVEL && (w->in.left || w->in.top || w->in.right || w->in.bottom) ? &w->in : NULL;
}

static jint nOpen(JNIEnv *env, jclass c) {
    (void)c;
    cur_env = env;
    dpy = wl_display_connect(NULL);
    if (!dpy) { fprintf(stderr, "wlwin: no wayland display\n"); return -1; }
    wl_registry_add_listener(wl_display_get_registry(dpy), &reg_l, NULL);
    wl_display_roundtrip(dpy);
    for (struct out *o = outs; o; o = o->next) out_xdg(o);
    wl_display_roundtrip(dpy); // seat capabilities, shm formats, output mode
    if (tim && seat) { ti = zwp_text_input_manager_v3_get_text_input(tim, seat); zwp_text_input_v3_add_listener(ti, &ti_l, NULL); }
    if (ddm && seat) { dd = wl_data_device_manager_get_data_device(ddm, seat); wl_data_device_add_listener(dd, &dd_l, NULL); }
    if (psm && seat) { psd = zwp_primary_selection_device_manager_v1_get_device(psm, seat); zwp_primary_selection_device_v1_add_listener(psd, &psd_l, NULL); }
    fprintf(stderr, "wlwin: output %dx%d scale %d refresh %d mHz; xdg_wm_base v%u, subcompositor %s, xdg-decoration %s, fractional-scale %s, "
            "viewporter %s, text-input-v3 %s, data device %s, primary selection %s, touch %s, KWin %s\n", out_w, out_h, out_scale, refresh_mhz,
            wm ? xdg_wm_base_get_version(wm) : 0, subcomp ? "yes" : "no", decoman ? "yes" : "no", fsman ? "yes" : "no",
            vpman ? "yes" : "no", ti ? "yes" : "no", dd ? "yes" : "no", psd ? "yes" : "no", touch ? "yes" : "no", kwin ? "yes" : "no");
    if (!comp || !wm || !shm) return -1;
    wfd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    wlcomp_open(dpy, comp, subcomp, shm, vpman, wfd);
    vsync_open(dpy, pres_clock == CLOCK_MONOTONIC ? pres : NULL, wfd);
    ep = epoll_create1(EPOLL_CLOEXEC);
    struct epoll_event e1 = {.events = EPOLLIN, .data.u32 = 1}, e2 = {.events = EPOLLIN, .data.u32 = 2};
    epoll_ctl(ep, EPOLL_CTL_ADD, wl_display_get_fd(dpy), &e1);
    epoll_ctl(ep, EPOLL_CTL_ADD, wfd, &e2);
    wl_display_flush(dpy);
    opened = 1;
    return ep;
}
static jintArray nOutput(JNIEnv *env, jclass c) {
    (void)c; jint v[6] = {out_w, out_h, vsync_refresh_mhz(), out_scale, out_transform, out_scale120()};
    jintArray a = (*env)->NewIntArray(env, 6); (*env)->SetIntArrayRegion(env, a, 0, 6, v); return a;
}

void ahl_output(int32_t out[5]) { out[0] = out_w; out[1] = out_h; out[2] = vsync_refresh_mhz(); out[3] = out_scale; out[4] = out_transform; }
// for Vulkan
struct wl_display *wlwin_display(void) { return dpy; }

static void nDispatch(JNIEnv *env, jclass c) {
    (void)c;
    static int32_t shown_mhz;
    cur_env = env;
    struct epoll_event ev[2];
    int32_t n = epoll_wait(ep, ev, 2, 0);
    for (int32_t i = 0; i < n; i++) {
        if (ev[i].data.u32 == 2) {
            uint64_t x;
            if (read(wfd, &x, sizeof x) != sizeof x) continue;
            int32_t mhz = vsync_refresh_mhz();
            if (mhz != shown_mhz) { shown_mhz = mhz; (*env)->CallStaticVoidMethod(env, winClass, midOutput); jcheck(); }
        }
    }
    while (wl_display_prepare_read(dpy) != 0) wl_display_dispatch_pending(dpy);
    wl_display_flush(dpy);
    struct pollfd p = {wl_display_get_fd(dpy), POLLIN, 0};
    if (poll(&p, 1, 0) > 0) wl_display_read_events(dpy); else wl_display_cancel_read(dpy);
    wl_display_dispatch_pending(dpy);
    wl_display_flush(dpy);
}

// on the looper of this (the main) thread, also when native code polls it (ALooper_pollOnce)
static JavaVM *jvm;
static int on_wayland(int fd, int events, void *data) {
    (void)fd; (void)events; (void)data;
    JNIEnv *env;
    if ((*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return 1;
    if ((*env)->PushLocalFrame(env, 16)) return 1;
    nDispatch(env, NULL);
    (*env)->PopLocalFrame(env, NULL);
    return 1;
}
static jboolean nAttachLooper(JNIEnv *env, jclass c) {
    (void)env; (void)c;
    void *rt = dlopen("libandroid_runtime.so", RTLD_NOW | RTLD_NOLOAD);
    void *(*of_thread)(void) = rt ? (void *(*)(void))dlsym(rt, "ALooper_forThread") : NULL;
    int (*add)(void *, int, int, int, int (*)(int, int, void *), void *) = rt ? (int (*)(void *, int, int, int, int (*)(int, int, void *), void *))dlsym(rt, "ALooper_addFd") : NULL;
    void *l = of_thread && add ? of_thread() : NULL;
    return l && add(l, ep, -2 /* ALOOPER_POLL_CALLBACK */, 1 /* ALOOPER_EVENT_INPUT */, on_wayland, NULL) == 1;
}

static void nFrameRateDivisor(JNIEnv *env, jclass c, jint n) { (void)env; (void)c; vsync_divisor(n); }

static jintArray nStats(JNIEnv *env, jclass c) {
    (void)c;
    int32_t st[3];
    vsync_stats(st);
    jint v[4] = {st[0], st[1], st[2], vsync_refresh_mhz()};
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
JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *r) {
    (void)r;
    JNIEnv *env;
    jvm = vm;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    winClass = (*env)->NewGlobalRef(env, (*env)->FindClass(env, "ahl/Win"));
    midPointer = (*env)->GetStaticMethodID(env, winClass, "onPointer", "(IIFFIJ)V");
    midTouch = (*env)->GetStaticMethodID(env, winClass, "onTouch", "(IIIFFJ)V");
    midStylus = (*env)->GetStaticMethodID(env, winClass, "onStylus", "(IIFFFFJ)V");
    midKey = (*env)->GetStaticMethodID(env, winClass, "onKey", "(IIJ)V");
    midFocus = (*env)->GetStaticMethodID(env, winClass, "onFocus", "(IZ)V");
    midKeymap = (*env)->GetStaticMethodID(env, winClass, "onKeymap", "()V");
    midTextInput = (*env)->GetStaticMethodID(env, winClass, "onTextInput", "(Ljava/lang/String;IILjava/lang/String;IIIIJ)V");
    midSelection = (*env)->GetStaticMethodID(env, winClass, "onSelection", "(ZZ)V");
    midDrag = (*env)->GetStaticMethodID(env, winClass, "onDrag", "(IIFFLjava/lang/String;)V");
    midDragSource = (*env)->GetStaticMethodID(env, winClass, "onDragSource", "(I)V");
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
        {"nAttachLooper", "()Z", (void *)nAttachLooper},
        {"nToplevel", "(ILjava/lang/String;Ljava/lang/String;II)I", (void *)nToplevel},
        {"nExport", "(I)Ljava/lang/String;", (void *)nExport},
        {"nSubBelow", "(III)V", (void *)nSubBelow},
        {"nSubAbove", "(III)V", (void *)nSubAbove},
        {"nNoInput", "(I)V", (void *)nNoInput},
        {"nInsets", "(IIIIII)V", (void *)nInsets},
        {"nFrame", "(I[I)V", (void *)nFrame},
        {"nCursor", "(I)V", (void *)nCursor},
        {"nSetForeignParent", "(ILjava/lang/String;)Z", (void *)nSetForeignParent},
        {"nActivate", "(ILjava/lang/String;)V", (void *)nActivate},
        {"nMinimize", "(I)V", (void *)nMinimize},
        {"nToplevelOp", "(III)V", (void *)nToplevelOp},
        {"nDecorationMode", "(Z)V", (void *)nDecorationMode},
        {"nKwin", "()Z", (void *)nKwin},
        {"nWmCaps", "(I)I", (void *)nWmCaps},
        {"nIconSize", "()I", (void *)nIconSize},
        {"nSetIcon", "(I[BI)Z", (void *)nSetIcon},
        {"nCapture", "(IZ)Z", (void *)nCapture},
        {"nSetTitle", "(ILjava/lang/String;)V", (void *)nSetTitle},
        {"nPopup", "(IIIIIIZ)I", (void *)nPopup},
        {"nPopupMove", "(IIIII)V", (void *)nPopupMove},
        {"nSub", "(IIII)I", (void *)nSub},
        {"nSubPos", "(IIII)V", (void *)nSubPos},
        {"nSubPosNext", "(III)V", (void *)nSubPosNext},
        {"nSolid", "(IIIIIII)I", (void *)nSolid},
        {"nDestroy", "(I)V", (void *)nDestroy},
        {"nStats", "()[I", (void *)nStats},
        {"nFrameRateDivisor", "(I)V", (void *)nFrameRateDivisor},
        {"nKeymapTable", "()[I", (void *)nKeymapTable},
        {"nTextInput", "(IIILjava/lang/String;IIIIII)V", (void *)nTextInput},
        {"nSetSelection", "(Ljava/lang/String;)I", (void *)nSetSelection},
        {"nHasSelection", "()I", (void *)nHasSelection},
        {"nGetSelection", "()Ljava/lang/String;", (void *)nGetSelection},
        {"nDragText", "()Ljava/lang/String;", (void *)nDragText},
        {"nDragFinish", "(Z)V", (void *)nDragFinish},
        {"nStartDrag", "(ILjava/lang/String;III)Z", (void *)nStartDrag},
        {"nCancelDrag", "()V", (void *)nCancelDrag},
        {"nSetPrimary", "(Ljava/lang/String;)I", (void *)nSetPrimary},
        {"nGetPrimary", "()Ljava/lang/String;", (void *)nGetPrimary},
        {"nRegisterDefaults", "(Ljava/lang/Class;[Ljava/lang/String;[Ljava/lang/String;[I)I", (void *)nRegisterDefaults},
    };
    if ((*env)->RegisterNatives(env, winClass, wm_, sizeof wm_ / sizeof wm_[0])) return JNI_ERR;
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
    return JNI_VERSION_1_6;
}
