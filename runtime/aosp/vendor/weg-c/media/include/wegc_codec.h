/* The codec layer of this system (libwegc_media: FFmpeg, VA-API) under the Codec2 components of vendor/weg-c/media. Plain C,
 * one thread per codec: wegc_codec_process and _drain call the sink before they return. */
#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif

typedef struct wegc_codec_desc {
    const char *name, *mime;   /* c2.wegc.avc.decoder, video/avc */
    int id, encoder, video, hw;   /* id: the kind, for wegc_codec_open */
} wegc_codec_desc;

enum { WEGC_CODEC_KEY = 1, WEGC_CODEC_CONFIG = 2 };   /* flags of input and packets */

typedef struct wegc_codec_config {
    int width, height, bitrate;
    float fps, key_interval_s;   /* key_interval_s < 0: only the first; 0: every frame */
    int profile;                 /* of FFmpeg, -1: default */
    int level;                   /* H.264: level_idc (9: 1b), 0: the one the stream needs */
    int intra_refresh;           /* pictures in which every block is refreshed once, instead of key pictures; 0: none (software H.264 only) */
    int constant_quality;        /* 0..100, -1: by bitrate */
    int constant_bitrate;
    int rate, channels, pcm_float, adts;
    int color_range, color_primaries, color_transfer, color_matrix;   /* ISO 23001-8, -1: not given */
} wegc_codec_config;

typedef struct wegc_frame {   /* a decoded picture; valid during the call */
    void *frame;
    int width, height, ten_bit, key, hw;
    uint64_t tag;             /* of the input it comes from */
    int full_range, primaries, transfer, matrix;   /* ISO 23001-8; 2: unspecified */
} wegc_frame;

typedef struct wegc_codec_sink {
    void *u;
    void (*picture)(void *u, const wegc_frame *f);
    void (*pcm)(void *u, const uint8_t *data, int size, int rate, int channels, uint64_t tag);
    void (*packet)(void *u, const uint8_t *data, int size, uint64_t tag, int flags);   /* CONFIG: codec specific data; audio: tag is the time in us */
} wegc_codec_sink;

typedef struct wegc_picture {   /* memory of a picture: 8 bit 4:2:0 (u, v: step 1 or 2), P010 (step 4) or RGBA (u = v = NULL) */
    const uint8_t *y, *u, *v;
    int y_stride, uv_stride, uv_step, width, height, ten_bit;
} wegc_picture;

typedef struct wegc_codec wegc_codec;
int wegc_codec_list(const wegc_codec_desc **out);
wegc_codec *wegc_codec_open(const wegc_codec_desc *d, const wegc_codec_config *c, const wegc_codec_sink *s);   /* encoders open now */
/* decoders, audio encoders: 0, < 0: an error the codec does not recover from; broken data is skipped (decoders conceal) */
int wegc_codec_process(wegc_codec *k, const uint8_t *data, int size, uint64_t tag, int flags);
int wegc_codec_encode(wegc_codec *k, const wegc_picture *p, uint64_t tag, int64_t time_us);
int wegc_codec_drain(wegc_codec *k);
void wegc_codec_flush(wegc_codec *k);
void wegc_codec_close(wegc_codec *k);
void wegc_codec_request_key(wegc_codec *k);
void wegc_codec_set_bitrate(wegc_codec *k, int bitrate);
/* decoded picture -> memory: NV12 (8 bit) or P010; 0: done */
int wegc_frame_copy(const wegc_frame *f, uint8_t *y, uint8_t *uv, int y_stride, int uv_stride, int ten_bit);
/* decoded picture of VA-API -> a linear dmabuf (NV12 or P010) by the GPU; 0: done, else it cannot and the copy above can */
int wegc_frame_blit(const wegc_frame *f, int fd, uint32_t fourcc, uint32_t size, const uint32_t offset[2], const uint32_t pitch[2], int width, int height);

#ifdef __cplusplus
}
#endif
