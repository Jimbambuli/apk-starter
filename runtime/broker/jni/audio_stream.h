/*
 * Sound streams of an app process on the desktop's sound server (PulseAudio protocol; PipeWire's pipewire-pulse), shared
 * by the AudioTrack/AudioRecord (audio_jni.c), MediaPlayer (player_jni.c) and AAudio (aaudio.c): one threaded main loop and
 * context per library, streams start corked (AudioTrack/AAudio start them), blocking writes wait for room, positions
 * are frames written minus the server's latency. Included once per library (static functions).
 */
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <dlfcn.h>
#include <unistd.h>
#include <pulse/pulseaudio.h>

#define LOG(...) do { fprintf(stderr, "ahl-audio: " __VA_ARGS__); fputc('\n', stderr); } while (0)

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
        pa_proplist_sets(p, PA_PROP_APPLICATION_NAME, getenv("AHL_APP_NAME") ? getenv("AHL_APP_NAME") : "Android app");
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
    float vol_l, vol_r, shape;   /* shape: of volume shapers */
    /* playback without a sound server (none on the desktop, or the launcher gave none): the samples are consumed at
     * the stream's rate and dropped, like a device whose output is muted; apps see a working stream as on Android */
    int nul, corked; int64_t nul_base, nul_t0;
    int session, enc;            /* audio session (0: none), Android encoding: the effects of the stream */
    int port;                    /* record: the client's port id of its recording configuration (ahl.Recordings) */
    uint8_t *fx; size_t fx_len;  /* playback: what is written, after the effects */
} Stream;
/* the effects of the process (audio_sys.h), from libahl_audiosys, which every app process has loaded */
static int (*fx_active)(int, int);
static void (*fx_process)(int, int, void *, uint32_t, int, int, int);
static void fx_resolve(void) {
    void *h = dlopen("libahl_audiosys.so", RTLD_NOW | RTLD_NOLOAD);
    if (!h) return;
    fx_active = (int (*)(int, int))dlsym(h, "ahl_audiosys_effects_active");
    fx_process = (void (*)(int, int, void *, uint32_t, int, int, int))dlsym(h, "ahl_audiosys_effects_process");
}
/* playback: the effects run on a copy of what the app wrote; the copy is what is played */
static const uint8_t *st_effects(Stream *st, const uint8_t *p, size_t len) {
    if (!fx_active || !fx_active(st->session, 0)) return p;
    if (st->fx_len < len) { free(st->fx); st->fx = malloc(len); st->fx_len = len; }
    memcpy(st->fx, p, len);
    fx_process(st->session, 0, st->fx, len / st->frame, st->enc, st->rate, st->channels);
    return st->fx;
}
static int64_t st_now_us(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (int64_t)t.tv_sec * 1000000 + t.tv_nsec / 1000; }
static int64_t nul_consumed(Stream *st) {
    int64_t c = st->nul_base + (st->corked ? 0 : (st_now_us() - st->nul_t0) * st->rate / 1000000);
    return c > st->written ? st->written : c;
}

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
    if (!bps || channels < 1 || channels > 8 || rate < 4000 || rate > 192000) return NULL;
    int server = pulse();
    if (!server && record) return NULL;
    Stream *st = calloc(1, sizeof *st);
    static pthread_once_t fx_once = PTHREAD_ONCE_INIT; pthread_once(&fx_once, fx_resolve);
    st->record = record; st->rate = rate; st->channels = channels; st->fmt = f; st->frame = bps * channels; st->enc = enc;
    st->buffer_frames = buffer_bytes / st->frame; if (st->buffer_frames < (uint32_t)rate / 50) st->buffer_frames = rate / 50;
    st->vol_l = st->vol_r = st->shape = 1;
    if (!server) { st->nul = 1; st->corked = 1; st->nul_t0 = st_now_us(); LOG("stream %s: no sound server, output dropped", name); return st; }
    pa_sample_spec ss = { f, rate, channels };
    pa_channel_map map; pa_channel_map_init_auto(&map, channels, PA_CHANNEL_MAP_DEFAULT);
    pa_buffer_attr ba = { (uint32_t)-1, (uint32_t)-1, (uint32_t)-1, (uint32_t)-1, (uint32_t)-1 };
    if (record) {   /* what is recorded comes in pieces of 20 ms (AudioFlinger's record period), however large the app's buffer */
        uint32_t f = st->buffer_frames / 2 < (uint32_t)rate / 50 ? st->buffer_frames / 2 : (uint32_t)rate / 50;
        ba.fragsize = f * st->frame;
    }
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
    if (st->nul) { if (cork == st->corked) return; st->nul_base = nul_consumed(st); st->corked = cork; st->nul_t0 = st_now_us(); return; }
    int done = 0;
    pa_threaded_mainloop_lock(ml);
    st->corked = cork;
    pa_threaded_mainloop_signal(ml, 0);   /* a blocking read of a stopped record stream ends */
    wait_op(pa_stream_cork(st->s, cork, op_done, &done), &done);
    pa_threaded_mainloop_unlock(ml);
}
static void st_flush(Stream *st) {
    if (st->nul) { st->base += st->written; st->written = 0; st->nul_base = 0; st->nul_t0 = st_now_us(); return; }
    int done = 0;
    pa_threaded_mainloop_lock(ml);
    if (st->record) { if (st->peek) pa_stream_drop(st->s); st->peek = NULL; }
    else wait_op(pa_stream_flush(st->s, op_done, &done), &done);
    st->base += st->written; st->written = 0;
    pa_threaded_mainloop_unlock(ml);
}
static void st_drain(Stream *st) {
    if (st->nul) { while (!st->corked && nul_consumed(st) < st->written) usleep(5000); return; }
    int done = 0;
    pa_threaded_mainloop_lock(ml);
    wait_op(pa_stream_drain(st->s, op_done, &done), &done);
    pa_threaded_mainloop_unlock(ml);
}
static void st_close(Stream *st) {
    if (!st) return;
    free(st->fx);
    if (st->nul) { free(st); return; }
    pa_threaded_mainloop_lock(ml);
    if (st->record && st->peek) pa_stream_drop(st->s);
    pa_stream_disconnect(st->s); pa_stream_unref(st->s);
    pa_threaded_mainloop_unlock(ml);
    free(st);
}
static size_t st_room(Stream *st) {   /* bytes that can be written at once */
    if (st->nul) return (size_t)((int64_t)st->buffer_frames - (st->written - nul_consumed(st))) * st->frame;
    pa_threaded_mainloop_lock(ml);
    const size_t w = pa_stream_writable_size(st->s);
    pa_threaded_mainloop_unlock(ml);
    return w == (size_t)-1 ? 0 : w;
}
/* bytes written (whole frames); blocking waits for room */
static long st_write(Stream *st, const uint8_t *p, size_t len, int blocking) {
    size_t done = 0; len -= len % st->frame;
    if (st->nul) {   /* room = buffer minus what is not consumed yet */
        while (done < len) {
            int64_t room = (int64_t)st->buffer_frames - (st->written - nul_consumed(st));
            if (room <= 0) { if (!blocking) break; usleep(5000); continue; }
            size_t w = (size_t)room * st->frame; if (w > len - done) w = len - done;
            st_effects(st, p + done, w);
            done += w; st->written += w / st->frame;
        }
        return done;
    }
    pa_threaded_mainloop_lock(ml);
    while (done < len) {
        if (!PA_STREAM_IS_GOOD(pa_stream_get_state(st->s))) break;
        size_t w = pa_stream_writable_size(st->s);
        if (w == (size_t)-1) break;
        if (w < (size_t)st->frame) { if (!blocking) break; pa_threaded_mainloop_wait(ml); continue; }
        if (w > len - done) w = len - done;
        w -= w % st->frame;
        if (pa_stream_write(st->s, st_effects(st, p + done, w), w, NULL, 0, PA_SEEK_RELATIVE) < 0) break;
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
            if (n == 0) { if (!blocking || st->corked) break; pa_threaded_mainloop_wait(ml); continue; }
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
    if (done && fx_active && fx_active(st->session, 1)) fx_process(st->session, 1, p, done / st->frame, st->enc, st->rate, st->channels);
    return done;
}
/* frames played (playback) since start/flush: written minus what is still queued */
static int64_t st_position(Stream *st) {
    if (st->nul) return nul_consumed(st);
    pa_usec_t lat = 0; int neg = 0;
    pa_threaded_mainloop_lock(ml);
    int64_t w = st->written;
    if (!st->record && pa_stream_get_latency(st->s, &lat, &neg) == 0 && !neg) w -= (int64_t)(lat * st->rate / 1000000);
    pa_threaded_mainloop_unlock(ml);
    return w < 0 ? 0 : w;
}
static void st_volume(Stream *st, float l, float r) {
    st->vol_l = l; st->vol_r = r;
    if (st->nul) return;
    l *= st->shape; r *= st->shape;
    pa_cvolume v; pa_cvolume_init(&v); v.channels = st->channels;
    for (int i = 0; i < st->channels; i++) v.values[i] = pa_sw_volume_from_linear(st->channels == 1 ? (l > r ? l : r) : (i & 1 ? r : l));
    pa_threaded_mainloop_lock(ml);
    pa_operation *o = pa_context_set_sink_input_volume(ctx, pa_stream_get_index(st->s), &v, NULL, NULL);
    if (o) pa_operation_unref(o);
    pa_threaded_mainloop_unlock(ml);
}
static int st_latency_ms(Stream *st) {
    if (st->nul) return (int)((st->written - nul_consumed(st)) * 1000 / st->rate);
    pa_usec_t lat = 0; int neg = 0;
    pa_threaded_mainloop_lock(ml);
    int r = pa_stream_get_latency(st->s, &lat, &neg) == 0 && !neg ? (int)(lat / 1000) : 0;
    pa_threaded_mainloop_unlock(ml);
    return r;
}

