/*
 * A VA-API encoder (H.264, HEVC) in a process of its own, one for each session: wegc-vaenc (vaenc_main.c), started by the app
 * process when it opens such an encoder (vaenc.c) and gone with it. Several VA-API sessions that come and go in one process
 * hung the video unit of a Radeon (radeonsi, VCN 4); in processes of their own they did not. Why is not known.
 *
 * Between them: a SOCK_SEQPACKET socket, one vaenc_msg a message, and a sealed memfd with one picture (NV12) and room for the
 * packets of a request. The app asks (OPEN with the memfd, FRAME, DRAIN, FLUSH, BITRATE), the helper answers with PACKETs, then DONE.
 */
#pragma once
#include <stdint.h>

enum { VAENC_OPEN = 1, VAENC_FRAME, VAENC_DRAIN, VAENC_FLUSH, VAENC_BITRATE, VAENC_PACKET = 16, VAENC_DONE };
enum { VAENC_KEY = 1, VAENC_CONFIG = 2 };   /* flags of PACKET (as WEGC_CODEC_*); FRAME: VAENC_KEY asks for a key picture */
#define VAENC_MAX 8192                      /* width, height */

typedef struct vaenc_config {
    int32_t hevc, width, height, bitrate, fps_milli, gop, profile /* of FFmpeg */, level /* of H.264, 0: automatic */, cbr;
    int32_t color_range, color_primaries, color_transfer, color_matrix;   /* FFmpeg's numbers */
} vaenc_config;
typedef struct vaenc_msg {
    uint32_t type, flags;
    uint32_t offset, size;   /* PACKET: in the memfd */
    int32_t status;          /* DONE */
    int64_t tag;             /* FRAME, PACKET */
    int64_t time_us;         /* FRAME */
    vaenc_config c;          /* OPEN; BITRATE: its bitrate */
} vaenc_msg;

/* the memfd: the picture, then the packets (FFmpeg's bound of one, rounded up) */
static inline uint32_t vaenc_pitch(const vaenc_config *c) { return (uint32_t)(c->width + 63) & ~63u; }
static inline uint32_t vaenc_out(const vaenc_config *c) { return vaenc_pitch(c) * ((uint32_t)(c->height + 1) / 2 * 3); }   /* where the packets begin */
static inline uint32_t vaenc_size(const vaenc_config *c) { return vaenc_out(c) + 3 * vaenc_pitch(c) * ((uint32_t)(c->height + 63) & ~63u) + (1u << 20); }

/* ---- the app's side; one thread at a time for a session ---- */
typedef struct vaenc vaenc;
typedef void (*vaenc_sink)(void *u, const uint8_t *data, int32_t size, int64_t tag, int32_t flags);
vaenc *vaenc_open(const vaenc_config *c, vaenc_sink sink, void *u);   /* NULL: the driver does not encode this (or not at all) */
uint8_t *vaenc_picture(vaenc *v);                                     /* the next picture: NV12, vaenc_pitch(), chroma after height rows */
/* 0, or -1: the encoder is gone for good */
int32_t vaenc_frame(vaenc *v, int64_t tag, int64_t time_us, int32_t key);
int32_t vaenc_drain(vaenc *v);   /* end of the stream; what follows begins another */
int32_t vaenc_flush(vaenc *v);
int32_t vaenc_bitrate(vaenc *v, int32_t bitrate);   /* from the next picture on */
void vaenc_close(vaenc *v);
