/*
 * Java side of libwegc_media: natives of the unchanged android.media.MediaCodec, MediaCodecList, MediaExtractor and
 * MediaMuxer (framework.jar as built), registered one by one in JNI_OnLoad (audio_sys.c loads the library when an app
 * first uses one). Codecs are the components of media_c2.c; MediaExtractor and MediaMuxer are libavformat with Android's
 * bitstream conventions (H.264/HEVC Annex B with SPS/PPS as csd-0/csd-1, AAC raw with the AudioSpecificConfig).
 * Not built: MediaCodec block model (LinearBlock/HardwareBuffer), persistent input surfaces, Image access
 * (getInputImage/getOutputImage return null), crypto/descrambler, tunneling, vendor parameters, frame-rendered events;
 * MediaExtractor with MediaDataSource/MediaCas, crypto info, audio presentations; MediaMuxer HEIF output.
 */
#include "media.h"
#include <errno.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <libavcodec/bsf.h>
#include <libavutil/display.h>
#include <libavutil/imgutils.h>
#include <libswscale/swscale.h>

JavaVM *media_jvm;
static __thread int attached_here;   /* our own threads attach on their first callback and detach before they end */
JNIEnv *media_env(void) {
    JNIEnv *e;
    if ((*media_jvm)->GetEnv(media_jvm, (void **)&e, JNI_VERSION_1_6) == JNI_OK) return e;
    JavaVMAttachArgs a = {JNI_VERSION_1_6, "MediaCodec", NULL};
    if ((*media_jvm)->AttachCurrentThreadAsDaemon(media_jvm, (void **)&e, &a) != JNI_OK) return NULL;
    attached_here = 1;
    return e;
}
void media_detach(void) { if (attached_here) { (*media_jvm)->DetachCurrentThread(media_jvm); attached_here = 0; } }
static void throw(JNIEnv *e, const char *cls, const char *msg) { (*e)->ThrowNew(e, (*e)->FindClass(e, cls), msg); }
static jlong get_long(JNIEnv *e, jobject o, const char *f) { return (*e)->GetLongField(e, o, (*e)->GetFieldID(e, (*e)->GetObjectClass(e, o), f, "J")); }
static void set_long(JNIEnv *e, jobject o, const char *f, jlong v) { (*e)->SetLongField(e, o, (*e)->GetFieldID(e, (*e)->GetObjectClass(e, o), f, "J"), v); }
static int64_t now_ns(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000000LL + t.tv_nsec; }

/* ================= formats ================= */
const Kv *fmt_get(const Fmt *f, const char *key) {
    for (int i = 0; i < f->n; i++) if (!strcmp(f->kv[i].key, key)) return &f->kv[i];
    return NULL;
}
int64_t fmt_int(const Fmt *f, const char *key, int64_t def) {
    const Kv *v = fmt_get(f, key);
    if (!v) return def;
    if (v->type == KV_INT || v->type == KV_LONG) return v->i;
    if (v->type == KV_FLOAT) return (int64_t)v->f;
    return def;
}
double fmt_float(const Fmt *f, const char *key, double def) {
    const Kv *v = fmt_get(f, key);
    if (!v) return def;
    return v->type == KV_FLOAT ? v->f : v->type == KV_INT || v->type == KV_LONG ? (double)v->i : def;
}
const char *fmt_str(const Fmt *f, const char *key) { const Kv *v = fmt_get(f, key); return v && v->type == KV_STR ? v->s : NULL; }
static Kv *fmt_slot(Fmt *f, const char *key) {
    fmt_del(f, key);
    f->kv = realloc(f->kv, (f->n + 1) * sizeof *f->kv);
    Kv *v = &f->kv[f->n++]; memset(v, 0, sizeof *v); v->key = strdup(key);
    return v;
}
void fmt_set_int(Fmt *f, const char *key, int32_t x) { Kv *v = fmt_slot(f, key); v->type = KV_INT; v->i = x; }
void fmt_set_long(Fmt *f, const char *key, int64_t x) { Kv *v = fmt_slot(f, key); v->type = KV_LONG; v->i = x; }
void fmt_set_float(Fmt *f, const char *key, float x) { Kv *v = fmt_slot(f, key); v->type = KV_FLOAT; v->f = x; }
void fmt_set_str(Fmt *f, const char *key, const char *x) { Kv *v = fmt_slot(f, key); v->type = KV_STR; v->s = strdup(x); }
void fmt_set_buf(Fmt *f, const char *key, const uint8_t *b, int n) {
    Kv *v = fmt_slot(f, key); v->type = KV_BUF; v->b = malloc(n > 0 ? n : 1); memcpy(v->b, b, n); v->blen = n;
}
static void kv_free(Kv *v) { free(v->key); free(v->s); free(v->b); }
void fmt_del(Fmt *f, const char *key) {
    for (int i = 0; i < f->n; i++)
        if (!strcmp(f->kv[i].key, key)) { kv_free(&f->kv[i]); f->kv[i] = f->kv[--f->n]; return; }
}
void fmt_copy(Fmt *d, const Fmt *s) {
    for (int i = 0; i < s->n; i++) {
        const Kv *v = &s->kv[i];
        switch (v->type) {
            case KV_INT: fmt_set_int(d, v->key, (int32_t)v->i); break;
            case KV_LONG: fmt_set_long(d, v->key, v->i); break;
            case KV_FLOAT: fmt_set_float(d, v->key, (float)v->f); break;
            case KV_STR: fmt_set_str(d, v->key, v->s); break;
            case KV_BUF: fmt_set_buf(d, v->key, v->b, v->blen); break;
        }
    }
}
void fmt_free(Fmt *f) { for (int i = 0; i < f->n; i++) kv_free(&f->kv[i]); free(f->kv); f->kv = NULL; f->n = 0; }

static jclass c_integer, c_long, c_float, c_string, c_bytebuffer, c_hashmap, c_bufferinfo, c_arraylist;
static jmethodID m_int_new, m_long_new, m_float_new, m_int_val, m_long_val, m_float_val, m_map_new, m_map_put,
    m_bb_alloc, m_bb_order, m_bb_pos_get, m_bb_lim_get, m_bb_pos, m_bb_lim, m_bb_array, m_bb_arrayoff, m_bb_hasarray,
    m_bo_native, m_bi_set, m_bi_new, m_al_new;
static jclass c_byteorder;
static jclass gref(JNIEnv *e, const char *n) { jclass c = (*e)->FindClass(e, n); return c ? (*e)->NewGlobalRef(e, c) : NULL; }
static void java_init(JNIEnv *e) {
    c_integer = gref(e, "java/lang/Integer"); c_long = gref(e, "java/lang/Long"); c_float = gref(e, "java/lang/Float");
    c_string = gref(e, "java/lang/String"); c_bytebuffer = gref(e, "java/nio/ByteBuffer"); c_hashmap = gref(e, "java/util/HashMap");
    c_byteorder = gref(e, "java/nio/ByteOrder"); c_arraylist = gref(e, "java/util/ArrayList");
    c_bufferinfo = gref(e, "android/media/MediaCodec$BufferInfo");
    m_int_new = (*e)->GetStaticMethodID(e, c_integer, "valueOf", "(I)Ljava/lang/Integer;");
    m_long_new = (*e)->GetStaticMethodID(e, c_long, "valueOf", "(J)Ljava/lang/Long;");
    m_float_new = (*e)->GetStaticMethodID(e, c_float, "valueOf", "(F)Ljava/lang/Float;");
    m_int_val = (*e)->GetMethodID(e, c_integer, "intValue", "()I");
    m_long_val = (*e)->GetMethodID(e, c_long, "longValue", "()J");
    m_float_val = (*e)->GetMethodID(e, c_float, "floatValue", "()F");
    m_map_new = (*e)->GetMethodID(e, c_hashmap, "<init>", "()V");
    m_map_put = (*e)->GetMethodID(e, c_hashmap, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
    m_bb_alloc = (*e)->GetStaticMethodID(e, c_bytebuffer, "allocateDirect", "(I)Ljava/nio/ByteBuffer;");
    m_bb_order = (*e)->GetMethodID(e, c_bytebuffer, "order", "(Ljava/nio/ByteOrder;)Ljava/nio/ByteBuffer;");
    m_bb_pos_get = (*e)->GetMethodID(e, c_bytebuffer, "position", "()I");
    m_bb_lim_get = (*e)->GetMethodID(e, c_bytebuffer, "limit", "()I");
    m_bb_pos = (*e)->GetMethodID(e, c_bytebuffer, "position", "(I)Ljava/nio/Buffer;");
    m_bb_lim = (*e)->GetMethodID(e, c_bytebuffer, "limit", "(I)Ljava/nio/Buffer;");
    m_bb_array = (*e)->GetMethodID(e, c_bytebuffer, "array", "()[B");
    m_bb_arrayoff = (*e)->GetMethodID(e, c_bytebuffer, "arrayOffset", "()I");
    m_bb_hasarray = (*e)->GetMethodID(e, c_bytebuffer, "hasArray", "()Z");
    m_bo_native = (*e)->GetStaticMethodID(e, c_byteorder, "nativeOrder", "()Ljava/nio/ByteOrder;");
    m_bi_set = (*e)->GetMethodID(e, c_bufferinfo, "set", "(IIJI)V");
    m_bi_new = (*e)->GetMethodID(e, c_bufferinfo, "<init>", "()V");
    m_al_new = (*e)->GetMethodID(e, c_arraylist, "<init>", "()V");
}
/* bytes [position, limit) of a ByteBuffer (direct or array-backed); copied into *out */
static int bb_bytes(JNIEnv *e, jobject bb, int pos, int lim, uint8_t **out) {
    int n = lim - pos; if (n < 0) n = 0;
    *out = malloc(n > 0 ? n : 1);
    uint8_t *d = (*e)->GetDirectBufferAddress(e, bb);
    if (d) { memcpy(*out, d + pos, n); return n; }
    if ((*e)->CallBooleanMethod(e, bb, m_bb_hasarray)) {
        jbyteArray a = (*e)->CallObjectMethod(e, bb, m_bb_array);
        int off = (*e)->CallIntMethod(e, bb, m_bb_arrayoff);
        (*e)->GetByteArrayRegion(e, a, off + pos, n, (jbyte *)*out);
        return n;
    }
    return 0;
}
int fmt_from_java(JNIEnv *e, jobjectArray keys, jobjectArray vals, Fmt *f) {
    if (!keys || !vals) return 0;
    int n = (*e)->GetArrayLength(e, keys);
    for (int i = 0; i < n; i++) {
        jstring k = (*e)->GetObjectArrayElement(e, keys, i);
        jobject v = (*e)->GetObjectArrayElement(e, vals, i);
        if (!k) continue;
        const char *ks = (*e)->GetStringUTFChars(e, k, NULL);
        if (!v) ;
        else if ((*e)->IsInstanceOf(e, v, c_integer)) fmt_set_int(f, ks, (*e)->CallIntMethod(e, v, m_int_val));
        else if ((*e)->IsInstanceOf(e, v, c_long)) fmt_set_long(f, ks, (*e)->CallLongMethod(e, v, m_long_val));
        else if ((*e)->IsInstanceOf(e, v, c_float)) fmt_set_float(f, ks, (*e)->CallFloatMethod(e, v, m_float_val));
        else if ((*e)->IsInstanceOf(e, v, c_string)) {
            const char *s = (*e)->GetStringUTFChars(e, v, NULL); fmt_set_str(f, ks, s); (*e)->ReleaseStringUTFChars(e, v, s);
        } else if ((*e)->IsInstanceOf(e, v, c_bytebuffer)) {
            uint8_t *b; int len = bb_bytes(e, v, (*e)->CallIntMethod(e, v, m_bb_pos_get), (*e)->CallIntMethod(e, v, m_bb_lim_get), &b);
            fmt_set_buf(f, ks, b, len); free(b);
        }
        (*e)->ReleaseStringUTFChars(e, k, ks);
        (*e)->DeleteLocalRef(e, k); if (v) (*e)->DeleteLocalRef(e, v);
    }
    return 0;
}
static jobject new_bb(JNIEnv *e, const uint8_t *b, int n) {
    jobject bb = (*e)->CallStaticObjectMethod(e, c_bytebuffer, m_bb_alloc, n);
    memcpy((*e)->GetDirectBufferAddress(e, bb), b, n);
    return bb;
}
jobject fmt_to_map(JNIEnv *e, const Fmt *f) {
    jobject m = (*e)->NewObject(e, c_hashmap, m_map_new);
    for (int i = 0; i < f->n; i++) {
        const Kv *v = &f->kv[i]; jobject o = NULL;
        switch (v->type) {
            case KV_INT: o = (*e)->CallStaticObjectMethod(e, c_integer, m_int_new, (jint)v->i); break;
            case KV_LONG: o = (*e)->CallStaticObjectMethod(e, c_long, m_long_new, (jlong)v->i); break;
            case KV_FLOAT: o = (*e)->CallStaticObjectMethod(e, c_float, m_float_new, (jfloat)v->f); break;
            case KV_STR: o = (*e)->NewStringUTF(e, v->s); break;
            case KV_BUF: o = new_bb(e, v->b, v->blen); break;
        }
        jstring k = (*e)->NewStringUTF(e, v->key);
        jobject old = (*e)->CallObjectMethod(e, m, m_map_put, k, o);
        if (old) (*e)->DeleteLocalRef(e, old);
        (*e)->DeleteLocalRef(e, k); if (o) (*e)->DeleteLocalRef(e, o);
    }
    return m;
}

/* ================= MediaCodecList ================= */
static void ml_init(JNIEnv *e, jclass c) { (void)e; (void)c; }
static jint ml_count(JNIEnv *e, jclass c) { (void)e; (void)c; const C2Desc *d; return c2_list(&d); }
static const C2Desc *ml_at(JNIEnv *e, jint i) {
    const C2Desc *d; int n = c2_list(&d);
    if (i < 0 || i >= n) { throw(e, "java/lang/IllegalArgumentException", NULL); return NULL; }
    return &d[i];
}
static jstring ml_name(JNIEnv *e, jclass c, jint i) { (void)c; const C2Desc *d = ml_at(e, i); return d ? (*e)->NewStringUTF(e, d->name) : NULL; }
static jint ml_attrs(JNIEnv *e, jclass c, jint i) {
    (void)c; const C2Desc *d = ml_at(e, i); if (!d) return 0;
    return (d->encoder ? 1 : 0) | (d->hw ? 2 | 8 : 4);   /* ENCODER, VENDOR | HARDWARE_ACCELERATED, SOFTWARE_ONLY */
}
static jobjectArray ml_types(JNIEnv *e, jclass c, jint i) {
    (void)c; const C2Desc *d = ml_at(e, i); if (!d) return NULL;
    jobjectArray a = (*e)->NewObjectArray(e, 1, c_string, NULL);
    (*e)->SetObjectArrayElement(e, a, 0, (*e)->NewStringUTF(e, d->mime));
    return a;
}
static jint ml_find(JNIEnv *e, jclass c, jstring name) {
    (void)c; const C2Desc *d; int n = c2_list(&d), r = -1;
    const char *s = (*e)->GetStringUTFChars(e, name, NULL);
    for (int i = 0; i < n; i++) if (!strcmp(d[i].name, s)) r = i;
    (*e)->ReleaseStringUTFChars(e, name, s);
    return r;
}
static jobject ml_global(JNIEnv *e, jclass c) { (void)c; Fmt f = {0}; return fmt_to_map(e, &f); }
/* capabilities as media_codecs_sw.xml gives them for the c2.android.* codecs (limits of the FFmpeg/VA-API ones are
 * at least these) */
static jobject ml_caps(JNIEnv *e, jclass cl, jint i, jstring type) {
    (void)cl; (void)type; const C2Desc *d = ml_at(e, i); if (!d) return NULL;
    int pl[16][2], npl = 0, cf[4], ncf = 0;
    Fmt def = {0}, info = {0};
    fmt_set_str(&def, "mime", d->mime);
    switch (d->id) {
        case AV_CODEC_ID_H264:
            if (d->encoder) { pl[npl][0] = 1; pl[npl++][1] = 0x1000; pl[npl][0] = 0x10000; pl[npl++][1] = 0x1000; }   /* Baseline/CB @ 4.1 */
            else { int p[] = {1, 2, 8, 0x10000, 0x80000}; for (int k = 0; k < 5; k++) { pl[npl][0] = p[k]; pl[npl++][1] = 0x10000; } }   /* @ 5.2 */
            break;
        case AV_CODEC_ID_HEVC: pl[npl][0] = 1; pl[npl++][1] = 0x10000; break;
        case AV_CODEC_ID_VP9: pl[npl][0] = 1; pl[npl++][1] = 0x400; break;
        case AV_CODEC_ID_VP8: pl[npl][0] = 1; pl[npl++][1] = 1; break;
        case AV_CODEC_ID_AV1: pl[npl][0] = 1; pl[npl++][1] = 0x2000; break;
        case AV_CODEC_ID_AAC: { int p[] = {2, 5, 29, 23, 39}; for (int k = 0; k < (d->encoder ? 1 : 5); k++) { pl[npl][0] = p[k]; pl[npl++][1] = 0; } break; }
        default: break;
    }
    if (d->video) {
        cf[ncf++] = 0x7F420888; cf[ncf++] = 19; cf[ncf++] = 21;
        cf[ncf++] = 0x7F000789;   /* COLOR_FormatSurface */
        int big = d->hw || (!d->encoder && d->id == AV_CODEC_ID_H264);
        fmt_set_str(&info, "size-range", big ? "2x2-4096x4096" : d->encoder ? "16x16-2048x2048" : "2x2-2048x2048");
        fmt_set_str(&info, "alignment", d->id == AV_CODEC_ID_H264 ? "2x2" : "1x1");
        fmt_set_str(&info, "block-size", "16x16");
        fmt_set_str(&info, "block-count-range", big ? "1-65536" : "1-16384");
        fmt_set_str(&info, "blocks-per-second-range", big ? "1-3932160" : "1-500000");
        fmt_set_str(&info, "bitrate-range", "1-120000000");
        if (!d->encoder) fmt_set_int(&info, "feature-adaptive-playback", 0);
        else fmt_set_str(&info, "feature-bitrate-modes", "VBR,CBR");
    } else {
        fmt_set_str(&info, "sample-rate-ranges", d->id == AV_CODEC_ID_OPUS ? "8000,12000,16000,24000,48000" : "7350,8000,11025,12000,16000,22050,24000,32000,44100,48000");
        fmt_set_str(&info, "max-channel-count", d->encoder ? "6" : "8");
        fmt_set_str(&info, "bitrate-range", "8000-960000");
    }
    jclass plc = (*e)->FindClass(e, "android/media/MediaCodecInfo$CodecProfileLevel");
    jobjectArray pla = (*e)->NewObjectArray(e, npl, plc, NULL);
    jfieldID fp = (*e)->GetFieldID(e, plc, "profile", "I"), fl = (*e)->GetFieldID(e, plc, "level", "I");
    for (int k = 0; k < npl; k++) {
        jobject o = (*e)->AllocObject(e, plc);
        (*e)->SetIntField(e, o, fp, pl[k][0]); (*e)->SetIntField(e, o, fl, pl[k][1]);
        (*e)->SetObjectArrayElement(e, pla, k, o); (*e)->DeleteLocalRef(e, o);
    }
    jintArray cfa = (*e)->NewIntArray(e, ncf); (*e)->SetIntArrayRegion(e, cfa, 0, ncf, cf);
    jobject dm = fmt_to_map(e, &def), im = fmt_to_map(e, &info);
    fmt_free(&def); fmt_free(&info);
    jclass ic = (*e)->FindClass(e, "android/media/MediaCodecInfo$CodecCapabilities$CodecCapsLegacyImpl");
    jobject impl = (*e)->NewObject(e, ic, (*e)->GetMethodID(e, ic, "<init>",
        "([Landroid/media/MediaCodecInfo$CodecProfileLevel;[IZLjava/util/Map;Ljava/util/Map;)V"), pla, cfa, (jboolean)d->encoder, dm, im);
    if (!impl) return NULL;
    jclass cc = (*e)->FindClass(e, "android/media/MediaCodecInfo$CodecCapabilities");
    return (*e)->NewObject(e, cc, (*e)->GetMethodID(e, cc, "<init>", "(Landroid/media/MediaCodecInfo$CodecCapabilities$CodecCapsIntf;)V"), impl);
}
static const JNINativeMethod list_methods[] = {
    {"native_init", "()V", ml_init}, {"native_getCodecCount", "()I", ml_count},
    {"getCodecName", "(I)Ljava/lang/String;", ml_name}, {"getCanonicalName", "(I)Ljava/lang/String;", ml_name},
    {"getAttributes", "(I)I", ml_attrs}, {"getSupportedTypes", "(I)[Ljava/lang/String;", ml_types},
    {"getCodecCapabilities", "(ILjava/lang/String;)Landroid/media/MediaCodecInfo$CodecCapabilities;", ml_caps},
    {"native_getGlobalSettings", "()Ljava/util/Map;", ml_global}, {"findCodecByName", "(Ljava/lang/String;)I", ml_find},
};

/* ================= MediaCodec ================= */
enum { INFO_TRY_AGAIN_LATER = -1, INFO_OUTPUT_FORMAT_CHANGED = -2, INFO_OUTPUT_BUFFERS_CHANGED = -3 };
enum { EVENT_CALLBACK = 1, CB_INPUT_AVAILABLE = 1, CB_OUTPUT_AVAILABLE = 2, CB_ERROR = 3, CB_OUTPUT_FORMAT_CHANGE = 4 };
enum { S_FREE, S_APP, S_CODEC };   /* input: available / dequeued by the app / queued to the component */
#define NIN 8
#define NOUT 12
#define MARK_FMT (-100)
typedef struct { uint8_t *mem; int cap; int state; } InSlot;
typedef struct { uint8_t *mem; int cap; int size; AVFrame *frame; int64_t pts; uint32_t flags; int state; } OutSlot;   /* state: 0 free, 1 ready, 2 app */
typedef struct {
    jobject weak; const C2Desc *d; C2Component *c; Renderer *rn; void *anw;
    pthread_mutex_t m; pthread_cond_t cv;
    int configured, started, async, flushing, eos_out, buffers_changed;
    InSlot in[NIN]; int inq[NIN], inq_n;            /* available input slots, FIFO */
    OutSlot out[NOUT]; int rq[NOUT + 8], rq_n;      /* ready outputs and format marks, FIFO */
    Fmt in_fmt, out_fmt, fmtq[4]; int fmtq_n;
    int64_t rendered;
} Codec;
static jmethodID m_codec_post;
#define CODEC(e, t) ((Codec *)(intptr_t)get_long(e, t, "mNativeContext"))

static void post(Codec *k, int what, int a1, int a2, jobject obj, JNIEnv *e) {
    jobject o = (*e)->NewLocalRef(e, k->weak);
    if (!o) return;
    (*e)->CallVoidMethod(e, o, m_codec_post, what, a1, a2, obj);
    if ((*e)->ExceptionCheck(e)) { (*e)->ExceptionDescribe(e); (*e)->ExceptionClear(e); }
    (*e)->DeleteLocalRef(e, o);
}
static jobject new_info(JNIEnv *e, OutSlot *s) {
    jobject i = (*e)->NewObject(e, c_bufferinfo, m_bi_new);
    (*e)->CallVoidMethod(e, i, m_bi_set, 0, s->size, (jlong)s->pts, (jint)s->flags);
    return i;
}
/* async mode: hand everything that is ready to the app's callback (called without the lock) */
static void async_input(Codec *k, int slot) {
    JNIEnv *e = media_env();
    post(k, EVENT_CALLBACK, CB_INPUT_AVAILABLE, slot, NULL, e);
}
static void in_done(void *u, int slot) {
    Codec *k = u;
    pthread_mutex_lock(&k->m);
    if (slot < 0 || slot >= NIN || k->in[slot].state != S_CODEC) { pthread_mutex_unlock(&k->m); return; }
    k->in[slot].state = S_FREE;
    int async = k->async && !k->flushing;
    if (async) k->in[slot].state = S_APP; else { k->inq[k->inq_n++] = slot; pthread_cond_broadcast(&k->cv); }
    pthread_mutex_unlock(&k->m);
    if (async) async_input(k, slot);
}
static void free_block(C2Block *b) { free(b->data); if (b->frame) av_frame_free(&b->frame); }
static void slot_clear(OutSlot *s) { if (s->frame) av_frame_free(&s->frame); s->size = 0; s->flags = 0; s->state = 0; }
static void on_output(void *u, C2Block *b) {
    Codec *k = u;
    pthread_mutex_lock(&k->m);
    int i;
    for (;;) {
        if (k->flushing || !k->started) { pthread_mutex_unlock(&k->m); free_block(b); return; }
        for (i = 0; i < NOUT && k->out[i].state; i++) ;
        if (i < NOUT) break;
        pthread_cond_wait(&k->cv, &k->m);   /* every output slot is with the app or queued: wait for a release */
    }
    OutSlot *s = &k->out[i];
    s->pts = b->pts_us; s->flags = b->flags; s->size = b->size;
    if (b->frame) { s->frame = b->frame; b->frame = NULL; s->size = 0; }
    else if (b->size > 0) {
        if (b->size > s->cap) { free(s->mem); s->cap = b->size; s->mem = malloc(s->cap); k->buffers_changed = 1; }
        memcpy(s->mem, b->data, b->size);
    }
    free_block(b);
    s->state = 1;
    int async = k->async;
    if (!async) { k->rq[k->rq_n++] = i; pthread_cond_broadcast(&k->cv); } else s->state = 2;
    pthread_mutex_unlock(&k->m);
    if (async) {
        JNIEnv *e = media_env();
        jobject info = new_info(e, s);
        post(k, EVENT_CALLBACK, CB_OUTPUT_AVAILABLE, i, info, e);
        (*e)->DeleteLocalRef(e, info);
    }
}
static void on_format(void *u, const Fmt *f) {
    Codec *k = u;
    pthread_mutex_lock(&k->m);
    if (k->async) {
        fmt_free(&k->out_fmt); fmt_copy(&k->out_fmt, f);
        pthread_mutex_unlock(&k->m);
        JNIEnv *e = media_env();
        jobject m = fmt_to_map(e, f);
        post(k, EVENT_CALLBACK, CB_OUTPUT_FORMAT_CHANGE, 0, m, e);
        (*e)->DeleteLocalRef(e, m);
        return;
    }
    if (k->fmtq_n < 4) { fmt_copy(&k->fmtq[k->fmtq_n++], f); k->rq[k->rq_n++] = MARK_FMT; }
    pthread_cond_broadcast(&k->cv);
    pthread_mutex_unlock(&k->m);
}
static void on_error(void *u, int err) {
    Codec *k = u;
    MLOG("%s: codec error %d", k->d->name, err);
    if (!k->async) return;   /* sync mode: the app sees no more output (AOSP: dequeue throws CodecException) */
    JNIEnv *e = media_env();
    jclass ce = (*e)->FindClass(e, "android/media/MediaCodec$CodecException");
    jobject x = (*e)->NewObject(e, ce, (*e)->GetMethodID(e, ce, "<init>", "(IILjava/lang/String;)V"), -1, 0, (*e)->NewStringUTF(e, "codec error"));
    post(k, EVENT_CALLBACK, CB_ERROR, 0, x, e);
}

static void mc_init(JNIEnv *e, jclass c) {
    m_codec_post = (*e)->GetMethodID(e, c, "postEventFromNative", "(IIILjava/lang/Object;)V");
}
static void mc_setup(JNIEnv *e, jobject t, jstring name, jboolean is_type, jboolean encoder, jint pid, jint uid) {
    (void)pid; (void)uid;
    const char *s = (*e)->GetStringUTFChars(e, name, NULL);
    const C2Desc *d = NULL, *all; int n = c2_list(&all);
    for (int i = 0; i < n && !d; i++)
        if (is_type ? !strcasecmp(all[i].mime, s) && all[i].encoder == encoder : !strcmp(all[i].name, s)) d = &all[i];
    if (!d) MLOG("no codec for %s %s", is_type ? "type" : "name", s);
    (*e)->ReleaseStringUTFChars(e, name, s);
    if (!d) { throw(e, "java/lang/IllegalArgumentException", "Failed to initialize, error 0xfffffffe"); return; }
    Codec *k = calloc(1, sizeof *k);
    k->weak = (*e)->NewWeakGlobalRef(e, t); k->d = d;
    pthread_mutex_init(&k->m, NULL); pthread_cond_init(&k->cv, NULL);
    C2Listener l = {k, in_done, on_output, on_format, on_error};
    k->c = c2_create(d, &l);
    set_long(e, t, "mNativeContext", (jlong)(intptr_t)k);
}
static void codec_reset_buffers(Codec *k) {
    k->inq_n = 0; k->rq_n = 0;
    for (int i = 0; i < NIN; i++) { k->in[i].state = S_FREE; k->inq[k->inq_n++] = i; }
    for (int i = 0; i < NOUT; i++) slot_clear(&k->out[i]);
    for (int i = 0; i < k->fmtq_n; i++) fmt_free(&k->fmtq[i]);
    k->fmtq_n = 0;
}
static void mc_configure(JNIEnv *e, jobject t, jobjectArray keys, jobjectArray vals, jobject surface, jobject crypto, jobject desc, jint flags) {
    Codec *k = CODEC(e, t); if (!k) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    if (crypto || desc) { throw(e, "java/lang/IllegalArgumentException", "crypto/descrambler not supported"); return; }
    Fmt f = {0}; fmt_from_java(e, keys, vals, &f);
    if (k->d->encoder != !!(flags & 1)) MLOG("%s: CONFIGURE_FLAG_ENCODE %d on a %s", k->d->name, flags & 1, k->d->encoder ? "encoder" : "decoder");
    if (surface && k->d->video && !k->d->encoder) {
        k->anw = surface_window(e, surface);
        if (k->anw) k->rn = rn_open(k->anw);
        if (!k->rn) MLOG("%s: Surface without EGL window: frames are not shown", k->d->name);
    }
    if (c2_config(k->c, &f, surface != NULL && k->d->video && !k->d->encoder) < 0) {
        fmt_free(&f); throw(e, "java/lang/IllegalArgumentException", "configure failed"); return;
    }
    fmt_free(&k->in_fmt); fmt_copy(&k->in_fmt, &f);
    fmt_free(&k->out_fmt);
    int w = fmt_int(&f, "width", 0), h = fmt_int(&f, "height", 0);
    int incap = fmt_int(&f, "max-input-size", 0);
    if (k->d->encoder) {
        fmt_set_str(&k->out_fmt, "mime", k->d->mime);
        if (incap <= 0) incap = k->d->video ? w * h * 3 / 2 : 65536;
    } else if (k->d->video) {
        fmt_set_str(&k->out_fmt, "mime", "video/raw"); fmt_set_int(&k->out_fmt, "width", w); fmt_set_int(&k->out_fmt, "height", h);
        fmt_set_int(&k->out_fmt, "color-format", surface ? 0x7F000789 : (int)fmt_int(&f, "color-format", 0x7F420888));
        if (incap <= 0) incap = w * h > 1920 * 1088 ? 4 << 20 : 2 << 20;
    } else {
        fmt_set_str(&k->out_fmt, "mime", "audio/raw");
        fmt_set_int(&k->out_fmt, "sample-rate", fmt_int(&f, "sample-rate", 44100));
        fmt_set_int(&k->out_fmt, "channel-count", fmt_int(&f, "channel-count", 2));
        fmt_set_int(&k->out_fmt, "pcm-encoding", fmt_int(&f, "pcm-encoding", 2));
        if (incap <= 0) incap = 65536;
    }
    fmt_set_int(&k->in_fmt, "max-input-size", incap);
    for (int i = 0; i < NIN; i++) { free(k->in[i].mem); k->in[i].mem = malloc(incap); k->in[i].cap = incap; }
    int ocap = k->d->encoder ? (k->d->video ? w * h * 3 / 2 + 65536 : 65536) : k->d->video ? w * h * 3 / 2 : 65536;
    for (int i = 0; i < NOUT; i++) if (k->out[i].cap < ocap) { free(k->out[i].mem); k->out[i].mem = malloc(ocap > 0 ? ocap : 1); k->out[i].cap = ocap; }
    codec_reset_buffers(k);
    k->configured = 1;
    MLOG("%s: configured %dx%d surface %s", k->d->name, w, h, k->rn ? "EGL" : surface ? "none" : "-");
    fmt_free(&f);
}
static void mc_set_callback(JNIEnv *e, jobject t, jobject cb) { Codec *k = CODEC(e, t); if (k) k->async = cb != NULL; }
static void mc_start(JNIEnv *e, jobject t) {
    Codec *k = CODEC(e, t); if (!k || !k->configured) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    int first = !k->started;
    k->started = 1;   /* before c2_start: an encoder delivers its csd output from there */
    if (first && c2_start(k->c) < 0) { k->started = 0; throw(e, "java/lang/IllegalStateException", "start failed"); return; }
    pthread_mutex_lock(&k->m);
    int post_in[NIN], n = 0;
    if (k->async) { for (int i = 0; i < k->inq_n; i++) { post_in[n++] = k->inq[i]; k->in[k->inq[i]].state = S_APP; } k->inq_n = 0; }
    pthread_mutex_unlock(&k->m);
    for (int i = 0; i < n; i++) post(k, EVENT_CALLBACK, CB_INPUT_AVAILABLE, post_in[i], NULL, e);
}
static void codec_quiesce(Codec *k, int stop) {
    pthread_mutex_lock(&k->m); k->flushing = 1; pthread_cond_broadcast(&k->cv); pthread_mutex_unlock(&k->m);
    if (stop) c2_stop(k->c); else c2_flush(k->c);
    if (k->rn) rn_flush(k->rn);
    pthread_mutex_lock(&k->m);
    codec_reset_buffers(k); k->flushing = 0; k->eos_out = 0;
    if (stop) k->started = 0;
    pthread_mutex_unlock(&k->m);
}
static void mc_flush(JNIEnv *e, jobject t) {
    Codec *k = CODEC(e, t); if (!k || !k->started) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    codec_quiesce(k, 0);
    /* async: the app calls start() again, which hands out the inputs (as AOSP's resume) */
}
static void codec_drop_surface(Codec *k) {
    if (k->rn) { rn_close(k->rn); k->rn = NULL; }
    if (k->anw) { window_unref(k->anw); k->anw = NULL; }
}
static jclass c_input;   /* probe.InputSurface */
static void input_close(JNIEnv *e, jobject t) {   /* its thread feeds the codec: ends first (on_output must not block it meanwhile) */
    Codec *k = CODEC(e, t);
    if (!c_input || !k || !k->d->encoder) return;
    (*e)->CallStaticVoidMethod(e, c_input, (*e)->GetStaticMethodID(e, c_input, "close", "(Ljava/lang/Object;)V"), t);
}
static void mc_stop(JNIEnv *e, jobject t) { Codec *k = CODEC(e, t); if (!k) return; input_close(e, t); codec_quiesce(k, 1); k->configured = 0; codec_drop_surface(k); }
static void mc_reset(JNIEnv *e, jobject t) { mc_stop(e, t); }
static void mc_release(JNIEnv *e, jobject t) {
    Codec *k = CODEC(e, t); if (!k) return;
    input_close(e, t);
    set_long(e, t, "mNativeContext", 0);
    codec_quiesce(k, 1); codec_drop_surface(k);
    c2_release(k->c);
    for (int i = 0; i < NIN; i++) free(k->in[i].mem);
    for (int i = 0; i < NOUT; i++) free(k->out[i].mem);
    fmt_free(&k->in_fmt); fmt_free(&k->out_fmt);
    (*e)->DeleteWeakGlobalRef(e, k->weak);
    free(k);
}
static int wait_until(Codec *k, int64_t deadline_ns) {   /* 0: timed out */
    if (deadline_ns == 0) return 0;
    if (deadline_ns < 0) { pthread_cond_wait(&k->cv, &k->m); return 1; }
    struct timespec ts; int64_t rt; clock_gettime(CLOCK_REALTIME, &ts);
    rt = ts.tv_sec * 1000000000LL + ts.tv_nsec + (deadline_ns - now_ns());
    if (rt <= ts.tv_sec * 1000000000LL + ts.tv_nsec) return 0;
    ts.tv_sec = rt / 1000000000LL; ts.tv_nsec = rt % 1000000000LL;
    pthread_cond_timedwait(&k->cv, &k->m, &ts);
    return 1;
}
static int64_t deadline(jlong us) { return us < 0 ? -1 : us == 0 ? 0 : now_ns() + us * 1000; }
static jint mc_dequeue_input(JNIEnv *e, jobject t, jlong timeout) {
    Codec *k = CODEC(e, t); if (!k || !k->started || k->async) { throw(e, "java/lang/IllegalStateException", NULL); return -1; }
    int64_t dl = deadline(timeout); int r = INFO_TRY_AGAIN_LATER;
    pthread_mutex_lock(&k->m);
    for (;;) {
        if (k->inq_n) { r = k->inq[0]; memmove(k->inq, k->inq + 1, --k->inq_n * sizeof *k->inq); k->in[r].state = S_APP; break; }
        if (!wait_until(k, dl) || (dl > 0 && now_ns() >= dl)) break;
    }
    pthread_mutex_unlock(&k->m);
    return r;
}
static void mc_queue_input(JNIEnv *e, jobject t, jint index, jint off, jint size, jlong pts, jint flags) {
    Codec *k = CODEC(e, t); if (!k || !k->started) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    if (index < 0 || index >= NIN || k->in[index].state != S_APP || off < 0 || size < 0 || off + size > k->in[index].cap) {
        throw(e, "java/lang/IllegalArgumentException", NULL); return;
    }
    pthread_mutex_lock(&k->m); k->in[index].state = S_CODEC; pthread_mutex_unlock(&k->m);
    if (c2_queue(k->c, index, k->in[index].mem + off, size, pts, flags) < 0) throw(e, "java/lang/IllegalStateException", "queue full");
}
static jint mc_dequeue_output(JNIEnv *e, jobject t, jobject info, jlong timeout) {
    Codec *k = CODEC(e, t); if (!k || !k->started || k->async) { throw(e, "java/lang/IllegalStateException", NULL); return -1; }
    int64_t dl = deadline(timeout); int r = INFO_TRY_AGAIN_LATER;
    pthread_mutex_lock(&k->m);
    for (;;) {
        if (k->rq_n) {
            int head = k->rq[0];
            if (head >= 0 && k->buffers_changed && !k->rn) { k->buffers_changed = 0; r = INFO_OUTPUT_BUFFERS_CHANGED; break; }
            memmove(k->rq, k->rq + 1, --k->rq_n * sizeof *k->rq);
            if (head == MARK_FMT) {
                fmt_free(&k->out_fmt); k->out_fmt = k->fmtq[0];
                memmove(k->fmtq, k->fmtq + 1, --k->fmtq_n * sizeof *k->fmtq); memset(&k->fmtq[k->fmtq_n], 0, sizeof(Fmt));
                r = INFO_OUTPUT_FORMAT_CHANGED; break;
            }
            OutSlot *s = &k->out[head]; s->state = 2; r = head;
            pthread_mutex_unlock(&k->m);
            (*e)->CallVoidMethod(e, info, m_bi_set, 0, s->size, (jlong)s->pts, (jint)s->flags);
            return r;
        }
        if (!wait_until(k, dl) || (dl > 0 && now_ns() >= dl)) break;
    }
    pthread_mutex_unlock(&k->m);
    return r;
}
static void mc_release_output(JNIEnv *e, jobject t, jint index, jboolean render, jboolean update_pts, jlong time_ns) {
    Codec *k = CODEC(e, t); if (!k) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    if (index < 0 || index >= NOUT || k->out[index].state != 2) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    pthread_mutex_lock(&k->m);
    OutSlot *s = &k->out[index];
    AVFrame *f = s->frame; s->frame = NULL;
    slot_clear(s);
    pthread_cond_broadcast(&k->cv);
    pthread_mutex_unlock(&k->m);
    if (f && render && k->rn) { rn_queue(k->rn, f, update_pts ? time_ns : 0); k->rendered++; }
    else if (f) av_frame_free(&f);
}
static void mc_eos(JNIEnv *e, jobject t) {
    if (!c_input || !(*e)->CallStaticBooleanMethod(e, c_input, (*e)->GetStaticMethodID(e, c_input, "end", "(Ljava/lang/Object;)Z"), t))
        throw(e, "java/lang/IllegalStateException", "no input surface");
}
static jobject mc_get_format(JNIEnv *e, jobject t, jboolean input) {
    Codec *k = CODEC(e, t); if (!k || !k->configured) { throw(e, "java/lang/IllegalStateException", NULL); return NULL; }
    pthread_mutex_lock(&k->m);
    jobject m = fmt_to_map(e, input ? &k->in_fmt : &k->out_fmt);
    pthread_mutex_unlock(&k->m);
    return m;
}
static jobject mc_get_output_format(JNIEnv *e, jobject t, jint index) { (void)index; return mc_get_format(e, t, JNI_FALSE); }
static jobject bb_over(JNIEnv *e, uint8_t *p, int cap, int pos, int lim) {
    jobject b = (*e)->NewDirectByteBuffer(e, p, cap);
    jobject o = (*e)->CallObjectMethod(e, b, m_bb_order, (*e)->CallStaticObjectMethod(e, c_byteorder, m_bo_native));
    (*e)->DeleteLocalRef(e, o);
    o = (*e)->CallObjectMethod(e, b, m_bb_lim, lim); (*e)->DeleteLocalRef(e, o);
    o = (*e)->CallObjectMethod(e, b, m_bb_pos, pos); (*e)->DeleteLocalRef(e, o);
    return b;
}
static jobjectArray mc_get_buffers(JNIEnv *e, jobject t, jboolean input) {
    Codec *k = CODEC(e, t); if (!k || !k->started || k->async) { throw(e, "java/lang/IllegalStateException", NULL); return NULL; }
    int n = input ? NIN : NOUT;
    jobjectArray a = (*e)->NewObjectArray(e, n, c_bytebuffer, NULL);
    for (int i = 0; i < n; i++) {
        if (!input && k->rn) continue;   /* Surface output: no CPU-visible buffers */
        jobject b = input ? bb_over(e, k->in[i].mem, k->in[i].cap, 0, k->in[i].cap) : bb_over(e, k->out[i].mem, k->out[i].cap, 0, k->out[i].size);
        (*e)->SetObjectArrayElement(e, a, i, b); (*e)->DeleteLocalRef(e, b);
    }
    return a;
}
static jobject mc_get_buffer(JNIEnv *e, jobject t, jboolean input, jint i) {
    Codec *k = CODEC(e, t); if (!k || !k->started) { throw(e, "java/lang/IllegalStateException", NULL); return NULL; }
    if (input) return i >= 0 && i < NIN && k->in[i].state == S_APP ? bb_over(e, k->in[i].mem, k->in[i].cap, 0, k->in[i].cap) : NULL;
    if (i < 0 || i >= NOUT || k->out[i].state != 2 || k->out[i].frame || k->rn) return NULL;
    return bb_over(e, k->out[i].mem, k->out[i].cap, 0, k->out[i].size);
}
static jobject mc_null(JNIEnv *e, jobject t) { (void)e; (void)t; return NULL; }
static jobject mc_get_image(JNIEnv *e, jobject t, jboolean input, jint i) { (void)e; (void)t; (void)input; (void)i; return NULL; }
static jstring mc_name(JNIEnv *e, jobject t) { Codec *k = CODEC(e, t); if (!k) { throw(e, "java/lang/IllegalStateException", NULL); return NULL; } return (*e)->NewStringUTF(e, k->d->name); }
static jobject mc_codec_info(JNIEnv *e, jobject t) {
    Codec *k = CODEC(e, t); if (!k) return NULL;
    jclass l = (*e)->FindClass(e, "android/media/MediaCodecList");
    jmethodID m = (*e)->GetStaticMethodID(e, l, "getInfoFor", "(Ljava/lang/String;)Landroid/media/MediaCodecInfo;");
    return (*e)->CallStaticObjectMethod(e, l, m, (*e)->NewStringUTF(e, k->d->name));
}
static jobject mc_metrics(JNIEnv *e, jobject t) {
    (void)t; jclass c = (*e)->FindClass(e, "android/os/PersistableBundle");
    return (*e)->NewObject(e, c, (*e)->GetMethodID(e, c, "<init>", "()V"));
}
static jobject mc_list(JNIEnv *e, jobject t) { (void)t; return (*e)->NewObject(e, c_arraylist, m_al_new); }
static jobject mc_slist(JNIEnv *e, jclass t) { (void)t; return (*e)->NewObject(e, c_arraylist, m_al_new); }
static void mc_set_params(JNIEnv *e, jobject t, jobjectArray keys, jobjectArray vals) {
    Codec *k = CODEC(e, t); if (!k) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    Fmt f = {0}; fmt_from_java(e, keys, vals, &f);
    if (fmt_get(&f, "request-sync")) c2_request_sync(k->c);
    fmt_free(&f);
}
static void mc_set_surface(JNIEnv *e, jobject t, jobject surface) {
    Codec *k = CODEC(e, t); if (!k) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    Renderer *old = k->rn; void *oldw = k->anw;
    k->anw = surface_window(e, surface); k->rn = k->anw ? rn_open(k->anw) : NULL;
    if (old) rn_close(old);
    if (oldw) window_unref(oldw);
}
static void mc_nop_b(JNIEnv *e, jobject t, jboolean b) { (void)e; (void)t; (void)b; }
static void mc_nop_i(JNIEnv *e, jobject t, jint i) { (void)e; (void)t; (void)i; }
static void mc_nop_ii(JNIEnv *e, jobject t, jint a, jint b) { (void)e; (void)t; (void)a; (void)b; }
static void mc_unsupported(JNIEnv *e, jobject t) { (void)t; throw(e, "java/lang/IllegalStateException", "not supported"); }
static void mc_unsupported_o(JNIEnv *e, jobject t, jobject o) { (void)t; (void)o; throw(e, "java/lang/IllegalStateException", "not supported"); }
static void in_wait(JNIEnv *e, jclass k, jobject surface) {
    (void)k;
    void *w = surface_window(e, surface);
    window_wait(w);
    window_unref(w);
}
/* input surface: probe.InputSurface (an ImageReader's Surface, its frames come back through nFeed on its thread) */
static jobject mc_input_surface(JNIEnv *e, jobject t) {
    Codec *k = CODEC(e, t);
    if (!k || !k->configured || k->started || !k->d->encoder || !k->d->video || !c_input) { throw(e, "java/lang/IllegalStateException", "createInputSurface: not a configured video encoder"); return NULL; }
    return (*e)->CallStaticObjectMethod(e, c_input, (*e)->GetStaticMethodID(e, c_input, "create", "(Ljava/lang/Object;JII)Landroid/view/Surface;"),
        t, (jlong)(intptr_t)k, (jint)fmt_int(&k->in_fmt, "width", 0), (jint)fmt_int(&k->in_fmt, "height", 0));
}
static jboolean in_feed(JNIEnv *e, jclass c, jlong h, jobject buf, jint stride, jint w, jint hh, jlong pts) {
    (void)c; Codec *k = (Codec *)(intptr_t)h;
    const uint8_t *src = (*e)->GetDirectBufferAddress(e, buf);
    if (!k->started || c2_pending(k->c) > 2) return JNI_FALSE;
    int ow = fmt_int(&k->in_fmt, "width", 0), oh = fmt_int(&k->in_fmt, "height", 0), size = av_image_get_buffer_size(AV_PIX_FMT_YUV420P, ow, oh, 1);
    uint8_t *out = malloc(size), *dst[4]; int ls[4];
    av_image_fill_arrays(dst, ls, out, AV_PIX_FMT_YUV420P, ow, oh, 1);
    struct SwsContext *s = sws_getContext(w, hh, AV_PIX_FMT_RGBA, ow, oh, AV_PIX_FMT_YUV420P, SWS_BILINEAR, NULL, NULL, NULL);
    sws_scale(s, (const uint8_t *const[]){src}, (const int[]){stride}, 0, hh, dst, ls);
    sws_freeContext(s);
    c2_queue(k->c, -1, out, size, pts, 0);
    free(out);
    return JNI_TRUE;
}
static void in_eos(JNIEnv *e, jclass c, jlong h) { (void)e; (void)c; c2_queue(((Codec *)(intptr_t)h)->c, -1, NULL, 0, 0, C2_FLAG_EOS); }
static const JNINativeMethod codec_methods[] = {
    {"native_init", "()V", mc_init}, {"native_setup", "(Ljava/lang/String;ZZII)V", mc_setup},
    {"native_finalize", "()V", mc_release}, {"native_release", "()V", mc_release}, {"native_reset", "()V", mc_reset},
    {"native_setCallback", "(Landroid/media/MediaCodec$Callback;)V", mc_set_callback},
    {"native_configure", "([Ljava/lang/String;[Ljava/lang/Object;Landroid/view/Surface;Landroid/media/MediaCrypto;Landroid/os/IHwBinder;I)V", mc_configure},
    {"native_start", "()V", mc_start}, {"native_stop", "()V", mc_stop}, {"native_flush", "()V", mc_flush},
    {"native_dequeueInputBuffer", "(J)I", mc_dequeue_input}, {"native_queueInputBuffer", "(IIIJI)V", mc_queue_input},
    {"native_dequeueOutputBuffer", "(Landroid/media/MediaCodec$BufferInfo;J)I", mc_dequeue_output},
    {"releaseOutputBuffer", "(IZZJ)V", mc_release_output}, {"signalEndOfInputStream", "()V", mc_eos},
    {"getFormatNative", "(Z)Ljava/util/Map;", mc_get_format}, {"getOutputFormatNative", "(I)Ljava/util/Map;", mc_get_output_format},
    {"getBuffers", "(Z)[Ljava/nio/ByteBuffer;", mc_get_buffers}, {"getBuffer", "(ZI)Ljava/nio/ByteBuffer;", mc_get_buffer},
    {"getImage", "(ZI)Landroid/media/Image;", mc_get_image},
    {"getCanonicalName", "()Ljava/lang/String;", mc_name}, {"getOwnCodecInfo", "()Landroid/media/MediaCodecInfo;", mc_codec_info},
    {"native_getMetrics", "()Landroid/os/PersistableBundle;", mc_metrics},
    {"setParameters", "([Ljava/lang/String;[Ljava/lang/Object;)V", mc_set_params},
    {"native_setSurface", "(Landroid/view/Surface;)V", mc_set_surface},
    {"native_detachOutputSurface", "()V", mc_unsupported},
    {"native_setInputSurface", "(Landroid/view/Surface;)V", mc_unsupported_o},
    {"createInputSurface", "()Landroid/view/Surface;", mc_input_surface},
    {"setVideoScalingMode", "(I)V", mc_nop_i}, {"native_setAudioPresentation", "(II)V", mc_nop_ii},
    {"native_enableOnFrameRenderedListener", "(Z)V", mc_nop_b}, {"native_enableOnFirstTunnelFrameReadyListener", "(Z)V", mc_nop_b},
    {"native_getSupportedVendorParameters", "()Ljava/util/List;", mc_list},
    {"native_getRequiredResources", "()Ljava/util/List;", mc_list},
    {"native_getGloballyAvailableResources", "()Ljava/util/List;", mc_slist},
    {"native_getParameterDescriptor", "(Ljava/lang/String;)Landroid/media/MediaCodec$ParameterDescriptor;", mc_null},
};

/* ================= MediaExtractor ================= */
typedef struct { int fd; int64_t off, len, pos; } FdIo;
static int fdio_read(void *u, uint8_t *b, int n) {
    FdIo *f = u;
    if (f->pos >= f->len) return AVERROR_EOF;
    if (n > f->len - f->pos) n = f->len - f->pos;
    ssize_t r = pread(f->fd, b, n, f->off + f->pos);
    if (r <= 0) return r == 0 ? AVERROR_EOF : AVERROR(errno);
    f->pos += r; return (int)r;
}
static int64_t fdio_seek(void *u, int64_t o, int whence) {
    FdIo *f = u;
    if (whence == AVSEEK_SIZE) return f->len;
    whence &= ~AVSEEK_FORCE;
    int64_t n = whence == SEEK_SET ? o : whence == SEEK_CUR ? f->pos + o : whence == SEEK_END ? f->len + o : -1;
    if (n < 0) return -1;
    f->pos = n; return n;
}
typedef struct {
    AVFormatContext *fmt; AVIOContext *io; FdIo *fio;
    int *selected; AVBSFContext **bsf; AVPacket *cur; int have, eos;
} Extractor;
#define EXTRACTOR(e, t) ((Extractor *)(intptr_t)get_long(e, t, "mNativeContext"))
static void ex_close(Extractor *x) {
    if (x->bsf && x->fmt) for (unsigned i = 0; i < x->fmt->nb_streams; i++) av_bsf_free(&x->bsf[i]);
    free(x->bsf); x->bsf = NULL; free(x->selected); x->selected = NULL;
    if (x->fmt) avformat_close_input(&x->fmt);
    if (x->io) { av_freep(&x->io->buffer); avio_context_free(&x->io); }
    if (x->fio) { close(x->fio->fd); free(x->fio); x->fio = NULL; }
    av_packet_free(&x->cur); x->have = x->eos = 0;
}
static void ex_init(JNIEnv *e, jclass c) { (void)e; (void)c; }
static void ex_setup(JNIEnv *e, jobject t) { set_long(e, t, "mNativeContext", (jlong)(intptr_t)calloc(1, sizeof(Extractor))); }
static void ex_release(JNIEnv *e, jobject t) {
    Extractor *x = EXTRACTOR(e, t); if (!x) return;
    set_long(e, t, "mNativeContext", 0); ex_close(x); free(x);
}
static int ex_open(JNIEnv *e, Extractor *x, const char *url) {
    ex_close(x);
    x->fmt = avformat_alloc_context();
    if (x->fio) {
        x->io = avio_alloc_context(av_malloc(65536), 65536, 0, x->fio, fdio_read, NULL, fdio_seek);
        x->fmt->pb = x->io;
    }
    if (avformat_open_input(&x->fmt, url, NULL, NULL) < 0) { x->fmt = NULL; throw(e, "java/io/IOException", "Failed to instantiate extractor."); return -1; }
    if (avformat_find_stream_info(x->fmt, NULL) < 0) MLOG("extractor: no stream info");
    int n = x->fmt->nb_streams;
    x->selected = calloc(n, sizeof *x->selected); x->bsf = calloc(n, sizeof *x->bsf);
    x->cur = av_packet_alloc();
    for (int i = 0; i < n; i++) {   /* H.264/HEVC from mp4/mkv: length-prefixed NAL units -> Annex B as Android's extractors */
        AVCodecParameters *p = x->fmt->streams[i]->codecpar;
        const char *bn = p->codec_id == AV_CODEC_ID_H264 ? "h264_mp4toannexb" : p->codec_id == AV_CODEC_ID_HEVC ? "hevc_mp4toannexb" : NULL;
        if (!bn || !p->extradata_size || p->extradata[0] != 1) continue;
        av_bsf_alloc(av_bsf_get_by_name(bn), &x->bsf[i]);
        avcodec_parameters_copy(x->bsf[i]->par_in, p); x->bsf[i]->time_base_in = x->fmt->streams[i]->time_base;
        if (av_bsf_init(x->bsf[i]) < 0) av_bsf_free(&x->bsf[i]);
    }
    return 0;
}
static void ex_set_fd(JNIEnv *e, jobject t, jobject fdo, jlong off, jlong len) {
    Extractor *x = EXTRACTOR(e, t); if (!x) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    int fd = (*e)->GetIntField(e, fdo, (*e)->GetFieldID(e, (*e)->GetObjectClass(e, fdo), "descriptor", "I"));
    ex_close(x);
    FdIo *f = calloc(1, sizeof *f); f->fd = dup(fd); f->off = off; f->len = len;
    if (f->len <= 0 || f->len == 0x7ffffffffffffffLL) { off_t end = lseek(f->fd, 0, SEEK_END); f->len = end - off; }
    x->fio = f;
    ex_open(e, x, NULL);
}
static void ex_set_path(JNIEnv *e, jobject t, jobject http, jstring path, jobjectArray keys, jobjectArray vals) {
    (void)http; (void)keys; (void)vals;
    Extractor *x = EXTRACTOR(e, t); if (!x) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    const char *s = (*e)->GetStringUTFChars(e, path, NULL);
    char *u = strdup(strncmp(s, "file://", 7) == 0 ? s + 7 : s);
    (*e)->ReleaseStringUTFChars(e, path, s);
    ex_close(x); ex_open(e, x, u); free(u);
}
static void ex_set_mds(JNIEnv *e, jobject t, jobject ds) { (void)t; (void)ds; throw(e, "java/io/IOException", "MediaDataSource not supported"); }
static void ex_set_cas(JNIEnv *e, jobject t, jobject b) { (void)t; (void)b; throw(e, "java/lang/IllegalArgumentException", "no MediaCas"); }
static jint ex_count(JNIEnv *e, jobject t) { Extractor *x = EXTRACTOR(e, t); return x && x->fmt ? (jint)x->fmt->nb_streams : 0; }
/* SPS/PPS of an avcC box (or hvcC arrays) as Annex B units: csd-0, csd-1 as MPEG4Extractor gives them */
static void avc_csd(Fmt *f, const uint8_t *p, int n) {
    if (n < 7 || p[0] != 1) { if (n > 0) fmt_set_buf(f, "csd-0", p, n); return; }
    uint8_t sps[4096], pps[4096]; int ls = 0, lp = 0, i = 5, cnt = p[i++] & 31;
    for (int k = 0; k < cnt && i + 2 <= n; k++) {
        int l = p[i] << 8 | p[i + 1]; i += 2;
        if (i + l > n || ls + l + 4 > (int)sizeof sps) break;
        memcpy(sps + ls, "\0\0\0\1", 4); memcpy(sps + ls + 4, p + i, l); ls += l + 4; i += l;
    }
    cnt = i < n ? p[i++] : 0;
    for (int k = 0; k < cnt && i + 2 <= n; k++) {
        int l = p[i] << 8 | p[i + 1]; i += 2;
        if (i + l > n || lp + l + 4 > (int)sizeof pps) break;
        memcpy(pps + lp, "\0\0\0\1", 4); memcpy(pps + lp + 4, p + i, l); lp += l + 4; i += l;
    }
    if (ls) fmt_set_buf(f, "csd-0", sps, ls);
    if (lp) fmt_set_buf(f, "csd-1", pps, lp);
}
static void hevc_csd(Fmt *f, const uint8_t *p, int n) {
    if (n < 23 || p[0] != 1) { if (n > 0) fmt_set_buf(f, "csd-0", p, n); return; }
    uint8_t *o = malloc(n * 2 + 64); int lo = 0, i = 22, arrays = p[i++];
    for (int a = 0; a < arrays && i + 3 <= n; a++) {
        int cnt = p[i + 1] << 8 | p[i + 2]; i += 3;
        for (int k = 0; k < cnt && i + 2 <= n; k++) {
            int l = p[i] << 8 | p[i + 1]; i += 2;
            if (i + l > n) break;
            memcpy(o + lo, "\0\0\0\1", 4); memcpy(o + lo + 4, p + i, l); lo += l + 4; i += l;
        }
    }
    fmt_set_buf(f, "csd-0", o, lo); free(o);
}
static void le64(uint8_t *b, int64_t v) { for (int i = 0; i < 8; i++) b[i] = (uint8_t)(v >> (8 * i)); }
static jobject ex_track_format(JNIEnv *e, jobject t, jint i) {
    Extractor *x = EXTRACTOR(e, t);
    if (!x || !x->fmt || i < 0 || i >= (int)x->fmt->nb_streams) { throw(e, "java/lang/IllegalArgumentException", NULL); return NULL; }
    AVStream *s = x->fmt->streams[i]; AVCodecParameters *p = s->codecpar;
    Fmt f = {0};
    const char *mime = mime_of(p->codec_id);
    fmt_set_str(&f, "mime", mime ? mime : p->codec_type == AVMEDIA_TYPE_VIDEO ? "video/unknown" : p->codec_type == AVMEDIA_TYPE_AUDIO ? "audio/unknown" : "application/octet-stream");
    int64_t dur = s->duration > 0 ? av_rescale_q(s->duration, s->time_base, (AVRational){1, 1000000}) : x->fmt->duration > 0 ? x->fmt->duration : -1;
    if (dur > 0) fmt_set_long(&f, "durationUs", dur);
    fmt_set_int(&f, "track-id", s->id ? s->id : i + 1);
    AVDictionaryEntry *lang = av_dict_get(s->metadata, "language", NULL, 0);
    fmt_set_str(&f, "language", lang ? lang->value : "und");
    if (p->codec_type == AVMEDIA_TYPE_VIDEO) {
        fmt_set_int(&f, "width", p->width); fmt_set_int(&f, "height", p->height);
        if (s->avg_frame_rate.num > 0 && s->avg_frame_rate.den > 0) fmt_set_int(&f, "frame-rate", (int)(av_q2d(s->avg_frame_rate) + 0.5));
        fmt_set_int(&f, "max-input-size", p->width * p->height * 3 / 2 + 65536);
        const AVPacketSideData *sd = av_packet_side_data_get(p->coded_side_data, p->nb_coded_side_data, AV_PKT_DATA_DISPLAYMATRIX);
        if (sd) { int r = (int)-av_display_rotation_get((const int32_t *)sd->data); fmt_set_int(&f, "rotation-degrees", (r % 360 + 360) % 360); }
        if (p->codec_id == AV_CODEC_ID_H264) avc_csd(&f, p->extradata, p->extradata_size);
        else if (p->codec_id == AV_CODEC_ID_HEVC) hevc_csd(&f, p->extradata, p->extradata_size);
        else if (p->extradata_size) fmt_set_buf(&f, "csd-0", p->extradata, p->extradata_size);
    } else if (p->codec_type == AVMEDIA_TYPE_AUDIO) {
        fmt_set_int(&f, "sample-rate", p->sample_rate); fmt_set_int(&f, "channel-count", p->ch_layout.nb_channels);
        fmt_set_int(&f, "max-input-size", 65536);
        if (p->bit_rate > 0) fmt_set_int(&f, "bitrate", (int)p->bit_rate);
        if (p->codec_id == AV_CODEC_ID_AAC) fmt_set_int(&f, "aac-profile", p->profile >= 0 ? p->profile + 1 : 2);
        if (p->codec_id == AV_CODEC_ID_OPUS && p->extradata_size) {   /* OpusHead, codec delay, seek preroll (ns) */
            uint8_t b[8]; fmt_set_buf(&f, "csd-0", p->extradata, p->extradata_size);
            le64(b, (int64_t)p->initial_padding * 1000000000LL / 48000); fmt_set_buf(&f, "csd-1", b, 8);
            le64(b, 80000000LL); fmt_set_buf(&f, "csd-2", b, 8);
        } else if (p->extradata_size) fmt_set_buf(&f, "csd-0", p->extradata, p->extradata_size);
    }
    jobject m = fmt_to_map(e, &f); fmt_free(&f);
    return m;
}
static jobject ex_file_format(JNIEnv *e, jobject t) {
    Extractor *x = EXTRACTOR(e, t); Fmt f = {0};
    if (x && x->fmt) {
        const char *n = x->fmt->iformat->name;
        fmt_set_str(&f, "mime", strstr(n, "mp4") ? "video/mp4" : strstr(n, "matroska") ? "video/webm" : strstr(n, "ogg") ? "audio/ogg" : n);
        if (x->fmt->duration > 0) fmt_set_long(&f, "durationUs", x->fmt->duration);
    }
    jobject m = fmt_to_map(e, &f); fmt_free(&f); return m;
}
/* the next packet of a selected track (in file order) into x->cur */
static void ex_fetch(Extractor *x) {
    if (x->have || x->eos || !x->fmt) return;
    for (;;) {
        av_packet_unref(x->cur);
        if (av_read_frame(x->fmt, x->cur) < 0) { x->eos = 1; return; }
        int i = x->cur->stream_index;
        if (!x->selected[i]) continue;
        if (x->bsf[i]) {
            if (av_bsf_send_packet(x->bsf[i], x->cur) < 0 || av_bsf_receive_packet(x->bsf[i], x->cur) < 0) continue;
            x->cur->stream_index = i;
        }
        x->have = 1; return;
    }
}
static void ex_select(JNIEnv *e, jobject t, jint i) {
    Extractor *x = EXTRACTOR(e, t);
    if (!x || !x->fmt || i < 0 || i >= (int)x->fmt->nb_streams) { throw(e, "java/lang/IllegalArgumentException", NULL); return; }
    x->selected[i] = 1;
}
static void ex_unselect(JNIEnv *e, jobject t, jint i) {
    Extractor *x = EXTRACTOR(e, t);
    if (!x || !x->fmt || i < 0 || i >= (int)x->fmt->nb_streams) { throw(e, "java/lang/IllegalArgumentException", NULL); return; }
    x->selected[i] = 0;
    if (x->have && x->cur->stream_index == i) x->have = 0;
}
static void ex_seek(JNIEnv *e, jobject t, jlong us, jint mode) {
    Extractor *x = EXTRACTOR(e, t); if (!x || !x->fmt) return;
    /* SEEK_TO_PREVIOUS_SYNC 0, NEXT_SYNC 1, CLOSEST_SYNC 2, CLOSEST 3 */
    av_seek_frame(x->fmt, -1, us, mode == 1 ? 0 : AVSEEK_FLAG_BACKWARD);
    for (unsigned i = 0; i < x->fmt->nb_streams; i++) if (x->bsf[i]) av_bsf_flush(x->bsf[i]);
    x->have = x->eos = 0;
}
static jboolean ex_advance(JNIEnv *e, jobject t) {
    Extractor *x = EXTRACTOR(e, t); if (!x) return JNI_FALSE;
    ex_fetch(x); x->have = 0; ex_fetch(x);
    return x->have;
}
static jint ex_read(JNIEnv *e, jobject t, jobject bb, jint off) {
    Extractor *x = EXTRACTOR(e, t); if (!x) { throw(e, "java/lang/IllegalStateException", NULL); return -1; }
    ex_fetch(x);
    if (!x->have) return -1;
    uint8_t *d = (*e)->GetDirectBufferAddress(e, bb); jbyteArray arr = NULL; int cap;
    if (d) cap = (*e)->GetDirectBufferCapacity(e, bb);
    else {
        arr = (*e)->CallObjectMethod(e, bb, m_bb_array);
        if (!arr) { throw(e, "java/lang/IllegalArgumentException", NULL); return -1; }
        cap = (*e)->GetArrayLength(e, arr) - (*e)->CallIntMethod(e, bb, m_bb_arrayoff);
    }
    int n = x->cur->size;
    if (off < 0 || off + n > cap) { throw(e, "java/lang/IllegalArgumentException", NULL); return -1; }
    if (d) memcpy(d + off, x->cur->data, n);
    else (*e)->SetByteArrayRegion(e, arr, (*e)->CallIntMethod(e, bb, m_bb_arrayoff) + off, n, (const jbyte *)x->cur->data);
    jobject o = (*e)->CallObjectMethod(e, bb, m_bb_lim, off + n); (*e)->DeleteLocalRef(e, o);
    o = (*e)->CallObjectMethod(e, bb, m_bb_pos, off); (*e)->DeleteLocalRef(e, o);
    return n;
}
static jint ex_track_index(JNIEnv *e, jobject t) { Extractor *x = EXTRACTOR(e, t); if (!x) return -1; ex_fetch(x); return x->have ? x->cur->stream_index : -1; }
static jlong ex_time(JNIEnv *e, jobject t) {
    Extractor *x = EXTRACTOR(e, t); if (!x) return -1; ex_fetch(x);
    if (!x->have) return -1;
    int64_t ts = x->cur->pts != AV_NOPTS_VALUE ? x->cur->pts : x->cur->dts;
    return av_rescale_q(ts, x->fmt->streams[x->cur->stream_index]->time_base, (AVRational){1, 1000000});
}
static jlong ex_size(JNIEnv *e, jobject t) { Extractor *x = EXTRACTOR(e, t); if (!x) return -1; ex_fetch(x); return x->have ? x->cur->size : -1; }
static jint ex_flags(JNIEnv *e, jobject t) {
    Extractor *x = EXTRACTOR(e, t); if (!x) return -1; ex_fetch(x);
    return x->have ? (x->cur->flags & AV_PKT_FLAG_KEY ? 1 : 0) : -1;   /* SAMPLE_FLAG_SYNC */
}
static jboolean ex_crypto(JNIEnv *e, jobject t, jobject info) { (void)e; (void)t; (void)info; return JNI_FALSE; }
static jlong ex_cached(JNIEnv *e, jobject t) { (void)e; (void)t; return -1; }
static jboolean ex_cache_eos(JNIEnv *e, jobject t) { (void)e; (void)t; return JNI_TRUE; }
static jobject ex_presentations(JNIEnv *e, jobject t, jint i) { (void)t; (void)i; return (*e)->NewObject(e, c_arraylist, m_al_new); }
static void ex_log_session(JNIEnv *e, jobject t, jstring s) { (void)e; (void)t; (void)s; }
static const JNINativeMethod extractor_methods[] = {
    {"native_init", "()V", ex_init}, {"native_setup", "()V", ex_setup}, {"native_finalize", "()V", ex_release},
    {"release", "()V", ex_release},
    {"setDataSource", "(Landroid/media/MediaDataSource;)V", ex_set_mds},
    {"nativeSetDataSource", "(Landroid/os/IBinder;Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)V", ex_set_path},
    {"setDataSource", "(Ljava/io/FileDescriptor;JJ)V", ex_set_fd},
    {"nativeSetMediaCas", "(Landroid/os/IHwBinder;)V", ex_set_cas},
    {"getTrackCount", "()I", ex_count}, {"getTrackFormatNative", "(I)Ljava/util/Map;", ex_track_format},
    {"getFileFormatNative", "()Ljava/util/Map;", ex_file_format},
    {"selectTrack", "(I)V", ex_select}, {"unselectTrack", "(I)V", ex_unselect}, {"seekTo", "(JI)V", ex_seek},
    {"advance", "()Z", ex_advance}, {"readSampleData", "(Ljava/nio/ByteBuffer;I)I", ex_read},
    {"getSampleTrackIndex", "()I", ex_track_index}, {"getSampleTime", "()J", ex_time}, {"getSampleSize", "()J", ex_size},
    {"getSampleFlags", "()I", ex_flags}, {"getSampleCryptoInfo", "(Landroid/media/MediaCodec$CryptoInfo;)Z", ex_crypto},
    {"getCachedDuration", "()J", ex_cached}, {"hasCacheReachedEndOfStream", "()Z", ex_cache_eos},
    {"native_getAudioPresentations", "(I)Ljava/util/List;", ex_presentations},
    {"native_setLogSessionId", "(Ljava/lang/String;)V", ex_log_session}, {"native_getMetrics", "()Landroid/os/PersistableBundle;", mc_metrics},
};

/* ================= MediaMuxer ================= */
typedef struct { int fd; int64_t pos, size; } FdOut;
static int fdout_write(void *u, const uint8_t *b, int n) {
    FdOut *f = u; int done = 0;
    while (done < n) { ssize_t r = pwrite(f->fd, b + done, n - done, f->pos); if (r <= 0) return AVERROR(errno); done += r; f->pos += r; }
    if (f->pos > f->size) f->size = f->pos;
    return n;
}
static int64_t fdout_seek(void *u, int64_t o, int whence) {
    FdOut *f = u;
    if (whence == AVSEEK_SIZE) return f->size;
    whence &= ~AVSEEK_FORCE;
    int64_t n = whence == SEEK_SET ? o : whence == SEEK_CUR ? f->pos + o : whence == SEEK_END ? f->size + o : -1;
    if (n < 0) return -1;
    f->pos = n; return n;
}
/* decoding times: Android's muxer gets presentation times only (MediaMuxer.cpp sets kKeyDecodingTime = pts) in decoding
 * order; mp4 needs increasing dts <= pts. As FFmpeg's muxer does for streams with reordering: dts = the smallest of the
 * last REORDER+1 presentation times (the first ones below the first pts), so B-frames up to REORDER deep fit. */
#define REORDER 4
typedef struct { int64_t buf[REORDER + 1]; int n; int64_t dur; } DtsGen;
typedef struct { AVFormatContext *fmt; AVIOContext *io; FdOut out; int started, rotation; char location[64]; DtsGen dts[16]; } Muxer;
static int64_t next_dts(DtsGen *g, int64_t pts) {
    if (g->n == 0) { for (int i = 0; i < REORDER; i++) g->buf[i] = pts - (REORDER - i) * g->dur; g->n = REORDER; }
    int i = g->n++;
    while (i > 0 && g->buf[i - 1] > pts) { g->buf[i] = g->buf[i - 1]; i--; }
    g->buf[i] = pts;
    int64_t d = g->buf[0];
    memmove(g->buf, g->buf + 1, --g->n * sizeof *g->buf);
    return d;
}
static jlong mx_setup(JNIEnv *e, jclass c, jobject fdo, jint format) {
    (void)c;
    static const char *names[] = {"mp4", "webm", "3gp", NULL /* HEIF */, "ogg"};
    if (format < 0 || format > 4 || !names[format]) { throw(e, "java/lang/IllegalArgumentException", "format not supported"); return 0; }
    int fd = (*e)->GetIntField(e, fdo, (*e)->GetFieldID(e, (*e)->GetObjectClass(e, fdo), "descriptor", "I"));
    Muxer *m = calloc(1, sizeof *m);
    m->out.fd = dup(fd); m->out.size = lseek(m->out.fd, 0, SEEK_END);
    if (avformat_alloc_output_context2(&m->fmt, NULL, names[format], NULL) < 0) {
        close(m->out.fd); free(m); throw(e, "java/io/IOException", "muxer init failed"); return 0;
    }
    m->io = avio_alloc_context(av_malloc(65536), 65536, 1, &m->out, NULL, fdout_write, fdout_seek);
    m->fmt->pb = m->io;
    return (jlong)(intptr_t)m;
}
static jint mx_add_track(JNIEnv *e, jclass c, jlong h, jobjectArray keys, jobjectArray vals) {
    (void)c; Muxer *m = (Muxer *)(intptr_t)h;
    Fmt f = {0}; fmt_from_java(e, keys, vals, &f);
    const char *mime = fmt_str(&f, "mime");
    enum AVCodecID id = codec_of_mime(mime);
    if (id == AV_CODEC_ID_NONE || m->started) { fmt_free(&f); throw(e, "java/lang/IllegalArgumentException", "Unsupported mime type or muxer started"); return -1; }
    AVStream *s = avformat_new_stream(m->fmt, NULL);
    AVCodecParameters *p = s->codecpar;
    p->codec_id = id;
    p->codec_type = !strncmp(mime, "video/", 6) ? AVMEDIA_TYPE_VIDEO : AVMEDIA_TYPE_AUDIO;
    s->time_base = (AVRational){1, 1000000};
    if (p->codec_type == AVMEDIA_TYPE_VIDEO) {
        p->width = fmt_int(&f, "width", 0); p->height = fmt_int(&f, "height", 0);
        double fps = fmt_float(&f, "frame-rate", 30);
        if (s->index < 16) m->dts[s->index].dur = (int64_t)(1000000 / (fps > 0 ? fps : 30));
    } else {
        p->sample_rate = fmt_int(&f, "sample-rate", 44100);
        av_channel_layout_default(&p->ch_layout, fmt_int(&f, "channel-count", 1));
        if (id == AV_CODEC_ID_AAC) p->frame_size = 1024;
    }
    if (id == AV_CODEC_ID_HEVC && av_codec_get_id(m->fmt->oformat->codec_tag, MKTAG('h', 'v', 'c', '1'))) p->codec_tag = MKTAG('h', 'v', 'c', '1');   /* as MPEG4Writer */
    p->bit_rate = fmt_int(&f, "bitrate", 0);
    int ex = 0;
    for (int i = 0; i < 3; i++) { char k[8]; snprintf(k, sizeof k, "csd-%d", i); const Kv *v = fmt_get(&f, k); if (v && v->type == KV_BUF) ex += v->blen; }
    if (ex) {   /* H.264: SPS + PPS Annex B (movenc writes avcC from it), AAC: AudioSpecificConfig */
        p->extradata = av_mallocz(ex + AV_INPUT_BUFFER_PADDING_SIZE); p->extradata_size = 0;
        int last = id == AV_CODEC_ID_OPUS ? 1 : 3;   /* Opus: OpusHead only */
        for (int i = 0; i < last; i++) {
            char k[8]; snprintf(k, sizeof k, "csd-%d", i); const Kv *v = fmt_get(&f, k);
            if (v && v->type == KV_BUF) { memcpy(p->extradata + p->extradata_size, v->b, v->blen); p->extradata_size += v->blen; }
        }
    }
    MLOG("muxer: track %d %s", s->index, mime);
    fmt_free(&f);
    return s->index;
}
static void mx_start(JNIEnv *e, jclass c, jlong h) {
    (void)c; Muxer *m = (Muxer *)(intptr_t)h;
    if (m->rotation)
        for (unsigned i = 0; i < m->fmt->nb_streams; i++) if (m->fmt->streams[i]->codecpar->codec_type == AVMEDIA_TYPE_VIDEO) {
            AVPacketSideData *sd = av_packet_side_data_new(&m->fmt->streams[i]->codecpar->coded_side_data,
                &m->fmt->streams[i]->codecpar->nb_coded_side_data, AV_PKT_DATA_DISPLAYMATRIX, 9 * sizeof(int32_t), 0);
            if (sd) av_display_rotation_set((int32_t *)sd->data, m->rotation);   /* tkhd 0,1,-1,0 for 90 as MPEG4Writer */
        }
    if (m->location[0]) av_dict_set(&m->fmt->metadata, "location", m->location, 0);
    AVDictionary *o = NULL;
    if (avformat_write_header(m->fmt, &o) < 0) { throw(e, "java/lang/IllegalStateException", "Failed to start the muxer"); return; }
    m->started = 1;
}
static void mx_write(JNIEnv *e, jclass c, jlong h, jint track, jobject bb, jint off, jint size, jlong pts, jint flags) {
    (void)c; Muxer *m = (Muxer *)(intptr_t)h;
    if (!m->started || track < 0 || track >= (int)m->fmt->nb_streams) { throw(e, "java/lang/IllegalStateException", "writeSampleData"); return; }
    if (flags & 2) return;   /* BUFFER_FLAG_CODEC_CONFIG: the csd of addTrack already carries it */
    uint8_t *b; int n = bb_bytes(e, bb, off, off + size, &b);
    AVPacket *pkt = av_packet_alloc();
    av_new_packet(pkt, n); memcpy(pkt->data, b, n); free(b);
    AVStream *st = m->fmt->streams[track];
    int64_t dts = st->codecpar->codec_type == AVMEDIA_TYPE_VIDEO && track < 16 ? next_dts(&m->dts[track], pts) : pts;
    pkt->stream_index = track;
    pkt->pts = av_rescale_q(pts, (AVRational){1, 1000000}, st->time_base);
    pkt->dts = av_rescale_q(dts, (AVRational){1, 1000000}, st->time_base);
    /* durations (the API has none): video from the frame rate, AAC 1024 samples; else the muxer keeps the last
     * sample at duration 0 and the edit list hides it */
    int64_t dur = st->codecpar->codec_type == AVMEDIA_TYPE_VIDEO && track < 16 ? m->dts[track].dur
                  : st->codecpar->codec_id == AV_CODEC_ID_AAC && st->codecpar->sample_rate ? 1024 * 1000000LL / st->codecpar->sample_rate : 0;
    pkt->duration = av_rescale_q(dur, (AVRational){1, 1000000}, st->time_base);
    if (flags & 1) pkt->flags |= AV_PKT_FLAG_KEY;
    int r = av_interleaved_write_frame(m->fmt, pkt);
    av_packet_free(&pkt);
    if (r < 0) { char s[64]; av_strerror(r, s, sizeof s); MLOG("muxer: write track %d: %s", track, s); throw(e, "java/lang/IllegalStateException", "writeSampleData returned an error"); }
}
static void mx_stop(JNIEnv *e, jclass c, jlong h) {
    (void)c; Muxer *m = (Muxer *)(intptr_t)h;
    if (!m->started) { throw(e, "java/lang/IllegalStateException", "Failed to stop the muxer"); return; }
    int r = av_write_trailer(m->fmt); avio_flush(m->io);
    m->started = 2;
    MLOG("muxer: stopped, %lld bytes", (long long)m->out.size);
    if (r < 0) throw(e, "java/lang/IllegalStateException", "Failed to stop the muxer");
}
static void mx_release(JNIEnv *e, jclass c, jlong h) {
    (void)e; (void)c; Muxer *m = (Muxer *)(intptr_t)h; if (!m) return;
    if (m->io) { avio_flush(m->io); av_freep(&m->io->buffer); avio_context_free(&m->io); }
    if (m->fmt) avformat_free_context(m->fmt);
    close(m->out.fd); free(m);
}
static void mx_orientation(JNIEnv *e, jclass c, jlong h, jint deg) { (void)e; (void)c; ((Muxer *)(intptr_t)h)->rotation = deg; }
static void mx_location(JNIEnv *e, jclass c, jlong h, jint lat, jint lon) {   /* degrees * 10000 -> ISO 6709 */
    (void)e; (void)c; Muxer *m = (Muxer *)(intptr_t)h;
    snprintf(m->location, sizeof m->location, "%+08.4f%+09.4f/", lat / 10000.0, lon / 10000.0);
}
static const JNINativeMethod muxer_methods[] = {
    {"nativeSetup", "(Ljava/io/FileDescriptor;I)J", mx_setup}, {"nativeRelease", "(J)V", mx_release},
    {"nativeStart", "(J)V", mx_start}, {"nativeStop", "(J)V", mx_stop},
    {"nativeAddTrack", "(J[Ljava/lang/String;[Ljava/lang/Object;)I", mx_add_track},
    {"nativeSetOrientationHint", "(JI)V", mx_orientation}, {"nativeSetLocation", "(JII)V", mx_location},
    {"nativeWriteSampleData", "(JILjava/nio/ByteBuffer;IIJI)V", mx_write},
};

static void reg(JNIEnv *e, const char *cls, const JNINativeMethod *m, int n) {
    jclass c = (*e)->FindClass(e, cls);
    if (!c) { (*e)->ExceptionClear(e); MLOG("no class %s", cls); return; }
    for (int i = 0; i < n; i++)   /* one by one: a method missing in this framework version does not stop the rest */
        if ((*e)->RegisterNatives(e, c, &m[i], 1) != 0) { (*e)->ExceptionClear(e); MLOG("%s.%s%s not registered", cls, m[i].name, m[i].signature); }
}
JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *r) {
    (void)r; media_jvm = vm; JNIEnv *e;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) return -1;
    java_init(e);
    reg(e, "android/media/MediaCodecList", list_methods, sizeof list_methods / sizeof *list_methods);
    reg(e, "android/media/MediaCodec", codec_methods, sizeof codec_methods / sizeof *codec_methods);
    reg(e, "android/media/MediaExtractor", extractor_methods, sizeof extractor_methods / sizeof *extractor_methods);
    reg(e, "android/media/MediaMuxer", muxer_methods, sizeof muxer_methods / sizeof *muxer_methods);
    jclass in = (*e)->FindClass(e, "probe/InputSurface");
    if (in) {
        static const JNINativeMethod im[] = {{"nFeed", "(JLjava/nio/ByteBuffer;IIIJ)Z", (void *)in_feed}, {"nEos", "(J)V", (void *)in_eos},
            {"nWait", "(Landroid/view/Surface;)V", (void *)in_wait}};
        c_input = (*e)->NewGlobalRef(e, in);
        (*e)->RegisterNatives(e, in, im, 3);
    } else (*e)->ExceptionClear(e);
    return JNI_VERSION_1_6;
}
