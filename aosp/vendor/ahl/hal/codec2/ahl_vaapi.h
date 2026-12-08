/*
 * The protocol between AHL's Codec2 HAL (a vendor process of the device build, bionic: AOSP's AIDL ComponentStore with the
 * c2.ahl.* decoders and encoders) and its VA-API helper (native/vaapi.c, glibc: the GPU's driver of the desktop). The HAL
 * keeps all of Codec2 (work, block pools, gralloc); the helper only decodes a bitstream with VA-API and copies a picture by
 * the GPU's video processor into the dma-buf of a graphic block the HAL fetched, by the plane layout the HAL's mapper
 * reports; or, for an encoder, copies the dma-buf of an input block by the video processor into a picture of the encoder
 * and hands back its bitstream.
 *
 * The helper starts the HAL (box.sh hal: `ahl_vaapi FD PROGRAM ARG...`) and hands it one end of a socket pair at fd
 * AHL_VAAPI_FD, the control socket; it ends with the HAL. Each component opens a session socket of its own over the
 * control socket. All sockets are SOCK_SEQPACKET: one ahl_vaapi_msg per message, a file descriptor in SCM_RIGHTS where
 * the message type says so.
 */
#pragma once
#include <stdint.h>

#define AHL_VAAPI_FD 9   /* the HAL's end of the control socket */

enum ahl_vaapi_kind { AHL_VAAPI_AVC = 0, AHL_VAAPI_HEVC = 1, AHL_VAAPI_VP9 = 2, AHL_VAAPI_AV1 = 3, AHL_VAAPI_KINDS = 4 };

enum ahl_vaapi_type {
    AHL_VAAPI_PROBE = 1,   /* control: reply DONE, status = bit mask (1 << kind) of the kinds the GPU decodes with 8 bit,
                              (1 << (AHL_VAAPI_10BIT + kind)) of those it also decodes with 10 bit,
                              (1 << (AHL_VAAPI_ENCODES + kind)) of those it encodes (8 bit) */
    AHL_VAAPI_OPEN = 2,    /* control: status = kind, flags OPEN_ENCODER for an encoder; reply DONE with the session socket
                              as fd (status 0), or status < 0 (an encoder: -ENOSPC with AHL_VAAPI_MAX_ENCODERS of them
                              open). An encoder session encodes one stream: a picture after its end (or a flush) fails
                              with -ESTALE; the next stream opens a new session */
    AHL_VAAPI_INPUT = 3,   /* session: a memfd (fd) of size bytes for the bitstream; no reply */
    AHL_VAAPI_DECODE = 4,  /* session: size bytes at the start of the input memfd, tag, flags; replies FRAME ..., then DONE */
    AHL_VAAPI_FRAME = 5,   /* helper: a decoded picture: id, the tag of its input, width, height, flags (FRAME_10BIT) */
    AHL_VAAPI_OUTPUT = 6,  /* session: picture id into the dma-buf (fd: NV12, or P010 with flags OUTPUT_P010; offset/pitch
                              of Y and CbCr); reply DONE. Without fd the picture is dropped (no reply) */
    AHL_VAAPI_FLUSH = 7,   /* session: all pictures dropped, the decoder starts over; reply DONE */
    AHL_VAAPI_DONE = 8,    /* helper: status 0, or a negative errno */
    AHL_VAAPI_ENCODE = 9,  /* encoder session: the picture in the dma-buf (fd: fourcc, width, height, offset/pitch of each
                              plane) with tag, flags (EOS: the last; SYNC: a sync frame) and the encoder's settings (taken
                              at the session's first picture); without fd only the end of the
                              stream (flags EOS). Replies PACKET ..., then DONE */
    AHL_VAAPI_PACKET = 10, /* helper: size bytes of bitstream in a memfd (fd), the tag of its picture, flags (KEY, CONFIG:
                              the codec's headers, before the first picture's packet) */
};

#define AHL_VAAPI_10BIT 4                 /* PROBE: the shift of the 10-bit kinds in the mask */
#define AHL_VAAPI_FLAG_EOS 1u             /* DECODE: no more input; every picture comes out */
#define AHL_VAAPI_FLAG_FRAME_10BIT 1u     /* FRAME: the picture has 10 bit per sample */
#define AHL_VAAPI_FLAG_OUTPUT_P010 1u     /* OUTPUT: the dma-buf is P010 (else NV12; a 10-bit picture is then rounded to 8 bit) */
#define AHL_VAAPI_ENCODES 8               /* PROBE: the shift of the kinds the GPU encodes in the mask */
#define AHL_VAAPI_FLAG_OPEN_ENCODER 1u    /* OPEN: an encoder of the kind (AVC or HEVC) */
#define AHL_VAAPI_FLAG_SYNC 2u            /* ENCODE: this picture a sync frame (IDR) */
#define AHL_VAAPI_FLAG_PACKET_KEY 1u      /* PACKET: a sync frame's */
#define AHL_VAAPI_FLAG_PACKET_CONFIG 2u   /* PACKET: the codec's headers (H.264: SPS and PPS; HEVC: VPS, SPS and PPS; Annex B) */

/* ENCODE: the input formats (DRM fourcc codes; planar YUV420 with its planes sent as Y, Cb, Cr) */
#define AHL_VAAPI_FOURCC_NV12 0x3231564eu
#define AHL_VAAPI_FOURCC_YUV420 0x32315559u
#define AHL_VAAPI_FOURCC_ABGR8888 0x34324241u   /* bytes R, G, B, A */
#define AHL_VAAPI_FOURCC_XBGR8888 0x34324258u

enum ahl_vaapi_rate { AHL_VAAPI_RATE_VBR = 0, AHL_VAAPI_RATE_CBR = 1, AHL_VAAPI_RATE_CQP = 2 };

typedef struct ahl_vaapi_msg {
    uint32_t type;
    int32_t status;      /* OPEN: the kind; DONE: 0 or -errno; PROBE's DONE: the mask */
    uint64_t tag;
    uint32_t id, size, flags, width, height;
    uint32_t offset[3], pitch[3];   /* OUTPUT: Y and CbCr; ENCODE: each plane of the input */
    uint32_t fourcc;                /* ENCODE: the input's format (AHL_VAAPI_FOURCC_*) */
    /* ENCODE, the encoder's settings: bit rate (bit/s) and its mode (ahl_vaapi_rate), the pictures from one sync frame to
     * the next (0: only the first), the frame rate rate_num/rate_den, the profile (FFmpeg's AV_PROFILE_*), the quantizer
     * of mode CQP */
    uint32_t bitrate, rate, gop, rate_num, rate_den, profile, qp;
} ahl_vaapi_msg;
