/*
 * Audio client side of an app process (where Android has libaudioclient talking to AudioFlinger): the natives of the
 * unchanged android.media.AudioTrack, AudioRecord and MediaPlayer, on the desktop's sound server through the
 * PulseAudio protocol (PipeWire: pipewire-pulse; Flatpak: --socket=pulseaudio). PipeWire takes AudioFlinger's place
 * (mixing, resampling, devices, per-stream volume); MediaPlayer decodes with FFmpeg (the codec layer of Weg C).
 * Registered by JNI_OnLoad (the classes are on the boot class path; the host libandroid_runtime has no media natives).
 * Not built: offload/direct/HW A/V sync, marker and periodic position callbacks, routing callbacks, effects, video in
 * MediaPlayer, MediaDataSource, volume shapers.
 */
#include <jni.h>
#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <pulse/pulseaudio.h>
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libswresample/swresample.h>
#include <libavutil/opt.h>

#define LOG(...) do { fprintf(stderr, "wegc-audio: " __VA_ARGS__); fputc('\n', stderr); } while (0)
static JavaVM *jvm;

/* ---- one PulseAudio context per process ---- */
static pa_threaded_mainloop *ml;
static pa_context *ctx;
static pthread_mutex_t ctx_lock = PTHREAD_MUTEX_INITIALIZER;

static void ctx_state(pa_context *c, void *u) { (void)c; (void)u; pa_threaded_mainloop_signal(ml, 0); }
static int pulse(void) {
    pthread_mutex_lock(&ctx_lock);
    if (!ctx) {
        ml = pa_threaded_mainloop_new();
        pa_proplist *p = pa_proplist_new();
        pa_proplist_sets(p, PA_PROP_APPLICATION_NAME, getenv("WEGC_APP_NAME") ? getenv("WEGC_APP_NAME") : "Android app");
        ctx = pa_context_new_with_proplist(pa_threaded_mainloop_get_api(ml), NULL, p);
        pa_proplist_free(p);
        pa_context_set_state_callback(ctx, ctx_state, NULL);
        pa_threaded_mainloop_lock(ml);
        pa_threaded_mainloop_start(ml);
        if (pa_context_connect(ctx, NULL, PA_CONTEXT_NOAUTOSPAWN, NULL) == 0)
            for (;;) {
                pa_context_state_t s = pa_context_get_state(ctx);
                if (s == PA_CONTEXT_READY || !PA_CONTEXT_IS_GOOD(s)) break;
                pa_threaded_mainloop_wait(ml);
            }
        int ok = pa_context_get_state(ctx) == PA_CONTEXT_READY;
        pa_threaded_mainloop_unlock(ml);
        if (!ok) LOG("no sound server (%s)", pa_strerror(pa_context_errno(ctx)));
    }
    int ok = pa_context_get_state(ctx) == PA_CONTEXT_READY;
    pthread_mutex_unlock(&ctx_lock);
    return ok;
}

/* ---- a playback or record stream ---- */
typedef struct {
    pa_stream *s; int record, rate, channels, frame; pa_sample_format_t fmt;
    uint32_t buffer_frames; int64_t written, base;   /* frames written since start/flush; position base */
    const uint8_t *peek; size_t peek_len, peek_off;  /* record: current fragment */
    float vol_l, vol_r;
} Stream;

static void st_notify(pa_stream *s, void *u) { (void)s; (void)u; pa_threaded_mainloop_signal(ml, 0); }
static void st_req(pa_stream *s, size_t n, void *u) { (void)s; (void)n; (void)u; pa_threaded_mainloop_signal(ml, 0); }
static void op_done(pa_stream *s, int ok, void *u) { (void)s; (void)ok; *(int *)u = 1; pa_threaded_mainloop_signal(ml, 0); }
static void wait_op(pa_operation *o, int *done) {
    if (!o) return;
    while (!*done && pa_operation_get_state(o) == PA_OPERATION_RUNNING) pa_threaded_mainloop_wait(ml);
    pa_operation_unref(o);
}

/* Android encodings (AudioFormat.ENCODING_*) to PulseAudio sample formats; frame size per channel */
static int pa_fmt(int enc, pa_sample_format_t *f) {
    switch (enc) {
    case 1: case 2: *f = PA_SAMPLE_S16LE; return 2;   /* DEFAULT, PCM_16BIT */
    case 3: *f = PA_SAMPLE_U8; return 1;
    case 4: *f = PA_SAMPLE_FLOAT32LE; return 4;
    case 21: *f = PA_SAMPLE_S24LE; return 3;
    case 22: *f = PA_SAMPLE_S32LE; return 4;
    }
    return 0;
}

static Stream *st_open(int record, int rate, int channels, int enc, uint32_t buffer_bytes, const char *name) {
    pa_sample_format_t f; int bps = pa_fmt(enc, &f);
    if (!bps || channels < 1 || channels > 8 || rate < 4000 || rate > 192000 || !pulse()) return NULL;
    Stream *st = calloc(1, sizeof *st);
    st->record = record; st->rate = rate; st->channels = channels; st->fmt = f; st->frame = bps * channels;
    st->buffer_frames = buffer_bytes / st->frame; if (st->buffer_frames < (uint32_t)rate / 50) st->buffer_frames = rate / 50;
    st->vol_l = st->vol_r = 1;
    pa_sample_spec ss = { f, rate, channels };
    pa_channel_map map; pa_channel_map_init_auto(&map, channels, PA_CHANNEL_MAP_DEFAULT);
    pa_buffer_attr ba = { (uint32_t)-1, (uint32_t)-1, (uint32_t)-1, (uint32_t)-1, (uint32_t)-1 };
    if (record) ba.fragsize = st->buffer_frames * st->frame / 2;
    else { ba.tlength = st->buffer_frames * st->frame; ba.prebuf = 0; ba.minreq = ba.tlength / 4; }
    pa_threaded_mainloop_lock(ml);
    st->s = pa_stream_new(ctx, name, &ss, &map);
    pa_stream_set_state_callback(st->s, st_notify, NULL);
    if (record) pa_stream_set_read_callback(st->s, st_req, NULL); else pa_stream_set_write_callback(st->s, st_req, NULL);
    pa_stream_flags_t fl = PA_STREAM_START_CORKED | PA_STREAM_INTERPOLATE_TIMING | PA_STREAM_AUTO_TIMING_UPDATE | PA_STREAM_ADJUST_LATENCY
                           | PA_STREAM_VARIABLE_RATE;
    int r = record ? pa_stream_connect_record(st->s, NULL, &ba, fl) : pa_stream_connect_playback(st->s, NULL, &ba, fl, NULL, NULL);
    if (r == 0)
        for (;;) {
            pa_stream_state_t s = pa_stream_get_state(st->s);
            if (s == PA_STREAM_READY || !PA_STREAM_IS_GOOD(s)) break;
            pa_threaded_mainloop_wait(ml);
        }
    int ok = pa_stream_get_state(st->s) == PA_STREAM_READY;
    if (ok) { const pa_buffer_attr *a = pa_stream_get_buffer_attr(st->s); if (a && !record) st->buffer_frames = a->tlength / st->frame; }
    else { LOG("stream %s: %s", name, pa_strerror(pa_context_errno(ctx))); pa_stream_unref(st->s); }
    pa_threaded_mainloop_unlock(ml);
    if (!ok) { free(st); return NULL; }
    return st;
}
static void st_cork(Stream *st, int cork) {
    int done = 0;
    pa_threaded_mainloop_lock(ml);
    wait_op(pa_stream_cork(st->s, cork, op_done, &done), &done);
    pa_threaded_mainloop_unlock(ml);
}
static void st_flush(Stream *st) {
    int done = 0;
    pa_threaded_mainloop_lock(ml);
    if (st->record) { if (st->peek) pa_stream_drop(st->s); st->peek = NULL; }
    else wait_op(pa_stream_flush(st->s, op_done, &done), &done);
    st->base += st->written; st->written = 0;
    pa_threaded_mainloop_unlock(ml);
}
static void st_drain(Stream *st) {
    int done = 0;
    pa_threaded_mainloop_lock(ml);
    wait_op(pa_stream_drain(st->s, op_done, &done), &done);
    pa_threaded_mainloop_unlock(ml);
}
static void st_close(Stream *st) {
    if (!st) return;
    pa_threaded_mainloop_lock(ml);
    if (st->record && st->peek) pa_stream_drop(st->s);
    pa_stream_disconnect(st->s); pa_stream_unref(st->s);
    pa_threaded_mainloop_unlock(ml);
    free(st);
}
/* bytes written (whole frames); blocking waits for room */
static long st_write(Stream *st, const uint8_t *p, size_t len, int blocking) {
    size_t done = 0; len -= len % st->frame;
    pa_threaded_mainloop_lock(ml);
    while (done < len) {
        if (!PA_STREAM_IS_GOOD(pa_stream_get_state(st->s))) break;
        size_t w = pa_stream_writable_size(st->s);
        if (w == (size_t)-1) break;
        if (w < (size_t)st->frame) { if (!blocking) break; pa_threaded_mainloop_wait(ml); continue; }
        if (w > len - done) w = len - done;
        w -= w % st->frame;
        if (pa_stream_write(st->s, p + done, w, NULL, 0, PA_SEEK_RELATIVE) < 0) break;
        done += w; st->written += w / st->frame;
    }
    pa_threaded_mainloop_unlock(ml);
    return done;
}
/* record: bytes read; blocking waits for data */
static long st_read(Stream *st, uint8_t *p, size_t len, int blocking) {
    size_t done = 0; len -= len % st->frame;
    pa_threaded_mainloop_lock(ml);
    while (done < len) {
        if (!st->peek) {
            const void *d; size_t n;
            if (pa_stream_peek(st->s, &d, &n) < 0) break;
            if (n == 0) { if (!blocking) break; pa_threaded_mainloop_wait(ml); continue; }
            if (!d) { pa_stream_drop(st->s); continue; }   /* hole */
            st->peek = d; st->peek_len = n; st->peek_off = 0;
        }
        size_t c = st->peek_len - st->peek_off; if (c > len - done) c = len - done;
        memcpy(p + done, st->peek + st->peek_off, c);
        done += c; st->peek_off += c;
        if (st->peek_off == st->peek_len) { pa_stream_drop(st->s); st->peek = NULL; }
    }
    st->written += done / st->frame;
    pa_threaded_mainloop_unlock(ml);
    return done;
}
/* frames played (playback) since start/flush: written minus what is still queued */
static int64_t st_position(Stream *st) {
    pa_usec_t lat = 0; int neg = 0;
    pa_threaded_mainloop_lock(ml);
    int64_t w = st->written;
    if (!st->record && pa_stream_get_latency(st->s, &lat, &neg) == 0 && !neg) w -= (int64_t)(lat * st->rate / 1000000);
    pa_threaded_mainloop_unlock(ml);
    return w < 0 ? 0 : w;
}
static void st_volume(Stream *st, float l, float r) {
    st->vol_l = l; st->vol_r = r;
    pa_cvolume v; pa_cvolume_init(&v); v.channels = st->channels;
    for (int i = 0; i < st->channels; i++) v.values[i] = pa_sw_volume_from_linear(st->channels == 1 ? (l > r ? l : r) : (i & 1 ? r : l));
    pa_threaded_mainloop_lock(ml);
    pa_operation *o = pa_context_set_sink_input_volume(ctx, pa_stream_get_index(st->s), &v, NULL, NULL);
    if (o) pa_operation_unref(o);
    pa_threaded_mainloop_unlock(ml);
}
static int st_latency_ms(Stream *st) {
    pa_usec_t lat = 0; int neg = 0;
    pa_threaded_mainloop_lock(ml);
    int r = pa_stream_get_latency(st->s, &lat, &neg) == 0 && !neg ? (int)(lat / 1000) : 0;
    pa_threaded_mainloop_unlock(ml);
    return r;
}

static int channels_of(int mask, int index_mask) {
    return __builtin_popcount(index_mask ? index_mask : mask);
}
static int session_id(void) { static int next = 1; return __atomic_fetch_add(&next, 8, __ATOMIC_RELAXED) + 8; }
static void set_long(JNIEnv *e, jobject o, const char *f, jlong v) {
    jclass c = (*e)->GetObjectClass(e, o);
    (*e)->SetLongField(e, o, (*e)->GetFieldID(e, c, f, "J"), v);
}
static jlong get_long(JNIEnv *e, jobject o, const char *f) {
    jclass c = (*e)->GetObjectClass(e, o);
    return (*e)->GetLongField(e, o, (*e)->GetFieldID(e, c, f, "J"));
}

/* ================= AudioTrack ================= */
typedef struct {
    Stream *st; int mode, playing, enc; uint8_t *data; size_t data_len;   /* MODE_STATIC: the shared buffer */
    int loop_start, loop_end, loop_count, marker, period, start_threshold; int64_t static_pos;
    pthread_t feeder; int feeding, stop_feed;
} Track;
#define TRACK(e, t) ((Track *)(intptr_t)get_long(e, t, "mNativeTrackInJavaObj"))

static jint at_setup(JNIEnv *e, jobject t, jobject weak, jobject attrs, jintArray rate, jint chmask, jint chidx, jint fmt,
                     jint bufbytes, jint mode, jintArray session, jobject parcel, jlong native, jboolean offload, jint encap,
                     jobject tuner, jstring pkg) {
    (void)weak; (void)attrs; (void)parcel; (void)encap; (void)tuner; (void)pkg;
    if (native != 0 || offload) return -1;                              /* AAudio/OpenSL wrapper, offload: not built */
    jint r; (*e)->GetIntArrayRegion(e, rate, 0, 1, &r); if (r == 0) r = 48000;
    int ch = channels_of(chmask, chidx);
    char name[64]; snprintf(name, sizeof name, "AudioTrack");
    Stream *st = st_open(0, r, ch, fmt, bufbytes > 0 ? bufbytes : 4096, name);
    if (!st) return -20;                                                 /* AUDIOTRACK_ERROR_SETUP_NATIVEINITFAILED */
    Track *k = calloc(1, sizeof *k); k->st = st; k->mode = mode; k->enc = fmt; k->loop_end = -1;
    (*e)->SetIntArrayRegion(e, rate, 0, 1, &r);
    jint s; (*e)->GetIntArrayRegion(e, session, 0, 1, &s); if (s == 0) { s = session_id(); (*e)->SetIntArrayRegion(e, session, 0, 1, &s); }
    set_long(e, t, "mNativeTrackInJavaObj", (jlong)(intptr_t)k);
    return 0;
}
static void *at_feed(void *u) {   /* MODE_STATIC: play the buffer (with loops), then drain */
    Track *k = u; int loops = k->loop_count;
    size_t pos = k->static_pos * k->st->frame;
    while (!k->stop_feed && k->data) {
        size_t end = k->loop_end > 0 && loops != 0 ? (size_t)k->loop_end * k->st->frame : k->data_len;
        if (pos >= end) {
            if (loops != 0 && k->loop_end > 0) { if (loops > 0) loops--; pos = (size_t)k->loop_start * k->st->frame; continue; }
            break;
        }
        size_t n = end - pos; if (n > 4096) n = 4096;
        long w = st_write(k->st, k->data + pos, n, 1);
        if (w <= 0) break;
        pos += w;
    }
    if (!k->stop_feed) st_drain(k->st);
    k->feeding = 0;
    return NULL;
}
static void at_stop_feed(Track *k) { if (k->feeder) { k->stop_feed = 1; pthread_join(k->feeder, NULL); k->feeder = 0; k->stop_feed = 0; } }
static void at_start(JNIEnv *e, jobject t) {
    Track *k = TRACK(e, t); if (!k) return;
    k->playing = 1; st_cork(k->st, 0);
    if (k->mode == 0 && !k->feeding) { at_stop_feed(k); k->feeding = 1; pthread_create(&k->feeder, NULL, at_feed, k); }
}
static void at_stop(JNIEnv *e, jobject t) {   /* streaming: what was written still plays (AudioTrack.stop) */
    Track *k = TRACK(e, t); if (!k) return;
    at_stop_feed(k);
    if (k->mode == 1 && k->playing) st_drain(k->st);
    k->playing = 0; st_cork(k->st, 1); st_flush(k->st); k->static_pos = 0;
}
static void at_pause(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); if (k) { k->playing = 0; st_cork(k->st, 1); } }
static void at_flush(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); if (k && !k->playing) st_flush(k->st); }
static void at_release(JNIEnv *e, jobject t) {
    Track *k = TRACK(e, t); if (!k) return;
    set_long(e, t, "mNativeTrackInJavaObj", 0);
    at_stop_feed(k); st_close(k->st); free(k->data); free(k);
}
static jint at_write_bytes(JNIEnv *e, Track *k, const uint8_t *p, jint n, jboolean blocking) {
    if (k->mode == 0) {   /* static: the data replaces the buffer (written at its start, as AudioTrack JNI does) */
        uint8_t *d = malloc(n); memcpy(d, p, n);
        free(k->data); k->data = d; k->data_len = n; return n;
    }
    return (jint)st_write(k->st, p, n, blocking);
}
#define AT_WRITE(name, jt, getter, release, unit) \
static jint name(JNIEnv *e, jobject t, jt a, jint off, jint n, jint fmt, jboolean blocking) { \
    (void)fmt; Track *k = TRACK(e, t); if (!k) return -3; \
    void *p = (*e)->getter(e, a, NULL); \
    jint w = at_write_bytes(e, k, (uint8_t *)p + (size_t)off * unit, n * unit, blocking); \
    (*e)->release(e, a, p, JNI_ABORT); return w / unit; }
AT_WRITE(at_write_byte, jbyteArray, GetByteArrayElements, ReleaseByteArrayElements, 1)
AT_WRITE(at_write_short, jshortArray, GetShortArrayElements, ReleaseShortArrayElements, 2)
AT_WRITE(at_write_float, jfloatArray, GetFloatArrayElements, ReleaseFloatArrayElements, 4)
static jint at_write_native(JNIEnv *e, jobject t, jobject buf, jint pos, jint n, jint fmt, jboolean blocking) {
    (void)fmt; Track *k = TRACK(e, t); if (!k) return -3;
    uint8_t *p = (*e)->GetDirectBufferAddress(e, buf); if (!p) return -2;
    return at_write_bytes(e, k, p + pos, n, blocking);
}
static void at_set_volume(JNIEnv *e, jobject t, jfloat l, jfloat r) { Track *k = TRACK(e, t); if (k) st_volume(k->st, l, r); }
static jint at_buffer_frames(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); return k ? (jint)k->st->buffer_frames : 0; }
static jint at_set_buffer_frames(JNIEnv *e, jobject t, jint n) { Track *k = TRACK(e, t); return k ? (n < (jint)k->st->buffer_frames ? n : (jint)k->st->buffer_frames) : -3; }
static jint at_capacity(JNIEnv *e, jobject t) {
    Track *k = TRACK(e, t); if (!k) return 0;
    return k->mode == 0 ? (jint)(k->data_len / k->st->frame) : (jint)k->st->buffer_frames;
}
static jint at_set_rate(JNIEnv *e, jobject t, jint hz) {
    Track *k = TRACK(e, t); if (!k || hz <= 0) return -2;
    pa_threaded_mainloop_lock(ml);
    pa_operation *o = pa_stream_update_sample_rate(k->st->s, hz, NULL, NULL); if (o) pa_operation_unref(o);
    pa_threaded_mainloop_unlock(ml);
    k->st->rate = hz; return 0;
}
static jint at_get_rate(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); return k ? k->st->rate : 0; }
static jint at_set_marker(JNIEnv *e, jobject t, jint m) { Track *k = TRACK(e, t); if (k) k->marker = m; return 0; }
static jint at_get_marker(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); return k ? k->marker : 0; }
static jint at_set_period(JNIEnv *e, jobject t, jint p) { Track *k = TRACK(e, t); if (k) k->period = p; return 0; }
static jint at_get_period(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); return k ? k->period : 0; }
static jint at_set_position(JNIEnv *e, jobject t, jint p) {
    Track *k = TRACK(e, t); if (!k || k->mode != 0 || k->playing) return -3; k->static_pos = p; return 0;
}
static jint at_get_position(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); return k ? (jint)(st_position(k->st) + (k->mode == 0 ? k->static_pos : 0)) : 0; }
static jint at_latency(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); return k ? st_latency_ms(k->st) : 0; }
static jint at_zero(JNIEnv *e, jobject t) { (void)e; (void)t; return 0; }
static jint at_get_timestamp(JNIEnv *e, jobject t, jlongArray a) {
    Track *k = TRACK(e, t); if (!k || !k->playing) return -2;   /* ERROR: no timestamp before playback */
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    jlong v[2] = { st_position(k->st), (jlong)ts.tv_sec * 1000000000 + ts.tv_nsec };
    (*e)->SetLongArrayRegion(e, a, 0, 2, v); return 0;
}
static jint at_set_loop(JNIEnv *e, jobject t, jint s, jint end, jint n) {
    Track *k = TRACK(e, t); if (!k || k->mode != 0) return -3;
    k->loop_start = s; k->loop_end = end; k->loop_count = n; return 0;
}
static jint at_reload(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); if (!k || k->mode != 0) return -3; at_stop_feed(k); k->static_pos = 0; return 0; }
static jint at_output_rate(JNIEnv *e, jclass c, jint stream) { (void)e; (void)c; (void)stream; return 48000; }
static jint min_buff(jint rate, jint ch, jint fmt) {   /* 40 ms, as a typical AudioFlinger minimum */
    pa_sample_format_t f; int bps = pa_fmt(fmt, &f);
    if (!bps || rate < 4000 || ch < 1) return -2;                    /* ERROR_BAD_VALUE */
    return (rate * 40 / 1000) * bps * ch;
}
static jint at_min_buff(JNIEnv *e, jclass c, jint rate, jint ch, jint fmt) { (void)e; (void)c; return min_buff(rate, ch, fmt); }
static jboolean at_direct(JNIEnv *e, jobject t, jint a, jint b, jint c, jint d, jint f, jint g, jint h) { return JNI_FALSE; }
static jboolean at_set_device(JNIEnv *e, jobject t, jint id) { (void)e; (void)t; (void)id; return JNI_FALSE; }
static jintArray routed(JNIEnv *e, jobject t) { (void)t; return (*e)->NewIntArray(e, 0); }
static void nop(JNIEnv *e, jobject t) { (void)e; (void)t; }
static void nop_i(JNIEnv *e, jobject t, jint i) { (void)e; (void)t; (void)i; }
static void nop_s(JNIEnv *e, jobject t, jstring s) { (void)e; (void)t; (void)s; }
static void nop_ii(JNIEnv *e, jobject t, jint a, jint b) { (void)e; (void)t; (void)a; (void)b; }
static jint at_threshold_set(JNIEnv *e, jobject t, jint n) { Track *k = TRACK(e, t); if (k) k->start_threshold = n; return n; }
static jint at_threshold_get(JNIEnv *e, jobject t) { Track *k = TRACK(e, t); return k ? (k->start_threshold ? k->start_threshold : (jint)k->st->buffer_frames) : 0; }
static jint at_aux_level(JNIEnv *e, jobject t, jfloat l) { (void)e; (void)t; (void)l; return 0; }
static jobject null_obj(JNIEnv *e, jobject t) { (void)e; (void)t; return NULL; }

static const JNINativeMethod track_methods[] = {
    {"native_setup", "(Ljava/lang/Object;Ljava/lang/Object;[IIIIII[ILandroid/os/Parcel;JZILjava/lang/Object;Ljava/lang/String;)I", at_setup},
    {"native_is_direct_output_supported", "(IIIIIII)Z", at_direct},
    {"native_start", "()V", at_start}, {"native_stop", "()V", at_stop}, {"native_pause", "()V", at_pause},
    {"native_flush", "()V", at_flush}, {"native_finalize", "()V", at_release}, {"native_release", "()V", at_release},
    {"native_write_byte", "([BIIIZ)I", at_write_byte}, {"native_write_native_bytes", "(Ljava/nio/ByteBuffer;IIIZ)I", at_write_native},
    {"native_write_short", "([SIIIZ)I", at_write_short}, {"native_write_float", "([FIIIZ)I", at_write_float},
    {"native_setVolume", "(FF)V", at_set_volume},
    {"native_get_buffer_size_frames", "()I", at_buffer_frames}, {"native_set_buffer_size_frames", "(I)I", at_set_buffer_frames},
    {"native_get_buffer_capacity_frames", "()I", at_capacity},
    {"native_set_playback_rate", "(I)I", at_set_rate}, {"native_get_playback_rate", "()I", at_get_rate},
    {"native_set_marker_pos", "(I)I", at_set_marker}, {"native_get_marker_pos", "()I", at_get_marker},
    {"native_set_pos_update_period", "(I)I", at_set_period}, {"native_get_pos_update_period", "()I", at_get_period},
    {"native_set_position", "(I)I", at_set_position}, {"native_get_position", "()I", at_get_position},
    {"native_get_latency", "()I", at_latency}, {"native_get_underrun_count", "()I", at_zero}, {"native_get_flags", "()I", at_zero},
    {"native_get_timestamp", "([J)I", at_get_timestamp}, {"native_getMetrics", "()Landroid/os/PersistableBundle;", null_obj},
    {"native_set_loop", "(III)I", at_set_loop}, {"native_reload_static", "()I", at_reload},
    {"native_get_output_sample_rate", "(I)I", at_output_rate}, {"native_get_min_buff_size", "(III)I", at_min_buff},
    {"native_setAuxEffectSendLevel", "(F)I", at_aux_level}, {"native_attachAuxEffect", "(I)I", at_set_marker /* 0 */},
    {"native_setOutputDevice", "(I)Z", at_set_device}, {"native_getRoutedDeviceIds", "()[I", routed},
    {"native_enableDeviceCallback", "()V", nop}, {"native_disableDeviceCallback", "()V", nop},
    {"native_getPortId", "()I", at_zero}, {"native_set_delay_padding", "(II)V", nop_ii},
    {"native_setLogSessionId", "(Ljava/lang/String;)V", nop_s}, {"native_setPlayerIId", "(I)V", nop_i},
    {"native_setStartThresholdInFrames", "(I)I", at_threshold_set}, {"native_getStartThresholdInFrames", "()I", at_threshold_get},
};

/* ================= AudioRecord ================= */
#define RECORD(e, t) ((Stream *)(intptr_t)get_long(e, t, "mNativeAudioRecordHandle"))
static int may_record(JNIEnv *e) {   /* the app's RECORD_AUDIO, decided by the broker (as AudioFlinger's recordingAllowed) */
    jclass at = (*e)->FindClass(e, "android/app/ActivityThread");
    jobject app = (*e)->CallStaticObjectMethod(e, at, (*e)->GetStaticMethodID(e, at, "currentApplication", "()Landroid/app/Application;"));
    if ((*e)->ExceptionCheck(e) || !app) { (*e)->ExceptionClear(e); return 0; }
    jclass cc = (*e)->FindClass(e, "android/content/Context");
    jstring p = (*e)->NewStringUTF(e, "android.permission.RECORD_AUDIO");
    jint r = (*e)->CallIntMethod(e, app, (*e)->GetMethodID(e, cc, "checkSelfPermission", "(Ljava/lang/String;)I"), p);
    if ((*e)->ExceptionCheck(e)) { (*e)->ExceptionClear(e); return 0; }
    return r == 0;
}
static jint ar_setup(JNIEnv *e, jobject t, jobject weak, jobject attrs, jintArray rate, jint chmask, jint chidx, jint fmt,
                     jint bufbytes, jintArray session, jobject parcel, jlong native, jint hist, jint halflags) {
    (void)weak; (void)attrs; (void)parcel; (void)hist; (void)halflags;
    if (native != 0) return -20;
    if (!may_record(e)) { LOG("AudioRecord: RECORD_AUDIO not granted"); return -20; }   /* AUDIORECORD_ERROR_SETUP_NATIVEINITFAILED */
    jint r; (*e)->GetIntArrayRegion(e, rate, 0, 1, &r); if (r == 0) r = 48000;
    Stream *st = st_open(1, r, channels_of(chmask, chidx), fmt, bufbytes > 0 ? bufbytes : 4096, "AudioRecord");
    if (!st) return -20;
    (*e)->SetIntArrayRegion(e, rate, 0, 1, &r);
    jint s; (*e)->GetIntArrayRegion(e, session, 0, 1, &s); if (s == 0) { s = session_id(); (*e)->SetIntArrayRegion(e, session, 0, 1, &s); }
    set_long(e, t, "mNativeAudioRecordHandle", (jlong)(intptr_t)st);
    return 0;
}
static jint ar_start(JNIEnv *e, jobject t, jint ev, jint session) { (void)ev; (void)session; Stream *s = RECORD(e, t); if (!s) return -3; st_cork(s, 0); return 0; }
static void ar_stop(JNIEnv *e, jobject t) { Stream *s = RECORD(e, t); if (s) { st_cork(s, 1); st_flush(s); } }
static void ar_release(JNIEnv *e, jobject t) { Stream *s = RECORD(e, t); if (s) { set_long(e, t, "mNativeAudioRecordHandle", 0); st_close(s); } }
#define AR_READ(name, jt, getter, release, unit) \
static jint name(JNIEnv *e, jobject t, jt a, jint off, jint n, jboolean blocking) { \
    Stream *s = RECORD(e, t); if (!s) return -3; \
    void *p = (*e)->getter(e, a, NULL); \
    jint r = (jint)st_read(s, (uint8_t *)p + (size_t)off * unit, (size_t)n * unit, blocking); \
    (*e)->release(e, a, p, 0); return r / unit; }
AR_READ(ar_read_byte, jbyteArray, GetByteArrayElements, ReleaseByteArrayElements, 1)
AR_READ(ar_read_short, jshortArray, GetShortArrayElements, ReleaseShortArrayElements, 2)
AR_READ(ar_read_float, jfloatArray, GetFloatArrayElements, ReleaseFloatArrayElements, 4)
static jint ar_read_direct(JNIEnv *e, jobject t, jobject buf, jint n, jboolean blocking) {
    Stream *s = RECORD(e, t); if (!s) return -3;
    uint8_t *p = (*e)->GetDirectBufferAddress(e, buf); if (!p) return -2;
    return (jint)st_read(s, p, n, blocking);
}
static jint ar_buffer_frames(JNIEnv *e, jobject t) { Stream *s = RECORD(e, t); return s ? (jint)s->buffer_frames : 0; }
static jint ar_min_buff(JNIEnv *e, jclass c, jint rate, jint ch, jint fmt) { (void)e; (void)c; return min_buff(rate, ch, fmt); }
static jint ar_get_timestamp(JNIEnv *e, jobject t, jobject ts, jint base) {
    (void)base; Stream *s = RECORD(e, t); if (!s) return -3;
    struct timespec now; clock_gettime(CLOCK_MONOTONIC, &now);
    jclass c = (*e)->GetObjectClass(e, ts);
    (*e)->SetLongField(e, ts, (*e)->GetFieldID(e, c, "framePosition", "J"), s->written);
    (*e)->SetLongField(e, ts, (*e)->GetFieldID(e, c, "nanoTime", "J"), (jlong)now.tv_sec * 1000000000 + now.tv_nsec);
    return 0;
}
static jint ar_mics(JNIEnv *e, jobject t, jobject list) { (void)e; (void)t; (void)list; return 0; }
static jint ar_dir(JNIEnv *e, jobject t, jint d) { (void)e; (void)t; (void)d; return 0; }
static jint ar_field(JNIEnv *e, jobject t, jfloat f) { (void)e; (void)t; (void)f; return 0; }
static jint ar_share(JNIEnv *e, jobject t, jstring p, jlong ms) { (void)e; (void)t; (void)p; (void)ms; return -38; /* INVALID_OPERATION */ }

static const JNINativeMethod record_methods[] = {
    {"native_setup", "(Ljava/lang/Object;Ljava/lang/Object;[IIIII[ILandroid/os/Parcel;JII)I", ar_setup},
    {"native_start", "(II)I", ar_start}, {"native_stop", "()V", ar_stop},
    {"native_finalize", "()V", ar_release}, {"native_release", "()V", ar_release},
    {"native_read_in_byte_array", "([BIIZ)I", ar_read_byte}, {"native_read_in_short_array", "([SIIZ)I", ar_read_short},
    {"native_read_in_float_array", "([FIIZ)I", ar_read_float}, {"native_read_in_direct_buffer", "(Ljava/lang/Object;IZ)I", ar_read_direct},
    {"native_get_buffer_size_in_frames", "()I", ar_buffer_frames},
    {"native_set_marker_pos", "(I)I", at_set_marker /* 0, no callbacks */}, {"native_get_marker_pos", "()I", at_zero},
    {"native_set_pos_update_period", "(I)I", at_set_marker}, {"native_get_pos_update_period", "()I", at_zero},
    {"native_get_min_buff_size", "(III)I", ar_min_buff}, {"native_getMetrics", "()Landroid/os/PersistableBundle;", null_obj},
    {"native_setInputDevice", "(I)Z", at_set_device}, {"native_getRoutedDeviceIds", "()[I", routed},
    {"native_enableDeviceCallback", "()V", nop}, {"native_disableDeviceCallback", "()V", nop},
    {"native_get_timestamp", "(Landroid/media/AudioTimestamp;I)I", ar_get_timestamp},
    {"native_get_active_microphones", "(Ljava/util/ArrayList;)I", ar_mics}, {"native_getPortId", "()I", at_zero},
    {"native_set_preferred_microphone_direction", "(I)I", ar_dir}, {"native_set_preferred_microphone_field_dimension", "(F)I", ar_field},
    {"native_setLogSessionId", "(Ljava/lang/String;)V", nop_s}, {"native_shareAudioHistory", "(Ljava/lang/String;J)I", ar_share},
};

/* ================= MediaPlayer (FFmpeg decoder, audio only) ================= */
enum { MEDIA_PREPARED = 1, MEDIA_PLAYBACK_COMPLETE = 2, MEDIA_SEEK_COMPLETE = 4, MEDIA_ERROR = 100 };
typedef struct {
    jobject weak; pthread_mutex_t lock; pthread_cond_t cond;
    int fd; int64_t off, len; char *url;
    AVFormatContext *fmt; AVIOContext *io; AVCodecContext *dec; SwrContext *swr; int stream;
    Stream *st; int rate, channels; int64_t duration_ms, base_ms, seek_ms;
    int prepared, playing, looping, quit, completed, session; float vol_l, vol_r;
    pthread_t thread; int thread_on;
} Player;
static jclass mp_class; static jmethodID mp_post;
#define PLAYER(e, t) ((Player *)(intptr_t)get_long(e, t, "mNativeContext"))

static __thread int attached_here;   /* our own threads attach on their first event and detach before they end */
static void mp_event(Player *p, int what, int a1, int a2) {
    JNIEnv *e;
    if ((*jvm)->GetEnv(jvm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) {
        JavaVMAttachArgs a = { JNI_VERSION_1_6, "MediaPlayer", NULL };
        (*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&e, &a); attached_here = 1;
    }
    (*e)->CallStaticVoidMethod(e, mp_class, mp_post, p->weak, what, a1, a2, NULL);
    if ((*e)->ExceptionCheck(e)) { (*e)->ExceptionDescribe(e); (*e)->ExceptionClear(e); }
}
static void detach(void) { if (attached_here) { (*jvm)->DetachCurrentThread(jvm); attached_here = 0; } }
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
    if (n < 0 || n > f->len) return -1;
    f->pos = n; return n;
}
static void mp_close(Player *p) {
    if (p->st) { st_close(p->st); p->st = NULL; }
    if (p->swr) swr_free(&p->swr);
    if (p->dec) avcodec_free_context(&p->dec);
    if (p->fmt) avformat_close_input(&p->fmt);
    if (p->io) { av_free(p->io->opaque); av_freep(&p->io->buffer); avio_context_free(&p->io); }
    p->prepared = 0;
}
static int mp_open(Player *p) {
    p->fmt = avformat_alloc_context();
    if (p->fd >= 0) {
        FdIo *f = av_mallocz(sizeof *f); f->fd = p->fd; f->off = p->off; f->len = p->len;
        if (f->len <= 0) { off_t end = lseek(p->fd, 0, SEEK_END); f->len = end - p->off; }
        p->io = avio_alloc_context(av_malloc(65536), 65536, 0, f, fdio_read, NULL, fdio_seek);
        p->fmt->pb = p->io;
    }
    if (avformat_open_input(&p->fmt, p->fd >= 0 ? NULL : p->url, NULL, NULL) < 0) { p->fmt = NULL; return -1; }
    if (avformat_find_stream_info(p->fmt, NULL) < 0) return -1;
    const AVCodec *c = NULL;
    p->stream = av_find_best_stream(p->fmt, AVMEDIA_TYPE_AUDIO, -1, -1, &c, 0);
    if (p->stream < 0 || !c) return -1;
    p->dec = avcodec_alloc_context3(c);
    avcodec_parameters_to_context(p->dec, p->fmt->streams[p->stream]->codecpar);
    if (avcodec_open2(p->dec, c, NULL) < 0) return -1;
    p->rate = p->dec->sample_rate; p->channels = p->dec->ch_layout.nb_channels > 2 ? 2 : p->dec->ch_layout.nb_channels;
    AVChannelLayout out; av_channel_layout_default(&out, p->channels);
    if (swr_alloc_set_opts2(&p->swr, &out, AV_SAMPLE_FMT_S16, p->rate, &p->dec->ch_layout, p->dec->sample_fmt, p->rate, 0, NULL) < 0
        || swr_init(p->swr) < 0) return -1;
    p->duration_ms = p->fmt->duration > 0 ? p->fmt->duration / 1000 : 0;
    p->st = st_open(0, p->rate, p->channels, 2, p->rate / 5 * 2 * p->channels, "MediaPlayer");
    if (!p->st) return -1;
    if (p->vol_l != 1 || p->vol_r != 1) st_volume(p->st, p->vol_l, p->vol_r);
    p->prepared = 1; p->base_ms = 0;
    return 0;
}
/* decoder thread: decode, convert to s16, write to the stream (blocking); EOF: drain, loop or complete */
static void *mp_run(void *u) {
    Player *p = u;
    AVPacket *pkt = av_packet_alloc(); AVFrame *fr = av_frame_alloc();
    uint8_t *out = NULL; int out_cap = 0;
    for (;;) {
        pthread_mutex_lock(&p->lock);
        while (!p->quit && (!p->playing || p->completed) && p->seek_ms < 0) pthread_cond_wait(&p->cond, &p->lock);
        if (p->quit) { pthread_mutex_unlock(&p->lock); break; }
        int64_t seek = p->seek_ms; p->seek_ms = -1;
        pthread_mutex_unlock(&p->lock);
        if (seek >= 0) {
            av_seek_frame(p->fmt, -1, seek * 1000, AVSEEK_FLAG_BACKWARD);
            avcodec_flush_buffers(p->dec); st_flush(p->st); p->base_ms = seek; p->completed = 0;
            mp_event(p, MEDIA_SEEK_COMPLETE, 0, 0);
            continue;
        }
        int r = av_read_frame(p->fmt, pkt);
        if (r < 0) {   /* end of stream */
            avcodec_send_packet(p->dec, NULL);
            while (avcodec_receive_frame(p->dec, fr) == 0) av_frame_unref(fr);
            st_drain(p->st);
            if (p->looping) {
                av_seek_frame(p->fmt, -1, 0, AVSEEK_FLAG_BACKWARD); avcodec_flush_buffers(p->dec); st_flush(p->st); p->base_ms = 0; continue;
            }
            pthread_mutex_lock(&p->lock); p->completed = 1; p->playing = 0; pthread_mutex_unlock(&p->lock);
            st_cork(p->st, 1);
            mp_event(p, MEDIA_PLAYBACK_COMPLETE, 0, 0);
            continue;
        }
        if (pkt->stream_index == p->stream && avcodec_send_packet(p->dec, pkt) == 0)
            while (avcodec_receive_frame(p->dec, fr) == 0) {
                int n = swr_get_out_samples(p->swr, fr->nb_samples);
                int need = n * 2 * p->channels;
                if (need > out_cap) { out = realloc(out, need); out_cap = need; }
                uint8_t *o[1] = { out };
                int got = swr_convert(p->swr, o, n, (const uint8_t **)fr->extended_data, fr->nb_samples);
                if (got > 0) st_write(p->st, out, (size_t)got * 2 * p->channels, 1);
                av_frame_unref(fr);
                if (p->quit || p->seek_ms >= 0) break;
            }
        av_packet_unref(pkt);
    }
    free(out); av_frame_free(&fr); av_packet_free(&pkt);
    detach();
    return NULL;
}
static void mp_stop_thread(Player *p) {
    if (!p->thread_on) return;
    pthread_mutex_lock(&p->lock); p->quit = 1; pthread_cond_broadcast(&p->cond); pthread_mutex_unlock(&p->lock);
    if (p->st) st_cork(p->st, 0);   /* a blocked write returns once the stream runs */
    if (p->st) st_flush(p->st);
    pthread_join(p->thread, NULL); p->thread_on = 0; p->quit = 0;
}
static void throw(JNIEnv *e, const char *cls, const char *msg) { (*e)->ThrowNew(e, (*e)->FindClass(e, cls), msg); }

static void mp_init(JNIEnv *e, jclass c) {
    mp_class = (*e)->NewGlobalRef(e, c);
    mp_post = (*e)->GetStaticMethodID(e, c, "postEventFromNative", "(Ljava/lang/Object;IIILjava/lang/Object;)V");
}
static void mp_setup(JNIEnv *e, jobject t, jobject weak, jobject parcel, jint piid) {
    (void)parcel; (void)piid;
    Player *p = calloc(1, sizeof *p);
    p->weak = (*e)->NewGlobalRef(e, weak); p->fd = -1; p->seek_ms = -1; p->vol_l = p->vol_r = 1; p->session = session_id();
    pthread_mutex_init(&p->lock, NULL); pthread_cond_init(&p->cond, NULL);
    set_long(e, t, "mNativeContext", (jlong)(intptr_t)p);
}
static void mp_reset_source(Player *p) {
    mp_stop_thread(p); mp_close(p);
    if (p->fd >= 0) close(p->fd);
    p->fd = -1; free(p->url); p->url = NULL; p->playing = p->completed = 0;
}
static void mp_set_fd(JNIEnv *e, jobject t, jobject fdo, jlong off, jlong len) {
    Player *p = PLAYER(e, t); if (!p) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    jclass c = (*e)->GetObjectClass(e, fdo);
    int fd = (*e)->GetIntField(e, fdo, (*e)->GetFieldID(e, c, "descriptor", "I"));
    mp_reset_source(p);
    p->fd = dup(fd); p->off = off; p->len = len;
    if (p->fd < 0) throw(e, "java/io/IOException", "setDataSource failed.");
}
static void mp_set_path(JNIEnv *e, jobject t, jobject http, jstring path, jobjectArray keys, jobjectArray vals) {
    (void)http; (void)keys; (void)vals;
    Player *p = PLAYER(e, t); if (!p) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    mp_reset_source(p);
    const char *s = (*e)->GetStringUTFChars(e, path, NULL);
    p->url = strdup(strncmp(s, "file://", 7) == 0 ? s + 7 : s);
    (*e)->ReleaseStringUTFChars(e, path, s);
}
static jint mp_prepare(JNIEnv *e, jobject t, jobject parcel) {
    (void)parcel; Player *p = PLAYER(e, t); if (!p) { throw(e, "java/lang/IllegalStateException", NULL); return 0; }
    if (p->fd < 0 && !p->url) { throw(e, "java/lang/IllegalStateException", NULL); return 0; }
    if (mp_open(p) < 0) { mp_close(p); throw(e, "java/io/IOException", "Prepare failed.: status=0x1"); return 0; }
    pthread_create(&p->thread, NULL, mp_run, p); p->thread_on = 1;
    mp_event(p, MEDIA_PREPARED, 0, 0);
    return 0;
}
static void *mp_prepare_async(void *u) {
    Player *p = u;
    if (mp_open(p) < 0) { mp_close(p); mp_event(p, MEDIA_ERROR, 1 /* MEDIA_ERROR_UNKNOWN */, -1004 /* ERROR_IO */); detach(); return NULL; }
    pthread_create(&p->thread, NULL, mp_run, p); p->thread_on = 1;
    mp_event(p, MEDIA_PREPARED, 0, 0);
    detach();
    return NULL;
}
static jint mp_prepare_async_j(JNIEnv *e, jobject t, jobject parcel) {
    (void)parcel; Player *p = PLAYER(e, t); if (!p || (p->fd < 0 && !p->url)) { throw(e, "java/lang/IllegalStateException", NULL); return 0; }
    pthread_t th; pthread_create(&th, NULL, mp_prepare_async, p); pthread_detach(th);
    return 0;
}
static void mp_start(JNIEnv *e, jobject t) {
    Player *p = PLAYER(e, t); if (!p || !p->prepared) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    pthread_mutex_lock(&p->lock);
    if (p->completed) { p->completed = 0; p->seek_ms = 0; }
    p->playing = 1; pthread_cond_broadcast(&p->cond); pthread_mutex_unlock(&p->lock);
    st_cork(p->st, 0);
}
static void mp_pause(JNIEnv *e, jobject t) {
    Player *p = PLAYER(e, t); if (!p || !p->prepared) return;
    pthread_mutex_lock(&p->lock); p->playing = 0; pthread_mutex_unlock(&p->lock);
    st_cork(p->st, 1);
}
static void mp_stop(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); if (p) { mp_stop_thread(p); mp_close(p); p->playing = p->completed = 0; } }
static jboolean mp_is_playing(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); return p && p->playing; }
static jint mp_position(JNIEnv *e, jobject t) {
    Player *p = PLAYER(e, t); if (!p || !p->prepared) return 0;
    if (p->completed) return (jint)p->duration_ms;
    return (jint)(p->base_ms + st_position(p->st) * 1000 / p->rate);
}
static jint mp_duration(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); return p && p->prepared ? (jint)p->duration_ms : -1; }
static void mp_seek(JNIEnv *e, jobject t, jlong ms, jint mode) {
    (void)mode; Player *p = PLAYER(e, t); if (!p || !p->prepared) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    pthread_mutex_lock(&p->lock); p->seek_ms = ms < 0 ? 0 : ms; pthread_cond_broadcast(&p->cond); pthread_mutex_unlock(&p->lock);
}
static void mp_release(JNIEnv *e, jobject t) {
    Player *p = PLAYER(e, t); if (!p) return;
    set_long(e, t, "mNativeContext", 0);
    mp_reset_source(p); (*e)->DeleteGlobalRef(e, p->weak); free(p);
}
static void mp_reset(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); if (p) mp_reset_source(p); }
static void mp_set_looping(JNIEnv *e, jobject t, jboolean l) { Player *p = PLAYER(e, t); if (p) p->looping = l; }
static jboolean mp_is_looping(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); return p && p->looping; }
static void mp_volume(JNIEnv *e, jobject t, jfloat l, jfloat r) { Player *p = PLAYER(e, t); if (p) { p->vol_l = l; p->vol_r = r; if (p->st) st_volume(p->st, l, r); } }
static void mp_stream_type(JNIEnv *e, jobject t, jint s) { (void)e; (void)t; (void)s; }
static jint mp_get_stream_type(JNIEnv *e, jobject t) { (void)e; (void)t; return 3; /* STREAM_MUSIC */ }
static jint mp_session(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); return p ? p->session : 0; }
static void mp_set_session(JNIEnv *e, jobject t, jint s) { Player *p = PLAYER(e, t); if (p) p->session = s; }
static jint mp_invoke(JNIEnv *e, jobject t, jobject req, jobject reply) {   /* GET_TRACK_INFO etc.: no in-band tracks */
    (void)t; (void)req;
    jclass c = (*e)->FindClass(e, "android/os/Parcel");
    (*e)->CallVoidMethod(e, reply, (*e)->GetMethodID(e, c, "writeInt", "(I)V"), 0);
    return 0;
}
static jint mp_zero_p(JNIEnv *e, jobject t, jobject p) { (void)e; (void)t; (void)p; return 0; }
static jboolean mp_metadata(JNIEnv *e, jobject t, jboolean a, jboolean b, jobject p) { (void)e; (void)t; (void)a; (void)b; (void)p; return JNI_FALSE; }
static jboolean mp_set_param(JNIEnv *e, jobject t, jint k, jobject p) { (void)e; (void)t; (void)k; (void)p; return JNI_FALSE; }
static void mp_surface(JNIEnv *e, jobject t, jobject s) { (void)e; (void)t; (void)s; }   /* audio only */
static void mp_next(JNIEnv *e, jobject t, jobject n) { (void)e; (void)t; (void)n; }
static void mp_aux(JNIEnv *e, jobject t, jfloat l) { (void)e; (void)t; (void)l; }
static void mp_notify_at(JNIEnv *e, jobject t, jlong at) { (void)e; (void)t; (void)at; }
static void mp_dev_cb(JNIEnv *e, jobject t, jboolean on) { (void)e; (void)t; (void)on; }

static const JNINativeMethod player_methods[] = {
    {"native_init", "()V", mp_init}, {"native_setup", "(Ljava/lang/Object;Landroid/os/Parcel;I)V", mp_setup},
    {"native_finalize", "()V", mp_release}, {"_release", "()V", mp_release}, {"_reset", "()V", mp_reset},
    {"nativeSetDataSource", "(Landroid/os/IBinder;Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)V", mp_set_path},
    {"_setDataSource", "(Ljava/io/FileDescriptor;JJ)V", mp_set_fd},
    {"_setVideoSurface", "(Landroid/view/Surface;)V", mp_surface},
    {"_prepare", "(Landroid/os/Parcel;)I", mp_prepare}, {"_prepareAsync", "(Landroid/os/Parcel;)I", mp_prepare_async_j},
    {"_start", "()V", mp_start}, {"_stop", "()V", mp_stop}, {"_pause", "()V", mp_pause},
    {"getVideoWidth", "()I", at_zero}, {"getVideoHeight", "()I", at_zero},
    {"native_getMetrics", "()Landroid/os/PersistableBundle;", null_obj},
    {"_seekTo", "(JI)V", mp_seek}, {"_notifyAt", "(J)V", mp_notify_at}, {"isPlaying", "()Z", mp_is_playing},
    {"getCurrentPosition", "()I", mp_position}, {"getDuration", "()I", mp_duration},
    {"_setAudioStreamType", "(I)V", mp_stream_type}, {"_getAudioStreamType", "()I", mp_get_stream_type},
    {"setParameter", "(ILandroid/os/Parcel;)Z", mp_set_param},
    {"setLooping", "(Z)V", mp_set_looping}, {"isLooping", "()Z", mp_is_looping}, {"_setVolume", "(FF)V", mp_volume},
    {"native_invoke", "(Landroid/os/Parcel;Landroid/os/Parcel;)I", mp_invoke},
    {"native_setMetadataFilter", "(Landroid/os/Parcel;)I", mp_zero_p}, {"native_getMetadata", "(ZZLandroid/os/Parcel;)Z", mp_metadata},
    {"getAudioSessionId", "()I", mp_session}, {"native_setAudioSessionId", "(I)V", mp_set_session},
    {"_setAuxEffectSendLevel", "(F)V", mp_aux}, {"attachAuxEffect", "(I)V", nop_i},
    {"native_pullBatteryData", "(Landroid/os/Parcel;)I", mp_zero_p}, {"setNextMediaPlayer", "(Landroid/media/MediaPlayer;)V", mp_next},
    {"native_setOutputDevice", "(I)Z", at_set_device}, {"native_getRoutedDeviceIds", "()[I", routed},
    {"native_enableDeviceCallback", "(Z)V", mp_dev_cb},
};


/* ================= AudioSystem ================= */
/* AudioSystem's natives talk to audioserver (AudioFlinger/AudioPolicyService). Here the desktop's sound server takes that
 * place: the values AudioTrack/AudioFormat/AudioManager read (channel and rate limits, primary output 48 kHz, 20 ms
 * frames, 40 ms latency, unique session/player ids) and NO_ERROR, empty lists, false, null for policy, device and
 * effect calls (no audio policy is modelled; volume and focus are AudioService's in the broker). The generic
 * functions ignore the arguments, which the C calling convention allows. */
static jint as_ok(JNIEnv *e, jclass c) { (void)e; (void)c; return 0; }
static jboolean as_false(JNIEnv *e, jclass c) { (void)e; (void)c; return JNI_FALSE; }
static void as_void(JNIEnv *e, jclass c) { (void)e; (void)c; }
static jfloat as_zero_f(JNIEnv *e, jclass c) { (void)e; (void)c; return 0; }
static jfloat as_one_f(JNIEnv *e, jclass c) { (void)e; (void)c; return 1; }
static jlong as_zero_j(JNIEnv *e, jclass c) { (void)e; (void)c; return 0; }
static jobject as_null(JNIEnv *e, jclass c) { (void)e; (void)c; return NULL; }
static jstring as_empty_string(JNIEnv *e, jclass c) { (void)c; return (*e)->NewStringUTF(e, ""); }
static jint as_max_channels(JNIEnv *e, jclass c) { (void)e; (void)c; return 12; }   /* FCC_LIMIT */
static jint as_max_rate(JNIEnv *e, jclass c) { (void)e; (void)c; return 192000; }   /* SAMPLE_RATE_HZ_MAX */
static jint as_min_rate(JNIEnv *e, jclass c) { (void)e; (void)c; return 4000; }     /* SAMPLE_RATE_HZ_MIN */
static jint as_new_session(JNIEnv *e, jclass c) { (void)e; (void)c; return session_id(); }
static jint as_new_id(JNIEnv *e, jclass c) { (void)e; (void)c; static int n = 1; return __atomic_fetch_add(&n, 1, __ATOMIC_RELAXED); }
static jint as_out_rate(JNIEnv *e, jclass c) { (void)e; (void)c; return 48000; }
static jint as_out_frames(JNIEnv *e, jclass c) { (void)e; (void)c; return 960; }
static jint as_out_latency(JNIEnv *e, jclass c) { (void)e; (void)c; return 40; }
static const JNINativeMethod system_methods[] = {
    {"native_getMaxChannelCount", "()I", as_max_channels},
    {"native_getMaxSampleRate", "()I", as_max_rate},
    {"native_getMinSampleRate", "()I", as_min_rate},
    {"muteMicrophone", "(Z)I", as_ok},
    {"isMicrophoneMuted", "()Z", as_false},
    {"isStreamActive", "(II)Z", as_false},
    {"isStreamActiveRemotely", "(II)Z", as_false},
    {"isSourceActive", "(I)Z", as_false},
    {"newAudioSessionId", "()I", as_new_session},
    {"newAudioPlayerId", "()I", as_new_id},
    {"newAudioRecorderId", "()I", as_new_id},
    {"setParameters", "(Ljava/lang/String;)I", as_ok},
    {"getParameters", "(Ljava/lang/String;)Ljava/lang/String;", as_empty_string},
    {"setDeviceConnectionState", "(ILandroid/os/Parcel;IZ)I", as_ok},
    {"getDeviceConnectionState", "(ILjava/lang/String;)I", as_ok},
    {"handleDeviceConfigChange", "(ILjava/lang/String;Ljava/lang/String;I)I", as_ok},
    {"setPhoneState", "(II)I", as_ok},
    {"setForceUse", "(II)I", as_ok},
    {"getForceUse", "(I)I", as_ok},
    {"setDeviceAbsoluteVolumeEnabled", "(ILjava/lang/String;ZI)I", as_ok},
    {"initStreamVolume", "(III)I", as_ok},
    {"setStreamVolumeIndex", "(IIZI)I", as_ok},
    {"getStreamVolumeIndex", "(II)I", as_ok},
    {"setVolumeIndexForAttributes", "(Landroid/media/AudioAttributes;IZI)I", as_ok},
    {"getVolumeIndexForAttributes", "(Landroid/media/AudioAttributes;I)I", as_ok},
    {"getMinVolumeIndexForAttributes", "(Landroid/media/AudioAttributes;)I", as_ok},
    {"getMaxVolumeIndexForAttributes", "(Landroid/media/AudioAttributes;)I", as_ok},
    {"setVolumeIndexForGroup", "(IIZI)I", as_ok},
    {"getVolumeIndexForGroup", "(II)I", as_ok},
    {"getMinVolumeIndexForGroup", "(I)I", as_ok},
    {"setMinVolumeIndexForGroup", "(II)I", as_ok},
    {"getMaxVolumeIndexForGroup", "(I)I", as_ok},
    {"setMaxVolumeIndexForGroup", "(II)I", as_ok},
    {"setMasterVolume", "(F)I", as_ok},
    {"getMasterVolume", "()F", as_one_f},
    {"setMasterMute", "(Z)I", as_ok},
    {"getMasterMute", "()Z", as_false},
    {"getDevicesForAttributes", "(Landroid/media/AudioAttributes;[Landroid/media/AudioDeviceAttributes;Z)I", as_ok},
    {"getMasterMono", "()Z", as_false},
    {"setMasterMono", "(Z)I", as_ok},
    {"setRttEnabled", "(Z)I", as_ok},
    {"getMasterBalance", "()F", as_zero_f},
    {"setMasterBalance", "(F)I", as_ok},
    {"getPrimaryOutputSamplingRate", "()I", as_out_rate},
    {"getPrimaryOutputFrameCount", "()I", as_out_frames},
    {"getOutputLatency", "(I)I", as_out_latency},
    {"setLowRamDevice", "(ZJ)I", as_ok},
    {"checkAudioFlinger", "()I", as_ok},
    {"setAudioFlingerBinder", "(Landroid/os/IBinder;)V", as_void},
    {"listAudioPorts", "(Ljava/util/ArrayList;[I)I", as_ok},
    {"getSupportedDeviceTypes", "(ILandroid/util/IntArray;)I", as_ok},
    {"createAudioPatch", "([Landroid/media/AudioPatch;[Landroid/media/AudioPortConfig;[Landroid/media/AudioPortConfig;)I", as_ok},
    {"releaseAudioPatch", "(Landroid/media/AudioPatch;)I", as_ok},
    {"listAudioPatches", "(Ljava/util/ArrayList;[I)I", as_ok},
    {"setAudioPortConfig", "(Landroid/media/AudioPortConfig;)I", as_ok},
    {"startAudioSource", "(Landroid/media/AudioPortConfig;Landroid/media/AudioAttributes;)I", as_ok},
    {"stopAudioSource", "(I)I", as_ok},
    {"native_register_dynamic_policy_callback", "()V", as_void},
    {"native_register_recording_callback", "()V", as_void},
    {"native_register_routing_callback", "()V", as_void},
    {"native_register_vol_range_init_req_callback", "()V", as_void},
    {"getAudioHwSyncForSession", "(I)I", as_ok},
    {"registerPolicyMixes", "(Ljava/util/ArrayList;Z)I", as_ok},
    {"getRegisteredPolicyMixes", "(Ljava/util/List;)I", as_ok},
    {"updatePolicyMixes", "([Landroid/media/audiopolicy/AudioMix;[Landroid/media/audiopolicy/AudioMixingRule;)I", as_ok},
    {"setUidDeviceAffinities", "(I[I[Ljava/lang/String;)I", as_ok},
    {"removeUidDeviceAffinities", "(I)I", as_ok},
    {"setUserIdDeviceAffinities", "(I[I[Ljava/lang/String;)I", as_ok},
    {"removeUserIdDeviceAffinities", "(I)I", as_ok},
    {"systemReady", "()I", as_ok},
    {"getStreamVolumeDB", "(III)F", as_zero_f},
    {"setSupportedSystemUsages", "([I)I", as_ok},
    {"setAllowedCapturePolicy", "(II)I", as_ok},
    {"getDirectPlaybackSupport", "(Landroid/media/AudioFormat;Landroid/media/AudioAttributes;)I", as_ok},
    {"native_get_offload_support", "(IIIII)I", as_ok},
    {"getMicrophones", "(Ljava/util/ArrayList;)I", as_ok},
    {"getSurroundFormats", "(Ljava/util/Map;)I", as_ok},
    {"getReportedSurroundFormats", "(Ljava/util/ArrayList;)I", as_ok},
    {"getHwOffloadFormatsSupportedForBluetoothMedia", "(ILjava/util/ArrayList;)I", as_ok},
    {"setSurroundFormatEnabled", "(IZ)I", as_ok},
    {"setActiveAssistantServicesUids", "([I)I", as_ok},
    {"setAssistantServicesUids", "([I)I", as_ok},
    {"setA11yServicesUids", "([I)I", as_ok},
    {"setCurrentImeUid", "(I)I", as_ok},
    {"isHapticPlaybackSupported", "()Z", as_false},
    {"isUltrasoundSupported", "()Z", as_false},
    {"setAudioHalPids", "([I)I", as_ok},
    {"isCallScreeningModeSupported", "()Z", as_false},
    {"setDevicesRoleForStrategy", "(II[I[Ljava/lang/String;)I", as_ok},
    {"removeDevicesRoleForStrategy", "(II[I[Ljava/lang/String;)I", as_ok},
    {"clearDevicesRoleForStrategy", "(II)I", as_ok},
    {"getDevicesForRoleAndStrategy", "(IILjava/util/List;)I", as_ok},
    {"setDevicesRoleForCapturePreset", "(II[I[Ljava/lang/String;)I", as_ok},
    {"addDevicesRoleForCapturePreset", "(II[I[Ljava/lang/String;)I", as_ok},
    {"removeDevicesRoleForCapturePreset", "(II[I[Ljava/lang/String;)I", as_ok},
    {"clearDevicesRoleForCapturePreset", "(II)I", as_ok},
    {"getDevicesForRoleAndCapturePreset", "(IILjava/util/List;)I", as_ok},
    {"setVibratorInfos", "(Ljava/util/List;)I", as_ok},
    {"nativeGetSpatializer", "(Landroid/media/INativeSpatializerCallback;)Landroid/os/IBinder;", as_null},
    {"canBeSpatialized", "(Landroid/media/AudioAttributes;Landroid/media/AudioFormat;[Landroid/media/AudioDeviceAttributes;)Z", as_false},
    {"nativeGetSoundDose", "(Landroid/media/ISoundDoseCallback;)Landroid/os/IBinder;", as_null},
    {"getDirectProfilesForAttributes", "(Landroid/media/AudioAttributes;Ljava/util/ArrayList;)I", as_ok},
    {"getSupportedMixerAttributes", "(ILjava/util/List;)I", as_ok},
    {"setPreferredMixerAttributes", "(Landroid/media/AudioAttributes;IILandroid/media/AudioMixerAttributes;)I", as_ok},
    {"getPreferredMixerAttributes", "(Landroid/media/AudioAttributes;ILjava/util/List;)I", as_ok},
    {"clearPreferredMixerAttributes", "(Landroid/media/AudioAttributes;II)I", as_ok},
    {"supportsBluetoothVariableLatency", "()Z", as_false},
    {"setBluetoothVariableLatencyEnabled", "(Z)I", as_ok},
    {"isBluetoothVariableLatencyEnabled", "()Z", as_false},
    {"listenForSystemPropertyChange", "(Ljava/lang/String;Ljava/lang/Runnable;)J", as_zero_j},
    {"triggerSystemPropertyUpdate", "(J)V", as_void},
    {"registerAudioVolumeGroupCallback", "(Landroid/media/INativeAudioVolumeGroupCallback;)I", as_ok},
    {"unregisterAudioVolumeGroupCallback", "(Landroid/media/INativeAudioVolumeGroupCallback;)I", as_ok},
    {"setSimulateDeviceConnections", "(Z)I", as_ok},
};

/* MediaRecorder (recording to files) is not built; its class initializer still runs when AudioRecord checks an
 * AudioSource, so native_init (AOSP: field ids only) is there. */
static void mr_init(JNIEnv *e, jclass c) { (void)e; (void)c; }
static const JNINativeMethod recorder_methods[] = { {"native_init", "()V", mr_init} };

static void reg(JNIEnv *e, const char *cls, const JNINativeMethod *m, int n) {
    jclass c = (*e)->FindClass(e, cls);
    if (!c) { (*e)->ExceptionClear(e); LOG("no class %s", cls); return; }
    for (int i = 0; i < n; i++)   /* one by one: a method missing in this framework version does not stop the rest */
        if ((*e)->RegisterNatives(e, c, &m[i], 1) != 0) { (*e)->ExceptionClear(e); LOG("%s.%s%s not registered", cls, m[i].name, m[i].signature); }
}
JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *r) {
    (void)r; jvm = vm; JNIEnv *e;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) return -1;
    reg(e, "android/media/AudioSystem", system_methods, sizeof system_methods / sizeof *system_methods);
    reg(e, "android/media/AudioTrack", track_methods, sizeof track_methods / sizeof *track_methods);
    reg(e, "android/media/AudioRecord", record_methods, sizeof record_methods / sizeof *record_methods);
    reg(e, "android/media/MediaRecorder", recorder_methods, 1);
    reg(e, "android/media/MediaPlayer", player_methods, sizeof player_methods / sizeof *player_methods);
    return JNI_VERSION_1_6;
}
