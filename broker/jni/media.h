/*
 * libwegc_media: the video/codec side of an app process (Weg C layer 4 "Video: FFmpeg/VA-API as the codec layer").
 * Natives of the unchanged android.media.MediaCodec, MediaCodecList, MediaExtractor, MediaMuxer (registered by
 * JNI_OnLoad when the app first uses one: audio_sys.c), and the video sink MediaPlayer
 * (libwegc_player) uses for its picture.
 *   media_c2.c     codec component in the shape of Codec2's C2Component (config, queue work, flush, drain, output
 *                  blocks to a listener), backed by FFmpeg; video decoders use VA-API when the process has the GPU
 *   media_render.c output to an app Surface: its native EGL window (host android::Surface of the window layer) with
 *                  GLES; VA-API frames as dmabuf EGLImages (no CPU copy), software frames as plane textures
 *   media_jni.c    the Java-facing natives and the formats (MediaFormat maps)
 */
#pragma once
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>

#define MLOG(...) do { fprintf(stderr, "wegc-media: " __VA_ARGS__); fputc('\n', stderr); } while (0)

extern JavaVM *media_jvm;
JNIEnv *media_env(void);   /* JNIEnv of this thread, attaching it as a daemon if needed */
void media_detach(void);   /* before a thread of ours ends that media_env attached */

/* ---- formats: the key/value content of a MediaFormat (Integer, Long, Float, String, ByteBuffer) ---- */
enum { KV_INT, KV_LONG, KV_FLOAT, KV_STR, KV_BUF };
typedef struct { char *key; int type; int64_t i; double f; char *s; uint8_t *b; int blen; } Kv;
typedef struct { Kv *kv; int n; } Fmt;
const Kv *fmt_get(const Fmt *f, const char *key);
int64_t fmt_int(const Fmt *f, const char *key, int64_t def);   /* Integer or Long */
double fmt_float(const Fmt *f, const char *key, double def);   /* Float, Integer or Long */
const char *fmt_str(const Fmt *f, const char *key);
void fmt_set_int(Fmt *f, const char *key, int32_t v);
void fmt_set_long(Fmt *f, const char *key, int64_t v);
void fmt_set_float(Fmt *f, const char *key, float v);
void fmt_set_str(Fmt *f, const char *key, const char *v);
void fmt_set_buf(Fmt *f, const char *key, const uint8_t *b, int n);
void fmt_del(Fmt *f, const char *key);
void fmt_copy(Fmt *dst, const Fmt *src);
void fmt_free(Fmt *f);
int fmt_from_java(JNIEnv *e, jobjectArray keys, jobjectArray vals, Fmt *f);
jobject fmt_to_map(JNIEnv *e, const Fmt *f);

/* Android mime type <-> FFmpeg codec */
const char *mime_of(enum AVCodecID id);
enum AVCodecID codec_of_mime(const char *mime);

/* ---- codec components (Codec2-like) ---- */
enum { C2_FLAG_KEY = 1, C2_FLAG_CONFIG = 2, C2_FLAG_EOS = 4 };   /* = MediaCodec.BUFFER_FLAG_* */
typedef struct C2Desc {
    const char *name, *mime; enum AVCodecID id; int encoder, video, hw;   /* hw: VA-API */
} C2Desc;
int c2_list(const C2Desc **out);   /* every component this process can create (VA-API ones only with the GPU) */
const C2Desc *c2_find(const char *name);

/* one output: a decoded frame (video: software or VAAPI AVFrame; audio: PCM bytes) or an encoded packet */
typedef struct C2Block {
    AVFrame *frame; uint8_t *data; int size; int64_t pts_us; uint32_t flags;   /* flags: C2_FLAG_* */
} C2Block;
typedef struct C2Listener {
    void *u;
    void (*on_input_done)(void *u, int slot);         /* the component has taken the input of this slot */
    void (*on_output)(void *u, C2Block *b);           /* takes the block; may block (no free output slot) */
    void (*on_format)(void *u, const Fmt *out);       /* output format (first and on every change) */
    void (*on_error)(void *u, int err);
} C2Listener;
typedef struct C2Component C2Component;
C2Component *c2_create(const C2Desc *d, const C2Listener *l);
int c2_config(C2Component *c, const Fmt *f, int surface);   /* surface: output goes to a Surface (VAAPI frames kept) */
int c2_start(C2Component *c);
int c2_queue(C2Component *c, int slot, const uint8_t *data, int size, int64_t pts_us, uint32_t flags);
void c2_flush(C2Component *c);   /* drops queued work and decoder state; outputs already delivered stay */
void c2_stop(C2Component *c);
void c2_release(C2Component *c);
const char *c2_path(C2Component *c);
int c2_pending(C2Component *c);   /* queued work */
void c2_request_sync(C2Component *c);   /* encoder: next frame a key frame (PARAMETER_KEY_REQUEST_SYNC_FRAME) */   /* "vaapi" or "software" once the decoder is open */

/* ---- output to a Surface ---- */
typedef struct Renderer Renderer;
Renderer *rn_open(void *anw);   /* ANativeWindow* (android::Surface of the window layer); NULL if it has no EGL window */
/* queues frame (taken) for presentation at time_ns (CLOCK_MONOTONIC, 0 = now) */
void rn_queue(Renderer *r, AVFrame *frame, int64_t time_ns);
void rn_flush(Renderer *r);
void rn_close(Renderer *r);
void *surface_window(JNIEnv *e, jobject surface);   /* ANativeWindow* of an android.view.Surface (referenced), or NULL */
void window_unref(void *anw);
void window_wait(void *anw);   /* its producers wait for a free buffer and drop none */

/* ---- video sink of MediaPlayer (libwegc_player): decodes a stream's packets and shows them on its clock ---- */
typedef struct VideoSink VideoSink;
typedef int64_t (*clock_fn)(void *u);   /* media time in us of the player's clock */
VideoSink *vs_open(void *anw, const AVCodecParameters *par, AVRational tb, clock_fn clock, void *clock_u);
int vs_packet(VideoSink *v, AVPacket *pkt);   /* NULL: end of stream; blocks while its queue is full */
void vs_flush(VideoSink *v);
void vs_close(VideoSink *v);
int vs_frames(VideoSink *v);
