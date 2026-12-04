/*
 * android.media.MediaPlayer's natives (unchanged framework class): FFmpeg as demuxer and audio decoder (the codec layer of
 * Weg C), sound as AudioTrack's (audio_jni.c). Its picture goes through libwegc_media (VideoSink: codec component + Surface
 * renderer, clocked by the audio position, or by the wall clock for files without sound). Loaded when the app first uses
 * MediaPlayer (audio_sys.c).
 * Not built: subtitles/timed text.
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
#include <libavutil/display.h>
#include <libavutil/opt.h>
#include <dlfcn.h>
#include <math.h>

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
    jobject mds; jbyteArray mds_buf; int64_t mds_size; int mds_err;   /* setDataSource(MediaDataSource) */
    AVFormatContext *fmt; AVIOContext *io; AVCodecContext *dec; SwrContext *swr; int stream;
    Stream *st; int rate, channels; int64_t duration_ms, seek_ms;
    int prepared, playing, paused, looping, quit, completed, session; float vol_l, vol_r;
    void *anw, *vs; int vstream, vw, vh, vstarted; int64_t wall_base_us, wall_t0;   /* picture; clock without sound */
    pthread_t thread; int thread_on;
    Shapers shapers; Speed speed; int64_t base_us, pos0;   /* the clock: media time at the stream position pos0 */
    int64_t play_us, play_t0;   /* time spent playing (metrics), since play_t0 while it plays */
    jobject next;               /* setNextMediaPlayer: started when this one completes */
    uint32_t device;            /* setPreferredDevice: the server's sink index, PA_INVALID_INDEX: none (the default sink) */
} Player;
static jclass mp_class, d_class; static jmethodID mp_post;
#define PLAYER(e, t) ((Player *)(intptr_t)get_long(e, t, "mNativeContext"))

static __thread int attached_here;   /* our own threads attach on their first event and detach before they end */
static JNIEnv *env(void) {
    JNIEnv *e;
    if ((*jvm)->GetEnv(jvm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) {
        JavaVMAttachArgs a = { JNI_VERSION_1_6, "MediaPlayer", NULL };
        (*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&e, &a); attached_here = 1;
    }
    return e;
}
static void mp_event(Player *p, int what, int a1, int a2) {
    JNIEnv *e = env();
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
/* setDataSource(MediaDataSource) as JMediaDataSource (android_media_MediaDataSource.cpp): readAt into one buffer of
 * kBufferSize, -1 is the end, any other negative count, more than asked or an exception an error that stays; getSize once,
 * below 0 unknown */
enum { MDS_BUFFER = 64 * 1024 };
static jmethodID mds_read_at, mds_get_size, mds_close;
static int mds_failed(JNIEnv *e, Player *p) {
    if (!(*e)->ExceptionCheck(e)) return 0;
    (*e)->ExceptionDescribe(e); (*e)->ExceptionClear(e); p->mds_err = 1;
    return 1;
}
typedef struct { Player *p; int64_t pos; } MdsIo;
static int mds_read(void *u, uint8_t *b, int n) {
    MdsIo *m = u; Player *p = m->p;
    if (p->mds_err) return AVERROR(EIO);
    if (n > MDS_BUFFER) n = MDS_BUFFER;
    JNIEnv *e = env();
    jint r = (*e)->CallIntMethod(e, p->mds, mds_read_at, (jlong)m->pos, p->mds_buf, 0, n);
    if (mds_failed(e, p)) return AVERROR(EIO);
    if (r == -1 || r == 0) return AVERROR_EOF;
    if (r < 0 || r > n) { p->mds_err = 1; return AVERROR(EIO); }
    (*e)->GetByteArrayRegion(e, p->mds_buf, 0, r, (jbyte *)b);
    m->pos += r; return r;
}
static int64_t mds_seek(void *u, int64_t o, int whence) {
    MdsIo *m = u;
    if (whence == AVSEEK_SIZE) return m->p->mds_size;
    whence &= ~AVSEEK_FORCE;
    int64_t n = whence == SEEK_SET ? o : whence == SEEK_CUR ? m->pos + o : whence == SEEK_END && m->p->mds_size >= 0 ? m->p->mds_size + o : -1;
    if (n < 0) return -1;
    m->pos = n; return n;
}
static int64_t mono_us(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000LL + t.tv_nsec / 1000; }
/* media time (us): played audio frames, or the wall clock while playing for files without sound */
static int64_t mp_clock(void *u) {
    Player *p = u;
    if (p->st) return p->base_us + (int64_t)((st_position(p->st) - p->pos0) * 1000000.0 / p->rate * p->speed.speed);
    return p->wall_base_us + (p->playing && !p->completed ? (int64_t)((mono_us() - p->wall_t0) * p->speed.speed) : 0);
}
static void mp_at(Player *p, int64_t us) { p->base_us = p->wall_base_us = us; p->pos0 = 0; p->wall_t0 = mono_us(); }   /* after a flush */
/* routing (AudioRouting of MediaPlayer): the stream moves to the preferred device's sink, the routed device is the port
 * (libwegc_audio's ports, wegc_audiosys_*) of the sink it plays on; as audio_jni.c for AudioTrack */
static void mp_moved(pa_context *c, int ok, void *u) { (void)c; (void)ok; *(int *)u = 1; pa_threaded_mainloop_signal(ml, 0); }
static void mp_move(Player *p) {
    if (!p->st || p->st->nul || p->device == PA_INVALID_INDEX) return;
    int done = 0;
    pa_threaded_mainloop_lock(ml);
    wait_op(pa_context_move_sink_input_by_index(ctx, pa_stream_get_index(p->st->s), p->device, mp_moved, &done), &done);
    pa_threaded_mainloop_unlock(ml);
}
static jboolean mp_set_device(JNIEnv *e, jobject t, jint id) {
    Player *p = PLAYER(e, t); uint32_t index;
    if (!p) return JNI_FALSE;
    if (!wegc_audiosys_index_of(e, 1, id, &index)) return JNI_TRUE;   /* unknown: stays where it is (AudioTrack::setOutputDevice) */
    pthread_mutex_lock(&p->lock); p->device = index; mp_move(p); pthread_mutex_unlock(&p->lock);
    return JNI_TRUE;
}
static jintArray mp_routed(JNIEnv *e, jobject t) {
    Player *p = PLAYER(e, t); uint32_t index = PA_INVALID_INDEX; jint id = 0;
    if (p) {
        pthread_mutex_lock(&p->lock);
        if (p->st && !p->st->nul) { pa_threaded_mainloop_lock(ml); index = pa_stream_get_device_index(p->st->s); pa_threaded_mainloop_unlock(ml); }
        pthread_mutex_unlock(&p->lock);
    }
    if (index != PA_INVALID_INDEX) id = wegc_audiosys_port_of(e, 1, index);
    jintArray a = (*e)->NewIntArray(e, id ? 1 : 0);
    if (id) (*e)->SetIntArrayRegion(e, a, 0, 1, &id);
    return a;
}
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
    if (p->mds) {
        JNIEnv *e = env();
        p->mds_size = (*e)->CallLongMethod(e, p->mds, mds_get_size);
        if (mds_failed(e, p)) return -1;
        if (p->mds_size < 0) p->mds_size = -1;
        MdsIo *m = av_mallocz(sizeof *m); m->p = p;
        p->io = avio_alloc_context(av_malloc(MDS_BUFFER), MDS_BUFFER, 0, m, mds_read, NULL, mds_seek);
        p->fmt->pb = p->io;
    } else if (p->fd >= 0) {
        FdIo *f = av_mallocz(sizeof *f); f->fd = p->fd; f->off = p->off; f->len = p->len;
        /* no more than the file has (FileSource): setDataSource(FileDescriptor) passes 0x7ffffffffffffff for "all of it" */
        const off_t end = lseek(p->fd, 0, SEEK_END);
        if (f->len <= 0 || (end >= f->off && f->len > end - f->off)) f->len = end - f->off;
        p->io = avio_alloc_context(av_malloc(65536), 65536, 0, f, fdio_read, NULL, fdio_seek);
        p->fmt->pb = p->io;
    }
    if (avformat_open_input(&p->fmt, p->fd >= 0 || p->mds ? NULL : p->url, NULL, NULL) < 0) { p->fmt = NULL; return -1; }
    if (avformat_find_stream_info(p->fmt, NULL) < 0) return -1;
    const AVCodec *c = NULL;
    p->vstream = av_find_best_stream(p->fmt, AVMEDIA_TYPE_VIDEO, -1, -1, NULL, 0);
    if (p->vstream >= 0) {
        const AVCodecParameters *v = p->fmt->streams[p->vstream]->codecpar;
        p->vw = v->width; p->vh = v->height;
        /* the size as shown: turned by a quarter, width and height change places (NuPlayer::updateVideoSize) */
        const AVPacketSideData *m = av_packet_side_data_get(v->coded_side_data, v->nb_coded_side_data, AV_PKT_DATA_DISPLAYMATRIX);
        if (m && m->size >= 9 * sizeof(int32_t) && ((int)lrint(fabs(av_display_rotation_get((const int32_t *)m->data))) % 180) == 90) {
            const int w = p->vw; p->vw = p->vh; p->vh = w;
        }
    } else p->vw = p->vh = 0;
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
    p->st->session = p->session;
    if (p->vol_l != 1 || p->vol_r != 1) st_volume(p->st, p->vol_l, p->vol_r);
    mp_move(p);
    shaper_stream(&p->shapers, p->st);
    p->prepared = 1;
    mp_video_open(p);
    return 0;
}
static void play_off(Player *p) { if (p->play_t0) { p->play_us += mono_us() - p->play_t0; p->play_t0 = 0; } }
static void player_start(Player *p);
/* the next player (setNextMediaPlayer) starts as this one completes (MediaPlayerService::Client::notify) */
static void start_next(Player *p) {
    if (!p->next) return;
    JNIEnv *e = env();
    Player *n = (Player *)(intptr_t)get_long(e, p->next, "mNativeContext");
    if (!n || !n->prepared || n->playing) return;
    player_start(n);
    mp_event(n, MEDIA_INFO, 2 /* MEDIA_INFO_STARTED_AS_NEXT */, 0);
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
        if (r < 0 && p->mds_err) {   /* the MediaDataSource failed: NuPlayer reports the source's ERROR_IO and stops */
            pthread_mutex_lock(&p->lock); p->playing = 0; play_off(p); pthread_mutex_unlock(&p->lock);
            if (p->st) st_cork(p->st, 1);
            mp_event(p, MEDIA_ERROR, 1 /* MEDIA_ERROR_UNKNOWN */, -1004 /* ERROR_IO */);
            continue;
        }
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
            pthread_mutex_lock(&p->lock); p->completed = 1; p->playing = 0; play_off(p); pthread_mutex_unlock(&p->lock);
            shaper_playing(&p->shapers, 0);
            if (p->st) st_cork(p->st, 1);
            start_next(p);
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
    p->device = PA_INVALID_INDEX;
    p->weak = (*e)->NewGlobalRef(e, weak); p->fd = -1; p->seek_ms = -1; p->vol_l = p->vol_r = 1; p->speed = SPEED_DEFAULT; p->session = session_id();
    pthread_mutex_init(&p->lock, NULL); pthread_cond_init(&p->cond, NULL);
    set_long(e, t, "mNativeContext", (jlong)(intptr_t)p);
}
static void mp_reset_source(Player *p) {
    mp_stop_thread(p); mp_close(p);
    p->vw = p->vh = 0;
    if (p->fd >= 0) close(p->fd);
    if (p->mds) {   /* JMediaDataSource::close, as the player lets go of the source */
        JNIEnv *e = env();
        (*e)->CallVoidMethod(e, p->mds, mds_close);
        if ((*e)->ExceptionCheck(e)) { (*e)->ExceptionDescribe(e); (*e)->ExceptionClear(e); }
        (*e)->DeleteGlobalRef(e, p->mds); (*e)->DeleteGlobalRef(e, p->mds_buf); p->mds = NULL; p->mds_buf = NULL;
    }
    p->mds_err = 0;
    p->fd = -1; free(p->url); p->url = NULL; p->playing = p->paused = p->completed = 0; p->speed = SPEED_DEFAULT; p->play_us = p->play_t0 = 0;
}
static void mp_set_fd(JNIEnv *e, jobject t, jobject fdo, jlong off, jlong len) {
    Player *p = PLAYER(e, t); if (!p) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    jclass c = (*e)->GetObjectClass(e, fdo);
    int fd = (*e)->GetIntField(e, fdo, (*e)->GetFieldID(e, c, "descriptor", "I"));
    mp_reset_source(p);
    p->fd = dup(fd); p->off = off; p->len = len;
    if (p->fd < 0) throw(e, "java/io/IOException", "setDataSource failed.");
}
static void mp_set_mds(JNIEnv *e, jobject t, jobject src) {
    Player *p = PLAYER(e, t); if (!p) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    if (!src) { throw(e, "java/lang/IllegalArgumentException", NULL); return; }
    mp_reset_source(p);
    jclass c = (*e)->GetObjectClass(e, src);
    mds_read_at = (*e)->GetMethodID(e, c, "readAt", "(J[BII)I");
    mds_get_size = (*e)->GetMethodID(e, c, "getSize", "()J");
    mds_close = (*e)->GetMethodID(e, c, "close", "()V");
    p->mds = (*e)->NewGlobalRef(e, src);
    jbyteArray b = (*e)->NewByteArray(e, MDS_BUFFER);
    p->mds_buf = (*e)->NewGlobalRef(e, b); (*e)->DeleteLocalRef(e, b);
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
    if (p->fd < 0 && !p->url && !p->mds) { throw(e, "java/lang/IllegalStateException", NULL); return 0; }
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
    (void)parcel; Player *p = PLAYER(e, t); if (!p || (p->fd < 0 && !p->url && !p->mds)) { throw(e, "java/lang/IllegalStateException", NULL); return 0; }
    pthread_t th; pthread_create(&th, NULL, mp_prepare_async, p); pthread_detach(th);
    return 0;
}
/* a call in a state that does not take it (mediaplayer.cpp: INVALID_OPERATION): no exception, an error event
 * (android_media_MediaPlayer process_media_player_call) */
static void invalid(Player *p) { mp_event(p, MEDIA_ERROR, -38 /* INVALID_OPERATION */, 0); }
/* attachAuxEffect: without a data source INVALID_OPERATION as an error event (MediaPlayer::attachAuxEffect through the JNI's
 * process_media_player_call); the sends to auxiliary effects are not built, an attached effect gets no signal */
static void mp_attach_aux(JNIEnv *e, jobject t, jint id) { (void)id; Player *p = PLAYER(e, t); if (p && p->fd < 0 && !p->url && !p->mds) invalid(p); }
static void player_start(Player *p) {
    pthread_mutex_lock(&p->lock);
    if (p->completed) { p->completed = 0; p->seek_ms = 0; }
    p->playing = 1; p->paused = 0; p->wall_t0 = mono_us(); if (!p->play_t0) p->play_t0 = p->wall_t0;
    pthread_cond_broadcast(&p->cond); pthread_mutex_unlock(&p->lock);
    shaper_playing(&p->shapers, 1);
    if (p->st) st_cork(p->st, 0);
}
/* prepared, paused, completed or playing (MediaPlayer::start); stopped or not prepared: an error event */
static void mp_start(JNIEnv *e, jobject t) {
    Player *p = PLAYER(e, t); if (!p) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    if (!p->prepared) { invalid(p); return; }
    player_start(p);
}
/* playing (MediaPlayer::pause); paused or completed: nothing; else an error event */
static void mp_pause(JNIEnv *e, jobject t) {
    Player *p = PLAYER(e, t); if (!p) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    if (p->paused || p->completed) return;
    if (!p->prepared || !p->playing) { invalid(p); return; }
    pthread_mutex_lock(&p->lock); p->wall_base_us = mp_clock(p); p->paused = 1; p->playing = 0; play_off(p); pthread_mutex_unlock(&p->lock);
    shaper_playing(&p->shapers, 0);
    if (p->st) st_cork(p->st, 1);
}
static void mp_stop(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); if (p) { mp_stop_thread(p); mp_close(p); play_off(p); p->playing = p->paused = p->completed = 0; } }
static jboolean mp_is_playing(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); return p && p->playing; }
static jint mp_position(JNIEnv *e, jobject t) {
    Player *p = PLAYER(e, t); if (!p || !p->prepared) return 0;
    const int64_t seek = p->seek_ms;
    if (seek >= 0) return (jint)seek;   /* a seek not yet done: its target (MediaPlayer::getCurrentPosition, mCurrentPosition) */
    if (p->completed) return (jint)p->duration_ms;
    return (jint)(mp_clock(p) / 1000);
}
static jint mp_duration(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); return p && p->prepared ? (jint)p->duration_ms : -1; }
static void mp_seek(JNIEnv *e, jobject t, jlong ms, jint mode) {
    (void)mode; Player *p = PLAYER(e, t); if (!p) { throw(e, "java/lang/IllegalStateException", NULL); return; }
    if (!p->prepared) { invalid(p); return; }
    pthread_mutex_lock(&p->lock); p->seek_ms = ms < 0 ? 0 : ms; pthread_cond_broadcast(&p->cond); pthread_mutex_unlock(&p->lock);
}
static void drop_next(JNIEnv *e, Player *p) { if (p->next) { (*e)->DeleteGlobalRef(e, p->next); p->next = NULL; } }
static void mp_release(JNIEnv *e, jobject t) {
    Player *p = PLAYER(e, t); if (!p) return;
    set_long(e, t, "mNativeContext", 0);
    mp_reset_source(p); drop_next(e, p);
    shaper_free(&p->shapers);
    if (p->anw) vsink.unref(p->anw);
    (*e)->DeleteGlobalRef(e, p->weak); free(p);
}
/* MediaPlayer::reset_l: back to idle, not looping */
static void mp_reset(JNIEnv *e, jobject t) { Player *p = PLAYER(e, t); if (p) { mp_reset_source(p); drop_next(e, p); p->looping = 0; } }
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
static void mp_set_session(JNIEnv *e, jobject t, jint s) { Player *p = PLAYER(e, t); if (p) { p->session = s; if (p->st) p->st->session = s; } }
static jint mp_invoke(JNIEnv *e, jobject t, jobject req, jobject reply) {   /* GET_TRACK_INFO etc.: no in-band tracks */
    (void)t; (void)req;
    jclass c = (*e)->FindClass(e, "android/os/Parcel");
    (*e)->CallVoidMethod(e, reply, (*e)->GetMethodID(e, c, "writeInt", "(I)V"), 0);
    return 0;
}
static jint mp_zero_p(JNIEnv *e, jobject t, jobject p) { (void)e; (void)t; (void)p; return 0; }
/* the MIME types of MediaFormat (MediaDefs) */
static const char *mime_of(enum AVCodecID id) {
    switch (id) {
    case AV_CODEC_ID_H264: return "video/avc"; case AV_CODEC_ID_HEVC: return "video/hevc"; case AV_CODEC_ID_VP8: return "video/x-vnd.on2.vp8";
    case AV_CODEC_ID_VP9: return "video/x-vnd.on2.vp9"; case AV_CODEC_ID_AV1: return "video/av01"; case AV_CODEC_ID_MPEG4: return "video/mp4v-es";
    case AV_CODEC_ID_H263: return "video/3gpp"; case AV_CODEC_ID_MPEG2VIDEO: return "video/mpeg2";
    case AV_CODEC_ID_AAC: return "audio/mp4a-latm"; case AV_CODEC_ID_MP3: return "audio/mpeg"; case AV_CODEC_ID_OPUS: return "audio/opus";
    case AV_CODEC_ID_VORBIS: return "audio/vorbis"; case AV_CODEC_ID_FLAC: return "audio/flac"; case AV_CODEC_ID_AMR_NB: return "audio/3gpp";
    case AV_CODEC_ID_AMR_WB: return "audio/amr-wb"; case AV_CODEC_ID_PCM_ALAW: return "audio/g711-alaw"; case AV_CODEC_ID_PCM_MULAW: return "audio/g711-mlaw";
    default: return avcodec_get_type(id) == AVMEDIA_TYPE_VIDEO ? "video/unknown" : "audio/raw";
    }
}
/* getMetrics: what NuPlayerDriver::updateMetrics records (as MediaMetricsJNI::writeMetricsToBundle hands it over); no codec
 * names, no frame counts */
static jobject mp_metrics(JNIEnv *e, jobject t) {
    Player *p = PLAYER(e, t); if (!p) { throw(e, "java/lang/IllegalStateException", NULL); return NULL; }
    jclass c = (*e)->FindClass(e, "android/os/PersistableBundle");
    jobject b = (*e)->NewObject(e, c, (*e)->GetMethodID(e, c, "<init>", "()V"));
    jmethodID ps = (*e)->GetMethodID(e, c, "putString", "(Ljava/lang/String;Ljava/lang/String;)V");
    jmethodID pi = (*e)->GetMethodID(e, c, "putInt", "(Ljava/lang/String;I)V"), pl = (*e)->GetMethodID(e, c, "putLong", "(Ljava/lang/String;J)V");
#define PUT(m, k, ...) do { jstring s_ = (*e)->NewStringUTF(e, k); (*e)->CallVoidMethod(e, b, m, s_, __VA_ARGS__); (*e)->DeleteLocalRef(e, s_); } while (0)
#define PUTS(k, v) do { jstring v_ = (*e)->NewStringUTF(e, v); PUT(ps, k, v_); (*e)->DeleteLocalRef(e, v_); } while (0)
    PUTS("_key", "nuplayer");
    pthread_mutex_lock(&p->lock);
    const int64_t playing = p->play_us + (p->play_t0 ? mono_us() - p->play_t0 : 0);
    pthread_mutex_unlock(&p->lock);
    if (p->fmt && p->vstream >= 0) {
        const AVCodecParameters *v = p->fmt->streams[p->vstream]->codecpar;
        PUTS("android.media.mediaplayer.video.mime", mime_of(v->codec_id));
        PUT(pi, "android.media.mediaplayer.width", v->width); PUT(pi, "android.media.mediaplayer.height", v->height);
    }
    if (p->fmt && p->stream >= 0) PUTS("android.media.mediaplayer.audio.mime", mime_of(p->fmt->streams[p->stream]->codecpar->codec_id));
    PUT(pl, "android.media.mediaplayer.durationMs", (jlong)(p->prepared ? p->duration_ms : -1));
    PUT(pl, "android.media.mediaplayer.playingMs", (jlong)((playing + 500) / 1000));
    PUTS("android.media.mediaplayer.dataSource", "GenericSource");
#undef PUTS
#undef PUT
    return b;
}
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
/* android_media_MediaPlayer_setNextMediaPlayer, MediaPlayer::setNextMediaPlayer */
static void mp_next(JNIEnv *e, jobject t, jobject n) {
    Player *p = PLAYER(e, t); if (!p) { throw(e, "java/lang/IllegalStateException", "This player not initialized"); return; }
    Player *q = n ? PLAYER(e, n) : NULL;
    if (n && !q) { throw(e, "java/lang/IllegalStateException", "That player not initialized"); return; }
    if (q == p) { throw(e, "java/lang/IllegalArgumentException", "Next player can't be self"); return; }
    if (p->fd < 0 && !p->url) { throw(e, "java/lang/IllegalArgumentException", "setNextMediaPlayer failed.: status=0xFFFFFFED"); return; }   /* NO_INIT */
    if (q && (!q->prepared || q->playing)) { throw(e, "java/lang/IllegalStateException", NULL); return; }   /* not prepared, paused or completed */
    if (p->next) (*e)->DeleteGlobalRef(e, p->next);
    p->next = n ? (*e)->NewGlobalRef(e, n) : NULL;
}
static void mp_aux(JNIEnv *e, jobject t, jfloat l) { (void)e; (void)t; (void)l; }
static void mp_notify_at(JNIEnv *e, jobject t, jlong at) { (void)e; (void)t; (void)at; }
static void mp_dev_cb(JNIEnv *e, jobject t, jboolean on) { (void)e; (void)t; (void)on; }

static const JNINativeMethod player_methods[] = {
    {"native_init", "()V", mp_init}, {"native_setup", "(Ljava/lang/Object;Landroid/os/Parcel;I)V", mp_setup},
    {"native_finalize", "()V", mp_release}, {"_release", "()V", mp_release}, {"_reset", "()V", mp_reset},
    {"nativeSetDataSource", "(Landroid/os/IBinder;Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)V", mp_set_path},
    {"_setDataSource", "(Ljava/io/FileDescriptor;JJ)V", mp_set_fd}, {"_setDataSource", "(Landroid/media/MediaDataSource;)V", mp_set_mds},
    {"_setVideoSurface", "(Landroid/view/Surface;)V", mp_surface},
    {"_prepare", "(Landroid/os/Parcel;)I", mp_prepare}, {"_prepareAsync", "(Landroid/os/Parcel;)I", mp_prepare_async_j},
    {"_start", "()V", mp_start}, {"_stop", "()V", mp_stop}, {"_pause", "()V", mp_pause},
    {"getVideoWidth", "()I", mp_video_w}, {"getVideoHeight", "()I", mp_video_h},
    {"native_getMetrics", "()Landroid/os/PersistableBundle;", mp_metrics},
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
    {"_setAuxEffectSendLevel", "(F)V", mp_aux}, {"attachAuxEffect", "(I)V", mp_attach_aux},
    {"native_pullBatteryData", "(Landroid/os/Parcel;)I", mp_zero_p}, {"setNextMediaPlayer", "(Landroid/media/MediaPlayer;)V", mp_next},
    {"native_setOutputDevice", "(I)Z", mp_set_device}, {"native_getRoutedDeviceIds", "()[I", mp_routed},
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
