// Test driver for probe a3: injects pointer/keyboard input into the headless KWin via org_kde_kwin_fake_input.
// usage: fakein CMD...   CMD = abs X Y | btn CODE 0/1 | key CODE 0/1 | axis VALUE | sleep MS | hold
// hold: stay connected until killed (KWin has a pointer, touch and keyboard on its seat only while a fake-input client is there)
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <wayland-client.h>
#include "fake-input-client-protocol.h"

static struct org_kde_kwin_fake_input *fi;
static void reg_global(void *d, struct wl_registry *r, uint32_t name, const char *ifc, uint32_t v) {
    (void)d;
    if (!strcmp(ifc, "org_kde_kwin_fake_input")) fi = wl_registry_bind(r, name, &org_kde_kwin_fake_input_interface, v < 4 ? v : 4);
}
static void reg_remove(void *d, struct wl_registry *r, uint32_t n) { (void)d; (void)r; (void)n; }
static const struct wl_registry_listener reg_l = {reg_global, reg_remove};

int main(int argc, char **argv) {
    struct wl_display *dpy = wl_display_connect(NULL);
    if (!dpy) { fprintf(stderr, "fakein: no display\n"); return 1; }
    wl_registry_add_listener(wl_display_get_registry(dpy), &reg_l, NULL);
    wl_display_roundtrip(dpy);
    if (!fi) { fprintf(stderr, "fakein: org_kde_kwin_fake_input not offered\n"); return 2; }
    org_kde_kwin_fake_input_authenticate(fi, "probe-a3", "test input");
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "abs") && i + 2 < argc) {
            org_kde_kwin_fake_input_pointer_motion_absolute(fi, wl_fixed_from_double(atof(argv[i + 1])), wl_fixed_from_double(atof(argv[i + 2]))); i += 2;
        } else if (!strcmp(argv[i], "btn") && i + 2 < argc) {
            org_kde_kwin_fake_input_button(fi, strtoul(argv[i + 1], 0, 0), strtoul(argv[i + 2], 0, 0)); i += 2;
        } else if (!strcmp(argv[i], "key") && i + 2 < argc) {
            org_kde_kwin_fake_input_keyboard_key(fi, strtoul(argv[i + 1], 0, 0), strtoul(argv[i + 2], 0, 0)); i += 2;
        } else if (!strcmp(argv[i], "rel") && i + 2 < argc) {   // relative motion (a locked pointer sees only these)
            org_kde_kwin_fake_input_pointer_motion(fi, wl_fixed_from_double(atof(argv[i + 1])), wl_fixed_from_double(atof(argv[i + 2]))); i += 2;
        } else if (!strcmp(argv[i], "haxis") && i + 1 < argc) {   // horizontal wheel
            org_kde_kwin_fake_input_axis(fi, 1, wl_fixed_from_double(atof(argv[i + 1]))); i += 1;
        } else if (!strcmp(argv[i], "axis") && i + 1 < argc) {
            org_kde_kwin_fake_input_axis(fi, 0, wl_fixed_from_double(atof(argv[i + 1]))); i += 1;
        } else if (!strcmp(argv[i], "tdown") && i + 3 < argc) {   // touch: finger ID down at global x, y
            org_kde_kwin_fake_input_touch_down(fi, strtoul(argv[i + 1], 0, 0), wl_fixed_from_double(atof(argv[i + 2])), wl_fixed_from_double(atof(argv[i + 3]))); i += 3;
        } else if (!strcmp(argv[i], "tmove") && i + 3 < argc) {
            org_kde_kwin_fake_input_touch_motion(fi, strtoul(argv[i + 1], 0, 0), wl_fixed_from_double(atof(argv[i + 2])), wl_fixed_from_double(atof(argv[i + 3]))); i += 3;
        } else if (!strcmp(argv[i], "tup") && i + 1 < argc) {
            org_kde_kwin_fake_input_touch_up(fi, strtoul(argv[i + 1], 0, 0)); i += 1;
        } else if (!strcmp(argv[i], "tframe")) {
            org_kde_kwin_fake_input_touch_frame(fi);
        } else if (!strcmp(argv[i], "tcancel")) {
            org_kde_kwin_fake_input_touch_cancel(fi);
        } else if (!strcmp(argv[i], "hold")) {
            while (wl_display_dispatch(dpy) != -1) {}
            return 0;
        } else if (!strcmp(argv[i], "sleep") && i + 1 < argc) {
            wl_display_roundtrip(dpy); usleep(1000 * atoi(argv[i + 1])); i += 1;
        }
        wl_display_flush(dpy);
    }
    if (wl_display_roundtrip(dpy) < 0) { fprintf(stderr, "fakein: protocol error\n"); return 3; }
    return 0;
}
