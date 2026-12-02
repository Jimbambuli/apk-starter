/*
 * android.media.MediaPlayer's natives (unchanged framework class): FFmpeg as demuxer and audio decoder (the codec layer of
 * Weg C), sound as AudioTrack's (audio_jni.c). Its picture goes through libwegc_media (VideoSink: codec component + Surface
 * renderer, clocked by the audio position, or by the wall clock for files without sound). Loaded when the app first uses
 * MediaPlayer (audio_sys.c).
 * Not built: MediaDataSource, subtitles/timed text.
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
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libswresample/swresample.h>
#include <libavutil/opt.h>
#include <dlfcn.h>

static JavaVM *jvm;

#include "audio_sys.h"
#include "audio_stream.h"
#include "audio_params.h"

static void set_long(JNIEnv *e, jobject o, const char *f, jlong v) {
    jclass c = (*e)->GetObjectClass(e, o);
    (*e)->SetLongField(e, o, (*e)->GetFieldID(e, c, f, "J"), v);
}
static jlong get_long(JNIEnv *e, jobject o, const char *f) {
    jclass c = (*e)->GetObjectClass(e, o);
    return (*e)->GetLongField(e, o, (*e)->GetFieldID(e, c, f, "J"));
}
static jboolean at_set_device(JNIEnv *e, jobject t, jint id) { (void)e; (void)t; (void)id; return JNI_FALSE; }
static jintArray routed(JNIEnv *e, jobject t) { (void)t; return (*e)->NewIntArray(e, 0); }
static void nop_i(JNIEnv *e, jobject t, jint i) { (void)e; (void)t; (void)i; }
static jobject null_obj(JNIEnv *e, jobject t) { (void)e; (void)t; return NULL; }

/* ================= MediaPlayer (FFmpeg demuxer and audio decoder; picture: libwegc_media) ================= */
enum { MEDIA_PREPARED = 1, MEDIA_PLAYBACK_COMPLETE = 2, MEDIA_SEEK_COMPLETE = 4, MEDIA_SET_VIDEO_SIZE = 5, MEDIA_ERROR = 100,
       MEDIA_INFO = 200, MEDIA_INFO_VIDEO_RENDERING_START = 3 };
/* video sink of libwegc_media (media.h), looked up when a player gets a Surface */
static struct {
    void *(*window)(JNIEnv *, jobject); void (*unref)(void *);
    void *(*open)(void *, const AVCodecParameters *, AVRational, int64_t (*)(void *), void *);
    int (*packet)(void *, AVPacket *); void (*flush)(void *); void (*close)(void *); int (*frames)(void *);
} vsink;
static int vsink_load(void) {
    if (vsink.open) return 0;
    void *h = dlopen("libwegc_media.so", RTLD_NOW | RTLD_NOLOAD);
    if (!h) { LOG("MediaPlayer: no libwegc_media, no picture"); return -1; }
    vsink.window = dlsym(h, "surface_window"); vsink.unref = dlsym(h, "window_unref");
    vsink.packet = dlsym(h, "vs_packet"); vsink.flush = dlsym(h, "vs_flush"); vsink.close = dlsym(h, "vs_close");
    vsink.frames = dlsym(h, "vs_frames");
    vsink.open = dlsym(h, "vs_open");
    return vsink.open ? 0 : -1;
}
typedef struct {
    jobject weak; pthread_mutex_t lock; pthread_cond_t cond;
    int fd; int64_t off, len; char *url;
    AVFormatContext *fmt; AVIOContext *io; AVCodecContext *dec; SwrContext *swr; int stream;
    Stream *st; int rate, channels; int64_t duration_ms, seek_ms;
    int prepared, playing, paused, looping, quit, completed, session; float vol_l, vol_r;
    void *anw, *vs; int vstream, vw, vh, vstarted; int64_t wall_base_us, wall_t0;   /* picture; clock without sound */
    pthread_t thread; int thread_on;
    Shapers shapers; Speed speed; int64_t base_us, pos0;   /* the clock: media time at the stream position pos0 */
} Player;
static jclass mp_class, d_class; static jmethodID mp_post;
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
static int64_t mono_us(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000LL + t.tv_nsec / 1000; }
/* media time (us): played audio frames, or the wall clock while playing for files without sound */
static int64_t mp_clock(void *u) {
    Player *p = u;
    if (p->st) return p->base_us + (int64_t)((st_position(p->st) - p->pos0) * 1000000.0 / p->rate * p->speed.speed);
    return p->wall_base_us + (p->playing && !p->completed ? (int64_t)((mono_us() - p->wall_t0) * p->speed.speed) : 0);
}
static void mp_at(Player *p, int64_t us) { p->base_us = p->wall_base_us = us; p->pos0 = 0; p->wall_t0 = mono_us(); }   /* after a flush */
static void mp_video_open(Player *p) {
    if (p->vs || !p->anw || p->vstream < 0 || !p->fmt || vsink_load() < 0) return;
    AVStream *s = p->fmt->streams[p->vstream];
    p->vs = vsink.open(p->anw, s->codecpar, s->time_base, mp_clock, p);
}
static void mp_close(Player *p) {
    if (p->vs) { vsink.close(p->vs); p->vs = NULL; }
    if (p->st) { shaper_stream(&p->shapers, NULL); st_close(p->st); p->st = NULL; }
    speed_flush(&p->speed);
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
    p->vstream = av_find_best_stream(p->fmt, AVMEDIA_TYPE_VIDEO, -1, -1, NULL, 0);
    if (p->vstream >= 0) { p->vw = p->fmt->streams[p->vstream]->codecpar->width; p->vh = p->fmt->streams[p->vstream]->codecpar->height; }
    else p->vw = p->vh = 0;
    p->duration_ms = p->fmt->duration > 0 ? p->fmt->duration / 1000 : 0;
    mp_at(p, 0); p->vstarted = 0;
    p->stream = av_find_best_stream(p->fmt, AVMEDIA_TYPE_AUDIO, -1, -1, &c, 0);
    if (p->stream < 0 || !c) {   /* no sound: a picture-only file still plays */
        if (p->vstream < 0) return -1;
        p->stream = -1; p->prepared = 1; mp_video_open(p);
        return 0;
    }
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
    shaper_stream(&p->shapers, p->st);
    p->prepared = 1;
    mp_video_open(p);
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
            if (p->dec) avcodec_flush_buffers(p->dec);
            if (p->st) st_flush(p->st);
            speed_flush(&p->speed);
            if (p->vs) vsink.flush(p->vs);
            mp_at(p, seek * 1000); p->completed = 0;
            mp_event(p, MEDIA_SEEK_COMPLETE, 0, 0);
            continue;
        }
        int r = av_read_frame(p->fmt, pkt);
        if (r < 0) {   /* end of stream */
            if (p->vs) vsink.packet(p->vs, NULL);
            if (p->dec) {
                avcodec_send_packet(p->dec, NULL);
                while (avcodec_receive_frame(p->dec, fr) == 0) av_frame_unref(fr);
                speed_drain(p->st, &p->speed);
                st_drain(p->st);
            } else while (!p->quit && p->seek_ms < 0 && mp_clock(p) < p->duration_ms * 1000) usleep(10000);   /* picture only */
            if (p->looping) {
                av_seek_frame(p->fmt, -1, 0, AVSEEK_FLAG_BACKWARD);
                if (p->dec) avcodec_flush_buffers(p->dec);
                if (p->st) st_flush(p->st);
                speed_flush(&p->speed);
                if (p->vs) vsink.flush(p->vs);
                mp_at(p, 0); continue;
            }
            pthread_mutex_lock(&p->lock); p->completed = 1; p->playing = 0; pthread_mutex_unlock(&p->lock);
            shaper_playing(&p->shapers, 0);
            if (p->st) st_cork(p->st, 1);
            mp_event(p, MEDIA_PLAYBACK_COMPLETE, 0, 0);
            continue;
        }
        if (pkt->stream_index == p->vstream && p->vs) {
            vsink.packet(p->vs, pkt);
            if (!p->vstarted && vsink.frames(p->vs) > 0) { p->vstarted = 1; mp_event(p, MEDIA_INFO, MEDIA_INFO_VIDEO_RENDERING_START, 0); }
        } else if (pkt->stream_index == p->stream && avcodec_send_packet(p->dec, pkt) == 0)
            while (avcodec_receive_frame(p->dec, fr) == 0) {
                int n = swr_get_out_samples(p->swr, fr->nb_samples);
                int need = n * 2 * p->channels;
                if (need > out_cap) { out = realloc(out, need); out_cap = need; }
                uint8_t *o[1] = { out };
                int got = swr_convert(p->swr, o, n, (const uint8_t **)fr->extended_data, fr->nb_samples);
                if (got > 0) speed_write(p->st, &p->speed, out, (size_t)got * 2 * p->channels, 1);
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
    if (p->vs) vsink.flush(p->vs);   /* a blocked vs_packet returns */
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
    p->weak = (*e)->NewGlobalRef(e, weak); p->fd = -1; p->seek_ms = -1; p->vol_l = p->vol_r = 1; p->speed = SPEED_DEFAULT; p->session = session_id();
    pthread_mutex_init(&p->lock, NULL); pthread_cond_init(&p->cond, NULL);
    set_long(e, t, "mNativeContext", (jlong)(intptr_t)p);
}
static void mp_reset_source(Player *p) {
    mp_stop_thread(p); mp_close(p);
    p->vw = p->vh = 0;
    if (p->fd >= 0) close(p->fd);
    p->fd = -1; free(p->url); p->url = NULL; p->playing = p->paused = p->completed = 0; p->speed = SPEED_DEFAULT;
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
    if (p->vstream >= 0) mp_event(p, MEDIA_SET_VIDEO_SIZE, p->vw, p->vh);
    mp_event(p, MEDIA_PREPARED, 0, 0);
    return 0;
}
static void *mp_prepare_async(void *u) {
    Player *p = u;
    if (mp_open(p) < 0) { mp_close(p); mp_event(p, MEDIA_ERROR, 1 /* MEDIA_ERROR_UNKNOWN */, -1004 /* ERROR_IO */); detach(); return NULL; }
    pthread_create(&p->thread, NULL, mp_run, p); p->thread_on = 1;
    if (p->vstream >= 0) mp_event(p, MEDIA_SET_VIDEO_SIZE, p->vw, p->vh);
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
    p->playing = 1; p->paused = 0; p->wall_t0 = mono_us(); pthread_cond_broadcast(&p->cond); pthread_mutex_unlock(&p->lock);
    shaper_playing(&p->shapers, 1);
    if (p->st) st_cork(p->st, 0);
}
static void mp_pause(JNIEnv *e, jobject t) {
    Player *p = PLAYER(e, t); if (!p || !p->prepared) return;
    pthread_mutex_lock(&p->lock); p->wall_base_us = mp_clock(p); p->paused |= p->playing; p->playing = 0; pthread_mutex_unlock(&p->lock);
    shaper_playing(&p->shapers, 0);
    if (p->st) st_cork(p->st, 1);
}
static void mp_stop(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); if (p) { mp_stop_thread(p); mp_close(p); p->playing = p->completed = 0; } }
static jboolean mp_is_playing(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); return p && p->playing; }
static jint mp_position(JNIEnv *e, jobject t) {
    Player *p = PLAYER(e, t); if (!p || !p->prepared) return 0;
    if (p->completed) return (jint)p->duration_ms;
    return (jint)(mp_clock(p) / 1000);
}
static jint mp_duration(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); return p && p->prepared ? (jint)p->duration_ms : -1; }
static void mp_seek(JNIEnv *e, jobject t, jlong ms, jint mode) {
    (void)mode; Player *p = PLAYER(e, t); if (!p || !p->prepared) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    pthread_mutex_lock(&p->lock); p->seek_ms = ms < 0 ? 0 : ms; pthread_cond_broadcast(&p->cond); pthread_mutex_unlock(&p->lock);
}
static void mp_release(JNIEnv *e, jobject t) {
    Player *p = PLAYER(e, t); if (!p) return;
    set_long(e, t, "mNativeContext", 0);
    mp_reset_source(p);
    shaper_free(&p->shapers);
    if (p->anw) vsink.unref(p->anw);
    (*e)->DeleteGlobalRef(e, p->weak); free(p);
}
static void mp_reset(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); if (p) mp_reset_source(p); }
static void mp_set_looping(JNIEnv *e, jobject t, jboolean l) { Player *p = PLAYER(e, t); if (p) p->looping = l; }
static jboolean mp_is_looping(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); return p && p->looping; }
static void mp_volume(JNIEnv *e, jobject t, jfloat l, jfloat r) { Player *p = PLAYER(e, t); if (p) { p->vol_l = l; p->vol_r = r; if (p->st) st_volume(p->st, l, r); } }
static jint mp_shaper(JNIEnv *e, jobject t, jobject config, jobject op) {
    Player *p = PLAYER(e, t); return p ? shaper_apply(e, &p->shapers, p->st, p->playing, config, op) : -38;   /* INVALID_OPERATION */
}
static jobject mp_shaper_state(JNIEnv *e, jobject t, jint id) { Player *p = PLAYER(e, t); return p ? shaper_state(e, &p->shapers, id) : NULL; }
static jobject mp_get_params(JNIEnv *e, jobject t) {
    Player *p = PLAYER(e, t);
    if (!p || !p->prepared) { throw(e, "java/lang/IllegalStateException", NULL); return NULL; }
    Speed s = p->speed;
    if (p->paused) s.speed = 0;   /* as NuPlayer */
    return speed_to(e, &s);
}
/* NuPlayerDriver::setPlaybackSettings: 0 pauses, any other speed starts */
static void mp_set_params(JNIEnv *e, jobject t, jobject params) {
    Player *p = PLAYER(e, t);
    if (!p || !p->prepared) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    Speed s = p->speed;
    const int32_t ok = speed_from(e, &s, params);
    if (s.speed == 0 && s.pitch >= 0.25f && s.pitch <= 4.0f) { if (p->playing) mp_pause(e, t); return; }
    if (!ok) { throw(e, "java/lang/IllegalArgumentException", NULL); return; }
    pthread_mutex_lock(&p->lock);
    const int64_t now = mp_clock(p);
    p->base_us = p->wall_base_us = now; p->wall_t0 = mono_us(); if (p->st) p->pos0 = st_position(p->st);
    p->speed.speed = s.speed; p->speed.pitch = s.pitch; p->speed.stretch = s.stretch; p->speed.fallback = s.fallback;
    pthread_mutex_unlock(&p->lock);
    if (!p->playing) mp_start(e, t);
}
static jobject mp_get_sync(JNIEnv *e, jobject t) {   /* on the sound, as it is */
    (void)t;
    jclass c = (*e)->FindClass(e, "android/media/SyncParams");
    jobject o = (*e)->NewObject(e, c, (*e)->GetMethodID(e, c, "<init>", "()V"));
    return (*e)->CallObjectMethod(e, o, (*e)->GetMethodID(e, c, "allowDefaults", "()Landroid/media/SyncParams;"));
}
static void mp_set_sync(JNIEnv *e, jobject t, jobject s) { (void)e; (void)t; (void)s; }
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
/* setDisplay/setSurface: the picture goes to this Surface from now on (null: no picture) */
static void mp_surface(JNIEnv *e, jobject t, jobject s) {
    Player *p = PLAYER(e, t); if (!p) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    if (!s && !vsink.open) return;   /* never had one */
    /* libwegc_media, if nothing loaded it yet */
    (*e)->CallStaticVoidMethod(e, d_class, (*e)->GetStaticMethodID(e, d_class, "load", "(Ljava/lang/String;)V"), (*e)->NewStringUTF(e, "wegc_media"));
    if ((*e)->ExceptionCheck(e)) return;
    if (vsink_load() < 0) return;
    void *w = s ? vsink.window(e, s) : NULL;
    if (p->vs && p->thread_on) {   /* while playing: the decoder thread must not feed the old sink */
        int playing = p->playing; mp_stop_thread(p);
        vsink.close(p->vs); p->vs = NULL;
        if (p->anw) vsink.unref(p->anw);
        p->anw = w; mp_video_open(p);
        pthread_create(&p->thread, NULL, mp_run, p); p->thread_on = 1;
        if (playing) { pthread_mutex_lock(&p->lock); p->playing = 1; pthread_cond_broadcast(&p->cond); pthread_mutex_unlock(&p->lock); }
        return;
    }
    if (p->vs) { vsink.close(p->vs); p->vs = NULL; }
    if (p->anw) vsink.unref(p->anw);
    p->anw = w;
    if (p->prepared) mp_video_open(p);
}
static jint mp_video_w(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); return p ? p->vw : 0; }
static jint mp_video_h(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); return p ? p->vh : 0; }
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
    {"getVideoWidth", "()I", mp_video_w}, {"getVideoHeight", "()I", mp_video_h},
    {"native_getMetrics", "()Landroid/os/PersistableBundle;", null_obj},
    {"_seekTo", "(JI)V", mp_seek}, {"_notifyAt", "(J)V", mp_notify_at}, {"isPlaying", "()Z", mp_is_playing},
    {"getCurrentPosition", "()I", mp_position}, {"getDuration", "()I", mp_duration},
    {"_setAudioStreamType", "(I)V", mp_stream_type}, {"_getAudioStreamType", "()I", mp_get_stream_type},
    {"setParameter", "(ILandroid/os/Parcel;)Z", mp_set_param},
    {"native_applyVolumeShaper", "(Landroid/media/VolumeShaper$Configuration;Landroid/media/VolumeShaper$Operation;)I", mp_shaper},
    {"native_getVolumeShaperState", "(I)Landroid/media/VolumeShaper$State;", mp_shaper_state},
    {"getPlaybackParams", "()Landroid/media/PlaybackParams;", mp_get_params}, {"setPlaybackParams", "(Landroid/media/PlaybackParams;)V", mp_set_params},
    {"getSyncParams", "()Landroid/media/SyncParams;", mp_get_sync}, {"setSyncParams", "(Landroid/media/SyncParams;)V", mp_set_sync},
    {"setLooping", "(Z)V", mp_set_looping}, {"isLooping", "()Z", mp_is_looping}, {"_setVolume", "(FF)V", mp_volume},
    {"native_invoke", "(Landroid/os/Parcel;Landroid/os/Parcel;)I", mp_invoke},
    {"native_setMetadataFilter", "(Landroid/os/Parcel;)I", mp_zero_p}, {"native_getMetadata", "(ZZLandroid/os/Parcel;)Z", mp_metadata},
    {"getAudioSessionId", "()I", mp_session}, {"native_setAudioSessionId", "(I)V", mp_set_session},
    {"_setAuxEffectSendLevel", "(F)V", mp_aux}, {"attachAuxEffect", "(I)V", nop_i},
    {"native_pullBatteryData", "(Landroid/os/Parcel;)I", mp_zero_p}, {"setNextMediaPlayer", "(Landroid/media/MediaPlayer;)V", mp_next},
    {"native_setOutputDevice", "(I)Z", at_set_device}, {"native_getRoutedDeviceIds", "()[I", routed},
    {"native_enableDeviceCallback", "(Z)V", mp_dev_cb},
};

static void reg(JNIEnv *e, const char *cls, const JNINativeMethod *m, int n) {
    jclass c = (*e)->FindClass(e, cls);
    if (!c) { (*e)->ExceptionClear(e); LOG("no class %s", cls); return; }
    for (int i = 0; i < n; i++)   /* one by one: a method missing in this framework version does not stop the rest */
        if ((*e)->RegisterNatives(e, c, &m[i], 1) != 0) { (*e)->ExceptionClear(e); LOG("%s.%s%s not registered", cls, m[i].name, m[i].signature); }
}JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *r) {
    (void)r; jvm = vm; JNIEnv *e;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) return -1;
    d_class = (*e)->NewGlobalRef(e, (*e)->FindClass(e, "probe/D"));
    reg(e, "android/media/MediaPlayer", player_methods, sizeof player_methods / sizeof *player_methods);
    return JNI_VERSION_1_6;
}
