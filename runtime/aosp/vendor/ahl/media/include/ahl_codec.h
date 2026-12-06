/* The codec layer of this system (libahl_media: FFmpeg, VA-API) under the Codec2 components of vendor/ahl/media. Plain C,
 * one thread per codec: ahl_codec_process and _drain call the sink before they return. */
#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif

typedef struct ahl_codec_desc {
    const char *name, *mime;   /* c2.ahl.avc.decoder, video/avc */
    int id, encoder, video, hw;   /* id: the kind, for ahl_codec_open */
} ahl_codec_desc;

enum { AHL_CODEC_KEY = 1, AHL_CODEC_CONFIG = 2 };   /* flags of input and packets */

typedef struct ahl_codec_config {
    int width, height, bitrate;
    float fps, key_interval_s;   /* key_interval_s < 0: only the first; 0: every frame */
    int profile;                 /* of FFmpeg, -1: default */
    int level;                   /* H.264: level_idc (9: 1b), 0: the one the stream needs */
    int intra_refresh;           /* pictures in which every block is refreshed once, instead of key pictures; 0: none (software H.264 only) */
    int constant_quality;        /* 0..100, -1: by bitrate */
    int constant_bitrate;
    int rate, channels, pcm_float, adts;
    int color_range, color_primaries, color_transfer, color_matrix;   /* ISO 23001-8, -1: not given */
} ahl_codec_config;

typedef struct ahl_frame {   /* a decoded picture; valid during the call */
    void *frame;
    int width, height, ten_bit, key, hw;
    uint64_t tag;             /* of the input it comes from */
    int full_range, primaries, transfer, matrix;   /* ISO 23001-8; 2: unspecified */
} ahl_frame;

typedef struct ahl_codec_sink {
    void *u;
    void (*picture)(void *u, const ahl_frame *f);
    void (*pcm)(void *u, const uint8_t *data, int size, int rate, int channels, uint64_t tag);
    void (*packet)(void *u, const uint8_t *data, int size, uint64_t tag, int flags);   /* CONFIG: codec specific data; audio: tag is the time in us */
} ahl_codec_sink;

typedef struct ahl_picture {   /* memory of a picture: 8 bit 4:2:0 (u, v: step 1 or 2), P010 (step 4) or RGBA (u = v = NULL) */
    const uint8_t *y, *u, *v;
    int y_stride, uv_stride, uv_step, width, height, ten_bit;
} ahl_picture;

typedef struct ahl_codec ahl_codec;
int ahl_codec_list(const ahl_codec_desc **out);
ahl_codec *ahl_codec_open(const ahl_codec_desc *d, const ahl_codec_config *c, const ahl_codec_sink *s);   /* encoders open now */
/* decoders, audio encoders: 0, < 0: an error the codec does not recover from; broken data is skipped (decoders conceal) */
int ahl_codec_process(ahl_codec *k, const uint8_t *data, int size, uint64_t tag, int flags);
int ahl_codec_encode(ahl_codec *k, const ahl_picture *p, uint64_t tag, int64_t time_us);
int ahl_codec_drain(ahl_codec *k);
void ahl_codec_flush(ahl_codec *k);
void ahl_codec_close(ahl_codec *k);
void ahl_codec_request_key(ahl_codec *k);
void ahl_codec_set_bitrate(ahl_codec *k, int bitrate);
/* decoded picture -> memory: NV12 (8 bit) or P010; 0: done */
int ahl_frame_copy(const ahl_frame *f, uint8_t *y, uint8_t *uv, int y_stride, int uv_stride, int ten_bit);
/* decoded picture of VA-API -> a linear dmabuf (NV12 or P010) by the GPU; 0: done, else it cannot and the copy above can */
int ahl_frame_blit(const ahl_frame *f, int fd, uint32_t fourcc, uint32_t size, const uint32_t offset[2], const uint32_t pitch[2], int width, int height);

#ifdef __cplusplus
}
#endif
