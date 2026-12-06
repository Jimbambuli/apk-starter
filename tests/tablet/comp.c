// comp.c: the test's guest compositor with a stylus (W15). No compositor of the test setup makes a tablet without a real
// device (KWin's fake-input, Mutter's RemoteDesktop and libei know pointer, keyboard and touch only; a uinput tablet would
// reach the user's own session), so this one has a synthetic one: wlroots headless (one output WxH), xdg-shell, a seat
// and tablet-v2 with a pen and an eraser. Lines on stdin drive the tool on the first toplevel (surface coordinates):
//   in X Y | ein X Y (eraser) | move X Y [PRESSURE TILTX TILTY] | down | up | button 0|1 | out
// Built by win.sh part stylus against the machine's wlroots (0.18 to 0.20). Logs to stderr.
#define _POSIX_C_SOURCE 200809L
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <linux/input-event-codes.h>
#include <wayland-server-core.h>
#include <wlr/backend.h>
#include <wlr/backend/headless.h>
#include <wlr/render/allocator.h>
#include <wlr/render/wlr_renderer.h>
#include <wlr/interfaces/wlr_tablet_tool.h>
#include <wlr/types/wlr_compositor.h>
#include <wlr/types/wlr_data_device.h>
#include <wlr/types/wlr_output.h>
#include <wlr/types/wlr_output_layout.h>
#include <wlr/types/wlr_scene.h>
#include <wlr/types/wlr_seat.h>
#include <wlr/types/wlr_subcompositor.h>
#include <wlr/types/wlr_tablet_tool.h>
#include <wlr/types/wlr_tablet_v2.h>
#include <wlr/types/wlr_xdg_shell.h>
#include <wlr/util/log.h>

static struct wl_display *dpy;
static struct wlr_backend *backend;
static struct wlr_renderer *renderer;
static struct wlr_allocator *allocator;
static struct wlr_scene *scene;
static struct wlr_scene_output_layout *scene_layout;
static struct wlr_output_layout *layout;
static struct wlr_seat *seat;
static struct wlr_tablet_manager_v2 *tabman;
static struct wlr_tablet tablet;
static struct wlr_tablet_v2_tablet *tab2;
static struct wlr_tablet_tool pen = {.type = WLR_TABLET_TOOL_TYPE_PEN, .hardware_serial = 1, .pressure = true, .tilt = true};
static struct wlr_tablet_tool eraser = {.type = WLR_TABLET_TOOL_TYPE_ERASER, .hardware_serial = 1, .pressure = true, .tilt = true};
static struct wlr_tablet_v2_tablet_tool *pen2, *eraser2, *tool;   // tool: the one in proximity
static struct wlr_xdg_toplevel *top;   // the first toplevel
static int W = 1280, H = 800;

struct out { struct wlr_output *o; struct wlr_scene_output *so; struct wl_listener frame; };
static void out_frame(struct wl_listener *l, void *d) {
    (void)d; struct out *o = wl_container_of(l, o, frame);
    wlr_scene_output_commit(o->so, NULL);
    struct timespec now; clock_gettime(CLOCK_MONOTONIC, &now);
    wlr_scene_output_send_frame_done(o->so, &now);
}
static struct wl_listener new_output_l;
static void new_output(struct wl_listener *l, void *d) {
    (void)l; struct wlr_output *wo = d;
    wlr_output_init_render(wo, allocator, renderer);
    struct wlr_output_state st; wlr_output_state_init(&st);
    wlr_output_state_set_enabled(&st, true);
    wlr_output_state_set_custom_mode(&st, W, H, 60000);
    wlr_output_commit_state(wo, &st); wlr_output_state_finish(&st);
    struct out *o = calloc(1, sizeof *o); o->o = wo;
    o->frame.notify = out_frame; wl_signal_add(&wo->events.frame, &o->frame);
    struct wlr_output_layout_output *lo = wlr_output_layout_add_auto(layout, wo);
    o->so = wlr_scene_output_create(scene, wo);
    wlr_scene_output_layout_add_output(scene_layout, lo, o->so);
    fprintf(stderr, "comp: output %s %dx%d\n", wo->name, W, H);
}

struct view { struct wlr_xdg_toplevel *t; struct wl_listener commit, map, destroy; };
static void view_commit(struct wl_listener *l, void *d) {
    (void)d; struct view *v = wl_container_of(l, v, commit);
    if (v->t->base->initial_commit) wlr_xdg_toplevel_set_size(v->t, 0, 0);
}
static void view_map(struct wl_listener *l, void *d) {
    (void)d; struct view *v = wl_container_of(l, v, map);
    if (!top) top = v->t;
    fprintf(stderr, "comp: toplevel mapped %s\n", v->t->title ? v->t->title : "");
}
static void view_destroy(struct wl_listener *l, void *d) {
    (void)d; struct view *v = wl_container_of(l, v, destroy);
    if (top == v->t) { top = NULL; tool = NULL; }
    wl_list_remove(&v->commit.link); wl_list_remove(&v->map.link); wl_list_remove(&v->destroy.link); free(v);
}
static struct wl_listener new_toplevel_l;
static void new_toplevel(struct wl_listener *l, void *d) {
    (void)l; struct wlr_xdg_toplevel *t = d;
    struct view *v = calloc(1, sizeof *v); v->t = t;
    wlr_scene_xdg_surface_create(&scene->tree, t->base);
    v->commit.notify = view_commit; wl_signal_add(&t->base->surface->events.commit, &v->commit);
    v->map.notify = view_map; wl_signal_add(&t->base->surface->events.map, &v->map);
    v->destroy.notify = view_destroy; wl_signal_add(&t->events.destroy, &v->destroy);
}

// ---- the stylus, driven by stdin
static int command(char *s) {
    double x = 0, y = 0, p = -1, tx = 0, ty = 0; int b = 0; char what[16] = "";
    if (sscanf(s, "%15s", what) != 1) return 0;
    struct wlr_surface *sf = top ? top->base->surface : NULL;
    if (!strcmp(what, "in") || !strcmp(what, "ein")) {
        if (!sf || sscanf(s, "%*s %lf %lf", &x, &y) != 2) return -1;
        tool = what[0] == 'e' ? eraser2 : pen2;
        wlr_send_tablet_v2_tablet_tool_proximity_in(tool, tab2, sf);
        wlr_send_tablet_v2_tablet_tool_motion(tool, x, y);
    } else if (!tool) return -1;
    else if (!strcmp(what, "move")) {
        int n = sscanf(s, "%*s %lf %lf %lf %lf %lf", &x, &y, &p, &tx, &ty);
        if (n < 2) return -1;
        wlr_send_tablet_v2_tablet_tool_motion(tool, x, y);
        if (n >= 3) wlr_send_tablet_v2_tablet_tool_pressure(tool, p);
        if (n >= 5) wlr_send_tablet_v2_tablet_tool_tilt(tool, tx, ty);
    } else if (!strcmp(what, "down")) wlr_send_tablet_v2_tablet_tool_down(tool);
    else if (!strcmp(what, "up")) wlr_send_tablet_v2_tablet_tool_up(tool);
    else if (!strcmp(what, "button") && sscanf(s, "%*s %d", &b) == 1)
        wlr_send_tablet_v2_tablet_tool_button(tool, BTN_STYLUS, b ? ZWP_TABLET_PAD_V2_BUTTON_STATE_PRESSED : ZWP_TABLET_PAD_V2_BUTTON_STATE_RELEASED);
    else if (!strcmp(what, "out")) { wlr_send_tablet_v2_tablet_tool_proximity_out(tool); tool = NULL; }
    else return -1;
    return 1;
}
static char line[256]; static size_t len;
static int on_stdin(int fd, uint32_t mask, void *d) {
    (void)d;
    if (mask & (WL_EVENT_HANGUP | WL_EVENT_ERROR)) { wl_display_terminate(dpy); return 0; }
    ssize_t n = read(fd, line + len, sizeof line - 1 - len);
    if (n <= 0) { wl_display_terminate(dpy); return 0; }
    len += (size_t)n; line[len] = 0;
    char *nl;
    while ((nl = strchr(line, '\n'))) {
        *nl = 0;
        int r = command(line);
        fprintf(stderr, "comp: %s %s\n", line, r > 0 ? "sent" : r < 0 ? "not sent" : "");
        len -= (size_t)(nl + 1 - line); memmove(line, nl + 1, len + 1);
    }
    if (len == sizeof line - 1) len = 0;
    return 0;
}

int main(int argc, char **argv) {
    if (argc > 2) { W = atoi(argv[1]); H = atoi(argv[2]); }
    wlr_log_init(WLR_ERROR, NULL);
    dpy = wl_display_create();
    struct wl_event_loop *loop = wl_display_get_event_loop(dpy);
    backend = wlr_headless_backend_create(loop);
    renderer = wlr_renderer_autocreate(backend);
    if (!backend || !renderer) { fprintf(stderr, "comp: no backend/renderer\n"); return 1; }
    wlr_renderer_init_wl_display(renderer, dpy);
    allocator = wlr_allocator_autocreate(backend, renderer);
    wlr_compositor_create(dpy, 5, renderer);
    wlr_subcompositor_create(dpy);
    wlr_data_device_manager_create(dpy);
    layout = wlr_output_layout_create(dpy);
    scene = wlr_scene_create();
    scene_layout = wlr_scene_attach_output_layout(scene, layout);
    new_output_l.notify = new_output; wl_signal_add(&backend->events.new_output, &new_output_l);
    struct wlr_xdg_shell *xs = wlr_xdg_shell_create(dpy, 3);
    new_toplevel_l.notify = new_toplevel; wl_signal_add(&xs->events.new_toplevel, &new_toplevel_l);
    seat = wlr_seat_create(dpy, "seat0");
    wlr_seat_set_capabilities(seat, WL_SEAT_CAPABILITY_POINTER);
    static const struct wlr_tablet_impl impl = {.name = "wegc-test-tablet"};
    wlr_tablet_init(&tablet, &impl, "wegc test stylus");
    tablet.width_mm = 300; tablet.height_mm = 200;
    tabman = wlr_tablet_v2_create(dpy);
    tab2 = wlr_tablet_create(tabman, seat, &tablet.base);
    wl_signal_init(&pen.events.destroy); wl_signal_init(&eraser.events.destroy);
    pen2 = wlr_tablet_tool_create(tabman, seat, &pen);
    eraser2 = wlr_tablet_tool_create(tabman, seat, &eraser);
    wlr_headless_add_output(backend, W, H);
    const char *sock = getenv("COMP_SOCKET") ? getenv("COMP_SOCKET") : "wegc";
    if (wl_display_add_socket(dpy, sock) != 0 || !wlr_backend_start(backend)) { fprintf(stderr, "comp: no socket/start\n"); return 1; }
    wl_event_loop_add_fd(loop, 0, WL_EVENT_READABLE, on_stdin, NULL);
    fprintf(stderr, "comp: running on %s, tablet-v2 with pen and eraser\n", sock);
    wl_display_run(dpy);
    wl_display_destroy_clients(dpy);
    wl_display_destroy(dpy);
    return 0;
}
