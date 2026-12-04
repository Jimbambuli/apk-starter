/* look.c: what the broker's DesktopLook needs of the desktop's own libraries for the app header in the desktop's style
 * (W2b): an icon of the desktop's icon theme drawn as GTK draws it (librsvg on cairo), and the file of the desktop's
 * font (fontconfig). The libraries are opened when first asked for; without them the answer is null (the header then
 * takes WMShell's icons, the font Android's). */
#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

typedef struct { double x, y, width, height; } RsvgRect;
static void *(*rsvg_new)(const char *, void **);
static int32_t (*rsvg_render)(void *, void *, const RsvgRect *, void **);
static void (*g_unref)(void *);
static void (*g_err_free)(void *);
static void *(*surf_create)(int32_t, int32_t, int32_t);
static void *(*cr_create)(void *);
static void (*cr_destroy)(void *);
static void (*surf_flush)(void *);
static uint8_t *(*surf_data)(void *);
static int32_t (*surf_stride)(void *);
static void (*surf_destroy)(void *);

static int32_t svg_ready(void) {
  static int32_t state;   /* 0 not tried, 1 ready, -1 missing */
  if (state) return state > 0;
  void *r = dlopen("librsvg-2.so.2", RTLD_NOW), *c = dlopen("libcairo.so.2", RTLD_NOW), *g = dlopen("libgobject-2.0.so.0", RTLD_NOW),
       *gl = dlopen("libglib-2.0.so.0", RTLD_NOW);
  state = -1;
  if (!r || !c || !g || !gl) return 0;
  rsvg_new = dlsym(r, "rsvg_handle_new_from_file"); rsvg_render = dlsym(r, "rsvg_handle_render_document");
  g_unref = dlsym(g, "g_object_unref"); g_err_free = dlsym(gl, "g_error_free");
  surf_create = dlsym(c, "cairo_image_surface_create"); cr_create = dlsym(c, "cairo_create"); cr_destroy = dlsym(c, "cairo_destroy");
  surf_flush = dlsym(c, "cairo_surface_flush"); surf_data = dlsym(c, "cairo_image_surface_get_data");
  surf_stride = dlsym(c, "cairo_image_surface_get_stride"); surf_destroy = dlsym(c, "cairo_surface_destroy");
  if (rsvg_new && rsvg_render && g_unref && g_err_free && surf_create && cr_create && cr_destroy && surf_flush && surf_data && surf_stride && surf_destroy) state = 1;
  return state > 0;
}

/* an SVG file drawn into size x size pixels: ARGB, not premultiplied (Bitmap.createBitmap), or null */
static jintArray render_svg(JNIEnv *e, jclass c, jstring path, jint size) {
  if (!svg_ready() || size <= 0 || size > 512) return NULL;
  const char *p = (*e)->GetStringUTFChars(e, path, NULL);
  void *err = NULL, *h = rsvg_new(p, &err);
  (*e)->ReleaseStringUTFChars(e, path, p);
  if (!h) { if (err) g_err_free(err); return NULL; }
  void *s = surf_create(0 /* CAIRO_FORMAT_ARGB32 */, size, size), *cr = cr_create(s);
  RsvgRect vp = {0, 0, size, size};
  int32_t ok = rsvg_render(h, cr, &vp, &err);
  if (err) g_err_free(err);
  cr_destroy(cr); surf_flush(s); g_unref(h);
  jintArray out = NULL;
  if (ok) {
    uint8_t *d = surf_data(s); int32_t stride = surf_stride(s);
    jint *px = malloc(sizeof(jint) * size * size);
    for (int32_t y = 0; y < size; y++)
      for (int32_t x = 0; x < size; x++) {
        uint32_t v = *(uint32_t *)(d + y * stride + x * 4), a = v >> 24, r = (v >> 16) & 255, g = (v >> 8) & 255, b = v & 255;
        if (a && a < 255) { r = r * 255 / a; g = g * 255 / a; b = b * 255 / a; }
        px[y * size + x] = (jint)(a << 24 | r << 16 | g << 8 | b);
      }
    out = (*e)->NewIntArray(e, size * size);
    (*e)->SetIntArrayRegion(e, out, 0, size * size, px);
    free(px);
  }
  surf_destroy(s);
  return out;
}

/* the file of the font fontconfig picks for a family and weight (400 regular, 700 bold), or null */
static jstring font_file(JNIEnv *e, jclass c, jstring family, jint weight) {
  static void *fc;
  if (!fc && !(fc = dlopen("libfontconfig.so.1", RTLD_NOW))) return NULL;
  void *(*pat_create)(void) = dlsym(fc, "FcPatternCreate");
  int32_t (*add_string)(void *, const char *, const char *) = dlsym(fc, "FcPatternAddString");
  int32_t (*add_int)(void *, const char *, int32_t) = dlsym(fc, "FcPatternAddInteger");
  int32_t (*subst)(void *, void *, int32_t) = dlsym(fc, "FcConfigSubstitute");
  void (*defaults)(void *) = dlsym(fc, "FcDefaultSubstitute");
  void *(*match)(void *, void *, int32_t *) = dlsym(fc, "FcFontMatch");
  int32_t (*get_string)(void *, const char *, int32_t, char **) = dlsym(fc, "FcPatternGetString");
  void (*destroy)(void *) = dlsym(fc, "FcPatternDestroy");
  int32_t (*weight_from)(int32_t) = dlsym(fc, "FcWeightFromOpenType");
  if (!pat_create || !add_string || !add_int || !subst || !defaults || !match || !get_string || !destroy || !weight_from) return NULL;
  const char *f = (*e)->GetStringUTFChars(e, family, NULL);
  void *p = pat_create();
  add_string(p, "family", f);
  add_int(p, "weight", weight_from(weight));
  (*e)->ReleaseStringUTFChars(e, family, f);
  subst(NULL, p, 0 /* FcMatchPattern */);
  defaults(p);
  int32_t res = 0;
  void *m = match(NULL, p, &res);
  jstring out = NULL;
  char *file = NULL;
  if (m && get_string(m, "file", 0, &file) == 0 && file) out = (*e)->NewStringUTF(e, file);
  if (m) destroy(m);
  destroy(p);
  return out;
}

JNIEXPORT jint JNI_OnLoad(JavaVM *v, void *r) {
  JNIEnv *e;
  if ((*v)->GetEnv(v, (void **)&e, JNI_VERSION_1_6)) return JNI_ERR;
  jclass k = (*e)->FindClass(e, "probe/HeaderLook");
  if (!k) return JNI_ERR;
  JNINativeMethod m[] = {
    {"nRenderSvg", "(Ljava/lang/String;I)[I", (void *)render_svg},
    {"nFontFile", "(Ljava/lang/String;I)Ljava/lang/String;", (void *)font_file},
  };
  return (*e)->RegisterNatives(e, k, m, 2) ? JNI_ERR : JNI_VERSION_1_6;
}
