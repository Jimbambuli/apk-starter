/*
 * The parameter sets a VA-API HEVC encoder really writes: drivers (radeonsi) change the SPS/PPS that FFmpeg announced as
 * extradata; a file that carries only the announced ones (hvc1) does not decode. One black frame of an encoder opened for
 * this only tells them. (H.264: the announced ones are the written ones.)
 */
#pragma once
#include <string.h>
#include <libavcodec/avcodec.h>
#include <libavutil/hwcontext.h>

/* VPS, SPS, PPS of the first picture (Annex B, av_malloc'ed, with padding) into *out; its size, or 0 */
static int hevc_written_params(AVCodecContext *x, uint8_t **out) {
    AVFrame *sw = av_frame_alloc(), *hw = av_frame_alloc();
    AVPacket *pkt = av_packet_alloc();
    int n = 0;
    sw->format = AV_PIX_FMT_NV12; sw->width = x->width; sw->height = x->height;
    if (av_frame_get_buffer(sw, 32) == 0 && av_hwframe_get_buffer(x->hw_frames_ctx, hw, 0) == 0) {
        for (int y = 0; y < x->height; y++) memset(sw->data[0] + y * sw->linesize[0], 16, x->width);
        for (int y = 0; y < (x->height + 1) / 2; y++) memset(sw->data[1] + y * sw->linesize[1], 128, (x->width + 1) / 2 * 2);
        hw->pts = 0;
        if (av_hwframe_transfer_data(hw, sw, 0) == 0 && avcodec_send_frame(x, hw) == 0 && avcodec_send_frame(x, NULL) == 0 && avcodec_receive_packet(x, pkt) == 0) {
            const uint8_t *p = pkt->data; int size = pkt->size;
            *out = av_mallocz(size + AV_INPUT_BUFFER_PADDING_SIZE);
            for (int i = 0; i + 4 < size; ) {
                if (p[i] || p[i + 1] || p[i + 2] != 1) { i++; continue; }
                int type = p[i + 3] >> 1 & 0x3f, e = i + 3;
                while (e < size && !(e + 2 < size && !p[e] && !p[e + 1] && p[e + 2] <= 1)) e++;
                if (type >= 32 && type <= 34) { memcpy(*out + n, "\0\0\0\1", 4); memcpy(*out + n + 4, p + i + 3, e - i - 3); n += 4 + e - i - 3; }
                i = e;
            }
        }
    }
    av_packet_free(&pkt); av_frame_free(&sw); av_frame_free(&hw);
    return n;
}
