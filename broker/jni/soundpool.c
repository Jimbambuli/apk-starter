/*
 * libsoundpool.so: the natives of the unchanged android.media.SoundPool (SoundPool.<clinit> loads "soundpool"), on the
 * sound streams of audio_stream.h (A1: AudioTrack's way to the desktop's sound server). Semantics as AOSP
 * frameworks/base/media/jni/soundpool: samples decode asynchronously (here FFmpeg, AOSP NdkMediaCodec) and report
 * SAMPLE_LOADED (status 0 = ok) through postEventFromNative; play() needs a READY sample and returns a stream id (never 0);
 * at most maxStreams (1..32) play at once, a new one takes the lowest-priority (then oldest) stream if that priority is
 * not higher than its own, else play returns 0; volume outside 0..1 -> 1, rate clamped to 0.125..8, loop < -1 -> -1;
 * pause/resume/stop/setVolume/setPriority/setLoop/setRate on a stream id, autoPause/autoResume/mute on all streams.
 * Each playing stream is one sound stream (AOSP: one AudioTrack per Stream), 16-bit, the sample's channels (<= 2) and
 * rate; rate and volume are applied to the samples (linear interpolation), so changes take effect within ~20 ms.
 */
#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libswresample/swresample.h>

static JavaVM *jvm;
#include "audio_stream.h"

enum { SAMPLE_LOADED = 1, MAX_STREAMS = 32 };
typedef struct Sound { int id, ready, channels, rate; int16_t *pcm; int64_t frames; struct Sound *next; } Sound;
typedef struct Pool Pool;
typedef struct {
    Pool *pool; int id, prio, loop, paused, autopaused, quit, active; int64_t start_seq;
    Sound *sound; float l, r, rate; double pos;
    pthread_t thread;
} Voice;
struct Pool {
    jobject weak; pthread_mutex_t lock; int max, next_sound, next_stream, muted; int64_t seq;
    Sound *sounds; Voice voices[MAX_STREAMS];
};
static jmethodID post_event; static jfieldID native_ctx;
static Pool *POOL(JNIEnv *e, jobject t) { return (Pool *)(intptr_t)(*e)->GetLongField(e, t, native_ctx); }

static void post(Pool *p, int what, int a1, int a2) {
    JNIEnv *e; int att = 0;
    if ((*jvm)->GetEnv(jvm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) {
        JavaVMAttachArgs a = { JNI_VERSION_1_6, "SoundPool", NULL };
        if ((*jvm)->AttachCurrentThread(jvm, (void **)&e, &a) != JNI_OK) return;
        att = 1;
    }
    jobject o = (*e)->NewLocalRef(e, p->weak);
    if (o) { (*e)->CallVoidMethod(e, o, post_event, what, a1, a2, NULL); (*e)->DeleteLocalRef(e, o); }
    if ((*e)->ExceptionCheck(e)) { (*e)->ExceptionDescribe(e); (*e)->ExceptionClear(e); }
    if (att) (*jvm)->DetachCurrentThread(jvm);
}

/* ---- decoding: the whole sample to interleaved s16, <= 2 channels, its own rate ---- */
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
static int decode(Sound *s, int fd, int64_t off, int64_t len) {
    FdIo f = { fd, off, len, 0 };
    if (f.len <= 0) f.len = lseek(fd, 0, SEEK_END) - off;
    AVFormatContext *fmt = avformat_alloc_context();
    AVIOContext *io = avio_alloc_context(av_malloc(65536), 65536, 0, &f, fdio_read, NULL, fdio_seek);
    AVCodecContext *dec = NULL; SwrContext *swr = NULL; AVPacket *pkt = av_packet_alloc(); AVFrame *fr = av_frame_alloc();
    const AVCodec *c = NULL; int rc = -1, si; size_t cap = 0;
    fmt->pb = io;
    if (avformat_open_input(&fmt, NULL, NULL, NULL) < 0) { fmt = NULL; goto out; }
    if (avformat_find_stream_info(fmt, NULL) < 0 || (si = av_find_best_stream(fmt, AVMEDIA_TYPE_AUDIO, -1, -1, &c, 0)) < 0 || !c) goto out;
    dec = avcodec_alloc_context3(c);
    avcodec_parameters_to_context(dec, fmt->streams[si]->codecpar);
    if (avcodec_open2(dec, c, NULL) < 0) goto out;
    s->rate = dec->sample_rate; s->channels = dec->ch_layout.nb_channels > 2 ? 2 : dec->ch_layout.nb_channels;
    AVChannelLayout ol; av_channel_layout_default(&ol, s->channels);
    if (swr_alloc_set_opts2(&swr, &ol, AV_SAMPLE_FMT_S16, s->rate, &dec->ch_layout, dec->sample_fmt, s->rate, 0, NULL) < 0 || swr_init(swr) < 0) goto out;
    for (int eof = 0; !eof;) {
        if (av_read_frame(fmt, pkt) < 0) { eof = 1; avcodec_send_packet(dec, NULL); }
        else if (pkt->stream_index != si || avcodec_send_packet(dec, pkt) < 0) { av_packet_unref(pkt); continue; }
        av_packet_unref(pkt);
        while (avcodec_receive_frame(dec, fr) == 0) {
            int n = swr_get_out_samples(swr, fr->nb_samples);
            if ((size_t)(s->frames + n) > cap) { cap = (s->frames + n) * 2; s->pcm = realloc(s->pcm, cap * 2 * s->channels); }
            uint8_t *o[1] = { (uint8_t *)(s->pcm + s->frames * s->channels) };
            int got = swr_convert(swr, o, n, (const uint8_t **)fr->extended_data, fr->nb_samples);
            if (got > 0) s->frames += got;
            av_frame_unref(fr);
        }
    }
    rc = s->frames > 0 && s->rate > 0 ? 0 : -1;
out:
    swr_free(&swr); avcodec_free_context(&dec); av_frame_free(&fr); av_packet_free(&pkt);
    if (fmt) avformat_close_input(&fmt);
    av_freep(&io->buffer); avio_context_free(&io);
    return rc;
}
typedef struct { Pool *p; Sound *s; int fd; int64_t off, len; } Load;
static void *load_run(void *u) {
    Load *l = u;
    int rc = decode(l->s, l->fd, l->off, l->len);
    close(l->fd);
    pthread_mutex_lock(&l->p->lock); l->s->ready = rc == 0; pthread_mutex_unlock(&l->p->lock);
    if (rc) LOG("soundpool: sample %d could not be decoded", l->s->id);
    post(l->p, SAMPLE_LOADED, l->s->id, rc == 0 ? 0 : 1);
    free(l);
    return NULL;
}

/* ---- playback: one thread and sound stream per playing voice ---- */
static void *voice_run(void *u) {
    Voice *v = u; Pool *p = v->pool; Sound *s = v->sound;
    int ch = s->channels, chunk = s->rate / 100;   /* 10 ms */
    Stream *st = st_open(0, s->rate, ch, 2, (uint32_t)(s->rate / 25) * 2 * ch, "SoundPool");
    int16_t *buf = malloc((size_t)chunk * 2 * ch);
    if (st) st_cork(st, 0);
    int corked = 0;
    for (;;) {
        pthread_mutex_lock(&p->lock);
        int quit = v->quit || !st, paused = v->paused || v->autopaused;
        float l = p->muted ? 0 : v->l, r = p->muted ? 0 : v->r, rate = v->rate;
        pthread_mutex_unlock(&p->lock);
        if (quit) break;
        if (paused != corked) { st_cork(st, paused); corked = paused; }
        if (paused) { usleep(10000); continue; }
        int n = 0, done = 0;
        for (; n < chunk; n++) {
            int64_t i = (int64_t)v->pos;
            if (i >= s->frames) {   /* end of the sample: loop or done */
                pthread_mutex_lock(&p->lock);
                if (v->loop != 0) { if (v->loop > 0) v->loop--; v->pos -= s->frames; i = (int64_t)v->pos; if (i < 0) i = 0, v->pos = 0; }
                else done = 1;
                pthread_mutex_unlock(&p->lock);
                if (done) break;
            }
            double fr = v->pos - i;
            for (int c = 0; c < ch; c++) {
                int a = s->pcm[i * ch + c], b = i + 1 < s->frames ? s->pcm[(i + 1) * ch + c] : a;
                float g = ch == 2 ? (c ? r : l) : (l + r) / 2;
                buf[n * ch + c] = (int16_t)((a + (b - a) * fr) * g);
            }
            v->pos += rate;
        }
        if (n) st_write(st, (uint8_t *)buf, (size_t)n * 2 * ch, 1);
        if (done) { st_drain(st); break; }
    }
    st_close(st); free(buf);
    pthread_mutex_lock(&p->lock); v->active = 0; pthread_mutex_unlock(&p->lock);
    return NULL;
}
static Voice *find_voice(Pool *p, int id) {
    for (int i = 0; i < p->max; i++) if (p->voices[i].active && p->voices[i].id == id) return &p->voices[i];
    return NULL;
}
static void voice_join(Voice *v) { if (v->thread) { pthread_join(v->thread, NULL); v->thread = 0; } }

/* ---- natives ---- */
static jint sp_setup(JNIEnv *e, jobject t, jint max, jobject attr, jstring pkg) {
    (void)attr; (void)pkg;
    if (max > MAX_STREAMS) { LOG("soundpool: requested %d streams, clamping to %d", max, MAX_STREAMS); max = MAX_STREAMS; }
    if (max < 1) max = 1;
    Pool *p = calloc(1, sizeof *p);
    pthread_mutex_init(&p->lock, NULL); p->max = max; p->next_sound = 1; p->next_stream = 1;
    p->weak = (*e)->NewWeakGlobalRef(e, t);
    (*e)->SetLongField(e, t, native_ctx, (jlong)(intptr_t)p);
    return 0;
}
static void sp_release(JNIEnv *e, jobject t) {
    Pool *p = POOL(e, t);
    if (!p) return;
    (*e)->SetLongField(e, t, native_ctx, 0);
    pthread_mutex_lock(&p->lock); for (int i = 0; i < p->max; i++) p->voices[i].quit = 1; pthread_mutex_unlock(&p->lock);
    for (int i = 0; i < p->max; i++) voice_join(&p->voices[i]);
    /* loads still running keep the pool: it is leaked then (rare; AOSP waits for its loader threads) */
    for (Sound *s = p->sounds, *n; s; s = n) { n = s->next; free(s->pcm); free(s); }
    (*e)->DeleteWeakGlobalRef(e, p->weak);
}
static jint sp_load(JNIEnv *e, jobject t, jobject jfd, jlong off, jlong len, jint prio) {
    (void)prio; Pool *p = POOL(e, t);
    if (!p || !jfd) return 0;
    static jfieldID fdf;
    if (!fdf) fdf = (*e)->GetFieldID(e, (*e)->FindClass(e, "java/io/FileDescriptor"), "descriptor", "I");
    int fd = fcntl((*e)->GetIntField(e, jfd, fdf), F_DUPFD_CLOEXEC, 0);
    if (fd < 0) return 0;
    Sound *s = calloc(1, sizeof *s);
    pthread_mutex_lock(&p->lock); s->id = p->next_sound++; s->next = p->sounds; p->sounds = s; pthread_mutex_unlock(&p->lock);
    Load *l = malloc(sizeof *l); *l = (Load){ p, s, fd, off, len };
    pthread_t th; pthread_attr_t a; pthread_attr_init(&a); pthread_attr_setdetachstate(&a, PTHREAD_CREATE_DETACHED);
    pthread_create(&th, &a, load_run, l); pthread_attr_destroy(&a);
    return s->id;
}
static jboolean sp_unload(JNIEnv *e, jobject t, jint id) {
    Pool *p = POOL(e, t);
    if (!p) return JNI_FALSE;
    pthread_mutex_lock(&p->lock);
    Sound **pp = &p->sounds;
    while (*pp && (*pp)->id != id) pp = &(*pp)->next;
    Sound *s = *pp;
    if (s && s->ready) {   /* streams playing it stop (AOSP: stop + release of their tracks) */
        for (int i = 0; i < p->max; i++) if (p->voices[i].active && p->voices[i].sound == s) p->voices[i].quit = 1;
        *pp = s->next;
    } else s = NULL;
    pthread_mutex_unlock(&p->lock);
    if (!s) return JNI_FALSE;
    for (int i = 0; i < p->max; i++) if (p->voices[i].sound == s) { voice_join(&p->voices[i]); p->voices[i].sound = NULL; }
    free(s->pcm); free(s);
    return JNI_TRUE;
}
static jint play_locked(Pool *p, jint id, jfloat l, jfloat r, jint prio, jint loop, jfloat rate);
static jint sp_play(JNIEnv *e, jobject t, jint id, jfloat l, jfloat r, jint prio, jint loop, jfloat rate, jint piid) {
    (void)piid; Pool *p = POOL(e, t);
    if (!p) return 0;
    if (l < 0 || l > 1 || r < 0 || r > 1) l = r = 1;
    if (rate < 0.125f) rate = 0.125f; else if (rate > 8) rate = 8;
    if (loop < -1) loop = -1;
    pthread_mutex_lock(&p->lock);
    Sound *s = p->sounds;
    while (s && s->id != id) s = s->next;
    if (!s || !s->ready) { pthread_mutex_unlock(&p->lock); LOG("soundpool: soundID %d not READY", id); return 0; }
    Voice *v = NULL;
    for (int i = 0; i < p->max && !v; i++) if (!p->voices[i].active) v = &p->voices[i];
    if (!v)   /* all busy: the lowest priority, then the oldest, if not above the new one's */
        for (int i = 0; i < p->max; i++) {
            Voice *c = &p->voices[i];
            if (!v || c->prio < v->prio || (c->prio == v->prio && c->start_seq < v->start_seq)) v = c;
        }
    if (v->active && v->prio > prio) { pthread_mutex_unlock(&p->lock); return 0; }
    v->quit = 1;
    pthread_mutex_unlock(&p->lock);
    voice_join(v);
    pthread_mutex_lock(&p->lock);
    int sid = p->next_stream++;
    if (p->next_stream <= 0) p->next_stream = 1;
    *v = (Voice){ .pool = p, .id = sid, .prio = prio, .loop = loop, .sound = s, .l = l, .r = r, .rate = rate,
                  .active = 1, .start_seq = p->seq++ };
    int ok = pthread_create(&v->thread, NULL, voice_run, v) == 0;
    if (!ok) { v->active = 0; v->thread = 0; }
    pthread_mutex_unlock(&p->lock);
    return ok ? sid : 0;
}
#define ON_VOICE(name, body) static void name(JNIEnv *e, jobject t, jint id) { Pool *p = POOL(e, t); if (!p) return; \
    pthread_mutex_lock(&p->lock); Voice *v = find_voice(p, id); if (v) { body; } pthread_mutex_unlock(&p->lock); }
ON_VOICE(sp_pause, v->paused = 1)
ON_VOICE(sp_resume, v->paused = 0)
ON_VOICE(sp_stop, v->quit = 1)
static void sp_auto_pause(JNIEnv *e, jobject t) {
    Pool *p = POOL(e, t); if (!p) return;
    pthread_mutex_lock(&p->lock);
    for (int i = 0; i < p->max; i++) if (p->voices[i].active && !p->voices[i].paused) p->voices[i].autopaused = 1;
    pthread_mutex_unlock(&p->lock);
}
static void sp_auto_resume(JNIEnv *e, jobject t) {
    Pool *p = POOL(e, t); if (!p) return;
    pthread_mutex_lock(&p->lock); for (int i = 0; i < p->max; i++) p->voices[i].autopaused = 0; pthread_mutex_unlock(&p->lock);
}
static void sp_mute(JNIEnv *e, jobject t, jboolean m) {
    Pool *p = POOL(e, t); if (!p) return;
    pthread_mutex_lock(&p->lock); p->muted = m; pthread_mutex_unlock(&p->lock);
}
static void sp_volume(JNIEnv *e, jobject t, jint id, jfloat l, jfloat r) {
    Pool *p = POOL(e, t); if (!p) return;
    if (l < 0 || l > 1 || r < 0 || r > 1) l = r = 1;
    pthread_mutex_lock(&p->lock); Voice *v = find_voice(p, id); if (v) { v->l = l; v->r = r; } pthread_mutex_unlock(&p->lock);
}
static void sp_priority(JNIEnv *e, jobject t, jint id, jint prio) {
    Pool *p = POOL(e, t); if (!p) return;
    pthread_mutex_lock(&p->lock); Voice *v = find_voice(p, id); if (v) v->prio = prio; pthread_mutex_unlock(&p->lock);
}
static void sp_loop(JNIEnv *e, jobject t, jint id, jint loop) {
    Pool *p = POOL(e, t); if (!p) return;
    if (loop < -1) loop = -1;
    pthread_mutex_lock(&p->lock); Voice *v = find_voice(p, id); if (v) v->loop = loop; pthread_mutex_unlock(&p->lock);
}
static void sp_rate(JNIEnv *e, jobject t, jint id, jfloat rate) {
    Pool *p = POOL(e, t); if (!p) return;
    if (rate < 0.125f) rate = 0.125f; else if (rate > 8) rate = 8;
    pthread_mutex_lock(&p->lock); Voice *v = find_voice(p, id); if (v) v->rate = rate; pthread_mutex_unlock(&p->lock);
}
static const JNINativeMethod methods[] = {
    {"_load", "(Ljava/io/FileDescriptor;JJI)I", sp_load},
    {"unload", "(I)Z", sp_unload},
    {"_play", "(IFFIIFI)I", sp_play},
    {"pause", "(I)V", sp_pause},
    {"resume", "(I)V", sp_resume},
    {"autoPause", "()V", sp_auto_pause},
    {"autoResume", "()V", sp_auto_resume},
    {"stop", "(I)V", sp_stop},
    {"_setVolume", "(IFF)V", sp_volume},
    {"_mute", "(Z)V", sp_mute},
    {"setPriority", "(II)V", sp_priority},
    {"setLoop", "(II)V", sp_loop},
    {"setRate", "(IF)V", sp_rate},
    {"native_setup", "(ILjava/lang/Object;Ljava/lang/String;)I", sp_setup},
    {"native_release", "()V", sp_release},
};
JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *r) {
    (void)r; jvm = vm; JNIEnv *e;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) return -1;
    jclass c = (*e)->FindClass(e, "android/media/SoundPool");
    if (!c) return -1;
    native_ctx = (*e)->GetFieldID(e, c, "mNativeContext", "J");
    post_event = (*e)->GetMethodID(e, c, "postEventFromNative", "(IIILjava/lang/Object;)V");
    if (!native_ctx || !post_event || (*e)->RegisterNatives(e, c, methods, sizeof methods / sizeof *methods) != 0) return -1;
    return JNI_VERSION_1_6;
}
