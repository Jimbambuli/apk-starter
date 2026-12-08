/*
 * The protocol between AHL's Codec2 HAL (a vendor process of the device build, bionic: AOSP's AIDL ComponentStore with the
 * c2.ahl.* decoders) and its VA-API helper (native/vaapi.c, glibc: the GPU's driver of the desktop). The HAL keeps all of
 * Codec2 (work, block pools, gralloc); the helper only decodes a bitstream with VA-API and copies a picture by the GPU's
 * video processor into the dma-buf of a graphic block the HAL fetched, by the plane layout the HAL's mapper reports.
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
                              (1 << (AHL_VAAPI_10BIT + kind)) of those it also decodes with 10 bit */
    AHL_VAAPI_OPEN = 2,    /* control: status = kind; reply DONE with the session socket as fd (status 0), or status < 0 */
    AHL_VAAPI_INPUT = 3,   /* session: a memfd (fd) of size bytes for the bitstream; no reply */
    AHL_VAAPI_DECODE = 4,  /* session: size bytes at the start of the input memfd, tag, flags; replies FRAME ..., then DONE */
    AHL_VAAPI_FRAME = 5,   /* helper: a decoded picture: id, the tag of its input, width, height, flags (FRAME_10BIT) */
    AHL_VAAPI_OUTPUT = 6,  /* session: picture id into the dma-buf (fd: NV12, or P010 with flags OUTPUT_P010; offset/pitch
                              of Y and CbCr); reply DONE. Without fd the picture is dropped (no reply) */
    AHL_VAAPI_FLUSH = 7,   /* session: all pictures dropped, the decoder starts over; reply DONE */
    AHL_VAAPI_DONE = 8,    /* helper: status 0, or a negative errno */
};

#define AHL_VAAPI_10BIT 4                 /* PROBE: the shift of the 10-bit kinds in the mask */
#define AHL_VAAPI_FLAG_EOS 1u             /* DECODE: no more input; every picture comes out */
#define AHL_VAAPI_FLAG_FRAME_10BIT 1u     /* FRAME: the picture has 10 bit per sample */
#define AHL_VAAPI_FLAG_OUTPUT_P010 1u     /* OUTPUT: the dma-buf is P010 (else NV12; a 10-bit picture is then rounded to 8 bit) */

typedef struct ahl_vaapi_msg {
    uint32_t type;
    int32_t status;      /* OPEN: the kind; DONE: 0 or -errno; PROBE's DONE: the mask */
    uint64_t tag;
    uint32_t id, size, flags, width, height;
    uint32_t offset[2], pitch[2];
} ahl_vaapi_msg;
