/*
 * The parameter sets a VA-API HEVC encoder really writes: drivers (radeonsi) change the SPS/PPS that FFmpeg announces as
 * extradata; a file that carries only the announced ones (hvc1) does not decode. (H.264: the announced ones are the written ones.)
 */
#pragma once
#include <string.h>
#include <libavcodec/avcodec.h>
#include <libavutil/hwcontext.h>

/* VPS, SPS, PPS of a key picture's packet (Annex B, av_malloc'ed, with padding) into *out; their size, or 0 */
static int hevc_params(const uint8_t *p, int size, uint8_t **out) {
    int n = 0;
    *out = av_mallocz((size_t)size * 4 / 3 + 8 + AV_INPUT_BUFFER_PADDING_SIZE);
    if (!*out) return 0;
    for (int i = 0; i + 4 < size; ) {
        if (p[i] || p[i + 1] || p[i + 2] != 1) { i++; continue; }
        int type = p[i + 3] >> 1 & 0x3f, e = i + 3;
        while (e < size && !(e + 2 < size && !p[e] && !p[e + 1] && p[e + 2] <= 1)) e++;
        if (type >= 32 && type <= 34) { memcpy(*out + n, "\0\0\0\1", 4); memcpy(*out + n + 4, p + i + 3, e - i - 3); n += 4 + e - i - 3; }
        i = e;
    }
    return n;
}
