/*
 * libwegc_media: FFmpeg and VA-API in an app process (Weg C layer 4 "Video: FFmpeg/VA-API as the codec layer"), loaded when the
 * app first uses a codec or plays a video (audio_sys.c).
 *   media_codec.c  the codecs (wegc_codec.h), under the Codec2 components of vendor/weg-c/media
 *   media_render.c the picture of MediaPlayer (libwegc_player): the Surface's native EGL window (host android::Surface of the
 *                  window layer) with GLES; VA-API frames as dmabuf EGLImages (no CPU copy), software frames as plane textures
 */
#pragma once
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include "wegc_codec.h"

#define MLOG(...) do { fprintf(stderr, "wegc-media: " __VA_ARGS__); fputc('\n', stderr); } while (0)

extern JavaVM *media_jvm;
const wegc_codec_desc *codec_desc_of(int av_id);   /* decoder of an FFmpeg codec, VA-API first; NULL: none */

/* ---- output to a Surface ---- */
typedef struct Renderer Renderer;
Renderer *rn_open(void *anw);   /* ANativeWindow* (android::Surface of the window layer); NULL if it has no EGL window */
/* queues frame (taken) for presentation at time_ns (CLOCK_MONOTONIC, 0 = now) */
void rn_queue(Renderer *r, AVFrame *frame, int64_t time_ns);
void rn_flush(Renderer *r);
void rn_close(Renderer *r);
void *surface_window(JNIEnv *e, jobject surface);   /* ANativeWindow* of an android.view.Surface (referenced), or NULL */
void window_unref(void *anw);

/* ---- video sink of MediaPlayer (libwegc_player): decodes a stream's packets and shows them on its clock ---- */
typedef struct VideoSink VideoSink;
typedef int64_t (*clock_fn)(void *u);   /* media time in us of the player's clock */
VideoSink *vs_open(void *anw, const AVCodecParameters *par, AVRational tb, clock_fn clock, void *clock_u);
int vs_packet(VideoSink *v, AVPacket *pkt);   /* NULL: end of stream; blocks while its queue is full */
void vs_flush(VideoSink *v);
void vs_close(VideoSink *v);
int vs_frames(VideoSink *v);
