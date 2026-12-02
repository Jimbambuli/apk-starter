/*
 * Volume shapers and playback speed of AudioTrack and MediaPlayer, on a Stream (audio_stream.h): shapers are AOSP's
 * (libwegc_shaper, loaded with the first), their volume goes to the sound server with the app's own every 10 ms; speed and
 * pitch are sonic's, as in AudioFlinger. Included once per library (static functions).
 */
#include <dlfcn.h>
#include <sonic.h>

/* ---- volume shapers ---- */
static struct {
    void *(*create)(uint32_t); void (*delete)(void *); int32_t (*apply)(JNIEnv *, void *, jobject, jobject);
    jobject (*state)(JNIEnv *, void *, jint); float (*volume)(void *, int64_t, int32_t *);
} shaper_lib;
typedef struct Shapers {
    void *h; Stream *st; int32_t playing; struct Shapers *next;
} Shapers;
static Shapers *shapers; static int32_t shaper_thread;
static pthread_mutex_t shaper_lock = PTHREAD_MUTEX_INITIALIZER; static pthread_cond_t shaper_cond = PTHREAD_COND_INITIALIZER;
static int32_t shaper_tick(Shapers *s) {   /* 1: its volume moves */
    int32_t active = 0;
    const float v = s->playing ? shaper_lib.volume(s->h, s->st->base + st_position(s->st), &active) : s->st->shape;
    if (v != s->st->shape) { s->st->shape = v; st_volume(s->st, s->st->vol_l, s->st->vol_r); }
    return active;
}
static void *shaper_run(void *u) {
    (void)u;
    pthread_mutex_lock(&shaper_lock);
    for (;;) {
        int32_t active = 0;
        for (Shapers *s = shapers; s; s = s->next) active |= shaper_tick(s);
        if (!active) { pthread_cond_wait(&shaper_cond, &shaper_lock); continue; }
        pthread_mutex_unlock(&shaper_lock);
        usleep(10000);
        pthread_mutex_lock(&shaper_lock);
    }
    return NULL;
}
static jint shaper_apply(JNIEnv *e, Shapers *s, Stream *st, int32_t playing, jobject config, jobject op) {
    pthread_mutex_lock(&shaper_lock);
    if (!shaper_lib.create) {
        void *h = dlopen("libwegc_shaper.so", RTLD_NOW);
        if (!h) { pthread_mutex_unlock(&shaper_lock); LOG("%s", dlerror()); return -38; }
        shaper_lib.delete = dlsym(h, "wegc_shaper_delete"); shaper_lib.apply = dlsym(h, "wegc_shaper_apply");
        shaper_lib.state = dlsym(h, "wegc_shaper_state"); shaper_lib.volume = dlsym(h, "wegc_shaper_volume");
        shaper_lib.create = dlsym(h, "wegc_shaper_new");
    }
    if (!s->h) { s->h = shaper_lib.create((uint32_t)(st ? st->rate : 48000)); }
    s->playing = playing;
    const jint r = shaper_lib.apply(e, s->h, config, op);
    if (st && !s->st) { s->st = st; s->next = shapers; shapers = s; }
    if (s->st) {
        shaper_tick(s);
        pthread_t t;
        if (!shaper_thread && pthread_create(&t, NULL, shaper_run, NULL) == 0) { pthread_detach(t); shaper_thread = 1; }
        pthread_cond_signal(&shaper_cond);
    }
    pthread_mutex_unlock(&shaper_lock);
    return r;
}
static jobject shaper_state(JNIEnv *e, Shapers *s, jint id) { return s->h ? shaper_lib.state(e, s->h, id) : NULL; }
static void shaper_playing(Shapers *s, int32_t playing) {   /* the stream starts (what waits for it begins) or stops */
    if (!s->h) return;
    pthread_mutex_lock(&shaper_lock);
    s->playing = playing;
    if (s->st) shaper_tick(s);
    pthread_cond_signal(&shaper_cond);
    pthread_mutex_unlock(&shaper_lock);
}
/* the stream ends (st NULL), or another takes its place */
static void shaper_stream(Shapers *s, Stream *st) {
    if (!s->h) return;
    pthread_mutex_lock(&shaper_lock);
    for (Shapers **p = &shapers; *p; p = &(*p)->next) if (*p == s) { *p = s->next; break; }
    s->st = st;
    if (st) { s->next = shapers; shapers = s; shaper_tick(s); pthread_cond_signal(&shaper_cond); }
    pthread_mutex_unlock(&shaper_lock);
}
static void shaper_free(Shapers *s) {
    if (!s->h) return;
    shaper_stream(s, NULL);
    shaper_lib.delete(s->h);
    s->h = NULL;
}

/* ---- speed and pitch ---- */
typedef struct { float speed, pitch; jint stretch, fallback; sonicStream s; int64_t in; } Speed;   /* in: frames of the app since start/flush */
#define SPEED_DEFAULT (Speed){.speed = 1, .pitch = 1, .fallback = 2 /* AUDIO_FALLBACK_MODE_FAIL */}
enum { PP_FALLBACK = 1, PP_STRETCH = 2, PP_PITCH = 4, PP_SPEED = 8 };   /* PlaybackParams.SET_* */
static int32_t speed_is_one(const Speed *p) { return p->speed == 1 && p->pitch == 1; }
static jfieldID pp_field(JNIEnv *e, jobject o, const char *n, const char *sig) { return (*e)->GetFieldID(e, (*e)->GetObjectClass(e, o), n, sig); }
/* what is set in params over *p; 0: out of range (isAudioPlaybackRateValid) */
static int32_t speed_from(JNIEnv *e, Speed *p, jobject params) {
    const jint set = (*e)->GetIntField(e, params, pp_field(e, params, "mSet", "I"));
    if (set & PP_FALLBACK) p->fallback = (*e)->GetIntField(e, params, pp_field(e, params, "mAudioFallbackMode", "I"));
    if (set & PP_STRETCH) p->stretch = (*e)->GetIntField(e, params, pp_field(e, params, "mAudioStretchMode", "I"));
    if (set & PP_PITCH) p->pitch = (*e)->GetFloatField(e, params, pp_field(e, params, "mPitch", "F"));
    if (set & PP_SPEED) p->speed = (*e)->GetFloatField(e, params, pp_field(e, params, "mSpeed", "F"));
    if (p->fallback == 2) return p->speed >= 0.1f && p->speed <= 6.0f && p->pitch >= 0.25f && p->pitch <= 4.0f;
    return p->speed >= 0.01f && p->speed <= 20.0f && p->pitch >= 0.25f && p->pitch <= 4.0f;
}
static jobject speed_to(JNIEnv *e, const Speed *p) {
    jclass c = (*e)->FindClass(e, "android/media/PlaybackParams");
    jobject o = (*e)->NewObject(e, c, (*e)->GetMethodID(e, c, "<init>", "()V"));
    (*e)->SetIntField(e, o, pp_field(e, o, "mSet", "I"), PP_FALLBACK | PP_STRETCH | PP_PITCH | PP_SPEED);
    (*e)->SetIntField(e, o, pp_field(e, o, "mAudioFallbackMode", "I"), p->fallback);
    (*e)->SetIntField(e, o, pp_field(e, o, "mAudioStretchMode", "I"), p->stretch);
    (*e)->SetFloatField(e, o, pp_field(e, o, "mPitch", "F"), p->pitch);
    (*e)->SetFloatField(e, o, pp_field(e, o, "mSpeed", "F"), p->speed);
    return o;
}
/* as st_write, in the app's frames */
static long speed_write(Stream *st, Speed *p, const uint8_t *d, size_t len, int blocking) {
    if (!p->s && speed_is_one(p)) return st_write(st, d, len, blocking);
    if (st->fmt != PA_SAMPLE_S16LE && st->fmt != PA_SAMPLE_FLOAT32LE && st->fmt != PA_SAMPLE_U8) return st_write(st, d, len, blocking);
    if (!p->s && !(p->s = sonicCreateStream(st->rate, st->channels))) return -1;
    sonicSetSpeed(p->s, p->speed); sonicSetPitch(p->s, p->pitch);
    const size_t step = (size_t)(st->rate / 50 ? st->rate / 50 : 1) * st->frame;
    size_t done = 0;
    len -= len % st->frame;
    while (done < len) {
        if (!blocking && st_room(st) < (size_t)(step / p->speed) + st->frame) break;
        const size_t n = len - done < step ? len - done : step; const int frames = (int)(n / st->frame);
        const int ok = st->fmt == PA_SAMPLE_S16LE ? sonicWriteShortToStream(p->s, (const short *)(d + done), frames)
            : st->fmt == PA_SAMPLE_U8 ? sonicWriteUnsignedCharToStream(p->s, (const unsigned char *)(d + done), frames)
            : sonicWriteFloatToStream(p->s, (const float *)(d + done), frames);
        if (!ok) break;
        done += n; p->in += frames;
        float out[4096];
        const int most = (int)(sizeof out / st->frame);
        int got;
        while ((got = st->fmt == PA_SAMPLE_S16LE ? sonicReadShortFromStream(p->s, (short *)out, most)
                : st->fmt == PA_SAMPLE_U8 ? sonicReadUnsignedCharFromStream(p->s, (unsigned char *)out, most) : sonicReadFloatFromStream(p->s, out, most)) > 0)
            if (st_write(st, (uint8_t *)out, (size_t)got * st->frame, 1) <= 0) return (long)done;
    }
    return (long)done;
}
static void speed_flush(Speed *p) { if (p->s) sonicDestroyStream(p->s); p->s = NULL; p->in = 0; }
/* what is still in sonic plays too */
static void speed_drain(Stream *st, Speed *p) {
    if (!p->s) return;
    sonicFlushStream(p->s);
    float out[4096]; int got; const int most = (int)(sizeof out / st->frame);
    while ((got = st->fmt == PA_SAMPLE_S16LE ? sonicReadShortFromStream(p->s, (short *)out, most)
            : st->fmt == PA_SAMPLE_U8 ? sonicReadUnsignedCharFromStream(p->s, (unsigned char *)out, most) : sonicReadFloatFromStream(p->s, out, most)) > 0)
        if (st_write(st, (uint8_t *)out, (size_t)got * st->frame, 1) <= 0) return;
}
/* the app's frames that are played */
static int64_t speed_position(Stream *st, Speed *p) {
    if (!p->s) return st_position(st);
    const int64_t r = p->in - (int64_t)((st->written - st_position(st)) * p->speed);
    return r < 0 ? 0 : r;
}
